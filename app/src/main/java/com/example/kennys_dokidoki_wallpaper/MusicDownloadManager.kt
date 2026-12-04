package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

data class MusicDownloadState(
    val active: Boolean = false,
    val currentFileId: String? = null,
    val currentFileName: String = "",
    val currentPercent: Int = 0,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val failedNames: List<String> = emptyList(),
    val statusMessage: String = ""
)

/**
 * Google Drive フォルダ内の個別曲・一括ダウンロードを直列実行し、
 * ID3 メタデータ抽出とプレイリスト自動登録までを一貫して行うコーディネーター。
 */
object MusicDownloadManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(MusicDownloadState())
    val state: StateFlow<MusicDownloadState> = _state.asStateFlow()

    private var batchJob: Job? = null

    fun downloadEntries(
        context: Context,
        folderId: String,
        folderName: String,
        entries: List<DriveRemoteEntry>,
        syncPlaylist: Boolean,
        coverEntry: DriveRemoteEntry? = null,
        onFinished: (downloaded: Int, failed: Int) -> Unit = { _, _ -> }
    ) {
        if (entries.isEmpty()) {
            onFinished(0, 0)
            return
        }
        val app = context.applicationContext
        batchJob?.cancel()
        batchJob = scope.launch {
            MusicLibraryStore.ensureLoaded(app)
            val total = entries.size
            val downloadedIds = mutableListOf<String>()
            val failedNames = mutableListOf<String>()
            var folderCoverPath: String? = null

            _state.value = MusicDownloadState(
                active = true,
                totalCount = total,
                completedCount = 0,
                statusMessage = "0 / $total 曲をダウンロード中..."
            )

            // フォルダ内にジャケット画像があればプレイリストカバーとして保存する。
            if (syncPlaylist && coverEntry != null) {
                val coverFile = MusicLibraryStore.artFileFor(app, "folder_$folderId")
                if (coverFile.isFile) {
                    folderCoverPath = coverFile.absolutePath
                } else {
                    runCatching {
                        GoogleDriveClient.downloadFile(coverEntry.id, coverFile)
                        folderCoverPath = coverFile.absolutePath
                    }
                }
            }

            try {
                for ((index, entry) in entries.withIndex()) {
                    _state.value = _state.value.copy(
                        currentFileId = entry.id,
                        currentFileName = entry.name,
                        currentPercent = 0,
                        completedCount = index,
                        statusMessage = "${index + 1} / $total: ${entry.name}"
                    )

                    val existing = MusicLibraryStore.findTrackByDriveId(entry.id)
                    if (existing != null) {
                        downloadedIds.add(existing.id)
                        continue
                    }

                    try {
                        val track = downloadSingleTrack(app, folderId, folderName, entry)
                        downloadedIds.add(track.id)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        failedNames.add(entry.name)
                    }
                }

                if (syncPlaylist && downloadedIds.isNotEmpty()) {
                    MusicLibraryStore.upsertDrivePlaylist(
                        context = app,
                        folderId = folderId,
                        folderName = folderName,
                        coverPath = folderCoverPath,
                        newTrackIds = downloadedIds
                    )
                }

                val summary = if (failedNames.isEmpty()) {
                    "${downloadedIds.size} 曲のダウンロードが完了しました"
                } else {
                    "${downloadedIds.size} 曲完了 / ${failedNames.size} 曲失敗"
                }
                _state.value = MusicDownloadState(
                    active = false,
                    completedCount = total,
                    totalCount = total,
                    failedNames = failedNames,
                    statusMessage = summary
                )
                onFinished(downloadedIds.size, failedNames.size)
            } catch (_: CancellationException) {
                _state.value = MusicDownloadState(
                    active = false,
                    statusMessage = "ダウンロードをキャンセルしました"
                )
            }
        }
    }

    fun cancelDownloads() {
        batchJob?.cancel()
        batchJob = null
    }

    private suspend fun downloadSingleTrack(
        app: Context,
        folderId: String,
        folderName: String,
        entry: DriveRemoteEntry
    ): MusicTrack {
        val trackId = UUID.randomUUID().toString()
        val ext = MusicDrivePolicy.extensionOf(entry.name).ifEmpty { "mp3" }
        val audioFile = MusicLibraryStore.audioFileFor(app, trackId, ext)

        GoogleDriveClient.downloadFile(entry.id, audioFile) { copied, totalBytes ->
            val pct = if (totalBytes > 0L) {
                ((copied * 100L) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }
            if (pct != _state.value.currentPercent) {
                _state.value = _state.value.copy(currentPercent = pct)
            }
        }

        val (fallbackTitle, fallbackArtist) = MusicDrivePolicy.parseFileNameMeta(entry.name, folderName)
        val artFile = MusicLibraryStore.artFileFor(app, trackId)
        val thumbFile = MusicLibraryStore.thumbFileFor(app, trackId)
        val meta = MusicMetadataReader.extract(
            audioFile = audioFile,
            artDestFile = artFile,
            thumbDestFile = thumbFile,
            fallbackTitle = fallbackTitle,
            fallbackArtist = fallbackArtist,
            fallbackAlbum = folderName
        )

        val track = MusicTrack(
            id = trackId,
            driveFileId = entry.id,
            title = meta.title,
            artist = meta.artist,
            album = meta.album,
            durationMs = meta.durationMs,
            localPath = audioFile.absolutePath,
            artPath = meta.artPath,
            thumbPath = meta.thumbPath,
            driveFolderId = folderId,
            isFavorite = false,
            addedAtMs = System.currentTimeMillis()
        )
        return MusicLibraryStore.upsertTrack(app, track)
    }
}
