package io.github.ultrafeed.app4pda.feature.downloads.data

import android.content.Context
import androidx.core.net.toUri
import com.ketch.DownloadModel
import com.ketch.Ketch
import com.ketch.Status
import io.github.ultrafeed.app4pda.data.database.DownloadRecord
import io.github.ultrafeed.app4pda.data.database.DownloadRecordsDao
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadFile
import io.github.ultrafeed.app4pda.data.googleplay.PlayFileType
import io.github.ultrafeed.app4pda.feature.downloads.ActiveDownload
import io.github.ultrafeed.app4pda.feature.downloads.TransferCommand
import io.github.ultrafeed.app4pda.feature.downloads.TransferState
import io.github.ultrafeed.app4pda.feature.downloads.TransferTarget
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Ketch owns transfers; the app retains source resolution and integrity metadata. */
class DownloadController(
    context: Context,
    private val dao: DownloadRecordsDao,
    internal val storage: DownloadsStorage,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    internal val locator: DownloadLocator,
    private val engine: Ketch,
    private val http: OkHttpClient,
) : AutoCloseable {
    val submissions: DownloadSubmissions = DownloadSubmissions(this, locator, ioDispatcher)

    private val lock = Mutex()
    private val application = context.applicationContext
    private val singleSubmissions = ConcurrentHashMap.newKeySet<Triple<String, String, Long>>()
    internal val records = DownloadRecords(engine, dao, storage, ioDispatcher, lock)
    private val groups =
        DeliveryTransfers(
            context.applicationContext,
            engine,
            dao,
            storage,
            ioDispatcher,
            this,
        )
    internal val groupEvents
        get() = groups.changes

    suspend fun requestDownload(
        url: String,
        fileName: String,
        topicId: Int,
        postId: Int,
    ): Long =
        withContext(ioDispatcher) {
            val target =
                storage.uniqueDestination(
                    fileName.ifBlank {
                        url.toUri().lastPathSegment.orEmpty().ifBlank { "download" }
                    },
                )
            enqueue(url, target, topicId, postId)
        }

    suspend fun enqueue(
        url: String,
        destination: File,
        topicId: Int = 0,
        postId: Int = 0,
        source: String = "url",
        pack: String = "",
        version: Long = 0,
        partIndex: Int = -1,
        expectedBytes: Long = 0,
        checksum: String = "",
        partName: String = "",
    ): Long =
        withContext(ioDispatcher) {
            val (resolved, resumable) = locator.resolve(http, url)
            lock.withLock {
                storage.requireDestination(destination)
                val existing =
                    dao.downloadsForPath(destination.path).firstOrNull {
                        it.status != TransferStatus.COMPLETE
                    }
                if (existing != null) {
                    engine
                        .getAllDownloads()
                        .firstOrNull { it.metaData == existing.url }
                        ?.let {
                            return@withLock it.id.toLong()
                        }
                }
                val row =
                    DownloadRecord(
                        url = "transfer:${java.util.UUID.randomUUID()}",
                        path = destination.path,
                        originalName = destination.name,
                        topicId = topicId,
                        postId = postId,
                        totalBytes = 0,
                        status = TransferStatus.PENDING,
                        createdAt = System.currentTimeMillis(),
                        source = source,
                        locator = if (source == "url") url else "",
                        packageName = pack,
                        versionCode = version,
                        partIndex = partIndex,
                        partName = partName,
                        expectedBytes = expectedBytes,
                        checksum = checksum,
                    )
                dao.saveDownload(row)
                var enqueued = false
                try {
                    start(row, resolved, resumable).also { enqueued = true }
                } finally {
                    if (!enqueued) dao.deleteDownload(row.url)
                }
            }
        }

    private suspend fun start(row: DownloadRecord, url: String, resumable: Boolean): Long {
        val destination = File(row.path)
        storage.requireDestination(destination)
        val directory = checkNotNull(destination.parentFile)
        check(directory.isDirectory || directory.mkdirs())
        check(!destination.exists() || destination.delete()) {
            "Cannot replace incomplete download"
        }
        val temporary = destination.ketchTemporary()
        check(!temporary.exists() || temporary.delete()) { "Cannot replace partial download" }
        return engine
            .downloadSync(
                url = url,
                path = directory.path,
                fileName = destination.name,
                tag = row.path,
                metaData = row.url,
                supportPauseResume = resumable,
            )
            .toLong()
    }

    suspend fun prepareDirectory(): Boolean =
        withContext(ioDispatcher) { storage.ensureDirectory() }

    suspend fun enqueuePlay(
        packageName: String,
        version: Long,
        delivery: List<PlayDownloadFile>,
        source: String = "play",
    ): Boolean =
        withContext(ioDispatcher) {
            val single =
                delivery.singleOrNull()?.takeIf {
                    source != "rustore" &&
                        (it.type == PlayFileType.BASE || it.type == PlayFileType.APK)
                }
            if (single != null) {
                val key = Triple(source, packageName, version)
                if (!singleSubmissions.add(key)) return@withContext false
                try {
                    val active =
                        engine
                            .getAllDownloads()
                            .filterNot {
                                it.status in setOf(Status.SUCCESS, Status.FAILED, Status.CANCELLED)
                            }
                            .map { it.metaData }
                            .toSet()
                    if (
                        dao.downloads().any {
                            it.url in active &&
                                Triple(it.source, it.packageName, it.versionCode) == key
                        }
                    )
                        return@withContext false
                    enqueue(
                        single.url,
                        storage.uniqueDestination("$packageName-$version.apk"),
                        source = source,
                        pack = packageName,
                        version = version,
                        partIndex = 0,
                        expectedBytes = single.size,
                        checksum = single.checksum,
                        partName = single.name,
                    )
                    return@withContext true
                } finally {
                    singleSubmissions.remove(key)
                }
            }
            groups.submit(packageName, version, delivery, source)
        }

    val events: Flow<List<DownloadModel>>
        get() = engine.observeDownloads()

    internal suspend fun active(records: List<DownloadRecord>): List<ActiveDownload> =
        withContext(ioDispatcher) {
            val rows = records.associateBy { it.url }
            val failed = rows.filterValues { it.status == TransferStatus.FAILED }
            val tasks = engine.getAllDownloads()
            val (members, deliveries) = groups.active(tasks, rows.values)
            val failedFiles =
                failed.values
                    .filter {
                        File(it.path).parentFile?.parentFile != File(storage.directory, ".play")
                    }
                    .map { row ->
                        val file = File(row.path)
                        ActiveDownload(
                            TransferTarget.FailedFile(row.url),
                            file.name,
                            if (row.failureReason == TransferStatus.INTEGRITY_FAILURE)
                                TransferState.CORRUPT
                            else TransferState.FAILED,
                            transferBytes(file),
                            row.expectedBytes.takeIf { it > 0 },
                            listOf(row.path),
                        )
                    }
            deliveries +
                failedFiles +
                tasks
                    .filter {
                        it.id !in members &&
                            File(it.path).parentFile !=
                                File(
                                    storage.directory,
                                    ".play",
                                ) &&
                            it.metaData !in failed &&
                            it.status !in
                                setOf(
                                    Status.SUCCESS,
                                    Status.CANCELLED,
                                )
                    }
                    .map { it.toTransfer(rows[it.metaData]?.expectedBytes) }
        }

    suspend fun command(
        target: TransferTarget,
        command: TransferCommand,
    ): Unit =
        withContext(ioDispatcher) {
            when (target) {
                is TransferTarget.FailedFile -> failedFileCommand(target.key, command)
                is TransferTarget.BrokenManifest -> {
                    require(command == TransferCommand.CANCEL)
                    groups.deleteBroken(target.path)
                }
                is TransferTarget.Group ->
                    withContext(ioDispatcher) {
                        groups.command(
                            target.path,
                            command,
                        )
                    }

                is TransferTarget.Single -> singleCommand(target.id, command)
            }
        }

    private suspend fun singleCommand(
        id: Int,
        command: TransferCommand,
    ) {
        when (command) {
            TransferCommand.PAUSE ->
                if (engine.getDownloadModelById(id)?.toTransfer()?.canPause == true)
                    engine.pauseTransfers(setOf(id))
            TransferCommand.RESUME -> engine.resumeTransfer(id)
            TransferCommand.CANCEL -> cancelSingle(id)
            TransferCommand.RETRY -> {
                val model = engine.getDownloadModelById(id) ?: return
                val row = dao.download(model.metaData) ?: return
                failedFileCommand(row.url, command)
            }
        }
    }

    private suspend fun failedFileCommand(key: String, command: TransferCommand) {
        val row = dao.download(key)?.takeIf { it.status == TransferStatus.FAILED } ?: return
        val file = File(row.path)
        storage.requireDestination(file)
        require(file.parentFile?.parentFile != File(storage.directory, ".play"))
        val fresh =
            if (command == TransferCommand.RETRY) locator.resolve(http, locator.renew(row))
            else null
        lock.withLock {
            if (dao.download(key) != row) return
            val task = engine.getAllDownloads().firstOrNull { it.metaData == key }
            if (task != null) {
                check(task.status in setOf(Status.SUCCESS, Status.FAILED, Status.CANCELLED))
                engine.removeTransfer(task.id)
            }
            if (fresh != null) {
                start(row, fresh.url, fresh.resumable)
                dao.saveDownload(
                    row.copy(status = TransferStatus.PENDING, failureReason = 0, retryAt = 0),
                )
            } else {
                require(command == TransferCommand.CANCEL)
                storage.deleteFile(file.path)
                storage.deleteFile(file.ketchTemporary().path)
                dao.deleteDownload(key)
            }
        }
    }

    private suspend fun cancelSingle(id: Int) {
        val task =
            engine.getDownloadModelById(id)?.takeUnless { it.status == Status.SUCCESS } ?: return
        val row = dao.download(task.metaData) ?: return
        engine.stopTransfer(application, id)
        lock.withLock {
            val current = engine.getDownloadModelById(id)
            if (
                current != null &&
                    (current.status != Status.CANCELLED || current.metaData != row.url)
            )
                return@withLock
            val file = File(row.path)
            if (file.exists() || dao.download(row.url)?.path != row.path) return@withLock
            storage.requireDestination(file)
            if (current != null) engine.removeTransfer(id)
            storage.deleteFile(file.ketchTemporary().path)
            dao.deleteDownload(row.url)
            file.parentFile
                ?.takeIf { it.parentFile == storage.directory && it.name != ".play" }
                ?.delete()
        }
    }

    override fun close() {
        submissions.close()
        groups.close()
    }
}
