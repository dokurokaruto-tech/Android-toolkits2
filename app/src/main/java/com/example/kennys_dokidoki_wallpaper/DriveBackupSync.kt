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

enum class DriveAutoBackupMode {
    DISABLED,
    ENABLED
}

/**
 * アプリ全体のバックアップ JSON を Google Drive (GAS) へ自動・手動保存および復元するサービス層。
 */
internal object DriveBackupSync {

    private const val TAG = "DriveBackupSync"
    private const val PREFS_NAME = "drive_backup_sync_prefs"
    private const val KEY_AUTO_ENABLED = "auto_backup_enabled"
    private const val KEY_LAST_SYNC_MS = "last_sync_at_ms"
    private const val AUTO_SYNC_MIN_INTERVAL_MS = 60_000L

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

    suspend fun backupNow(context: Context): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (url.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 連携設定（GAS URL とトークン）を先に登録してください。")
        }

        val out = ByteArrayOutputStream()
        if (!BackupManager.exportBackup(app, out)) {
            throw IOException("バックアップデータの生成に失敗しました。")
        }
        val json = out.toString(Charsets.UTF_8.name())
        val savedName = GoogleDriveClient.uploadBackupJson(url, token, json)
        markSynced(app)
        savedName
    }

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
        }
        ok
    }

    // ローカル自動バックアップ発生時にスロットリング付きで Google Drive へも非同期同期する。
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
            runCatching { backupNow(app) }
                .onFailure { Log.w(TAG, "Auto Drive backup failed: ${it.message}") }
        }
    }

    private fun markSynced(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_SYNC_MS, System.currentTimeMillis()).apply()
    }
}
