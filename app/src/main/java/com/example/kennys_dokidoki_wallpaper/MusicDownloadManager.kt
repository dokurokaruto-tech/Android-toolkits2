package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class MusicDownloadState(
    val active: Boolean = false,
    val currentFileId: String? = null,
    val activeFileIds: Set<String> = emptySet(),
    val currentFileName: String = "",
    val currentPercent: Int = 0,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val failedNames: List<String> = emptyList(),
    val statusMessage: String = ""
)

/**
 * Google Drive フォルダ内の楽曲を最大12並列・Drive API v3 直接ストリーミングで
 * 超高速一括ダウンロードし、メタデータ抽出・プレイリスト登録までを一貫して行う。
 */
object MusicDownloadManager {

    private const val MAX_PARALLEL_DOWNLOADS = 12
    private const val BATCH_FLUSH_SIZE = 6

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
            val downloadedIds = Collections.synchronizedList(mutableListOf<String>())
            val failedNames = Collections.synchronizedList(mutableListOf<String>())
            val activeIds = ConcurrentHashMap.newKeySet<String>()
            val pendingFlush = Collections.synchronizedList(mutableListOf<MusicTrack>())
            val completedCounter = AtomicInteger(0)
            var folderCoverPath: String? = null

            _state.value = MusicDownloadState(
                active = true,
                totalCount = total,
                completedCount = 0,
                statusMessage = "Preparing fast sync (${MAX_PARALLEL_DOWNLOADS}x parallel)..."
            )

            // GAS 直接セッションが使える場合は Drive API v3 OAuth トークンを1回だけ取得
            val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
            val accessToken = if (gasUrl.isNotBlank() && gasToken.isNotBlank()) {
                runCatching {
                    DriveSessionCache.acquire(app, gasUrl, gasToken).accessToken
                }.getOrNull()
            } else {
                null
            }
            val modeLabel = if (!accessToken.isNullOrBlank()) "${MAX_PARALLEL_DOWNLOADS}x Direct" else "${MAX_PARALLEL_DOWNLOADS}x Parallel"

            if (syncPlaylist && coverEntry != null) {
                val coverFile = MusicLibraryStore.artFileFor(app, "folder_$folderId")
                if (coverFile.isFile) {
                    folderCoverPath = coverFile.absolutePath
                } else {
                    runCatching {
                        downloadFileFast(accessToken, coverEntry.id, coverFile)
                        folderCoverPath = coverFile.absolutePath
                    }
                }
            }

            try {
                val semaphore = Semaphore(MAX_PARALLEL_DOWNLOADS)
                coroutineScope {
                    entries.map { entry ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                val existing = MusicLibraryStore.findTrackByDriveId(entry.id)
                                if (existing != null) {
                                    downloadedIds.add(existing.id)
                                    val done = completedCounter.incrementAndGet()
                                    publishProgress(done, total, modeLabel, entry.name, activeIds)
                                    return@withPermit
                                }

                                activeIds.add(entry.id)
                                publishProgress(completedCounter.get(), total, modeLabel, entry.name, activeIds)
                                try {
                                    val track = downloadAndExtractTrack(app, accessToken, folderId, folderName, entry)
                                    downloadedIds.add(track.id)
                                    val toFlush = synchronized(pendingFlush) {
                                        pendingFlush.add(track)
                                        if (pendingFlush.size >= BATCH_FLUSH_SIZE) {
                                            val copy = pendingFlush.toList()
                                            pendingFlush.clear()
                                            copy
                                        } else {
                                            emptyList()
                                        }
                                    }
                                    if (toFlush.isNotEmpty()) {
                                        MusicLibraryStore.upsertTracksBatch(app, toFlush)
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    failedNames.add(entry.name)
                                } finally {
                                    activeIds.remove(entry.id)
                                    val done = completedCounter.incrementAndGet()
                                    publishProgress(done, total, modeLabel, entry.name, activeIds)
                                }
                            }
                        }
                    }.awaitAll()
                }

