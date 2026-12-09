package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

internal enum class SyncPreset {
    PREFER_CLOUD,
    PREFER_DEVICE,
    MIRROR_DEVICE,
    CLEAR_ALL
}

internal enum class SyncItemKind {
    DRIVE_ONLY,
    MODIFIED,
    PHONE_ONLY
}

internal enum class SyncAction {
    DRIVE_TO_PHONE,
    PHONE_TO_DRIVE,
    TRASH_DRIVE,
    SKIP
}

internal enum class DiffPreviewStatus {
    LOADED,
    DEFERRED_LIMIT,
    FETCH_FAILED
}

internal data class UnifiedSyncItem(
    val kind: SyncItemKind,
    var diffCandidate: TrackDiffCandidate? = null,
    val phoneTrack: MusicTrack? = null,
    val remoteMeta: DriveFileMeta? = null,
    var action: SyncAction
) {
    fun availableActions(): List<SyncAction> = when (kind) {
        SyncItemKind.DRIVE_ONLY -> listOf(
            SyncAction.DRIVE_TO_PHONE,
            SyncAction.TRASH_DRIVE,
            SyncAction.SKIP
        )
        SyncItemKind.MODIFIED -> {
            val cand = diffCandidate
            if (cand != null && !cand.contentChanged && cand.coverChanged && !cand.nameChanged) {
                when {
                    cand.remoteJacketFile == null ->
                        listOf(SyncAction.PHONE_TO_DRIVE, SyncAction.SKIP)
                    cand.localArtWidth <= 0 && cand.track.artPath.isNullOrBlank() ->
                        listOf(SyncAction.DRIVE_TO_PHONE, SyncAction.SKIP)
                    else ->
                        listOf(SyncAction.DRIVE_TO_PHONE, SyncAction.PHONE_TO_DRIVE, SyncAction.SKIP)
                }
            } else {
                listOf(
                    SyncAction.DRIVE_TO_PHONE,
                    SyncAction.PHONE_TO_DRIVE,
                    SyncAction.SKIP
                )
            }
        }
        SyncItemKind.PHONE_ONLY -> listOf(SyncAction.PHONE_TO_DRIVE, SyncAction.SKIP)
    }

    fun cycleAction() {
        val opts = availableActions()
        val idx = opts.indexOf(action)
        action = opts[(idx + 1) % opts.size]
    }

    fun syncKey(): String = when (kind) {
        SyncItemKind.DRIVE_ONLY -> "drv_${remoteMeta?.id.orEmpty()}"
        SyncItemKind.MODIFIED -> "mod_${diffCandidate?.track?.id.orEmpty()}"
        SyncItemKind.PHONE_ONLY -> "phn_${phoneTrack?.id.orEmpty()}"
    }
}

internal data class SyncPlanResult(
    val downloadedNew: Int = 0,
    val updatedLocal: Int = 0,
    val overwrittenDrive: Int = 0,
    val renamedDrive: Int = 0,
    val uploadedDrive: Int = 0,
    val trashedDrive: Int = 0,
    val failed: Int = 0
)

internal data class MusicSyncSessionState(
    val running: Boolean = false,
    val progressMessage: String = "",
    val completedSummary: String? = null,
    val telemetry: SyncProgressSnapshot = SyncProgressSnapshot(),
    val activeItems: List<UnifiedSyncItem> = emptyList()
)

internal enum class DriveExtraPolicy {
    TRASH_EXTRAS,
    KEEP_EXTRAS
}

internal enum class StageCleanupMode {
    CLEAR_ON_FINISH,
    KEEP_FOR_CALLER
}

internal enum class LocalArtPresence {
    PRESENT,
    MISSING
}

internal enum class ExistingArtPolicy {
    PRESERVE_LOCAL_IF_PRESENT,
    USE_REFRESHED
}

internal enum class JacketDiffKind {
    IN_SYNC,
    CLOUD_TO_PHONE,
    PHONE_TO_DRIVE,
    BOTH_DIFFER
}

internal data class JacketSyncDecision(
    val kind: JacketDiffKind,
    val remoteFile: DriveFileMeta? = null,
    val autoLinkFileId: String? = null,
    val autoLinkMd5: String? = null
)

internal data class MirrorDriveResult(
    val overwritten: Int = 0,
    val renamed: Int = 0,
    val uploaded: Int = 0,
    val trashed: Int = 0,
    val failed: Int = 0
)

internal data class TrackDiffCandidate(
    val track: MusicTrack,
    val remoteMeta: DriveFileMeta,
    val stagedAudioFile: File?,
    val stagedArtFile: File?,
    val stagedThumbFile: File?,
    val remoteExtracted: ExtractedTrackMeta,
    val localArtWidth: Int,
    val localArtHeight: Int,
    val remoteArtWidth: Int,
    val remoteArtHeight: Int,
    val localFileSizeBytes: Long,
    val remoteFileSizeBytes: Long,
    val localModifiedMs: Long = 0L,
    val remoteModifiedMs: Long = 0L,
    val coverChanged: Boolean,
    val contentChanged: Boolean,
    val nameChanged: Boolean,
    val expectedDriveName: String,
    val changeReasons: List<String>,
    val remoteJacketFile: DriveFileMeta? = null,
    val previewStatus: DiffPreviewStatus = DiffPreviewStatus.LOADED,
    var selected: Boolean = true
)

internal data class DiffScanResult(
    val checkedTrackCount: Int,
    val candidates: List<TrackDiffCandidate>,
    val phoneOnlyTracks: List<MusicTrack> = emptyList(),
    val driveOnlyFiles: List<DriveFileMeta> = emptyList(),
    val targetDriveFolderId: String? = null,
    val errorMessage: String? = null
) {
    val hasAnyDiff: Boolean
        get() = candidates.isNotEmpty() || phoneOnlyTracks.isNotEmpty() || driveOnlyFiles.isNotEmpty()
}

/**
 * スマホ内楽曲と Google Drive 上の楽曲を MD5 で 1 バイト単位比較し、
 * 差分のある曲だけをステージング領域へ取得して視覚的差分プレビューを提供するサービス層。
 */
internal object MusicDriveDiffSync {

    private const val DIR_STAGE = "music_diff_stage"
    private const val HASH_PARALLELISM = 6
    private const val PREVIEW_PARALLELISM = 3
    private const val DOWNLOAD_NET_PARALLELISM = 6
    private const val METADATA_PARSE_PARALLELISM = 3
    private const val DRIVE_UPLOAD_PARALLELISM = 6
    private const val DRIVE_META_PARALLELISM = 8
    private const val MAX_AUTO_PREVIEW_DOWNLOADS = 30
    private const val PROGRESS_STEP = 25
    private const val INCREMENTAL_COMMIT_BATCH = 10
    private const val TIMESTAMP_TOLERANCE_MS = 2_000L
    private const val DURATION_DIFF_THRESHOLD_MS = 1_000L
    private const val SUSPICIOUS_EMPTY_LOCAL_THRESHOLD = 10
    private const val TRACKER_TICK_INTERVAL_MS = 1_000L
    private const val TRANSFER_PCT_MIN = 2
    private const val TRANSFER_PCT_MAX = 92
    private const val TRANSFER_PCT_UNKNOWN = 50
    private const val PRESTAGED_READY_PCT = 90
    private const val APPLY_STAGE_PCT = 95
    private const val META_OP_PROGRESS_PCT = 40
    private const val TASK_LABEL_MAX_CHARS = 32
    private const val MAX_JACKET_PREVIEW_DOWNLOADS = 30
    private const val JACKET_FOLDER_DEFAULT_NAME = "ジャケット"
    private const val MIME_IMAGE_JPEG = "image/jpeg"
    private val JACKET_FOLDER_ALIASES = listOf("jacket", "covers")
    private val INVALID_FILENAME_CHARS = Regex("""[\\/:*?"<>|]""")

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionLock = Any()
    private val stageSeq = AtomicInteger(0)
    private var activeSyncJob: Job? = null
    private data class QueuedMusicBatch(
        val items: List<UnifiedSyncItem>,
        val targetFolderId: String?,
        val activeTagDiff: MusicTagSyncDiff?,
        val activeTagPlan: TagSyncPlan? = null,
        val stageDirs: Set<File> = emptySet()
    )
    private val pendingQueue = ArrayDeque<QueuedMusicBatch>()
    private val queuedKeySet = LinkedHashSet<String>()
    private val _sessionState = MutableStateFlow(MusicSyncSessionState())
    val sessionState: StateFlow<MusicSyncSessionState> = _sessionState.asStateFlow()

    fun isSyncRunning(): Boolean = _sessionState.value.running

    fun queuedKeys(): Set<String> = synchronized(sessionLock) { HashSet(queuedKeySet) }

    fun consumeCompletedSummary(): String? {
        val current = _sessionState.value.completedSummary ?: return null
        _sessionState.value = _sessionState.value.copy(completedSummary = null)
        return current
    }

    /** 実行中のバックグラウンド音楽同期をキャンセルし、キューとサービスを終了する */
    fun cancelBackgroundSync(context: Context) {
        val app = context.applicationContext
        val jobToCancel: Job?
        val droppedDirs: Set<File>
        synchronized(sessionLock) {
            jobToCancel = activeSyncJob
            activeSyncJob = null
            droppedDirs = pendingQueue.flatMapTo(LinkedHashSet()) { it.stageDirs }
            pendingQueue.clear()
            queuedKeySet.clear()
        }
        jobToCancel?.cancel()
        MusicSyncStageManager.releaseAndDelete(droppedDirs)
        if (_sessionState.value.running) {
            val summary = "同期をキャンセルしました"
            _sessionState.value = MusicSyncSessionState(
                running = false,
                progressMessage = "",
                completedSummary = summary,
                telemetry = _sessionState.value.telemetry.copy(running = false, completedSummary = summary),
                activeItems = emptyList()
            )
        }
        MusicSyncForegroundService.stop(app)
    }

    /**
     * バックグラウンド同期を開始、または実行中のセッションへ追加キュー投入する。
     * 画面を閉じても継続し、同期中でも新しい曲を追加投入できる。
     */
    fun startBackgroundSync(
        context: Context,
        items: List<UnifiedSyncItem>,
        targetFolderId: String?,
        activeTagDiff: MusicTagSyncDiff?,
        activeTagPlan: TagSyncPlan? = null
    ): Boolean {
        val app = context.applicationContext
        val snapshotItems = items.filter { it.action != SyncAction.SKIP }.map { it.copy() }
        val resolvedTagPlan = activeTagDiff?.let { diff ->
            val candidate = activeTagPlan ?: TagSyncPlan(action = TagSyncAction.CLOUD_TO_PHONE)
            if (candidate.isExecutable(diff)) candidate else null
        }
        val effectiveTagDiff = if (resolvedTagPlan != null) activeTagDiff else null
        if (snapshotItems.isEmpty() && effectiveTagDiff == null) {
            return false
        }
        synchronized(sessionLock) {
            val freshItems = snapshotItems.filter { it.syncKey() !in queuedKeySet }
            if (freshItems.isEmpty() && effectiveTagDiff == null) {
                return false
            }
            freshItems.forEach { queuedKeySet.add(it.syncKey()) }
            val batchStageDirs = MusicSyncStageManager.collectDirsForItems(app, freshItems)
            MusicSyncStageManager.retainAll(batchStageDirs)
            val batch = QueuedMusicBatch(freshItems, targetFolderId, effectiveTagDiff, resolvedTagPlan, batchStageDirs)
            val mergedActive = _sessionState.value.activeItems + freshItems
            if (_sessionState.value.running) {
                pendingQueue.addLast(batch)
                _sessionState.value = _sessionState.value.copy(activeItems = mergedActive)
                return true
            }
            pendingQueue.clear()
            pendingQueue.addLast(batch)
            _sessionState.value = MusicSyncSessionState(
                running = true,
                progressMessage = "同期を実行しています...",
                completedSummary = null,
                telemetry = SyncProgressSnapshot(running = true, phaseTitle = "同期を準備中..."),
                activeItems = mergedActive
            )
            MusicSyncForegroundService.start(app)
            activeSyncJob = backgroundScope.launch {
                val tracker = SyncTransferTracker { snap ->
                    _sessionState.value = _sessionState.value.copy(
                        running = true,
                        progressMessage = snap.detailMessage.ifBlank { snap.phaseTitle },
                        telemetry = snap
                    )
                }
                val tickerJob = launch {
                    while (true) {
                        delay(TRACKER_TICK_INTERVAL_MS)
                        tracker.tick()
                    }
                }
                var tagUpdated = 0
                var dlNew = 0
                var updLocal = 0
                var owDrive = 0
                var renDrive = 0
                var upDrive = 0
                var trDrive = 0
                var failCnt = 0
                try {
                    CloudDirtyTracker.runSuppressed(SyncDomain.MUSIC) {
                        while (true) {
                            val nextBatch = synchronized(sessionLock) {
                                if (pendingQueue.isEmpty()) null else pendingQueue.removeFirst()
                            } ?: break
                            try {
                                if (nextBatch.activeTagDiff != null) {
                                    val plan = nextBatch.activeTagPlan
                                        ?: TagSyncPlan(action = TagSyncAction.CLOUD_TO_PHONE)
                                    val phaseTitle = when {
                                        plan.hasPushItems(nextBatch.activeTagDiff) &&
                                            plan.hasPullItems(nextBatch.activeTagDiff) ->
                                            "タグ・Favorite List を双方向同期中..."
                                        plan.hasPushItems(nextBatch.activeTagDiff) ->
                                            "タグ・Favorite List をクラウドへ反映中..."
                                        else ->
                                            "タグ・Favorite List を端末へ反映中..."
                                    }
                                    tracker.startPhase(phaseTitle, 1)
                                    tagUpdated += MusicTagCloudSync.executeTagSync(app, nextBatch.activeTagDiff, plan)
                                    tracker.taskFinished("タグ・Favorite List")
                                }
                                if (nextBatch.items.isNotEmpty()) {
                                    val res = executeSyncPlan(
                                        context = app,
                                        items = nextBatch.items,
                                        targetFolderId = nextBatch.targetFolderId,
                                        tracker = tracker
                                    ) { msg ->
                                        tracker.updateDetail(msg)
                                    }
                                    dlNew += res.downloadedNew
                                    updLocal += res.updatedLocal
                                    owDrive += res.overwrittenDrive
                                    renDrive += res.renamedDrive
                                    upDrive += res.uploadedDrive
                                    trDrive += res.trashedDrive
                                    failCnt += res.failed
                                }
                            } finally {
                                MusicSyncStageManager.releaseAndDelete(nextBatch.stageDirs)
                            }
                        }
                    }
                    if (failCnt == 0) {
                        CloudDirtyTracker.clearAll(app, SyncDomain.MUSIC)
                    }
                    DriveBackupSync.scheduleAutoBackupIfEnabled(app)
                    val parts = buildList {
                        if (tagUpdated > 0) add("タグ/Favorite更新")
                        if (dlNew > 0) add("新曲DL $dlNew")
                        if (updLocal > 0) add("端末更新 $updLocal")
                        if (owDrive > 0) add("Drive上書き $owDrive")
                        if (renDrive > 0) add("リネーム $renDrive")
                        if (upDrive > 0) add("送信 $upDrive")
                        if (trDrive > 0) add("削除 $trDrive")
                        if (failCnt > 0) add("失敗 $failCnt")
                    }
                    val summary = if (parts.isEmpty()) "同期完了" else "同期完了: ${parts.joinToString(" · ")}"
                    tracker.stop()
                    tickerJob.cancel()
                    val finalSnap = tracker.currentSnapshot()
                    synchronized(sessionLock) {
                        queuedKeySet.clear()
                    }
                    _sessionState.value = MusicSyncSessionState(
                        running = false,
                        progressMessage = "",
                        completedSummary = summary,
                        telemetry = finalSnap.copy(running = false, completedSummary = summary),
                        activeItems = emptyList()
                    )
                } catch (_: CancellationException) {
                    tracker.stop()
                    tickerJob.cancel()
                    val finalSnap = tracker.currentSnapshot()
                    val droppedDirs = synchronized(sessionLock) {
                        val dirs = pendingQueue.flatMapTo(LinkedHashSet()) { it.stageDirs }
                        queuedKeySet.clear()
                        pendingQueue.clear()
                        dirs
                    }
                    MusicSyncStageManager.releaseAndDelete(droppedDirs)
                    val cancelSummary = "同期をキャンセルしました"
                    _sessionState.value = MusicSyncSessionState(
                        running = false,
                        progressMessage = "",
                        completedSummary = cancelSummary,
                        telemetry = finalSnap.copy(running = false, completedSummary = cancelSummary),
                        activeItems = emptyList()
                    )
                } catch (e: Exception) {
                    val errSummary = "同期エラー: ${e.message ?: "不明なエラー"}"
                    tracker.stop()
                    tickerJob.cancel()
                    val finalSnap = tracker.currentSnapshot()
                    val droppedDirs = synchronized(sessionLock) {
                        val dirs = pendingQueue.flatMapTo(LinkedHashSet()) { it.stageDirs }
                        queuedKeySet.clear()
                        pendingQueue.clear()
                        dirs
                    }
                    MusicSyncStageManager.releaseAndDelete(droppedDirs)
                    _sessionState.value = MusicSyncSessionState(
                        running = false,
                        progressMessage = "",
                        completedSummary = errSummary,
                        telemetry = finalSnap.copy(running = false, completedSummary = errSummary),
                        activeItems = emptyList()
                    )
                } finally {
                    tracker.stop()
                    tickerJob.cancel()
                    MusicSyncStageManager.clear(app, StagePurgeScope.NON_LATEST_ONLY)
                    MusicSyncForegroundService.stop(app)
                }
            }
            return true
        }
    }

