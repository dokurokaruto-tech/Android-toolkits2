package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

internal data class DeviceProfileSyncResult(
    val ok: Boolean,
    val drivePath: String,
    val message: String
)

/**
 * マルチ端末（スマホ・タブレット同時稼働）のための端末識別・専用フォルダ解決・
 * 端末別設定プロファイル（My digital record/devices/<deviceId>/device_profile.json）
 * および端末一覧レジストリ（My digital record/devices/registry.json）を管理するストア。
 *
 * 端末ごとに分けるべき設定（本体/SDカード保存先、サムネイル設定、3D省電力設定、
 * Live Bridge モード）を共通データ（user data/）から完全に分離して扱う。
 */
internal object DeviceProfileStore {

    private const val PREFS_NAME = "lunar_device_profile_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NICKNAME = "device_nickname"
    private const val KEY_LAST_PROFILE_SYNC_MS = "last_profile_sync_ms"

    private const val APP_STORAGE_DIR_NAME = "MyDigitalRecord"
    private const val DIR_CONFIG = "config"
    private const val FILE_DEVICE_ID = "device_id.txt"
    private const val FILE_REGISTRY = "registry.json"
    private const val FILE_DEVICE_PROFILE = "device_profile.json"
    private const val FILE_WALLPAPER_CROPS = "wallpaper_crops.json"

    private const val REGISTRY_THROTTLE_MS = 60_000L

    private const val COLOR_CARD_BG = 0xFF1A1B22.toInt()
    private const val COLOR_ELEVATED_BG = 0xFF23242E.toInt()
    private const val COLOR_BORDER = 0x26FFFFFF
    private const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFFA1A1AA.toInt()
    private const val COLOR_ACCENT_BLUE = 0xFF5AC8FA.toInt()
    private const val COLOR_ACCENT_GREEN = 0xFF30D158.toInt()

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var cachedDevicesRootId: String? = null
    @Volatile private var cachedDeviceFolderId: String? = null
    @Volatile private var cachedDeviceFolderForId: String? = null
    @Volatile private var cachedTerminalFolderId: String? = null
    @Volatile private var cachedTerminalFolderForId: String? = null
    @Volatile private var lastRegistrySyncMs: Long = 0L
    @Volatile private var lastRegistryStateKey: String = ""

    fun getDeviceId(context: Context): String {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)?.trim().orEmpty()
        if (existing.isNotBlank()) {
            return existing
        }

        // 再インストール時に共有ストレージの控えがあれば同じ端末IDを引き継ぐ
        val persisted = readPersistedDeviceId(app)
        if (!persisted.isNullOrBlank()) {
            prefs.edit().putString(KEY_DEVICE_ID, persisted).apply()
            return persisted
        }

