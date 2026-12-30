package io.github.ultrafeed.app4pda.data.forum

import androidx.core.net.toUri
import co.touchlab.kermit.Logger
import io.github.ultrafeed.app4pda.core.logHttp
import io.github.ultrafeed.app4pda.core.network.ForumHttpResponse
import io.github.ultrafeed.app4pda.core.network.ForumReadException
import io.github.ultrafeed.app4pda.core.network.ForumRedirectException
import java.io.IOException

internal fun forumTransportFailure(url: String, reason: ForumFailure, error: IOException) {
    val causes = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
    val root = causes.last()
    val detail =
        when {
            error is ForumRedirectException -> error.message
            root.message in
                setOf(
                    "Canceled",
                    "Socket closed",
                    "Connection reset",
                    "unexpected end of stream",
                    "timeout",
                ) -> root.message
            else ->
                root.stackTrace.firstOrNull()?.let {
                    "${it.className}.${it.methodName}:${it.lineNumber}"
                }
        }
    val chain = causes.joinToString(" -> ") { it.javaClass.name }
    Logger.w(
        tag = "ForumAccess",
        throwable = error,
        messageString =
            "topic=${topicNumber(url)} stage=$reason status=${(error as? ForumReadException)?.status} cause=$chain detail=$detail",
    )
}

internal fun forumHttpEvent(original: String, response: ForumHttpResponse, session: Boolean) {
    val requested = topicNumber(original)
    val redirect =
        if (requested.isNotEmpty() && requested != topicNumber(response.url.toString()))
            " · from=$requested"
        else ""
    forumAccessEvent(
        "session=$session$redirect",
        response.url.toString(),
        response.code,
    )
}

internal fun topicNumber(url: String?): String {
    val uri = url?.toUri()?.takeIf { it.isHierarchical } ?: return ""
    return (uri.getQueryParameter("showtopic")
            ?: Regex("""^t(\d+)(?:-\d+)?\.html(?:&|$)""")
                .find(uri.encodedQuery.orEmpty())
                ?.groupValues
                ?.get(1))
        ?.toLongOrNull()
        ?.toString()
        .orEmpty()
}

/** Only fixed event names, route categories and numeric codes. Never HTML, headers or queries. */
internal fun forumAccessEvent(
    event: String,
    url: String? = null,
    code: Int? = null,
) {
    val uri = url?.toUri()?.takeIf { it.isHierarchical }
    val route =
        when {
            uri == null -> ""
            uri.path?.startsWith("/cdn-cgi/") == true -> {
                val operation =
                    Regex(
                            "/(orchestrate/(?:chl_page|managed|jsch|turnstile)/v[0-9]+|flow|pat)(?:/|$)",
                        )
                        .find(uri.path.orEmpty())
                        ?.groupValues
                        ?.get(1)
                "challenge-platform/${operation ?: "other"}"
            }

            uri.path == "/forum/index.php" -> "forum-index"
            uri.path == "/forum/lofiversion/index.php" -> "forum-lofiversion"
            else -> "resource"
        }
    val message = buildString {
        append(event)
        if (route.isNotEmpty()) append(" · $route")
        topicNumber(url).takeIf { it.isNotEmpty() }?.let { append(" · topic=$it") }
    }
    if (code != null) logHttp("ForumAccess", code, message)
    else Logger.d(message, tag = "ForumAccess")
}
