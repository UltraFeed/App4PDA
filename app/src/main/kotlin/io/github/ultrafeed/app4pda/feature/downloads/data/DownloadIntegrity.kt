package io.github.ultrafeed.app4pda.feature.downloads.data

import io.github.ultrafeed.app4pda.core.files.verifyFile
import io.github.ultrafeed.app4pda.core.files.verifyRuStoreFile
import io.github.ultrafeed.app4pda.data.database.DownloadRecord
import java.io.File

internal val DownloadRecord.usesSha1: Boolean
    get() = checksum.matches(Regex("[a-fA-F0-9]{40}")) || checksum.trimEnd('=').length == 27

internal fun DownloadRecord.verify(file: File) {
    if (source == "rustore") {
        verifyRuStoreFile(file, expectedBytes, checksum)
        return
    }
    verifyFile(file, expectedBytes, checksum, sha256 = !usesSha1)
}