    fun expectedDriveFileName(track: MusicTrack): String {
        val ext = MusicDrivePolicy.extensionOf(File(track.localPath).name).ifEmpty { "ogg" }
        val clean = track.title.trim().replace(INVALID_FILENAME_CHARS, "_").ifEmpty { "track" }
        return "$clean.$ext"
    }

    /**
     * Drive ファイル名のリネーム対象かどうかを判定する。
     * 埋め込み title タグと Drive ファイル名が元から異なる曲（リミックス表記や全角記号など）を
     * 未編集のまま誤って「タイトル変更」とみなさないよう、端末側で手動編集された曲のみ対象にする。
     */
    fun shouldRenameDriveFile(track: MusicTrack, remoteName: String): Boolean {
        if (!track.titleEditedLocally) {
            return false
        }
        val expected = expectedDriveFileName(track)
        return !remoteName.equals(expected, ignoreCase = false)
    }

    fun resolvedDriveFileName(track: MusicTrack, remoteName: String): String {
        return if (shouldRenameDriveFile(track, remoteName)) {
            expectedDriveFileName(track)
        } else {
            remoteName
        }
    }

    /**
     * 端末の表示曲名とクラウドのファイル名に差分があるかを判定する（読み取り専用）。
     * サイレント反映は行わず、必ず「クラウド同期」画面で変更前→変更後を提示して Go サインを待つ。
     */
    fun hasTitleDiff(track: MusicTrack, remoteName: String): Boolean {
        if (shouldRenameDriveFile(track, remoteName)) {
            return true
        }
        val remoteTitle = remoteName.substringBeforeLast('.').trim()
        return remoteTitle.isNotEmpty() && remoteTitle != track.title
    }

    fun titleDiffReason(track: MusicTrack, remoteName: String): String {
        return if (shouldRenameDriveFile(track, remoteName)) {
            "Drive ファイル名: $remoteName → ${expectedDriveFileName(track)}"
        } else {
            val remoteTitle = remoteName.substringBeforeLast('.').trim()
            "曲名: 端末「${track.title}」→ クラウド「$remoteTitle」"
        }
    }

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

    /**
     * .ogg ファイル同期の差分理由を生成する。
     * タグ・ループ・冒頭無音・アーティスト・アルバム・ジャケットは JSON / 単体画像ファイル側で
     * 分離管理するためここでは比較せず、音声ファイル本体・曲名・再生時間に紐づく差分だけを返す。
     */
    fun buildChangeReasons(
        localTrack: MusicTrack,
        remoteMeta: ExtractedTrackMeta,
        localBytes: Long,
        remoteBytes: Long,
        localModifiedMs: Long = 0L,
        remoteModifiedMs: Long = 0L
    ): List<String> {
        val reasons = ArrayList<String>(4)
        formatTimestampReason(localModifiedMs, remoteModifiedMs)?.let { reasons.add(it) }
        if (localTrack.title != remoteMeta.title) {
            reasons.add("曲名: 端末「${localTrack.title}」↔ クラウド「${remoteMeta.title}」")
        }
        val hasDurationDiff = localTrack.durationMs > 0L &&
            remoteMeta.durationMs > 0L &&
            kotlin.math.abs(localTrack.durationMs - remoteMeta.durationMs) >= DURATION_DIFF_THRESHOLD_MS
        if (hasDurationDiff) {
            reasons.add(
                "再生時間: 端末 ${formatDurationLabel(localTrack.durationMs)} ↔ クラウド ${formatDurationLabel(remoteMeta.durationMs)}"
            )
        }
        if (reasons.size <= 1 || localBytes != remoteBytes) {
            reasons.add(formatFileDataDiffReason(localBytes, remoteBytes))
        }
        return reasons
    }

    /**
     * 単体ジャケット画像と Drive「ジャケット」フォルダの差分を評価する。
     * 埋め込み画像は参照せず、artDriveFileId / MD5 / ファイル名規約だけで判定する。
     */
    internal fun evaluateJacketDiff(
        track: MusicTrack,
        remoteAudio: DriveFileMeta?,
        localArtState: LocalArtPresence,
        jacketFiles: List<DriveFileMeta>,
        localFileMd5Provider: () -> String? = { null }
    ): JacketSyncDecision {
        val jacketById = jacketFiles.associateBy { it.id }
        val jacketByMd5 = HashMap<String, DriveFileMeta>(jacketFiles.size)
        for (f in jacketFiles) {
            val md5 = f.md5Checksum.trim().lowercase(Locale.ROOT)
            if (md5.isNotEmpty() && md5 !in jacketByMd5) {
                jacketByMd5[md5] = f
            }
        }
        val jacketIndex = buildJacketIndex(jacketFiles)
        return evalJacketDiffIndexed(
            track = track,
            remoteAudio = remoteAudio,
            localArtState = localArtState,
            jacketById = jacketById,
            jacketByMd5 = jacketByMd5,
            jacketIndex = jacketIndex,
            localFileMd5Provider = localFileMd5Provider
        )
    }

    private fun evalJacketDiffIndexed(
        track: MusicTrack,
        remoteAudio: DriveFileMeta?,
        localArtState: LocalArtPresence,
        jacketById: Map<String, DriveFileMeta>,
        jacketByMd5: Map<String, DriveFileMeta>,
        jacketIndex: JacketIndex,
        localFileMd5Provider: () -> String?
    ): JacketSyncDecision {
        val linkedId = track.artDriveFileId?.trim()?.takeIf { it.isNotEmpty() }
        if (linkedId != null) {
            val linkedRemote = jacketById[linkedId]
            if (linkedRemote != null) {
                if (localArtState == LocalArtPresence.MISSING) {
                    return JacketSyncDecision(JacketDiffKind.CLOUD_TO_PHONE, remoteFile = linkedRemote)
                }
                val remoteMd5 = linkedRemote.md5Checksum.trim()
                if (remoteMd5.isEmpty() || track.artMd5.equals(remoteMd5, ignoreCase = true)) {
                    return JacketSyncDecision(JacketDiffKind.IN_SYNC, remoteFile = linkedRemote)
                }
                val diskMd5 = localFileMd5Provider()?.trim()
                if (!diskMd5.isNullOrEmpty() && diskMd5.equals(remoteMd5, ignoreCase = true)) {
                    return JacketSyncDecision(
                        kind = JacketDiffKind.IN_SYNC,
                        remoteFile = linkedRemote,
                        autoLinkFileId = linkedRemote.id,
                        autoLinkMd5 = remoteMd5
                    )
                }
                return JacketSyncDecision(JacketDiffKind.CLOUD_TO_PHONE, remoteFile = linkedRemote)
            }

            if (localArtState == LocalArtPresence.PRESENT) {
                val effectiveMd5 = track.artMd5?.trim()?.takeIf { it.isNotEmpty() }
                    ?: localFileMd5Provider()?.trim()
                val matchedByMd5 = effectiveMd5?.let { jacketByMd5[it.lowercase(Locale.ROOT)] }
                if (matchedByMd5 != null) {
                    return JacketSyncDecision(
                        kind = JacketDiffKind.IN_SYNC,
                        remoteFile = matchedByMd5,
                        autoLinkFileId = matchedByMd5.id,
                        autoLinkMd5 = matchedByMd5.md5Checksum.ifBlank { effectiveMd5 }
                    )
                }
                return JacketSyncDecision(JacketDiffKind.PHONE_TO_DRIVE)
            }

            val byName = findBestJacketMatch(track, remoteAudio, jacketIndex)
            return if (byName != null) {
                JacketSyncDecision(JacketDiffKind.CLOUD_TO_PHONE, remoteFile = byName)
            } else {
                JacketSyncDecision(JacketDiffKind.IN_SYNC)
            }
        }

        // artDriveFileId 未設定（移行中または端末で新規設定された曲）
        val byName = findBestJacketMatch(track, remoteAudio, jacketIndex)
        if (localArtState == LocalArtPresence.MISSING) {
            return if (byName != null) {
                JacketSyncDecision(JacketDiffKind.CLOUD_TO_PHONE, remoteFile = byName)
            } else {
                JacketSyncDecision(JacketDiffKind.IN_SYNC)
            }
        }

        val effectiveMd5 = track.artMd5?.trim()?.takeIf { it.isNotEmpty() }
            ?: localFileMd5Provider()?.trim()
        val matchedByMd5 = effectiveMd5?.let { jacketByMd5[it.lowercase(Locale.ROOT)] }
        if (matchedByMd5 != null) {
            return JacketSyncDecision(
                kind = JacketDiffKind.IN_SYNC,
                remoteFile = matchedByMd5,
                autoLinkFileId = matchedByMd5.id,
                autoLinkMd5 = matchedByMd5.md5Checksum.ifBlank { effectiveMd5 }
            )
        }

        // 移行前の既存曲（artMd5 未記録）は同名ジャケットを静かに紐付け、未登録曲の大量差分は発生させない
        if (track.artMd5.isNullOrBlank()) {
            if (byName != null) {
                return JacketSyncDecision(
                    kind = JacketDiffKind.IN_SYNC,
                    remoteFile = byName,
                    autoLinkFileId = byName.id,
                    autoLinkMd5 = byName.md5Checksum.ifBlank { effectiveMd5 }
                )
            }
            return JacketSyncDecision(JacketDiffKind.IN_SYNC)
        }

        // 端末で明示的にジャケット編集済み（artMd5 あり & artDriveFileId なし）
        return if (byName != null) {
            JacketSyncDecision(JacketDiffKind.BOTH_DIFFER, remoteFile = byName)
        } else {
            JacketSyncDecision(JacketDiffKind.PHONE_TO_DRIVE)
        }
    }

    /** 端末とクラウドのファイルサイズ差分を KB/B 単位の差付きで明示する */
    fun formatFileDataDiffReason(localBytes: Long, remoteBytes: Long): String {
        if (localBytes == remoteBytes) {
            return "ファイル内容差分: 端末・クラウドとも ${formatMb(localBytes)}（ハッシュ不一致）"
        }
        val delta = localBytes - remoteBytes
        return "ファイルサイズ差分: 端末 ${formatMb(localBytes)} / クラウド ${formatMb(remoteBytes)}（端末が ${formatSizeDelta(delta)}）"
    }

    /** 30件超過または取得失敗で詳細比較を省略した項目向けの差分理由を組み立てる */
    fun buildDeferredReasons(
        localBytes: Long,
        remoteBytes: Long,
        localModifiedMs: Long,
        remoteModifiedMs: Long,
        titleReason: String?,
        previewStatus: DiffPreviewStatus
    ): List<String> {
        val reasons = ArrayList<String>(4)
        if (!titleReason.isNullOrBlank()) {
            reasons.add(titleReason)
        }
        formatTimestampReason(localModifiedMs, remoteModifiedMs)?.let { reasons.add(it) }
        reasons.add(formatFileDataDiffReason(localBytes, remoteBytes))
        when (previewStatus) {
            DiffPreviewStatus.DEFERRED_LIMIT ->
                reasons.add("詳細比較を省略（${MAX_AUTO_PREVIEW_DOWNLOADS}件超過）")
            DiffPreviewStatus.FETCH_FAILED ->
                reasons.add("詳細比較の取得に失敗（「詳細を確認」から再取得可能）")
            DiffPreviewStatus.LOADED -> Unit
        }
        return reasons
    }

    /** ローカル音声ファイルを一切書き換えずに Drive 側との内容差分のみを判定する */
    fun checkLocalContentDiff(
        context: Context,
        localFile: File,
        remote: DriveFileMeta
    ): Boolean {
        val localSize = localFile.length()
        if (remote.sizeBytes > 0L && localSize != remote.sizeBytes) {
            return true
        }
        val localMd5 = MusicFileHashCache.getOrComputeMd5(context.applicationContext, localFile)
        return hasByteDiff(localMd5, localSize, remote.md5Checksum, remote.sizeBytes)
    }

    private fun formatTimestampReason(localModifiedMs: Long, remoteModifiedMs: Long): String? {
        if (localModifiedMs <= 0L || remoteModifiedMs <= 0L) {
            return null
        }
        val newerLabel = when {
            localModifiedMs > remoteModifiedMs + TIMESTAMP_TOLERANCE_MS -> "この端末が新しい"
            remoteModifiedMs > localModifiedMs + TIMESTAMP_TOLERANCE_MS -> "クラウドが新しい"
            else -> "更新日時ほぼ同じ"
        }
        return "更新日時: $newerLabel (端末 ${formatShortDate(localModifiedMs)} · クラウド ${formatShortDate(remoteModifiedMs)})"
    }

    private fun formatSizeDelta(deltaBytes: Long): String {
        val sign = if (deltaBytes >= 0L) "+" else "-"
        val abs = kotlin.math.abs(deltaBytes)
        val kbBytes = 1024L
        val mbBytes = 1024L * 1024L
        return when {
            abs < kbBytes -> "$sign$abs B"
            abs < mbBytes -> "$sign${Math.round(abs / kbBytes.toDouble())} KB"
            else -> String.format(Locale.US, "%s%.2f MB", sign, abs / mbBytes.toDouble())
        }
    }

    internal fun formatDriveErrorMessage(exc: Throwable): String {
        val msg = exc.message.orEmpty()
        val lower = msg.lowercase(Locale.ROOT)
        return when {
            msg.contains("再認証が必要") || DriveSessionCachePolicy.isAuthError(msg) ->
                DriveSessionCachePolicy.REAUTH_REQUIRED_MESSAGE
            exc is java.net.UnknownHostException ||
                exc is java.net.ConnectException ||
                lower.contains("unable to resolve host") ||
                lower.contains("failed to connect") ||
                lower.contains("network is unreachable") ->
                "ネットワークに接続できません（Google Drive へ接続できませんでした）。通信状態を確認して再試行してください。"
            exc is java.net.SocketTimeoutException || lower.contains("timeout") ->
                "Google Drive への接続がタイムアウトしました。時間をおいて再試行してください。"
            else ->
                "Google Drive の一覧取得に失敗しました: ${msg.ifBlank { exc.javaClass.simpleName }}"
        }
    }

    internal fun checkSuspiciousEmptyRemote(
        localTracks: List<MusicTrack>,
        remoteCount: Int
    ): String? {
        if (remoteCount > 0) {
            return null
        }
        val hasSyncedTrack = localTracks.any { !it.driveFileId.isNullOrBlank() }
        if (localTracks.size >= SUSPICIOUS_EMPTY_LOCAL_THRESHOLD && hasSyncedTrack) {
            return "Google Drive 側の楽曲が0件として取得されました（端末には同期済み曲を含む ${localTracks.size} 曲が存在します）。誤アップロード防止のため同期を中断しました。フォルダ設定や通信状態を確認して再試行してください。"
        }
        return null
    }

