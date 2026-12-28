package io.github.ultrafeed.app4pda.data.reports

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.core.content.pm.PackageInfoCompat
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.core.SessionLog
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.util.Date
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

private fun BufferedWriter.writeProcessLog(pid: Int): Boolean {
    val process =
        try {
            ProcessBuilder("logcat", "-d", "--pid=$pid", "-v", "threadtime", "*:V").start()
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        } ?: return false
    return try {
        var hasEntries = false
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (!line.startsWith("---------") && line.isNotBlank()) hasEntries = true
                appendLine(SessionLog.redact(line))
            }
        }
        process.waitFor() == 0 && hasEntries
    } finally {
        process.destroy()
    }
}

enum class CrashCopyResult {
    COPIED,
    UNAVAILABLE,
    TOO_LARGE,
    FAILED,
}

class CrashReports(
    private val context: Context,
    val cache: CrashReportCache = CrashReportCache(context.cacheDir),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val writeClipboard: (ClipData) -> Unit = { clip ->
        checkNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
    },
) {
    private val handler = Handler(Looper.getMainLooper())
    private val cleanup = Runnable { scheduleCleanup() }

    suspend fun shareLog(): File =
        runInterruptible(ioDispatcher) {
            val directory = File(context.cacheDir, "logs")
            if (!directory.isDirectory && !directory.mkdirs())
                throw IOException("Cannot create log directory")
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val pid = android.os.Process.myPid()
            File(directory, "App4PDA-logcat.txt").apply {
                bufferedWriter().use { writer ->
                    writer.appendLine("Time: ${Date()}")
                    writer.appendLine(
                        "App: ${context.packageName} ${info.versionName} (${PackageInfoCompat.getLongVersionCode(info)})",
                    )
                    writer.appendLine(
                        "Android: ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}",
                    )
                    writer.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                    writer.appendLine("Logcat · PID $pid · threadtime")
                    if (!writer.writeProcessLog(pid)) {
                        writer.appendLine("Logcat unavailable · Kermit session events")
                        SessionLog.snapshot().asReversed().forEach { writer.appendLine(it.line()) }
                    }
                }
            }
        }

    fun record(thread: Thread, failure: Throwable) {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = PackageInfoCompat.getLongVersionCode(info)
        val trace = StringWriter().also { failure.printStackTrace(PrintWriter(it)) }.toString()
        val text = buildString {
            appendLine("Time: ${Date()}")
            appendLine("App: ${context.packageName} ${info.versionName} ($versionCode)")
            appendLine("Android: ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Thread: ${thread.name}")
            appendLine()
            append(trace)
        }
        val report =
            try {
                cache.save(text)
            } catch (_: Exception) {
                null
            }
        if (copyText(text) == CrashCopyResult.COPIED && report != null) cache.markCopied(report.id)
    }

    fun copy(id: String): CrashCopyResult {
        val report = cache.read(id) ?: return CrashCopyResult.UNAVAILABLE
        val result = copyText(report.text)
        if (result == CrashCopyResult.COPIED) {
            try {
                cache.markCopied(id)
            } catch (_: Exception) {
                /* Clipboard has already accepted the text. */
            }
        }
        return result
    }

    private fun copyText(text: String): CrashCopyResult {
        // Leave Binder headroom; never silently truncate a report to make it fit.
        if (text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_BYTES)
            return CrashCopyResult.TOO_LARGE
        return try {
            val clip = ClipData.newPlainText(context.getString(R.string.crash_clip_label), text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                clip.description.extras =
                    PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
            writeClipboard(clip)
            CrashCopyResult.COPIED
        } catch (_: Exception) {
            CrashCopyResult.FAILED
        }
    }

    fun onForeground(): Pair<String, CrashCopyResult?>? {
        scheduleCleanup()
        val report =
            try {
                cache.claimForegroundReport()
            } catch (_: Exception) {
                null
            } ?: return null
        // A previously copied report is presented once, without replacing the user's clipboard.
        return report.id to if (report.copied) null else copy(report.id)
    }

    fun scheduleCleanup() {
        handler.removeCallbacks(cleanup)
        cache.read()?.let {
            handler.postDelayed(
                cleanup,
                (it.createdAt + AppPolicy.CACHE_TTL_MILLIS - System.currentTimeMillis())
                    .coerceAtLeast(
                        1,
                    ),
            )
        }
    }

    fun close() {
        handler.removeCallbacks(cleanup)
    }
}

// Keep report clipboard payload below Binder's transaction budget.
private const val MAX_CLIPBOARD_BYTES = 256 * 1024
