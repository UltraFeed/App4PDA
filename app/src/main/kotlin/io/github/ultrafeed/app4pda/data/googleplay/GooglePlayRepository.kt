package io.github.ultrafeed.app4pda.data.googleplay

import co.touchlab.kermit.Logger
import com.aurora.gplayapi.PlayClient
import com.aurora.gplayapi.PlayException
import com.aurora.gplayapi.model.App
import com.aurora.gplayapi.model.AppFile
import com.aurora.gplayapi.model.Delivery
import com.aurora.gplayapi.model.ItemFields
import com.aurora.gplayapi.model.Restriction
import io.github.ultrafeed.app4pda.core.AppPolicy
import io.github.ultrafeed.app4pda.core.network.SharedRequests
import io.github.ultrafeed.app4pda.core.network.SourceHttpException
import io.github.ultrafeed.app4pda.core.network.StoreReleaseChanged
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

class GooglePlayRepository
internal constructor(
    private val sessions: AnonymousPlaySessionProvider,
    private val pageCache: PlayPageCache,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutableStatus = MutableStateFlow(PlaySourceStatus())
    val status: StateFlow<PlaySourceStatus> = mutableStatus

    fun requestLocale(): Locale = sessions.requestLocale()

    private suspend fun <T> request(locale: Locale, operation: suspend (PlayClient) -> T): T =
        withContext(ioDispatcher) {
            try {
                val result =
                    try {
                        sessions.execute(locale, operation)
                    } catch (failure: PlayException) {
                        logPlayFailure(locale, failure)
                        throw failure.asSourceFailure()
                    }
                currentCoroutineContext().ensureActive()
                mutableStatus.value = PlaySourceStatus(true)
                result
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                logPlayFailure(locale, error)
                mutableStatus.value =
                    PlaySourceStatus(problem = error.message ?: "Google Play unavailable")
                throw error
            } catch (error: IllegalArgumentException) {
                currentCoroutineContext().ensureActive()
                logPlayFailure(locale, error)
                mutableStatus.value =
                    PlaySourceStatus(problem = error.message ?: "Google Play unavailable")
                throw error
            }
        }

    private val pageRequests =
        SharedRequests<
            Pair<String, String>,
            PlayAppDetails,
        >()

    suspend fun cachedDetails(
        packageName: String,
        language: String = requestLocale().toLanguageTag(),
    ): PlayAppDetails? = if (packageName.isBlank()) null else pageCache.read(packageName, language)

    suspend fun details(packageName: String): PlayAppDetails = details(packageName, requestLocale())

    private suspend fun details(packageName: String, locale: Locale): PlayAppDetails =
        pageRequests.await(packageName to locale.toLanguageTag()) {
            fetchDetails(packageName, locale)
        }

    private suspend fun fetchDetails(
        packageName: String,
        locale: Locale,
    ): PlayAppDetails {
        val revision = pageCache.revision()
        return try {
            val requested = requestDetails(packageName, locale)
            val details =
                if (locale.language != "en" && requested.description.isBlank()) {
                    englishDescription(requested, revision, locale)
                } else requested
            requireCurrentLanguage(locale)
            if (!pageCache.save(details, locale.toLanguageTag(), revision))
                return currentDetails(packageName, locale)
            requireCurrentLanguage(locale)
            details
        } catch (failure: PlaySourceException.NotFound) {
            requireCurrentLanguage(locale)
            if (pageCache.remove(packageName, revision)) throw failure
            currentDetails(packageName, locale)
        }
    }

    // The single-item overload turns an empty successful response into NotFound.
    private suspend fun requestDetails(packageName: String, locale: Locale): PlayAppDetails =
        request(locale) { client ->
            val matches =
                client.loggedDetails(listOf(packageName), locale).filter {
                    it.packageName == packageName
                }
            require(matches.size <= 1) { "Duplicate Google Play item" }
            matches.firstOrNull()?.toPlayDetails()
        } ?: throw PlaySourceException.MissingItem()

    private suspend fun englishDescription(
        requested: PlayAppDetails,
        revision: Long,
        locale: Locale,
    ): PlayAppDetails =
        try {
            val english = requestDetails(requested.release.packageName, Locale.ENGLISH)
            if (requestLocale() == locale) pageCache.save(english, "en", revision)
            requested.copy(description = english.description, changes = english.changes)
        } catch (failure: IOException) {
            Logger.w(
                tag = "GooglePlay",
                messageString = "English description unavailable",
                throwable = failure,
            )
            requested
        } catch (failure: IllegalArgumentException) {
            Logger.w(
                tag = "GooglePlay",
                messageString = "Invalid English description",
                throwable = failure,
            )
            requested
        }

    private val versionRequests = SharedRequests<Pair<List<String>, String>, MarketBatch>()

    suspend fun versions(packages: List<String>): MarketBatch {
        val locale = requestLocale()
        val names = packages.distinct()
        return versionRequests.await(names.sorted() to locale.toLanguageTag()) {
            fetchVersions(names, locale)
        }
    }

    private suspend fun fetchVersions(packages: List<String>, locale: Locale): MarketBatch {
        val revision = pageCache.revision()
        val startedAt = System.currentTimeMillis()
        val unresolved = mutableSetOf<String>()
        val items = mutableListOf<PlayAppDetails>()
        val errors = mutableListOf<String>()
        var failure: Exception? = null
        for (chunk in packages.chunked(AppPolicy.PLAY_BATCH_SIZE)) {
            try {
                val found =
                    request(locale) { client ->
                        client.loggedDetails(chunk, locale).map(App::toPlayDetails)
                    }
                requireCurrentLanguage(locale)
                val matched = found.filter { it.release.packageName in chunk }
                unresolved += chunk - matched.map { it.release.packageName }.toSet()
                for (item in matched) {
                    if (pageCache.save(item, locale.toLanguageTag(), revision)) items += item
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: PlaySourceException.RateLimited) {
                failure = error
                errors += error.message.orEmpty()
                break
            } catch (error: IOException) {
                if (failure == null) failure = error
                errors += error.message ?: "Google Play unavailable"
            } catch (error: IllegalArgumentException) {
                if (failure == null) failure = error
                errors += error.message ?: "Google Play unavailable"
            }
        }
        requireCurrentLanguage(locale)
        return MarketBatch(items, errors, unresolved, startedAt, failure)
    }

    suspend fun prepareDelivery(packageName: String): PlayDelivery {
        val locale = requestLocale()
        val app = details(packageName, locale)
        if (!app.free) throw PlaySourceException.Paid()
        if (app.restricted) throw PlaySourceException.Restricted()
        val delivery =
            request(locale) { client ->
                client.delivery.resolveDelivery(
                    packageName = packageName,
                    versionCode = app.release.versionCode,
                    offerType = app.offerType,
                    patchFormats = emptyList(),
                )
            }
        return delivery.toPlayDelivery(app.release)
    }
}

private suspend fun GooglePlayRepository.currentDetails(
    pack: String,
    locale: Locale,
): PlayAppDetails {
    val latest = cachedDetails(pack, locale.toLanguageTag())
    requireCurrentLanguage(locale)
    return latest ?: throw CancellationException("Play response superseded")
}

private fun GooglePlayRepository.requireCurrentLanguage(locale: Locale) {
    if (requestLocale() != locale) throw CancellationException("Play language changed")
}

// Bound a single Play details batch while retaining per-package outcomes.

internal fun App.toPlayDetails() =
    PlayAppDetails(
        PlayRelease(packageName, versionName, versionCode),
        displayName,
        description,
        changes,
        screenshots.map { it.url },
        isFree,
        restriction != Restriction.AVAILABLE,
        offerType,
        size,
    )

internal fun Delivery.toPlayDelivery(release: PlayRelease): PlayDelivery {
    val problem =
        when {
            versionCode != 0L && versionCode != release.versionCode -> throw StoreReleaseChanged()
            encryption != null -> "Google Play delivery needs unsupported encryption"
            files.none { it.type == AppFile.Type.BASE } -> "Google Play delivery has no base APK"
            else -> null
        }
    if (problem != null) throw PlaySourceException.Unavailable(problem)
    return PlayDelivery(release, files.map(AppFile::toDownloadFile))
}

private fun AppFile.toDownloadFile() =
    PlayDownloadFile(
        name,
        url,
        size,
        when (type) {
            AppFile.Type.BASE -> PlayFileType.BASE
            AppFile.Type.SPLIT -> PlayFileType.SPLIT
            AppFile.Type.OBB -> PlayFileType.OBB
            AppFile.Type.PATCH -> PlayFileType.PATCH
        },
        sha256,
        sha1,
    )

private fun logPlayFailure(locale: Locale, failure: Throwable) {
    val chain =
        generateSequence(failure) { it.cause }
            .take(8)
            .joinToString(" → ") { it.javaClass.simpleName }
    Logger.w(
        "locale=${locale.toLanguageTag()} failure=$chain origin=${failure.stackTrace.firstOrNull()}",
        tag = "GooglePlay",
    )
}

private suspend fun PlayClient.loggedDetails(packages: List<String>, locale: Locale): List<App> {
    val label = "details locale=${locale.toLanguageTag()} requested=$packages"
    Logger.d(label, tag = "GooglePlay")
    val items = apps.details(packages, ItemFields.FULL)
    val missing = packages - items.map { it.packageName }.toSet()
    val result = items.joinToString { "${it.packageName}:${it.versionCode}(${it.restriction})" }
    Logger.d("$label returned=[$result] missing=$missing", tag = "GooglePlay")
    return items
}

internal fun PlayException.asSourceFailure(): IOException =
    when (this) {
        is PlayException.NotFound -> PlaySourceException.NotFound()
        is PlayException.Unauthorized -> PlaySourceException.Authentication()
        is PlayException.AppNotPurchased,
        is PlayException.AppNotSupported,
        is PlayException.RequiresAccount -> PlaySourceException.Restricted()
        is PlayException.RateLimited -> PlaySourceException.RateLimited()

        is PlayException.ServerError -> SourceHttpException(code)
        is PlayException.AppRemoved,
        is PlayException.NoFilesAvailable,
        is PlayException.Unknown ->
            PlaySourceException.Unavailable(
                "Google Play request failed",
            )
    }.also { it.initCause(this) }
