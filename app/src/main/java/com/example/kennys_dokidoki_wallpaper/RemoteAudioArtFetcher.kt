package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * クラウド上の未ダウンロード楽曲（OGG/Opus/MP3）の先頭ヘッダーのみを HTTP Range で部分取得し、
 * 埋め込みジャケット画像を抽出して軽量サムネイルとしてキャッシュするドライバ層。
 */
internal object RemoteAudioArtFetcher {

    private const val CACHE_SUBDIR = "music_remote_thumb"
    private const val RANGE_BYTES = 393_216 // 先頭 384KB（OGG/MP3の埋め込みジャケットを十分カバー）
    private const val THUMB_MAX_EDGE = 260
    private const val THUMB_JPEG_QUALITY = 84
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_REDIRECTS = 5
    private const val OGG_HEADER_SIZE = 27

    fun cachedThumbPath(context: Context, fileId: String): String? {
        val file = thumbFile(context, fileId)
        return if (file.isFile && file.length() > 0L) file.absolutePath else null
    }

    suspend fun fetchThumbnail(
        context: Context,
        fileId: String,
        driveAccessToken: String? = null
    ): String? = withContext(Dispatchers.IO) {
        val dest = thumbFile(context, fileId)
        if (dest.isFile && dest.length() > 0L) {
            return@withContext dest.absolutePath
        }

        val prefixBytes = fetchAudioHeaderBytes(fileId, driveAccessToken) ?: return@withContext null
        val imageBytes = extractEmbeddedImage(prefixBytes) ?: return@withContext null
        if (!writeScaledThumb(imageBytes, dest)) {
            return@withContext null
        }
        dest.absolutePath
    }

