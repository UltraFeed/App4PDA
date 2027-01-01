package io.github.ultrafeed.app4pda.feature.downloads.data

import android.content.Context
import android.database.SQLException
import android.util.AtomicFile
import co.touchlab.kermit.Logger
import com.ketch.DownloadModel
import com.ketch.Ketch
import com.ketch.Status
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.data.database.DownloadRecord
import io.github.ultrafeed.app4pda.data.database.DownloadRecordsDao
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadFile
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadGroup
import io.github.ultrafeed.app4pda.feature.downloads.ActiveDownload
import io.github.ultrafeed.app4pda.feature.downloads.TransferCommand
import io.github.ultrafeed.app4pda.feature.downloads.TransferState
import io.github.ultrafeed.app4pda.feature.downloads.TransferTarget
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** App-owned preparation and commands for a delivery; Ketch still owns every byte transfer. */
internal class DeliveryTransfers(
    private val context: Context,
    private val engine: Ketch,
    private val dao: DownloadRecordsDao,
    private val storage: DownloadsStorage,
    dispatcher: CoroutineDispatcher,
    private val controller: DownloadController,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()

    private class CommandLock(val mutex: Mutex = Mutex(), var users: Int = 0)

    private val commands = mutableMapOf<String, CommandLock>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val cancellations = ConcurrentHashMap.newKeySet<String>()
    val changes = MutableStateFlow(0L)

    init {
        scope.launch {
            deliveryGroups(storage).forEach {
                try {
                    val path = it.directory.path
                    when (it.control()) {
                        DeliveryState.CANCELLING -> command(path, TransferCommand.CANCEL)
                        DeliveryState.PAUSED ->
                            serialized(path) {
                                if (it.control() == DeliveryState.PAUSED) pause(it)
                            }
                        else -> Unit
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IOException) {
                    changes.update { value -> value + 1 }
                } catch (_: IllegalStateException) {
                    changes.update { value -> value + 1 }
                }
            }
        }
    }

    private suspend inline fun serialized(path: String, action: () -> Unit) {
        val entry =
            synchronized(commands) {
                commands.getOrPut(path) { CommandLock() }.also { it.users++ }
            }
        try {
            entry.mutex.withLock { action() }
        } finally {
            synchronized(commands) {
                if (--entry.users == 0) commands.remove(path)
            }
        }
    }

    suspend fun submit(
        packageName: String,
        version: Long,
        delivery: List<PlayDownloadFile>,
        source: String,
    ): Boolean {
        val path = PlayDownloadGroup.directory(storage.directory, source, packageName, version).path
        var submitted = false
        serialized(path) {
            val group = gate.withLock {
                PlayDownloadGroup.create(storage.directory, packageName, version, delivery, source)
            }
            if (
                jobs[path]?.isActive == true ||
                    group.files.all { runCatching { group.verify(it) }.isSuccess }
            )
                return@serialized
            currentCoroutineContext().ensureActive()
            gate.withLock {
                val current = checkNotNull(PlayDownloadGroup.read(group.directory))
                check(
                    current.files == delivery.map { it.copy(url = "") } &&
                        current.versionCode == group.versionCode &&
                        current.packageName == group.packageName,
                )
                val state = group.control()
                check(state != DeliveryState.CORRUPT) { "Invalid delivery state" }
                if (
                    jobs[group.directory.path]?.isActive == true ||
                        state == DeliveryState.PAUSED ||
                        state == DeliveryState.CANCELLING
                )
                    return@serialized
                if (
                    state == DeliveryState.ACTIVE &&
                        engine.getAllDownloads().any {
                            group.containsPath(it.tag) &&
                                it.status !in setOf(Status.SUCCESS, Status.CANCELLED, Status.FAILED)
                        }
                )
                    return@serialized
                launch(group, delivery)
                submitted = true
            }
        }
        return submitted
    }

    private fun launch(group: PlayDownloadGroup, delivery: List<PlayDownloadFile> = emptyList()) {
        group.control(DeliveryState.PREPARING)
        changes.update { it + 1 }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    prepare(group, delivery)
                    gate.withLock {
                        currentCoroutineContext().ensureActive()
                        group.control(DeliveryState.ACTIVE)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: IOException) {
                    failed(group, failure)
                } catch (failure: IllegalStateException) {
                    failed(group, failure)
                } catch (failure: IllegalArgumentException) {
                    failed(group, failure)
                } catch (failure: SecurityException) {
                    failed(group, failure)
                } catch (failure: SQLException) {
                    failed(group, failure)
                } finally {
                    jobs.remove(group.directory.path, currentCoroutineContext()[Job])
                    changes.update { it + 1 }
                }
            }
        jobs[group.directory.path] = job
        job.start()
    }

    private suspend fun failed(group: PlayDownloadGroup, failure: Exception) {
        gate.withLock {
            currentCoroutineContext().ensureActive()
            if (group.control() == DeliveryState.PREPARING) group.control(DeliveryState.FAILED)
        }
        Logger.e(
            tag = "Downloads",
            messageString = "Delivery preparation failed",
            throwable = failure,
        )
    }

    private suspend fun prepare(group: PlayDownloadGroup, delivery: List<PlayDownloadFile>) {
        var links = delivery
        val tasks = engine.getAllDownloads().associateBy { it.tag }
        group.files.forEachIndexed { index, part ->
            currentCoroutineContext().ensureActive()
            if (runCatching { group.verify(part) }.isSuccess) return@forEachIndexed
            val task = tasks[group.file(part).path]
            if (task?.status == Status.PAUSED) {
                engine.resumeTransfer(task.id)
                return@forEachIndexed
            }
            if (
                task != null &&
                    task.status !in setOf(Status.FAILED, Status.CANCELLED, Status.SUCCESS)
            )
                return@forEachIndexed
            if (links.isEmpty()) links = controller.locator.renewGroup(group)
            val fresh = links[index]
            currentCoroutineContext().ensureActive()
            task?.let { engine.removeTransfer(it.id) }
            dao.downloadsForPath(group.file(part).path).forEach { dao.deleteDownload(it.url) }
            controller.enqueue(
                fresh.url,
                group.file(fresh),
                source = group.directory.name.substringBefore('-'),
                pack = group.packageName,
                version = group.versionCode,
                partIndex = index,
                expectedBytes = fresh.size,
                checksum = fresh.checksum,
                partName = fresh.name,
            )
        }
    }

    suspend fun command(path: String, command: TransferCommand) =
        serialized(path) {
            val group = checkNotNull(PlayDownloadGroup.read(File(path)))
            storage.requireDestination(group.directory)
            require(
                group.directory.canonicalFile.parentFile ==
                    File(storage.directory, ".play").canonicalFile,
            )
            val control = group.control()
            if (
                command == TransferCommand.PAUSE &&
                    !engine
                        .getAllDownloads()
                        .filter { group.containsPath(it.tag) }
                        .canPauseDelivery()
            )
                return@serialized
            if (
                control == DeliveryState.CORRUPT &&
                    command !in setOf(TransferCommand.RETRY, TransferCommand.CANCEL)
            )
                return@serialized
            val cancelling =
                control == DeliveryState.CANCELLING || command == TransferCommand.CANCEL
            if (
                cancelling &&
                    group.files.all { runCatching { group.verify(it) }.isSuccess } &&
                    control !in setOf(DeliveryState.CANCELLING, DeliveryState.CORRUPT)
            )
                return@serialized
            val job = gate.withLock {
                group.control(
                    if (cancelling) DeliveryState.CANCELLING else DeliveryState.PAUSED,
                )
                jobs.remove(path)
            }
            job?.cancelAndJoin()
            if (cancelling) {
                cancellations.add(path)
                try {
                    cancel(group)
                } finally {
                    cancellations.remove(path)
                    changes.update { it + 1 }
                }
            } else if (command == TransferCommand.PAUSE) {
                pause(group)
            } else gate.withLock { launch(group) }
            changes.update { it + 1 }
        }

    private suspend fun pause(group: PlayDownloadGroup) {
        val ids =
            engine
                .getAllDownloads()
                .filter {
                    group.containsPath(it.tag) &&
                        it.status in setOf(Status.QUEUED, Status.STARTED, Status.PROGRESS)
                }
                .map { it.id }
                .toSet()
        try {
            engine.pauseTransfers(ids)
        } catch (failure: IOException) {
            group.control(DeliveryState.FAILED)
            throw failure
        } finally {
            changes.update { it + 1 }
        }
    }

    private suspend fun cancel(group: PlayDownloadGroup) {
        changes.update { it + 1 }
        val tasks = engine.getAllDownloads().filter { group.containsPath(it.tag) }
        tasks.forEach { engine.stopTransfer(context, it.id) }
        group.deleteInstallApks()
        val owned = group.files.flatMap { listOf(group.file(it), group.file(it).ketchTemporary()) }
        val metadata =
            listOf(
                PlayDownloadGroup.MANIFEST,
                "${PlayDownloadGroup.MANIFEST}.bak",
                "${PlayDownloadGroup.MANIFEST}.new",
                DELIVERY_CONTROL,
                "$DELIVERY_CONTROL.bak",
                "$DELIVERY_CONTROL.new",
            )
        check(group.directory.listFiles().orEmpty().all { it in owned || it.name in metadata }) {
            "Unexpected delivery file"
        }
        gate.withLock { owned.forEach { storage.deleteFile(it.path) } }
        tasks.forEach { engine.removeTransfer(it.id) }
        group.files.forEach { part ->
            dao.downloadsForPath(group.file(part).path).forEach { dao.deleteDownload(it.url) }
        }
        gate.withLock {
            AtomicFile(File(group.directory, PlayDownloadGroup.MANIFEST)).delete()
            AtomicFile(File(group.directory, DELIVERY_CONTROL)).delete()
            check(group.directory.delete()) { "Cannot remove delivery directory" }
        }
    }

    suspend fun deleteBroken(path: String) =
        serialized(path) {
            val directory = File(path)
            storage.requireDestination(directory)
            require(
                directory.canonicalFile == directory &&
                    directory.parentFile == File(storage.directory, ".play"),
            )
            require(directory.name.matches(Regex("""(play|rustore)-[A-Za-z0-9_.]+-\d+""")))
            check(PlayDownloadGroup.read(directory) == null)
            gate.withLock { jobs.remove(path) }?.cancelAndJoin()
            val tasks = engine.getAllDownloads().filter { it.path == path }
            tasks.forEach { engine.stopTransfer(context, it.id) }
            val rows = dao.downloads().filter { File(it.path).parentFile == directory }
            val targets = rows.map { File(it.path) } + tasks.map { File(it.path, it.fileName) }
            val owned = targets.flatMap { listOf(it, it.ketchTemporary()) }.toSet()
            val metadata =
                listOf(PlayDownloadGroup.MANIFEST, DELIVERY_CONTROL).flatMap {
                    listOf(it, "$it.bak", "$it.new")
                }
            val files =
                directory
                    .walkTopDown()
                    .onFail { _, error -> throw error }
                    .onEnter {
                        check(it.canonicalFile == it)
                        it == directory ||
                            (it.parentFile == directory && it.name == ".install-apks")
                    }
                    .toList()
            check(files.all { it.canonicalFile == it })
            check(
                files
                    .filter { it.parentFile == directory }
                    .all { it in owned || it.name in metadata || it.name == ".install-apks" },
            ) {
                "Unidentified delivery files"
            }
            check(PlayDownloadGroup.read(directory) == null)
            tasks.forEach { engine.removeTransfer(it.id) }
            gate.withLock {
                files
                    .asReversed()
                    .filterNot { it == directory }
                    .forEach { storage.deleteFile(it.path) }
                rows.forEach { dao.deleteDownload(it.url) }
                check(directory.delete())
            }
            changes.update { it + 1 }
        }

    suspend fun active(
        tasks: List<DownloadModel>,
        records: Collection<DownloadRecord>,
    ): Pair<Set<Int>, List<ActiveDownload>> = gate.withLock {
        val grouped = mutableSetOf<Int>()
        val byPath = tasks.groupBy { it.tag }
        val rows = records.associateBy { it.path }
        val active =
            File(storage.directory, ".play")
                .listFiles()
                .orEmpty()
                .filter { it.isDirectory && it.canonicalFile == it }
                .mapNotNull { dir ->
                    val group = PlayDownloadGroup.read(dir)
                    if (group == null) {
                        if (dir.listFiles()?.isEmpty() == true) return@mapNotNull null
                        return@mapNotNull ActiveDownload(
                            TransferTarget.BrokenManifest(dir.path),
                            dir.name,
                            TransferState.CORRUPT,
                            0,
                            null,
                        )
                    }
                    val members = group.files.flatMap { byPath[group.file(it).path].orEmpty() }
                    grouped += members.map { it.id }
                    val control = group.control()
                    val complete =
                        group.files.all {
                            rows[group.file(it).path]?.status == TransferStatus.COMPLETE
                        }
                    if (
                        complete &&
                            control !in setOf(DeliveryState.CANCELLING, DeliveryState.CORRUPT)
                    )
                        return@mapNotNull null
                    val damaged =
                        group.files.any {
                            rows[group.file(it).path]?.failureReason ==
                                TransferStatus.INTEGRITY_FAILURE
                        }
                    val state =
                        if (group.directory.path in cancellations) TransferState.CANCELLING
                        else if (damaged && control != DeliveryState.CANCELLING)
                            TransferState.CORRUPT
                        else
                            deliveryStatus(
                                control,
                                members,
                                jobs[group.directory.path]?.isActive == true,
                            )
                    group.activeTransfer(context, state, members, byPath)
                }
        grouped to active
    }

    override fun close() {
        scope.cancel()
    }
}

