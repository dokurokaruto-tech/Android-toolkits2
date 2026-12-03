package com.example.kennys_dokidoki_wallpaper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Google Drive 公開リンクのフォルダ一覧取得とファイルダウンロードを担うドライバ層。
 */
object GoogleDriveClient {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val BUFFER_SIZE = 16 * 1024
    private const val MAX_REDIRECTS = 6
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    suspend fun fetchFolderListing(folderId: String): DriveFolderListing = withContext(Dispatchers.IO) {
        val url = MusicDrivePolicy.embeddedFolderUrl(folderId)
        val connection = openFollowingRedirects(url)
        try {
            val code = connection.responseCode
            val finalHost = connection.url?.host.orEmpty()
            if (finalHost.contains("accounts.google.com") || code == HttpURLConnection.HTTP_UNAUTHORIZED || code == HttpURLConnection.HTTP_FORBIDDEN) {
                throw IOException("フォルダが非公開です。Google Driveの共有設定を「リンクを知っている全員」にしてください。")
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("Google Drive フォルダの取得に失敗しました (HTTP $code)")
            }
            val html = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (html.contains("accounts.google.com/ServiceLogin", ignoreCase = true)) {
                throw IOException("フォルダが非公開です。Google Driveの共有設定を「リンクを知っている全員」にしてください。")
            }
            MusicDrivePolicy.parseEmbeddedFolderHtml(folderId, html)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun downloadFile(
        fileId: String,
        destFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val initialUrl = MusicDrivePolicy.directDownloadUrl(fileId)
        val result = streamToTempFile(initialUrl, fileId, destFile, onProgress)
        if (result != null) {
            return@withContext result
        }
        throw IOException("ファイルをダウンロードできませんでした。共有設定を確認してください。")
    }

    private fun streamToTempFile(
        downloadUrl: String,
        fileId: String,
        destFile: File,
        onProgress: (Long, Long) -> Unit,
        allowConfirmRetry: Boolean = true
    ): File? {
        val connection = openFollowingRedirects(downloadUrl)
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("ダウンロード失敗 (HTTP $code)")
            }
            val contentType = connection.contentType.orEmpty().lowercase()
            if (contentType.startsWith("text/html")) {
                val html = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                if (allowConfirmRetry) {
                    val confirmUrl = MusicDrivePolicy.extractConfirmDownloadUrl(html, fileId)
                    if (confirmUrl != null) {
                        return streamToTempFile(confirmUrl, fileId, destFile, onProgress, allowConfirmRetry = false)
                    }
                }
                throw IOException("ファイルが非公開かダウンロード制限に達しています。")
            }

            val parent = destFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val partFile = File(parent, "${destFile.name}.part")
            val totalBytes = connection.contentLengthLong
            var copied = 0L

            BufferedInputStream(connection.inputStream, BUFFER_SIZE).use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) {
                            break
                        }
                        output.write(buffer, 0, read)
                        copied += read
                        onProgress(copied, totalBytes)
                    }
                    output.flush()
                }
            }

            if (copied <= 0L) {
                partFile.delete()
                throw IOException("空のファイルが返されました。")
            }
            if (destFile.exists()) {
                destFile.delete()
            }
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
            return destFile
        } finally {
            connection.disconnect()
        }
    }

    private fun openFollowingRedirects(startUrl: String): HttpURLConnection {
        var currentUrl = startUrl
        var cookieHeader: String? = null

        for (step in 0 until MAX_REDIRECTS) {
            val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept-Language", "ja,en-US;q=0.9,en;q=0.8")
                if (!cookieHeader.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookieHeader)
                }
            }
            val code = connection.responseCode
            val cookies = connection.headerFields["Set-Cookie"]
                ?.mapNotNull { it.substringBefore(';').trim().takeIf(String::isNotEmpty) }
                ?.joinToString("; ")
            if (!cookies.isNullOrBlank()) {
                cookieHeader = if (cookieHeader.isNullOrBlank()) cookies else "$cookieHeader; $cookies"
            }

            val isRedirect = code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            if (!isRedirect) {
                return connection
            }
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            if (location.isNullOrBlank()) {
                throw IOException("リダイレクト先が不明です。")
            }
            currentUrl = URL(URL(currentUrl), location).toString()
        }
        throw IOException("リダイレクト回数が上限を超えました。")
    }
}