        val slug = sanitizeSlug(Build.MODEL.ifBlank { "android" }).take(20).ifBlank { "android" }
        val suffix = UUID.randomUUID().toString().replace("-", "").take(4).lowercase(Locale.US)
        val generated = "${slug}_${suffix}"
        prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
        persistDeviceIdToStorage(app, generated)
        return generated
    }

    fun getDeviceNickname(context: Context): String {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_DEVICE_NICKNAME, null)?.trim().orEmpty()
        if (saved.isNotBlank()) {
            return saved
        }
        return Build.MODEL.ifBlank { "Android端末" }
    }

    fun setDeviceNickname(context: Context, nickname: String) {
        val app = context.applicationContext
        val cleaned = nickname.trim().take(32)
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (cleaned.isBlank()) {
            prefs.edit().remove(KEY_DEVICE_NICKNAME).apply()
        } else {
            prefs.edit().putString(KEY_DEVICE_NICKNAME, cleaned).apply()
        }
        invalidateRegistryThrottle()
    }

    fun getDeviceRole(context: Context): String {
        val sw = context.applicationContext.resources.configuration.smallestScreenWidthDp
        return if (sw >= 600) "tablet" else "phone"
    }

    fun getDeviceRoleJapanese(context: Context): String =
        if (getDeviceRole(context) == "tablet") "タブレット" else "スマホ"

    fun getDriveDevicePathLabel(context: Context): String =
        "My digital record/devices/${getDeviceId(context)}"

    fun getDriveWallpaperCropsPathLabel(context: Context): String =
        "${getDriveDevicePathLabel(context)}/$FILE_WALLPAPER_CROPS"

    fun getDriveTerminalPathLabel(context: Context): String =
        "${getDriveDevicePathLabel(context)}/terminal"

    fun buildShortSummary(context: Context): String {
        val nick = getDeviceNickname(context)
        val role = getDeviceRoleJapanese(context)
        val id = getDeviceId(context)
        return "$nick ($role) • ID: $id"
    }

    fun clearDriveFolderCache() {
        cachedDevicesRootId = null
        cachedDeviceFolderId = null
        cachedDeviceFolderForId = null
        cachedTerminalFolderId = null
        cachedTerminalFolderForId = null
    }

    fun invalidateRegistryThrottle() {
        lastRegistrySyncMs = 0L
        lastRegistryStateKey = ""
    }

    internal suspend fun ensureDevicesRootFolder(
        accessToken: String,
        rootFolderId: String
    ): String {
        cachedDevicesRootId?.let { return it }
        val id = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = rootFolderId,
            defaultName = "devices",
            aliasNames = listOf("devices", "Devices")
        )
        cachedDevicesRootId = id
        return id
    }

    internal suspend fun ensureDeviceFolder(
        accessToken: String,
        rootFolderId: String,
        deviceId: String
    ): String {
        if (cachedDeviceFolderForId == deviceId && !cachedDeviceFolderId.isNullOrBlank()) {
            return cachedDeviceFolderId!!
        }
        val devicesRootId = ensureDevicesRootFolder(accessToken, rootFolderId)
        val id = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = devicesRootId,
            defaultName = deviceId,
            aliasNames = listOf(deviceId)
        )
        cachedDeviceFolderId = id
        cachedDeviceFolderForId = deviceId
        return id
    }

    internal suspend fun ensureDeviceTerminalFolder(
        accessToken: String,
        rootFolderId: String,
        deviceId: String
    ): String {
        if (cachedTerminalFolderForId == deviceId && !cachedTerminalFolderId.isNullOrBlank()) {
            return cachedTerminalFolderId!!
        }
        val deviceFolderId = ensureDeviceFolder(accessToken, rootFolderId, deviceId)
        val id = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = deviceFolderId,
            defaultName = "terminal",
            aliasNames = listOf("terminal", "Terminal")
        )
        cachedTerminalFolderId = id
        cachedTerminalFolderForId = deviceId
        return id
    }

    /**
     * バックグラウンドで端末一覧レジストリ（My digital record/devices/registry.json）を更新する。
     * Live Bridge の開始・停止・モード変更時に利用する。
     */
    fun syncRegistryAsync(
        context: Context,
        liveBridgeOnline: Boolean = TerminalBridgeService.isRunning,
        force: Boolean = false
    ) {
        val app = context.applicationContext
        bgScope.launch {
            runCatching {
                val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
                val rootFolderId = DriveRootResolver.getRootFolderId(app)
                if (webAppUrl.isBlank() || token.isBlank() || rootFolderId.isNullOrBlank()) {
                    return@runCatching
                }
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    syncRegistryIfNeeded(
                        context = app,
                        accessToken = session.accessToken,
                        rootFolderId = rootFolderId,
                        liveBridgeOnline = liveBridgeOnline,
                        screenAgentArmed = LunarScreenAgentService.isArmed,
                        force = force
                    )
                }
            }
        }
    }

    internal suspend fun syncRegistryIfNeeded(
        context: Context,
        accessToken: String,
        rootFolderId: String,
        liveBridgeOnline: Boolean = TerminalBridgeService.isRunning,
        screenAgentArmed: Boolean = LunarScreenAgentService.isArmed,
        force: Boolean = false
    ) {
        val app = context.applicationContext
        val deviceId = getDeviceId(app)
        val nickname = getDeviceNickname(app)
        val readOnly = TerminalBridgePrefs.isLiveReadOnly(app)
        val stateKey = "$deviceId|$nickname|$liveBridgeOnline|$screenAgentArmed|$readOnly"
        val nowMs = System.currentTimeMillis()
        if (!force && stateKey == lastRegistryStateKey && (nowMs - lastRegistrySyncMs) < REGISTRY_THROTTLE_MS) {
            return
        }

        val devicesRootId = ensureDevicesRootFolder(accessToken, rootFolderId)
        val files = runCatching {
            GoogleDriveClient.listFolderFilesDirect(accessToken, devicesRootId)
        }.getOrDefault(emptyMap())

        val rootObj = files[FILE_REGISTRY]?.let { existingId ->
            runCatching {
                val text = GoogleDriveClient.downloadFileTextDirect(accessToken, existingId)
                JSONObject(text)
            }.getOrNull()
        } ?: JSONObject()

        val devicesObj = rootObj.optJSONObject("devices") ?: JSONObject()
        val dm = app.resources.displayMetrics
        val entry = JSONObject()
            .put("deviceId", deviceId)
            .put("nickname", nickname)
            .put("role", getDeviceRole(app))
            .put("manufacturer", Build.MANUFACTURER.orEmpty())
            .put("model", Build.MODEL.orEmpty())
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("screenWidthPx", dm.widthPixels)
            .put("screenHeightPx", dm.heightPixels)
            .put("liveBridgeOnline", liveBridgeOnline)
            .put("screenAgentArmed", screenAgentArmed)
            .put("liveReadOnly", readOnly)
            .put("musicStorageMode", PersistentStorageResolver.getMode(app, StorageDataCategory.MUSIC).wireName)
            .put("visualStorageMode", PersistentStorageResolver.getMode(app, StorageDataCategory.VISUAL).wireName)
            .put("terminalPath", getDriveTerminalPathLabel(app))
            .put("profilePath", "${getDriveDevicePathLabel(app)}/$FILE_DEVICE_PROFILE")
            .put("wallpaperCropsPath", "${getDriveDevicePathLabel(app)}/$FILE_WALLPAPER_CROPS")
            .put("updatedAtMs", nowMs)

        devicesObj.put(deviceId, entry)
        rootObj.put("schemaVersion", 1)
        rootObj.put("updatedAtMs", nowMs)
        rootObj.put("devices", devicesObj)

        TerminalBridgeEngine.uploadOrOverwrite(
            accessToken = accessToken,
            folderId = devicesRootId,
            fileName = FILE_REGISTRY,
            mimeType = "application/json",
            bytes = rootObj.toString(2).toByteArray(Charsets.UTF_8)
        )
        lastRegistrySyncMs = nowMs
        lastRegistryStateKey = stateKey
    }

    /**
     * この端末専用の環境設定を JSON 化する。
     * APIキー・GASトークン・物理ボリュームID・content:// URI などの秘密情報や端末依存生パスは含めない。
     */
    fun exportLocalDeviceProfileJson(context: Context): JSONObject {
        val app = context.applicationContext
        val settingsPrefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val dm = app.resources.displayMetrics
        val nowMs = System.currentTimeMillis()
        val threeJsCfg = ThreeJsPowerStore.loadConfig(app)

        val deviceObj = JSONObject()
            .put("deviceId", getDeviceId(app))
            .put("nickname", getDeviceNickname(app))
            .put("role", getDeviceRole(app))
            .put("manufacturer", Build.MANUFACTURER.orEmpty())
            .put("model", Build.MODEL.orEmpty())
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("screenWidthPx", dm.widthPixels)
            .put("screenHeightPx", dm.heightPixels)

        val storageObj = JSONObject()
            .put("musicStorageMode", PersistentStorageResolver.getMode(app, StorageDataCategory.MUSIC).wireName)
            .put("visualStorageMode", PersistentStorageResolver.getMode(app, StorageDataCategory.VISUAL).wireName)
            .put(
                "thumbnailCacheLocation",
                ThumbnailStoragePolicy.locationOf(
                    settingsPrefs.getString(ThumbnailStoragePolicy.PREF_LOCATION, null)
                ).name
            )
            .put(
                "thumbnailCacheCapacityBytes",
                ThumbnailStoragePolicy.capacityBytes(
                    settingsPrefs.getLong(ThumbnailStoragePolicy.PREF_CAPACITY_BYTES, 0L)
                )
            )
            .put(
                "thumbnailQuality",
                ThumbnailQualityPolicy.qualityOf(
                    settingsPrefs.getString(ThumbnailQualityPolicy.PREF_QUALITY, null)
                ).name
            )
            .put(
                "thumbnailSteps",
                settingsPrefs.getInt(
                    ThumbnailQualityPolicy.PREF_STEPS,
                    ThumbnailQualityPolicy.STEPS_FOLLOW_QUALITY
                )
            )

        val bridgeObj = JSONObject()
            .put("liveReadOnly", TerminalBridgePrefs.isLiveReadOnly(app))
            .put("liveBindAll", TerminalBridgePrefs.isBindAllInterfaces(app))

        val threeJsObj = JSONObject()
            .put("backgroundMode", threeJsCfg.backgroundMode.name)
            .put("idlePurgeDelay", threeJsCfg.idlePurgeDelay.name)
            .put("screenOffPolicy", threeJsCfg.screenOffPolicy.name)
            .put("frameRateCap", threeJsCfg.frameRateCap.name)
            .put("resolutionTier", threeJsCfg.resolutionTier.name)
            .put("gpuQuality", threeJsCfg.gpuQuality.name)
            .put("homeIdleMode", threeJsCfg.homeIdleMode.name)
            .put("systemEcoGuard", threeJsCfg.systemEcoGuard.name)

        return JSONObject()
            .put("schemaVersion", 1)
            .put("updatedAtMs", nowMs)
            .put("device", deviceObj)
            .put("storage", storageObj)
            .put("terminalBridge", bridgeObj)
            .put("threeJsPower", threeJsObj)
    }

    /**
     * 端末別環境設定 JSON をこの端末へ適用する。
     */
    fun applyDeviceProfileJson(context: Context, root: JSONObject): Int {
        val app = context.applicationContext
        var appliedSections = 0

        root.optJSONObject("device")?.let { dev ->
            val nick = dev.optString("nickname", "").trim()
            if (nick.isNotBlank()) {
                setDeviceNickname(app, nick)
            }
            appliedSections++
        }

        root.optJSONObject("storage")?.let { st ->
            val musicMode = StorageLocationMode.fromWire(st.optString("musicStorageMode", null))
            val visualMode = StorageLocationMode.fromWire(st.optString("visualStorageMode", null))
            PersistentStorageResolver.setMode(app, StorageDataCategory.MUSIC, musicMode, persistToExternal = false)
            PersistentStorageResolver.setMode(app, StorageDataCategory.VISUAL, visualMode, persistToExternal = true)

            val settingsPrefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val loc = ThumbnailStoragePolicy.locationOf(st.optString("thumbnailCacheLocation", null))
            val cap = ThumbnailStoragePolicy.capacityBytes(st.optLong("thumbnailCacheCapacityBytes", 0L))
            val qual = ThumbnailQualityPolicy.qualityOf(st.optString("thumbnailQuality", null))
            val steps = st.optInt("thumbnailSteps", ThumbnailQualityPolicy.STEPS_FOLLOW_QUALITY)
            settingsPrefs.edit()
                .putString(ThumbnailStoragePolicy.PREF_LOCATION, loc.name)
                .putLong(ThumbnailStoragePolicy.PREF_CAPACITY_BYTES, cap)
                .putString(ThumbnailQualityPolicy.PREF_QUALITY, qual.name)
                .putInt(ThumbnailQualityPolicy.PREF_STEPS, steps)
                .apply()
            appliedSections++
        }

        root.optJSONObject("terminalBridge")?.let { br ->
            if (br.has("liveReadOnly")) {
                TerminalBridgePrefs.setLiveReadOnly(app, br.optBoolean("liveReadOnly", true))
            }
            if (br.has("liveBindAll")) {
                TerminalBridgePrefs.setBindAllInterfaces(app, br.optBoolean("liveBindAll", true))
            }
            appliedSections++
        }

        root.optJSONObject("threeJsPower")?.let { tp ->
            val cfg = ThreeJsPowerConfig(
                backgroundMode = ThreeJsBackgroundMode.fromStored(tp.optString("backgroundMode", null)),
                idlePurgeDelay = ThreeJsIdlePurgeDelay.fromStored(tp.optString("idlePurgeDelay", null)),
                screenOffPolicy = ThreeJsScreenOffPolicy.fromStored(tp.optString("screenOffPolicy", null)),
                frameRateCap = ThreeJsFrameRateCap.fromStored(tp.optString("frameRateCap", null)),
                resolutionTier = ThreeJsResolutionTier.fromStored(tp.optString("resolutionTier", null)),
                gpuQuality = ThreeJsGpuQuality.fromStored(tp.optString("gpuQuality", null)),
                homeIdleMode = ThreeJsHomeIdleMode.fromStored(tp.optString("homeIdleMode", null)),
                systemEcoGuard = ThreeJsSystemEcoGuard.fromStored(tp.optString("systemEcoGuard", null))
            )
            ThreeJsPowerStore.saveConfig(app, cfg)
            appliedSections++
        }

        return appliedSections
    }

    internal fun canonicalCropKey(uri: Uri): String {
        val rawSeg = runCatching { uri.lastPathSegment }.getOrNull().orEmpty()
        val fromSeg = rawSeg.substringAfterLast('/').substringAfterLast(':').trim()
        if (fromSeg.isNotBlank()) return fromSeg
        val rawStr = uri.toString().substringBefore('?').substringBefore('#')
        return Uri.decode(rawStr).substringAfterLast('/').substringAfterLast(':').trim()
    }

    /**
     * この端末の壁紙クロップ座標だけを抽出した JSON を生成する。
     * My digital record/devices/<deviceId>/wallpaper_crops.json に保存され、他端末と干渉しない。
     */
    fun exportLocalWallpaperCropsJson(context: Context): JSONObject {
        val app = context.applicationContext
        if (!DataManager.isLoaded) {
            DataManager.loadData(app)
        }
        val dm = app.resources.displayMetrics
        val cropsObj = JSONObject()
        var count = 0
        for (entry in DataManager.allImages.toList()) {
            val crop = entry.cropRect ?: continue
            val key = canonicalCropKey(entry.uri)
            if (key.isBlank()) continue
            cropsObj.put(
                key,
                JSONArray().apply {
                    put(crop.left.toDouble())
                    put(crop.top.toDouble())
                    put(crop.right.toDouble())
                    put(crop.bottom.toDouble())
                }
            )
            count++
        }
        return JSONObject()
            .put("schemaVersion", 1)
            .put("updatedAtMs", System.currentTimeMillis())
            .put("deviceId", getDeviceId(app))
            .put("nickname", getDeviceNickname(app))
            .put("role", getDeviceRole(app))
            .put("screenWidthPx", dm.widthPixels)
            .put("screenHeightPx", dm.heightPixels)
            .put("count", count)
            .put("crops", cropsObj)
    }

    /**
     * 端末専用の壁紙クロップ JSON をこの端末の DataManager.allImages へ適用する。
     */
    fun applyWallpaperCropsJson(
        context: Context,
        root: JSONObject,
        overwriteExisting: Boolean = true
    ): Int {
        val app = context.applicationContext
        val cropsObj = root.optJSONObject("crops") ?: return 0
        if (!DataManager.isLoaded) {
            DataManager.loadData(app)
        }
        val exactMap = HashMap<String, RectF>()
        val lowerMap = HashMap<String, RectF>()
        val keys = cropsObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val arr = cropsObj.optJSONArray(key) ?: continue
            if (arr.length() != 4) continue
            val rect = RectF(
                arr.optDouble(0, 0.0).toFloat(),
                arr.optDouble(1, 0.0).toFloat(),
                arr.optDouble(2, 1.0).toFloat(),
                arr.optDouble(3, 1.0).toFloat()
            )
            exactMap[key] = rect
            lowerMap[key.lowercase(Locale.US)] = rect
        }
        if (exactMap.isEmpty()) return 0

        var applied = 0
        for (entry in DataManager.allImages) {
            if (!overwriteExisting && entry.cropRect != null) continue
            val key = canonicalCropKey(entry.uri)
            if (key.isBlank()) continue
            val matched = exactMap[key] ?: lowerMap[key.lowercase(Locale.US)] ?: continue
            val cur = entry.cropRect
            val same = cur != null &&
                kotlin.math.abs(cur.left - matched.left) < 0.0005f &&
                kotlin.math.abs(cur.top - matched.top) < 0.0005f &&
                kotlin.math.abs(cur.right - matched.right) < 0.0005f &&
                kotlin.math.abs(cur.bottom - matched.bottom) < 0.0005f
            if (!same) {
                entry.cropRect = RectF(matched)
                applied++
            }
        }
        if (applied > 0) {
            DataManager.saveData(app, createBackup = false)
        }
        return applied
    }

    internal suspend fun uploadWallpaperCropsDirect(
        context: Context,
        accessToken: String,
        rootFolderId: String
    ): Int {
        val app = context.applicationContext
        val deviceId = getDeviceId(app)
        val cropsJson = exportLocalWallpaperCropsJson(app)
        val count = cropsJson.optInt("count", 0)
        val bytes = cropsJson.toString(2).toByteArray(Charsets.UTF_8)
        val deviceFolderId = ensureDeviceFolder(accessToken, rootFolderId, deviceId)
        TerminalBridgeEngine.uploadOrOverwrite(
            accessToken = accessToken,
            folderId = deviceFolderId,
            fileName = FILE_WALLPAPER_CROPS,
            mimeType = "application/json",
            bytes = bytes
        )
        return count
    }

    internal suspend fun restoreWallpaperCropsDirect(
        context: Context,
        accessToken: String,
        rootFolderId: String,
        overwriteExisting: Boolean = true
    ): Int {
        val app = context.applicationContext
        val deviceId = getDeviceId(app)
        val deviceFolderId = ensureDeviceFolder(accessToken, rootFolderId, deviceId)
        val files = GoogleDriveClient.listFolderFilesDirect(accessToken, deviceFolderId)
        val fileId = files[FILE_WALLPAPER_CROPS] ?: return 0
        val text = GoogleDriveClient.downloadFileTextDirect(accessToken, fileId)
        if (text.isBlank()) return 0
        return applyWallpaperCropsJson(app, JSONObject(text), overwriteExisting = overwriteExisting)
    }

    /**
     * クロップ編集直後にバックグラウンドでこの端末専用の wallpaper_crops.json を Drive へ同期する。
     */
    fun syncWallpaperCropsAsync(context: Context) {
        val app = context.applicationContext
        bgScope.launch {
            runCatching {
                val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
                if (webAppUrl.isBlank() || token.isBlank()) return@runCatching
                val rootFolderId = DriveRootResolver.getRootFolderId(app) ?: return@runCatching
                DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
                    uploadWallpaperCropsDirect(app, session.accessToken, rootFolderId)
                }
            }
        }
    }

    suspend fun uploadDeviceProfile(context: Context): DeviceProfileSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定が未設定です。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record フォルダが未設定です。")
        val deviceId = getDeviceId(app)
        val profileJson = exportLocalDeviceProfileJson(app)
        val bytes = profileJson.toString(2).toByteArray(Charsets.UTF_8)
        val pathLabel = "${getDriveDevicePathLabel(app)}/$FILE_DEVICE_PROFILE"

        var savedCropsCount = 0
        DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val deviceFolderId = ensureDeviceFolder(session.accessToken, rootFolderId, deviceId)
            TerminalBridgeEngine.uploadOrOverwrite(
                accessToken = session.accessToken,
                folderId = deviceFolderId,
                fileName = FILE_DEVICE_PROFILE,
                mimeType = "application/json",
                bytes = bytes
            )
            savedCropsCount = runCatching {
                uploadWallpaperCropsDirect(app, session.accessToken, rootFolderId)
            }.getOrDefault(0)
            syncRegistryIfNeeded(
                context = app,
                accessToken = session.accessToken,
                rootFolderId = rootFolderId,
                liveBridgeOnline = TerminalBridgeService.isRunning,
                screenAgentArmed = LunarScreenAgentService.isArmed,
                force = true
            )
        }

        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_PROFILE_SYNC_MS, System.currentTimeMillis())
            .apply()

        DeviceProfileSyncResult(
            ok = true,
            drivePath = pathLabel,
            message = "この端末の設定と壁紙クロップ（${savedCropsCount}件）を ${getDriveDevicePathLabel(app)} へ保存しました"
        )
    }

    suspend fun restoreDeviceProfile(context: Context): DeviceProfileSyncResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(app)
        if (webAppUrl.isBlank() || token.isBlank()) {
            throw IOException("Google Drive 同期設定が未設定です。")
        }
        val rootFolderId = DriveRootResolver.getRootFolderId(app)
            ?: throw IOException("My digital record フォルダが未設定です。")
        val deviceId = getDeviceId(app)
        val pathLabel = "${getDriveDevicePathLabel(app)}/$FILE_DEVICE_PROFILE"

        val (jsonText, cropsText) = DriveSessionCache.withValidSession(app, webAppUrl, token) { session ->
            val deviceFolderId = ensureDeviceFolder(session.accessToken, rootFolderId, deviceId)
            val files = GoogleDriveClient.listFolderFilesDirect(session.accessToken, deviceFolderId)
            val profileText = files[FILE_DEVICE_PROFILE]?.let { fileId ->
                GoogleDriveClient.downloadFileTextDirect(session.accessToken, fileId)
            }
            val cropText = files[FILE_WALLPAPER_CROPS]?.let { fileId ->
                runCatching { GoogleDriveClient.downloadFileTextDirect(session.accessToken, fileId) }.getOrNull()
            }
            profileText to cropText
        }

        if (jsonText.isNullOrBlank() && cropsText.isNullOrBlank()) {
            return@withContext DeviceProfileSyncResult(
                ok = false,
                drivePath = pathLabel,
                message = "Drive にこの端末用の保存ファイル（$pathLabel）がまだありません"
            )
        }

        val sections = if (!jsonText.isNullOrBlank()) {
            applyDeviceProfileJson(app, JSONObject(jsonText))
        } else {
            0
        }
        val restoredCrops = if (!cropsText.isNullOrBlank()) {
            runCatching { applyWallpaperCropsJson(app, JSONObject(cropsText), overwriteExisting = true) }.getOrDefault(0)
        } else {
            0
        }
        DeviceProfileSyncResult(
            ok = true,
            drivePath = pathLabel,
            message = "この端末の設定（${sections}カテゴリ）と壁紙クロップ（${restoredCrops}件）を Drive から復元しました"
        )
    }

    /**
     * 設定画面および Terminal 画面から開ける「この端末の設定・マルチ端末分離」ダイアログ。
     */
    fun showDeviceSettingsDialog(context: Context, onChanged: (() -> Unit)? = null) {
        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(14), px(20), px(12))
        }

        fun makeCard(): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(COLOR_CARD_BG)
                setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding(px(14), px(12), px(14), px(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(12) }
        }

        // 1. 端末識別＆ニックネームカード
        val idCard = makeCard()
        idCard.addView(TextView(context).apply {
            text = "この端末の識別情報"
            textSize = 14f
            setTextColor(COLOR_ACCENT_BLUE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })

        val dm = context.resources.displayMetrics
        val infoView = TextView(context).apply {
            text = "種別: ${getDeviceRoleJapanese(context)}  /  機種: ${Build.MANUFACTURER} ${Build.MODEL}\n" +
                "解像度: ${dm.widthPixels} × ${dm.heightPixels}  /  端末ID: ${getDeviceId(context)}\n" +
                "専用中継フォルダ:\n${getDriveTerminalPathLabel(context)}"
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, px(6), 0, px(10))
        }
        idCard.addView(infoView)

        idCard.addView(TextView(context).apply {
            text = "端末のニックネーム（スマホ / タブレットなどの呼び名）"
            textSize = 12f
            setTextColor(COLOR_TEXT_PRIMARY)
            setPadding(0, 0, 0, px(4))
        })

        val etNickname = EditText(context).apply {
            setText(getDeviceNickname(context))
            hint = "例: メインスマホ / タブレット"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            setTextColor(COLOR_TEXT_PRIMARY)
            setHintTextColor(COLOR_TEXT_SECONDARY)
            background = GradientDrawable().apply {
                cornerRadius = 10 * dp
                setColor(COLOR_ELEVATED_BG)
                setStroke(px(1).coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding(px(12), px(10), px(12), px(10))
        }
        idCard.addView(etNickname)

        val btnSaveName = MaterialButton(context).apply {
            text = "ニックネームを保存して Drive 登録を更新"
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10) }
        }
        idCard.addView(btnSaveName)
        root.addView(idCard)

        // 2. この端末専用の環境設定カード
        val settingsCard = makeCard()
        settingsCard.addView(TextView(context).apply {
            text = "端末ごとに分離して管理される設定"
            textSize = 14f
            setTextColor(COLOR_ACCENT_GREEN)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })

        val summaryView = TextView(context).apply {
            textSize = 12f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, px(6), 0, px(10))
        }

        fun refreshSummary() {
            val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val thumbLoc = ThumbnailStoragePolicy.locationOf(prefs.getString(ThumbnailStoragePolicy.PREF_LOCATION, null))
            val thumbLocLabel = if (thumbLoc == ThumbnailStoragePolicy.Location.SD_CARD) "SDカード" else "本体"
            val thumbQual = ThumbnailQualityPolicy.qualityOf(prefs.getString(ThumbnailQualityPolicy.PREF_QUALITY, null)).label
            val bridgeMode = if (TerminalBridgePrefs.isLiveReadOnly(context)) "読み取り専用" else "安全退避を許可"
            summaryView.text = "• 保存先: ${PersistentStorageResolver.buildShortSummary(context)}\n" +
                "• サムネイル: $thumbLocLabel / 画質: $thumbQual\n" +
                "• Live Bridge: $bridgeMode\n" +
                "• 3D壁紙省電力: ${ThreeJsPowerStore.buildSummaryText(context)}\n" +
                "• 壁紙クロップ: ${DataManager.allImages.count { it.cropRect != null }}枚（端末別ファイルへ分離保存）\n" +
                "※ これらは共通バックアップとは分離され、他端末の設定やクロップ位置を上書きしません。"
        }
        refreshSummary()
        settingsCard.addView(summaryView)

        val btnStorage = MaterialButton(context).apply {
            text = "音楽 / イラストの保存先（本体 / SD）を変更"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
        }
        val btnUploadProfile = MaterialButton(context).apply {
            text = "この端末の設定を Drive へ保存"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
        }
        val btnRestoreProfile = MaterialButton(context).apply {
            text = "Drive からこの端末の設定を復元"
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        settingsCard.addView(btnStorage)
        settingsCard.addView(btnUploadProfile)
        settingsCard.addView(btnRestoreProfile)
        root.addView(settingsCard)

        val scroll = ScrollView(context).apply { addView(root) }
        val dialog: Dialog = MaterialAlertDialogBuilder(context)
            .setTitle("この端末の設定・マルチ端末分離")
            .setView(scroll)
            .setNegativeButton("閉じる", null)
            .create()

        btnSaveName.setOnClickListener {
            setDeviceNickname(context, etNickname.text?.toString().orEmpty())
            syncRegistryAsync(context, force = true)
            Toast.makeText(context, "端末名を「${getDeviceNickname(context)}」に更新しました", Toast.LENGTH_SHORT).show()
            onChanged?.invoke()
        }

        btnStorage.setOnClickListener {
            PersistentStorageResolver.showSettingsDialog(context) {
                refreshSummary()
                syncRegistryAsync(context, force = true)
                onChanged?.invoke()
            }
        }

        btnUploadProfile.setOnClickListener {
            setDeviceNickname(context, etNickname.text?.toString().orEmpty())
            btnUploadProfile.isEnabled = false
            btnUploadProfile.text = "Drive へ保存中..."
            bgScope.launch {
                val res = runCatching { uploadDeviceProfile(context) }
                withContext(Dispatchers.Main) {
                    btnUploadProfile.isEnabled = true
                    btnUploadProfile.text = "この端末の設定を Drive へ保存"
                    res.onSuccess {
                        Toast.makeText(context, it.message, Toast.LENGTH_LONG).show()
                        onChanged?.invoke()
                    }.onFailure { err ->
                        Toast.makeText(context, "保存失敗: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        btnRestoreProfile.setOnClickListener {
            btnRestoreProfile.isEnabled = false
            btnRestoreProfile.text = "Drive から復元中..."
            bgScope.launch {
                val res = runCatching { restoreDeviceProfile(context) }
                withContext(Dispatchers.Main) {
                    btnRestoreProfile.isEnabled = true
                    btnRestoreProfile.text = "Drive からこの端末の設定を復元"
                    res.onSuccess {
                        etNickname.setText(getDeviceNickname(context))
                        refreshSummary()
                        Toast.makeText(context, it.message, Toast.LENGTH_LONG).show()
                        onChanged?.invoke()
                    }.onFailure { err ->
                        Toast.makeText(context, "復元失敗: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        dialog.show()
    }

    private fun sanitizeSlug(raw: String): String =
        raw.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')

    private fun readPersistedDeviceId(context: Context): String? {
        if (!PersistentStorageResolver.hasAllFilesAccess()) return null
        val candidates = listOfNotNull(
            File(File(PersistentStorageResolver.internalBaseDir(), DIR_CONFIG), FILE_DEVICE_ID),
            PersistentStorageResolver.sdCardBaseDir(context)?.let { File(File(it, DIR_CONFIG), FILE_DEVICE_ID) }
        )
        for (file in candidates) {
            if (file.isFile) {
                val text = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrNull()
                if (!text.isNullOrBlank() && text.matches(Regex("[a-z0-9_-]{3,40}"))) {
                    return text
                }
            }
        }
        return null
    }

    private fun persistDeviceIdToStorage(context: Context, deviceId: String) {
        if (!PersistentStorageResolver.hasAllFilesAccess()) return
        val targets = listOfNotNull(
            File(File(PersistentStorageResolver.internalBaseDir(), DIR_CONFIG), FILE_DEVICE_ID),
            PersistentStorageResolver.sdCardBaseDir(context)?.let { File(File(it, DIR_CONFIG), FILE_DEVICE_ID) }
        )
        for (target in targets) {
            runCatching {
                target.parentFile?.mkdirs()
                AtomicFiles.writeUtf8(target, deviceId)
            }
        }
    }
}
