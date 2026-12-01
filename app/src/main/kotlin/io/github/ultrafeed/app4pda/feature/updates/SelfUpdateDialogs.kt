package io.github.ultrafeed.app4pda.feature.updates

import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.app.MainActivity
import io.github.ultrafeed.app4pda.feature.downloads.ui.rememberApkInstallation
import kotlinx.coroutines.flow.first

@Composable
internal fun SelfUpdateDialogs(activity: MainActivity, update: SelfUpdate) {
    val state by update.state.collectAsStateWithLifecycle()
    val install =
        rememberApkInstallation(
            activity,
            validate = { path ->
                val ready = update.state.value as? UpdateState.Ready
                ready != null && ready.path == path && update.verifyReady(ready)
            },
            onFinished = { path ->
                (update.state.value as? UpdateState.Ready)
                    ?.takeIf { it.path == path }
                    ?.let(update::finishInstall)
            },
        )
    LaunchedEffect(update) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            update.state.collect { current ->
                if (current is UpdateState.Message) {
                    Toast.makeText(activity, current.text, Toast.LENGTH_LONG).show()
                    update.dismiss()
                }
            }
        }
    }
    LaunchedEffect(state) {
        val ready = state as? UpdateState.Ready ?: return@LaunchedEffect
        activity.lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
        install(ready.path)
    }
    val offer = state as? UpdateState.Offer ?: return
    OfferUpdate(offer.release, { update.download(offer.release) }, update::dismiss)
}

@Composable
private fun OfferUpdate(release: GitHubRelease, download: () -> Unit, dismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.self_update_check)) },
        text = { Text(stringResource(R.string.self_update_available, release.version)) },
        confirmButton = {
            TextButton(onClick = download) {
                Text(stringResource(R.string.action_download))
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss) {
                Text(stringResource(R.string.self_update_later))
            }
        },
    )
}
