package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
    val lastSyncedAtMs: Long,
    val totalImages: Int,
    val syncedImages: Int,
    val totalThumbs: Int,
    val syncedThumbs: Int
)

data class VaultFullBackupReport(
    val snapshotFileName: String,
    val uploadedImages: Int,
    val uploadedThumbs: Int,
    val skippedAlreadyInCloud: Int,
    val failedMediaCount: Int
)

data class VaultFullRestoreReport(
    val metadataRestored: Boolean,
    val downloadedImages: Int,
    val downloadedThumbs: Int,
    val failedMediaCount: Int
)

/**
 * マイドライブ / My digital record / user data へ
 * 全ユーザーデータ（ジャンル別JSON + 統合スナップショット + イラスト/サムネイル実ファイル）を
 * 変更時に逐一自動保存し、端末初期化・機種変時にも完全復元できるクラウド Vault エンジン。
 */
internal object DriveBackupSync {

    private const val TAG = "DriveBackupSync"
    private const val PREFS_NAME = "drive_backup_sync_prefs"
    private const val KEY_AUTO_ENABLED = "auto_backup_enabled"
    private const val KEY_LAST_SYNC_MS = "last_sync_at_ms"
    private const val KEY_LAST_HASH = "last_uploaded_sha256"
    private const val MANIFEST_FILE = "drive_vault_manifest.json"
    private const val RESTORED_IMAGES_DIR = "vault_restored/images"
    private const val RESTORED_THUMBS_DIR = "vault_restored/thumbnails"
    private const val AUTO_SYNC_MIN_INTERVAL_MS = 30_000L
    private const val AUTO_MEDIA_BATCH_LIMIT = 8
    private const val MAX_MEDIA_UPLOAD_BYTES = 24 * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()
    private val manifestLock = Any()

    @Volatile
    private var lastAttemptMs = 0L

