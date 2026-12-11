package com.example.kennys_dokidoki_wallpaper

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

enum class VaultMediaCategory(val wireName: String) {
    IMAGES("images"),
    THUMBNAILS("thumbnails"),
    DIARY("diary")
}

data class DriveDirectSession(
    val accessToken: String,
    val folderIds: Map<VaultMediaCategory, String>,
    val expiresAtMs: Long
) {
    fun isExpired(): Boolean = System.currentTimeMillis() >= expiresAtMs
}

data class RemoteDriveFileInfo(
    val fileId: String,
    val modifiedTimeMs: Long
)

data class DriveFileMeta(
    val id: String,
    val name: String,
    val md5Checksum: String,
    val sizeBytes: Long,
    val modifiedTimeMs: Long = 0L
)

/**
 * Google Drive 公開リンクのフォルダ一覧取得とファイルダウンロードを担うドライバ層。
 */
object GoogleDriveClient {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val BUFFER_SIZE = 16 * 1024
    private const val UPLOAD_CHUNK_BYTES = 64 * 1024
    private const val MAX_REDIRECTS = 6
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    // diaryMediaFolderId -> user data / user data/music フォルダ ID をキャッシュし、毎回の親辿り GET を省く
    private val userDataRootFolderCache = ConcurrentHashMap<String, String>()
    private val userDataMusicFolderCache = ConcurrentHashMap<String, String>()

