package io.github.ultrafeed.app4pda.data.digest

import android.util.AtomicFile
import androidx.core.util.writeText
import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.data.forum.ForumTopicPreview
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
internal data class CachedDigestTopic(val fetchedAt: Long, val preview: ForumTopicPreview)

@Serializable
internal data class CachedDigest(
    val checkedAt: Long,
    val groups: List<DigestGroup>,
    val issues: List<DigestIssue>,
)

data class DigestSnapshot(
    val groups: List<DigestGroup> = emptyList(),
    val previews: Map<Int, ForumTopicPreview> = emptyMap(),
    val issues: List<DigestIssue> = emptyList(),
)

/** One successful publication snapshot; failed refreshes do not renew its lifetime. */
internal class DigestCache(
    directory: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long,
) {
    private val content = AtomicFile(File(directory, "digest.json"))
    private val checked = AtomicFile(File(directory, "digest.checked"))
    private val topics = AtomicFile(File(directory, "digest-topics.json"))
    private val mutex = Mutex()
    private val index by lazy { readTopics().toMutableMap() }
    private var dirty = 0
    private val removed = mutableSetOf<Int>()

    private fun writeTopics() {
        if (dirty == 0) return
        if (removed.isNotEmpty()) {
            val current = readContent()
            val filtered =
                current.groups
                    .map { group ->
                        group.copy(entries = group.entries.filterNot { it.topicId in removed })
                    }
                    .filter { it.entries.isNotEmpty() }
            if (filtered != current.groups) {
                content.writeText(
                    Json.encodeToString(CachedDigest(current.checkedAt, filtered, current.issues)),
                )
            }
            removed.clear()
        }
        val entries = index
        entries.entries.removeAll {
            now() - it.value.fetchedAt !in 0 until AppPolicy.CACHE_TTL_MILLIS
        }
        topics.writeText(Json.encodeToString(entries))
        dirty = 0
    }

    suspend fun flush() = withContext(ioDispatcher) { mutex.withLock { writeTopics() } }

    suspend fun snapshot(): DigestSnapshot =
        withContext(ioDispatcher) {
            mutex.withLock {
                val current = readContent()
                val ids = current.groups.flatMap { it.entries }.map { it.topicId }.toSet()
                DigestSnapshot(
                    groups = current.groups,
                    issues = current.issues,
                    previews =
                        index
                            .filter { (id, value) ->
                                id in ids &&
                                    now() - value.fetchedAt in 0 until AppPolicy.CACHE_TTL_MILLIS
                            }
                            .mapValues { it.value.preview },
                )
            }
        }

    private fun readTopics(): Map<Int, CachedDigestTopic> =
        try {
            Json.decodeFromString<Map<Int, CachedDigestTopic>>(read(topics)).filterValues {
                now() - it.fetchedAt in 0 until AppPolicy.CACHE_TTL_MILLIS
            }
        } catch (_: IOException) {
            emptyMap()
        } catch (_: SerializationException) {
            emptyMap()
        }

    suspend fun savePreview(topic: Int, preview: ForumTopicPreview, checkedAt: Long) =
        withContext(ioDispatcher) {
            mutex.withLock {
                index[topic] = CachedDigestTopic(checkedAt, preview)
                dirty++
                if (dirty >= AppPolicy.DIGEST_PREVIEW_BATCH_SIZE) writeTopics()
            }
        }

    suspend fun freshPreview(topic: Int): ForumTopicPreview? =
        withContext(ioDispatcher) {
            mutex.withLock {
                index[topic]
                    ?.takeIf {
                        now() - it.fetchedAt in 0 until AppPolicy.FORUM_TOPIC_INTERVAL_MILLIS
                    }
                    ?.preview
            }
        }

    suspend fun clear() =
        withContext(ioDispatcher) {
            mutex.withLock {
                content.delete()
                checked.delete()
                topics.delete()
                index.clear()
                removed.clear()
                dirty = 0
            }
        }

    suspend fun removeTopic(topic: Int) =
        withContext(ioDispatcher) {
            mutex.withLock {
                removed.add(topic)
                index.remove(topic)
                dirty++
                if (dirty >= AppPolicy.DIGEST_PREVIEW_BATCH_SIZE) writeTopics()
            }
        }

    private fun readContent(): CachedDigest =
        try {
            val data = Json.decodeFromString<CachedDigest>(read(content))
            val timestamp =
                try {
                    read(checked).toLongOrNull() ?: data.checkedAt
                } catch (_: IOException) {
                    data.checkedAt
                }
            val periods = data.issues.map { it.period }.toSet()
            if (
                now() - timestamp in 0 until AppPolicy.CACHE_TTL_MILLIS &&
                    data.groups.all { it.period in periods }
            ) {
                data.copy(checkedAt = timestamp)
            } else CachedDigest(0, emptyList(), emptyList())
        } catch (_: IOException) {
            CachedDigest(0, emptyList(), emptyList())
        } catch (_: SerializationException) {
            CachedDigest(0, emptyList(), emptyList())
        }

    suspend fun save(snapshot: DigestSnapshot) =
        withContext(ioDispatcher) {
            mutex.withLock {
                val current = readContent()
                if (current.groups != snapshot.groups || current.issues != snapshot.issues) {
                    content.writeText(
                        Json.encodeToString(CachedDigest(now(), snapshot.groups, snapshot.issues)),
                    )
                }
                checked.writeText("${now()}")
                removed.clear()
            }
        }

    private fun read(file: AtomicFile): String =
        file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
}
