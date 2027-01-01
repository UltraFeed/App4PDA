package io.github.ultrafeed.app4pda.feature.downloads.data

import android.content.Context
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.core.packages.PackageInspector
import io.github.ultrafeed.app4pda.data.database.DownloadRecord
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadFile
import io.github.ultrafeed.app4pda.data.googleplay.PlayDownloadGroup
import io.github.ultrafeed.app4pda.data.googleplay.PlayFileType
import io.github.ultrafeed.app4pda.data.googleplay.unwrapRuStoreApk
import io.github.ultrafeed.app4pda.feature.downloads.DownloadEntry
import java.io.File
import java.io.IOException

/** A listing snapshot, not a promise that files still exist when an action is invoked. */
internal class ReadyDownloads(private val records: DownloadRecords) {
    private data class Stamp<T>(val size: Long, val modified: Long, val metadata: T)

    private data class CachedFile(val stamp: Stamp<DownloadRecord?>, val entry: DownloadEntry)

    private val files = mutableMapOf<String, CachedFile>()
    private val verified = mutableMapOf<String, Stamp<PlayDownloadFile>>()

    fun scan(
        context: Context,
        storage: DownloadsStorage,
        packages: PackageInspector,
        partialPaths: Set<String>,
        completed: Map<String, DownloadRecord>,
    ): List<DownloadEntry> {
        val local =
            storage.completedFiles(partialPaths).mapNotNull { file ->
                cachedFile(packages, file, completed[file.path])
            }
        val deliveries =
            File(storage.directory, ".play")
                .listFiles()
                .orEmpty()
                .mapNotNull(PlayDownloadGroup::read)
        val result =
            local +
                deliveries
                    .filterNot { group ->
                        group.control() in setOf(DeliveryState.CANCELLING, DeliveryState.CORRUPT) ||
                            group.files.any { group.file(it).path in partialPaths }
                    }
                    .flatMap { group -> groupEntries(context, packages, group, completed) }
        files.keys.retainAll(
            local.map { it.path }.toSet() +
                deliveries.flatMap { group -> group.files.map { group.file(it).path } },
        )
        verified.keys.retainAll(
            deliveries
                .flatMap { group ->
                    group.files.map { group.file(it).path }
                }
                .toSet(),
        )
        return result
    }

    private fun cachedFile(
        packages: PackageInspector,
        file: File,
        record: DownloadRecord?,
        integrityVerified: Boolean = false,
        ruStoreCache: File? = null,
    ): DownloadEntry? {
        val stamp = Stamp(file.length(), file.lastModified(), record)
        return try {
            files[file.path]?.takeIf { it.stamp == stamp }?.entry
                ?: run {
                    if (
                        !integrityVerified &&
                            record != null &&
                            !records.verifiedForListing(record, file)
                    )
                        record.verify(file)
                    val entry =
                        if (ruStoreCache == null) readyFile(packages, file, record)
                        else ruStoreMetadata(packages, file, record, ruStoreCache)
                    entry.also {
                        files[file.path] = CachedFile(stamp, it)
                    }
                }
        } catch (_: IllegalStateException) {
            files.remove(file.path)
            null
        }
    }

    private fun ruStoreMetadata(
        packages: PackageInspector,
        file: File,
        record: DownloadRecord?,
        cache: File,
    ): DownloadEntry {
        val target = File.createTempFile("rustore-info-", ".apk", cache)
        try {
            val apk = unwrapRuStoreApk(file, target)
            return readyFile(packages, apk, record)
                .copy(path = file.path, fileName = file.name, totalBytes = file.length())
        } finally {
            target.delete()
        }
    }

