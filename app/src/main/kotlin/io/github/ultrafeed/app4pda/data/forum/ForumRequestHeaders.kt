package io.github.ultrafeed.app4pda.data.forum

import android.content.Context
import android.webkit.WebSettings
import io.github.ultrafeed.app4pda.core.network.ForumHttpResponse
import io.ktor.http.HttpStatusCode
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup

/** The installed engine's real UA; no desktop impersonation or configurable obsolete agent. */
internal fun forumUserAgent(context: Context): String =
    WebSettings.getDefaultUserAgent(context.applicationContext)

internal fun forumSessionCookies(value: String): String =
    value
        .split(';')
        .mapNotNull {
            val name = it.trim().substringBefore('=')
            if (!it.contains('=') || name.startsWith("cf_", true) || name.startsWith("__cf", true))
                null
            else it.trim()
        }
        .joinToString("; ")

/** A rejected search session redirects to the same URL while expiring both login cookies. */
internal fun ForumHttpResponse.rejectsSearchSession(): Boolean {
    val location = headers["Location"]
    if (code != HttpStatusCode.Found.value || location == null) return false
    val current = url.toString().toHttpUrl()
    return current.host == ForumUrls.HOST &&
        current.resolve(location) == current &&
        expiresLoginCookies()
}

private fun ForumHttpResponse.expiresLoginCookies(): Boolean {
    val current = url.toString().toHttpUrl()
    val now = System.currentTimeMillis()
    val expired =
        headers
            .getAll("Set-Cookie")
            .orEmpty()
            .mapNotNull { Cookie.parse(current, it) }
            .filter { it.expiresAt <= now }
            .map { it.name }
    return "member_id" in expired && "pass_hash" in expired
}

internal fun isForumChallenge(mitigated: String?, html: String): Boolean {
    if (mitigated.equals("challenge", true)) return true
    val document = Jsoup.parse(html)
    return document.selectFirst("[id^=post-main-]") == null &&
        (document.select("script").any { it.data().contains("_cf_chl_opt") } ||
            document.selectFirst(
                "#challenge-running, #challenge-stage, script[src*=/cdn-cgi/challenge-platform/]",
            ) != null)
}
