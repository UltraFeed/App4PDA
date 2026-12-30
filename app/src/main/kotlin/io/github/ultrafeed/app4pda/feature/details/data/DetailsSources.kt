package io.github.ultrafeed.app4pda.feature.details.data

import android.content.Context
import androidx.core.text.htmlEncode
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.core.formatting.DisplayFormats
import io.github.ultrafeed.app4pda.core.network.SourceProblem
import io.github.ultrafeed.app4pda.data.forum.ForumDocumentParser
import io.github.ultrafeed.app4pda.data.forum.ForumInfo
import io.github.ultrafeed.app4pda.data.googleplay.PlayAppDetails
import io.github.ultrafeed.app4pda.data.rustore.RuStoreDetails
import io.github.ultrafeed.app4pda.feature.details.DetailsFile
import io.github.ultrafeed.app4pda.feature.details.DetailsSection
import io.github.ultrafeed.app4pda.feature.downloads.ForumFileFormatter

internal fun forumFiles(context: Context, info: ForumInfo?): List<DetailsFile> {
    val file =
        info?.files?.firstOrNull { it.fileName.endsWith(".apk", ignoreCase = true) }
            ?: return emptyList()
    return listOf(
        DetailsFile(
            id = "forum:${file.fileId}:${file.downloadUrl}",
            name = file.fileName,
            version = "",
            size = file.displaySize,
            url = file.downloadUrl,
            topicId = file.topicId,
            postId = 0,
            details = ForumFileFormatter.describe(file, context),
        ),
    )
}

internal fun playSection(context: Context, info: PlayAppDetails): DetailsSection {
    return DetailsSection(
        context.getString(R.string.source_google_play),
        ForumDocumentParser.parse(
            info.description +
                "<br><br>" +
                info.changes +
                "<br><br>" +
                (if (!info.free)
                        context.getString(
                            R.string.play_paid,
                        )
                    else if (info.restricted) context.getString(R.string.play_restricted) else "")
                    .htmlEncode(),
            baseUrl = "https://play.google.com/",
        ),
        screenshots = info.screenshots.map { it.playScreenshot("s0") },
        screenshotPreviews = info.screenshots.map { it.playScreenshot("s768") },
    )
}

private val playImage = Regex("""(https://play-lh\.googleusercontent\.com/[\w-]+)(?:=[\w-]+)?""")

private fun String.playScreenshot(size: String): String =
    playImage.matchEntire(this)?.let { "${it.groupValues[1]}=$size" } ?: this

/** Refreshing a topic must not temporarily remove already confirmed store pages. */
internal fun LoadedDetails.withPreviousStores(
    previous: LoadedDetails?,
    language: String,
): LoadedDetails {
    val retained =
        previous?.takeIf {
            it.data.topicId == data.topicId && it.data.packageName == data.packageName
        } ?: return this
    val play =
        data.market
            ?: retained.data.market?.takeIf {
                !it.error && retained.context.playLanguage == language
            }
    val store = data.ruStore ?: retained.data.ruStore?.takeIf { !it.error }
    val previousPlay = data.market == null && play != null
    val previousStore = data.ruStore == null && store != null
    return copy(
        data =
            data.copy(
                market = play,
                ruStore = store,
                files =
                    (data.files +
                            retained.data.files.filter {
                                (it.market && previousPlay) || (it.ruStore && previousStore)
                            })
                        .distinctBy { it.id },
            ),
        context =
            context.copy(
                playPackage =
                    (context.playPackage ?: retained.context.playPackage).takeIf { play != null },
                playLanguage = language.takeIf { play != null }.orEmpty(),
            ),
    )
}

internal fun ruStoreSection(context: Context, info: RuStoreDetails) =
    DetailsSection(
        context.getString(R.string.source_rustore),
        info.fullDescription.htmlEncode().replace("\n", "<br>") +
            "<br><br>" +
            info.whatsNew.htmlEncode().replace("\n", "<br>"),
        info.fileUrls.filter { it.type == "SCREENSHOT" }.sortedBy { it.ordinal }.map { it.fileUrl },
    )

internal fun LoadedDetails.withStorePages(
    context: Context,
    play: PlayAppDetails?,
    ruStore: RuStoreDetails?,
    language: String,
): LoadedDetails {
    val loaded = this
    val files = loaded.data.files.toMutableList()
    play?.let { playFile(context, it)?.let(files::add) }
    ruStore?.let { files += ruStoreFile(context, it) }
    return loaded.copy(
        data =
            loaded.data.copy(
                market = play?.let { playSection(context, it) },
                ruStore = ruStore?.let { ruStoreSection(context, it) },
                files = files,
            ),
        context =
            loaded.context.copy(
                playPackage = play?.release?.packageName,
                playLanguage = play?.let { language }.orEmpty(),
            ),
    )
}

internal fun playFile(
    context: Context,
    play: PlayAppDetails,
): DetailsFile? =
    if (!play.free || play.restricted) null
    else
        DetailsFile(
            "market",
            play.name,
            play.release.versionName,
            play.size
                .takeIf { it > 0 }
                ?.let {
                    DisplayFormats.fileSize(context, it)
                }
                .orEmpty(),
            "",
            0,
            0,
            play.name,
            market = true,
            packageName = play.release.packageName,
            versionCode = play.release.versionCode,
        )

internal fun ruStoreFile(
    context: Context,
    ruStore: RuStoreDetails,
): DetailsFile =
    DetailsFile(
        "rustore",
        ruStore.appName,
        ruStore.versionName,
        ruStore.fileSize
            .takeIf { it > 0 }
            ?.let {
                DisplayFormats.fileSize(context, it)
            }
            .orEmpty(),
        "",
        0,
        0,
        ruStore.appName,
        ruStore = true,
        packageName = ruStore.packageName,
        versionCode = ruStore.versionCode,
    )

internal fun Context.failedStoreSection(
    title: String,
    previous: DetailsSection?,
    failure: Throwable,
): DetailsSection {
    val problem = SourceProblem.from(this, title, failure)
    return previous?.copy(problem = problem)
        ?: DetailsSection(
            title,
            "",
            error = true,
            problem = problem,
        )
}
