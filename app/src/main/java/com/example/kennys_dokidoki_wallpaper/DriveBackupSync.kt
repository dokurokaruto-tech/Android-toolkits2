package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class DriveAutoBackupMode {
    DISABLED,
    ENABLED
}

enum class BackupTriggerMode {
    MANUAL_FORCE,
    AUTO_IF_CHANGED
}

data class VaultMediaRecord(
    val category: VaultMediaCategory,
    val cloudFileName: String,
    val driveFileId: String
)

data class VaultStatusSummary(
    val configured: Boolean,
    val autoEnabled: Boolean,
    val backgroundSyncRunning: Boolean,
    val lastSyncedAtMs: Long,
    val totalImages: Int,
    val syncedImages: Int,
    val totalThumbs: Int,
    val syncedThumbs: Int,
    val totalDiaryEntries: Int,
    val totalDiaryPhotos: Int,
    val syncedDiaryPhotos: Int,
    val missingImages: Int = 0,
    val missingThumbs: Int = 0
)

data class VaultFullBackupReport(
    val snapshotFileName: String,
    val uploadedImages: Int,
    val uploadedThumbs: Int,
    val uploadedDiaryPhotos: Int,
    val skippedAlreadyInCloud: Int,
    val failedMediaCount: Int
)

data class VaultFullRestoreReport(
    val metadataRestored: Boolean,
    val downloadedImages: Int,
    val downloadedThumbs: Int,
    val downloadedDiaryPhotos: Int,
    val failedMediaCount: Int
)

enum class DiaryPullStatus {
    UPDATED,
    UP_TO_DATE,
    SKIPPED_UNCONFIGURED,
    FAILED
}

data class DiaryPullResult(
    val status: DiaryPullStatus,
    val entryCount: Int = 0,
    val remoteModifiedMs: Long = 0L
)

/**
 * マイドライブ / My digital record / user data へ
 * 全ユーザーデータ（ジャンル別JSON + 統合スナップショット + イラスト/サムネ/日記写真の実ファイル）を
 * Google Drive API v3 並列ダイレクトアップロード（6並列・生バイナリ）で高速同期する Vault エンジン。
 */
internal object DriveBackupSync {

    private const val TAG = "DriveBackupSync"
    private const val PREFS_NAME = "drive_backup_sync_prefs"
    private const val KEY_AUTO_ENABLED = "auto_backup_enabled"
    private const val KEY_LAST_SYNC_MS = "last_sync_at_ms"
    private const val KEY_LAST_HASH = "last_uploaded_sha256"
    private const val KEY_LAST_PULLED_DIARY_MS = "last_pulled_diary_remote_ms"
    private const val MANIFEST_FILE = "drive_vault_manifest.json"
    private const val DIARY_IMG_PREFIX = "diary_img:"
    private const val RESTORED_IMAGES_DIR = "vault_restored/images"
    private const val RESTORED_THUMBS_DIR = "vault_restored/thumbnails"
    private const val AUTO_SYNC_MIN_INTERVAL_MS = 20_000L
    private const val REALTIME_DEBOUNCE_MS = 3_000L
    private const val MAX_PARALLEL_UPLOADS = 6
    private const val MANIFEST_FLUSH_EVERY = 20
    private const val MAX_MEDIA_UPLOAD_BYTES = 24 * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val manifestLock = Any()

    @Volatile
    private var lastAttemptMs = 0L

    @Volatile
    private var realtimeJob: Job? = null

    @Volatile
    private var mediaWorkerJob: Job? = null

    @Volatile
    private var startupPromptShown = false

    fun consumeStartupPromptTicket(): Boolean {
        if (startupPromptShown) {
            return false
        }
        startupPromptShown = true
        return true
    }

