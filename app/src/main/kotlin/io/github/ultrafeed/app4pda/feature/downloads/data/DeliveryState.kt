package io.github.ultrafeed.app4pda.feature.downloads.data

import android.util.AtomicFile
import androidx.core.util.writeText
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadGroup
import java.io.File
import java.io.IOException

internal enum class DeliveryState {
    PREPARING,
    ACTIVE,
    PAUSED,
    CANCELLING,
    FAILED,
    CORRUPT,
}

internal const val DELIVERY_CONTROL = PlayDownloadGroup.CONTROL

internal fun PlayDownloadGroup.control(): DeliveryState? {
    val file = AtomicFile(File(directory, DELIVERY_CONTROL))
    if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
    return try {
        file.openRead().bufferedReader().use { DeliveryState.valueOf(it.readText()) }
    } catch (_: IllegalArgumentException) {
        DeliveryState.CORRUPT
    } catch (_: IOException) {
        DeliveryState.CORRUPT
    } catch (_: SecurityException) {
        DeliveryState.CORRUPT
    }
}

internal fun PlayDownloadGroup.control(state: DeliveryState) {
    AtomicFile(File(directory, DELIVERY_CONTROL)).writeText(state.name)
}

internal fun deliveryGroups(storage: DownloadsStorage): List<PlayDownloadGroup> =
    File(storage.directory, ".play").listFiles().orEmpty().mapNotNull(PlayDownloadGroup::read)

internal fun PlayDownloadGroup.containsPath(path: String): Boolean = files.any {
    file(it).path == path
}
