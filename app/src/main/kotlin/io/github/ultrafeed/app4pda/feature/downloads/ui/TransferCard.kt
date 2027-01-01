package io.github.ultrafeed.app4pda.feature.downloads.ui

import android.R as AndroidR
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.core.ui.components.ConfirmActionDialog
import io.github.ultrafeed.app4pda.core.ui.theme.AppLayout
import io.github.ultrafeed.app4pda.feature.downloads.ActiveDownload
import io.github.ultrafeed.app4pda.feature.downloads.TransferCommand
import io.github.ultrafeed.app4pda.feature.downloads.TransferState
import io.github.ultrafeed.app4pda.feature.downloads.TransferTarget

@Composable
internal fun TransferCard(
    transfer: ActiveDownload,
    onCommand: (TransferTarget, TransferCommand) -> Unit,
) {
    var deleting by remember(transfer.target) { mutableStateOf(false) }
    if (deleting)
        ConfirmActionDialog(
            title = transfer.name,
            text =
                stringResource(
                    if (transfer.target is TransferTarget.FailedFile) R.string.transfer_delete_file
                    else R.string.transfer_delete_corrupt,
                ),
            onConfirm = {
                deleting = false
                onCommand(transfer.target, TransferCommand.CANCEL)
            },
            onDismiss = { deleting = false },
        )
    Card(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors =
            CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
    ) {
        Column(
            Modifier.padding(AppLayout.content),
            verticalArrangement = Arrangement.spacedBy(AppLayout.itemGap),
        ) {
            Text(transfer.name, style = MaterialTheme.typography.titleMediumEmphasized)
            Text(
                stringResource(
                    when (transfer.state) {
                        TransferState.CORRUPT -> R.string.transfer_corrupt
                        TransferState.CANCELLING -> R.string.transfer_cancelling
                        TransferState.QUEUED -> R.string.transfer_queued
                        TransferState.RUNNING -> R.string.transfer_running
                        TransferState.PAUSED -> R.string.transfer_paused
                        TransferState.FAILED -> R.string.transfer_failed
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            transfer.progress?.let { progress ->
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
            if (transfer.state != TransferState.CANCELLING)
                TransferActions(transfer, onCommand) { deleting = true }
        }
    }
}

@Composable
private fun TransferActions(
    transfer: ActiveDownload,
    onCommand: (TransferTarget, TransferCommand) -> Unit,
    onDelete: () -> Unit,
) {
    FlowRow {
        val command =
            when (transfer.state) {
                TransferState.PAUSED -> TransferCommand.RESUME
                TransferState.CORRUPT,
                TransferState.FAILED -> TransferCommand.RETRY
                else -> TransferCommand.PAUSE
            }
        if (transfer.target !is TransferTarget.BrokenManifest)
            TextButton(
                onClick = { onCommand(transfer.target, command) },
                enabled = command != TransferCommand.PAUSE || transfer.canPause,
            ) {
                Text(
                    stringResource(
                        when (command) {
                            TransferCommand.RESUME -> R.string.transfer_resume
                            TransferCommand.RETRY -> R.string.action_retry
                            else -> R.string.transfer_pause
                        },
                    ),
                )
            }
        if (transfer.state == TransferState.CORRUPT || transfer.target is TransferTarget.FailedFile)
            TextButton(onDelete) {
                Text(stringResource(R.string.menu_delete))
            }
        else
            TextButton({ onCommand(transfer.target, TransferCommand.CANCEL) }) {
                Text(stringResource(AndroidR.string.cancel))
            }
    }
}
