package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

internal data class TrackDiffCandidate(
    val track: MusicTrack,
    val remoteMeta: DriveFileMeta,
    val stagedAudioFile: File,
    val stagedArtFile: File?,
    val stagedThumbFile: File?,
    val remoteExtracted: ExtractedTrackMeta,
    val localArtWidth: Int,
    val localArtHeight: Int,
    val remoteArtWidth: Int,
    val remoteArtHeight: Int,
    val localFileSizeBytes: Long,
    val remoteFileSizeBytes: Long,
    val coverChanged: Boolean,
    val changeReasons: List<String>,
    var selected: Boolean = true
)

internal data class DiffScanResult(
    val checkedTrackCount: Int,
    val candidates: List<TrackDiffCandidate>,
    val errorMessage: String? = null
)

/**
 * スマホ内楽曲と Google Drive 上の楽曲を MD5 で 1 バイト単位比較し、
 * 差分のある曲だけをステージング領域へ取得して視覚的差分プレビューを提供するサービス層。
 */
internal object MusicDriveDiffSync {

    private const val DIR_STAGE = "music_diff_stage"
    private const val HASH_PARALLELISM = 6
    private const val PROGRESS_STEP = 25

    fun hasByteDiff(
        localMd5: String,
        localSize: Long,
        remoteMd5: String,
        remoteSize: Long
    ): Boolean {
        if (remoteMd5.isNotBlank() && localMd5.isNotBlank()) {
            return !remoteMd5.equals(localMd5, ignoreCase = true)
        }
        if (remoteSize > 0L && localSize > 0L) {
            return remoteSize != localSize
        }
        return false
    }

    fun buildChangeReasons(
        localTrack: MusicTrack,
        remoteMeta: ExtractedTrackMeta,
        localArtW: Int,
        localArtH: Int,
        remoteArtW: Int,
        remoteArtH: Int,
        coverChanged: Boolean,
        localBytes: Long,
        remoteBytes: Long
    ): List<String> {
        val reasons = ArrayList<String>(5)
        if (coverChanged) {
            val beforeLabel = formatArtSize(localArtW, localArtH)
            val afterLabel = formatArtSize(remoteArtW, remoteArtH)
            val verb = when {
                localArtW <= 0 && remoteArtW > 0 -> "ジャケット追加"
                remoteArtW > localArtW -> "ジャケット高画質化"
                else -> "ジャケット変更"
            }
            reasons.add("$verb ($beforeLabel → $afterLabel)")
        }
        if (localTrack.title != remoteMeta.title) {
            reasons.add("曲名: ${localTrack.title} → ${remoteMeta.title}")
        }
        if (localTrack.artist != remoteMeta.artist) {
            reasons.add("アーティスト: ${localTrack.artist} → ${remoteMeta.artist}")
        }
        if (localTrack.album != remoteMeta.album) {
            reasons.add("アルバム: ${localTrack.album} → ${remoteMeta.album}")
        }
        if (reasons.isEmpty() || localBytes != remoteBytes) {
            reasons.add("ファイルデータ更新 (${formatMb(localBytes)} → ${formatMb(remoteBytes)})")
        }
        return reasons
    }

