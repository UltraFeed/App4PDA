package io.github.ultrafeed.app4pda.data.rustore

import android.os.Build
import android.os.SystemClock
import co.touchlab.kermit.Logger
import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.core.logExchange
import io.github.ultrafeed.app4pda.core.network.HttpStatusFailure
import io.github.ultrafeed.app4pda.core.network.SharedRequests
import io.github.ultrafeed.app4pda.core.network.SourceHttpException
import io.github.ultrafeed.app4pda.core.network.SourceRateLimited
import io.github.ultrafeed.app4pda.core.network.StoreReleaseChanged
import io.github.ultrafeed.app4pda.core.network.retryAfterMillis
import io.github.ultrafeed.app4pda.data.database.LocalDatabase
import io.github.ultrafeed.app4pda.data.database.RuStoreCacheRecord
import io.github.ultrafeed.app4pda.data.preferences.AppSettings
import io.ktor.http.HttpStatusCode
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

@Serializable
data class RuStoreDetails(
    val appId: Int,
    val packageName: String,
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val shortDescription: String = "",
    val fullDescription: String = "",
    val whatsNew: String = "",
    val iconUrl: String = "",
    val fileSize: Long = 0,
    val fileUrls: List<RuStoreMedia> = emptyList(),
)

@Serializable data class RuStoreMedia(val fileUrl: String, val ordinal: Int, val type: String)

private fun requireStorePackage(pack: String) {
    require(pack.isNotBlank() && '/' !in pack)
    // Package lookup rejects single-segment system identifiers with HTTP 400.
    // They cannot have a store entry; do not abort the remaining installed packages.
    if ('.' !in pack) throw RuStoreUnavailable()
}

@Serializable private data class DetailsResponse(val code: String, val body: RuStoreDetails? = null)

@Serializable data class RuStoreDownload(val url: String, val size: Long, val hash: String = "")

@Serializable
private data class DownloadResponse(
    val appId: Int,
    val versionCode: Long,
    val downloadUrls: List<RuStoreDownload>,
)

@Serializable
private data class DownloadRequest(
    val appId: Int,
    val firstInstall: Boolean,
    val screenDensity: Int,
    val sdkVersion: Int,
    val supportedAbis: List<String>,
    val withoutSplits: Boolean,
)

class RuStoreUnavailable : IOException("RuStore: application unavailable"), HttpStatusFailure {
    private companion object {
        private const val serialVersionUID = 1L
    }

    override val httpStatus: Int = 404
}