    internal suspend fun fetchRemoteFolderMetas(
        context: Context,
        gasUrl: String,
        gasToken: String,
        folderIds: Collection<String>,
        sessionExecutor: suspend (suspend (DriveDirectSession) -> Pair<Map<String, DriveFileMeta>, String>) -> Pair<Map<String, DriveFileMeta>, String> = { block ->
            DriveSessionCache.withRetryableSession(context.applicationContext, gasUrl, gasToken, block = block)
        },
        folderLister: suspend (String, String) -> List<DriveFileMeta> = { accessToken, folderId ->
            GoogleDriveClient.listFolderFileMetaDirect(accessToken, folderId)
        }
    ): Result<Pair<Map<String, DriveFileMeta>, String>> {
        return runCatching {
            sessionExecutor { session ->
                val remoteById = HashMap<String, DriveFileMeta>()
                for (fid in folderIds) {
                    val files = folderLister(session.accessToken, fid)
                    for (f in files) {
                        remoteById[f.id] = f
                    }
                }
                remoteById to session.accessToken
            }
        }
    }

    private suspend fun <T> runDriveOp(
        app: Context,
        gasUrl: String,
        gasToken: String,
        block: suspend (String) -> T
    ): T = DriveSessionCache.withRetryableSession(app, gasUrl, gasToken) { session ->
        block(session.accessToken)
    }