    private fun groupEntries(
        context: Context,
        packages: PackageInspector,
        group: PlayDownloadGroup,
        completed: Map<String, DownloadRecord>,
    ): List<DownloadEntry> {
        val parts =
            try {
                group.verifiedFiles { item ->
                    verifyPart(group, item, completed[group.file(item).path])
                }
            } catch (_: IOException) {
                emptyList()
            } catch (_: IllegalStateException) {
                emptyList()
            }
        if (parts.isEmpty()) return emptyList()
        val metadata =
            parts
                .asSequence()
                .filter { (item, _) ->
                    item.type == PlayFileType.BASE || item.type == PlayFileType.APK
                }
                .sortedBy { (item, _) -> item.type != PlayFileType.BASE }
                .mapNotNull { (_, file) ->
                    try {
                        cachedFile(
                            packages,
                            file,
                            completed[file.path],
                            integrityVerified = true,
                            ruStoreCache = if (group.isRuStore) context.cacheDir else null,
                        )
                    } catch (_: IOException) {
                        null
                    }
                }
                .firstOrNull { it.packageName == group.packageName && it.version.isNotBlank() }
        val entry =
            DownloadEntry(
                id = "group:${group.directory.path}",
                path = group.directory.path,
                fileName = group.directory.name,
                title =
                    metadata?.title?.takeIf { it != group.packageName && it != metadata.fileName }
                        ?: packages.getApplicationName(group.packageName).ifBlank {
                            group.packageName
                        },
                packageName = group.packageName,
                version =
                    metadata?.version?.takeIf(String::isNotBlank) ?: group.versionCode.toString(),
                totalBytes = parts.sumOf { (_, file) -> file.length() },
                group = true,
                createdAt =
                    parts.maxOfOrNull { (_, file) ->
                        completed[file.path]?.createdAt ?: file.lastModified()
                    } ?: group.directory.lastModified(),
            )
        return listOf(entry) +
            parts
                .filter { (item, _) ->
                    item.type == PlayFileType.OBB || item.type == PlayFileType.PATCH
                }
                .map { (_, file) -> expansionEntry(context, file, completed[file.path]) }
    }

    private fun verifyPart(
        group: PlayDownloadGroup,
        item: PlayDownloadFile,
        record: DownloadRecord?,
    ) {
        val file = group.file(item)
        val stamp = Stamp(file.length(), file.lastModified(), item)
        if (!file.isFile || verified[file.path] != stamp) {
            verified.remove(file.path)
            val matching = record?.takeIf {
                it.expectedBytes == item.size &&
                    it.checksum == item.checksum &&
                    (it.source == "rustore") == group.isRuStore
            }
            val sameAlgorithm = group.isRuStore || matching?.usesSha1 == item.sha256.isBlank()
            if (matching == null || !sameAlgorithm || !records.verifiedForListing(matching, file))
                group.verify(item)
            verified[file.path] = stamp
        }
    }

    private fun expansionEntry(context: Context, file: File, record: DownloadRecord?) =
        DownloadEntry(
            id = "file:${record?.url ?: file.path}",
            path = file.path,
            fileName = file.name,
            title = file.name,
            totalBytes = file.length(),
            createdAt = record?.createdAt ?: file.lastModified(),
            note = context.getString(R.string.play_obb),
            expansion = true,
        )
}

internal fun readyFile(
    packages: PackageInspector,
    file: File,
    record: DownloadRecord?,
): DownloadEntry {
    val info =
        if (file.extension.equals("apk", true)) packages.artifacts.readApk(file.absolutePath, 0)
        else null
    info?.applicationInfo?.apply {
        sourceDir = file.absolutePath
        publicSourceDir = file.absolutePath
    }
    return DownloadEntry(
        "file:${record?.url ?: file.absolutePath}",
        file.absolutePath,
        file.name,
        info
            ?.let { packages.artifacts.getApkApplicationName(it, file.absolutePath) }
            .orEmpty()
            .ifBlank { file.name },
        info?.packageName.orEmpty(),
        info?.versionName.orEmpty(),
        totalBytes = file.length(),
        topicId = record?.topicId ?: 0,
        createdAt = record?.createdAt ?: file.lastModified(),
    )
}