/** Public package API; no forum credentials, borrowed signatures or custom TLS trust. */
class RuStoreRepository(
    private val client: OkHttpClient,
    private val database: LocalDatabase,
    private val settings: AppSettings,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val requests = Mutex()
    private var nextRequestAt = 0L
    internal val revisions = RuStoreRevisions()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun cached(
        pack: String,
        maxAgeMillis: Long = AppPolicy.CACHE_TTL_MILLIS,
    ): RuStoreDetails? =
        withContext(ioDispatcher) {
            database
                .users()
                .ruStoreCache(pack)
                ?.takeIf {
                    now() - it.fetchedAt in 0 until maxAgeMillis
                }
                ?.let {
                    try {
                        json.decodeFromString<RuStoreDetails>(it.document)
                    } catch (_: SerializationException) {
                        database.users().deleteRuStoreCache(pack)
                        null
                    }
                }
        }

    private val pageRequests = SharedRequests<Pair<String, Long>, RuStoreDetails>()

    suspend fun details(pack: String, refresh: Boolean = false): RuStoreDetails {
        val revision = revisions.current(pack)
        if (!refresh)
            cached(pack, AppPolicy.PLAY_CHECK_INTERVAL_MILLIS)?.let {
                revisions.currentOnly(pack, revision) {}
                return it
            }
        return pageRequests.await(pack to revision) { fetchDetails(pack, revision) }
    }

    internal suspend fun versions(packages: List<String>): RuStoreBatch {
        val requested = packages.distinct()
        require(requested.isNotEmpty() && requested.size <= AppPolicy.RUSTORE_BATCH_SIZE)
        // The package API rejects single-segment Android identifiers with HTTP 400.
        val names = requested.filter { '.' in it }
        if (names.isEmpty()) return RuStoreBatch(emptyMap(), requested.toSet())
        Logger.d(tag = "RuStore", messageString = "Batch count=${names.size}")
        val found =
            json.decodeFromString<List<RuStoreListing>>(
                request(
                    Request.Builder()
                        .url("https://backapi.rustore.ru/v2/showcase/store-app")
                        .post(
                            json
                                .encodeToString(RuStoreBatchRequest(names))
                                .toRequestBody("application/json".toMediaType()),
                        ),
                ),
            )
        check(
            found.all { it.packageName in names && it.versionCode > 0 } &&
                found.map { it.packageName }.distinct().size == found.size,
        ) {
            "RuStore: invalid batch response"
        }
        return RuStoreBatch(
            found.associateBy { it.packageName },
            requested.toSet() - found.map { it.packageName }.toSet(),
        )
    }

    private suspend fun fetchDetails(pack: String, revision: Long): RuStoreDetails {
        requireStorePackage(pack)
        val url =
            "https://backapi.rustore.ru/applicationData/overallInfo/"
                .toHttpUrl()
                .newBuilder()
                .addPathSegment(pack)
                .build()
        val response =
            try {
                json.decodeFromString<DetailsResponse>(request(Request.Builder().url(url)))
            } catch (missing: RuStoreUnavailable) {
                withContext(ioDispatcher) {
                    revisions.remove(pack, revision) {
                        database.users().deleteRuStoreCache(pack)
                    }
                }
                throw missing
            }
        val info = response.body
        if (response.code != "OK" || info == null)
            throw IOException("RuStore: invalid metadata response")
        check(info.packageName == pack && info.versionCode > 0) {
            "RuStore: package/version mismatch"
        }
        withContext(ioDispatcher) {
            revisions.currentOnly(pack, revision) {
                currentCoroutineContext().ensureActive()
                database
                    .users()
                    .saveRuStoreCache(
                        RuStoreCacheRecord(
                            pack,
                            info.versionName,
                            info.versionCode,
                            now(),
                            json.encodeToString(info),
                        ),
                    )
            }
        }
        return info
    }

    suspend fun download(
        pack: String,
        density: Int,
        firstInstall: Boolean,
    ): Pair<RuStoreDetails, List<RuStoreDownload>> {
        val info = details(pack, refresh = true)
        val requestData =
            DownloadRequest(
                info.appId,
                firstInstall,
                density,
                Build.VERSION.SDK_INT,
                Build.SUPPORTED_ABIS.toList(),
                true,
            )
        val first = downloadLinks(info, requestData)
        val result =
            if (first.downloadUrls.isEmpty())
                downloadLinks(info, requestData.copy(withoutSplits = false))
            else first
        check(result.downloadUrls.isNotEmpty()) { "RuStore: empty delivery" }
        result.downloadUrls.forEach {
            check(it.url.toHttpUrl().isHttps && it.size > 0) { "RuStore: invalid APK response" }
        }
        return info to result.downloadUrls
    }

    private suspend fun downloadLinks(
        info: RuStoreDetails,
        data: DownloadRequest,
    ): DownloadResponse {
        val body = json.encodeToString(data).toRequestBody("application/json".toMediaType())
        val result =
            json.decodeFromString<DownloadResponse>(
                request(
                    Request.Builder()
                        .url("https://backapi.rustore.ru/v3/showcase/apps/download-link")
                        .post(body),
                ),
            )
        check(result.appId == info.appId) { "Unexpected RuStore app" }
        if (result.versionCode != info.versionCode) throw StoreReleaseChanged()
        return result
    }

    suspend fun cacheSize(): Long =
        withContext(ioDispatcher) { database.users().ruStoreCacheBytes() }

    suspend fun clearCache(): Unit =
        withContext(ioDispatcher) {
            revisions.clear {
                database.users().clearRuStoreCache()
            }
        }

    private suspend fun request(builder: Request.Builder): String = requests.withLock {
        val retryAt = settings.ruStoreRetryAt()
        if (retryAt > now()) throw SourceRateLimited(retryAt)
        delay((nextRequestAt - SystemClock.elapsedRealtime()).coerceAtLeast(0).milliseconds)
        currentCoroutineContext().ensureActive()
        nextRequestAt = SystemClock.elapsedRealtime() + AppPolicy.RUSTORE_REQUEST_INTERVAL_MILLIS
        try {
            execute(builder)
        } catch (limited: SourceRateLimited) {
            settings.postponeRuStore(limited.retryAt)
            throw limited
        }
    }

    private suspend fun execute(builder: Request.Builder): String =
        suspendCancellableCoroutine { continuation ->
            val request =
                builder
                    .header("deviceType", "mobile")
                    .header("ruStoreVerCode", AppPolicy.RUSTORE_CLIENT_CODE)
                    .header("ruStoreVerName", AppPolicy.RUSTORE_CLIENT_NAME)
                    .header("androidSdkVer", Build.VERSION.SDK_INT.toString())
                    .build()
            Logger.d(
                tag = "RuStore",
                messageString =
                    "Start ${request.method} ${request.url.encodedPath} elapsed=${SystemClock.elapsedRealtime()}",
            )
            val call = client.newCall(request)
            call
                .timeout()
                .timeout(
                    AppPolicy.DETAILS_PLAY_TIMEOUT_MILLIS,
                    TimeUnit.MILLISECONDS,
                )
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        Logger.w(
                            "${call.request().method} ${call.request().url.encodedPath} failure=${e.javaClass.simpleName}",
                            tag = "RuStore",
                        )
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.logExchange("RuStore")
                        try {
                            val content = response.use {
                                val failure =
                                    when {
                                        it.code == HttpStatusCode.TooManyRequests.value ->
                                            rateLimit(it)
                                        it.code == HttpStatusCode.NotFound.value ->
                                            RuStoreUnavailable()
                                        !it.isSuccessful -> SourceHttpException(it.code)
                                        else -> null
                                    }
                                if (failure != null) throw failure
                                it.body.string()
                            }
                            if (continuation.isActive) continuation.resume(content)
                        } catch (failure: IOException) {
                            if (continuation.isActive) continuation.resumeWithException(failure)
                        }
                    }
                },
            )
        }

    internal fun rateLimit(response: Response): SourceRateLimited {
        val receivedAt = now()
        val duration =
            retryAfterMillis(response.header("Retry-After"), receivedAt)?.takeIf { it > 0 }
                ?: AppPolicy.RUSTORE_RETRY_DEFAULT_MILLIS
        return SourceRateLimited(receivedAt + duration.coerceAtMost(Long.MAX_VALUE - receivedAt))
    }
}

