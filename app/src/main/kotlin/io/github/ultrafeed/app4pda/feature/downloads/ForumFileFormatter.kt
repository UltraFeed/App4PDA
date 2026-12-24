package io.github.ultrafeed.app4pda.feature.downloads

import android.content.Context
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.data.forum.ForumFileInfo

object ForumFileFormatter {
    fun describe(file: ForumFileInfo, context: Context): String = buildString {
        fun line(label: Int, value: String) {
            if (value.isNotBlank())
                append(context.getString(label)).append(": ").append(value).append('\n')
        }
        line(R.string.info_filename, file.fileName)
        line(R.string.info_size, file.displaySize)
        if (file.downloadCount.isNotBlank())
            append(context.getString(R.string.downloads_count, file.downloadCount))
    }
        .trim()
}
