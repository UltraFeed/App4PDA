package io.github.ultrafeed.app4pda.feature.downloads.data

import com.ketch.DownloadModel
import com.ketch.Ketch
import com.ketch.Status
import io.github.ultrafeed.app4pda.data.database.DownloadRecord
import io.github.ultrafeed.app4pda.data.database.DownloadRecordsDao
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Completed-file metadata is independent of a transfer engine's historical jobs. */
internal class DownloadRecords(
    private val engine: Ketch,
    private val dao: DownloadRecordsDao,
    private val storage: DownloadsStorage,
    private val ioDispatcher: CoroutineDispatcher,
    private val lock: Mutex,
) {
    private data class Verification(
        val path: String,
        val size: Long,
        val checksum: String,
        val source: String,
        val stamp: Pair<Long, Long>,
    )

    private val verified = mutableMapOf<String, Verification>()

    private fun DownloadRecord.verification(stamp: Pair<Long, Long>) =
        Verification(path, expectedBytes, checksum, source, stamp)

    fun verifiedForListing(row: DownloadRecord, file: File): Boolean =
        file.isFile &&
            row.path == file.path &&
            verified[row.url] == row.verification(file.length() to file.lastModified())

    suspend fun reconcile() =
        withContext(ioDispatcher) {
            val (tasks, records) =
                lock.withLock {
                    engine.getAllDownloads().associateBy { it.metaData } to dao.downloads()
                }
            verified.keys.retainAll(records.map { it.url }.toSet())
            for (row in records) {
                currentCoroutineContext().ensureActive()
                val task = tasks[row.url]
                if (task == null && row.status != TransferStatus.COMPLETE) continue
                val file = File(row.path)
                storage.requireDestination(file)
                val stamp = file.length() to file.lastModified()
                val updated = reconcileRecord(row, task, file, stamp)
                if (updated != row)
                    lock.withLock {
                        if (dao.download(row.url) != row) return@withLock
                        if (task != null) {
                            val current = engine.getDownloadModelById(task.id) ?: return@withLock
                            if (current.metaData != row.url || current.status != task.status)
                                return@withLock
                        }
                        if (
                            (task == null || task.status == Status.SUCCESS) &&
                                stamp != (file.length() to file.lastModified())
                        )
                            return@withLock
                        dao.saveDownload(updated)
                    }
            }
            lock.withLock { dao.downloads() }
        }

    private fun intact(row: DownloadRecord, file: File, stamp: Pair<Long, Long>): Boolean {
        if (
            row.status == TransferStatus.COMPLETE &&
                verified[row.url] == row.verification(stamp) &&
                file.isFile
        )
            return true
        verified.remove(row.url)
        return try {
            row.verify(storage.requireFile(row.path))
            verified[row.url] = row.verification(stamp)
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    private fun reconcileRecord(
        row: DownloadRecord,
        task: DownloadModel?,
        file: File,
        stamp: Pair<Long, Long>,
    ): DownloadRecord {
        val status = task?.status?.recordStatus() ?: row.status
        if (
            status == TransferStatus.COMPLETE &&
                (row.failureReason == TransferStatus.INTEGRITY_FAILURE || !intact(row, file, stamp))
        )
            return row.copy(
                status = TransferStatus.FAILED,
                failureReason = TransferStatus.INTEGRITY_FAILURE,
            )
        return row.copy(
            status = status,
            totalBytes = if (file.isFile) stamp.first else task?.total ?: row.totalBytes,
            createdAt =
                if (status == TransferStatus.COMPLETE && row.status != status)
                    task?.lastModified?.takeIf { it > 0 } ?: stamp.second
                else row.createdAt,
            failureReason = 0,
            retryAt = 0,
        )
    }

    suspend fun completed(path: String) =
        dao.downloadsForPath(path).firstOrNull { it.status == TransferStatus.COMPLETE }

    suspend fun forget(path: String) =
        withContext(ioDispatcher) {
            lock.withLock {
                val tasks = engine.getAllDownloads().associateBy { it.metaData }
                dao.downloadsForPath(path).forEach { row ->
                    tasks[row.url]?.let { engine.clearDb(it.id, false) }
                    dao.deleteDownload(row.url)
                }
            }
        }

    suspend fun renamed(oldPath: String, newPath: String) =
        withContext(ioDispatcher) {
            lock.withLock {
                val tasks = engine.getAllDownloads().associateBy { it.metaData }
                dao.downloadsForPath(oldPath).forEach { row ->
                    tasks[row.url]?.let { engine.clearDb(it.id, false) }
                    dao.saveDownload(row.copy(path = newPath))
                }
            }
        }
}

/** Stable persisted task states; completed metadata remains readable without engine jobs. */
internal object TransferStatus {
    const val PENDING = 1
    const val RUNNING = 2
    const val PAUSED = 4
    const val COMPLETE = 8
    const val FAILED = 16
    const val CANCELLED = 32
    const val INTEGRITY_FAILURE = 1
}

internal fun Status.recordStatus(): Int =
    when (this) {
        Status.SUCCESS -> TransferStatus.COMPLETE
        Status.FAILED -> TransferStatus.FAILED
        Status.CANCELLED -> TransferStatus.CANCELLED
        Status.PAUSED -> TransferStatus.PAUSED
        Status.PROGRESS,
        Status.STARTED -> TransferStatus.RUNNING
        else -> TransferStatus.PENDING
    }