    fun isAutoBackupEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTO_ENABLED, false)
    }

    fun setAutoBackupMode(context: Context, mode: DriveAutoBackupMode) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_AUTO_ENABLED, mode == DriveAutoBackupMode.ENABLED).apply()
    }

    fun lastSyncedAtMs(context: Context): Long {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_LAST_SYNC_MS, 0L)
    }

    fun getStatusSummary(context: Context): VaultStatusSummary {
        val app = context.applicationContext
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        val manifest = loadManifest(app)

        val imageUris = DataManager.allImages.map { it.uri.toString() }.distinct()
        val thumbUris = collectThumbUris()
        val syncedImages = imageUris.count { manifest.containsKey(it) }
        val syncedThumbs = thumbUris.count { manifest.containsKey(it) }

        return VaultStatusSummary(
            configured = url.isNotBlank() && token.isNotBlank(),
            autoEnabled = isAutoBackupEnabled(app),
            lastSyncedAtMs = lastSyncedAtMs(app),
            totalImages = imageUris.size,
            syncedImages = syncedImages,
            totalThumbs = thumbUris.size,
            syncedThumbs = syncedThumbs
        )
    }

    fun exportManifestJson(context: Context): JSONObject {
        val map = loadManifest(context.applicationContext)
        val root = JSONObject()
        for ((uriStr, rec) in map) {
            root.put(
                uriStr,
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
        obj.keys().forEach { uriStr ->
            val item = obj.optJSONObject(uriStr) ?: return@forEach
            val fileName = item.optString("fileName")
            if (fileName.isBlank()) {
                return@forEach
            }
            val cat = if (item.optString("category") == VaultMediaCategory.THUMBNAILS.wireName) {
                VaultMediaCategory.THUMBNAILS
            } else {
                VaultMediaCategory.IMAGES
            }
            merged[uriStr] = VaultMediaRecord(cat, fileName, item.optString("fileId"))
        }
        saveManifest(context.applicationContext, merged)
    }

    // GAS 連携を新規設定した直後に自動バックアップを有効化し、初回同期を開始する。
    fun enableAndSyncAfterConfig(context: Context) {
        val app = context.applicationContext
        setAutoBackupMode(app, DriveAutoBackupMode.ENABLED)
        scope.launch {
            runCatching { uploadSnapshot(app, BackupTriggerMode.MANUAL_FORCE) }
                .onFailure { Log.w(TAG, "Initial Drive backup failed: ${it.message}") }
        }
    }

    suspend fun backupNow(context: Context): String =
        uploadSnapshot(context.applicationContext, BackupTriggerMode.MANUAL_FORCE)

    /**
     * 全ユーザーデータ（ジャンル別JSON＋統合スナップショット）と、
     * 未同期の画像・イラスト本体＆サムネイル本体をすべて Google Drive Vault へ保存する。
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
            val remoteImages = runCatching {
                GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.IMAGES)
            }.getOrDefault(emptyMap()).toMutableMap()
            val remoteThumbs = runCatching {
                GoogleDriveClient.listVaultMedia(url, token, VaultMediaCategory.THUMBNAILS)
            }.getOrDefault(emptyMap()).toMutableMap()

            val imageTargets = DataManager.allImages.map { it.uri }.distinctBy { it.toString() }
            val thumbTargets = collectThumbUris().map(Uri::parse)

            var uploadedImages = 0
            var uploadedThumbs = 0
            var skipped = 0
            var failed = 0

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
                skippedAlreadyInCloud = skipped,
                failedMediaCount = failed
            )
        }
    }

    /**
     * クラウド Vault から全ユーザーデータを復元し、
     * 端末内に実ファイルが存在しない画像・サムネイル本体も Google Drive から自動ダウンロードして復活させる。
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
                return@withLock VaultFullRestoreReport(false, 0, 0, 0)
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
            var failed = 0
            var imagesChanged = false
            var cardsChanged = false
            var presetsChanged = false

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
                failedMediaCount = failed
            )
        }
    }

    suspend fun restoreLatest(context: Context): Boolean =
        fullVaultRestore(context).metadataRestored

    // 変更発生時にメタデータを即座にクラウド保存し、未同期の新規画像・サムネイルも段階的にクラウドへ退避する。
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
        if (now - lastAttemptMs < AUTO_SYNC_MIN_INTERVAL_MS) {
            return
        }
        lastAttemptMs = now

        scope.launch {
            runCatching {
                syncMutex.withLock {
                    syncPendingMediaBatch(app, url, token, AUTO_MEDIA_BATCH_LIMIT)
                    uploadSnapshotUnlocked(app, BackupTriggerMode.AUTO_IF_CHANGED)
                }
            }.onFailure { Log.w(TAG, "Auto Drive Vault sync failed: ${it.message}") }
        }
    }

    private enum class MediaSyncOutcome {
        UPLOADED,
        DEDUPLICATED,
        FAILED
    }

    private suspend fun syncPendingMediaBatch(
        app: Context,
        url: String,
        token: String,
        limit: Int
    ) {
        val manifest = loadManifest(app).toMutableMap()
        val pendingThumbs = collectThumbUris().filterNot { manifest.containsKey(it) }
        val pendingImages = DataManager.allImages.map { it.uri.toString() }.distinct()
            .filterNot { manifest.containsKey(it) }
        if (pendingThumbs.isEmpty() && pendingImages.isEmpty()) {
            return
        }

        var processed = 0
        val remoteThumbs = HashMap<String, String>()
        for (uriStr in pendingThumbs) {
            if (processed >= limit) {
                break
            }
            syncSingleMedia(app, url, token, Uri.parse(uriStr), VaultMediaCategory.THUMBNAILS, remoteThumbs, manifest)
            processed++
        }
        val remoteImages = HashMap<String, String>()
        for (uriStr in pendingImages) {
            if (processed >= limit) {
                break
            }
            syncSingleMedia(app, url, token, Uri.parse(uriStr), VaultMediaCategory.IMAGES, remoteImages, manifest)
            processed++
        }
        saveManifest(app, manifest)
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
        return try {
            val bytes = GoogleDriveClient.downloadVaultMedia(
                webAppUrl = url,
                token = token,
                category = rec.category,
                fileName = rec.cloudFileName,
                fileId = rec.driveFileId
            )
            destFile.writeBytes(bytes)
            Uri.fromFile(destFile)
        } catch (e: Exception) {
            Log.w(TAG, "Failed media restore (${rec.cloudFileName}): ${e.message}")
            null
        }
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

    private fun loadManifest(app: Context): Map<String, VaultMediaRecord> = synchronized(manifestLock) {
        val file = File(app.filesDir, MANIFEST_FILE)
        val raw = AtomicFiles.readUtf8(file) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val map = HashMap<String, VaultMediaRecord>()
        obj.keys().forEach { uriStr ->
            val item = obj.optJSONObject(uriStr) ?: return@forEach
            val fileName = item.optString("fileName")
            if (fileName.isBlank()) {
                return@forEach
            }
            val cat = if (item.optString("category") == VaultMediaCategory.THUMBNAILS.wireName) {
                VaultMediaCategory.THUMBNAILS
            } else {
                VaultMediaCategory.IMAGES
            }
            map[uriStr] = VaultMediaRecord(cat, fileName, item.optString("fileId"))
        }
        map
    }

    private fun saveManifest(app: Context, map: Map<String, VaultMediaRecord>) = synchronized(manifestLock) {
        val root = JSONObject()
        for ((uriStr, rec) in map) {
            root.put(
                uriStr,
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