    internal fun invalidateFolderCache() {
        userDataRootFolderCache.clear()
        userDataMusicFolderCache.clear()
    }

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
            val partFile = File(parent, "${destFile.name}.${java.util.UUID.randomUUID()}.part")
            val totalBytes = connection.contentLengthLong
            var copied = 0L
            try {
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
                commitVerifiedTempFile(
                    partFile = partFile,
                    destFile = destFile,
                    copiedBytes = copied,
                    actualMd5Hex = "",
                    expectedMd5 = null,
                    expectedSizeBytes = if (totalBytes > 0L) totalBytes else null,
                    validateBeforeCommit = null
                )
                return destFile
            } catch (t: Throwable) {
                partFile.delete()
                throw t
            }
        } finally {
            connection.disconnect()
        }
    }

    suspend fun overwriteFile(
        webAppUrl: String,
        token: String,
        fileId: String,
        fileName: String,
        audioFile: File,
        mimeType: String
    ): String = withContext(Dispatchers.IO) {
        val urlStr = webAppUrl.trim()
        if (!urlStr.startsWith("https://")) {
            throw IOException("GAS Web App の URL は https:// で始まる必要があります。")
        }
        if (!audioFile.isFile) {
            throw IOException("アップロード対象の音声ファイルが見つかりません。")
        }

        val payload = JSONObject().apply {
            put("token", token.trim())
            put("fileId", fileId)
            put("fileName", fileName)
            put("mimeType", mimeType)
            put("contentBase64", Base64.getEncoder().encodeToString(audioFile.readBytes()))
        }.toString().toByteArray(Charsets.UTF_8)

        val responseText = postGasJson(urlStr, payload)
        val json = runCatching { JSONObject(responseText) }.getOrNull()
            ?: throw IOException("GAS からの応答が不正です。デプロイ設定（アクセス権: 全員）を確認してください。")
        if (!json.optBoolean("ok", false)) {
            val err = json.optString("error").ifBlank { "Google Drive の上書きに失敗しました。" }
            throw IOException(err)
        }
        json.optString("name").ifBlank { fileName }
    }

    suspend fun uploadBackupJson(
        webAppUrl: String,
        token: String,
        backupJson: String
    ): String = withContext(Dispatchers.IO) {
        val urlStr = webAppUrl.trim()
        if (!urlStr.startsWith("https://")) {
            throw IOException("GAS Web App の URL は https:// で始まる必要があります。")
        }
        val payload = JSONObject().apply {
            put("action", "backup_save")
            put("token", token.trim())
            put("backupJson", backupJson)
        }.toString().toByteArray(Charsets.UTF_8)

        val responseText = postGasJson(urlStr, payload)
        val json = runCatching { JSONObject(responseText) }.getOrNull()
            ?: throw IOException("GAS からの応答が不正です。")
        if (!json.optBoolean("ok", false)) {
            throw IOException(json.optString("error").ifBlank { "Google Drive バックアップに失敗しました。" })
        }
        json.optString("fileName").ifBlank { "backup_latest.json" }
    }

    suspend fun downloadBackupJson(
        webAppUrl: String,
        token: String
    ): String = withContext(Dispatchers.IO) {
        val urlStr = webAppUrl.trim()
        if (!urlStr.startsWith("https://")) {
            throw IOException("GAS Web App の URL は https:// で始まる必要があります。")
        }
        val payload = JSONObject().apply {
            put("action", "backup_load")
            put("token", token.trim())
        }.toString().toByteArray(Charsets.UTF_8)

        val responseText = postGasJson(urlStr, payload)
        val json = runCatching { JSONObject(responseText) }.getOrNull()
            ?: throw IOException("GAS からの応答が不正です。")
        if (!json.optBoolean("ok", false)) {
            throw IOException(json.optString("error").ifBlank { "Google Drive からの取得に失敗しました。" })
        }
        val backupJson = json.optString("backupJson")
        if (backupJson.isBlank()) {
            throw IOException("取得したバックアップデータが空です。")
        }
        backupJson
    }

    suspend fun listVaultMedia(
        webAppUrl: String,
        token: String,
        category: VaultMediaCategory
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val urlStr = requireHttpsUrl(webAppUrl)
        val payload = JSONObject().apply {
            put("action", "vault_list_media")
            put("token", token.trim())
            put("category", category.wireName)
        }.toString().toByteArray(Charsets.UTF_8)

        val responseText = postGasJson(urlStr, payload)
        val json = parseGasOk(responseText, "クラウドメディア一覧の取得に失敗しました。")
        val filesObj = json.optJSONObject("files") ?: JSONObject()
        val result = HashMap<String, String>()
        filesObj.keys().forEach { name ->
            val id = filesObj.optString(name)
            if (id.isNotBlank()) {
                result[name] = id
            }
        }
        result
    }

    suspend fun uploadVaultMedia(
        webAppUrl: String,
        token: String,
        category: VaultMediaCategory,
        fileName: String,
        mimeType: String,
        bytes: ByteArray
    ): String = withContext(Dispatchers.IO) {
        val urlStr = requireHttpsUrl(webAppUrl)
        val payload = JSONObject().apply {
            put("action", "vault_upload_media")
            put("token", token.trim())
            put("category", category.wireName)
            put("fileName", fileName)
            put("mimeType", mimeType)
            put("contentBase64", Base64.getEncoder().encodeToString(bytes))
        }.toString().toByteArray(Charsets.UTF_8)

        val responseText = postGasJson(urlStr, payload)
        val json = parseGasOk(responseText, "メディアのクラウド保存に失敗しました。")
        json.optString("id")
    }

    suspend fun downloadVaultMedia(
        webAppUrl: String,
        token: String,
        category: VaultMediaCategory,
        fileName: String,
        fileId: String = ""
    ): ByteArray = withContext(Dispatchers.IO) {
        val urlStr = requireHttpsUrl(webAppUrl)
        val payload = JSONObject().apply {
            put("action", "vault_download_media")
            put("token", token.trim())
            put("category", category.wireName)
            put("fileName", fileName)
            if (fileId.isNotBlank()) {
                put("fileId", fileId)
            }
        }.toString().toByteArray(Charsets.UTF_8)

        val responseText = postGasJson(urlStr, payload)
        val json = parseGasOk(responseText, "メディアのクラウド取得に失敗しました。")
        val b64 = json.optString("contentBase64")
        if (b64.isBlank()) {
            throw IOException("取得したメディアデータが空です。")
        }
        Base64.getDecoder().decode(b64)
    }

    /**
     * GAS から Drive API v3 用の短命 OAuth トークンと各カテゴリフォルダ ID を取得する。
     * これにより大量画像を GAS 経由せず Google Drive API へ直接・生バイナリ並列アップロードできる。
     */
    suspend fun requestDirectUploadSession(
        webAppUrl: String,
        token: String
    ): DriveDirectSession = withContext(Dispatchers.IO) {
        val urlStr = requireHttpsUrl(webAppUrl)
        val payload = JSONObject().apply {
            put("action", "vault_upload_session")
            put("token", token.trim())
        }.toString().toByteArray(Charsets.UTF_8)

        val responseText = postGasJson(urlStr, payload)
        val json = parseGasOk(responseText, "ダイレクトアップロードセッションの取得に失敗しました。")
        val accessToken = json.optString("accessToken")
        if (accessToken.isBlank()) {
            throw IOException("OAuth アクセストークンが返されませんでした。")
        }
        val foldersObj = json.optJSONObject("folders") ?: JSONObject()
        val folderMap = HashMap<VaultMediaCategory, String>()
        for (cat in VaultMediaCategory.entries) {
            val id = foldersObj.optString(cat.wireName)
            if (id.isNotBlank()) {
                folderMap[cat] = id
            }
        }
        val expiresInSec = json.optLong("expiresInSec", 3000L).coerceAtLeast(300L)
        DriveDirectSession(
            accessToken = accessToken,
            folderIds = folderMap,
            expiresAtMs = System.currentTimeMillis() + (expiresInSec - 120L) * 1000L
        )
    }

    /** Google Drive API v3 で指定フォルダ内の既存ファイル名 -> fileId を高速ページング取得する */
    suspend fun listFolderFilesDirect(
        accessToken: String,
        folderId: String
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val result = HashMap<String, String>()
        var pageToken = ""
        val q = java.net.URLEncoder.encode("'$folderId' in parents and trashed = false", "UTF-8")
        val fields = java.net.URLEncoder.encode("nextPageToken,files(id,name)", "UTF-8")

        while (true) {
            val tokenParam = if (pageToken.isNotEmpty()) {
                "&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
            } else {
                ""
            }
            val url = "https://www.googleapis.com/drive/v3/files?q=$q&pageSize=1000&fields=$fields$tokenParam"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $accessToken")
                setRequestProperty("Accept", "application/json")
            }
            val text = try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    throw IOException("Drive API 一覧取得エラー (HTTP $code): ${body.take(160)}")
                }
                body
            } finally {
                conn.disconnect()
            }
            val json = JSONObject(text)
            val arr = json.optJSONArray("files")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val name = item.optString("name")
                    val id = item.optString("id")
                    if (name.isNotBlank() && id.isNotBlank()) {
                        result[name] = id
                    }
                }
            }
            pageToken = json.optString("nextPageToken", "")
            if (pageToken.isEmpty()) {
                break
            }
        }
        result
    }

    /** Google Drive API v3 で指定フォルダ内ファイルの id / name / md5Checksum / size を一括取得する */
    suspend fun listFolderFileMetaDirect(
        accessToken: String,
        folderId: String
    ): List<DriveFileMeta> = withContext(Dispatchers.IO) {
        val result = ArrayList<DriveFileMeta>()
        var pageToken = ""
        val q = java.net.URLEncoder.encode("'$folderId' in parents and trashed = false", "UTF-8")
        val fields = java.net.URLEncoder.encode("nextPageToken,files(id,name,md5Checksum,size,modifiedTime)", "UTF-8")

        while (true) {
            val tokenParam = if (pageToken.isNotEmpty()) {
                "&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
            } else {
                ""
            }
            val url = "https://www.googleapis.com/drive/v3/files?q=$q&pageSize=1000&fields=$fields$tokenParam"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $accessToken")
                setRequestProperty("Accept", "application/json")
            }
            val text = try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    throw IOException("Drive API メタデータ取得エラー (HTTP $code): ${body.take(160)}")
                }
                body
            } finally {
                conn.disconnect()
            }
            val json = JSONObject(text)
            val arr = json.optJSONArray("files")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    val name = item.optString("name")
                    if (id.isBlank() || name.isBlank()) {
                        continue
                    }
                    val modIso = item.optString("modifiedTime", "")
                    val modMs = if (modIso.isNotBlank()) {
                        runCatching { java.time.Instant.parse(modIso).toEpochMilli() }.getOrDefault(0L)
                    } else {
                        0L
                    }
                    result.add(
                        DriveFileMeta(
                            id = id,
                            name = name,
                            md5Checksum = item.optString("md5Checksum", "").lowercase(),
                            sizeBytes = item.optString("size", "0").toLongOrNull() ?: 0L,
                            modifiedTimeMs = modMs
                        )
                    )
                }
            }
            pageToken = json.optString("nextPageToken", "")
            if (pageToken.isEmpty()) {
                break
            }
        }
        result
    }

    /** Google Drive API v3 へ生バイナリ multipart で直接アップロードする（Base64 膨張・GAS 経由なし） */
    suspend fun uploadFileDirect(
        accessToken: String,
        folderId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        onBytesWritten: ((Long) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        uploadMultipartDirectJson(
            accessToken = accessToken,
            folderId = folderId,
            fileName = fileName,
            mimeType = mimeType,
            contentLength = bytes.size.toLong(),
            writePayload = { out -> writeBytesWithProgress(out, bytes, onBytesWritten) }
        ).optString("id")
    }

    /** Google Drive API v3 へ File から 64KB ストリーミングで直接アップロードする（ヒープ全量読込なし） */
    suspend fun uploadFileDirect(
        accessToken: String,
        folderId: String,
        fileName: String,
        mimeType: String,
        file: File,
        onBytesWritten: ((Long) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        uploadMultipartDirectJson(
            accessToken = accessToken,
            folderId = folderId,
            fileName = fileName,
            mimeType = mimeType,
            contentLength = file.length(),
            writePayload = { out -> writeFileWithProgress(out, file, onBytesWritten) }
        ).optString("id")
    }

    /** Google Drive API v3 で既存ファイルの名前とバイナリ内容を直接上書きする（Base64・GAS経由なし） */
    suspend fun overwriteFileDirect(
        accessToken: String,
        fileId: String,
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        onBytesWritten: ((Long) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        overwriteMultipartDirectJson(
            accessToken = accessToken,
            fileId = fileId,
            fileName = fileName,
            mimeType = mimeType,
            contentLength = bytes.size.toLong(),
            writePayload = { out -> writeBytesWithProgress(out, bytes, onBytesWritten) }
        ).optString("name").ifBlank { fileName }
    }

    /** Google Drive API v3 で既存ファイルを File から 64KB ストリーミングで直接上書きする */
    suspend fun overwriteFileDirect(
        accessToken: String,
        fileId: String,
        fileName: String,
        mimeType: String,
        file: File,
        onBytesWritten: ((Long) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        overwriteMultipartDirectJson(
            accessToken = accessToken,
            fileId = fileId,
            fileName = fileName,
            mimeType = mimeType,
            contentLength = file.length(),
            writePayload = { out -> writeFileWithProgress(out, file, onBytesWritten) }
        ).optString("name").ifBlank { fileName }
    }

    private fun uploadMultipartDirectJson(
        accessToken: String,
        folderId: String,
        fileName: String,
        mimeType: String,
        contentLength: Long,
        writePayload: (OutputStream) -> Unit
    ): JSONObject {
        val boundary = "ltvault_${java.util.UUID.randomUUID().toString().replace("-", "")}"
        val metaJson = JSONObject().apply {
            put("name", fileName)
            put("parents", org.json.JSONArray().put(folderId))
        }.toString()
        val (headerBytes, footerBytes) = buildMultipartEnvelope(boundary, metaJson, mimeType)
        val totalLen = headerBytes.size.toLong() + contentLength + footerBytes.size.toLong()

        val url = "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,modifiedTime"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS * 2
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
            setFixedLengthStreamingMode(totalLen)
        }
        try {
            conn.outputStream.use { out ->
                out.write(headerBytes)
                writePayload(out)
                out.write(footerBytes)
                out.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Drive API 直接アップロードエラー (HTTP $code): ${text.take(160)}")
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun overwriteMultipartDirectJson(
        accessToken: String,
        fileId: String,
        fileName: String,
        mimeType: String,
        contentLength: Long,
        writePayload: (OutputStream) -> Unit
    ): JSONObject {
        val boundary = "ltvault_${java.util.UUID.randomUUID().toString().replace("-", "")}"
        val metaJson = JSONObject().apply {
            put("name", fileName)
        }.toString()
        val (headerBytes, footerBytes) = buildMultipartEnvelope(boundary, metaJson, mimeType)
        val totalLen = headerBytes.size.toLong() + contentLength + footerBytes.size.toLong()

        val url = "https://www.googleapis.com/upload/drive/v3/files/$fileId?uploadType=multipart&fields=id,name,modifiedTime"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS * 2
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("X-HTTP-Method-Override", "PATCH")
            setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
            setFixedLengthStreamingMode(totalLen)
        }
        try {
            conn.outputStream.use { out ->
                out.write(headerBytes)
                writePayload(out)
                out.write(footerBytes)
                out.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Drive API 直接上書きエラー (HTTP $code): ${text.take(160)}")
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    internal fun buildMultipartEnvelope(
        boundary: String,
        metaJson: String,
        mimeType: String
    ): Pair<ByteArray, ByteArray> {
        val headerBytes = (
            "--$boundary\r\n" +
                "Content-Type: application/json; charset=UTF-8\r\n\r\n" +
                "$metaJson\r\n" +
                "--$boundary\r\n" +
                "Content-Type: $mimeType\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        val footerBytes = "\r\n--$boundary--".toByteArray(Charsets.UTF_8)
        return headerBytes to footerBytes
    }

    /** 64KB チャンク単位で書き込みつつ送信済みバイト数を進捗コールバックへ通知する */
    internal fun writeBytesWithProgress(
        out: OutputStream,
        bytes: ByteArray,
        onBytesWritten: ((Long) -> Unit)?
    ) {
        if (onBytesWritten == null || bytes.size <= UPLOAD_CHUNK_BYTES) {
            out.write(bytes)
            if (bytes.isNotEmpty()) {
                onBytesWritten?.invoke(bytes.size.toLong())
            }
            return
        }
        var offset = 0
        while (offset < bytes.size) {
            val chunkLen = minOf(UPLOAD_CHUNK_BYTES, bytes.size - offset)
            out.write(bytes, offset, chunkLen)
            offset += chunkLen
            onBytesWritten(chunkLen.toLong())
        }
    }

    /** File から 64KB 固定バッファでストリーム送信し、巨大音声でもヒープ消費を一定に抑える */
    internal fun writeFileWithProgress(
        out: OutputStream,
        file: File,
        onBytesWritten: ((Long) -> Unit)?
    ) {
        FileInputStream(file).use { input ->
            writeStreamWithProgress(out, input, onBytesWritten)
        }
    }

    private fun writeStreamWithProgress(
        out: OutputStream,
        input: InputStream,
        onBytesWritten: ((Long) -> Unit)?
    ) {
        val buf = ByteArray(UPLOAD_CHUNK_BYTES)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) {
                break
            }
            out.write(buf, 0, read)
            onBytesWritten?.invoke(read.toLong())
        }
    }

    /** Google Drive API v3 で既存ファイルの名前のみを変更する */
    suspend fun renameFileDirect(
        accessToken: String,
        fileId: String,
        newName: String
    ) = withContext(Dispatchers.IO) {
        val metaJson = JSONObject().apply {
            put("name", newName)
        }.toString()
        patchFileMetaDirect(accessToken, fileId, metaJson)
    }

    /** Google Drive API v3 でファイルをゴミ箱へ移動する（完全削除せず復元可能） */
    suspend fun trashFileDirect(
        accessToken: String,
        fileId: String
    ) = withContext(Dispatchers.IO) {
        val metaJson = JSONObject().apply {
            put("trashed", true)
        }.toString()
        patchFileMetaDirect(accessToken, fileId, metaJson)
    }

    private fun patchFileMetaDirect(
        accessToken: String,
        fileId: String,
        metaJson: String
    ) {
        val bodyBytes = metaJson.toByteArray(Charsets.UTF_8)
        val url = "https://www.googleapis.com/drive/v3/files/$fileId?fields=id,name,trashed"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("X-HTTP-Method-Override", "PATCH")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setFixedLengthStreamingMode(bodyBytes.size)
        }
        try {
            conn.outputStream.use { out ->
                out.write(bodyBytes)
                out.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Drive API 更新エラー (HTTP $code): ${text.take(160)}")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun requireHttpsUrl(webAppUrl: String): String {
        val urlStr = webAppUrl.trim()
        if (!urlStr.startsWith("https://")) {
            throw IOException("GAS Web App の URL は https:// で始まる必要があります。")
        }
        return urlStr
    }

    private fun parseGasOk(responseText: String, fallbackError: String): JSONObject {
        val json = runCatching { JSONObject(responseText) }.getOrNull()
            ?: throw IOException("GAS からの応答が不正です。")
        if (!json.optBoolean("ok", false)) {
            throw IOException(json.optString("error").ifBlank { fallbackError })
        }
        return json
    }

    // GAS Web App は POST 実行後に 302 で結果 URL を返すため、リダイレクト先を GET で取得する。
    private fun postGasJson(webAppUrl: String, body: ByteArray): String {
        val conn = (URL(webAppUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS * 2
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setFixedLengthStreamingMode(body.size)
        }
        try {
            conn.outputStream.use { out ->
                out.write(body)
                out.flush()
            }
            val code = conn.responseCode
            val isRedirect = code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            if (isRedirect) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("GAS のリダイレクト先が取得できませんでした。")
                }
                val followConn = openFollowingRedirects(location)
                try {
                    val followCode = followConn.responseCode
                    val stream = if (followCode in 200..299) followConn.inputStream else followConn.errorStream
                    val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    if (followCode !in 200..299) {
                        throw IOException("GAS 応答エラー (HTTP $followCode): ${text.take(160)}")
                    }
                    return text
                } finally {
                    followConn.disconnect()
                }
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("GAS 送信エラー (HTTP $code): ${text.take(160)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    /**
     * diary/media の親フォルダ（My digital record/user data/diary）から
     * diary_latest.json の fileId と modifiedTime を取得する。
     */
    suspend fun findDiaryLatestDirect(
        accessToken: String,
        diaryMediaFolderId: String
    ): RemoteDriveFileInfo? = withContext(Dispatchers.IO) {
        val parentUrl = "https://www.googleapis.com/drive/v3/files/" +
            "${java.net.URLEncoder.encode(diaryMediaFolderId, "UTF-8")}?fields=parents"
        val parentJson = getDriveApiJson(accessToken, parentUrl)
        val diaryFolderId = parentJson.optJSONArray("parents")?.optString(0)?.trim().orEmpty()
        if (diaryFolderId.isEmpty()) {
            return@withContext null
        }

        val q = java.net.URLEncoder.encode(
            "'$diaryFolderId' in parents and name = 'diary_latest.json' and trashed = false",
            "UTF-8"
        )
        val fields = java.net.URLEncoder.encode("files(id,modifiedTime)", "UTF-8")
        val orderBy = java.net.URLEncoder.encode("modifiedTime desc", "UTF-8")
        val searchUrl = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&orderBy=$orderBy&pageSize=1"
        val searchJson = getDriveApiJson(accessToken, searchUrl)
        val files = searchJson.optJSONArray("files") ?: return@withContext null
        if (files.length() == 0) {
            return@withContext null
        }
        val first = files.optJSONObject(0) ?: return@withContext null
        val fileId = first.optString("id").trim()
        val modifiedIso = first.optString("modifiedTime").trim()
        if (fileId.isEmpty() || modifiedIso.isEmpty()) {
            return@withContext null
        }
        val modifiedMs = runCatching { java.time.Instant.parse(modifiedIso).toEpochMilli() }.getOrDefault(0L)
        if (modifiedMs <= 0L) {
            return@withContext null
        }
        RemoteDriveFileInfo(fileId = fileId, modifiedTimeMs = modifiedMs)
    }

    private enum class FolderLookupMode {
        FIND_ONLY,
        CREATE_IF_MISSING
    }

    internal suspend fun resolveMusicFolderCached(
        accessToken: String,
        diaryMediaFolderId: String,
        createIfMissing: Boolean,
        getJson: (String, String) -> JSONObject = ::getDriveApiJson,
        createFolder: (String, String, String) -> String = ::createFolderDirect
    ): String? = withContext(Dispatchers.IO) {
        val cacheKey = diaryMediaFolderId.trim()
        if (cacheKey.isEmpty()) {
            return@withContext null
        }
        userDataMusicFolderCache[cacheKey]?.let { return@withContext it }

        val mode = if (createIfMissing) FolderLookupMode.CREATE_IF_MISSING else FolderLookupMode.FIND_ONLY
        val diaryParentUrl = "https://www.googleapis.com/drive/v3/files/" +
            "${java.net.URLEncoder.encode(cacheKey, "UTF-8")}?fields=parents"
        val diaryFolderId = getJson(accessToken, diaryParentUrl)
            .optJSONArray("parents")?.optString(0)?.trim().orEmpty()
        if (diaryFolderId.isEmpty()) {
            return@withContext null
        }

        val userDataParentUrl = "https://www.googleapis.com/drive/v3/files/" +
            "${java.net.URLEncoder.encode(diaryFolderId, "UTF-8")}?fields=parents"
        val userDataFolderId = getJson(accessToken, userDataParentUrl)
            .optJSONArray("parents")?.optString(0)?.trim().orEmpty()
        if (userDataFolderId.isEmpty()) {
            return@withContext null
        }

        val qDir = java.net.URLEncoder.encode(
            "'$userDataFolderId' in parents and name = 'music' and mimeType = 'application/vnd.google-apps.folder' and trashed = false",
            "UTF-8"
        )
        val dirSearch = getJson(
            accessToken,
            "https://www.googleapis.com/drive/v3/files?q=$qDir&fields=files(id)&pageSize=1"
        )
        val existingId = dirSearch.optJSONArray("files")?.optJSONObject(0)?.optString("id")?.trim().orEmpty()
        val resolvedId = when {
            existingId.isNotEmpty() -> existingId
            mode == FolderLookupMode.FIND_ONLY -> null
            else -> createFolder(accessToken, userDataFolderId, "music").ifBlank { null }
        }
        if (!resolvedId.isNullOrBlank()) {
            userDataMusicFolderCache[cacheKey] = resolvedId
        }
        resolvedId
    }

    /** 指定親フォルダ配下で候補名に一致するサブフォルダを検索し、無ければ defaultName で新規作成する */
    suspend fun ensureSubfolderDirect(
        accessToken: String,
        parentFolderId: String,
        defaultName: String,
        aliasNames: Collection<String> = emptyList()
    ): String = withContext(Dispatchers.IO) {
        val existing = listSubfoldersDirect(accessToken, parentFolderId)
        val candidates = (listOf(defaultName) + aliasNames).map { it.lowercase() }.toSet()
        existing.firstOrNull { (_, name) -> name.lowercase() in candidates }?.first
            ?: createFolderDirect(accessToken, parentFolderId, defaultName)
    }

    private fun createFolderDirect(
        accessToken: String,
        parentFolderId: String,
        folderName: String
    ): String {
        val bodyBytes = JSONObject().apply {
            put("name", folderName)
            put("mimeType", "application/vnd.google-apps.folder")
            put("parents", org.json.JSONArray().put(parentFolderId))
        }.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL("https://www.googleapis.com/drive/v3/files?fields=id").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setFixedLengthStreamingMode(bodyBytes.size)
        }
        return try {
            conn.outputStream.use { out ->
                out.write(bodyBytes)
                out.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Drive フォルダ作成エラー (HTTP $code): ${text.take(160)}")
            }
            JSONObject(text).optString("id").trim()
        } finally {
            conn.disconnect()
        }
    }

    private fun findFileInFolderDirect(
        accessToken: String,
        folderId: String,
        fileName: String,
        getJson: (String, String) -> JSONObject = ::getDriveApiJson
    ): RemoteDriveFileInfo? {
        val escapedName = fileName.replace("'", "\\'")
        val qFile = java.net.URLEncoder.encode(
            "'$folderId' in parents and name = '$escapedName' and trashed = false",
            "UTF-8"
        )
        val fields = java.net.URLEncoder.encode("files(id,modifiedTime)", "UTF-8")
        val orderBy = java.net.URLEncoder.encode("modifiedTime desc", "UTF-8")
        val fileSearch = getJson(
            accessToken,
            "https://www.googleapis.com/drive/v3/files?q=$qFile&fields=$fields&orderBy=$orderBy&pageSize=1"
        )
        val first = fileSearch.optJSONArray("files")?.optJSONObject(0) ?: return null
        return parseRemoteFileInfo(first)
    }

    private fun parseRemoteFileInfo(obj: JSONObject): RemoteDriveFileInfo? {
        val fileId = obj.optString("id").trim()
        if (fileId.isEmpty()) {
            return null
        }
        val modifiedIso = obj.optString("modifiedTime").trim()
        val modifiedMs = runCatching { java.time.Instant.parse(modifiedIso).toEpochMilli() }.getOrDefault(0L)
        return RemoteDriveFileInfo(fileId = fileId, modifiedTimeMs = modifiedMs)
    }

    internal suspend fun resolveUserDataFolderCached(
        accessToken: String,
        diaryMediaFolderId: String,
        getJson: (String, String) -> JSONObject = ::getDriveApiJson
    ): String? = withContext(Dispatchers.IO) {
        val cacheKey = diaryMediaFolderId.trim()
        if (cacheKey.isEmpty()) {
            return@withContext null
        }
        userDataRootFolderCache[cacheKey]?.let { return@withContext it }

        val diaryParentUrl = "https://www.googleapis.com/drive/v3/files/" +
            "${java.net.URLEncoder.encode(cacheKey, "UTF-8")}?fields=parents"
        val diaryFolderId = getJson(accessToken, diaryParentUrl)
            .optJSONArray("parents")?.optString(0)?.trim().orEmpty()
        if (diaryFolderId.isEmpty()) {
            return@withContext null
        }

        val userDataParentUrl = "https://www.googleapis.com/drive/v3/files/" +
            "${java.net.URLEncoder.encode(diaryFolderId, "UTF-8")}?fields=parents"
        val userDataFolderId = getJson(accessToken, userDataParentUrl)
            .optJSONArray("parents")?.optString(0)?.trim().orEmpty()
        if (userDataFolderId.isEmpty()) {
            return@withContext null
        }
        userDataRootFolderCache[cacheKey] = userDataFolderId
        userDataFolderId
    }

    /**
     * My digital record/user data/ 直下の指定JSONファイルの fileId と modifiedTime を取得する。
     */
    suspend fun findUserDataJsonDirect(
        accessToken: String,
        diaryMediaFolderId: String,
        fileName: String
    ): RemoteDriveFileInfo? = withContext(Dispatchers.IO) {
        val userDataFolderId = resolveUserDataFolderCached(
            accessToken = accessToken,
            diaryMediaFolderId = diaryMediaFolderId
        ) ?: return@withContext null
        findFileInFolderDirect(accessToken, userDataFolderId, fileName)
    }

    /**
     * My digital record/user data/ 直下の指定JSONファイルを上書き更新（存在しなければ新規作成）する。
     */
    suspend fun upsertUserDataJsonDirect(
        accessToken: String,
        diaryMediaFolderId: String,
        fileName: String,
        jsonText: String
    ): RemoteDriveFileInfo? = withContext(Dispatchers.IO) {
        val userDataFolderId = resolveUserDataFolderCached(
            accessToken = accessToken,
            diaryMediaFolderId = diaryMediaFolderId
        ) ?: return@withContext null
        val existing = findFileInFolderDirect(accessToken, userDataFolderId, fileName)
        val bytes = jsonText.toByteArray(Charsets.UTF_8)
        val mime = "application/json; charset=UTF-8"
        val writeResp = try {
            if (existing != null) {
                overwriteMultipartDirectJson(accessToken, existing.fileId, fileName, mime, bytes.size.toLong()) { out ->
                    writeBytesWithProgress(out, bytes, null)
                }
            } else {
                uploadMultipartDirectJson(accessToken, userDataFolderId, fileName, mime, bytes.size.toLong()) { out ->
                    writeBytesWithProgress(out, bytes, null)
                }
            }
        } catch (exc: IOException) {
            if (exc.message.orEmpty().contains("HTTP 404")) {
                userDataRootFolderCache.remove(diaryMediaFolderId.trim())
            }
            throw exc
        }
        val parsed = parseRemoteFileInfo(writeResp)
        if (parsed != null) {
            val effectiveMod = if (parsed.modifiedTimeMs > 0L) parsed.modifiedTimeMs else System.currentTimeMillis()
            return@withContext parsed.copy(modifiedTimeMs = effectiveMod)
        }
        val fallbackId = existing?.fileId.orEmpty()
        if (fallbackId.isBlank()) {
            return@withContext null
        }
        RemoteDriveFileInfo(fileId = fallbackId, modifiedTimeMs = System.currentTimeMillis())
    }

    /**
     * My digital record/user data/music/ 内の指定JSONファイル（既定: music_library_latest.json）の
     * fileId と modifiedTime を取得する。
     */
    suspend fun findMusicLibraryLatestDirect(
        accessToken: String,
        diaryMediaFolderId: String,
        fileName: String = "music_library_latest.json"
    ): RemoteDriveFileInfo? = withContext(Dispatchers.IO) {
        val musicFolderId = resolveMusicFolderCached(
            accessToken = accessToken,
            diaryMediaFolderId = diaryMediaFolderId,
            createIfMissing = false
        ) ?: return@withContext null
        findFileInFolderDirect(accessToken, musicFolderId, fileName)
    }

    /**
     * My digital record/user data/music/ 内の指定JSONファイルを上書き更新（存在しなければ新規作成）し、
     * 応答から直接 fileId と modifiedTime を返す（フォルダ再探索・事後再検索なし）。
     */
    suspend fun upsertMusicUserDataJsonDirect(
        accessToken: String,
        diaryMediaFolderId: String,
        fileName: String,
        jsonText: String
    ): RemoteDriveFileInfo? = upsertMusicJsonWithOps(
        accessToken = accessToken,
        diaryMediaFolderId = diaryMediaFolderId,
        fileName = fileName,
        jsonText = jsonText
    )

    internal suspend fun upsertMusicJsonWithOps(
        accessToken: String,
        diaryMediaFolderId: String,
        fileName: String,
        jsonText: String,
        getJson: (String, String) -> JSONObject = ::getDriveApiJson,
        createFolder: (String, String, String) -> String = ::createFolderDirect,
        uploadJson: (String, String, String, String, ByteArray) -> JSONObject = { tok, fid, name, mime, data ->
            uploadMultipartDirectJson(tok, fid, name, mime, data.size.toLong()) { out ->
                writeBytesWithProgress(out, data, null)
            }
        },
        overwriteJson: (String, String, String, String, ByteArray) -> JSONObject = { tok, fileId, name, mime, data ->
            overwriteMultipartDirectJson(tok, fileId, name, mime, data.size.toLong()) { out ->
                writeBytesWithProgress(out, data, null)
            }
        }
    ): RemoteDriveFileInfo? = withContext(Dispatchers.IO) {
        val musicFolderId = resolveMusicFolderCached(
            accessToken = accessToken,
            diaryMediaFolderId = diaryMediaFolderId,
            createIfMissing = true,
            getJson = getJson,
            createFolder = createFolder
        ) ?: return@withContext null

        val existing = findFileInFolderDirect(accessToken, musicFolderId, fileName, getJson)
        val bytes = jsonText.toByteArray(Charsets.UTF_8)
        val mime = "application/json; charset=UTF-8"
        val writeResp = try {
            if (existing != null) {
                overwriteJson(accessToken, existing.fileId, fileName, mime, bytes)
            } else {
                uploadJson(accessToken, musicFolderId, fileName, mime, bytes)
            }
        } catch (exc: IOException) {
            // キャッシュ済みフォルダが Drive 側で削除された場合はキャッシュ破棄して次回再解決させる
            if (exc.message.orEmpty().contains("HTTP 404")) {
                userDataMusicFolderCache.remove(diaryMediaFolderId.trim())
            }
            throw exc
        }

        val parsed = parseRemoteFileInfo(writeResp)
        if (parsed != null) {
            val effectiveMod = if (parsed.modifiedTimeMs > 0L) parsed.modifiedTimeMs else System.currentTimeMillis()
            return@withContext parsed.copy(modifiedTimeMs = effectiveMod)
        }
        val fallbackId = existing?.fileId.orEmpty()
        if (fallbackId.isBlank()) {
            return@withContext null
        }
        RemoteDriveFileInfo(fileId = fallbackId, modifiedTimeMs = System.currentTimeMillis())
    }

    /** Google Drive API v3 から指定ファイルのバイナリ本体を 128KB バッファで直接高速ダウンロードする */
    suspend fun downloadFileDirect(
        accessToken: String,
        fileId: String,
        destFile: File,
        expectedMd5: String? = null,
        expectedSizeBytes: Long? = null,
        validateBeforeCommit: ((File) -> Boolean)? = null,
        onBytesRead: ((Long) -> Unit)? = null
    ): File = downloadFileDirectWithMd5(
        accessToken = accessToken,
        fileId = fileId,
        destFile = destFile,
        computeMd5 = !expectedMd5.isNullOrBlank(),
        expectedMd5 = expectedMd5,
        expectedSizeBytes = expectedSizeBytes,
        validateBeforeCommit = validateBeforeCommit,
        onBytesRead = onBytesRead
    ).first

    /**
     * Google Drive API v3 からバイナリを 128KB バッファで直接高速ダウンロードし、
     * 必要に応じて転送ストリーム上で同時に MD5 を計算する（SDカード再読み込み I/O を排除）。
     * expectedMd5 / expectedSizeBytes / validateBeforeCommit が指定されている場合、
     * 一時ファイル段階で検証し不一致なら既存ファイルを破壊せず例外を送出する。
     */
    suspend fun downloadFileDirectWithMd5(
        accessToken: String,
        fileId: String,
        destFile: File,
        computeMd5: Boolean = true,
        expectedMd5: String? = null,
        expectedSizeBytes: Long? = null,
        validateBeforeCommit: ((File) -> Boolean)? = null,
        onBytesRead: ((Long) -> Unit)? = null
    ): Pair<File, String> = withContext(Dispatchers.IO) {
        val url = "https://www.googleapis.com/drive/v3/files/" +
            "${java.net.URLEncoder.encode(fileId, "UTF-8")}?alt=media"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $accessToken")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw IOException("Drive API direct download error (HTTP $code): ${err.take(160)}")
            }
            val parent = destFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val partFile = File(parent, "${destFile.name}.${java.util.UUID.randomUUID()}.part")
            val bufSize = 128 * 1024
            val needMd5 = computeMd5 || !expectedMd5.isNullOrBlank()
            val md = if (needMd5) java.security.MessageDigest.getInstance("MD5") else null
            var copied = 0L
            try {
                BufferedInputStream(conn.inputStream, bufSize).use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(bufSize)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) {
                                break
                            }
                            output.write(buffer, 0, read)
                            md?.update(buffer, 0, read)
                            copied += read
                            onBytesRead?.invoke(read.toLong())
                        }
                        output.flush()
                    }
                }
                val md5Hex = md?.digest()?.joinToString("") { "%02x".format(it) }.orEmpty()
                commitVerifiedTempFile(
                    partFile = partFile,
                    destFile = destFile,
                    copiedBytes = copied,
                    actualMd5Hex = md5Hex,
                    expectedMd5 = expectedMd5,
                    expectedSizeBytes = expectedSizeBytes,
                    validateBeforeCommit = validateBeforeCommit
                )
                destFile to md5Hex
            } catch (t: Throwable) {
                partFile.delete()
                throw t
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * ダウンロード済みの一時ファイルをサイズ・MD5・カスタムバリデータで検証し、
     * すべて通過した場合のみ destFile へ原子的に置換する（失敗時は既存 destFile を保護）。
     */
    internal fun commitVerifiedTempFile(
        partFile: File,
        destFile: File,
        copiedBytes: Long,
        actualMd5Hex: String,
        expectedMd5: String? = null,
        expectedSizeBytes: Long? = null,
        validateBeforeCommit: ((File) -> Boolean)? = null
    ) {
        if (copiedBytes <= 0L || !partFile.isFile || partFile.length() <= 0L) {
            partFile.delete()
            throw IOException("空のファイルが返されました。")
        }
        if (expectedSizeBytes != null && expectedSizeBytes > 0L && copiedBytes != expectedSizeBytes) {
            partFile.delete()
            throw IOException("ダウンロードサイズが一致しません (expected=$expectedSizeBytes, actual=$copiedBytes)。")
        }
        if (!expectedMd5.isNullOrBlank() && !actualMd5Hex.equals(expectedMd5, ignoreCase = true)) {
            partFile.delete()
            throw IOException("ダウンロード MD5 が一致しません (expected=$expectedMd5, actual=$actualMd5Hex)。")
        }
        if (validateBeforeCommit != null && !validateBeforeCommit(partFile)) {
            partFile.delete()
            throw IOException("ダウンロード済みファイルの整合性検証に失敗しました (${destFile.name})。")
        }
        // POSIX (Android) では既存 destFile を先に delete() せず renameTo() で原子的に置換する
        if (!partFile.renameTo(destFile)) {
            partFile.copyTo(destFile, overwrite = true)
            partFile.delete()
        }
    }

    /**
     * 指定フォルダ内のファイル一覧を fileId・thumbnailLink 付きで取得する（ビジュアル同期サムネイル用）。
     */
    data class DriveRemoteFileEntry(
        val id: String,
        val name: String,
        val md5Checksum: String? = null,
        val sizeBytes: Long? = null
    )

    data class DriveFileChange(
        val fileId: String,
        val removed: Boolean,
        val trashed: Boolean,
        val name: String,
        val parents: Set<String>,
        val md5Checksum: String? = null,
        val sizeBytes: Long? = null
    )

    data class DriveChangesBatch(
        val changes: List<DriveFileChange>,
        val newStartPageToken: String
    )

    /**
     * 指定フォルダ内のファイル一覧を id・name・md5Checksum・size 付きで
     * ページ単位にストリーミング取得する（2ハッシュ完全整合用）。
     */
    suspend fun listFolderFileEntriesPagedDirect(
        accessToken: String,
        folderId: String,
        firstPageSize: Int = 50,
        nextPageSize: Int = 250,
        onPage: suspend (pageFiles: List<DriveRemoteFileEntry>, pageIndex: Int) -> Unit
    ): List<DriveRemoteFileEntry> = withContext(Dispatchers.IO) {
        val all = ArrayList<DriveRemoteFileEntry>()
        val safeFolder = folderId.trim().replace("'", "\\'")
        val q = java.net.URLEncoder.encode("'$safeFolder' in parents and trashed = false", "UTF-8")
        val fields = java.net.URLEncoder.encode("nextPageToken,files(id,name,md5Checksum,size)", "UTF-8")
        var pageToken: String? = null
        var pageIndex = 0
        do {
            val size = if (pageIndex == 0) firstPageSize else nextPageSize
            val tokenPart = if (!pageToken.isNullOrBlank()) {
                "&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
            } else {
                ""
            }
            val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&pageSize=$size$tokenPart"
            val root = getDriveApiJson(accessToken, url)
            val files = root.optJSONArray("files")
            val pageList = ArrayList<DriveRemoteFileEntry>()
            if (files != null) {
                for (i in 0 until files.length()) {
                    val obj = files.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val name = obj.optString("name").trim()
                    if (id.isNotEmpty() && name.isNotEmpty()) {
                        val md5 = obj.optString("md5Checksum", "").trim().lowercase().ifBlank { null }
                        val sizeBytes = obj.optString("size", "").trim().toLongOrNull()
                        val entry = DriveRemoteFileEntry(
                            id = id,
                            name = name,
                            md5Checksum = md5,
                            sizeBytes = sizeBytes
                        )
                        pageList.add(entry)
                        all.add(entry)
                    }
                }
            }
            onPage(pageList, pageIndex)
            pageIndex++
            pageToken = root.optString("nextPageToken", "").ifBlank { null }
        } while (pageToken != null)
        all
    }

    /**
     * 指定フォルダ内のファイル一覧を thumbnailLink なしの超軽量クエリ (files(id,name)) で
     * ページ単位にストリーミング取得する。最初のページを小さめにして初動レスポンスを高速化する。
     */
    suspend fun listFolderFilesPagedDirect(
        accessToken: String,
        folderId: String,
        firstPageSize: Int = 150,
        nextPageSize: Int = 500,
        onPage: suspend (pageFiles: Map<String, String>, pageIndex: Int) -> Unit
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val all = LinkedHashMap<String, String>()
        val safeFolder = folderId.trim().replace("'", "\\'")
        val q = java.net.URLEncoder.encode("'$safeFolder' in parents and trashed = false", "UTF-8")
        val fields = java.net.URLEncoder.encode("nextPageToken,files(id,name)", "UTF-8")
        var pageToken: String? = null
        var pageIndex = 0
        do {
            val size = if (pageIndex == 0) firstPageSize else nextPageSize
            val tokenPart = if (!pageToken.isNullOrBlank()) {
                "&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
            } else {
                ""
            }
            val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&pageSize=$size$tokenPart"
            val root = getDriveApiJson(accessToken, url)
            val files = root.optJSONArray("files")
            val pageMap = LinkedHashMap<String, String>()
            if (files != null) {
                for (i in 0 until files.length()) {
                    val obj = files.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val name = obj.optString("name").trim()
                    if (id.isNotEmpty() && name.isNotEmpty()) {
                        pageMap[name] = id
                        all[name] = id
                    }
                }
            }
            onPage(pageMap, pageIndex)
            pageIndex++
            pageToken = root.optString("nextPageToken", "").ifBlank { null }
        } while (pageToken != null)
        all
    }

    /** Google Drive Changes API の現在位置トークン (startPageToken) を取得する */
    suspend fun getChangesStartPageTokenDirect(
        accessToken: String
    ): String = withContext(Dispatchers.IO) {
        val url = "https://www.googleapis.com/drive/v3/changes/startPageToken"
        val root = getDriveApiJson(accessToken, url)
        root.optString("startPageToken", "").trim()
    }

    /** 指定 pageToken 以降の Drive ファイル変更差分だけを増分取得する */
    suspend fun listDriveChangesDirect(
        accessToken: String,
        startPageToken: String
    ): DriveChangesBatch = withContext(Dispatchers.IO) {
        val out = ArrayList<DriveFileChange>()
        val fields = java.net.URLEncoder.encode(
            "nextPageToken,newStartPageToken,changes(fileId,removed,file(id,name,trashed,parents,md5Checksum,size))",
            "UTF-8"
        )
        var pageToken: String? = startPageToken.trim()
        var latestStartToken = startPageToken.trim()
        var guardPages = 0
        while (!pageToken.isNullOrBlank() && guardPages < 20) {
            guardPages++
            val encToken = java.net.URLEncoder.encode(pageToken, "UTF-8")
            val url = "https://www.googleapis.com/drive/v3/changes?pageToken=$encToken&pageSize=1000&includeRemoved=true&fields=$fields"
            val root = getDriveApiJson(accessToken, url)
            val arr = root.optJSONArray("changes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val ch = arr.optJSONObject(i) ?: continue
                    val fileId = ch.optString("fileId", "").trim()
                    if (fileId.isEmpty()) continue
                    val removed = ch.optBoolean("removed", false)
                    val fileObj = ch.optJSONObject("file")
                    val trashed = fileObj?.optBoolean("trashed", false) ?: false
                    val name = fileObj?.optString("name", "")?.trim().orEmpty()
                    val parents = HashSet<String>()
                    val pArr = fileObj?.optJSONArray("parents")
                    if (pArr != null) {
                        for (j in 0 until pArr.length()) {
                            val p = pArr.optString(j, "").trim()
                            if (p.isNotEmpty()) parents.add(p)
                        }
                    }
                    val md5 = fileObj?.optString("md5Checksum", "")?.trim()?.lowercase()?.ifBlank { null }
                    val sizeBytes = fileObj?.optString("size", "")?.trim()?.toLongOrNull()
                    out.add(
                        DriveFileChange(
                            fileId = fileId,
                            removed = removed,
                            trashed = trashed,
                            name = name,
                            parents = parents,
                            md5Checksum = md5,
                            sizeBytes = sizeBytes
                        )
                    )
                }
            }
            val newStart = root.optString("newStartPageToken", "").trim()
            if (newStart.isNotEmpty()) {
                latestStartToken = newStart
            }
            pageToken = root.optString("nextPageToken", "").ifBlank { null }
        }
        DriveChangesBatch(changes = out, newStartPageToken = latestStartToken)
    }

    suspend fun listFolderMediaWithThumbsDirect(
        accessToken: String,
        folderId: String
    ): Map<String, Pair<String, String?>> = withContext(Dispatchers.IO) {
        val out = LinkedHashMap<String, Pair<String, String?>>()
        val safeFolder = folderId.trim().replace("'", "\\'")
        val q = java.net.URLEncoder.encode("'$safeFolder' in parents and trashed = false", "UTF-8")
        val fields = java.net.URLEncoder.encode("nextPageToken,files(id,name,thumbnailLink)", "UTF-8")
        var pageToken: String? = null
        do {
            val tokenPart = if (!pageToken.isNullOrBlank()) {
                "&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
            } else {
                ""
            }
            val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&pageSize=1000$tokenPart"
            val root = getDriveApiJson(accessToken, url)
            val files = root.optJSONArray("files")
            if (files != null) {
                for (i in 0 until files.length()) {
                    val obj = files.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val name = obj.optString("name").trim()
                    val rawThumb = obj.optString("thumbnailLink", "").trim()
                    val thumb = if (rawThumb.isNotEmpty()) {
                        rawThumb.replace(Regex("""=s\d+$"""), "=s480")
                    } else {
                        null
                    }
                    if (id.isNotEmpty() && name.isNotEmpty()) {
                        out[name] = id to thumb
                    }
                }
            }
            pageToken = root.optString("nextPageToken", "").ifBlank { null }
        } while (pageToken != null)
        out
    }

    /**
     * 指定フォルダ配下のサブフォルダ一覧を Google Drive API v3 で名前順取得する。
     * parentFolderId に "root" を渡すとマイドライブ直下のフォルダ一覧を返す。
     */
    suspend fun listSubfoldersDirect(
        accessToken: String,
        parentFolderId: String = "root"
    ): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val out = ArrayList<Pair<String, String>>()
        val safeParent = parentFolderId.trim().ifEmpty { "root" }.replace("'", "\\'")
        val q = java.net.URLEncoder.encode(
            "'$safeParent' in parents and mimeType = 'application/vnd.google-apps.folder' and trashed = false",
            "UTF-8"
        )
        val fields = java.net.URLEncoder.encode("nextPageToken,files(id,name)", "UTF-8")
        val orderBy = java.net.URLEncoder.encode("name", "UTF-8")
        var pageToken: String? = null

        do {
            val tokenPart = if (!pageToken.isNullOrBlank()) {
                "&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
            } else {
                ""
            }
            val url = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&orderBy=$orderBy&pageSize=200$tokenPart"
            val root = getDriveApiJson(accessToken, url)
            val files = root.optJSONArray("files")
            if (files != null) {
                for (i in 0 until files.length()) {
                    val obj = files.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val name = obj.optString("name").trim()
                    if (id.isNotEmpty() && name.isNotEmpty()) {
                        out.add(id to name)
                    }
                }
            }
            pageToken = root.optString("nextPageToken", "").ifBlank { null }
        } while (pageToken != null)

        out
    }

    /** Google Drive API v3 から指定ファイルのテキスト本体を直接ダウンロードする */
    suspend fun downloadFileTextDirect(
        accessToken: String,
        fileId: String
    ): String = withContext(Dispatchers.IO) {
        val url = "https://www.googleapis.com/drive/v3/files/" +
            "${java.net.URLEncoder.encode(fileId, "UTF-8")}?alt=media"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $accessToken")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Drive API download error (HTTP $code): ${text.take(160)}")
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    private fun getDriveApiJson(accessToken: String, url: String): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Drive API error (HTTP $code): ${text.take(160)}")
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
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