                val remainingFlush = synchronized(pendingFlush) {
                    val copy = pendingFlush.toList()
                    pendingFlush.clear()
                    copy
                }
                if (remainingFlush.isNotEmpty()) {
                    MusicLibraryStore.upsertTracksBatch(app, remainingFlush)
                }

                if (syncPlaylist && downloadedIds.isNotEmpty()) {
                    MusicLibraryStore.upsertDrivePlaylist(
                        context = app,
                        folderId = folderId,
                        folderName = folderName,
                        coverPath = folderCoverPath,
                        newTrackIds = downloadedIds.toList()
                    )
                }

                val summary = if (failedNames.isEmpty()) {
                    "Downloaded ${downloadedIds.size} songs"
                } else {
                    "${downloadedIds.size} downloaded / ${failedNames.size} failed"
                }
                _state.value = MusicDownloadState(
                    active = false,
                    completedCount = total,
                    totalCount = total,
                    failedNames = failedNames.toList(),
                    statusMessage = summary
                )
                onFinished(downloadedIds.size, failedNames.size)
            } catch (_: CancellationException) {
                val remainingFlush = synchronized(pendingFlush) {
                    val copy = pendingFlush.toList()
                    pendingFlush.clear()
                    copy
                }
                if (remainingFlush.isNotEmpty()) {
                    MusicLibraryStore.upsertTracksBatch(app, remainingFlush)
                }
                _state.value = MusicDownloadState(
                    active = false,
                    statusMessage = "Download cancelled"
                )
            }
        }
    }

    fun cancelDownloads() {
        batchJob?.cancel()
        batchJob = null
    }

    private fun publishProgress(
        done: Int,
        total: Int,
        modeLabel: String,
        latestName: String,
        activeIds: Set<String>
    ) {
        val snapshotIds = activeIds.toSet()
        _state.value = MusicDownloadState(
            active = true,
            currentFileId = snapshotIds.firstOrNull(),
            activeFileIds = snapshotIds,
            currentFileName = latestName,
            currentPercent = 0,
            completedCount = done,
            totalCount = total,
            statusMessage = "$modeLabel ($done / $total): $latestName"
        )
    }

    private suspend fun downloadFileFast(
        accessToken: String?,
        fileId: String,
        destFile: java.io.File
    ) {
        if (!accessToken.isNullOrBlank()) {
            val directOk = runCatching {
                GoogleDriveClient.downloadFileDirect(accessToken, fileId, destFile)
                true
            }.getOrDefault(false)
            if (directOk) {
                return
            }
        }
        GoogleDriveClient.downloadFile(fileId, destFile)
    }

    private suspend fun downloadAndExtractTrack(
        app: Context,
        accessToken: String?,
        folderId: String,
        folderName: String,
        entry: DriveRemoteEntry
    ): MusicTrack {
        val trackId = UUID.randomUUID().toString()
        val ext = MusicDrivePolicy.extensionOf(entry.name).ifEmpty { "mp3" }
        val audioFile = MusicLibraryStore.audioFileFor(app, trackId, ext)

        downloadFileFast(accessToken, entry.id, audioFile)
        MusicFileHashCache.recordFileHash(app, audioFile)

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

        val fileTitle = entry.name.substringBeforeLast('.').trim().ifEmpty { meta.title }
        val leadingSilenceMs = MusicLeadingSilenceAnalyzer.analyzeFile(audioFile, meta.durationMs)
        return MusicTrack(
            id = trackId,
            driveFileId = entry.id,
            title = fileTitle,
            artist = meta.artist,
            album = meta.album,
            durationMs = meta.durationMs,
            localPath = audioFile.absolutePath,
            artPath = meta.artPath,
            thumbPath = meta.thumbPath,
            driveFolderId = folderId,
            isFavorite = false,
            addedAtMs = System.currentTimeMillis(),
            leadingSilenceMs = leadingSilenceMs
        )
    }
}