private fun PlayDownloadGroup.activeTransfer(
    context: Context,
    state: TransferState,
    members: List<DownloadModel>,
    byPath: Map<String, List<DownloadModel>>,
): ActiveDownload {
    val totals = files.map { part ->
        part.size.takeIf { it > 0 }
            ?: byPath[file(part).path]?.firstOrNull()?.total?.takeIf { it > 0 }
    }
    return ActiveDownload(
        TransferTarget.Group(directory.path),
        "$packageName · ${context.getString(R.string.apk_group)}",
        state,
        files.sumOf { transferBytes(file(it)) },
        if (totals.any { it == null }) null else totals.sumOf { checkNotNull(it) },
        files.map { file(it).path },
        canPause = members.canPauseDelivery(),
    )
}

private fun List<DownloadModel>.canPauseDelivery() = all {
    it.status == Status.SUCCESS || (it.total > 0 && it.status == Status.PROGRESS)
}

internal fun deliveryStatus(
    control: DeliveryState?,
    members: List<DownloadModel>,
    preparing: Boolean,
): TransferState =
    when {
        control == DeliveryState.CORRUPT -> TransferState.CORRUPT
        control in setOf(DeliveryState.CANCELLING, DeliveryState.FAILED) -> TransferState.FAILED
        control == DeliveryState.PAUSED &&
            members.none {
                it.status in setOf(Status.PROGRESS, Status.STARTED, Status.QUEUED)
            } -> TransferState.PAUSED
        control == DeliveryState.PREPARING ->
            if (preparing) TransferState.QUEUED else TransferState.FAILED
        members.any { it.status == Status.FAILED } -> TransferState.FAILED
        else -> memberStatus(members)
    }

private fun memberStatus(members: List<DownloadModel>): TransferState =
    when {
        members.any { it.status in setOf(Status.PROGRESS, Status.STARTED) } -> TransferState.RUNNING
        members.any { it.status == Status.QUEUED } -> TransferState.QUEUED
        members.isNotEmpty() && members.all { it.status == Status.SUCCESS } -> TransferState.QUEUED
        members.any { it.status == Status.PAUSED } &&
            members.all { it.status in setOf(Status.PAUSED, Status.SUCCESS) } ->
            TransferState.PAUSED
        else -> TransferState.FAILED
    }
