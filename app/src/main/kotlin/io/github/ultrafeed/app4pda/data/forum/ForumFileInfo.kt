package io.github.ultrafeed.app4pda.data.forum

class ForumFileInfo(
    url: String,
    val topicId: Int,
    val displaySize: String = "",
    val downloadCount: String = "",
) {
    val downloadUrl = ForumUrls.normalize(url)
    val fileId = DownloadLinks.fileIdOrChecksum(downloadUrl, "/forum/dl/post/", "/")
    val fileName: String
        get() = DownloadLinks.fileName(downloadUrl)
}
