package io.github.ultrafeed.app4pda.data.googleplay

import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.core.logHttp
import io.github.ultrafeed.app4pda.core.network.retryAfterMillis
import io.ktor.http.HttpStatusCode
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

/** A shared cooldown for every Aurora request, including check-in and delivery. */
internal class PlayHttpClient : Interceptor {
    private val retryAt = AtomicLong()

    val client: OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(AppPolicy.HTTP_CONNECT_MILLIS, TimeUnit.MILLISECONDS)
            .readTimeout(AppPolicy.HTTP_AUTH_READ_MILLIS, TimeUnit.MILLISECONDS)
            .addInterceptor(this)
            .build()

    override fun intercept(chain: Interceptor.Chain): Response {
        val deadline = retryAt.get()
        if (System.currentTimeMillis() < deadline) throw PlaySourceException.RateLimited()

        val request = chain.request()
        val response = chain.proceed(request)
        val language = request.header("Accept-Language")?.let { " · $it" }.orEmpty()
        logHttp(
            "GooglePlay",
            response.code,
            "${request.method} ${request.url.encodedPath}$language",
        )
        if (response.code == HttpStatusCode.TooManyRequests.value) {
            val now = System.currentTimeMillis()
            val delay =
                retryAfterMillis(
                        response.header("Retry-After"),
                        now,
                    )
                    ?.coerceAtMost(AppPolicy.PLAY_RETRY_MAX_MILLIS)
                    ?: AppPolicy.PLAY_RETRY_DEFAULT_MILLIS
            retryAt.accumulateAndGet(now + delay, ::maxOf)
            response.close()
            throw PlaySourceException.RateLimited()
        }
        return response
    }
}
