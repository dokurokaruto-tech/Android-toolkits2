package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest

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
    val syncedDiaryPhotos: Int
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

/**
 * マイドライブ / My digital record / user data へ
 * 全ユーザーデータ（ジャンル別JSON + 統合スナップショット + イラスト/サムネ/日記写真の実ファイル）を
 * リアルタイム＆継続的にクラウド自動保存・完全復元する Vault エンジン。
 */
internal object DriveBackupSync {

    private const val TAG = "DriveBackupSync"
    private const val PREFS_NAME = "drive_backup_sync_prefs"
    private const val KEY_AUTO_ENABLED = "auto_backup_enabled"
    private const val KEY_LAST_SYNC_MS = "last_sync_at_ms"
    private const val KEY_LAST_HASH = "last_uploaded_sha256"
    private const val MANIFEST_FILE = "drive_vault_manifest.json"
    private const val DIARY_IMG_PREFIX = "diary_img:"
    private const val RESTORED_IMAGES_DIR = "vault_restored/images"
    private const val RESTORED_THUMBS_DIR = "vault_restored/thumbnails"
    private const val AUTO_SYNC_MIN_INTERVAL_MS = 20_000L
    private const val REALTIME_DEBOUNCE_MS = 3_000L
    private const val MEDIA_PACING_DELAY_MS = 350L
    private const val MAX_CONSECUTIVE_MEDIA_ERRORS = 5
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

        val syncedImages = imageUris.count { manifest.containsKey(it) }
        val syncedThumbs = thumbUris.count { manifest.containsKey(it) }
        val syncedDiaryPhotos = diaryPhotoNames.count { manifest.containsKey("$DIARY_IMG_PREFIX$it") }

