package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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

/**
 * アプリ全ユーザーデータを Google Drive (android tool kits/user data) へ
 * 内容ハッシュ比較付きで賢く継続自動バックアップ・復元するサービス層。
 */
internal object DriveBackupSync {

    private const val TAG = "DriveBackupSync"
    private const val PREFS_NAME = "drive_backup_sync_prefs"
    private const val KEY_AUTO_ENABLED = "auto_backup_enabled"
    private const val KEY_LAST_SYNC_MS = "last_sync_at_ms"
    private const val KEY_LAST_HASH = "last_uploaded_sha256"
    private const val AUTO_SYNC_MIN_INTERVAL_MS = 45_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

    suspend fun restoreLatest(context: Context): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 連携設定（GAS URL とトークン）を先に登録してください。")
        }

        val json = GoogleDriveClient.downloadBackupJson(url, token)
        val input = ByteArrayInputStream(json.toByteArray(Charsets.UTF_8))
        val ok = BackupManager.importBackup(app, input)
        if (ok) {
            TagManager.loadTags(app, forceReload = true)
            DataManager.loadData(app, forceReload = true)
            PromptCardManager.loadCards(app)
            PresetManager.loadPresets(app)
            BackupManager.initializeLastKnownCounts(app)
            markSynced(app, sha256OfPayload(json))
        }
        ok
    }

    // データ変更時・起動時に、内容に変化があるときだけバックグラウンドで Google Drive へ送信する。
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
            runCatching { uploadSnapshot(app, BackupTriggerMode.AUTO_IF_CHANGED) }
                .onFailure { Log.w(TAG, "Auto Drive backup failed: ${it.message}") }
        }
    }

    private suspend fun uploadSnapshot(app: Context, mode: BackupTriggerMode): String = withContext(Dispatchers.IO) {
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 連携設定（GAS URL とトークン）を先に登録してください。")
        }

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

    // timestamp フィールドを除いた実質データの SHA-256 を計算し、内容変化のみを検知する。
    private fun sha256OfPayload(json: String): String {
        val stripped = json.replace(Regex(""""timestamp"\s*:\s*\d+\s*,?"""), "")
        val digest = MessageDigest.getInstance("SHA-256").digest(stripped.toByteArray(Charsets.UTF_8))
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
