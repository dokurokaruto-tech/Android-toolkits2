package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import org.json.JSONObject
import java.io.File

internal data class PersistedSyncConfig(
    val gasUrl: String,
    val gasToken: String,
    val rootFolderId: String = "",
    val rootFolderName: String = "",
    val musicFolderId: String,
    val musicFolderName: String,
    val storageMode: StorageLocationMode,
    val musicStorageMode: StorageLocationMode = storageMode,
    val visualStorageMode: StorageLocationMode = storageMode,
    val autoBackupEnabled: Boolean
)

/**
 * Google Drive 接続情報（GAS URL・トークン・音楽同期フォルダ）と保存先ストレージ設定を
 * 共有外部ストレージ `<Volume>/MyDigitalRecord/config/sync_config.json` へ永続化し、
 * 再インストール後も自動復元できるようにするストア。
 */
internal object PersistentSyncConfigStore {

    private const val PREFS_NAME = "persistent_storage_prefs"
    private const val KEY_PERSIST_CONFIG = "persist_sync_config_to_storage"
    private const val DIR_CONFIG = "config"
    private const val FILE_SYNC_CONFIG = "sync_config.json"

    @Volatile
    private var restoredOnce = false

    fun isPersistEnabled(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_PERSIST_CONFIG, true)
    }

    fun setPersistEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_PERSIST_CONFIG, enabled).apply()
        if (enabled) {
            saveCurrentConfig(app)
        } else {
            deleteAllPersistedConfigFiles(app)
        }
    }

    /** 現在の Drive 接続設定・保存先設定を共有ストレージへ書き出す（ON の場合のみ） */
    fun saveCurrentConfig(context: Context) {
        val app = context.applicationContext
        if (!isPersistEnabled(app) || !PersistentStorageResolver.hasAllFilesAccess()) {
            return
        }
        val (url, token) = MusicLibraryStore.loadDriveSyncConfigRaw(app)
        val rootFolder = DriveRootResolver.getRootFolder(app)
        val folder = MusicLibraryStore.snapshot.value.driveFolders.firstOrNull()
        val musicMode = PersistentStorageResolver.getMode(app, StorageDataCategory.MUSIC)
        val visualMode = PersistentStorageResolver.getMode(app, StorageDataCategory.VISUAL)
        val cfg = PersistedSyncConfig(
            gasUrl = url,
            gasToken = token,
            rootFolderId = rootFolder?.first.orEmpty(),
            rootFolderName = rootFolder?.second.orEmpty(),
            musicFolderId = folder?.folderId.orEmpty(),
            musicFolderName = folder?.name.orEmpty(),
            storageMode = musicMode,
            musicStorageMode = musicMode,
            visualStorageMode = visualMode,
            autoBackupEnabled = DriveBackupSync.isAutoBackupEnabled(app)
        )
        val json = serialize(cfg)
        val targets = listOfNotNull(
            configFileUnder(PersistentStorageResolver.internalBaseDir()),
            PersistentStorageResolver.sdCardBaseDir(app)?.let { configFileUnder(it) }
        )
        for (target in targets) {
            runCatching {
                target.parentFile?.mkdirs()
                AtomicFiles.writeUtf8(target, json)
            }
        }
    }

    /**
     * 再インストール直後などで音楽・イラストの保存先設定が未設定の場合、
     * 本体 / SD の `MyDigitalRecord/config/sync_config.json` から自動復元する。
     */
    fun restoreStorageModesIfMissing(context: Context): Boolean {
        val app = context.applicationContext
        if (!PersistentStorageResolver.hasAllFilesAccess()) {
            return false
        }
        val file = findNewestConfigFile(app) ?: return false
        val raw = AtomicFiles.readUtf8(file) ?: return false
        val cfg = parse(raw) ?: return false
        PersistentStorageResolver.setMode(app, StorageDataCategory.MUSIC, cfg.musicStorageMode, persistToExternal = false)
        PersistentStorageResolver.setMode(app, StorageDataCategory.VISUAL, cfg.visualStorageMode, persistToExternal = false)
        return true
    }

    /**
     * 再インストール直後などで端末内設定が空の場合、内部ストレージと SD カードの
     * `MyDigitalRecord/config/sync_config.json` を自動検出して設定を復元する。
     */
    fun restoreIfNeeded(context: Context, force: Boolean = false): Boolean {
        val app = context.applicationContext
        if (!PersistentStorageResolver.hasAllFilesAccess()) {
            return false
        }
        if (restoredOnce && !force) {
            return false
        }
        val (currentUrl, currentToken) = MusicLibraryStore.loadDriveSyncConfigRaw(app)
        if (!force && currentUrl.isNotBlank() && currentToken.isNotBlank()) {
            restoredOnce = true
            return false
        }
        val file = findNewestConfigFile(app) ?: return false
        val raw = AtomicFiles.readUtf8(file) ?: return false
        val cfg = parse(raw) ?: return false

        PersistentStorageResolver.setMode(app, StorageDataCategory.MUSIC, cfg.musicStorageMode, persistToExternal = false)
        PersistentStorageResolver.setMode(app, StorageDataCategory.VISUAL, cfg.visualStorageMode, persistToExternal = false)
        if (cfg.gasUrl.isNotBlank() || cfg.gasToken.isNotBlank()) {
            MusicLibraryStore.saveDriveSyncConfig(app, cfg.gasUrl, cfg.gasToken, persistToExternal = false)
        }
        if (cfg.rootFolderId.isNotBlank()) {
            DriveRootResolver.saveRootFolder(
                context = app,
                rootFolderId = cfg.rootFolderId,
                rootFolderName = cfg.rootFolderName.ifBlank { "My digital record" },
                persistToExternal = false
            )
        }
        if (cfg.musicFolderId.isNotBlank()) {
            MusicLibraryStore.replaceDriveFolder(
                context = app,
                folderId = cfg.musicFolderId,
                url = MusicDrivePolicy.folderShareUrl(cfg.musicFolderId),
                name = cfg.musicFolderName.ifBlank { "LunarTune music data" }
            )
        }
        DriveBackupSync.setAutoBackupMode(
            app,
            if (cfg.autoBackupEnabled) DriveAutoBackupMode.ENABLED else DriveAutoBackupMode.DISABLED
        )
        restoredOnce = true
        return true
    }

    fun deleteAllPersistedConfigFiles(context: Context) {
        val app = context.applicationContext
        val candidates = listOfNotNull(
            configFileUnder(PersistentStorageResolver.internalBaseDir()),
            PersistentStorageResolver.sdCardBaseDir(app)?.let { configFileUnder(it) }
        )
        for (file in candidates) {
            if (file.isFile) {
                runCatching { file.delete() }
            }
        }
    }

    internal fun serialize(cfg: PersistedSyncConfig): String {
        return JSONObject().apply {
            put("gasUrl", cfg.gasUrl)
            put("gasToken", cfg.gasToken)
            put("rootFolderId", cfg.rootFolderId)
            put("rootFolderName", cfg.rootFolderName)
            put("musicFolderId", cfg.musicFolderId)
            put("musicFolderName", cfg.musicFolderName)
            put("storageMode", cfg.storageMode.wireName)
            put("musicStorageMode", cfg.musicStorageMode.wireName)
            put("visualStorageMode", cfg.visualStorageMode.wireName)
            put("autoBackupEnabled", cfg.autoBackupEnabled)
            put("updatedAtMs", System.currentTimeMillis())
        }.toString(2)
    }

    internal fun parse(raw: String): PersistedSyncConfig? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val baseMode = StorageLocationMode.fromWire(obj.optString("storageMode", ""))
        val musicMode = obj.optString("musicStorageMode", "").takeIf { it.isNotBlank() }
            ?.let { StorageLocationMode.fromWire(it) } ?: baseMode
        val visualMode = obj.optString("visualStorageMode", "").takeIf { it.isNotBlank() }
            ?.let { StorageLocationMode.fromWire(it) } ?: baseMode
        return PersistedSyncConfig(
            gasUrl = obj.optString("gasUrl", "").trim(),
            gasToken = obj.optString("gasToken", "").trim(),
            rootFolderId = obj.optString("rootFolderId", "").trim(),
            rootFolderName = obj.optString("rootFolderName", "").trim(),
            musicFolderId = obj.optString("musicFolderId", "").trim(),
            musicFolderName = obj.optString("musicFolderName", "").trim(),
            storageMode = baseMode,
            musicStorageMode = musicMode,
            visualStorageMode = visualMode,
            autoBackupEnabled = obj.optBoolean("autoBackupEnabled", false)
        )
    }

    private fun configFileUnder(baseDir: File): File =
        File(File(baseDir, DIR_CONFIG), FILE_SYNC_CONFIG)

    private fun findNewestConfigFile(app: Context): File? {
        val candidates = listOfNotNull(
            configFileUnder(PersistentStorageResolver.internalBaseDir()),
            PersistentStorageResolver.sdCardBaseDir(app)?.let { configFileUnder(it) }
        ).filter { it.isFile && it.length() > 0L }
        return candidates.maxByOrNull { it.lastModified() }
    }
}