        return VaultStatusSummary(
            configured = url.isNotBlank() && token.isNotBlank(),
            autoEnabled = isAutoBackupEnabled(app),
            backgroundSyncRunning = mediaWorkerJob?.isActive == true,
            lastSyncedAtMs = lastSyncedAtMs(app),
            totalImages = imageUris.size,
            syncedImages = syncedImages,
            totalThumbs = thumbUris.size,
            syncedThumbs = syncedThumbs,
            totalDiaryEntries = diaryDates.size,
            totalDiaryPhotos = diaryPhotoNames.size,
            syncedDiaryPhotos = syncedDiaryPhotos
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

    // GAS 連携を新規設定した直後に自動バックアップを有効化し、初回スナップショットと全メディア同期を開始する。
    fun enableAndSyncAfterConfig(context: Context) {
        val app = context.applicationContext
        setAutoBackupMode(app, DriveAutoBackupMode.ENABLED)
        scope.launch {
            runCatching { uploadSnapshot(app, BackupTriggerMode.MANUAL_FORCE) }
                .onFailure { Log.w(TAG, "Initial Drive backup failed: ${it.message}") }
            ensureBackgroundMediaWorker(app)
        }
    }

    // 日記編集などリアルタイム性が重要な変更時に、3秒デバウンスで即座にクラウドへ同期する。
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
     * 未同期の日記写真・サムネイル・イラスト本体すべてを Google Drive Vault へ保存する。
     */
    suspend fun fullVaultBackupNow(
        context: Context,
        onProgress: (String) -> Unit = {}
    ): VaultFullBackupReport = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val app = context.applicationContext
            val (url, token) = requireConfig(app)
            val manifest = loadManifest(app).toMutableMap()

            onProgress("クラウドの既存メディア一覧を確認中...")
            val remoteDiary = runCatching {
                GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.DIARY)
            }.getOrDefault(emptyMap()).toMutableMap()
            val remoteThumbs = runCatching {
                GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.THUMBNAILS)
            }.getOrDefault(emptyMap()).toMutableMap()
            val remoteImages = runCatching {
                GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.IMAGES)
            }.getOrDefault(emptyMap()).toMutableMap()

            val diaryPhotos = collectDiaryPhotoNames(app, DiaryStore.savedDates(app))
            val thumbTargets = collectThumbUris().map(Uri::parse)
            val imageTargets = DataManager.allImages.map { it.uri }.distinctBy { it.toString() }

            var uploadedDiary = 0
            var uploadedThumbs = 0
            var uploadedImages = 0
            var skipped = 0
            var failed = 0

            for ((idx, name) in diaryPhotos.withIndex()) {
                val key = "$DIARY_IMG_PREFIX$name"
                if (manifest.containsKey(key)) {
                    skipped++
                    continue
                }
                onProgress("日記写真を同期中 (${idx + 1} / ${diaryPhotos.size})...")
                val res = syncDiaryPhotoFile(app, url, token, name, remoteDiary, manifest)
                when (res) {
                    MediaSyncOutcome.UPLOADED -> uploadedDiary++
                    MediaSyncOutcome.DEDUPLICATED -> skipped++
                    MediaSyncOutcome.FAILED -> failed++
                }
            }

            for ((idx, uri) in thumbTargets.withIndex()) {
                val uriStr = uri.toString()
                if (manifest.containsKey(uriStr)) {
                    skipped++
                    continue
                }
                onProgress("サムネイルを同期中 (${idx + 1} / ${thumbTargets.size})...")
                val res = syncSingleMedia(app, url, token, uri, VaultMediaCategory.THUMBNAILS, remoteThumbs, manifest)
                when (res) {
                    MediaSyncOutcome.UPLOADED -> uploadedThumbs++
                    MediaSyncOutcome.DEDUPLICATED -> skipped++
                    MediaSyncOutcome.FAILED -> failed++
                }
            }

            for ((idx, uri) in imageTargets.withIndex()) {
                val uriStr = uri.toString()
                if (manifest.containsKey(uriStr)) {
                    skipped++
                    continue
                }
                onProgress("イラスト本体を同期中 (${idx + 1} / ${imageTargets.size})...")
                val res = syncSingleMedia(app, url, token, uri, VaultMediaCategory.IMAGES, remoteImages, manifest)
                when (res) {
                    MediaSyncOutcome.UPLOADED -> uploadedImages++
                    MediaSyncOutcome.DEDUPLICATED -> skipped++
                    MediaSyncOutcome.FAILED -> failed++
                }
                if ((uploadedImages + skipped) % 10 == 0) {
                    saveManifest(app, manifest)
                }
            }

            saveManifest(app, manifest)
            onProgress("全ジャンル別 JSON・スナップショットを保存中...")
            val snapName = uploadSnapshotUnlocked(app, BackupTriggerMode.MANUAL_FORCE)

            VaultFullBackupReport(
                snapshotFileName = snapName,
                uploadedImages = uploadedImages,
                uploadedThumbs = uploadedThumbs,
                uploadedDiaryPhotos = uploadedDiary,
                skippedAlreadyInCloud = skipped,
                failedMediaCount = failed
            )
        }
    }

    /**
     * クラウド Vault から全ユーザーデータを復元し、
     * 端末内に実ファイルが存在しない画像・サムネイル・日記写真本体も Drive から自動ダウンロードして復活させる。
     */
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

            // 欠損している日記写真をクラウドから復元
            val diaryPhotos = collectDiaryPhotoNames(app, DiaryStore.savedDates(app))
            for ((idx, fileName) in diaryPhotos.withIndex()) {
                if (DiaryStore.hasImage(app, fileName)) {
                    continue
                }
                val rec = manifest["$DIARY_IMG_PREFIX$fileName"] ?: continue
                onProgress("日記写真をクラウドから復元中 (${idx + 1} / ${diaryPhotos.size})...")
                val dest = DiaryStore.imageFile(app, fileName)
                val restored = downloadToExactFile(url, token, rec, dest)
                if (restored) {
                    downloadedDiary++
                } else {
                    failed++
                }
            }

            // 欠損しているイラスト本体をクラウドから復元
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

            // 欠損しているプロンプトカードサムネイルをクラウドから復元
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

            // 欠損しているプリセットサムネイルをクラウドから復元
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

    // 変更発生時にスナップショットを即座にクラウド保存し、未同期の画像本体すべてを継続バックグラウンド同期する。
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
        ensureBackgroundMediaWorker(app)
    }

    // 未同期の日記写真・サムネイル・イラスト本体を全件完了するまでバックグラウンドで継続アップロードする。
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
                runContinuousMediaSyncLoop(app, url, token)
            }.onFailure { Log.w(TAG, "Background media worker stopped: ${it.message}") }
        }
    }

    private suspend fun runContinuousMediaSyncLoop(app: Context, url: String, token: String) {
        val manifest = loadManifest(app).toMutableMap()
        val pendingDiary = collectDiaryPhotoNames(app, DiaryStore.savedDates(app))
            .filterNot { manifest.containsKey("$DIARY_IMG_PREFIX$it") }
        val pendingThumbs = collectThumbUris().filterNot { manifest.containsKey(it) }
        val pendingImages = DataManager.allImages.map { it.uri.toString() }.distinct()
            .filterNot { manifest.containsKey(it) }

        if (pendingDiary.isEmpty() && pendingThumbs.isEmpty() && pendingImages.isEmpty()) {
            return
        }

        val remoteDiary = runCatching {
            GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.DIARY)
        }.getOrDefault(emptyMap()).toMutableMap()
        val remoteThumbs = runCatching {
            GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.THUMBNAILS)
        }.getOrDefault(emptyMap()).toMutableMap()
        val remoteImages = runCatching {
            GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.IMAGES)
        }.getOrDefault(emptyMap()).toMutableMap()

        var consecutiveErrors = 0
        var uploadedSinceSave = 0

        suspend fun handleOutcome(outcome: MediaSyncOutcome): Boolean {
            if (outcome == MediaSyncOutcome.FAILED) {
                consecutiveErrors++
                return consecutiveErrors < MAX_CONSECUTIVE_MEDIA_ERRORS
            }
            consecutiveErrors = 0
            uploadedSinceSave++
            if (uploadedSinceSave >= 10) {
                saveManifest(app, manifest)
                uploadedSinceSave = 0
            }
            delay(MEDIA_PACING_DELAY_MS)
            return isAutoBackupEnabled(app)
        }

        for (name in pendingDiary) {
            val res = syncMutex.withLock {
                syncDiaryPhotoFile(app, url, token, name, remoteDiary, manifest)
            }
            if (!handleOutcome(res)) {
                saveManifest(app, manifest)
                return
            }
        }

        for (uriStr in pendingThumbs) {
            val res = syncMutex.withLock {
                syncSingleMedia(app, url, token, Uri.parse(uriStr), VaultMediaCategory.THUMBNAILS, remoteThumbs, manifest)
            }
            if (!handleOutcome(res)) {
                saveManifest(app, manifest)
                return
            }
        }

        for (uriStr in pendingImages) {
            val res = syncMutex.withLock {
                syncSingleMedia(app, url, token, Uri.parse(uriStr), VaultMediaCategory.IMAGES, remoteImages, manifest)
            }
            if (!handleOutcome(res)) {
                saveManifest(app, manifest)
                return
            }
        }

        saveManifest(app, manifest)
        syncMutex.withLock {
            uploadSnapshotUnlocked(app, BackupTriggerMode.AUTO_IF_CHANGED)
        }
    }

    private suspend fun syncDiaryPhotosUnlocked(app: Context, url: String, token: String) {
        val manifest = loadManifest(app).toMutableMap()
        val pending = collectDiaryPhotoNames(app, DiaryStore.savedDates(app))
            .filterNot { manifest.containsKey("$DIARY_IMG_PREFIX$it") }
        if (pending.isEmpty()) {
            return
        }
        val remote = HashMap<String, String>()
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
        remoteMap: MutableMap<String, String>,
        manifest: MutableMap<String, VaultMediaRecord>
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
            val driveId = GoogleDriveClient.uploadVaultMedia(
                url, token, VaultMediaCategory.DIARY, cloudName, "application/octet-stream", bytes
            )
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
        remoteMap: MutableMap<String, String>,
        manifest: MutableMap<String, VaultMediaRecord>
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
        val origName = extractSafeName(uri)
        val cloudName = "${hashPrefix}_$origName"
        val existingId = remoteMap[cloudName]
        if (!existingId.isNullOrBlank()) {
            manifest[uri.toString()] = VaultMediaRecord(category, cloudName, existingId)
            return MediaSyncOutcome.DEDUPLICATED
        }

        return try {
            val mime = guessMime(origName)
            val driveId = GoogleDriveClient.uploadVaultMedia(url, token, category, cloudName, mime, bytes)
            remoteMap[cloudName] = driveId
            manifest[uri.toString()] = VaultMediaRecord(category, cloudName, driveId)
            MediaSyncOutcome.UPLOADED
        } catch (e: Exception) {
            Log.w(TAG, "Failed media upload ($cloudName): ${e.message}")
            MediaSyncOutcome.FAILED
        }
    }

    private suspend fun downloadToExactFile(
        url: String,
        token: String,
        rec: VaultMediaRecord,
        destFile: File
    ): Boolean {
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
            Log.w(TAG, "Failed diary photo restore (${rec.cloudFileName}): ${e.message}")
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
        val dir = File(app.filesDir, subDir)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val destFile = File(dir, rec.cloudFileName)
        if (destFile.isFile && destFile.length() > 0L) {
            return Uri.fromFile(destFile)
        }
        return if (downloadToExactFile(url, token, rec, destFile)) Uri.fromFile(destFile) else null
    }

    private suspend fun uploadSnapshot(app: Context, mode: BackupTriggerMode): String =
        syncMutex.withLock { uploadSnapshotUnlocked(app, mode) }

    private suspend fun uploadSnapshotUnlocked(app: Context, mode: BackupTriggerMode): String =
        withContext(Dispatchers.IO) {
            val (url, token) = requireConfig(app)
            val out = ByteArrayOutputStream()
            if (!BackupManager.exportBackup(app, out)) {
                throw IOException("バックアップデータの生成に失敗しました。")
            }
            val json = out.toString(Charsets.UTF_8.name())
            val hash = sha256OfPayload(json)
            val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastHash = prefs.getString(KEY_LAST_HASH, null)

            if (mode == BackupTriggerMode.AUTO_IF_CHANGED && hash == lastHash) {
                return@withContext "unchanged"
            }

            val savedName = GoogleDriveClient.uploadBackupJson(url, token, json)
            markSynced(app, hash)
            savedName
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
        val file = File(app.filesDir, MANIFEST_FILE)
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
        AtomicFiles.writeUtf8(File(app.filesDir, MANIFEST_FILE), root.toString())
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
    }
}
