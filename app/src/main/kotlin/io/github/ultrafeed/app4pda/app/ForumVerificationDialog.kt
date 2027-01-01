package io.github.ultrafeed.app4pda.app

import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.ultrafeed.app4pda.core.network.retryAfterMillis
import io.github.ultrafeed.app4pda.data.forum.ForumApiClient
import io.github.ultrafeed.app4pda.data.forum.ForumApiException
import io.github.ultrafeed.app4pda.data.forum.ForumFailure
import io.github.ultrafeed.app4pda.data.forum.ForumUrls
import io.github.ultrafeed.app4pda.data.forum.ForumVerification
import io.github.ultrafeed.app4pda.data.forum.forumAccessEvent
import io.github.ultrafeed.app4pda.data.preferences.AppSettings
import io.ktor.http.HttpStatusCode
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.koin.compose.koinInject

@Composable
internal fun ForumVerificationDialog() {
    LifecycleResumeEffect(Unit) {
        ForumVerification.foreground = true
        onPauseOrDispose { ForumVerification.foreground = false }
    }
    val owner = LocalLifecycleOwner.current
    val appSettings = koinInject<AppSettings>()
    val api = koinInject<ForumApiClient>()
    LaunchedEffect(owner, appSettings, api) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            ForumVerification.resume(appSettings, api)
        }
    }
    val request by ForumVerification.requests.collectAsState()
    request?.let { current ->
        key(current) {
            DisposableEffect(current) {
                onDispose {
                    if (!current.result.isCompleted) {
                        forumAccessEvent("verification-disposed", current.url)
                        current.result.complete(null)
                    }
                }
            }
            Dialog(
                onDismissRequest = {
                    forumAccessEvent("verification-cancelled", current.url)
                    current.result.complete(null)
                },
                properties = DialogProperties(usePlatformDefaultWidth = false),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { context ->
                        WebView(context).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            webViewClient = ForumVerificationClient(current)
                            loadUrl(current.url)
                        }
                    },
                    onRelease = { view ->
                        view.stopLoading()
                        view.destroy()
                    },
                )
            }
        }
    }
}

private class ForumVerificationClient(private val verification: ForumVerification.Request) :
    WebViewClient() {
    private var failedDocument: String? = null

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        if (view.url == url) failedDocument = null
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        request.isForMainFrame &&
            (request.url.scheme != "https" || request.url.host != ForumUrls.HOST)

    override fun onPageCommitVisible(view: WebView, url: String) {
        inspectPage(view, url)
    }

    override fun onPageFinished(view: WebView, url: String) {
        forumAccessEvent("verification-finished", url)
        inspectPage(view, url, finished = true)
    }

    override fun onReceivedHttpError(
        view: WebView,
        request: WebResourceRequest,
        response: WebResourceResponse,
    ) {
        forumAccessEvent(
            if (request.isForMainFrame) "verification-main-http" else "verification-resource-http",
            request.url.toString(),
            response.statusCode,
        )
        val current = view.url?.takeUnless { it == "about:blank" } ?: verification.url
        if (!request.isForMainFrame || request.url.toString() != current) return
        failedDocument = request.url.toString()
        when (response.statusCode) {
            HttpStatusCode.TooManyRequests.value -> {
                val header =
                    response.responseHeaders
                        ?.entries
                        ?.firstOrNull { it.key.equals("Retry-After", true) }
                        ?.value
                verification.result.completeExceptionally(
                    ForumApiException(
                        ForumFailure.HTTP,
                        "HTTP 429",
                        response.statusCode,
                        retryAfterMillis = retryAfterMillis(header)?.takeIf { it > 0 },
                    ),
                )
            }
            HttpStatusCode.Forbidden.value,
            HttpStatusCode.ServiceUnavailable.value -> Unit
            else -> verification.result.complete(ForumVerification.Outcome.Failed)
        }
    }

    override fun onReceivedError(
        view: WebView,
        request: WebResourceRequest,
        error: WebResourceError,
    ) {
        forumAccessEvent(
            if (request.isForMainFrame) "verification-main-error"
            else "verification-resource-error",
            request.url.toString(),
            error.errorCode,
        )
        if (request.isForMainFrame && request.url.toString() == view.url)
            verification.result.complete(ForumVerification.Outcome.Failed)
    }

    private fun inspectPage(view: WebView, url: String, finished: Boolean = false) {
        val target = url.toHttpUrlOrNull()
        if (view.url != url || target?.host != ForumUrls.HOST) return
        if (target.scheme != "https" || !target.encodedPath.startsWith("/forum/")) return
        view.evaluateJavascript(
            """
            (() => {
                if (document.querySelector('#challenge-running, #challenge-stage, script[src*="/cdn-cgi/challenge-platform/"]') || window._cf_chl_opt) return null;
                const index = document.querySelector('#navstrip') && document.querySelector('[id^="f-"], [id^="fc_"]');
                return !!(index || document.querySelector('#ipbwrapper, [id^=post-main-], .postcontent, .topicwrap, .forumwrap, input[name="captcha-time"], input[name="login"]'));
            })()
            """
                .trimIndent(),
        ) { ready ->
            if (view.url != url || verification.result.isCompleted) return@evaluateJavascript
            if (finished && failedDocument == url && ready == "false") {
                verification.result.complete(ForumVerification.Outcome.Failed)
            } else if (ready == "true") {
                val cookie =
                    CookieManager.getInstance()
                        .getCookie(url)
                        .orEmpty()
                        .split(';')
                        .map(String::trim)
                        .firstOrNull {
                            it.startsWith("cf_clearance=") && it.substringAfter('=').isNotBlank()
                        }
                forumAccessEvent(
                    if (cookie == null) "verification-document-only" else "verification-ready",
                    url,
                )
                verification.result.complete(
                    if (cookie == null) ForumVerification.Outcome.DocumentOnly
                    else ForumVerification.Outcome.Cleared(cookie),
                )
            }
        }
    }
}
