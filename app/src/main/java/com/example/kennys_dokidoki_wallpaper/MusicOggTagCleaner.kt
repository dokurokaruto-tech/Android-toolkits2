package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal data class OggTagCleanupResult(
    val scannedCount: Int,
    val cleanedCount: Int,
    val skippedCount: Int,
    val failedCount: Int
)

/**
 * 端末内ライブラリにある .ogg ファイルからアプリ独自の LUNARTUNE_INTRO_SKIP_MS タグのみを一括削除するサービス層。
 * MusicLibraryStore（JSON）側の leadingSilenceMs は一切変更せず保持し、書き換えたファイルの MD5 キャッシュだけを更新する。
 */
internal object MusicOggTagCleaner {

    suspend fun removeIntroSkipTagsFromLibrary(
        context: Context,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): OggTagCleanupResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        MusicFileHashCache.ensureLoaded(app)

        val oggFiles = MusicLibraryStore.snapshot.value.tracks
            .map { File(it.localPath) }
            .filter { it.isFile && it.name.endsWith(".ogg", ignoreCase = true) }
            .distinctBy { it.absolutePath }

        val total = oggFiles.size
        var cleaned = 0
        var skipped = 0
        var failed = 0

        for ((index, file) in oggFiles.withIndex()) {
            val outcome = runCatching {
                OggVorbisTagWriter.removeIntroSkipTag(file)
            }
            if (outcome.isFailure) {
                failed++
            } else if (outcome.getOrDefault(false)) {
                MusicFileHashCache.getOrComputeMd5(app, file)
                cleaned++
            } else {
                skipped++
            }
            onProgress(index + 1, total)
        }

        MusicFileHashCache.flushIfDirty(app)
        OggTagCleanupResult(
            scannedCount = total,
            cleanedCount = cleaned,
            skippedCount = skipped,
            failedCount = failed
        )
    }
}