    suspend fun scanDiffs(
        context: Context,
        onProgress: (String) -> Unit
    ): DiffScanResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        MusicLibraryStore.ensureLoaded(app)
        val scanStageDir = createSessionStageDir(app, "scan")
        retainStageDir(scanStageDir)
        MusicSyncStageManager.markLatestScan(scanStageDir)
        // 実行中同期が参照するステージングディレクトリを保護しつつ、不要な旧ステージのみ掃除する
        clearStage(app)
        try {
            scanDiffsInStage(app, scanStageDir, onProgress)
        } finally {
            releaseStageDir(scanStageDir)
        }
    }

    private suspend fun scanDiffsInStage(
        app: Context,
        stageDir: File,
        onProgress: (String) -> Unit
    ): DiffScanResult {

        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return DiffScanResult(
                checkedTrackCount = 0,
                candidates = emptyList(),
                errorMessage = "Drive Sync Settings (GAS) が未設定です。先に GAS URL とトークンを設定してください。"
            )
        }

        if (DriveSessionCache.peekValid(app, gasUrl, gasToken) == null) {
            onProgress("Google Drive 認証中...")
        }

        // 統合ルートフォルダ (My digital record) が設定済みなら配下の LunarTune music data をキャッシュ優先で解決
        val configuredRoot = DriveRootResolver.getRootFolder(app)
        var resolvedMusicFolderId: String? = null
        if (configuredRoot != null) {
            val layoutResult = runCatching {
                runDriveOp(app, gasUrl, gasToken) { accessToken ->
                    DriveRootResolver.resolveLayoutCached(
                        app,
                        accessToken,
                        configuredRoot.first,
                        configuredRoot.second
                    )
                }
            }
            val layout = layoutResult.getOrElse { exc ->
                return DiffScanResult(
                    checkedTrackCount = 0,
                    candidates = emptyList(),
                    errorMessage = formatDriveErrorMessage(exc)
                )
            }
            resolvedMusicFolderId = layout.musicFolderId
        }

        val snapshot = MusicLibraryStore.snapshot.value
        val localTracks = snapshot.tracks.filter { File(it.localPath).isFile }
        val folderIds = LinkedHashSet<String>()
        snapshot.driveFolders.forEach { folderIds.add(it.folderId) }
        if (folderIds.isEmpty() && !resolvedMusicFolderId.isNullOrBlank()) {
            folderIds.add(resolvedMusicFolderId)
        }
        if (folderIds.isEmpty()) {
            localTracks.mapNotNullTo(folderIds) { it.driveFolderId }
        }
        if (folderIds.isEmpty()) {
            return DiffScanResult(
                checkedTrackCount = 0,
                candidates = emptyList(),
                errorMessage = "同期先の Google Drive ルートフォルダ (My digital record) が未選択です。総合設定から選択してください。"
            )
        }
        val primaryFolderId = snapshot.driveFolders.firstOrNull()?.folderId ?: folderIds.first()

        onProgress("Drive フォルダのチェックサム一覧を取得中...")
        val fetchResult = fetchRemoteFolderMetas(
            context = app,
            gasUrl = gasUrl,
            gasToken = gasToken,
            folderIds = folderIds
        )
        val (remoteById, _) = fetchResult.getOrElse { exc ->
            return DiffScanResult(
                checkedTrackCount = 0,
                candidates = emptyList(),
                errorMessage = formatDriveErrorMessage(exc)
            )
        }

        val emptyGuardError = checkSuspiciousEmptyRemote(localTracks, remoteById.size)
        if (emptyGuardError != null) {
            return DiffScanResult(
                checkedTrackCount = 0,
                candidates = emptyList(),
                errorMessage = emptyGuardError
            )
        }

        MusicFileHashCache.ensureLoaded(app)
        onProgress("スマホ内 ${localTracks.size} 曲と高速照合中...")

        val matchedTargets = ArrayList<Triple<MusicTrack, DriveFileMeta, File>>(localTracks.size)
        val phoneOnlyTracks = ArrayList<MusicTrack>()
        val linkedRemoteIds = HashSet<String>(localTracks.size)
        for (track in localTracks) {
            val fid = track.driveFileId
            val remote = if (!fid.isNullOrBlank()) remoteById[fid] else null
            if (remote == null) {
                phoneOnlyTracks.add(track)
                continue
            }
            linkedRemoteIds.add(remote.id)
            matchedTargets.add(Triple(track, remote, File(track.localPath)))
        }

        val driveOnlyFiles = remoteById.values
            .filter {
                it.id !in linkedRemoteIds &&
                    MusicDrivePolicy.classifyEntry(it.name, isFolder = false) == DriveEntryKind.AUDIO
            }
            .sortedBy { it.name.lowercase(Locale.ROOT) }

        val checkedCount = matchedTargets.size
        val changedItems = Collections.synchronizedList(
            ArrayList<Triple<MusicTrack, DriveFileMeta, Boolean>>()
        )
        val doneCounter = AtomicInteger(0)
        val sem = Semaphore(HASH_PARALLELISM)

        coroutineScope {
            matchedTargets.map { (track, remote, localFile) ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val contentDiff = checkLocalContentDiff(app, localFile, remote)
                        val nameDiff = hasTitleDiff(track, remote.name)
                        if (contentDiff || nameDiff) {
                            changedItems.add(Triple(track, remote, contentDiff))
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
        stageDir.mkdirs()

        val nameOnlyItems = changedItems.filter { !it.third }
        val contentItems = changedItems.filter { it.third }
        val candidates = Collections.synchronizedList(ArrayList<TrackDiffCandidate>(changedItems.size))

        // Drive の「ジャケット」サブフォルダ一覧を常に取得し、単体画像＋artDriveFileId で差分判定する
        val changedTrackIds = changedItems.mapTo(HashSet()) { it.first.id }
        val jacketFolders = remoteById.values.filter { meta ->
            meta.md5Checksum.isBlank() &&
                (meta.name.equals(JACKET_FOLDER_DEFAULT_NAME, ignoreCase = true) ||
                    JACKET_FOLDER_ALIASES.any { alias -> meta.name.equals(alias, ignoreCase = true) })
        }
        val jacketFiles = ArrayList<DriveFileMeta>()
        if (jacketFolders.isNotEmpty()) {
            onProgress("Drive の「ジャケット」フォルダを確認中...")
            for (jf in jacketFolders) {
                val entries = runCatching {
                    runDriveOp(app, gasUrl, gasToken) { token ->
                        GoogleDriveClient.listFolderFileMetaDirect(token, jf.id)
                    }
                }.getOrDefault(emptyList())
                jacketFiles.addAll(entries)
            }
        }
        val jacketById = jacketFiles.associateBy { it.id }
        val jacketByMd5 = HashMap<String, DriveFileMeta>(jacketFiles.size)
        for (jf in jacketFiles) {
            val md5 = jf.md5Checksum.trim().lowercase(Locale.ROOT)
            if (md5.isNotEmpty() && md5 !in jacketByMd5) {
                jacketByMd5[md5] = jf
            }
        }
        val jacketIndex = buildJacketIndex(jacketFiles)

        val autoArtLinks = HashMap<String, Pair<String?, String?>>()
        val jacketDownloadDiffs = ArrayList<Triple<MusicTrack, DriveFileMeta?, JacketSyncDecision>>()
        val jacketUploadDiffs = ArrayList<Pair<MusicTrack, DriveFileMeta?>>()
        for (track in localTracks) {
            if (track.id in changedTrackIds) {
                continue
            }
            val remoteAudio = track.driveFileId?.let { remoteById[it] }
            val localArtFile = track.artPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
            val localArtState = if (localArtFile != null) LocalArtPresence.PRESENT else LocalArtPresence.MISSING
            val decision = evalJacketDiffIndexed(
                track = track,
                remoteAudio = remoteAudio,
                localArtState = localArtState,
                jacketById = jacketById,
                jacketByMd5 = jacketByMd5,
                jacketIndex = jacketIndex,
                localFileMd5Provider = {
                    localArtFile?.let { f ->
                        runCatching { MusicFileHashCache.getOrComputeMd5(app, f) }.getOrNull()
                    }
                }
            )
            if (!decision.autoLinkFileId.isNullOrBlank()) {
                autoArtLinks[track.id] = decision.autoLinkFileId to decision.autoLinkMd5
            }
            when (decision.kind) {
                JacketDiffKind.CLOUD_TO_PHONE,
                JacketDiffKind.BOTH_DIFFER -> {
                    if (decision.remoteFile != null) {
                        jacketDownloadDiffs.add(Triple(track, remoteAudio, decision))
                    }
                }
                JacketDiffKind.PHONE_TO_DRIVE -> {
                    if (localArtFile != null) {
                        jacketUploadDiffs.add(track to remoteAudio)
                    }
                }
                JacketDiffKind.IN_SYNC -> Unit
            }
        }
        if (autoArtLinks.isNotEmpty()) {
            MusicLibraryStore.updateTrackArtLinks(app, autoArtLinks, triggerAutoBackup = false)
            MusicFileHashCache.flushIfDirty(app)
        }

        if (changedItems.isEmpty() && jacketDownloadDiffs.isEmpty() && jacketUploadDiffs.isEmpty()) {
            return DiffScanResult(
                checkedTrackCount = checkedCount,
                candidates = emptyList(),
                phoneOnlyTracks = phoneOnlyTracks,
                driveOnlyFiles = driveOnlyFiles,
                targetDriveFolderId = primaryFolderId
            )
        }

        // 端末側で設定された単体ジャケットの送信候補（.ogg 本体は変更しない）
        for ((track, remoteAudio) in jacketUploadDiffs) {
            val localArtFile = track.artPath?.let { File(it) }?.takeIf { it.isFile } ?: continue
            val (localW, localH) = imageDimensions(track.artPath)
            val fallbackMeta = ExtractedTrackMeta(
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = track.durationMs,
                artPath = track.artPath,
                thumbPath = track.thumbPath
            )
            candidates.add(
                TrackDiffCandidate(
                    track = track,
                    remoteMeta = remoteAudio ?: DriveFileMeta(
                        id = "",
                        name = expectedDriveFileName(track),
                        md5Checksum = "",
                        sizeBytes = localArtFile.length()
                    ),
                    stagedAudioFile = null,
                    stagedArtFile = null,
                    stagedThumbFile = null,
                    remoteExtracted = fallbackMeta,
                    localArtWidth = localW,
                    localArtHeight = localH,
                    remoteArtWidth = 0,
                    remoteArtHeight = 0,
                    localFileSizeBytes = localArtFile.length(),
                    remoteFileSizeBytes = 0L,
                    localModifiedMs = localArtFile.lastModified(),
                    remoteModifiedMs = 0L,
                    coverChanged = true,
                    contentChanged = false,
                    nameChanged = false,
                    expectedDriveName = remoteAudio?.name ?: expectedDriveFileName(track),
                    changeReasons = listOf("ジャケット送信 (端末 ${formatArtSize(localW, localH)} → クラウド なし)"),
                    remoteJacketFile = null
                )
            )
        }

        // 「ジャケット」フォルダで見つかった追加・更新候補のプレビュー生成（上限超過分は即カード化）
        if (jacketDownloadDiffs.isNotEmpty()) {
            val previewJackets = jacketDownloadDiffs.take(MAX_JACKET_PREVIEW_DOWNLOADS)
            val deferredJackets = jacketDownloadDiffs.drop(MAX_JACKET_PREVIEW_DOWNLOADS)
            for ((track, remoteAudio, decision) in deferredJackets) {
                val jacketMeta = decision.remoteFile ?: continue
                val (localW, localH) = imageDimensions(track.artPath)
                val localFile = File(track.localPath)
                val localArtMod = track.artPath?.let { File(it) }?.takeIf { it.isFile }?.lastModified() ?: 0L
                val reason = buildJacketDiffReason(decision.kind, localW, localH, 0, 0, jacketMeta.name)
                val fallbackMeta = ExtractedTrackMeta(
                    title = track.title,
                    artist = track.artist,
                    album = track.album,
                    durationMs = track.durationMs,
                    artPath = track.artPath,
                    thumbPath = track.thumbPath
                )
                candidates.add(
                    TrackDiffCandidate(
                        track = track,
                        remoteMeta = remoteAudio ?: jacketMeta,
                        stagedAudioFile = null,
                        stagedArtFile = null,
                        stagedThumbFile = null,
                        remoteExtracted = fallbackMeta,
                        localArtWidth = localW,
                        localArtHeight = localH,
                        remoteArtWidth = 0,
                        remoteArtHeight = 0,
                        localFileSizeBytes = localFile.length(),
                        remoteFileSizeBytes = jacketMeta.sizeBytes,
                        localModifiedMs = localArtMod,
                        remoteModifiedMs = jacketMeta.modifiedTimeMs,
                        coverChanged = true,
                        contentChanged = false,
                        nameChanged = false,
                        expectedDriveName = remoteAudio?.name ?: expectedDriveFileName(track),
                        changeReasons = listOf(reason),
                        remoteJacketFile = jacketMeta,
                        previewStatus = DiffPreviewStatus.DEFERRED_LIMIT
                    )
                )
            }

            val jSem = Semaphore(PREVIEW_PARALLELISM)
            val jDone = AtomicInteger(0)
            val jTotal = previewJackets.size
            onProgress("クラウドのジャケットを取得中 (0/$jTotal)...")
            coroutineScope {
                previewJackets.map { (track, remoteAudio, decision) ->
                    async(Dispatchers.IO) {
                        jSem.withPermit {
                            val jacketMeta = decision.remoteFile!!
                            val ext = MusicDrivePolicy.extensionOf(jacketMeta.name).ifEmpty { "jpg" }
                            val rawFile = File(stageDir, "${track.id}_jacket_raw.$ext")
                            val downloaded = runCatching {
                                runDriveOp(app, gasUrl, gasToken) { token ->
                                    GoogleDriveClient.downloadFileDirect(token, jacketMeta.id, rawFile)
                                }
                                rawFile.isFile && rawFile.length() > 0L
                            }.getOrDefault(false)
                            var stagedArt: File? = null
                            var stagedThumb: File? = null
                            var remoteArtW = 0
                            var remoteArtH = 0
                            if (downloaded && rawFile.isFile) {
                                val rawBytes = runCatching { rawFile.readBytes() }.getOrNull()
                                if (rawBytes != null && rawBytes.isNotEmpty()) {
                                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                    BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
                                    remoteArtW = opts.outWidth.coerceAtLeast(0)
                                    remoteArtH = opts.outHeight.coerceAtLeast(0)
                                    val artDest = File(stageDir, "${track.id}_jacket_art.jpg")
                                    val thumbDest = File(stageDir, "${track.id}_jacket_thumb.jpg")
                                    val (savedArt, savedThumb) = MusicMetadataReader.saveArtFromBytes(
                                        bytes = rawBytes,
                                        artDestFile = artDest,
                                        thumbDestFile = thumbDest
                                    )
                                    stagedArt = savedArt?.let { File(it) }
                                    stagedThumb = savedThumb?.let { File(it) }
                                }
                            }
                            val (localW, localH) = imageDimensions(track.artPath)
                            val localFile = File(track.localPath)
                            val localArtMod = track.artPath?.let { File(it) }?.takeIf { it.isFile }?.lastModified() ?: 0L
                            val fallbackMeta = ExtractedTrackMeta(
                                title = track.title,
                                artist = track.artist,
                                album = track.album,
                                durationMs = track.durationMs,
                                artPath = stagedArt?.absolutePath,
                                thumbPath = stagedThumb?.absolutePath
                            )
                            val reason = buildJacketDiffReason(
                                kind = decision.kind,
                                localW = localW,
                                localH = localH,
                                remoteW = remoteArtW,
                                remoteH = remoteArtH,
                                remoteName = jacketMeta.name
                            )
                            candidates.add(
                                TrackDiffCandidate(
                                    track = track,
                                    remoteMeta = remoteAudio ?: jacketMeta,
                                    stagedAudioFile = null,
                                    stagedArtFile = stagedArt,
                                    stagedThumbFile = stagedThumb,
                                    remoteExtracted = fallbackMeta,
                                    localArtWidth = localW,
                                    localArtHeight = localH,
                                    remoteArtWidth = remoteArtW,
                                    remoteArtHeight = remoteArtH,
                                    localFileSizeBytes = localFile.length(),
                                    remoteFileSizeBytes = jacketMeta.sizeBytes,
                                    localModifiedMs = localArtMod,
                                    remoteModifiedMs = jacketMeta.modifiedTimeMs,
                                    coverChanged = true,
                                    contentChanged = false,
                                    nameChanged = false,
                                    expectedDriveName = remoteAudio?.name ?: expectedDriveFileName(track),
                                    changeReasons = listOf(reason),
                                    remoteJacketFile = jacketMeta
                                )
                            )
                            val n = jDone.incrementAndGet()
                            onProgress("クラウドのジャケットを取得中 ($n/$jTotal)...")
                        }
                    }
                }.awaitAll()
            }
        }

        // ファイル名のみ差分は MediaMetadataRetriever もダウンロードも不要で即構築する
        for ((track, remote, _) in nameOnlyItems) {
            val expectedName = resolvedDriveFileName(track, remote.name)
            val (artW, artH) = imageDimensions(track.artPath)
            val localFile = File(track.localPath)
            val fallbackMeta = ExtractedTrackMeta(
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = track.durationMs,
                artPath = track.artPath,
                thumbPath = track.thumbPath
            )
            candidates.add(
                TrackDiffCandidate(
                    track = track,
                    remoteMeta = remote,
                    stagedAudioFile = null,
                    stagedArtFile = track.artPath?.let { File(it) },
                    stagedThumbFile = track.thumbPath?.let { File(it) },
                    remoteExtracted = fallbackMeta,
                    localArtWidth = artW,
                    localArtHeight = artH,
                    remoteArtWidth = artW,
                    remoteArtHeight = artH,
                    localFileSizeBytes = localFile.length(),
                    remoteFileSizeBytes = remote.sizeBytes,
                    localModifiedMs = localFile.lastModified(),
                    remoteModifiedMs = remote.modifiedTimeMs,
                    coverChanged = false,
                    contentChanged = false,
                    nameChanged = true,
                    expectedDriveName = expectedName,
                    changeReasons = listOf(titleDiffReason(track, remote.name))
                )
            )
        }

        // 内容差分あり: 先頭 MAX_AUTO_PREVIEW_DOWNLOADS 曲を並列ダウンロードして音声メタ比較、
        // 超過分は即座にサイズ/ファイル名差分カードとして追加し、待ち時間を抑える
        val previewTargets = contentItems.take(MAX_AUTO_PREVIEW_DOWNLOADS)
        val deferredTargets = contentItems.drop(MAX_AUTO_PREVIEW_DOWNLOADS)

        for ((track, remote, _) in deferredTargets) {
            val nameDiff = hasTitleDiff(track, remote.name)
            val expectedName = resolvedDriveFileName(track, remote.name)
            val localFile = File(track.localPath)
            val (artW, artH) = imageDimensions(track.artPath)
            val localModMs = localFile.lastModified()
            val remoteModMs = remote.modifiedTimeMs
            val matchedJacket = track.artDriveFileId?.let { jacketById[it] }
                ?: findBestJacketMatch(track, remote, jacketIndex)
            val reasons = buildDeferredReasons(
                localBytes = localFile.length(),
                remoteBytes = remote.sizeBytes,
                localModifiedMs = localModMs,
                remoteModifiedMs = remoteModMs,
                titleReason = if (nameDiff) titleDiffReason(track, remote.name) else null,
                previewStatus = DiffPreviewStatus.DEFERRED_LIMIT
            )
            val fallbackMeta = ExtractedTrackMeta(
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = track.durationMs,
                artPath = track.artPath,
                thumbPath = track.thumbPath
            )
            candidates.add(
                TrackDiffCandidate(
                    track = track,
                    remoteMeta = remote,
                    stagedAudioFile = null,
                    stagedArtFile = null,
                    stagedThumbFile = null,
                    remoteExtracted = fallbackMeta,
                    localArtWidth = artW,
                    localArtHeight = artH,
                    remoteArtWidth = 0,
                    remoteArtHeight = 0,
                    localFileSizeBytes = localFile.length(),
                    remoteFileSizeBytes = remote.sizeBytes,
                    localModifiedMs = localModMs,
                    remoteModifiedMs = remoteModMs,
                    coverChanged = false,
                    contentChanged = true,
                    nameChanged = nameDiff,
                    expectedDriveName = expectedName,
                    changeReasons = reasons,
                    remoteJacketFile = matchedJacket,
                    previewStatus = DiffPreviewStatus.DEFERRED_LIMIT
                )
            )
        }

        if (previewTargets.isNotEmpty()) {
            val previewSem = Semaphore(PREVIEW_PARALLELISM)
            val previewDone = AtomicInteger(0)
            val previewTotal = previewTargets.size
            onProgress("差分プレビューを並列生成中 (0/$previewTotal)...")

            coroutineScope {
                previewTargets.map { (track, remote, _) ->
                    async(Dispatchers.IO) {
                        previewSem.withPermit {
                            val nameDiff = hasTitleDiff(track, remote.name)
                            val expectedName = resolvedDriveFileName(track, remote.name)
                            val ext = MusicDrivePolicy.extensionOf(remote.name).ifEmpty { "ogg" }
                            val stagedAudio = File(stageDir, "${track.id}.$ext")
                            val stagedArt = File(stageDir, "${track.id}_art.jpg")
                            val stagedThumb = File(stageDir, "${track.id}_thumb.jpg")
                            val matchedJacket = track.artDriveFileId?.let { jacketById[it] }
                                ?: findBestJacketMatch(track, remote, jacketIndex)

                            val downloaded = runCatching {
                                runDriveOp(app, gasUrl, gasToken) { token ->
                                    GoogleDriveClient.downloadFileDirect(
                                        accessToken = token,
                                        fileId = remote.id,
                                        destFile = stagedAudio,
                                        expectedMd5 = remote.md5Checksum.takeIf { it.isNotBlank() },
                                        expectedSizeBytes = remote.sizeBytes.takeIf { it > 0L },
                                        validateBeforeCommit = { isValidAudioFileForSync(it, stagedAudio.name) }
                                    )
                                }
                                stagedAudio.isFile && stagedAudio.length() > 0L
                            }.getOrDefault(false)
                            val localFile = File(track.localPath)
                            if (downloaded && stagedAudio.isFile) {
                                candidates.add(
                                    buildDetailedCandidate(
                                        track = track,
                                        remote = remote,
                                        localFile = localFile,
                                        stagedAudio = stagedAudio,
                                        stagedArt = stagedArt,
                                        stagedThumb = stagedThumb,
                                        nameDiff = nameDiff,
                                        expectedName = expectedName,
                                        remoteJacketFile = matchedJacket
                                    )
                                )
                            } else {
                                // プレビュー取得に失敗しても差分候補から絶対に脱落させない
                                val (artW, artH) = imageDimensions(track.artPath)
                                val localModMs = localFile.lastModified()
                                val remoteModMs = remote.modifiedTimeMs
                                val reasons = buildDeferredReasons(
                                    localBytes = localFile.length(),
                                    remoteBytes = remote.sizeBytes,
                                    localModifiedMs = localModMs,
                                    remoteModifiedMs = remoteModMs,
                                    titleReason = if (nameDiff) titleDiffReason(track, remote.name) else null,
                                    previewStatus = DiffPreviewStatus.FETCH_FAILED
                                )
                                val fallbackMeta = ExtractedTrackMeta(
                                    title = track.title,
                                    artist = track.artist,
                                    album = track.album,
                                    durationMs = track.durationMs,
                                    artPath = track.artPath,
                                    thumbPath = track.thumbPath
                                )
                                candidates.add(
                                    TrackDiffCandidate(
                                        track = track,
                                        remoteMeta = remote,
                                        stagedAudioFile = null,
                                        stagedArtFile = null,
                                        stagedThumbFile = null,
                                        remoteExtracted = fallbackMeta,
                                        localArtWidth = artW,
                                        localArtHeight = artH,
                                        remoteArtWidth = 0,
                                        remoteArtHeight = 0,
                                        localFileSizeBytes = localFile.length(),
                                        remoteFileSizeBytes = remote.sizeBytes,
                                        localModifiedMs = localModMs,
                                        remoteModifiedMs = remoteModMs,
                                        coverChanged = false,
                                        contentChanged = true,
                                        nameChanged = nameDiff,
                                        expectedDriveName = expectedName,
                                        changeReasons = reasons,
                                        remoteJacketFile = matchedJacket,
                                        previewStatus = DiffPreviewStatus.FETCH_FAILED
                                    )
                                )
                            }
                            val done = previewDone.incrementAndGet()
                            onProgress("差分プレビューを並列生成中 ($done/$previewTotal)...")
                        }
                    }
                }.awaitAll()
            }
        }

        val sortedCandidates = candidates.sortedWith(
            compareByDescending<TrackDiffCandidate> { it.contentChanged }
                .thenBy { it.track.title.lowercase(Locale.ROOT) }
        )

        return DiffScanResult(
            checkedTrackCount = checkedCount,
            candidates = sortedCandidates,
            phoneOnlyTracks = phoneOnlyTracks,
            driveOnlyFiles = driveOnlyFiles,
            targetDriveFolderId = primaryFolderId
        )
    }

    /** 省略された1曲だけを Drive から一時取得し、ジャケット・タグ等の詳細差分を返す */
    suspend fun inspectCandidateDetail(
        context: Context,
        candidate: TrackDiffCandidate
    ): TrackDiffCandidate? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return@withContext null
        }
        val stageDir = createSessionStageDir(app, "inspect")
        retainStageDir(stageDir)
        val track = candidate.track
        val remote = candidate.remoteMeta
        val ext = MusicDrivePolicy.extensionOf(remote.name).ifEmpty { "ogg" }
        val stagedAudio = File(stageDir, "${track.id}.$ext")
        val stagedArt = File(stageDir, "${track.id}_art.jpg")
        val stagedThumb = File(stageDir, "${track.id}_thumb.jpg")

        val downloaded = try {
            runCatching {
                runDriveOp(app, gasUrl, gasToken) { token ->
                    GoogleDriveClient.downloadFileDirect(
                        accessToken = token,
                        fileId = remote.id,
                        destFile = stagedAudio,
                        expectedMd5 = remote.md5Checksum.takeIf { it.isNotBlank() },
                        expectedSizeBytes = remote.sizeBytes.takeIf { it > 0L },
                        validateBeforeCommit = { isValidAudioFileForSync(it, stagedAudio.name) }
                    )
                }
                stagedAudio.isFile && stagedAudio.length() > 0L
            }.getOrDefault(false)
        } finally {
            releaseStageDir(stageDir)
        }
        if (!downloaded) {
            return@withContext null
        }
        val localFile = File(track.localPath)
        if (!localFile.isFile) {
            return@withContext null
        }
        buildDetailedCandidate(
            track = track,
            remote = remote,
            localFile = localFile,
            stagedAudio = stagedAudio,
            stagedArt = stagedArt,
            stagedThumb = stagedThumb,
            nameDiff = candidate.nameChanged,
            expectedName = candidate.expectedDriveName,
            remoteJacketFile = candidate.remoteJacketFile
        )
    }

    private suspend fun buildDetailedCandidate(
        track: MusicTrack,
        remote: DriveFileMeta,
        localFile: File,
        stagedAudio: File,
        stagedArt: File,
        stagedThumb: File,
        nameDiff: Boolean,
        expectedName: String,
        remoteJacketFile: DriveFileMeta? = null
    ): TrackDiffCandidate {
        val remoteExtracted = MusicMetadataReader.extract(
            audioFile = stagedAudio,
            artDestFile = stagedArt,
            thumbDestFile = stagedThumb,
            fallbackTitle = track.title,
            fallbackArtist = track.artist,
            fallbackAlbum = track.album,
            artMode = ArtExtractMode.SKIP
        )
        val (localArtW, localArtH) = imageDimensions(track.artPath)
        val localModMs = localFile.lastModified()
        val remoteModMs = remote.modifiedTimeMs

        val reasons = buildChangeReasons(
            localTrack = track,
            remoteMeta = remoteExtracted,
            localBytes = localFile.length(),
            remoteBytes = stagedAudio.length(),
            localModifiedMs = localModMs,
            remoteModifiedMs = remoteModMs
        ).toMutableList()
        if (nameDiff) {
            reasons.add(0, titleDiffReason(track, remote.name))
        }
        return TrackDiffCandidate(
            track = track,
            remoteMeta = remote,
            stagedAudioFile = stagedAudio,
            stagedArtFile = null,
            stagedThumbFile = null,
            remoteExtracted = remoteExtracted,
            localArtWidth = localArtW,
            localArtHeight = localArtH,
            remoteArtWidth = 0,
            remoteArtHeight = 0,
            localFileSizeBytes = localFile.length(),
            remoteFileSizeBytes = stagedAudio.length(),
            localModifiedMs = localModMs,
            remoteModifiedMs = remoteModMs,
            coverChanged = false,
            contentChanged = true,
            nameChanged = nameDiff,
            expectedDriveName = expectedName,
            changeReasons = reasons,
            remoteJacketFile = remoteJacketFile,
            previewStatus = DiffPreviewStatus.LOADED
        )
    }

    /**
     * ユーザーが確認・選択した差分候補のみをローカル曲へ並列反映する（JSON 管理項目は保持）。
     * 6並列ダウンロード + 3並列ローカル差し替え・メタデータ抽出パイプラインで動作し、
     * SyncTransferTracker へリアルタイム進捗・転送速度・完了/失敗キーを通知する。
     */
    suspend fun applySelected(
        context: Context,
        selected: List<TrackDiffCandidate>,
        tracker: SyncTransferTracker? = null,
        accessTokenOverride: String? = null,
        stageCleanup: StageCleanupMode = StageCleanupMode.CLEAR_ON_FINISH,
        onProgress: ((String) -> Unit)? = null,
        downloader: (suspend (String, String, File, (Long) -> Unit) -> Pair<File, String>)? = null
    ): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val contentItems = selected.filter { it.contentChanged }
        if (contentItems.isEmpty()) {
            return@withContext 0
        }

        val needDownload = contentItems.any { it.stagedAudioFile == null || !it.stagedAudioFile.isFile }
        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        val hasGasConfig = gasUrl.isNotBlank() && gasToken.isNotBlank()
        val fixedToken = accessTokenOverride?.takeIf { it.isNotBlank() }
        val canDownload = !needDownload || downloader != null || fixedToken != null || (
            hasGasConfig && runCatching { DriveSessionCache.acquire(app, gasUrl, gasToken) }.isSuccess
            )

        val workStageDir = createSessionStageDir(app, "apply")
        retainStageDir(workStageDir)
        val netDlSem = Semaphore(DOWNLOAD_NET_PARALLELISM)
        val parseSem = Semaphore(METADATA_PARSE_PARALLELISM)
        val total = contentItems.size
        val done = AtomicInteger(0)
        val applied = AtomicInteger(0)
        val pendingLock = Any()
        val pendingCommit = ArrayList<MusicTrack>(INCREMENTAL_COMMIT_BATCH)

        fun flushPendingTracks() {
            val batch: List<MusicTrack>
            synchronized(pendingLock) {
                if (pendingCommit.isEmpty()) {
                    return
                }
                batch = ArrayList(pendingCommit)
                pendingCommit.clear()
            }
            MusicLibraryStore.upsertTracksBatch(app, batch, triggerAutoBackup = false)
            MusicFileHashCache.flushIfDirty(app)
        }

        suspend fun downloadWithRetry(
            fileId: String,
            destFile: File,
            expectedMd5: String? = null,
            expectedSizeBytes: Long? = null,
            validateBeforeCommit: ((File) -> Boolean)? = null,
            onBytesRead: (Long) -> Unit
        ): Pair<File, String> {
            if (downloader != null) {
                return downloader(fixedToken.orEmpty(), fileId, destFile, onBytesRead)
            }
            if (fixedToken != null) {
                return GoogleDriveClient.downloadFileDirectWithMd5(
                    accessToken = fixedToken,
                    fileId = fileId,
                    destFile = destFile,
                    computeMd5 = true,
                    expectedMd5 = expectedMd5,
                    expectedSizeBytes = expectedSizeBytes,
                    validateBeforeCommit = validateBeforeCommit,
                    onBytesRead = onBytesRead
                )
            }
            return runDriveOp(app, gasUrl, gasToken) { token ->
                GoogleDriveClient.downloadFileDirectWithMd5(
                    accessToken = token,
                    fileId = fileId,
                    destFile = destFile,
                    computeMd5 = true,
                    expectedMd5 = expectedMd5,
                    expectedSizeBytes = expectedSizeBytes,
                    validateBeforeCommit = validateBeforeCommit,
                    onBytesRead = onBytesRead
                )
            }
        }

        val fallbackJacketFetcher: (suspend (String, File) -> Boolean)? = when {
            downloader != null -> null
            fixedToken != null -> { fileId, destFile ->
                GoogleDriveClient.downloadFileDirect(fixedToken, fileId, destFile)
                destFile.isFile && destFile.length() > 0L
            }
            hasGasConfig -> { fileId, destFile ->
                runDriveOp(app, gasUrl, gasToken) { token ->
                    GoogleDriveClient.downloadFileDirect(token, fileId, destFile)
                }
                destFile.isFile && destFile.length() > 0L
            }
            else -> null
        }

        tracker?.startPhase("クラウドの変更を端末へ6並列反映中", total)
        onProgress?.invoke("クラウドの変更を端末へ並列反映中 (0/$total)...")

        try {
            coroutineScope {
                contentItems.map { item ->
                    async(Dispatchers.IO) {
                        val itemKey = modifiedSyncKey(item.track.id)
                        val taskLabel = "↓ ${shortTrackLabel(item.track.title, item.remoteMeta.name)}"
                        val preStaged = item.stagedAudioFile?.takeIf { it.isFile }

                        // Stage 1: ステージ済みファイル再利用、未取得なら 6並列ストリーム取得
                        val (stagedFile, downloadedMd5) = if (preStaged != null) {
                            tracker?.taskStarted(taskLabel, itemKey)
                            tracker?.updateItemProgress(itemKey, PRESTAGED_READY_PCT)
                            preStaged to null
                        } else {
                            netDlSem.withPermit {
                                tracker?.taskStarted(taskLabel, itemKey)
                                if (!canDownload) {
                                    null to null
                                } else {
                                    val ext = MusicDrivePolicy.extensionOf(item.remoteMeta.name).ifEmpty { "ogg" }
                                    val target = File(workStageDir, "${item.track.id}.$ext")
                                    var receivedBytes = 0L
                                    runCatching {
                                        val (file, md5) = downloadWithRetry(
                                            fileId = item.remoteMeta.id,
                                            destFile = target,
                                            expectedMd5 = item.remoteMeta.md5Checksum.takeIf { it.isNotBlank() },
                                            expectedSizeBytes = item.remoteMeta.sizeBytes.takeIf { it > 0L },
                                            validateBeforeCommit = { isValidAudioFileForSync(it, target.name) }
                                        ) { delta ->
                                            tracker?.recordBytes(delta)
                                            receivedBytes += delta
                                            val pct = computeTransferPercent(
                                                receivedBytes,
                                                item.remoteMeta.sizeBytes
                                            )
                                            tracker?.updateItemProgress(itemKey, pct)
                                        }
                                        if (file.isFile && file.length() > 0L) {
                                            file to md5.ifBlank { null }
                                        } else {
                                            null to null
                                        }
                                    }.getOrDefault(null to null)
                                }
                            }
                        }

                        // Stage 2: ローカル差し替え・メタデータマージ（既存ジャケット保護）
                        val updated = if (stagedFile != null && stagedFile.isFile) {
                            tracker?.updateItemProgress(itemKey, APPLY_STAGE_PCT)
                            parseSem.withPermit {
                                replaceAndMergeTrack(
                                    app = app,
                                    item = item,
                                    stagedFile = stagedFile,
                                    knownMd5 = downloadedMd5,
                                    workStageDir = workStageDir,
                                    fallbackJacketFetcher = fallbackJacketFetcher
                                )
                            }
                        } else {
                            null
                        }

                        if (updated != null) {
                            applied.incrementAndGet()
                            val shouldFlush = synchronized(pendingLock) {
                                pendingCommit.add(updated)
                                pendingCommit.size >= INCREMENTAL_COMMIT_BATCH
                            }
                            if (shouldFlush) {
                                flushPendingTracks()
                            }
                        }

                        tracker?.taskFinished(taskLabel, itemKey, success = updated != null)
                        val finished = done.incrementAndGet()
                        onProgress?.invoke("クラウドの変更を端末へ並列反映中 ($finished/$total)...")
                    }
                }.awaitAll()
            }
        } finally {
            withContext<Unit>(NonCancellable) {
                flushPendingTracks()
                releaseAndDeleteStageDirs(setOf(workStageDir))
            }
        }

        val appliedCount = applied.get()
        if (appliedCount > 0) {
            MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
        }
        if (stageCleanup == StageCleanupMode.CLEAR_ON_FINISH) {
            clearStage(app)
        }
        appliedCount
    }

    /** ダウンロード済みステージング音声をローカル配置し、既存ローカルジャケットを保護しつつメタをマージする */
    private suspend fun replaceAndMergeTrack(
        app: Context,
        item: TrackDiffCandidate,
        stagedFile: File,
        knownMd5: String?,
        workStageDir: File,
        fallbackJacketFetcher: (suspend (String, File) -> Boolean)? = null
    ): MusicTrack? {
        val destAudio = File(item.track.localPath)
        val copied = runCatching {
            destAudio.parentFile?.mkdirs()
            val tmp = File(destAudio.parentFile, "${destAudio.name}.sync_tmp")
            stagedFile.copyTo(tmp, overwrite = true)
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
            return null
        }

        if (!knownMd5.isNullOrBlank()) {
            MusicFileHashCache.recordKnownHashDeferred(app, destAudio, knownMd5)
        } else {
            MusicFileHashCache.recordFileHash(app, destAudio)
        }

        val hasLocalArt = !item.track.artPath.isNullOrBlank() && File(item.track.artPath).isFile
        val artKey = "${item.track.id}_${System.currentTimeMillis()}"
        val newArtFile = MusicLibraryStore.artFileFor(app, artKey)
        val newThumbFile = MusicLibraryStore.thumbFileFor(app, artKey)

        var resolvedArtDriveFileId = item.track.artDriveFileId
        var resolvedArtMd5 = item.track.artMd5
        var downloadedArtPath: String? = null
        var downloadedThumbPath: String? = null

        if (!hasLocalArt) {
            val driveJacketId = item.track.artDriveFileId?.takeIf { it.isNotBlank() }
                ?: item.remoteJacketFile?.id?.takeIf { it.isNotBlank() }
            if (driveJacketId != null && fallbackJacketFetcher != null) {
                workStageDir.mkdirs()
                val tmpJacket = File(workStageDir, "${item.track.id}_fallback_jacket.img")
                val dlOk = runCatching {
                    fallbackJacketFetcher(driveJacketId, tmpJacket)
                }.getOrDefault(false)
                if (dlOk) {
                    val rawBytes = runCatching { tmpJacket.readBytes() }.getOrNull()
                    if (rawBytes != null && rawBytes.isNotEmpty()) {
                        val (savedArt, savedThumb) = MusicMetadataReader.saveArtFromBytes(
                            bytes = rawBytes,
                            artDestFile = newArtFile,
                            thumbDestFile = newThumbFile
                        )
                        if (savedArt != null) {
                            downloadedArtPath = savedArt
                            downloadedThumbPath = savedThumb
                            resolvedArtDriveFileId = driveJacketId
                            resolvedArtMd5 = item.remoteJacketFile?.md5Checksum?.takeIf { it.isNotBlank() }
                                ?: bytesMd5(rawBytes)
                        }
                    }
                }
            }
        }

        val extractArtMode = if (hasLocalArt || downloadedArtPath != null) {
            ArtExtractMode.SKIP
        } else {
            ArtExtractMode.EXTRACT
        }
        val extracted = MusicMetadataReader.extract(
            audioFile = destAudio,
            artDestFile = newArtFile,
            thumbDestFile = newThumbFile,
            fallbackTitle = item.remoteExtracted.title,
            fallbackArtist = item.remoteExtracted.artist,
            fallbackAlbum = item.remoteExtracted.album,
            artMode = extractArtMode
        )
        val refreshed = if (downloadedArtPath != null) {
            extracted.copy(artPath = downloadedArtPath, thumbPath = downloadedThumbPath)
        } else {
            extracted
        }

        val remoteFileTitle = item.remoteMeta.name.substringBeforeLast('.').trim().ifEmpty { refreshed.title }
        val resolvedDurationMs = if (refreshed.durationMs > 0L) refreshed.durationMs else item.track.durationMs
        val fallbackSilenceMs = if (item.track.leadingSilenceMs < 0L) {
            MusicLeadingSilenceAnalyzer.analyzeFile(destAudio, resolvedDurationMs)
        } else {
            item.track.leadingSilenceMs
        }
        return mergeAppliedAudioTrack(
            localTrack = item.track,
            refreshed = refreshed,
            remoteFileTitle = remoteFileTitle,
            resolvedDurationMs = resolvedDurationMs,
            analyzedFallbackSilenceMs = fallbackSilenceMs,
            artPolicy = if (hasLocalArt) {
                ExistingArtPolicy.PRESERVE_LOCAL_IF_PRESENT
            } else {
                ExistingArtPolicy.USE_REFRESHED
            },
            resolvedArtDriveFileId = resolvedArtDriveFileId,
            resolvedArtMd5 = resolvedArtMd5
        )
    }

    /**
     * クラウド音源ファイル適用時に、JSON側管理項目（artist / album / tags / isFavorite / loop / 冒頭無音）と
     * 既存のローカルジャケット（artPath / thumbPath / artDriveFileId / artMd5）を一切上書きせず保持し、
     * 音声ファイル本体由来（再生時間・曲名）のみ更新する。
     */
    internal fun mergeAppliedAudioTrack(
        localTrack: MusicTrack,
        refreshed: ExtractedTrackMeta,
        remoteFileTitle: String,
        resolvedDurationMs: Long,
        analyzedFallbackSilenceMs: Long,
        artPolicy: ExistingArtPolicy = ExistingArtPolicy.PRESERVE_LOCAL_IF_PRESENT,
        resolvedArtDriveFileId: String? = localTrack.artDriveFileId,
        resolvedArtMd5: String? = localTrack.artMd5
    ): MusicTrack {
        val resolvedSilenceMs = if (localTrack.leadingSilenceMs >= 0L) {
            localTrack.leadingSilenceMs
        } else {
            analyzedFallbackSilenceMs
        }
        val preserveLocalArt = artPolicy == ExistingArtPolicy.PRESERVE_LOCAL_IF_PRESENT &&
            !localTrack.artPath.isNullOrBlank()
        val finalArtPath = if (preserveLocalArt) {
            localTrack.artPath
        } else {
            refreshed.artPath ?: localTrack.artPath
        }
        val finalThumbPath = if (preserveLocalArt) {
            localTrack.thumbPath ?: localTrack.artPath
        } else {
            refreshed.thumbPath ?: localTrack.thumbPath
        }
        val finalArtDriveFileId = if (preserveLocalArt) {
            localTrack.artDriveFileId
        } else {
            resolvedArtDriveFileId
        }
        val finalArtMd5 = if (preserveLocalArt) {
            localTrack.artMd5
        } else {
            resolvedArtMd5
        }
        return localTrack.copy(
            title = remoteFileTitle,
            durationMs = resolvedDurationMs,
            artPath = finalArtPath,
            thumbPath = finalThumbPath,
            artDriveFileId = finalArtDriveFileId,
            artMd5 = finalArtMd5,
            titleEditedLocally = false,
            leadingSilenceMs = resolvedSilenceMs
        )
    }

    /** ユーザーが選択した差分候補について、スマホ側のデータ・曲名で Google Drive を並列上書き/リネームする */
    suspend fun uploadSelectedToDrive(
        context: Context,
        selected: List<TrackDiffCandidate>,
        tracker: SyncTransferTracker? = null,
        onProgress: (String) -> Unit
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return@withContext 0 to selected.size
        }
        if (DriveSessionCache.peekValid(app, gasUrl, gasToken) == null) {
            onProgress("Google Drive 認証中...")
        }
        runCatching {
            DriveSessionCache.acquire(app, gasUrl, gasToken)
        }.getOrElse {
            return@withContext 0 to selected.size
        }

        val uploaded = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val done = AtomicInteger(0)
        val total = selected.size
        val uploadSem = Semaphore(DRIVE_UPLOAD_PARALLELISM)
        val metaSem = Semaphore(DRIVE_META_PARALLELISM)

        tracker?.startPhase("端末の変更を Drive へ並列送信中", total)
        coroutineScope {
            selected.map { item ->
                async(Dispatchers.IO) {
                    val itemKey = modifiedSyncKey(item.track.id)
                    val taskLabel = "↑ ${shortTrackLabel(item.track.title, item.remoteMeta.name)}"
                    val ok = if (!item.contentChanged && item.nameChanged) {
                        metaSem.withPermit {
                            tracker?.taskStarted(taskLabel, itemKey)
                            tracker?.updateItemProgress(itemKey, META_OP_PROGRESS_PCT)
                            runCatching {
                                runDriveOp(app, gasUrl, gasToken) { token ->
                                    GoogleDriveClient.renameFileDirect(
                                        token,
                                        item.remoteMeta.id,
                                        item.expectedDriveName
                                    )
                                }
                                true
                            }.getOrDefault(false)
                        }
                    } else {
                        uploadSem.withPermit {
                            tracker?.taskStarted(taskLabel, itemKey)
                            overwriteTrackDirect(app, gasUrl, gasToken, item, tracker, itemKey)
                        }
                    }
                    if (ok) {
                        if (item.track.titleEditedLocally) {
                            MusicLibraryStore.upsertTrack(app, item.track.copy(titleEditedLocally = false))
                        }
                        uploaded.incrementAndGet()
                    } else {
                        failed.incrementAndGet()
                    }
                    tracker?.taskFinished(taskLabel, itemKey, success = ok)
                    val count = done.incrementAndGet()
                    onProgress("Drive を並列更新中 ($count/$total)...")
                }
            }.awaitAll()
        }
        clearStage(app)
        uploaded.get() to failed.get()
    }

    /** スマホ側の全データ（内容・曲名ファイル名・スマホのみ曲・Drive余剰削除）で Google Drive を並列完全同期する */
    suspend fun mirrorPhoneToDrive(
        context: Context,
        scan: DiffScanResult,
        extraPolicy: DriveExtraPolicy,
        onProgress: (String) -> Unit
    ): MirrorDriveResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return@withContext MirrorDriveResult(failed = 1)
        }
        if (DriveSessionCache.peekValid(app, gasUrl, gasToken) == null) {
            onProgress("Google Drive 認証中...")
        }
        runCatching {
            DriveSessionCache.acquire(app, gasUrl, gasToken)
        }.getOrElse {
            return@withContext MirrorDriveResult(failed = 1)
        }

        val overwritten = AtomicInteger(0)
        val renamed = AtomicInteger(0)
        val uploaded = AtomicInteger(0)
        val trashed = AtomicInteger(0)
        val failed = AtomicInteger(0)

        val contentTargets = scan.candidates.filter { it.contentChanged }
        val renameTargets = scan.candidates.filter { !it.contentChanged && it.nameChanged }
        val uploadTargets = if (!scan.targetDriveFolderId.isNullOrBlank()) scan.phoneOnlyTracks else emptyList()
        val trashTargets = if (extraPolicy == DriveExtraPolicy.TRASH_EXTRAS) scan.driveOnlyFiles else emptyList()

        val uploadSem = Semaphore(DRIVE_UPLOAD_PARALLELISM)
        val metaSem = Semaphore(DRIVE_META_PARALLELISM)

        // 1. 高速なメタデータ処理（リネーム + ゴミ箱移動）を並列実行
        if (renameTargets.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = renameTargets.size
            onProgress("Drive ファイル名を並列リネーム中 (0/$total)...")
            coroutineScope {
                renameTargets.map { item ->
                    async(Dispatchers.IO) {
                        metaSem.withPermit {
                            val ok = runCatching {
                                runDriveOp(app, gasUrl, gasToken) { token ->
                                    GoogleDriveClient.renameFileDirect(
                                        token,
                                        item.remoteMeta.id,
                                        item.expectedDriveName
                                    )
                                }
                                true
                            }.getOrDefault(false)
                            if (ok) {
                                if (item.track.titleEditedLocally) {
                                    MusicLibraryStore.upsertTrack(app, item.track.copy(titleEditedLocally = false))
                                }
                                renamed.incrementAndGet()
                            } else {
                                failed.incrementAndGet()
                            }
                            val n = done.incrementAndGet()
                            if (n % 5 == 0 || n == total) {
                                onProgress("Drive ファイル名を並列リネーム中 ($n/$total)...")
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        if (trashTargets.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = trashTargets.size
            onProgress("Drive 余剰ファイルを並列でゴミ箱へ移動中 (0/$total)...")
            coroutineScope {
                trashTargets.map { remote ->
                    async(Dispatchers.IO) {
                        metaSem.withPermit {
                            val ok = runCatching {
                                runDriveOp(app, gasUrl, gasToken) { token ->
                                    GoogleDriveClient.trashFileDirect(token, remote.id)
                                }
                                true
                            }.getOrDefault(false)
                            if (ok) {
                                trashed.incrementAndGet()
                            } else {
                                failed.incrementAndGet()
                            }
                            val n = done.incrementAndGet()
                            if (n % 5 == 0 || n == total) {
                                onProgress("Drive 余剰ファイルを並列でゴミ箱へ移動中 ($n/$total)...")
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        // 2. 内容差分のある曲を直接バイナリで並列上書き
        if (contentTargets.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = contentTargets.size
            onProgress("内容差分を並列上書き中 (0/$total)...")
            coroutineScope {
                contentTargets.map { item ->
                    async(Dispatchers.IO) {
                        uploadSem.withPermit {
                            val ok = overwriteTrackDirect(app, gasUrl, gasToken, item)
                            if (ok) {
                                if (item.track.titleEditedLocally) {
                                    MusicLibraryStore.upsertTrack(app, item.track.copy(titleEditedLocally = false))
                                }
                                overwritten.incrementAndGet()
                            } else {
                                failed.incrementAndGet()
                            }
                            val n = done.incrementAndGet()
                            onProgress("内容差分を並列上書き中 ($n/$total)...")
                        }
                    }
                }.awaitAll()
            }
        }

        // 3. スマホのみの曲を 64KB ストリーミングで並列アップロード（ヒープ圧迫なし）
        val folderId = scan.targetDriveFolderId
        if (!folderId.isNullOrBlank() && uploadTargets.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = uploadTargets.size
            onProgress("スマホのみの曲を並列アップロード中 (0/$total)...")
            coroutineScope {
                uploadTargets.map { track ->
                    async(Dispatchers.IO) {
                        uploadSem.withPermit {
                            val localFile = File(track.localPath)
                            if (localFile.isFile) {
                                val fileName = expectedDriveFileName(track)
                                val ext = MusicDrivePolicy.extensionOf(localFile.name).ifEmpty { "ogg" }
                                val newId = runCatching {
                                    runDriveOp(app, gasUrl, gasToken) { token ->
                                        GoogleDriveClient.uploadFileDirect(
                                            accessToken = token,
                                            folderId = folderId,
                                            fileName = fileName,
                                            mimeType = mimeTypeForExt(ext),
                                            file = localFile
                                        )
                                    }
                                }.getOrNull()
                                if (!newId.isNullOrBlank()) {
                                    MusicLibraryStore.updateTrackDriveId(app, track.id, newId)
                                    uploaded.incrementAndGet()
                                } else {
                                    failed.incrementAndGet()
                                }
                            }
                            val n = done.incrementAndGet()
                            onProgress("スマホのみの曲を並列アップロード中 ($n/$total)...")
                        }
                    }
                }.awaitAll()
            }
        }

        clearStage(app)
        MirrorDriveResult(
            overwritten = overwritten.get(),
            renamed = renamed.get(),
            uploaded = uploaded.get(),
            trashed = trashed.get(),
            failed = failed.get()
        )
    }

    internal fun isValidAudioFileForSync(file: File, expectedFileName: String = file.name): Boolean =
        OggVorbisTagWriter.isValidAudioFileForSync(file, expectedFileName)

    private suspend fun overwriteTrackDirect(
        app: Context,
        gasUrl: String,
        gasToken: String,
        item: TrackDiffCandidate,
        tracker: SyncTransferTracker? = null,
        itemKey: String? = null
    ): Boolean {
        val localFile = File(item.track.localPath)
        if (!localFile.isFile || !isValidAudioFileForSync(localFile)) {
            return false
        }
        val ext = MusicDrivePolicy.extensionOf(localFile.name).ifEmpty { "ogg" }
        val totalBytes = localFile.length()
        return runCatching {
            runDriveOp(app, gasUrl, gasToken) { token ->
                var sentBytes = 0L
                GoogleDriveClient.overwriteFileDirect(
                    accessToken = token,
                    fileId = item.remoteMeta.id,
                    fileName = item.expectedDriveName,
                    mimeType = mimeTypeForExt(ext),
                    file = localFile,
                    onBytesWritten = { delta ->
                        tracker?.recordBytes(delta)
                        sentBytes += delta
                        if (!itemKey.isNullOrBlank()) {
                            tracker?.updateItemProgress(itemKey, computeTransferPercent(sentBytes, totalBytes))
                        }
                    }
                )
            }
            if (!itemKey.isNullOrBlank()) {
                tracker?.updateItemProgress(itemKey, APPLY_STAGE_PCT)
            }
            true
        }.getOrDefault(false)
    }

    internal fun modifiedSyncKey(trackId: String): String = "mod_$trackId"

    internal fun driveOnlySyncKey(remoteId: String): String = "drv_$remoteId"

    internal fun phoneOnlySyncKey(trackId: String): String = "phn_$trackId"

    internal fun computeTransferPercent(transferredBytes: Long, expectedBytes: Long): Int {
        if (expectedBytes <= 0L) {
            return TRANSFER_PCT_UNKNOWN
        }
        return ((transferredBytes * TRANSFER_PCT_MAX.toLong()) / expectedBytes)
            .toInt()
            .coerceIn(TRANSFER_PCT_MIN, TRANSFER_PCT_MAX)
    }

    private fun shortTrackLabel(title: String, remoteName: String): String {
        val clean = title.trim().ifEmpty { remoteName.substringBeforeLast('.').trim() }
        return clean.take(TASK_LABEL_MAX_CHARS)
    }

    fun buildUnifiedItems(scan: DiffScanResult): List<UnifiedSyncItem> {
        val list = ArrayList<UnifiedSyncItem>(
            scan.driveOnlyFiles.size + scan.candidates.size + scan.phoneOnlyTracks.size
        )
        for (remote in scan.driveOnlyFiles) {
            list.add(
                UnifiedSyncItem(
                    kind = SyncItemKind.DRIVE_ONLY,
                    remoteMeta = remote,
                    action = SyncAction.DRIVE_TO_PHONE
                )
            )
        }
        for (cand in scan.candidates) {
            val localFile = File(cand.track.localPath)
            val localAudioCorrupted = cand.contentChanged &&
                localFile.isFile &&
                !isValidAudioFileForSync(localFile)
            // ローカル音声が破損している場合はタイムスタンプに関わらずクラウド正常版からの修復を強制選択する
            val defaultAction = when {
                localAudioCorrupted ->
                    SyncAction.DRIVE_TO_PHONE
                !cand.contentChanged && cand.coverChanged && cand.remoteJacketFile == null ->
                    SyncAction.PHONE_TO_DRIVE
                !cand.contentChanged && cand.coverChanged && cand.localArtWidth <= 0 ->
                    SyncAction.DRIVE_TO_PHONE
                !cand.contentChanged && cand.coverChanged &&
                    cand.localModifiedMs > 0L && cand.remoteModifiedMs > 0L &&
                    cand.localModifiedMs > cand.remoteModifiedMs + TIMESTAMP_TOLERANCE_MS ->
                    SyncAction.PHONE_TO_DRIVE
                !cand.contentChanged && cand.coverChanged ->
                    SyncAction.DRIVE_TO_PHONE
                !cand.contentChanged && cand.nameChanged && !cand.track.titleEditedLocally ->
                    SyncAction.DRIVE_TO_PHONE
                !cand.contentChanged && cand.nameChanged && cand.track.titleEditedLocally ->
                    SyncAction.PHONE_TO_DRIVE
                cand.localModifiedMs > 0L && cand.remoteModifiedMs > 0L &&
                    cand.localModifiedMs > cand.remoteModifiedMs + TIMESTAMP_TOLERANCE_MS ->
                    SyncAction.PHONE_TO_DRIVE
                cand.localModifiedMs > 0L && cand.remoteModifiedMs > 0L &&
                    cand.remoteModifiedMs > cand.localModifiedMs + TIMESTAMP_TOLERANCE_MS ->
                    SyncAction.DRIVE_TO_PHONE
                cand.contentChanged -> SyncAction.DRIVE_TO_PHONE
                else -> SyncAction.PHONE_TO_DRIVE
            }
            list.add(
                UnifiedSyncItem(
                    kind = SyncItemKind.MODIFIED,
                    diffCandidate = cand,
                    action = defaultAction
                )
            )
        }
        for (track in scan.phoneOnlyTracks) {
            list.add(
                UnifiedSyncItem(
                    kind = SyncItemKind.PHONE_ONLY,
                    phoneTrack = track,
                    action = SyncAction.PHONE_TO_DRIVE
                )
            )
        }
        return list
    }

    fun applyPreset(items: List<UnifiedSyncItem>, preset: SyncPreset) {
        for (item in items) {
            val desired = when (preset) {
                SyncPreset.PREFER_CLOUD -> when (item.kind) {
                    SyncItemKind.DRIVE_ONLY -> SyncAction.DRIVE_TO_PHONE
                    SyncItemKind.MODIFIED -> SyncAction.DRIVE_TO_PHONE
                    SyncItemKind.PHONE_ONLY -> SyncAction.SKIP
                }
                SyncPreset.PREFER_DEVICE -> when (item.kind) {
                    SyncItemKind.DRIVE_ONLY -> SyncAction.SKIP
                    SyncItemKind.MODIFIED -> SyncAction.PHONE_TO_DRIVE
                    SyncItemKind.PHONE_ONLY -> SyncAction.PHONE_TO_DRIVE
                }
                SyncPreset.MIRROR_DEVICE -> when (item.kind) {
                    SyncItemKind.DRIVE_ONLY -> SyncAction.TRASH_DRIVE
                    SyncItemKind.MODIFIED -> SyncAction.PHONE_TO_DRIVE
                    SyncItemKind.PHONE_ONLY -> SyncAction.PHONE_TO_DRIVE
                }
                SyncPreset.CLEAR_ALL -> SyncAction.SKIP
            }
            val allowed = item.availableActions()
            item.action = if (desired in allowed) desired else SyncAction.SKIP
        }
    }

    /** 曲ごとに選択された同期方向（クラウド版適用 / 端末版送信 / 削除）を並列一括実行する */
    suspend fun executeSyncPlan(
        context: Context,
        items: List<UnifiedSyncItem>,
        targetFolderId: String?,
        tracker: SyncTransferTracker? = null,
        onProgress: (String) -> Unit
    ): SyncPlanResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val activeItems = items.filter { it.action != SyncAction.SKIP }
        if (activeItems.isEmpty()) {
            return@withContext SyncPlanResult()
        }

        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (gasUrl.isBlank() || gasToken.isBlank()) {
            return@withContext SyncPlanResult(failed = activeItems.size)
        }
        if (DriveSessionCache.peekValid(app, gasUrl, gasToken) == null) {
            onProgress("Google Drive 認証中...")
        }
        runCatching {
            DriveSessionCache.acquire(app, gasUrl, gasToken)
        }.getOrElse {
            return@withContext SyncPlanResult(failed = activeItems.size)
        }

        val downloadedNew = AtomicInteger(0)
        val overwrittenDrive = AtomicInteger(0)
        val renamedDrive = AtomicInteger(0)
        val uploadedDrive = AtomicInteger(0)
        val trashedDrive = AtomicInteger(0)
        val failed = AtomicInteger(0)

        val netDlSem = Semaphore(DOWNLOAD_NET_PARALLELISM)
        val parseSem = Semaphore(METADATA_PARSE_PARALLELISM)
        val uploadSem = Semaphore(DRIVE_UPLOAD_PARALLELISM)
        val metaSem = Semaphore(DRIVE_META_PARALLELISM)

        // 1. Drive 新曲の 6並列ネットワーク + 3並列メタデータ解析パイプライン（途中中断でも増分保存）
        val newDownloads = activeItems.filter {
            it.kind == SyncItemKind.DRIVE_ONLY && it.action == SyncAction.DRIVE_TO_PHONE && it.remoteMeta != null
        }
        if (newDownloads.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = newDownloads.size
            val pendingLock = Any()
            val pendingCommit = ArrayList<MusicTrack>(INCREMENTAL_COMMIT_BATCH)

            fun flushPendingTracks() {
                val batch: List<MusicTrack>
                synchronized(pendingLock) {
                    if (pendingCommit.isEmpty()) {
                        return
                    }
                    batch = ArrayList(pendingCommit)
                    pendingCommit.clear()
                }
                MusicLibraryStore.upsertTracksBatch(app, batch, triggerAutoBackup = false)
                MusicFileHashCache.flushIfDirty(app)
            }

            tracker?.startPhase("Drive の新曲を6並列ダウンロード中", total)
            onProgress("Drive の新曲を並列ダウンロード中 (0/$total)...")
            try {
                coroutineScope {
                    newDownloads.map { item ->
                        async(Dispatchers.IO) {
                            val remote = item.remoteMeta!!
                            val itemKey = item.syncKey()
                            val shortName = remote.name.substringBeforeLast('.').take(32)
                            val taskLabel = "↓ $shortName"
                            val trackId = "drv_${remote.id}"
                            val ext = MusicDrivePolicy.extensionOf(remote.name).ifEmpty { "ogg" }
                            val audioFile = MusicLibraryStore.audioFileFor(app, trackId, ext)

                            // Stage 1: ネットワーク枠だけで高速ストリーム取得＋同時 MD5 計算し、完了即解放
                            val downloadedMd5 = netDlSem.withPermit {
                                tracker?.taskStarted(taskLabel, itemKey)
                                runCatching {
                                    runDriveOp(app, gasUrl, gasToken) { token ->
                                        var receivedBytes = 0L
                                        val (file, md5) = GoogleDriveClient.downloadFileDirectWithMd5(
                                            accessToken = token,
                                            fileId = remote.id,
                                            destFile = audioFile,
                                            computeMd5 = true,
                                            expectedMd5 = remote.md5Checksum.takeIf { it.isNotBlank() },
                                            expectedSizeBytes = remote.sizeBytes.takeIf { it > 0L },
                                            validateBeforeCommit = { isValidAudioFileForSync(it, audioFile.name) },
                                            onBytesRead = { delta ->
                                                tracker?.recordBytes(delta)
                                                receivedBytes += delta
                                                val pct = computeTransferPercent(receivedBytes, remote.sizeBytes)
                                                tracker?.updateItemProgress(itemKey, pct)
                                            }
                                        )
                                        if (file.isFile && file.length() > 0L) md5 else null
                                    }
                                }.getOrNull()
                            }

                            // Stage 2: ネットワークを塞がずに別枠でメタデータ・ジャケット抽出
                            val track = if (downloadedMd5 != null) {
                                tracker?.updateItemProgress(itemKey, APPLY_STAGE_PCT)
                                parseSem.withPermit {
                                    buildDownloadedTrack(
                                        app = app,
                                        trackId = trackId,
                                        remote = remote,
                                        audioFile = audioFile,
                                        md5Hex = downloadedMd5,
                                        folderId = targetFolderId
                                    )
                                }
                            } else {
                                null
                            }

                            if (track != null) {
                                downloadedNew.incrementAndGet()
                                val shouldFlush = synchronized(pendingLock) {
                                    pendingCommit.add(track)
                                    pendingCommit.size >= INCREMENTAL_COMMIT_BATCH
                                }
                                if (shouldFlush) {
                                    flushPendingTracks()
                                }
                            } else {
                                failed.incrementAndGet()
                            }
                            tracker?.taskFinished(taskLabel, itemKey, success = track != null)
                            val n = done.incrementAndGet()
                            onProgress("Drive の新曲を並列ダウンロード中 ($n/$total)...")
                        }
                    }.awaitAll()
                }
            } finally {
                // 途中キャンセル・例外発生時でも、ダウンロード済みの曲は必ずライブラリへ保存する
                withContext(NonCancellable) {
                    flushPendingTracks()
                }
            }
        }

        // 2. クラウド → この端末（既存曲の内容反映 + ジャケットのみ反映 + タイトルのみ反映）
        val localModTargets = activeItems
            .filter { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.DRIVE_TO_PHONE }
            .mapNotNull { it.diffCandidate }
        val localContentUpdates = localModTargets.filter { it.contentChanged }
        val localJacketOnlyUpdates = localModTargets.filter { !it.contentChanged && it.coverChanged && it.remoteJacketFile != null }
        val localNameOnlyUpdates = localModTargets.filter { !it.contentChanged && !it.coverChanged && it.nameChanged }
        var updatedLocal = 0
        if (localContentUpdates.isNotEmpty()) {
            val appliedContent = applySelected(
                context = app,
                selected = localContentUpdates,
                tracker = tracker,
                accessTokenOverride = null,
                stageCleanup = StageCleanupMode.KEEP_FOR_CALLER,
                onProgress = onProgress
            )
            updatedLocal += appliedContent
            val contentFailed = (localContentUpdates.size - appliedContent).coerceAtLeast(0)
            if (contentFailed > 0) {
                failed.addAndGet(contentFailed)
            }
        }
        if (localJacketOnlyUpdates.isNotEmpty()) {
            val (jacketUpdated, jacketFailed) = applyJacketUpdates(
                context = app,
                updates = localJacketOnlyUpdates,
                tracker = tracker,
                onProgress = onProgress
            )
            updatedLocal += jacketUpdated
            if (jacketFailed > 0) {
                failed.addAndGet(jacketFailed)
            }
        }
        if (localNameOnlyUpdates.isNotEmpty()) {
            val total = localNameOnlyUpdates.size
            var done = 0
            val nameBatch = ArrayList<MusicTrack>(total)
            tracker?.startPhase("クラウドの曲名を端末へ反映中", total)
            onProgress("クラウドの曲名を端末へ反映中 (0/$total)...")
            for (cand in localNameOnlyUpdates) {
                val itemKey = modifiedSyncKey(cand.track.id)
                val taskLabel = "↓ ${shortTrackLabel(cand.track.title, cand.remoteMeta.name)}"
                tracker?.taskStarted(taskLabel, itemKey)
                val remoteTitle = cand.remoteMeta.name.substringBeforeLast('.').trim()
                val ok = if (remoteTitle.isNotEmpty()) {
                    nameBatch.add(cand.track.copy(title = remoteTitle, titleEditedLocally = false))
                    updatedLocal++
                    true
                } else {
                    failed.incrementAndGet()
                    false
                }
                tracker?.taskFinished(taskLabel, itemKey, success = ok)
                done++
                onProgress("クラウドの曲名を端末へ反映中 ($done/$total)...")
            }
            if (nameBatch.isNotEmpty()) {
                MusicLibraryStore.upsertTracksBatch(app, nameBatch, triggerAutoBackup = false)
            }
        }

        // 3. 端末 → Drive（リネーム / ゴミ箱 / 単体ジャケット送信）
        val renames = activeItems
            .filter { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.PHONE_TO_DRIVE }
            .mapNotNull { it.diffCandidate }
            .filter { !it.contentChanged && !it.coverChanged && it.nameChanged }
        if (renames.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = renames.size
            tracker?.startPhase("Drive ファイル名を並列リネーム中", total)
            onProgress("Drive ファイル名を並列リネーム中 (0/$total)...")
            coroutineScope {
                renames.map { cand ->
                    async(Dispatchers.IO) {
                        metaSem.withPermit {
                            val itemKey = modifiedSyncKey(cand.track.id)
                            val taskLabel = "✎ ${shortTrackLabel(cand.track.title, cand.remoteMeta.name)}"
                            tracker?.taskStarted(taskLabel, itemKey)
                            tracker?.updateItemProgress(itemKey, META_OP_PROGRESS_PCT)
                            val targetName = expectedDriveFileName(cand.track)
                            val ok = runCatching {
                                runDriveOp(app, gasUrl, gasToken) { token ->
                                    GoogleDriveClient.renameFileDirect(token, cand.remoteMeta.id, targetName)
                                }
                                true
                            }.getOrDefault(false)
                            if (ok) {
                                if (cand.track.titleEditedLocally) {
                                    MusicLibraryStore.upsertTrack(app, cand.track.copy(titleEditedLocally = false))
                                }
                                renamedDrive.incrementAndGet()
                            } else {
                                failed.incrementAndGet()
                            }
                            tracker?.taskFinished(taskLabel, itemKey, success = ok)
                            val n = done.incrementAndGet()
                            if (n % 5 == 0 || n == total) {
                                onProgress("Drive ファイル名を並列リネーム中 ($n/$total)...")
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        val trashes = activeItems
            .filter { it.kind == SyncItemKind.DRIVE_ONLY && it.action == SyncAction.TRASH_DRIVE }
            .mapNotNull { it.remoteMeta }
        if (trashes.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = trashes.size
            tracker?.startPhase("Drive 余剰ファイルをゴミ箱へ移動中", total)
            onProgress("Drive 余剰ファイルを並列でゴミ箱へ移動中 (0/$total)...")
            coroutineScope {
                trashes.map { remote ->
                    async(Dispatchers.IO) {
                        metaSem.withPermit {
                            val itemKey = driveOnlySyncKey(remote.id)
                            val taskLabel = "× ${remote.name.substringBeforeLast('.').take(TASK_LABEL_MAX_CHARS)}"
                            tracker?.taskStarted(taskLabel, itemKey)
                            tracker?.updateItemProgress(itemKey, META_OP_PROGRESS_PCT)
                            val ok = runCatching {
                                runDriveOp(app, gasUrl, gasToken) { token ->
                                    GoogleDriveClient.trashFileDirect(token, remote.id)
                                }
                                true
                            }.getOrDefault(false)
                            if (ok) {
                                trashedDrive.incrementAndGet()
                            } else {
                                failed.incrementAndGet()
                            }
                            tracker?.taskFinished(taskLabel, itemKey, success = ok)
                            val n = done.incrementAndGet()
                            if (n % 5 == 0 || n == total) {
                                onProgress("Drive 余剰ファイルを並列でゴミ箱へ移動中 ($n/$total)...")
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        // 3b. 端末 → Drive（単体ジャケット画像のみの送信・MD5重複排除。音声 .ogg は一切触らない）
        val driveJacketUploads = activeItems
            .filter { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.PHONE_TO_DRIVE }
            .mapNotNull { it.diffCandidate }
            .filter { !it.contentChanged && it.coverChanged }
        val jacketFolderCache = arrayOfNulls<String>(1)
        val jacketMd5Index = HashMap<String, String>()
        val jacketIndexLock = Any()

        suspend fun ensureJacketIndex(): String? {
            synchronized(jacketIndexLock) {
                if (!jacketFolderCache[0].isNullOrBlank()) {
                    return jacketFolderCache[0]
                }
            }
            val parentId = targetFolderId?.takeIf { it.isNotBlank() } ?: return null
            val folderId = runCatching {
                runDriveOp(app, gasUrl, gasToken) { token ->
                    GoogleDriveClient.ensureSubfolderDirect(
                        accessToken = token,
                        parentFolderId = parentId,
                        defaultName = JACKET_FOLDER_DEFAULT_NAME,
                        aliasNames = JACKET_FOLDER_ALIASES
                    )
                }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
            val existing = runCatching {
                runDriveOp(app, gasUrl, gasToken) { token ->
                    GoogleDriveClient.listFolderFileMetaDirect(token, folderId)
                }
            }.getOrDefault(emptyList())
            synchronized(jacketIndexLock) {
                jacketFolderCache[0] = folderId
                for (f in existing) {
                    val md5 = f.md5Checksum.trim().lowercase(Locale.ROOT)
                    if (md5.isNotEmpty() && md5 !in jacketMd5Index) {
                        jacketMd5Index[md5] = f.id
                    }
                }
            }
            return folderId
        }

        suspend fun uploadOrDedupJacket(
            track: MusicTrack,
            itemKey: String?
        ): Pair<String, String>? {
            val artFile = track.artPath?.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
                ?: return null
            val bytes = runCatching { artFile.readBytes() }.getOrNull()?.takeIf { it.isNotEmpty() }
                ?: return null
            val md5 = bytesMd5(bytes).lowercase(Locale.ROOT)
            val jacketFolderId = ensureJacketIndex() ?: return null
            val existingId = synchronized(jacketIndexLock) { jacketMd5Index[md5] }
            if (!existingId.isNullOrBlank()) {
                if (itemKey != null) {
                    tracker?.updateItemProgress(itemKey, APPLY_STAGE_PCT)
                }
                return existingId to md5
            }
            val cleanTitle = track.title.trim().replace(INVALID_FILENAME_CHARS, "_").ifEmpty { track.id }
            val fileName = "$cleanTitle.jpg"
            val totalBytes = bytes.size.toLong()
            val uploadedId = runCatching {
                runDriveOp(app, gasUrl, gasToken) { token ->
                    var sentBytes = 0L
                    GoogleDriveClient.uploadFileDirect(
                        accessToken = token,
                        folderId = jacketFolderId,
                        fileName = fileName,
                        mimeType = MIME_IMAGE_JPEG,
                        bytes = bytes,
                        onBytesWritten = { delta ->
                            tracker?.recordBytes(delta)
                            sentBytes += delta
                            if (itemKey != null) {
                                tracker?.updateItemProgress(
                                    itemKey,
                                    computeTransferPercent(sentBytes, totalBytes)
                                )
                            }
                        }
                    )
                }
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
            synchronized(jacketIndexLock) {
                jacketMd5Index[md5] = uploadedId
            }
            return uploadedId to md5
        }

        if (driveJacketUploads.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = driveJacketUploads.size
            val uploadedLinks = Collections.synchronizedMap(HashMap<String, Pair<String?, String?>>())
            tracker?.startPhase("端末のジャケットを Drive へ送信中", total)
            onProgress("ジャケットを Drive へ送信中 (0/$total)...")
            coroutineScope {
                driveJacketUploads.map { cand ->
                    async(Dispatchers.IO) {
                        uploadSem.withPermit {
                            val itemKey = modifiedSyncKey(cand.track.id)
                            val taskLabel = "↑ ${shortTrackLabel(cand.track.title, cand.remoteMeta.name)}"
                            tracker?.taskStarted(taskLabel, itemKey)
                            val uploaded = uploadOrDedupJacket(cand.track, itemKey)
                            val ok = uploaded != null
                            if (uploaded != null) {
                                uploadedLinks[cand.track.id] = uploaded.first to uploaded.second
                                if (cand.remoteJacketFile != null) {
                                    overwrittenDrive.incrementAndGet()
                                } else {
                                    uploadedDrive.incrementAndGet()
                                }
                            } else {
                                failed.incrementAndGet()
                            }
                            tracker?.taskFinished(taskLabel, itemKey, success = ok)
                            val n = done.incrementAndGet()
                            onProgress("ジャケットを Drive へ送信中 ($n/$total)...")
                        }
                    }
                }.awaitAll()
            }
            if (uploadedLinks.isNotEmpty()) {
                MusicLibraryStore.updateTrackArtLinks(app, uploadedLinks, triggerAutoBackup = false)
            }
        }

        // 4. 端末 → Drive（内容差分の上書き）
        val overwrites = activeItems
            .filter { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.PHONE_TO_DRIVE }
            .mapNotNull { it.diffCandidate }
            .filter { it.contentChanged }
        if (overwrites.isNotEmpty()) {
            val done = AtomicInteger(0)
            val total = overwrites.size
            tracker?.startPhase("端末の変更を Drive へ6並列上書き中", total)
            onProgress("内容差分を並列上書き中 (0/$total)...")
            coroutineScope {
                overwrites.map { cand ->
                    async(Dispatchers.IO) {
                        uploadSem.withPermit {
                            val itemKey = modifiedSyncKey(cand.track.id)
                            val taskLabel = "↑ ${shortTrackLabel(cand.track.title, cand.remoteMeta.name)}"
                            tracker?.taskStarted(taskLabel, itemKey)
                            val ok = overwriteTrackDirect(app, gasUrl, gasToken, cand, tracker, itemKey)
                            if (ok) {
                                if (cand.track.titleEditedLocally) {
                                    MusicLibraryStore.upsertTrack(app, cand.track.copy(titleEditedLocally = false))
                                }
                                overwrittenDrive.incrementAndGet()
                            } else {
                                failed.incrementAndGet()
                            }
                            tracker?.taskFinished(taskLabel, itemKey, success = ok)
                            val n = done.incrementAndGet()
                            onProgress("内容差分を並列上書き中 ($n/$total)...")
                        }
                    }
                }.awaitAll()
            }
        }

        // 5. 端末 → Drive（端末のみ曲の 64KB ストリーミング新規アップロード＋単体ジャケット同時送信）
        val uploads = activeItems
            .filter { it.kind == SyncItemKind.PHONE_ONLY && it.action == SyncAction.PHONE_TO_DRIVE }
            .mapNotNull { it.phoneTrack }
        if (uploads.isNotEmpty()) {
            if (targetFolderId.isNullOrBlank()) {
                tracker?.startPhase("端末のみの曲をアップロードできませんでした", uploads.size)
                for (track in uploads) {
                    val itemKey = phoneOnlySyncKey(track.id)
                    val taskLabel = "↑ ${track.title.take(TASK_LABEL_MAX_CHARS)}"
                    tracker?.taskStarted(taskLabel, itemKey)
                    tracker?.taskFinished(taskLabel, itemKey, success = false)
                    failed.incrementAndGet()
                }
            } else {
                val done = AtomicInteger(0)
                val total = uploads.size
                val newArtLinks = Collections.synchronizedMap(HashMap<String, Pair<String?, String?>>())
                tracker?.startPhase("端末のみの曲を Drive へ6並列アップロード中", total)
                onProgress("端末のみの曲を並列アップロード中 (0/$total)...")
                coroutineScope {
                    uploads.map { track ->
                        async(Dispatchers.IO) {
                            uploadSem.withPermit {
                                val itemKey = phoneOnlySyncKey(track.id)
                                val taskLabel = "↑ ${track.title.take(TASK_LABEL_MAX_CHARS)}"
                                tracker?.taskStarted(taskLabel, itemKey)
                                val localFile = File(track.localPath)
                                val ok = if (localFile.isFile && isValidAudioFileForSync(localFile)) {
                                    val fileName = expectedDriveFileName(track)
                                    val ext = MusicDrivePolicy.extensionOf(localFile.name).ifEmpty { "ogg" }
                                    val totalBytes = localFile.length()
                                    val newId = runCatching {
                                        runDriveOp(app, gasUrl, gasToken) { token ->
                                            var sentBytes = 0L
                                            GoogleDriveClient.uploadFileDirect(
                                                accessToken = token,
                                                folderId = targetFolderId,
                                                fileName = fileName,
                                                mimeType = mimeTypeForExt(ext),
                                                file = localFile,
                                                onBytesWritten = { delta ->
                                                    tracker?.recordBytes(delta)
                                                    sentBytes += delta
                                                    tracker?.updateItemProgress(
                                                        itemKey,
                                                        computeTransferPercent(sentBytes, totalBytes)
                                                    )
                                                }
                                            )
                                        }
                                    }.getOrNull()
                                    if (!newId.isNullOrBlank()) {
                                        tracker?.updateItemProgress(itemKey, APPLY_STAGE_PCT)
                                        MusicLibraryStore.updateTrackDriveId(app, track.id, newId)
                                        if (!track.artPath.isNullOrBlank() && track.artDriveFileId.isNullOrBlank()) {
                                            val artUploaded = uploadOrDedupJacket(track, itemKey = null)
                                            if (artUploaded != null) {
                                                newArtLinks[track.id] = artUploaded.first to artUploaded.second
                                            }
                                        }
                                        uploadedDrive.incrementAndGet()
                                        true
                                    } else {
                                        failed.incrementAndGet()
                                        false
                                    }
                                } else {
                                    failed.incrementAndGet()
                                    false
                                }
                                tracker?.taskFinished(taskLabel, itemKey, success = ok)
                                val n = done.incrementAndGet()
                                onProgress("端末のみの曲を並列アップロード中 ($n/$total)...")
                            }
                        }
                    }.awaitAll()
                }
                if (newArtLinks.isNotEmpty()) {
                    MusicLibraryStore.updateTrackArtLinks(app, newArtLinks, triggerAutoBackup = false)
                }
            }
        }

        if (downloadedNew.get() > 0 || updatedLocal > 0) {
            MusicPlayerController.syncLibrary(MusicLibraryStore.snapshot.value.tracks)
        }
        clearStageInternal(app, StagePurgeScope.NON_LATEST_ONLY)
        SyncPlanResult(
            downloadedNew = downloadedNew.get(),
            updatedLocal = updatedLocal,
            overwrittenDrive = overwrittenDrive.get(),
            renamedDrive = renamedDrive.get(),
            uploadedDrive = uploadedDrive.get(),
            trashedDrive = trashedDrive.get(),
            failed = failed.get()
        )
    }

    /** クラウドの単体ジャケット更新を並列取得＋バッチコミットで端末へ反映する */
    internal suspend fun applyJacketUpdates(
        context: Context,
        updates: List<TrackDiffCandidate>,
        tracker: SyncTransferTracker? = null,
        onProgress: ((String) -> Unit)? = null,
        jacketDownloader: (suspend (DriveFileMeta, File, (Long) -> Unit) -> Boolean)? = null
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (updates.isEmpty()) {
            return@withContext 0 to 0
        }
        val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(app)
        val workStageDir = createSessionStageDir(app, "jacket_apply")
        retainStageDir(workStageDir)

        val netDlSem = Semaphore(DOWNLOAD_NET_PARALLELISM)
        val parseSem = Semaphore(METADATA_PARSE_PARALLELISM)
        val total = updates.size
        val done = AtomicInteger(0)
        val updated = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val pendingLock = Any()
        val pendingCommit = ArrayList<MusicTrack>(INCREMENTAL_COMMIT_BATCH)

        fun flushPending() {
            val batch: List<MusicTrack>
            synchronized(pendingLock) {
                if (pendingCommit.isEmpty()) {
                    return
                }
                batch = ArrayList(pendingCommit)
                pendingCommit.clear()
            }
            MusicLibraryStore.upsertTracksBatch(app, batch, triggerAutoBackup = false)
        }

        val effectiveDownloader: suspend (DriveFileMeta, File, (Long) -> Unit) -> Boolean =
            jacketDownloader ?: { meta, destFile, onBytesRead ->
                runDriveOp(app, gasUrl, gasToken) { token ->
                    GoogleDriveClient.downloadFileDirect(
                        accessToken = token,
                        fileId = meta.id,
                        destFile = destFile,
                        onBytesRead = onBytesRead
                    )
                }
                destFile.isFile && destFile.length() > 0L
            }

        tracker?.startPhase("クラウドのジャケットを端末へ並列反映中", total)
        onProgress?.invoke("クラウドのジャケットを反映中 (0/$total)...")
        try {
            coroutineScope {
                updates.map { cand ->
                    async(Dispatchers.IO) {
                        val itemKey = modifiedSyncKey(cand.track.id)
                        val taskLabel = "↓ ${shortTrackLabel(cand.track.title, cand.remoteMeta.name)}"
                        val jacketMeta = cand.remoteJacketFile
                        var savedTrack: MusicTrack? = null
                        if (jacketMeta != null) {
                            val preStagedBytes = cand.stagedArtFile?.takeIf { it.isFile }?.let {
                                runCatching { it.readBytes() }.getOrNull()
                            }
                            val bytes = if (preStagedBytes != null && preStagedBytes.isNotEmpty()) {
                                tracker?.taskStarted(taskLabel, itemKey)
                                tracker?.updateItemProgress(itemKey, PRESTAGED_READY_PCT)
                                preStagedBytes
                            } else {
                                netDlSem.withPermit {
                                    tracker?.taskStarted(taskLabel, itemKey)
                                    val tmpFile = File(workStageDir, "${cand.track.id}_apply_jacket.img")
                                    var receivedBytes = 0L
                                    val ok = runCatching {
                                        effectiveDownloader(jacketMeta, tmpFile) { delta ->
                                            tracker?.recordBytes(delta)
                                            receivedBytes += delta
                                            tracker?.updateItemProgress(
                                                itemKey,
                                                computeTransferPercent(receivedBytes, jacketMeta.sizeBytes)
                                            )
                                        }
                                    }.getOrDefault(false)
                                    if (ok) {
                                        runCatching { tmpFile.readBytes() }.getOrNull()
                                    } else {
                                        null
                                    }
                                }
                            }
                            if (bytes != null && bytes.isNotEmpty()) {
                                tracker?.updateItemProgress(itemKey, APPLY_STAGE_PCT)
                                savedTrack = parseSem.withPermit {
                                    val artKey = "${cand.track.id}_${System.currentTimeMillis()}_${stageSeq.incrementAndGet()}"
                                    val artDest = MusicLibraryStore.artFileFor(app, artKey)
                                    val thumbDest = MusicLibraryStore.thumbFileFor(app, artKey)
                                    val (savedArt, savedThumb) = MusicMetadataReader.saveArtFromBytes(
                                        bytes = bytes,
                                        artDestFile = artDest,
                                        thumbDestFile = thumbDest
                                    )
                                    if (savedArt != null) {
                                        deleteOldFile(cand.track.artPath, savedArt)
                                        deleteOldFile(cand.track.thumbPath, savedThumb)
                                        val resolvedMd5 = jacketMeta.md5Checksum.ifBlank { bytesMd5(bytes) }
                                        cand.track.copy(
                                            artPath = savedArt,
                                            thumbPath = savedThumb,
                                            artDriveFileId = jacketMeta.id,
                                            artMd5 = resolvedMd5
                                        )
                                    } else {
                                        null
                                    }
                                }
                            }
                        } else {
                            tracker?.taskStarted(taskLabel, itemKey)
                        }

                        if (savedTrack != null) {
                            updated.incrementAndGet()
                            val shouldFlush = synchronized(pendingLock) {
                                pendingCommit.add(savedTrack)
                                pendingCommit.size >= INCREMENTAL_COMMIT_BATCH
                            }
                            if (shouldFlush) {
                                flushPending()
                            }
                        } else {
                            failed.incrementAndGet()
                        }
                        tracker?.taskFinished(taskLabel, itemKey, success = savedTrack != null)
                        val n = done.incrementAndGet()
                        onProgress?.invoke("クラウドのジャケットを反映中 ($n/$total)...")
                    }
                }.awaitAll()
            }
        } finally {
            withContext(NonCancellable) {
                flushPending()
                releaseAndDeleteStageDirs(setOf(workStageDir))
            }
        }
        updated.get() to failed.get()
    }

    private suspend fun buildDownloadedTrack(
        app: Context,
        trackId: String,
        remote: DriveFileMeta,
        audioFile: File,
        md5Hex: String,
        folderId: String?
    ): MusicTrack? = runCatching {
        MusicFileHashCache.recordKnownHashDeferred(app, audioFile, md5Hex)
        val artFile = MusicLibraryStore.artFileFor(app, trackId)
        val thumbFile = MusicLibraryStore.thumbFileFor(app, trackId)
        val fallbackTitle = remote.name.substringBeforeLast('.').ifBlank { remote.name }
        val meta = MusicMetadataReader.extract(
            audioFile = audioFile,
            artDestFile = artFile,
            thumbDestFile = thumbFile,
            fallbackTitle = fallbackTitle,
            fallbackArtist = "Unknown Artist",
            fallbackAlbum = ""
        )
        val fileTitle = remote.name.substringBeforeLast('.').trim().ifEmpty { meta.title }
        val leadingSilenceMs = MusicLeadingSilenceAnalyzer.analyzeFile(audioFile, meta.durationMs)
        MusicTrack(
            id = trackId,
            driveFileId = remote.id,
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
            tags = emptyList(),
            loopEnabled = false,
            loopStartMs = 0L,
            loopEndMs = 0L,
            leadingSilenceMs = leadingSilenceMs
        )
    }.getOrNull()

    private fun mimeTypeForExt(ext: String): String = when (ext.lowercase(Locale.ROOT)) {
        "ogg" -> "audio/ogg"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        else -> "application/octet-stream"
    }

    /** 実行中同期が参照しているステージング領域を保護しつつ、不要な一時ファイルのみ掃除する */
    fun clearStage(context: Context) {
        MusicSyncStageManager.clear(context.applicationContext, StagePurgeScope.ALL_UNPROTECTED)
    }

    internal fun clearStageInternal(context: Context, scope: StagePurgeScope) {
        MusicSyncStageManager.clear(context.applicationContext, scope)
    }

    internal fun createSessionStageDir(app: Context, prefix: String): File =
        MusicSyncStageManager.createDir(app, prefix)

    internal fun retainStageDir(dir: File) = MusicSyncStageManager.retain(dir)

    internal fun releaseStageDir(dir: File) = MusicSyncStageManager.release(dir)

    internal fun releaseAndDeleteStageDirs(dirs: Set<File>) = MusicSyncStageManager.releaseAndDelete(dirs)

    private fun deleteOldFile(oldPath: String?, newPath: String?) {
        if (!oldPath.isNullOrBlank() && oldPath != newPath) {
            runCatching { File(oldPath).delete() }
        }
    }

    private fun buildJacketDiffReason(
        kind: JacketDiffKind,
        localW: Int,
        localH: Int,
        remoteW: Int,
        remoteH: Int,
        remoteName: String
    ): String {
        val localLabel = formatArtSize(localW, localH)
        val remoteLabel = if (remoteW > 0 && remoteH > 0) "${remoteW}×${remoteH}" else "画像あり"
        return when {
            kind == JacketDiffKind.BOTH_DIFFER ->
                "ジャケット変更 (端末 $localLabel ↔ クラウド $remoteLabel · $remoteName)"
            localW > 0 ->
                "ジャケット更新 (端末 $localLabel → クラウド $remoteLabel · $remoteName)"
            else ->
                "ジャケット追加 (端末 なし ↔ クラウド $remoteLabel · $remoteName)"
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

    private fun formatDurationLabel(ms: Long): String {
        val totalSec = ms.coerceAtLeast(0L) / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%d:%02d", min, sec)
    }

    private data class JacketEntry(
        val meta: DriveFileMeta,
        val priority: Int
    )

    private class JacketIndex(
        val exact: Map<String, JacketEntry>,
        val normalized: Map<String, JacketEntry>
    )

    private val JACKET_NORM_STRIP = Regex("""[\s_\-・　\\/:*?"<>|]+""")
    private val JACKET_IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")

    private fun buildJacketIndex(files: List<DriveFileMeta>): JacketIndex {
        val exact = HashMap<String, JacketEntry>()
        val normalized = HashMap<String, JacketEntry>()
        for (f in files) {
            val ext = MusicDrivePolicy.extensionOf(f.name)
            if (ext !in JACKET_IMAGE_EXTS) {
                continue
            }
            val stem = f.name.substringBeforeLast('.').trim()
            if (stem.isEmpty()) {
                continue
            }
            val (base, priority) = when {
                stem.endsWith("_4") && stem.length > 2 -> stem.dropLast(2).trim() to 3
                stem.endsWith("_0") && stem.length > 2 -> stem.dropLast(2).trim() to 1
                else -> stem to 2
            }
            if (base.isEmpty()) {
                continue
            }
            val entry = JacketEntry(f, priority)
            val exactKey = base.lowercase(Locale.ROOT)
            val prevExact = exact[exactKey]
            if (prevExact == null || entry.priority > prevExact.priority) {
                exact[exactKey] = entry
            }
            val normKey = normalizeJacketKey(base)
            if (normKey.isNotEmpty()) {
                val prevNorm = normalized[normKey]
                if (prevNorm == null || entry.priority > prevNorm.priority) {
                    normalized[normKey] = entry
                }
            }
        }
        return JacketIndex(exact, normalized)
    }

    private fun findBestJacketMatch(
        track: MusicTrack,
        remoteAudio: DriveFileMeta?,
        index: JacketIndex
    ): DriveFileMeta? {
        val rawKeys = ArrayList<String>(5)
        rawKeys.add(track.title)
        remoteAudio?.name?.substringBeforeLast('.')?.trim()?.let {
            if (it.isNotEmpty()) rawKeys.add(it)
        }
        val localStem = File(track.localPath).nameWithoutExtension.trim()
        if (localStem.isNotEmpty()) {
            rawKeys.add(localStem)
        }
        val artist = track.artist.trim()
        if (artist.isNotEmpty() && !artist.equals("Unknown Artist", ignoreCase = true)) {
            rawKeys.add("${artist}_${track.title}")
            rawKeys.add("$artist - ${track.title}")
        }
        for (k in rawKeys) {
            val clean = k.trim()
            if (clean.isEmpty()) continue
            index.exact[clean.lowercase(Locale.ROOT)]?.let { return it.meta }
        }
        for (k in rawKeys) {
            val norm = normalizeJacketKey(k)
            if (norm.isEmpty()) continue
            index.normalized[norm]?.let { return it.meta }
        }
        return null
    }

    private fun normalizeJacketKey(raw: String): String {
        val sanitized = INVALID_FILENAME_CHARS.replace(raw.trim(), "_")
        return JACKET_NORM_STRIP.replace(sanitized.lowercase(Locale.ROOT), "")
    }

    private fun formatShortDate(epochMs: Long): String {
        val fmt = java.text.SimpleDateFormat("MM/dd HH:mm", Locale.US)
        return fmt.format(java.util.Date(epochMs))
    }
}
