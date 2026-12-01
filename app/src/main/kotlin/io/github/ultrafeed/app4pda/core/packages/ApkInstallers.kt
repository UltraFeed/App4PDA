package io.github.ultrafeed.app4pda.core.packages

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.github.ultrafeed.app4pda.R
import java.io.File

data class ApkInstallerOption(val value: String, val title: String)

/** Discover activities by their public file contracts, rather than installer package names. */
class ApkInstallers(private val context: Context) {
    fun options(multiple: Boolean = false): List<ApkInstallerOption> {
        val manager = context.packageManager
        val singles =
            listOf(Intent.ACTION_VIEW, Intent.ACTION_INSTALL_PACKAGE).flatMap { action ->
                manager.queryIntentActivities(probe(action), PackageManager.MATCH_DEFAULT_ONLY)
            }
        val receivers =
            if (multiple)
                manager
                    .queryIntentActivities(
                        probe(Intent.ACTION_SEND_MULTIPLE),
                        PackageManager.MATCH_DEFAULT_ONLY,
                    )
                    .map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
                    .toSet()
            else emptySet()
        return listOf(ApkInstallerOption(SYSTEM, context.getString(R.string.installer_system))) +
            singles
                .filter {
                    val activity = it.activityInfo
                    activity.exported &&
                        activity.enabled &&
                        activity.applicationInfo.enabled &&
                        (activity.permission == null ||
                            context.checkSelfPermission(activity.permission) ==
                                PackageManager.PERMISSION_GRANTED) &&
                        (!multiple ||
                            ComponentName(activity.packageName, activity.name) in receivers)
                }
                .distinctBy { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
                .map {
                    ApkInstallerOption(
                        ComponentName(it.activityInfo.packageName, it.activityInfo.name)
                            .flattenToString(),
                        it.loadLabel(manager).toString(),
                    )
                }
                .sortedBy { it.title }
    }

    fun launch(activity: Activity, selection: String, files: List<File>) {
        val component = requireNotNull(ComponentName.unflattenFromString(selection))
        val uris = files.map {
            FileProvider.getUriForFile(context, context.packageName + ".fileprovider", it)
        }
        val intent =
            if (uris.size == 1) {
                val view = Intent(Intent.ACTION_VIEW).setDataAndType(uris.single(), APK_MIME)
                if (
                    context.packageManager
                        .queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY)
                        .none {
                            ComponentName(it.activityInfo.packageName, it.activityInfo.name) ==
                                component
                        }
                )
                    view.action = Intent.ACTION_INSTALL_PACKAGE
                view
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE)
                    .setType(APK_MIME)
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        intent.component = component
        intent.clipData =
            ClipData.newRawUri("", uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(intent)
    }

    private fun probe(action: String): Intent =
        Intent(action).apply {
            if (action == Intent.ACTION_SEND_MULTIPLE) type = APK_MIME
            else
                setDataAndType(
                    "content://${context.packageName}.fileprovider/probe.apk".toUri(),
                    APK_MIME,
                )
        }

    companion object {
        const val SYSTEM: String = "system"
        const val SETTING: String = "apk_installer"
        private const val APK_MIME = "application/vnd.android.package-archive"

        fun validSelection(value: String): Boolean =
            value == SYSTEM ||
                ComponentName.unflattenFromString(value)?.let {
                    it.packageName.isNotBlank() && it.className.isNotBlank()
                } == true
    }
}
