package io.github.ultrafeed.app4pda.feature.downloads.data

import android.app.Application
import android.content.Context
import android.database.SQLException
import android.net.Uri
import android.provider.DocumentsContract
import android.util.AtomicFile
import co.touchlab.kermit.Logger
import com.ketch.Status
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.core.network.SourceProblem
import io.github.ultrafeed.app4pda.core.packages.PackageInspector
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadGroup
import io.github.ultrafeed.app4pda.data.preferences.AppSettings
import io.github.ultrafeed.app4pda.feature.downloads.DownloadEntry
import io.github.ultrafeed.app4pda.feature.downloads.DownloadsSnapshot
import io.github.ultrafeed.app4pda.feature.downloads.InstallRequest
import io.github.ultrafeed.app4pda.feature.downloads.TransferCommand
import io.github.ultrafeed.app4pda.feature.downloads.TransferState
import io.github.ultrafeed.app4pda.feature.downloads.TransferTarget
import io.github.ultrafeed.app4pda.feature.downloads.validDownloadName
import java.io.File
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class DownloadsRepository
internal constructor(
    context: Context,
    private val storage: DownloadsStorage,
    private val settings: AppSettings,
    private val controller: DownloadController,
    private val packages: PackageInspector,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val context = context.applicationContext as Application
    private val refreshLock = Mutex()
    private val listing = ReadyDownloads(controller.records)
    private val mutableState = MutableStateFlow(DownloadsSnapshot(loading = true))
    val state: StateFlow<DownloadsSnapshot> = mutableState.asStateFlow()

    suspend fun refresh(): Unit =
        withContext(ioDispatcher) {
            refreshLock.withLock {
                try {
                    check(storage.ensureDirectory()) {
                        context.getString(
                            R.string.downloads_cache_unavailable,
                        )
                    }
                    val records = controller.records.reconcile()
                    val (complete, unfinished) =
                        records.partition { it.status == TransferStatus.COMPLETE }
                    val partialPaths =
                        unfinished
                            .flatMap { listOf(it.path, File(it.path).ketchTemporary().path) }
                            .toSet()
                    val entries =
                        listing
                            .scan(
                                context,
                                storage,
                                packages,
                                partialPaths,
                                complete.associateBy { it.path },
                            )
                            .sortedWith(compareBy<DownloadEntry> { it.createdAt }.thenBy { it.id })
                    currentCoroutineContext().ensureActive()
                    val transfers = controller.active(records)
                    mutableState.update {
                        it.copy(
                            transfers = transfers,
                            entries = entries,
                            loading = false,
                            error = null,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: IOException) {
                    scanFailed(error)
                } catch (error: IllegalStateException) {
                    scanFailed(error)
                } catch (error: SecurityException) {
                    scanFailed(error)
                } catch (error: SQLException) {
                    scanFailed(error)
                } finally {
                    mutableState.update { it.copy(loading = false) }
                }
            }
        }

    private fun scanFailed(failure: Throwable) {
        Logger.w(tag = "Downloads", messageString = "File scan failed", throwable = failure)
        mutableState.update { it.copy(error = problem(failure)) }
    }

    internal fun problem(failure: Throwable): SourceProblem =
        when (failure) {
            is FileAlreadyExistsException ->
                SourceProblem(
                    "Downloads · FILE_EXISTS",
                    context.getString(R.string.download_name_taken),
                )
            is FileSystemException ->
                if (failure.other != null)
                    SourceProblem(
                        "Downloads · FILE_OPERATION",
                        context.getString(R.string.download_rename_failed),
                    )
                else SourceProblem.from(context, "Downloads", failure)
            else -> SourceProblem.from(context, "Downloads", failure)
        }

    suspend fun transfer(
        target: TransferTarget,
        command: TransferCommand,
    ) {
        controller.command(target, command)
        refresh()
    }

    @OptIn(FlowPreview::class)
    suspend fun observeFiles() {
        try {
            var previous: Map<Int, Pair<Status, Long>>? = null
            val changes =
                controller.events
                    .map { tasks ->
                        val signature = tasks.associate { it.id to (it.status to it.total) }
                        if (previous == signature && tasks.isNotEmpty()) {
                            withContext(ioDispatcher) {
                                refreshLock.withLock {
                                    val measured =
                                        state.value.transfers.map { transfer ->
                                            if (transfer.state != TransferState.RUNNING) transfer
                                            else
                                                transfer.copy(
                                                    downloadedBytes =
                                                        transfer.paths.sumOf {
                                                            transferBytes(File(it))
                                                        },
                                                )
                                        }
                                    mutableState.update { it.copy(transfers = measured) }
                                }
                            }
                        }
                        previous = signature
                        signature
                    }
                    .distinctUntilChanged()
                    .map {}
            combine(storage.changes(ioDispatcher), changes, controller.groupEvents) { _, _, _ ->
                    Unit
                }
                .debounce(AppPolicy.FILE_EVENT_DEBOUNCE_MILLIS.milliseconds)
                .collect { refresh() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            scanFailed(failure)
        } catch (failure: IllegalStateException) {
            scanFailed(failure)
        } catch (failure: SecurityException) {
            scanFailed(failure)
        } catch (failure: SQLException) {
            scanFailed(failure)
        }
    }

    suspend fun export(
        entry: DownloadEntry,
        destination: Uri,
        progress: (Float) -> Unit,
    ): Unit =
        withContext(ioDispatcher) {
            var completed = false
            try {
                val export = DownloadExport(context.contentResolver)
                if (entry.group) {
                    val directory = File(entry.path)
                    storage.requireDestination(directory)
                    val group = checkNotNull(PlayDownloadGroup.read(directory))
                    group.withInstallApks(context.cacheDir) { apks ->
                        export.copy(apks, destination, true, progress)
                    }
                } else {
                    export.copy(listOf(verifiedFile(entry.path)), destination, false, progress)
                }
                completed = true
            } finally {
                if (!completed && !entry.group)
                    runCatching {
                        DocumentsContract.deleteDocument(
                            context.contentResolver,
                            destination,
                        )
                    }
            }
        }

    suspend fun delete(entry: DownloadEntry): Unit =
        withContext(ioDispatcher) {
            run {
                val path = entry.path
                if (entry.group) {
                    val group = checkNotNull(PlayDownloadGroup.read(File(path)))
                    group.deleteInstallApks()
                    group.files.forEach { file ->
                        val output = group.file(file)
                        controller.records.forget(output.path)
                        check(!output.exists() || output.delete())
                    }
                    check(File(group.directory, PlayDownloadGroup.MANIFEST).delete())
                    AtomicFile(File(group.directory, DELIVERY_CONTROL)).delete()
                    check(group.directory.delete())
                    return@run
                }
                require(
                    !entry.expansion &&
                        File(path).parentFile?.parentFile != File(storage.directory, ".play"),
                )
                controller.records.forget(path)
                storage.deleteFile(path)
            }
            refresh()
        }

    suspend fun rename(entry: DownloadEntry, name: String): Unit =
        withContext(ioDispatcher) {
            require(!entry.group && !entry.expansion && validDownloadName(name))
            val source = File(entry.path)
            val target = File(source.parentFile, name)
            if (target.exists()) throw FileAlreadyExistsException(target)
            if (!source.renameTo(target)) throw FileSystemException(source, target)
            controller.records.renamed(entry.path, target.path)
            refresh()
        }

    suspend fun prepareInstall(entry: DownloadEntry): InstallRequest =
        withContext(ioDispatcher) {
            val values = settings.awaitReady()
            val file = File(entry.path)
            if (entry.group) {
                val group = checkNotNull(PlayDownloadGroup.read(file))
                val base =
                    group.withInstallApks(context.cacheDir) { apks ->
                        apks.firstNotNullOfOrNull {
                            packages.artifacts.readApk(
                                it.path,
                                packages.artifacts.signatureQueryFlags,
                            )
                        }
                    }
                        ?: error(
                            context.getString(R.string.error_wrong_apk),
                        )
                val mismatch =
                    packages.isInstalled(base.packageName) &&
                        !values.getBoolean(
                            "no_calc_signatyre_app_befor_install",
                        ) &&
                        !packages.artifacts.hasSameInstalledSignatures(
                            base.packageName,
                            packages.artifacts.getSignatures(base),
                        )
                return@withContext InstallRequest(file.path, entry.packageName, mismatch)
            }
            verifiedFile(entry.path)
            if (!file.extension.equals("apk", true))
                return@withContext InstallRequest(
                    entry.path,
                    "",
                    false,
                    installable = false,
                )
            val info =
                packages.artifacts.readApk(entry.path, packages.artifacts.signatureQueryFlags)
                    ?: return@withContext InstallRequest(entry.path, "", false, installable = false)
            val installed = packages.isInstalled(info.packageName)
            val checkSignature = !values.getBoolean("no_calc_signatyre_app_befor_install")
            val mismatch =
                installed &&
                    checkSignature &&
                    !packages.artifacts.hasSameInstalledSignatures(
                        info.packageName,
                        packages.artifacts.getSignatures(info),
                    )
            InstallRequest(entry.path, info.packageName, mismatch)
        }

    private suspend fun verifiedFile(path: String): File =
        storage.requireFile(path).also { file ->
            controller.records.completed(file.path)?.verify(file)
        }
}
