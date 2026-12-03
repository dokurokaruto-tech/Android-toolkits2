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
    val artPath: String?
)

/**
 * ダウンロード済み音声ファイルから ID3 タグ（曲名・アーティスト・時間・ジャケット画像）を取り出す。
 */
object MusicMetadataReader {

    private const val ART_MAX_DIMENSION = 512
    private const val ART_JPEG_QUALITY = 86

    suspend fun extract(
        audioFile: File,
        artDestFile: File,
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
            val artPath = saveEmbeddedArt(retriever.embeddedPicture, artDestFile)

            ExtractedTrackMeta(
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                artPath = artPath
            )
        } catch (_: Exception) {
            ExtractedTrackMeta(
                title = fallbackTitle,
                artist = fallbackArtist,
                album = fallbackAlbum,
                durationMs = 0L,
                artPath = null
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun saveEmbeddedArt(bytes: ByteArray?, destFile: File): String? {
        if (bytes == null || bytes.isEmpty()) {
            return null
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
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
            val parent = destFile.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            FileOutputStream(destFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, ART_JPEG_QUALITY, out)
            }
            bitmap.recycle()
            destFile.absolutePath
        } catch (_: Exception) {
            null
        }
    }
}