    fun isAutoBackupEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTO_ENABLED, false)
    }

    fun setAutoBackupMode(context: Context, mode: DriveAutoBackupMode) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_AUTO_ENABLED, mode == DriveAutoBackupMode.ENABLED).apply()
        if (mode == DriveAutoBackupMode.ENABLED) {
            ensureBackgroundMediaWorker(app)
        } else {
            mediaWorkerJob?.cancel()
            mediaWorkerJob = null
        }
    }

    fun lastSyncedAtMs(context: Context): Long {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_LAST_SYNC_MS, 0L)
    }

    fun pendingUploadCount(summary: VaultStatusSummary): Int {
        val pendingImages = (summary.totalImages - summary.syncedImages).coerceAtLeast(0)
        val pendingThumbs = (summary.totalThumbs - summary.syncedThumbs).coerceAtLeast(0)
        val pendingDiary = (summary.totalDiaryPhotos - summary.syncedDiaryPhotos).coerceAtLeast(0)
        return pendingImages + pendingThumbs + pendingDiary
    }

    fun startBackgroundMediaSyncNow(context: Context) {
        val app = context.applicationContext
        if (!isAutoBackupEnabled(app)) {
            setAutoBackupMode(app, DriveAutoBackupMode.ENABLED)
        }
        ensureBackgroundMediaWorker(app)
    }

    fun getStatusSummary(context: Context): VaultStatusSummary {
        val app = context.applicationContext
        if (!DataManager.isLoaded) {
            DataManager.loadData(app)
        }
        if (PromptCardManager.promptCards.isEmpty()) {
            PromptCardManager.loadCards(app)
        }
        if (PresetManager.presets.isEmpty()) {
            PresetManager.loadPresets(app)
        }
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        val manifest = loadManifest(app)

        val imageUris = DataManager.allImages.map { it.uri.toString() }.distinct()
        val thumbUris = collectThumbUris()
        val diaryDates = DiaryStore.savedDates(app)
        val diaryPhotoNames = collectDiaryPhotoNames(app, diaryDates)

        val imageCounts = VaultPendingPolicy.classifyMediaUris(
            uris = imageUris,
            syncedKeys = manifest.keys,
            isReadableLocal = { canOpenUri(app, Uri.parse(it)) }
        )
        val thumbCounts = VaultPendingPolicy.classifyMediaUris(
            uris = thumbUris,
            syncedKeys = manifest.keys,
            isReadableLocal = { canOpenUri(app, Uri.parse(it)) }
        )
        val existingDiaryPhotos = diaryPhotoNames.filter {
            manifest.containsKey("$DIARY_IMG_PREFIX$it") || DiaryStore.hasImage(app, it)
        }
        val syncedDiaryPhotos = existingDiaryPhotos.count { manifest.containsKey("$DIARY_IMG_PREFIX$it") }

        return VaultStatusSummary(
            configured = url.isNotBlank() && token.isNotBlank(),
            autoEnabled = isAutoBackupEnabled(app),
            backgroundSyncRunning = mediaWorkerJob?.isActive == true,
            lastSyncedAtMs = lastSyncedAtMs(app),
            totalImages = imageCounts.uploadableTotal,
            syncedImages = imageCounts.syncedCount,
            totalThumbs = thumbCounts.uploadableTotal,
            syncedThumbs = thumbCounts.syncedCount,
            totalDiaryEntries = diaryDates.size,
            totalDiaryPhotos = existingDiaryPhotos.size,
            syncedDiaryPhotos = syncedDiaryPhotos,
            missingImages = imageCounts.missingOrUnreadableCount,
            missingThumbs = thumbCounts.missingOrUnreadableCount
        )
    }

    fun exportManifestJson(context: Context): JSONObject {
        val map = loadManifest(context.applicationContext)
        val root = JSONObject()
        for ((key, rec) in map) {
            root.put(
                key,
                JSONObject().apply {
                    put("category", rec.category.wireName)
                    put("fileName", rec.cloudFileName)
                    put("fileId", rec.driveFileId)
                }
            )
        }
        return root
    }

    fun importManifestJson(context: Context, obj: JSONObject) {
        val merged = loadManifest(context.applicationContext).toMutableMap()
        obj.keys().forEach { key ->
            val item = obj.optJSONObject(key) ?: return@forEach
            val fileName = item.optString("fileName")
            if (fileName.isBlank()) {
                return@forEach
            }
            val cat = parseCategory(item.optString("category"))
            merged[key] = VaultMediaRecord(cat, fileName, item.optString("fileId"))
        }
        saveManifest(context.applicationContext, merged)
    }

    fun enableAndSyncAfterConfig(context: Context) {
        val app = context.applicationContext
        DriveSessionCache.invalidate(app)
        setAutoBackupMode(app, DriveAutoBackupMode.ENABLED)
        scope.launch {
            runCatching { uploadSnapshot(app, BackupTriggerMode.MANUAL_FORCE) }
                .onFailure { Log.w(TAG, "Initial Drive backup failed: ${it.message}") }
            ensureBackgroundMediaWorker(app)
        }
    }

    fun scheduleRealtimeSync(context: Context) {
        val app = context.applicationContext
        if (!isAutoBackupEnabled(app)) {
            return
        }
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return
        }
        realtimeJob?.cancel()
        realtimeJob = scope.launch {
            delay(REALTIME_DEBOUNCE_MS)
            runCatching {
                syncMutex.withLock {
                    syncDiaryPhotosUnlocked(app, url, token)
                    uploadSnapshotUnlocked(app, BackupTriggerMode.AUTO_IF_CHANGED)
                }
            }.onFailure { Log.w(TAG, "Realtime diary sync failed: ${it.message}") }
            ensureBackgroundMediaWorker(app)
        }
    }

    suspend fun backupNow(context: Context): String =
        uploadSnapshot(context.applicationContext, BackupTriggerMode.MANUAL_FORCE)

    /**
     * 全ユーザーデータ（ジャンル別JSON＋統合スナップショット）と、
     * 未同期の日記写真・サムネイル・イラスト本体すべてを並列ダイレクトアップロードで保存する。
     */
    suspend fun fullVaultBackupNow(
        context: Context,
        onProgress: (String) -> Unit = {}
    ): VaultFullBackupReport = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val app = context.applicationContext
            val (url, token) = requireConfig(app)
            val manifest = ConcurrentHashMap(loadManifest(app))

            if (DriveSessionCache.peekValid(app, url, token) == null) {
                onProgress("Google Drive 高速ダイレクト接続を準備中...")
            }
            val directSession = acquireDirectSession(app, url, token)
            val modeTag = if (directSession != null) "高速6並列" else "互換モード"

            onProgress("クラウドの既存メディア一覧を確認中 ($modeTag)...")
            val remoteDiary = ConcurrentHashMap(listRemoteMedia(url, token, directSession, VaultMediaCategory.DIARY))
            val remoteThumbs = ConcurrentHashMap(listRemoteMedia(url, token, directSession, VaultMediaCategory.THUMBNAILS))
            val remoteImages = ConcurrentHashMap(listRemoteMedia(url, token, directSession, VaultMediaCategory.IMAGES))

            val pendingDiary = collectDiaryPhotoNames(app, DiaryStore.savedDates(app))
                .filter { !manifest.containsKey("$DIARY_IMG_PREFIX$it") && DiaryStore.hasImage(app, it) }
            val pendingThumbs = collectThumbUris()
                .filter { !manifest.containsKey(it) && canOpenUri(app, Uri.parse(it)) }
            val pendingImages = DataManager.allImages.map { it.uri.toString() }.distinct()
                .filter { !manifest.containsKey(it) && canOpenUri(app, Uri.parse(it)) }

            val alreadyInManifest = (
                collectDiaryPhotoNames(app, DiaryStore.savedDates(app)).size - pendingDiary.size +
                    collectThumbUris().size - pendingThumbs.size +
                    DataManager.allImages.map { it.uri.toString() }.distinct().size - pendingImages.size
                ).coerceAtLeast(0)

            val diaryResult = uploadParallelBatch(
                items = pendingDiary,
                label = "日記写真 ($modeTag)",
                manifest = manifest,
                app = app,
                onProgress = onProgress
            ) { name ->
                syncDiaryPhotoFile(app, url, token, name, remoteDiary, manifest)
            }

            val thumbResult = uploadParallelBatch(
                items = pendingThumbs,
                label = "サムネイル ($modeTag)",
                manifest = manifest,
                app = app,
                onProgress = onProgress
            ) { uriStr ->
                syncSingleMedia(app, url, token, Uri.parse(uriStr), VaultMediaCategory.THUMBNAILS, remoteThumbs, manifest)
            }

            val imageResult = uploadParallelBatch(
                items = pendingImages,
                label = "イラスト本体 ($modeTag)",
                manifest = manifest,
                app = app,
                onProgress = onProgress
            ) { uriStr ->
                syncSingleMedia(app, url, token, Uri.parse(uriStr), VaultMediaCategory.IMAGES, remoteImages, manifest)
            }

            saveManifest(app, manifest)
            onProgress("全ジャンル別 JSON・スナップショットを保存中...")
            val snapName = uploadSnapshotUnlocked(app, BackupTriggerMode.MANUAL_FORCE)

            VaultFullBackupReport(
                snapshotFileName = snapName,
                uploadedImages = imageResult.uploaded,
                uploadedThumbs = thumbResult.uploaded,
                uploadedDiaryPhotos = diaryResult.uploaded,
                skippedAlreadyInCloud = alreadyInManifest + diaryResult.deduped + thumbResult.deduped + imageResult.deduped,
                failedMediaCount = diaryResult.failed + thumbResult.failed + imageResult.failed
            )
        }
    }

    suspend fun fullVaultRestore(
        context: Context,
        onProgress: (String) -> Unit = {}
    ): VaultFullRestoreReport = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val app = context.applicationContext
            val (url, token) = requireConfig(app)

            onProgress("Google Drive から最新スナップショットを取得中...")
            val json = GoogleDriveClient.downloadBackupJson(url, token)
            val ok = BackupManager.importBackup(app, ByteArrayInputStream(json.toByteArray(Charsets.UTF_8)))
            if (!ok) {
                return@withLock VaultFullRestoreReport(false, 0, 0, 0, 0)
            }

            TagManager.loadTags(app, forceReload = true)
            DataManager.loadData(app, forceReload = true)
            PromptCardManager.loadCards(app)
            PresetManager.loadPresets(app)
            BackupManager.initializeLastKnownCounts(app)
            markSynced(app, sha256OfPayload(json))

            val manifest = loadManifest(app)
            var downloadedImages = 0
            var downloadedThumbs = 0
            var downloadedDiary = 0
            var failed = 0
            var imagesChanged = false
            var cardsChanged = false
            var presetsChanged = false

            val diaryPhotos = collectDiaryPhotoNames(app, DiaryStore.savedDates(app))
            for ((idx, fileName) in diaryPhotos.withIndex()) {
                if (DiaryStore.hasImage(app, fileName)) {
                    continue
                }
                val rec = manifest["$DIARY_IMG_PREFIX$fileName"] ?: continue
                onProgress("日記写真をクラウドから復元中 (${idx + 1} / ${diaryPhotos.size})...")
                val dest = DiaryStore.imageFile(app, fileName)
                if (downloadToExactFile(app, url, token, rec, dest)) {
                    downloadedDiary++
                } else {
                    failed++
                }
            }

            val brokenImages = DataManager.allImages.filter { !canOpenUri(app, it.uri) }
            for ((idx, entry) in brokenImages.withIndex()) {
                val rec = manifest[entry.uri.toString()] ?: continue
                onProgress("欠損イラストをクラウドから復元中 (${idx + 1} / ${brokenImages.size})...")
                val localUri = restoreMediaFile(app, url, token, rec, RESTORED_IMAGES_DIR)
                if (localUri != null) {
                    entry.uri = localUri
                    entry.croppedUri = null
                    downloadedImages++
                    imagesChanged = true
                } else {
                    failed++
                }
            }

            for (card in PromptCardManager.promptCards) {
                val cur = card.thumbnailUri ?: continue
                if (canOpenUri(app, cur)) {
                    continue
                }
                val rec = manifest[cur.toString()] ?: continue
                onProgress("カードサムネイルを復元中: ${card.label}...")
                val localUri = restoreMediaFile(app, url, token, rec, RESTORED_THUMBS_DIR)
                if (localUri != null) {
                    card.thumbnailUri = localUri
                    downloadedThumbs++
                    cardsChanged = true
                } else {
                    failed++
                }
            }

            for (preset in PresetManager.presets) {
                val cur = preset.thumbnailUri ?: continue
                if (canOpenUri(app, cur)) {
                    continue
                }
                val rec = manifest[cur.toString()] ?: continue
                onProgress("プリセットサムネイルを復元中: ${preset.name}...")
                val localUri = restoreMediaFile(app, url, token, rec, RESTORED_THUMBS_DIR)
                if (localUri != null) {
                    preset.thumbnailUri = localUri
                    downloadedThumbs++
                    presetsChanged = true
                } else {
                    failed++
                }
            }

            if (imagesChanged) {
                DataManager.saveData(app, createBackup = false)
            }
            if (cardsChanged) {
                PromptCardManager.saveCards(app)
            }
            if (presetsChanged) {
                PresetManager.savePresets(app)
            }
            TagManager.resurrectHiddenTags(app)

            VaultFullRestoreReport(
                metadataRestored = true,
                downloadedImages = downloadedImages,
                downloadedThumbs = downloadedThumbs,
                downloadedDiaryPhotos = downloadedDiary,
                failedMediaCount = failed
            )
        }
    }

    suspend fun restoreLatest(context: Context): Boolean =
        fullVaultRestore(context).metadataRestored

    /**
     * Google Drive の diary/diary_latest.json が端末の日記より新しい場合、
     * 端末の日記データを最新版へ自動更新する。
     */
    suspend fun pullNewerDiaryIfNeeded(context: Context): DiaryPullResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return@withContext DiaryPullResult(DiaryPullStatus.SKIPPED_UNCONFIGURED)
        }
        syncMutex.withLock {
            pullNewerDiaryUnlocked(app, url, token)
        }
    }

    private suspend fun pullNewerDiaryUnlocked(
        app: Context,
        url: String,
        token: String
    ): DiaryPullResult {
        return try {
            val direct = acquireDirectSession(app, url, token)
                ?: return DiaryPullResult(DiaryPullStatus.FAILED)
            val diaryMediaFolderId = direct.folderIds[VaultMediaCategory.DIARY]
                ?: return DiaryPullResult(DiaryPullStatus.FAILED)
            val remote = GoogleDriveClient.findDiaryLatestDirect(direct.accessToken, diaryMediaFolderId)
                ?: return DiaryPullResult(DiaryPullStatus.UP_TO_DATE)

            val localModifiedMs = DiaryStore.lastModifiedMs(app)
            val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastPulledMs = prefs.getLong(KEY_LAST_PULLED_DIARY_MS, 0L)
            if (remote.modifiedTimeMs <= localModifiedMs || remote.modifiedTimeMs <= lastPulledMs) {
                return DiaryPullResult(DiaryPullStatus.UP_TO_DATE, remoteModifiedMs = remote.modifiedTimeMs)
            }

            val remoteJsonText = GoogleDriveClient.downloadFileTextDirect(direct.accessToken, remote.fileId)
            val remoteCanonical = canonicalizeDiaryJson(remoteJsonText)
            val localCanonical = DiaryStore.exportCanonicalMapJson(app)
            if (remoteCanonical.isEmpty() || remoteCanonical == localCanonical) {
                prefs.edit().putLong(KEY_LAST_PULLED_DIARY_MS, remote.modifiedTimeMs).apply()
                return DiaryPullResult(DiaryPullStatus.UP_TO_DATE, remoteModifiedMs = remote.modifiedTimeMs)
            }

            val updatedCount = DiaryStore.replaceAllFromDriveJson(app, remoteJsonText, remote.modifiedTimeMs)
            prefs.edit().putLong(KEY_LAST_PULLED_DIARY_MS, remote.modifiedTimeMs).apply()
            if (updatedCount <= 0) {
                return DiaryPullResult(DiaryPullStatus.UP_TO_DATE, remoteModifiedMs = remote.modifiedTimeMs)
            }

            // 反映された日記が参照する未取得写真も補完する
            val manifest = loadManifest(app)
            val neededPhotos = collectDiaryPhotoNames(app, DiaryStore.savedDates(app))
            for (photoName in neededPhotos) {
                if (DiaryStore.hasImage(app, photoName)) {
                    continue
                }
                val rec = manifest["$DIARY_IMG_PREFIX$photoName"] ?: continue
                downloadToExactFile(app, url, token, rec, DiaryStore.imageFile(app, photoName))
            }

            Log.i(TAG, "Pulled newer diary from Drive ($updatedCount entries, modified=${remote.modifiedTimeMs})")
            DiaryPullResult(DiaryPullStatus.UPDATED, entryCount = updatedCount, remoteModifiedMs = remote.modifiedTimeMs)
        } catch (e: Exception) {
            Log.w(TAG, "Pull newer diary failed: ${e.message}")
            DiaryPullResult(DiaryPullStatus.FAILED)
        }
    }

    private fun canonicalizeDiaryJson(jsonText: String): String {
        val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return ""
        val keys = ArrayList<String>()
        obj.keys().forEach { keys.add(it) }
        keys.sort()
        val sorted = JSONObject()
        for (k in keys) {
            val v = obj.opt(k)
            val raw = when (v) {
                is String -> v.trim()
                is JSONObject -> v.toString()
                else -> ""
            }
            if (raw.isNotEmpty()) {
                sorted.put(k, raw)
            }
        }
        return sorted.toString()
    }

    fun scheduleAutoBackupIfEnabled(context: Context) {
        val app = context.applicationContext
        if (!isAutoBackupEnabled(app)) {
            return
        }
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastAttemptMs >= AUTO_SYNC_MIN_INTERVAL_MS) {
            lastAttemptMs = now
            scope.launch {
                runCatching {
                    syncMutex.withLock {
                        uploadSnapshotUnlocked(app, BackupTriggerMode.AUTO_IF_CHANGED)
                    }
                }.onFailure { Log.w(TAG, "Auto snapshot sync failed: ${it.message}") }
            }
        }
        // メタデータ更新時は軽量スナップショットのみ同期し、重いメディア Vault 全走査は起動しない
    }

    private fun ensureBackgroundMediaWorker(app: Context) {
        if (!isAutoBackupEnabled(app)) {
            return
        }
        if (mediaWorkerJob?.isActive == true) {
            return
        }
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            return
        }

        mediaWorkerJob = scope.launch {
            runCatching {
                fullVaultBackupNow(app) {}
            }.onFailure { Log.w(TAG, "Background media worker stopped: ${it.message}") }
        }
    }

    private data class BatchStats(
        val uploaded: Int,
        val deduped: Int,
        val failed: Int
    )

    private suspend fun <T> uploadParallelBatch(
        items: List<T>,
        label: String,
        manifest: ConcurrentHashMap<String, VaultMediaRecord>,
        app: Context,
        onProgress: (String) -> Unit,
        worker: suspend (T) -> MediaSyncOutcome
    ): BatchStats {
        if (items.isEmpty()) {
            return BatchStats(0, 0, 0)
        }
        val semaphore = Semaphore(MAX_PARALLEL_UPLOADS)
        val completed = AtomicInteger(0)
        val uploaded = AtomicInteger(0)
        val deduped = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val total = items.size

        coroutineScope {
            items.map { item ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val outcome = worker(item)
                        when (outcome) {
                            MediaSyncOutcome.UPLOADED -> uploaded.incrementAndGet()
                            MediaSyncOutcome.DEDUPLICATED -> deduped.incrementAndGet()
                            MediaSyncOutcome.FAILED -> failed.incrementAndGet()
                        }
                        val done = completed.incrementAndGet()
                        onProgress("$label を同期中 ($done / $total)...")
                        if (done % MANIFEST_FLUSH_EVERY == 0) {
                            saveManifest(app, manifest)
                        }
                    }
                }
            }.awaitAll()
        }
        return BatchStats(uploaded.get(), deduped.get(), failed.get())
    }

    private suspend fun acquireDirectSession(
        app: Context,
        url: String,
        token: String,
        mode: SessionFetchMode = SessionFetchMode.USE_CACHE
    ): DriveDirectSession? {
        return runCatching {
            DriveSessionCache.acquire(app, url, token, mode)
        }.getOrNull()
    }

    private suspend fun listRemoteMedia(
        url: String,
        token: String,
        direct: DriveDirectSession?,
        category: VaultMediaCategory
    ): Map<String, String> {
        val folderId = direct?.folderIds?.get(category)
        if (direct != null && !folderId.isNullOrBlank()) {
            val directList = runCatching {
                GoogleDriveClient.listFolderFilesDirect(direct.accessToken, folderId)
            }.getOrNull()
            if (directList != null) {
                return directList
            }
        }
        return runCatching {
            GoogleDriveClient.listVaultMedia(url, token, category)
        }.getOrDefault(emptyMap())
    }

    private suspend fun uploadBytesFast(
        app: Context,
        url: String,
        token: String,
        category: VaultMediaCategory,
        cloudName: String,
        mime: String,
        bytes: ByteArray
    ): String {
        val direct = acquireDirectSession(app, url, token)
        val folderId = direct?.folderIds?.get(category)
        if (direct != null && !folderId.isNullOrBlank()) {
            try {
                return GoogleDriveClient.uploadFileDirect(
                    accessToken = direct.accessToken,
                    folderId = folderId,
                    fileName = cloudName,
                    mimeType = mime,
                    bytes = bytes
                )
            } catch (e: Exception) {
                // 401 等でトークン切れならキャッシュ破棄して 1 回だけ再取得リトライ
                if (DriveSessionCachePolicy.isAuthError(e.message)) {
                    DriveSessionCache.invalidate(app)
                    val refreshed = acquireDirectSession(app, url, token, SessionFetchMode.FORCE_REFRESH)
                    val refreshedFolder = refreshed?.folderIds?.get(category)
                    if (refreshed != null && !refreshedFolder.isNullOrBlank()) {
                        return GoogleDriveClient.uploadFileDirect(
                            accessToken = refreshed.accessToken,
                            folderId = refreshedFolder,
                            fileName = cloudName,
                            mimeType = mime,
                            bytes = bytes
                        )
                    }
                }
                Log.w(TAG, "Direct upload fallback to GAS ($cloudName): ${e.message}")
            }
        }
        return GoogleDriveClient.uploadVaultMedia(url, token, category, cloudName, mime, bytes)
    }

    private suspend fun syncDiaryPhotosUnlocked(app: Context, url: String, token: String) {
        val manifest = ConcurrentHashMap(loadManifest(app))
        val pending = collectDiaryPhotoNames(app, DiaryStore.savedDates(app))
            .filterNot { manifest.containsKey("$DIARY_IMG_PREFIX$it") }
        if (pending.isEmpty()) {
            return
        }
        val remote = ConcurrentHashMap<String, String>()
        for (name in pending) {
            syncDiaryPhotoFile(app, url, token, name, remote, manifest)
        }
        saveManifest(app, manifest)
    }

    private enum class MediaSyncOutcome {
        UPLOADED,
        DEDUPLICATED,
        FAILED
    }

    private suspend fun syncDiaryPhotoFile(
        app: Context,
        url: String,
        token: String,
        fileName: String,
        remoteMap: ConcurrentHashMap<String, String>,
        manifest: ConcurrentHashMap<String, VaultMediaRecord>
    ): MediaSyncOutcome {
        val file = DiaryStore.imageFile(app, fileName)
        if (!file.isFile) {
            return MediaSyncOutcome.FAILED
        }
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return MediaSyncOutcome.FAILED
        if (bytes.isEmpty() || bytes.size > MAX_MEDIA_UPLOAD_BYTES) {
            return MediaSyncOutcome.FAILED
        }
        val hashPrefix = sha256Bytes(bytes).take(16)
        val cloudName = "${hashPrefix}_$fileName"
        val key = "$DIARY_IMG_PREFIX$fileName"
        val existingId = remoteMap[cloudName]
        if (!existingId.isNullOrBlank()) {
            manifest[key] = VaultMediaRecord(VaultMediaCategory.DIARY, cloudName, existingId)
            return MediaSyncOutcome.DEDUPLICATED
        }
        return try {
            val driveId = uploadBytesFast(app, url, token, VaultMediaCategory.DIARY, cloudName, "application/octet-stream", bytes)
            remoteMap[cloudName] = driveId
            manifest[key] = VaultMediaRecord(VaultMediaCategory.DIARY, cloudName, driveId)
            MediaSyncOutcome.UPLOADED
        } catch (e: Exception) {
            Log.w(TAG, "Failed diary photo upload ($cloudName): ${e.message}")
            MediaSyncOutcome.FAILED
        }
    }

    private suspend fun syncSingleMedia(
        app: Context,
        url: String,
        token: String,
        uri: Uri,
        category: VaultMediaCategory,
        remoteMap: ConcurrentHashMap<String, String>,
        manifest: ConcurrentHashMap<String, VaultMediaRecord>
    ): MediaSyncOutcome {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "http" || scheme == "https") {
            return MediaSyncOutcome.DEDUPLICATED
        }
        val bytes = readUriBytes(app, uri) ?: return MediaSyncOutcome.FAILED
        if (bytes.isEmpty() || bytes.size > MAX_MEDIA_UPLOAD_BYTES) {
            return MediaSyncOutcome.FAILED
        }

        val hashPrefix = sha256Bytes(bytes).take(16)
        val origName = ImageTimestampPolicy.queryDisplayName(app, uri)
            ?.replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
            ?.takeLast(96)
            ?: extractSafeName(uri)
        val reliableMs = ImageTimestampPolicy.findReliableCreatedAtMs(app, uri)
        val cloudName = ImageTimestampPolicy.toCleanTimestampName(origName, reliableMs) ?: origName
        val legacyHashName = "${hashPrefix}_$origName"
        val existingEntry = remoteMap[cloudName]?.let { cloudName to it }
            ?: remoteMap[legacyHashName]?.let { legacyHashName to it }
        if (existingEntry != null) {
            manifest[uri.toString()] = VaultMediaRecord(category, existingEntry.first, existingEntry.second)
            return MediaSyncOutcome.DEDUPLICATED
        }

        return try {
            val mime = guessMime(origName)
            val driveId = uploadBytesFast(app, url, token, category, cloudName, mime, bytes)
            remoteMap[cloudName] = driveId
            manifest[uri.toString()] = VaultMediaRecord(category, cloudName, driveId)
            MediaSyncOutcome.UPLOADED
        } catch (e: Exception) {
            Log.w(TAG, "Failed media upload ($cloudName): ${e.message}")
            MediaSyncOutcome.FAILED
        }
    }

    private suspend fun downloadToExactFile(
        app: Context,
        url: String,
        token: String,
        rec: VaultMediaRecord,
        destFile: File
    ): Boolean {
        val direct = acquireDirectSession(app, url, token)
        if (direct != null && rec.driveFileId.isNotBlank()) {
            val directOk = runCatching {
                GoogleDriveClient.downloadFileDirect(direct.accessToken, rec.driveFileId, destFile)
                destFile.isFile && destFile.length() > 0L
            }.getOrDefault(false)
            if (directOk) {
                return true
            }
        }
        return try {
            val bytes = GoogleDriveClient.downloadVaultMedia(
                webAppUrl = url,
                token = token,
                category = rec.category,
                fileName = rec.cloudFileName,
                fileId = rec.driveFileId
            )
            destFile.parentFile?.mkdirs()
            destFile.writeBytes(bytes)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed media restore (${rec.cloudFileName}): ${e.message}")
            false
        }
    }

    private suspend fun restoreMediaFile(
        app: Context,
        url: String,
        token: String,
        rec: VaultMediaRecord,
        subDir: String
    ): Uri? {
        val dir = when (subDir) {
            RESTORED_IMAGES_DIR -> PersistentStorageResolver.visualImagesDir(app)
            RESTORED_THUMBS_DIR -> PersistentStorageResolver.visualThumbsDir(app)
            else -> File(PersistentStorageResolver.resolveBaseDir(app), subDir)
        }
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val destFile = File(dir, rec.cloudFileName)
        if (destFile.isFile && destFile.length() > 0L) {
            return Uri.fromFile(destFile)
        }
        val legacyFile = File(File(app.filesDir, subDir), rec.cloudFileName)
        if (legacyFile.isFile && legacyFile.length() > 0L) {
            return Uri.fromFile(legacyFile)
        }
        return if (downloadToExactFile(app, url, token, rec, destFile)) Uri.fromFile(destFile) else null
    }

    private suspend fun uploadSnapshot(app: Context, mode: BackupTriggerMode): String =
        syncMutex.withLock { uploadSnapshotUnlocked(app, mode) }

    private suspend fun uploadSnapshotUnlocked(app: Context, mode: BackupTriggerMode): String =
        withContext(Dispatchers.IO) {
            val (url, token) = requireConfig(app)
            // Drive 側に新しい日記があれば先に端末へ取り込み、古い日記で上書きしない
            pullNewerDiaryUnlocked(app, url, token)
            val out = ByteArrayOutputStream()
            if (!BackupManager.exportBackup(app, out)) {
                throw IOException("バックアップデータの生成に失敗しました。")
            }
            val json = out.toString(Charsets.UTF_8.name())
            val hash = sha256OfPayload(json)
            val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastHash = prefs.getString(KEY_LAST_HASH, null)

            if (mode == BackupTriggerMode.AUTO_IF_CHANGED && hash == lastHash) {
                CloudDirtyTracker.clearAutoBackupDirty(app)
                return@withContext "unchanged"
            }

            if (mode == BackupTriggerMode.AUTO_IF_CHANGED) {
                val existingCloud = runCatching { GoogleDriveClient.downloadBackupJson(url, token) }.getOrNull()
                if (!existingCloud.isNullOrBlank() && isAutoOverwriteUnsafe(json, existingCloud)) {
                    Log.w(TAG, "Auto-backup skipped: cloud snapshot has richer image/tag data than local device.")
                    return@withContext "skipped_cloud_richer"
                }
            }

            val savedName = GoogleDriveClient.uploadBackupJson(url, token, json)
            markSynced(app, hash)
            savedName
        }

    /**
     * 自動バックアップがクラウド側の豊富な画像・タグデータを少ない端末データで
     * 誤上書きしないよう、画像数・総タグ数を比較して安全性を判定する。
     */
    internal fun isAutoOverwriteUnsafe(localJson: String, cloudJson: String): Boolean {
        val localStats = countImagesAndTags(localJson) ?: return false
        val cloudStats = countImagesAndTags(cloudJson) ?: return false
        if (cloudStats.second > localStats.second && cloudStats.second - localStats.second >= 10) {
            return true
        }
        if (cloudStats.first > localStats.first && cloudStats.first - localStats.first >= 5) {
            return true
        }
        return false
    }

    private fun countImagesAndTags(rawJson: String): Pair<Int, Int>? {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val dataObj = root.optJSONObject("data_manager") ?: return null
        val arr = dataObj.optJSONArray("all_images") ?: return null
        var tagSum = 0
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            tagSum += obj.optJSONArray("tags")?.length() ?: 0
        }
        return arr.length() to tagSum
    }

    private fun requireConfig(app: Context): Pair<String, String> {
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 連携設定（GAS URL とトークン）を先に登録してください。")
        }
        return url to token
    }

    private fun collectThumbUris(): List<String> {
        val set = LinkedHashSet<String>()
        PromptCardManager.promptCards.forEach { card ->
            card.thumbnailUri?.toString()?.takeIf { it.isNotBlank() }?.let(set::add)
        }
        PresetManager.presets.forEach { preset ->
            preset.thumbnailUri?.toString()?.takeIf { it.isNotBlank() }?.let(set::add)
        }
        return set.toList()
    }

    private fun collectDiaryPhotoNames(app: Context, dates: List<String>): List<String> {
        val set = LinkedHashSet<String>()
        for (date in dates) {
            DiaryStore.load(app, date).photos.forEach { photo ->
                if (photo.fileName.isNotBlank()) {
                    set.add(photo.fileName)
                }
            }
        }
        return set.toList()
    }

    private fun parseCategory(raw: String): VaultMediaCategory = when (raw) {
        VaultMediaCategory.THUMBNAILS.wireName -> VaultMediaCategory.THUMBNAILS
        VaultMediaCategory.DIARY.wireName -> VaultMediaCategory.DIARY
        else -> VaultMediaCategory.IMAGES
    }

    private fun loadManifest(app: Context): Map<String, VaultMediaRecord> = synchronized(manifestLock) {
        val file = PersistentStorageResolver.vaultManifestFile(app)
        val raw = AtomicFiles.readUtf8(file) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val map = HashMap<String, VaultMediaRecord>()
        obj.keys().forEach { key ->
            val item = obj.optJSONObject(key) ?: return@forEach
            val fileName = item.optString("fileName")
            if (fileName.isBlank()) {
                return@forEach
            }
            val cat = parseCategory(item.optString("category"))
            map[key] = VaultMediaRecord(cat, fileName, item.optString("fileId"))
        }
        map
    }

    private fun saveManifest(app: Context, map: Map<String, VaultMediaRecord>) = synchronized(manifestLock) {
        val root = JSONObject()
        for ((key, rec) in map) {
            root.put(
                key,
                JSONObject().apply {
                    put("category", rec.category.wireName)
                    put("fileName", rec.cloudFileName)
                    put("fileId", rec.driveFileId)
                }
            )
        }
        AtomicFiles.writeUtf8(PersistentStorageResolver.vaultManifestFile(app), root.toString())
    }

    private fun readUriBytes(app: Context, uri: Uri): ByteArray? = runCatching {
        app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    }.getOrNull()

    private fun canOpenUri(app: Context, uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "http" || scheme == "https") {
            return true
        }
        return runCatching {
            app.contentResolver.openInputStream(uri)?.use { true } ?: false
        }.getOrDefault(false)
    }

    private fun extractSafeName(uri: Uri): String {
        val decoded = Uri.decode(uri.toString()).replace('\\', '/')
        val tail = decoded.substringAfterLast('/').substringAfterLast(':').trim()
        val cleaned = tail.replace(Regex("""[\\/:*?"<>|\s]+"""), "_").takeLast(64)
        return if (cleaned.contains('.')) cleaned else "media_${System.currentTimeMillis()}.png"
    }

    private fun guessMime(fileName: String): String = when (MusicDrivePolicy.extensionOf(fileName)) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }

    private fun sha256OfPayload(json: String): String {
        val stripped = json.replace(Regex(""""timestamp"\s*:\s*\d+\s*,?"""), "")
        return sha256Bytes(stripped.toByteArray(Charsets.UTF_8))
    }

    private fun sha256Bytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun markSynced(context: Context, hash: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis())
            .putString(KEY_LAST_HASH, hash)
            .apply()
        CloudDirtyTracker.clearAutoBackupDirty(context)
    }
}
