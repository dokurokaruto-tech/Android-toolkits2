package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

data class TrackEditResult(
    val track: MusicTrack,
    val embeddedInAudio: Boolean
)

/**
 * 楽曲メタデータ・ジャケット画像のローカル保存（OGGタグ書き換え含む）と
 * Google Drive 上書きアップロードを調整するサービス層。
 */
internal object MusicTrackEditor {

    private const val EXT_OGG = "ogg"
    private const val MIME_OGG = "audio/ogg"
    private const val MIME_MP3 = "audio/mpeg"
    private const val MIME_M4A = "audio/mp4"
    private const val MIME_FLAC = "audio/flac"
    private const val MIME_OCTET = "application/octet-stream"
    private const val MAX_IMAGE_BYTES = 16 * 1024 * 1024

    private val INVALID_FILENAME_CHARS = Regex("""[\\/:*?"<>|]""")

    suspend fun saveEdits(
        context: Context,
        track: MusicTrack,
        newTitle: String,
        newArtist: String,
        newAlbum: String,
        newCoverRawBytes: ByteArray?
    ): TrackEditResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val cleanTitle = newTitle.trim().ifEmpty { track.title }
        val cleanArtist = newArtist.trim().ifEmpty { track.artist }
        val cleanAlbum = newAlbum.trim()

        var nextArtPath = track.artPath
        var nextThumbPath = track.thumbPath
        var coverJpegForAudio: ByteArray? = null

        // 新ジャケットが選ばれた場合は 512px アートと 150px サムネイルを別キーで保存し、Glide キャッシュを更新させる。
        if (newCoverRawBytes != null && newCoverRawBytes.isNotEmpty()) {
            val artKey = "${track.id}_${System.currentTimeMillis()}"
            val artFile = MusicLibraryStore.artFileFor(app, artKey)
            val thumbFile = MusicLibraryStore.thumbFileFor(app, artKey)
            val (savedArt, savedThumb) = MusicMetadataReader.saveArtFromBytes(
                bytes = newCoverRawBytes,
                artDestFile = artFile,
                thumbDestFile = thumbFile
            )
            if (savedArt != null) {
                deleteIfChanged(track.artPath, savedArt)
                deleteIfChanged(track.thumbPath, savedThumb)
                nextArtPath = savedArt
                nextThumbPath = savedThumb
                coverJpegForAudio = File(savedArt).readBytes()
            }
        }

        val audioFile = File(track.localPath)
        val isOgg = MusicDrivePolicy.extensionOf(audioFile.name) == EXT_OGG
        var embeddedInAudio = false
        if (isOgg && audioFile.isFile) {
            val coverMode = if (coverJpegForAudio != null) {
                CoverUpdateMode.REPLACE
            } else {
                CoverUpdateMode.KEEP
            }
            OggVorbisTagWriter.updateTags(
                oggFile = audioFile,
                title = cleanTitle,
                artist = cleanArtist,
                album = cleanAlbum,
                coverMode = coverMode,
                coverJpeg = coverJpegForAudio
            )
            embeddedInAudio = true
        }

        val updated = track.copy(
            title = cleanTitle,
            artist = cleanArtist,
            album = cleanAlbum,
            artPath = nextArtPath,
            thumbPath = nextThumbPath
        )
        val saved = MusicLibraryStore.upsertTrack(app, updated)
        TrackEditResult(track = saved, embeddedInAudio = embeddedInAudio)
    }

    suspend fun overwriteOnDrive(context: Context, track: MusicTrack): String = withContext(Dispatchers.IO) {
        val fileId = track.driveFileId?.trim()
        if (fileId.isNullOrEmpty()) {
            throw IOException("この曲は Google Drive に紐づいていません。")
        }
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(context)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 上書き設定（GAS URL とトークン）を先に登録してください。")
        }
        val audioFile = File(track.localPath)
        if (!audioFile.isFile) {
            throw IOException("端末内の音声ファイルが見つかりません。")
        }
        val ext = MusicDrivePolicy.extensionOf(audioFile.name).ifEmpty { EXT_OGG }
        val remoteFileName = "${sanitizeFileName(track.title)}.$ext"
        GoogleDriveClient.overwriteFile(
            webAppUrl = webAppUrl,
            token = token,
            fileId = fileId,
            fileName = remoteFileName,
            audioFile = audioFile,
            mimeType = mimeTypeFor(ext)
        )
    }

    suspend fun readImageBytes(context: Context, uri: Uri): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            context.applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBytes()
                if (bytes.size > MAX_IMAGE_BYTES) null else bytes
            }
        }.getOrNull()
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = INVALID_FILENAME_CHARS.replace(raw.trim(), "_")
            .trim()
            .trimEnd('.', ' ')
        return cleaned.ifEmpty { "track" }
    }

    private fun mimeTypeFor(ext: String): String = when (ext.lowercase()) {
        EXT_OGG -> MIME_OGG
        "mp3" -> MIME_MP3
        "m4a", "aac" -> MIME_M4A
        "flac" -> MIME_FLAC
        else -> MIME_OCTET
    }

    private fun deleteIfChanged(oldPath: String?, newPath: String?) {
        if (!oldPath.isNullOrBlank() && oldPath != newPath) {
            runCatching { File(oldPath).delete() }
        }
    }
}