internal class RuStoreRevisions {
    private val cacheOperations = Mutex()
    private var cacheGeneration = 0L
    private var clearedAt = 0L
    private val removedAt = mutableMapOf<String, Long>()

    internal suspend fun cacheEpoch() = cacheOperations.withLock { clearedAt }

    internal suspend fun publishIfCurrent(epoch: Long, publish: suspend () -> Unit) {
        cacheOperations.withLock {
            if (clearedAt == epoch) publish()
        }
    }

    private fun requireCurrent(pack: String, revision: Long) {
        if (revision < clearedAt || revision < (removedAt[pack] ?: 0L))
            throw IOException("RuStore metadata invalidated")
    }

    suspend fun current(pack: String) = cacheOperations.withLock {
        maxOf(clearedAt, removedAt[pack] ?: 0L)
    }

    suspend fun currentOnly(pack: String, revision: Long, block: suspend () -> Unit) =
        cacheOperations.withLock {
            requireCurrent(pack, revision)
            block()
        }

    suspend fun remove(pack: String, revision: Long, block: suspend () -> Unit) =
        currentOnly(pack, revision) {
            removedAt[pack] = ++cacheGeneration
            block()
        }

    suspend fun clear(block: suspend () -> Unit) = cacheOperations.withLock {
        clearedAt = ++cacheGeneration
        removedAt.clear()
        block()
    }
}
