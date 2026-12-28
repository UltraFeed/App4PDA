package io.github.ultrafeed.app4pda.feature.downloads.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import co.touchlab.kermit.Logger
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.app.MainActivity
import io.github.ultrafeed.app4pda.core.packages.ApkInstallerOption
import io.github.ultrafeed.app4pda.core.packages.ApkInstallers
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadGroup
import io.github.ultrafeed.app4pda.data.googleplay.PlayPackageInstaller
import io.github.ultrafeed.app4pda.data.preferences.AppSettings
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import org.koin.core.qualifier.named

/** Shared foreground handoff for Downloads and verified self-updates. */
@Composable
internal fun rememberApkInstallation(
    activity: MainActivity,
    validate: suspend (String) -> Boolean = { true },
    onFinished: (String) -> Unit = {},
): (String) -> Unit {
    val settings: AppSettings = koinInject()
    val system: PlayPackageInstaller = koinInject()
    val io: CoroutineDispatcher = koinInject(named("io"))
    val verify by rememberUpdatedState(validate)
    val finished by rememberUpdatedState(onFinished)
    val flow =
        rememberSaveable(
            activity,
            saver =
                listSaver(
                    save = { listOf(it.path.orEmpty(), it.target.orEmpty(), it.waiting) },
                    restore = {
                        InstallationFlow(activity, settings, system, io).apply {
                            path = (it[0] as String).ifEmpty { null }
                            target = (it[1] as String).ifEmpty { null }
                            waiting = it[2] as Boolean
                        }
                    },
                ),
        ) {
            InstallationFlow(activity, settings, system, io)
        }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            flow.waiting = false
            if (!activity.canInstallPackages()) flow.finish(finished)
        }
    LaunchedEffect(flow.path, flow.target, flow.waiting) {
        if (flow.run(verify, finished)) {
            flow.waiting = true
            try {
                permission.launch(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        ("package:" + activity.packageName).toUri(),
                    ),
                )
            } catch (failure: ActivityNotFoundException) {
                activity.installationFailure(failure)
                flow.finish(finished)
            } catch (failure: SecurityException) {
                activity.installationFailure(failure)
                flow.finish(finished)
            }
        }
    }
    flow.choices?.let { available ->
        InstallerChoiceDialog(available, { flow.finish(finished) }, flow::select)
    }
    return flow::open
}

private class InstallationFlow(
    private val activity: MainActivity,
    private val settings: AppSettings,
    private val system: PlayPackageInstaller,
    private val io: CoroutineDispatcher,
) {
    var path by mutableStateOf<String?>(null)
    var target by mutableStateOf<String?>(null)
    var waiting by mutableStateOf(false)
    var choices by mutableStateOf<List<ApkInstallerOption>?>(null)
    private val installers = ApkInstallers(activity)

    fun open(value: String) {
        path = value
        target = null
        choices = null
    }

    fun select(value: String) {
        choices = null
        target = value
    }

    fun finish(completed: (String) -> Unit) {
        val current = path
        path = null
        target = null
        choices = null
        waiting = false
        current?.let(completed)
    }

    suspend fun run(verify: suspend (String) -> Boolean, completed: (String) -> Unit): Boolean {
        val current = path
        if (current == null || waiting || choices != null) return false
        return try {
            val file = File(current)
            val selection = target ?: settings.awaitReady().getString(ApkInstallers.SETTING)
            val options = installers.options(file.isDirectory)
            awaitForeground()
            when {
                options.none { it.value == selection } -> {
                    choices = options
                    false
                }
                selection == ApkInstallers.SYSTEM && !activity.canInstallPackages() -> true
                else -> {
                    handoff(file, selection, verify, completed)
                    false
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            failed(failure, completed)
        } catch (failure: IllegalStateException) {
            failed(failure, completed)
        } catch (failure: IllegalArgumentException) {
            failed(failure, completed)
        } catch (failure: SecurityException) {
            failed(failure, completed)
        }
    }

    private suspend fun handoff(
        file: File,
        selection: String,
        verify: suspend (String) -> Boolean,
        completed: (String) -> Unit,
    ) {
        val files =
            withContext(io) {
                if (selection == ApkInstallers.SYSTEM) emptyList()
                else if (file.isDirectory)
                    checkNotNull(PlayDownloadGroup.read(file)).externalInstallApks()
                else listOf(file.also { check(it.isFile) })
            }
        awaitForeground()
        if (!verify(file.path)) {
            failed(IllegalStateException("APK validation failed"), completed)
            return
        }
        awaitForeground()
        try {
            if (selection == ApkInstallers.SYSTEM)
                withContext(io) { system.install(activity.applicationContext, file) }
            else installers.launch(activity, selection, files)
            finish(completed)
        } catch (failure: ActivityNotFoundException) {
            unavailable(file, selection, failure)
        } catch (failure: SecurityException) {
            unavailable(file, selection, failure)
        }
    }

    private fun unavailable(file: File, selection: String, failure: Exception) {
        Logger.w(
            tag = "ApkInstallation",
            messageString = "Installer rejected handoff",
            throwable = failure,
        )
        choices = installers.options(file.isDirectory).filterNot { it.value == selection }
    }

    private fun failed(failure: Exception, completed: (String) -> Unit): Boolean {
        activity.installationFailure(failure)
        finish(completed)
        return false
    }

    private suspend fun awaitForeground() {
        activity.lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
    }
}

@Composable
private fun InstallerChoiceDialog(
    options: List<ApkInstallerOption>,
    dismiss: () -> Unit,
    select: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.installer_choose_another)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { option ->
                    TextButton(onClick = { select(option.value) }) { Text(option.title) }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = dismiss) { Text(stringResource(android.R.string.cancel)) }
        },
    )
}

private fun MainActivity.canInstallPackages(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()

private fun MainActivity.installationFailure(failure: Exception) {
    Logger.w(
        tag = "ApkInstallation",
        messageString = "Installation handoff failed",
        throwable = failure,
    )
    Toast.makeText(this, R.string.installer_failed, Toast.LENGTH_LONG).show()
}
