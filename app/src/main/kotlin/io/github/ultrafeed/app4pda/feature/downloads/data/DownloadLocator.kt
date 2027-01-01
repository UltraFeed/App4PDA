package io.github.ultrafeed.app4pda.feature.downloads.data

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.net.toUri
import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.core.network.readForumResponse
import io.github.ultrafeed.app4pda.data.database.DownloadRecord
import io.github.ultrafeed.app4pda.data.forum.ForumRequests
import io.github.ultrafeed.app4pda.data.forum.ForumUrls
import io.github.ultrafeed.app4pda.data.forum.forumSessionCookies
import io.github.ultrafeed.app4pda.data.forum.forumUserAgent
import io.github.ultrafeed.app4pda.data.forum.isForumHost
import io.github.ultrafeed.app4pda.data.forum.validateForumResponse
import io.github.ultrafeed.app4pda.data.googleplay.GooglePlayRepository
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadFile
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadGroup
import io.github.ultrafeed.app4pda.data.googleplay.PlayFileType
import io.github.ultrafeed.app4pda.data.preferences.AppSettings
import io.github.ultrafeed.app4pda.data.rustore.RuStoreRepository
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import okhttp3.OkHttpClient

internal class StoreDelivery(
    val packageName: String,
    val version: Long,
    val files: List<PlayDownloadFile>,
    val source: String,
)

/** Renew only the originally selected store version and part, never a newer replacement. */
class DownloadLocator(
    private val context: Context,
    private val play: GooglePlayRepository,
    private val ruStore: RuStoreRepository,
    private val settings: AppSettings,
    private val pages: io.ktor.client.HttpClient,
    private val requests: ForumRequests,
) {
    internal suspend fun requireForumSession() {
        check(settings.awaitReady().session.authenticated) { "Forum sign-in required" }
    }

    internal suspend fun refreshRelease(pack: String, ruStoreSource: Boolean): StorePrompt =
        if (ruStoreSource) {
            val info = ruStore.details(pack, refresh = true)
            StorePrompt(pack, true, info.versionCode, info.versionName)
        } else {
            val app = play.details(pack)
            StorePrompt(pack, false, app.release.versionCode, app.release.versionName)
        }

    internal suspend fun prepareStore(pack: String, fromRuStore: Boolean): StoreDelivery {
        if (!fromRuStore) {
            val delivery = play.prepareDelivery(pack)
            return StoreDelivery(
                delivery.release.packageName,
                delivery.release.versionCode,
                delivery.files,
                "play",
            )
        }

        val installed =
            try {
                context.packageManager.getPackageInfo(pack, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        val (info, parts) =
            ruStore.download(
                pack,
                context.resources.displayMetrics.densityDpi,
                !installed,
            )
        val files = parts.mapIndexed { index, part ->
            PlayDownloadFile(
                "part-$index.apk",
                part.url,
                part.size,
                PlayFileType.APK,
                part.hash,
                "",
            )
        }
        return StoreDelivery(info.packageName, info.versionCode, files, "rustore")
    }

    internal suspend fun renewGroup(group: PlayDownloadGroup): List<PlayDownloadFile> {
        val delivery = prepareStore(group.packageName, group.isRuStore)
        check(
            delivery.version == group.versionCode &&
                delivery.packageName == group.packageName &&
                delivery.files.size == group.files.size,
        ) {
            "Selected delivery changed"
        }
        val remaining = delivery.files.toMutableList()
        return group.files.map { part ->
            val match =
                remaining.firstOrNull {
                    it.type == part.type &&
                        (part.size <= 0 || it.size == part.size) &&
                        (part.checksum.isBlank() || part.checksum == it.checksum) &&
                        ((group.isRuStore && part.checksum.isNotBlank()) || it.name == part.name)
                } ?: error("Selected part changed")
            remaining.remove(match)
            part.copy(url = match.url)
        }
    }

    internal suspend fun renew(
        row: DownloadRecord,
    ): String {
        return when (row.source) {
            "play" -> {
                val delivery = play.prepareDelivery(row.packageName)
                check(delivery.release.versionCode == row.versionCode) {
                    "Selected version changed"
                }
                delivery.files
                    .firstOrNull {
                        it.name == row.partName &&
                            (row.checksum.isBlank() || it.checksum == row.checksum)
                    }
                    ?.url ?: error("Selected part missing")
            }

            "rustore" -> {
                val (info, files) =
                    ruStore.download(
                        row.packageName,
                        context.resources.displayMetrics.densityDpi,
                        false,
                    )
                check(info.versionCode == row.versionCode) {
                    "Selected version changed"
                }
                val part =
                    if (row.checksum.isNotBlank()) files.firstOrNull { it.hash == row.checksum }
                    else files.getOrNull(row.partIndex)
                checkNotNull(part).also { check(it.size == row.expectedBytes) }.url
            }

            else -> {
                check(row.locator.isNotBlank()) { "Fresh download link required" }
                row.locator
            }
        }
    }

    internal suspend fun resolve(http: OkHttpClient, url: String): TransferUrl {
        val uri = url.toUri()
        require(uri.scheme == "https") { "HTTPS download required" }
        return if (isForumHost(uri.host.orEmpty())) publicUrl(url)
        else TransferUrl(url, http.supportsResume(url))
    }

    /** Resolve public file URLs without exporting account cookies to the transfer engine. */
    private suspend fun publicUrl(url: String): TransferUrl {
        val current = ForumUrls.normalize(url).toUri()
        require(current.scheme == "https") { "HTTPS download required" }
        val session = settings.awaitReady().session
        val publicHeaders =
            mapOf("User-Agent" to forumUserAgent(context), "Accept-Encoding" to "identity")
        val headers = publicHeaders.toMutableMap()
        if (isForumHost(current.host.orEmpty()) && session.cookies.isNotBlank())
            headers["Cookie"] = forumSessionCookies(session.cookies)
        val response =
            requests.execute(true, current.toString()) {
                pages
                    .readForumResponse(
                        "$current",
                        HttpMethod.Head,
                        headers,
                        maxRedirects = AppPolicy.FILE_REDIRECT_LIMIT,
                    )
                    .also { if (isForumHost(it.url.host)) context.validateForumResponse(it) }
            }
        check(response.code in HttpStatusCode.OK.value until HttpStatusCode.MultipleChoices.value) {
            "Download unavailable"
        }
        // Require public access before handing the URL to the cookie-free transfer engine.
        val public =
            if (isForumHost(response.url.host))
                requests.execute(true, response.url.toString()) {
                    pages
                        .readForumResponse(
                            response.url.toString(),
                            HttpMethod.Head,
                            publicHeaders,
                            maxRedirects = 0,
                        )
                        .also { context.validateForumResponse(it) }
                }
            else
                pages.readForumResponse(
                    response.url.toString(),
                    HttpMethod.Head,
                    publicHeaders,
                    maxRedirects = 0,
                )
        check(public.code in HttpStatusCode.OK.value until HttpStatusCode.MultipleChoices.value) {
            "A public download URL is required"
        }
        return TransferUrl(
            response.url.toString(),
            supportsRanges(public.headers["Accept-Ranges"], public.headers["Content-Length"]),
        )
    }
}
