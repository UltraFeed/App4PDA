package io.github.ultrafeed.app4pda.data.forum

import androidx.datastore.preferences.core.stringPreferencesKey
import co.touchlab.kermit.Logger
import io.github.ultrafeed.app4pda.data.preferences.AppSettings
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One foreground verification at a time. Browser clearance is never an account session. */
internal object ForumVerification {
    sealed interface Outcome {
        data class Cleared(val cookie: String) : Outcome

        data object DocumentOnly : Outcome

        data object Failed : Outcome
    }

    class Request(val url: String) {
        val result = CompletableDeferred<Outcome?>()
        var consumers = 0
        var limit: ForumApiException? = null
    }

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
        val active = mutex.withLock {
            if (!foreground) return false
            val shared =
                pending.value ?: Request(ForumUrls.normalize(url)).also { pending.value = it }
            shared.consumers++
            shared
        }
        return try {
            when (val outcome = active.result.await()) {
                is Outcome.Cleared -> {
                    clearance = outcome.cookie
                    true
                }
                Outcome.DocumentOnly,
                Outcome.Failed,
                null -> false
            }
        } catch (failure: ForumApiException) {
            if (queue == null) throw failure
            throw withContext(NonCancellable) {
                mutex.withLock {
                    active.limit
                        ?: queue.recordVerificationLimit(active.url, failure).also {
                            active.limit = it
                        }
                }
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (--active.consumers == 0) {
                        active.result.complete(null)
                        pending.compareAndSet(active, null)
                    }
                }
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
