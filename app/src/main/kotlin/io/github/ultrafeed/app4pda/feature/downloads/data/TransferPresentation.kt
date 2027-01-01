package io.github.ultrafeed.app4pda.feature.downloads.data

import android.content.Context
import androidx.work.WorkManager
import com.ketch.DownloadModel
import com.ketch.Ketch
import com.ketch.Status
import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.feature.downloads.ActiveDownload
import io.github.ultrafeed.app4pda.feature.downloads.TransferState
import io.github.ultrafeed.app4pda.feature.downloads.TransferTarget
import io.ktor.http.HttpStatusCode
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal fun DownloadModel.toTransfer(expectedBytes: Long? = null) =
    ActiveDownload(
        TransferTarget.Single(id),
        fileName,
        when (status) {
            Status.PAUSED -> TransferState.PAUSED
            Status.FAILED -> TransferState.FAILED
            Status.STARTED,
            Status.PROGRESS -> TransferState.RUNNING
            else -> TransferState.QUEUED
        },
        transferBytes(File(path, fileName)),
        total.takeIf { it > 0 } ?: expectedBytes?.takeIf { it > 0 },
        listOf(File(path, fileName).path),
        canPause = total > 0 && status == Status.PROGRESS,
    )

internal data class TransferUrl(val url: String, val resumable: Boolean)

internal fun supportsRanges(ranges: String?, length: String?) =
    ranges.equals("bytes", ignoreCase = true) && (length?.toLongOrNull() ?: 0L) > 0L

internal suspend fun OkHttpClient.supportsResume(url: String): Boolean =
    suspendCancellableCoroutine { continuation ->
        val probe = Request.Builder().url(url).header("Accept-Encoding", "identity").head().build()
        val call = newCall(probe)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(false)

                override fun onResponse(call: Call, response: Response) {
                    val supports = response.use {
                        it.isSuccessful &&
                            supportsRanges(it.header("Accept-Ranges"), it.header("Content-Length"))
                    }
                    continuation.resume(supports)
                }
            },
        )
    }

// Ketch appends to the partial file even if a server ignores Range and returns 200.
internal object TransferRangeGuard : Interceptor {
    private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val range = request.header("Range") ?: return response
        if (
            response.isSuccessful &&
                !matchesRange(range, response.code, response.header("Content-Range"))
        ) {
            response.close()
            throw IOException("Server did not resume at the requested offset")
        }
        return response
    }

    fun matchesRange(range: String, status: Int, returned: String?): Boolean {
        val match = contentRange.matchEntire(returned.orEmpty())
        val start = match?.groupValues?.get(1)?.toLongOrNull()
        val end = match?.groupValues?.get(2)?.toLongOrNull()
        val length = match?.groupValues?.get(3)
        if (start == null || end == null || start > end) return false
        val validEnd = length == "*" || length?.toLongOrNull()?.minus(1) == end
        return status == HttpStatusCode.PartialContent.value && validEnd && range == "bytes=$start-"
    }
}

// Ketch 2.0.6 exposes integer progress but not its staging path or WorkManager name.
internal fun File.ketchTemporary(): File = File("$path.temp")

internal fun transferBytes(file: File): Long =
    if (file.isFile) file.length() else file.ketchTemporary().length()

internal suspend fun Ketch.pauseTransfers(ids: Set<Int>) {
    if (ids.isEmpty()) return
    val acknowledged =
        withTimeoutOrNull(AppPolicy.DOWNLOAD_COMMAND_TIMEOUT_MILLIS.milliseconds) {
            ids.forEach { pause(it) }
            observeDownloads().first { tasks ->
                tasks.none {
                    it.id in ids &&
                        it.status !in
                            setOf(Status.PAUSED, Status.SUCCESS, Status.FAILED, Status.CANCELLED)
                }
            }
        }
    if (acknowledged == null) throw IOException("Transfer pause was not acknowledged")
}

internal suspend fun Ketch.resumeTransfer(id: Int) {
    val resumed =
        withTimeoutOrNull(
            AppPolicy.DOWNLOAD_COMMAND_TIMEOUT_MILLIS.milliseconds,
        ) {
            resume(id)
            observeDownloads().first { tasks ->
                tasks.any {
                    it.id == id &&
                        it.status in
                            setOf(
                                Status.QUEUED,
                                Status.STARTED,
                                Status.PROGRESS,
                                Status.SUCCESS,
                            )
                }
            }
            true
        }
    if (resumed != true) throw IOException("Transfer resume was not acknowledged")
}

internal suspend fun Ketch.removeTransfer(id: Int) {
    val removed =
        withTimeoutOrNull(
            AppPolicy.DOWNLOAD_COMMAND_TIMEOUT_MILLIS.milliseconds,
        ) {
            clearDb(id, false)
            observeDownloads().first { tasks -> tasks.none { it.id == id } }
            true
        }
    if (removed != true) throw IOException("Transfer removal was not acknowledged")
}

internal suspend fun Ketch.stopTransfer(context: Context, id: Int) {
    val stopped =
        withTimeoutOrNull(
            AppPolicy.DOWNLOAD_COMMAND_TIMEOUT_MILLIS.milliseconds,
        ) {
            cancel(id)
            observeDownloads().first { tasks ->
                tasks.none { it.id == id && it.status !in setOf(Status.CANCELLED, Status.SUCCESS) }
            }
            // Ketch 2.0.6 names each unique WorkManager request with its numeric transfer ID.
            WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow("$id").first { work ->
                work.all { it.state.isFinished }
            }
            true
        }
    if (stopped != true) throw IOException("Transfer stop was not acknowledged")
}
