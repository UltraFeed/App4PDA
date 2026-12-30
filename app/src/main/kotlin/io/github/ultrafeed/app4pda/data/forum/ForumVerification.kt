package io.github.ultrafeed.app4pda.data.forum

import androidx.datastore.preferences.core.stringPreferencesKey
import co.touchlab.kermit.Logger
import io.github.ultrafeed.app4pda.data.preferences.AppSettings
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One foreground verification at a time. Browser clearance is never an account session. */
internal object ForumVerification {
    data class Request(val url: String, val result: CompletableDeferred<String?>)

    private val mutex = Mutex()
    private val pending = MutableStateFlow<Request?>(null)
    val requests = pending.asStateFlow()
    @Volatile var foreground = false
    @Volatile
    var clearance: String? = null
        private set

    private const val DEFERRED = "pending_forum_verification"

    suspend fun defer(settings: AppSettings, url: String, until: Long) {
        val topic = topicNumber(ForumUrls.normalize(url)).toIntOrNull() ?: 0
        // Never persist account, query, token or attachment URLs.
        settings.writeValue(DEFERRED, "$until:$topic")
    }

    suspend fun resume(settings: AppSettings, api: ForumApiClient) {
        settings.changes
            .map { it.values[DEFERRED] as? String }
            .distinctUntilChanged()
            .collectLatest { marker ->
                if (marker == null) return@collectLatest
                val until = marker.substringBefore(':').toLongOrNull() ?: 0L
                delay((until - System.currentTimeMillis()).coerceAtLeast(0))
                val topic = marker.substringAfter(':').toIntOrNull() ?: 0
                val url = if (topic > 0) ForumUrls.topic(topic) else ForumUrls.BASE
                try {
                    if (!foreground || settings.current.values[DEFERRED] != marker)
                        return@collectLatest
                    api.verifyDeferredPage(url)
                    settings.edit { prefs ->
                        val key = stringPreferencesKey(DEFERRED)
                        if (prefs[key] == marker) prefs.remove(key)
                    }
                } catch (failure: IOException) {
                    Logger.w(
                        tag = "ForumVerification",
                        messageString = "Deferred verification failed",
                        throwable = failure,
                    )
                }
            }
    }

    suspend fun verify(url: String, queue: ForumRequests? = null): Boolean {
        val request = Request(ForumUrls.normalize(url), CompletableDeferred())
        val active = mutex.withLock {
            if (!foreground) return false
            pending.value ?: request.also { pending.value = it }
        }
        return try {
            val cookie = active.result.await()
            if (cookie != null) clearance = cookie
            cookie != null
        } catch (failure: ForumApiException) {
            if (active === request && queue != null)
                throw queue.recordVerificationLimit(url, failure)
            throw failure
        } finally {
            if (active === request) {
                request.result.complete(null)
                pending.compareAndSet(request, null)
            }
        }
    }
}

internal suspend fun <T> ForumRequests.page(
    settings: AppSettings,
    interactive: Boolean,
    url: String,
    action: suspend () -> T,
): T {
    try {
        return execute(interactive, url, action)
    } catch (failure: ForumApiException) {
        if (failure.reason != ForumFailure.VERIFICATION_REQUIRED) throw failure
        if (!ForumVerification.foreground || (failure.retryAfterMillis ?: 0) > 0) {
            val until = if ((failure.retryAfterMillis ?: 0) > 0) failure.retryAt ?: 0L else 0L
            ForumVerification.defer(settings, url, until)
        } else if (ForumVerification.verify(url, this)) return execute(true, url, action)
        throw failure
    }
}
