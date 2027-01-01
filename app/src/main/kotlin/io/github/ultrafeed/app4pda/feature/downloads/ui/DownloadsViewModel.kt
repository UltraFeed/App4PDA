package io.github.ultrafeed.app4pda.feature.downloads.ui

import android.database.SQLException
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import io.github.ultrafeed.app4pda.core.network.SourceProblem
import io.github.ultrafeed.app4pda.feature.downloads.DownloadEntry
import io.github.ultrafeed.app4pda.feature.downloads.DownloadsUiState
import io.github.ultrafeed.app4pda.feature.downloads.TransferCommand
import io.github.ultrafeed.app4pda.feature.downloads.TransferTarget
import io.github.ultrafeed.app4pda.feature.downloads.data.DownloadsRepository
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DownloadsViewModel(
    private val repository: DownloadsRepository,
    private val saved: SavedStateHandle,
) : ViewModel() {
    private val mutableState =
        MutableStateFlow(
            DownloadsUiState(),
        )
    private var exportWaiting = false
    private var dismissedListError: SourceProblem? = null
    private var failedAction: (suspend () -> Unit)? = null
    private var failedExport: DownloadEntry? = null
    val state: StateFlow<DownloadsUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.state.collect { snapshot ->
                mutableState.update {
                    it.copy(
                        entries = snapshot.entries,
                        transfers = snapshot.transfers,
                        loading = snapshot.loading,
                        listError =
                            snapshot.error?.takeUnless { error -> error == dismissedListError },
                    )
                }
            }
        }
    }

    fun retry(export: (DownloadEntry) -> Unit) {
        val entry = failedExport
        val operation = failedAction
        consume(DownloadResult.ERROR)
        when {
            entry != null -> export(entry)
            operation != null -> action(block = operation)
            else -> refresh()
        }
    }

    fun refresh() {
        dismissedListError = null
        action { repository.refresh() }
    }

    fun delete(entry: DownloadEntry): Unit = action {
        repository.delete(entry)
    }

    fun rename(entry: DownloadEntry, name: String): Unit = action {
        repository.rename(entry, name)
    }

    fun transfer(
        target: TransferTarget,
        command: TransferCommand,
    ): Unit = action {
        repository.transfer(target, command)
    }

    fun install(entry: DownloadEntry): Unit = action {
        val request = repository.prepareInstall(entry)
        currentCoroutineContext().ensureActive()
        mutableState.update { it.copy(pendingInstall = request) }
    }

    fun beginExport(entry: DownloadEntry): Boolean {
        if (state.value.busy || exportWaiting || saved.get<String>("export_id") != null)
            return false
        saved["export_id"] = entry.id
        saved["export_path"] = entry.path
        saved["export_name"] = entry.fileName
        saved["export_group"] = entry.group
        return true
    }

    fun exportTo(destination: Uri?) {
        val id = saved.get<String>("export_id") ?: return
        saved.remove<String>("export_id")
        val entry =
            DownloadEntry(
                id,
                checkNotNull(saved.remove<String>("export_path")),
                checkNotNull(saved.remove<String>("export_name")),
                "",
                group = saved.remove<Boolean>("export_group") ?: false,
            )
        if (destination == null) return
        exportWaiting = true
        viewModelScope.launch {
            try {
                state.first { !it.busy }
                action(export = entry) {
                    mutableState.update { it.copy(exportProgress = 0f, exportComplete = false) }
                    try {
                        repository.export(entry, destination) { value ->
                            if (viewModelScope.isActive)
                                mutableState.update {
                                    it.copy(
                                        exportProgress = value,
                                    )
                                }
                        }
                        currentCoroutineContext().ensureActive()
                        mutableState.update { it.copy(exportComplete = true) }
                    } finally {
                        mutableState.update { it.copy(exportProgress = null) }
                    }
                }
            } finally {
                exportWaiting = false
            }
        }
    }

    fun consume(result: DownloadResult) {
        if (result == DownloadResult.ERROR) {
            dismissedListError = state.value.listError
            failedAction = null
            failedExport = null
        }
        mutableState.update { value ->
            when (result) {
                DownloadResult.INSTALL -> value.copy(pendingInstall = null)
                DownloadResult.EXPORT -> value.copy(exportComplete = false)
                DownloadResult.ERROR -> value.copy(error = null, listError = null)
            }
        }
    }

    private fun action(export: DownloadEntry? = null, block: suspend () -> Unit) {
        if (state.value.busy) return
        failedAction = null
        failedExport = null
        mutableState.update { it.copy(busy = true, error = null) }
        suspend fun failed(error: Exception) {
            currentCoroutineContext().ensureActive()
            Logger.w(tag = "Downloads", messageString = "File operation failed", throwable = error)
            failedExport = export
            if (export == null) failedAction = block
            mutableState.update { it.copy(error = repository.problem(error)) }
        }
        viewModelScope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                failed(error)
            } catch (error: IllegalStateException) {
                failed(error)
            } catch (error: IllegalArgumentException) {
                failed(error)
            } catch (error: SecurityException) {
                failed(error)
            } catch (error: SQLException) {
                failed(error)
            } finally {
                mutableState.update { it.copy(busy = false) }
            }
        }
    }
}

enum class DownloadResult {
    INSTALL,
    EXPORT,
    ERROR,
}