    suspend fun scanDiffs(
        context: Context,
        onProgress: (String) -> Unit
    ): DiffScanResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        clearStage(app)

        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return@withContext DiffScanResult(
                checkedTrackCount = 0,
                candidates = emptyList(),
                errorMessage = "Drive Sync Settings (GAS) が未設定です。先に GAS URL とトークンを設定してください。"
            )
        }

        val snapshot = MusicLibraryStore.snapshot.value
        val driveTracks = snapshot.tracks.filter { !it.driveFileId.isNullOrBlank() }
        if (driveTracks.isEmpty()) {
            return@withContext DiffScanResult(checkedTrackCount = 0, candidates = emptyList())
        }

        onProgress("Google Drive 認証中...")
        val accessToken = runCatching {
            GoogleDriveClient.requestDirectUploadSession(gasUrl, gasToken).accessToken
        }.getOrElse { exc ->
            return@withContext DiffScanResult(
                checkedTrackCount = 0,
                candidates = emptyList(),
                errorMessage = "Drive 認証に失敗しました: ${exc.message}"
            )
        }

        val folderIds = LinkedHashSet<String>()
        snapshot.driveFolders.forEach { folderIds.add(it.folderId) }
        driveTracks.mapNotNullTo(folderIds) { it.driveFolderId }

        onProgress("Drive フォルダのチェックサム一覧を取得中...")
        val remoteById = HashMap<String, DriveFileMeta>()
        for (fid in folderIds) {
            val files = runCatching {
                GoogleDriveClient.listFolderFileMetaDirect(accessToken, fid)
            }.getOrDefault(emptyList())
            for (f in files) {
                remoteById[f.id] = f
            }
        }

        MusicFileHashCache.ensureLoaded(app)
        onProgress("スマホ内 ${driveTracks.size} 曲と高速照合中...")

        val matchedTargets = ArrayList<Triple<MusicTrack, DriveFileMeta, File>>(driveTracks.size)
        for (track in driveTracks) {
            val fid = track.driveFileId ?: continue
            val remote = remoteById[fid] ?: continue
            val localFile = File(track.localPath)
            if (!localFile.isFile) {
                continue
            }
            matchedTargets.add(Triple(track, remote, localFile))
        }

        val checkedCount = matchedTargets.size
        val changedPairs = Collections.synchronizedList(ArrayList<Pair<MusicTrack, DriveFileMeta>>())
        val doneCounter = AtomicInteger(0)
        val sem = Semaphore(HASH_PARALLELISM)

        coroutineScope {
            matchedTargets.map { (track, remote, localFile) ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val localSize = localFile.length()
                        // サイズ不一致はファイル読み込みなしで即「差分あり」と確定する
                        val isDiff = if (remote.sizeBytes > 0L && localSize != remote.sizeBytes) {
                            true
                        } else {
                            val localMd5 = MusicFileHashCache.getOrComputeMd5(app, localFile)
                            hasByteDiff(localMd5, localSize, remote.md5Checksum, remote.sizeBytes)
                        }
                        if (isDiff) {
                            changedPairs.add(track to remote)
                        }
                        val done = doneCounter.incrementAndGet()
                        if (done % PROGRESS_STEP == 0 || done == checkedCount) {
                            onProgress("スマホ内と照合中 ($done/$checkedCount)...")
                        }
                    }
                }
            }.awaitAll()
        }
        MusicFileHashCache.flushIfDirty(app)

        if (changedPairs.isEmpty()) {
            return@withContext DiffScanResult(checkedTrackCount = checkedCount, candidates = emptyList())
        }

        val stageDir = stageDir(app)
        stageDir.mkdirs()
        val candidates = ArrayList<TrackDiffCandidate>(changedPairs.size)

        changedPairs.forEachIndexed { idx, (track, remote) ->
            onProgress("差分プレビューを作成中 (${idx + 1}/${changedPairs.size}): ${track.title}")
            val ext = MusicDrivePolicy.extensionOf(remote.name).ifEmpty { "ogg" }
            val stagedAudio = File(stageDir, "${track.id}.$ext")
            val stagedArt = File(stageDir, "${track.id}_art.jpg")
            val stagedThumb = File(stageDir, "${track.id}_thumb.jpg")

            val downloaded = runCatching {
                GoogleDriveClient.downloadFileDirect(accessToken, remote.id, stagedAudio)
                true
            }.getOrDefault(false)
            if (!downloaded || !stagedAudio.isFile) {
                return@forEachIndexed
            }

            val remoteExtracted = MusicMetadataReader.extract(
                audioFile = stagedAudio,
                artDestFile = stagedArt,
                thumbDestFile = stagedThumb,
                fallbackTitle = track.title,
                fallbackArtist = track.artist,
                fallbackAlbum = track.album
            )

            val localFile = File(track.localPath)
            val localPic = readEmbeddedPictureInfo(localFile)
            val remotePic = readEmbeddedPictureInfo(stagedAudio)
            val localArtW = if (localPic.width > 0) localPic.width else imageDimensions(track.artPath).first
            val localArtH = if (localPic.height > 0) localPic.height else imageDimensions(track.artPath).second
            val remoteArtW = remotePic.width
            val remoteArtH = remotePic.height
            val coverChanged = localPic.md5 != remotePic.md5 ||
                localArtW != remoteArtW ||
                localArtH != remoteArtH

            val reasons = buildChangeReasons(
                localTrack = track,
                remoteMeta = remoteExtracted,
                localArtW = localArtW,
                localArtH = localArtH,
                remoteArtW = remoteArtW,
                remoteArtH = remoteArtH,
                coverChanged = coverChanged,
                localBytes = localFile.length(),
                remoteBytes = stagedAudio.length()
            )
            candidates.add(
                TrackDiffCandidate(
                    track = track,
                    remoteMeta = remote,
                    stagedAudioFile = stagedAudio,
                    stagedArtFile = remoteExtracted.artPath?.let { File(it) },
                    stagedThumbFile = remoteExtracted.thumbPath?.let { File(it) },
                    remoteExtracted = remoteExtracted,
                    localArtWidth = localArtW,
                    localArtHeight = localArtH,
                    remoteArtWidth = remoteArtW,
                    remoteArtHeight = remoteArtH,
                    localFileSizeBytes = localFile.length(),
                    remoteFileSizeBytes = stagedAudio.length(),
                    coverChanged = coverChanged,
                    changeReasons = reasons
                )
            )
        }

        DiffScanResult(checkedTrackCount = checkedCount, candidates = candidates)
    }

    /** ユーザーが確認・選択した差分候補のみをローカル曲へ反映する（タグ・お気に入り・ループ設定は保持） */
    suspend fun applySelected(
        context: Context,
        selected: List<TrackDiffCandidate>
    ): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        var applied = 0

        for (item in selected) {
            if (!item.stagedAudioFile.isFile) {
                continue
            }
            val destAudio = File(item.track.localPath)
            val copied = runCatching {
                val tmp = File(destAudio.parentFile, "${destAudio.name}.sync_tmp")
                item.stagedAudioFile.copyTo(tmp, overwrite = true)
                if (destAudio.exists()) {
                    destAudio.delete()
                }
                if (!tmp.renameTo(destAudio)) {
                    tmp.copyTo(destAudio, overwrite = true)
                    tmp.delete()
                }
                true
            }.getOrDefault(false)
            if (!copied) {
                continue
            }
            MusicFileHashCache.recordFileHash(app, destAudio)

            // 新しいキーでアート・サムネイルを再生成して Glide キャッシュを確実に更新する
            val artKey = "${item.track.id}_${System.currentTimeMillis()}"
            val newArtFile = MusicLibraryStore.artFileFor(app, artKey)
            val newThumbFile = MusicLibraryStore.thumbFileFor(app, artKey)
            val refreshed = MusicMetadataReader.extract(
                audioFile = destAudio,
                artDestFile = newArtFile,
                thumbDestFile = newThumbFile,
                fallbackTitle = item.remoteExtracted.title,
                fallbackArtist = item.remoteExtracted.artist,
                fallbackAlbum = item.remoteExtracted.album
            )

            deleteOldFile(item.track.artPath, refreshed.artPath)
            deleteOldFile(item.track.thumbPath, refreshed.thumbPath)

            val updated = item.track.copy(
                title = refreshed.title,
                artist = refreshed.artist,
                album = refreshed.album,
                durationMs = if (refreshed.durationMs > 0L) refreshed.durationMs else item.track.durationMs,
                artPath = refreshed.artPath,
                thumbPath = refreshed.thumbPath
            )
            MusicLibraryStore.upsertTrack(app, updated)
            applied++
        }

        if (applied > 0) {
            MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
        }
        clearStage(app)
        applied
    }

    /** ユーザーが選択した差分候補について、スマホ側の編集済みデータで Google Drive 上のファイルを上書きする */
    suspend fun uploadSelectedToDrive(
        context: Context,
        selected: List<TrackDiffCandidate>,
        onProgress: (String) -> Unit
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        var uploaded = 0
        var failed = 0
        selected.forEachIndexed { idx, item ->
            onProgress("Drive を上書き中 (${idx + 1}/${selected.size}): ${item.track.title}")
            val ok = runCatching {
                MusicTrackEditor.overwriteOnDrive(context, item.track)
                true
            }.getOrDefault(false)
            if (ok) {
                uploaded++
            } else {
                failed++
            }
        }
        clearStage(context)
        uploaded to failed
    }

    fun clearStage(context: Context) {
        runCatching {
            val dir = stageDir(context.applicationContext)
            if (dir.exists()) {
                dir.deleteRecursively()
            }
        }
    }

    private fun stageDir(app: Context): File = File(app.cacheDir, DIR_STAGE)

    private fun deleteOldFile(oldPath: String?, newPath: String?) {
        if (!oldPath.isNullOrBlank() && oldPath != newPath) {
            runCatching { File(oldPath).delete() }
        }
    }

    private data class EmbeddedPicInfo(val width: Int, val height: Int, val md5: String)

    private fun readEmbeddedPictureInfo(audioFile: File): EmbeddedPicInfo {
        if (!audioFile.isFile) {
            return EmbeddedPicInfo(0, 0, "")
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(audioFile.absolutePath)
            val bytes = retriever.embeddedPicture ?: return EmbeddedPicInfo(0, 0, "")
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            EmbeddedPicInfo(
                width = opts.outWidth.coerceAtLeast(0),
                height = opts.outHeight.coerceAtLeast(0),
                md5 = bytesMd5(bytes)
            )
        } catch (_: Exception) {
            EmbeddedPicInfo(0, 0, "")
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun imageDimensions(path: String?): Pair<Int, Int> {
        if (path.isNullOrBlank()) {
            return 0 to 0
        }
        val f = File(path)
        if (!f.isFile) {
            return 0 to 0
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, opts)
        return opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
    }

    private fun bytesMd5(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("MD5")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun formatArtSize(w: Int, h: Int): String {
        return if (w > 0 && h > 0) "${w}×${h}" else "なし"
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.2f MB", mb)
    }
}
