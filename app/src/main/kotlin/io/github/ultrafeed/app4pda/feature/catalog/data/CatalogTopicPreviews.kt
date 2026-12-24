package io.github.ultrafeed.app4pda.feature.catalog.data

import io.github.ultrafeed.app4pda.data.forum.ForumApiException
import io.github.ultrafeed.app4pda.data.forum.ForumTopicPreview
import io.github.ultrafeed.app4pda.data.forum.stopsPreviewChain
import io.github.ultrafeed.app4pda.feature.catalog.CatalogApp
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The query scope owns the work, independently of visible rows. */
internal class CatalogTopicPreviews(private val repository: CatalogRepository) {
    private val lock = Mutex()

    suspend fun load(
        rows: List<CatalogApp>,
        known: Map<Int, ForumTopicPreview?>,
        publish: (Map<Int, ForumTopicPreview?>) -> Unit,
    ) = lock.withLock {
        for (row in rows.distinctBy { it.topicId }) {
            val topic = row.topicId
            if (topic !in known) {
                try {
                    val preview = repository.preview(topic)
                    currentCoroutineContext().ensureActive()
                    publish(mapOf(topic to preview))
                } catch (failure: ForumApiException) {
                    currentCoroutineContext().ensureActive()
                    if (failure.stopsPreviewChain) break
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                } catch (_: IllegalArgumentException) {
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }
}
