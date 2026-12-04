package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

data class ExtractedTrackMeta(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val artPath: String?,
    val thumbPath: String? = null
)

/**
 * ダウンロード済み音声ファイルから ID3 タグ（曲名・アーティスト・時間・ジャケット画像）を取り出す。
 */
object MusicMetadataReader {

    private const val ART_MAX_DIMENSION = 512
    private const val ART_JPEG_QUALITY = 86
    private const val THUMB_MAX_DIMENSION = 150
    private const val THUMB_JPEG_QUALITY = 80

    suspend fun extract(
        audioFile: File,
        artDestFile: File,
        thumbDestFile: File,
        fallbackTitle: String,
        fallbackArtist: String,
        fallbackAlbum: String
    ): ExtractedTrackMeta = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(audioFile.absolutePath)
            val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: fallbackTitle
            val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                ?: fallbackArtist
            val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: fallbackAlbum
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?: 0L
            val (artPath, thumbPath) = saveArtAndThumb(
                retriever.embeddedPicture,
                artDestFile,
                thumbDestFile
            )

            ExtractedTrackMeta(
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                artPath = artPath,
                thumbPath = thumbPath
            )
        } catch (_: Exception) {
            ExtractedTrackMeta(
                title = fallbackTitle,
                artist = fallbackArtist,
                album = fallbackAlbum,
                durationMs = 0L,
                artPath = null,
                thumbPath = null
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun saveArtFromBytes(
        bytes: ByteArray,
        artDestFile: File,
        thumbDestFile: File
    ): Pair<String?, String?> = saveArtAndThumb(bytes, artDestFile, thumbDestFile)

    private fun saveArtAndThumb(
        bytes: ByteArray?,
        artDestFile: File,
        thumbDestFile: File
    ): Pair<String?, String?> {
        if (bytes == null || bytes.isEmpty()) {
            return null to null
        }
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
            var sampleSize = 1
            while (maxSide / sampleSize > ART_MAX_DIMENSION) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                ?: return null to null

            try {
                val artPath = writeJpeg(bitmap, artDestFile, ART_JPEG_QUALITY)
                val thumbPath = saveThumb(bitmap, thumbDestFile)
                artPath to thumbPath
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) {
            null to null
        }
    }

    // 一覧・ミニプレイヤーの負荷を抑えるため、最大150pxの圧縮サムネイルを事前生成する。
    private fun saveThumb(source: Bitmap, destFile: File): String? {
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) {
            return null
        }
        val maxSide = maxOf(width, height)
        if (maxSide <= THUMB_MAX_DIMENSION) {
            return writeJpeg(source, destFile, THUMB_JPEG_QUALITY)
        }
        val scale = THUMB_MAX_DIMENSION.toFloat() / maxSide.toFloat()
        val dstW = (width * scale).toInt().coerceAtLeast(1)
        val dstH = (height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, dstW, dstH, true)
        return try {
            writeJpeg(scaled, destFile, THUMB_JPEG_QUALITY)
        } finally {
            if (scaled !== source) {
                scaled.recycle()
            }
        }
    }

    private fun writeJpeg(bitmap: Bitmap, destFile: File, quality: Int): String? {
        return try {
            val parent = destFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            FileOutputStream(destFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            }
            destFile.absolutePath
        } catch (_: Exception) {
            null
        }
    }
}