    private fun thumbFile(context: Context, fileId: String): File {
        val dir = File(context.applicationContext.cacheDir, CACHE_SUBDIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val safe = fileId.replace(Regex("""[^a-zA-Z0-9_-]"""), "_")
        return File(dir, "$safe.jpg")
    }

    private fun fetchAudioHeaderBytes(fileId: String, accessToken: String?): ByteArray? {
        if (!accessToken.isNullOrBlank()) {
            val apiUrl = "https://www.googleapis.com/drive/v3/files/" +
                "${java.net.URLEncoder.encode(fileId, "UTF-8")}?alt=media"
            val direct = downloadRange(apiUrl, accessToken)
            if (direct != null && direct.size >= 64) {
                return direct
            }
        }
        val publicUrl = MusicDrivePolicy.directDownloadUrl(fileId)
        return downloadRange(publicUrl, null)
    }

    private fun downloadRange(startUrl: String, accessToken: String?): ByteArray? {
        var currentUrl = startUrl
        for (step in 0 until MAX_REDIRECTS) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Range", "bytes=0-${RANGE_BYTES - 1}")
                if (!accessToken.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $accessToken")
                }
            }
            try {
                val code = conn.responseCode
                val isRedirect = code == HttpURLConnection.HTTP_MOVED_TEMP ||
                    code == HttpURLConnection.HTTP_MOVED_PERM ||
                    code == HttpURLConnection.HTTP_SEE_OTHER ||
                    code == 307 || code == 308
                if (isRedirect) {
                    val loc = conn.getHeaderField("Location")
                    if (loc.isNullOrBlank()) {
                        return null
                    }
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    return null
                }
                val contentType = conn.contentType.orEmpty().lowercase()
                if (contentType.startsWith("text/html")) {
                    return null
                }
                return readUpToLimit(conn.inputStream, RANGE_BYTES)
            } catch (_: Exception) {
                return null
            } finally {
                conn.disconnect()
            }
        }
        return null
    }

    private fun readUpToLimit(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 65_536))
        val buf = ByteArray(16_384)
        var total = 0
        input.use { stream ->
            while (total < maxBytes) {
                val toRead = minOf(buf.size, maxBytes - total)
                val read = stream.read(buf, 0, toRead)
                if (read <= 0) {
                    break
                }
                out.write(buf, 0, read)
                total += read
            }
        }
        return out.toByteArray()
    }

    internal fun extractEmbeddedImage(raw: ByteArray): ByteArray? {
        if (raw.size < 32) {
            return null
        }
        if (raw[0] == 'O'.code.toByte() && raw[1] == 'g'.code.toByte() &&
            raw[2] == 'g'.code.toByte() && raw[3] == 'S'.code.toByte()
        ) {
            return extractFromOgg(raw)
        }
        if (raw[0] == 'I'.code.toByte() && raw[1] == 'D'.code.toByte() && raw[2] == '3'.code.toByte()) {
            return extractFromId3v2(raw)
        }
        return null
    }

    private fun extractFromOgg(raw: ByteArray): ByteArray? {
        val packet = ByteArrayOutputStream()
        var offset = 0
        var pageIndex = 0

        while (offset + OGG_HEADER_SIZE <= raw.size) {
            if (raw[offset] != 'O'.code.toByte() || raw[offset + 1] != 'g'.code.toByte() ||
                raw[offset + 2] != 'g'.code.toByte() || raw[offset + 3] != 'S'.code.toByte()
            ) {
                break
            }
            val segCount = raw[offset + 26].toInt() and 0xFF
            val segStart = offset + OGG_HEADER_SIZE
            val segEnd = segStart + segCount
            if (segEnd > raw.size) {
                break
            }
            var payloadSize = 0
            for (i in segStart until segEnd) {
                payloadSize += raw[i].toInt() and 0xFF
            }
            val payloadEnd = segEnd + payloadSize
            if (payloadEnd > raw.size) {
                break
            }

            if (pageIndex >= 1) {
                var pOff = segEnd
                for (i in segStart until segEnd) {
                    val segLen = raw[i].toInt() and 0xFF
                    packet.write(raw, pOff, segLen)
                    pOff += segLen
                    if (segLen < 255) {
                        val completed = packet.toByteArray()
                        packet.reset()
                        val found = extractPictureFromVorbisComment(completed)
                        if (found != null) {
                            return found
                        }
                    }
                }
            }
            offset = payloadEnd
            pageIndex++
        }
        return null
    }

    private fun extractPictureFromVorbisComment(packet: ByteArray): ByteArray? {
        val offset = when {
            packet.size > 7 && packet[0] == 0x03.toByte() &&
                String(packet, 1, 6, Charsets.US_ASCII) == "vorbis" -> 7
            packet.size > 8 &&
                String(packet, 0, 8, Charsets.US_ASCII) == "OpusTags" -> 8
            else -> return null
        }
        val buf = ByteBuffer.wrap(packet, offset, packet.size - offset).slice().order(ByteOrder.LITTLE_ENDIAN)
        if (buf.remaining() < 4) {
            return null
        }
        val vendorLen = buf.int
        if (vendorLen < 0 || vendorLen > buf.remaining()) {
            return null
        }
        buf.position(buf.position() + vendorLen)
        if (buf.remaining() < 4) {
            return null
        }
        val commentCount = buf.int
        for (i in 0 until commentCount) {
            if (buf.remaining() < 4) {
                break
            }
            val len = buf.int
            if (len < 0 || len > buf.remaining()) {
                break
            }
            val bytes = ByteArray(len)
            buf.get(bytes)
            val entry = String(bytes, Charsets.UTF_8)
            val eq = entry.indexOf('=')
            if (eq > 0 && entry.substring(0, eq).equals("METADATA_BLOCK_PICTURE", ignoreCase = true)) {
                val b64 = entry.substring(eq + 1).trim()
                val decoded = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: continue
                val img = parseFlacPictureBlock(decoded)
                if (img != null) {
                    return img
                }
            }
        }
        return null
    }

    private fun parseFlacPictureBlock(block: ByteArray): ByteArray? {
        val buf = ByteBuffer.wrap(block).order(ByteOrder.BIG_ENDIAN)
        if (buf.remaining() < 32) {
            return null
        }
        buf.int // picture type
        val mimeLen = buf.int
        if (mimeLen < 0 || mimeLen > buf.remaining()) {
            return null
        }
        buf.position(buf.position() + mimeLen)
        if (buf.remaining() < 4) {
            return null
        }
        val descLen = buf.int
        if (descLen < 0 || descLen > buf.remaining()) {
            return null
        }
        buf.position(buf.position() + descLen)
        if (buf.remaining() < 20) {
            return null
        }
        buf.position(buf.position() + 16) // width, height, depth, colors
        val dataLen = buf.int
        if (dataLen <= 0 || dataLen > buf.remaining()) {
            return null
        }
        val imageBytes = ByteArray(dataLen)
        buf.get(imageBytes)
        return imageBytes
    }

    private fun extractFromId3v2(raw: ByteArray): ByteArray? {
        if (raw.size < 10) {
            return null
        }
        val version = raw[3].toInt() and 0xFF
        if (version != 3 && version != 4) {
            return null
        }
        val tagSize = syncSafeInt(raw, 6)
        val limit = minOf(raw.size, 10 + tagSize)
        var pos = 10
        while (pos + 10 <= limit) {
            val frameId = String(raw, pos, 4, Charsets.US_ASCII)
            if (frameId[0] == '\u0000') {
                break
            }
            val frameSize = if (version == 4) {
                syncSafeInt(raw, pos + 4)
            } else {
                ByteBuffer.wrap(raw, pos + 4, 4).order(ByteOrder.BIG_ENDIAN).int
            }
            val dataStart = pos + 10
            if (frameSize <= 0 || dataStart + frameSize > limit) {
                break
            }
            if (frameId == "APIC") {
                val img = parseId3Apic(raw, dataStart, frameSize)
                if (img != null) {
                    return img
                }
            }
            pos = dataStart + frameSize
        }
        return null
    }

    private fun parseId3Apic(raw: ByteArray, start: Int, size: Int): ByteArray? {
        val end = start + size
        if (size < 10) {
            return null
        }
        val encoding = raw[start].toInt() and 0xFF
        var p = start + 1
        while (p < end && raw[p] != 0.toByte()) {
            p++
        }
        p += 2 // skip null + picture type
        if (p >= end) {
            return null
        }
        if (encoding == 1 || encoding == 2) {
            while (p + 1 < end && !(raw[p] == 0.toByte() && raw[p + 1] == 0.toByte())) {
                p += 2
            }
            p += 2
        } else {
            while (p < end && raw[p] != 0.toByte()) {
                p++
            }
            p += 1
        }
        if (p >= end) {
            return null
        }
        return raw.copyOfRange(p, end)
    }

    private fun syncSafeInt(raw: ByteArray, offset: Int): Int {
        return ((raw[offset].toInt() and 0x7F) shl 21) or
            ((raw[offset + 1].toInt() and 0x7F) shl 14) or
            ((raw[offset + 2].toInt() and 0x7F) shl 7) or
            (raw[offset + 3].toInt() and 0x7F)
    }

    private fun writeScaledThumb(imageBytes: ByteArray, dest: File): Boolean {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) {
                return false
            }
            var sample = 1
            while (maxDim / sample > THUMB_MAX_EDGE * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size, opts)
                ?: return false
            val scale = minOf(1f, THUMB_MAX_EDGE.toFloat() / maxOf(decoded.width, decoded.height).toFloat())
            val outBmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true
                ).also { decoded.recycle() }
            } else {
                decoded
            }
            FileOutputStream(dest).use { fos ->
                outBmp.compress(Bitmap.CompressFormat.JPEG, THUMB_JPEG_QUALITY, fos)
            }
            outBmp.recycle()
            dest.isFile && dest.length() > 0L
        } catch (_: Exception) {
            dest.delete()
            false
        }
    }
}
