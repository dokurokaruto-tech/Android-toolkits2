package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.util.UUID

/**
 * SAF（端末ファイル選択）から選ばれた音声ファイルをアプリ内部領域へコピーし、
 * メタデータ抽出のうえライブラリへ登録するインポーター。
 */
internal object MusicLocalImporter {

    private const val BUFFER_SIZE = 16 * 1024

    suspend fun importUris(context: Context, uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        var imported = 0
        for (uri in uris) {
            runCatching {
                val fileName = resolveDisplayName(app, uri) ?: "track_${System.currentTimeMillis()}.mp3"
                val ext = MusicDrivePolicy.extensionOf(fileName).ifEmpty { "mp3" }
                val trackId = UUID.randomUUID().toString()
                val destFile = MusicLibraryStore.audioFileFor(app, trackId, ext)

                app.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) {
                                break
                            }
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                } ?: return@runCatching

                val (fallbackTitle, fallbackArtist) = MusicDrivePolicy.parseFileNameMeta(fileName, "Local")
                val artFile = MusicLibraryStore.artFileFor(app, trackId)
                val thumbFile = MusicLibraryStore.thumbFileFor(app, trackId)
                val meta = MusicMetadataReader.extract(
                    audioFile = destFile,
                    artDestFile = artFile,
                    thumbDestFile = thumbFile,
                    fallbackTitle = fallbackTitle,
                    fallbackArtist = fallbackArtist,
                    fallbackAlbum = "Local Songs"
                )
                val fileTitle = fileName.substringBeforeLast('.').trim().ifEmpty { meta.title }
                val existingCustom = OggVorbisTagWriter.readCustomMeta(destFile)
                val leadingSilenceMs = if (existingCustom.hasLeadingSilenceTag && existingCustom.leadingSilenceMs >= 0L) {
                    existingCustom.leadingSilenceMs
                } else {
                    val detected = MusicLeadingSilenceAnalyzer.analyzeFile(destFile, meta.durationMs)
                    if (detected > 0L && ext.equals("ogg", ignoreCase = true)) {
                        runCatching { OggVorbisTagWriter.updateIntroSkipTag(destFile, detected) }
                    }
                    detected
                }
                MusicLibraryStore.upsertTrack(
                    app,
                    MusicTrack(
                        id = trackId,
                        driveFileId = null,
                        title = fileTitle,
                        artist = meta.artist,
                        album = meta.album,
                        durationMs = meta.durationMs,
                        localPath = destFile.absolutePath,
                        artPath = meta.artPath,
                        thumbPath = meta.thumbPath,
                        driveFolderId = null,
                        isFavorite = false,
                        addedAtMs = System.currentTimeMillis(),
                        leadingSilenceMs = leadingSilenceMs
                    )
                )
                imported++
            }
        }
        imported
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        return cursor.getString(idx)
                    }
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
