package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class WallpaperLayoutTarget {
    HOME,
    LOCK
}

enum class MusicBackgroundStyle(val key: String, val label: String) {
    SOLID("solid", "Solid Color"),
    FLUID_GRADIENT("fluid_gradient", "Fluid Gradient");

    companion object {
        fun fromKey(raw: String?): MusicBackgroundStyle {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.key.equals(clean, ignoreCase = true) } ?: SOLID
        }
    }
}

data class MusicWallpaperLayout(
    val id: String,
    val name: String,
    val artScale: Float = 0.72f,
    val artCenterX: Float = 0.50f,
    val artCenterY: Float = 0.37f,
    val cornerRadiusDp: Float = 6f,
    val artShadowAlpha: Float = 0.33f,
    val artShadowOffsetX: Float = 0.004f,
    val artShadowOffsetY: Float = 0.012f,
    val controlsCenterX: Float = 0.50f,
    val controlsY: Float = 0.875f,
    val controlsMarginX: Float = 0.15f,
    val paletteX: Float = 0.50f,
    val paletteY: Float = 0.105f,
    val showPaletteIcon: Boolean = true,
    val showVisualizer: Boolean = true,
    val visualizerHeight: Float = 1.0f,
    val backgroundStyle: MusicBackgroundStyle = MusicBackgroundStyle.SOLID,
    val sfxPlayPause: MusicTapSound = MusicTapSound.NONE,
    val sfxPrevNext: MusicTapSound = MusicTapSound.NONE,
    val sfxMode: MusicTapSound = MusicTapSound.NONE,
    val sfxQueue: MusicTapSound = MusicTapSound.NONE,
    val sfxQueueItem: MusicTapSound = MusicTapSound.NONE,
    val sfxPalette: MusicTapSound = MusicTapSound.NONE,
    val sfxVolume: Float = 0.85f
) {
    companion object {
        val DEFAULT_VALUES = MusicWallpaperLayout(id = "defaults", name = "Default")

        /** 2つのレイアウト間を補間係数 t (0f..1f) で滑らかに補間する */
        fun lerp(from: MusicWallpaperLayout, to: MusicWallpaperLayout, t: Float): MusicWallpaperLayout {
            val f = t.coerceIn(0f, 1f)
            if (f <= 0f) {
                return from
            }
            if (f >= 1f) {
                return to
            }
            return from.copy(
                artScale = lerpFloat(from.artScale, to.artScale, f),
                artCenterX = lerpFloat(from.artCenterX, to.artCenterX, f),
                artCenterY = lerpFloat(from.artCenterY, to.artCenterY, f),
                cornerRadiusDp = lerpFloat(from.cornerRadiusDp, to.cornerRadiusDp, f),
                artShadowAlpha = lerpFloat(from.artShadowAlpha, to.artShadowAlpha, f),
                artShadowOffsetX = lerpFloat(from.artShadowOffsetX, to.artShadowOffsetX, f),
                artShadowOffsetY = lerpFloat(from.artShadowOffsetY, to.artShadowOffsetY, f),
                controlsCenterX = lerpFloat(from.controlsCenterX, to.controlsCenterX, f),
                controlsY = lerpFloat(from.controlsY, to.controlsY, f),
                controlsMarginX = lerpFloat(from.controlsMarginX, to.controlsMarginX, f),
                paletteX = lerpFloat(from.paletteX, to.paletteX, f),
                paletteY = lerpFloat(from.paletteY, to.paletteY, f),
                showPaletteIcon = if (f < 0.5f) from.showPaletteIcon else to.showPaletteIcon,
                showVisualizer = from.showVisualizer || to.showVisualizer,
                visualizerHeight = lerpFloat(from.visualizerHeight, to.visualizerHeight, f),
                backgroundStyle = if (f < 0.5f) from.backgroundStyle else to.backgroundStyle
            )
        }

        private fun lerpFloat(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    }
}

/**
 * ミュージック壁紙プレイヤーのホーム画面用・ロック画面用の配置設定と
 * プリセット一覧を永続化するストア。
 */
internal object MusicWallpaperLayoutStore {

    private const val PREFS_NAME = "music_wallpaper_layout_prefs"
    private const val KEY_PRESETS = "layout_presets_json"
    private const val KEY_ACTIVE_HOME_ID = "active_layout_preset_id"
    private const val KEY_ACTIVE_LOCK_ID = "active_lock_layout_preset_id"

    private const val ID_DEFAULT = "preset_default_icon_safe"
    private const val ID_CLASSIC = "preset_classic_poster"
    private const val ID_COMPACT_TOP = "preset_compact_top"
    private const val ID_LOCK_DEFAULT = "preset_lock_default"

    private val lock = Any()
    private var loaded = false
    private var cachedPresets: List<MusicWallpaperLayout> = defaultPresets()

    private val _activeLayout = MutableStateFlow(cachedPresets.first())
    val activeLayout: StateFlow<MusicWallpaperLayout> = _activeLayout.asStateFlow()

    private val _activeLockLayout = MutableStateFlow(cachedPresets.last())
    val activeLockLayout: StateFlow<MusicWallpaperLayout> = _activeLockLayout.asStateFlow()

    private val _unlockEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val unlockEvents: SharedFlow<Unit> = _unlockEvents.asSharedFlow()

    fun notifyDeviceUnlocked() {
        _unlockEvents.tryEmit(Unit)
    }

    fun ensureLoaded(context: Context) {
        synchronized(lock) {
            if (loaded) {
                return
            }
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PRESETS, null)
            val parsed = if (raw.isNullOrBlank()) emptyList() else parsePresets(raw)
            cachedPresets = if (parsed.isNotEmpty()) parsed else defaultPresets()

            // 既存ユーザーにもロック画面用プリセットが無ければ1つ自動追加しておく
            if (cachedPresets.none { it.id == ID_LOCK_DEFAULT } && !prefs.contains(KEY_ACTIVE_LOCK_ID)) {
                cachedPresets = cachedPresets + defaultLockPreset()
            }

            val homeId = prefs.getString(KEY_ACTIVE_HOME_ID, ID_DEFAULT)
            val homeLayout = cachedPresets.firstOrNull { it.id == homeId } ?: cachedPresets.first()
            _activeLayout.value = homeLayout

            val lockId = prefs.getString(KEY_ACTIVE_LOCK_ID, ID_LOCK_DEFAULT)
            val lockLayout = cachedPresets.firstOrNull { it.id == lockId }
                ?: cachedPresets.firstOrNull { it.id == ID_LOCK_DEFAULT }
                ?: homeLayout
            _activeLockLayout.value = lockLayout
            loaded = true
        }
    }

    fun getPresets(context: Context): List<MusicWallpaperLayout> {
        ensureLoaded(context)
        return synchronized(lock) { cachedPresets.toList() }
    }

    fun getActiveLayout(context: Context, target: WallpaperLayoutTarget): MusicWallpaperLayout {
        ensureLoaded(context)
        return when (target) {
            WallpaperLayoutTarget.HOME -> _activeLayout.value
            WallpaperLayoutTarget.LOCK -> _activeLockLayout.value
        }
    }

    fun selectPreset(
        context: Context,
        presetId: String,
        target: WallpaperLayoutTarget = WallpaperLayoutTarget.HOME
    ): MusicWallpaperLayout {
        ensureLoaded(context)
        return synchronized(lock) {
            val found = cachedPresets.firstOrNull { it.id == presetId } ?: cachedPresets.first()
            setTargetFlowLocked(target, found)
            persist(context, cachedPresets, _activeLayout.value.id, _activeLockLayout.value.id)
            found
        }
    }

    fun saveLayoutToPreset(
        context: Context,
        layout: MusicWallpaperLayout,
        target: WallpaperLayoutTarget = WallpaperLayoutTarget.HOME
    ): List<MusicWallpaperLayout> {
        ensureLoaded(context)
        return synchronized(lock) {
            val updated = cachedPresets.map { if (it.id == layout.id) layout else it }
            cachedPresets = updated
            if (_activeLayout.value.id == layout.id) {
                _activeLayout.value = layout
            }
            if (_activeLockLayout.value.id == layout.id) {
                _activeLockLayout.value = layout
            }
            setTargetFlowLocked(target, layout)
            persist(context, updated, _activeLayout.value.id, _activeLockLayout.value.id)
            updated
        }
    }

    fun addPreset(
        context: Context,
        name: String,
        base: MusicWallpaperLayout,
        target: WallpaperLayoutTarget = WallpaperLayoutTarget.HOME
    ): MusicWallpaperLayout {
        ensureLoaded(context)
        return synchronized(lock) {
            val created = base.copy(
                id = UUID.randomUUID().toString(),
                name = name.trim().ifBlank { "Preset ${cachedPresets.size + 1}" }
            )
            cachedPresets = cachedPresets + created
            setTargetFlowLocked(target, created)
            persist(context, cachedPresets, _activeLayout.value.id, _activeLockLayout.value.id)
            created
        }
    }

    fun deletePreset(
        context: Context,
        presetId: String,
        target: WallpaperLayoutTarget = WallpaperLayoutTarget.HOME
    ): List<MusicWallpaperLayout> {
        ensureLoaded(context)
        return synchronized(lock) {
            val remaining = cachedPresets.filterNot { it.id == presetId }
            cachedPresets = if (remaining.isEmpty()) defaultPresets() else remaining
            if (_activeLayout.value.id == presetId) {
                _activeLayout.value = cachedPresets.first()
            }
            if (_activeLockLayout.value.id == presetId) {
                _activeLockLayout.value = cachedPresets.firstOrNull { it.id == ID_LOCK_DEFAULT }
                    ?: cachedPresets.first()
            }
            persist(context, cachedPresets, _activeLayout.value.id, _activeLockLayout.value.id)
            cachedPresets
        }
    }

    private fun setTargetFlowLocked(target: WallpaperLayoutTarget, layout: MusicWallpaperLayout) {
        when (target) {
            WallpaperLayoutTarget.HOME -> _activeLayout.value = layout
            WallpaperLayoutTarget.LOCK -> _activeLockLayout.value = layout
        }
    }

    private fun defaultLockPreset(): MusicWallpaperLayout = MusicWallpaperLayout(
        id = ID_LOCK_DEFAULT,
        name = "Lock Screen",
        artScale = 0.68f,
        artCenterX = 0.50f,
        artCenterY = 0.46f,
        cornerRadiusDp = 12f,
        controlsCenterX = 0.50f,
        controlsY = 0.85f,
        controlsMarginX = 0.14f,
        paletteX = 0.50f,
        paletteY = 0.105f,
        showPaletteIcon = false,
        showVisualizer = true,
        visualizerHeight = 1.0f
    )

    private fun defaultPresets(): List<MusicWallpaperLayout> = listOf(
        MusicWallpaperLayout(
            id = ID_DEFAULT,
            name = "Default",
            artScale = 0.72f,
            artCenterY = 0.37f,
            cornerRadiusDp = 6f,
            controlsY = 0.875f,
            controlsMarginX = 0.15f,
            paletteX = 0.50f,
            paletteY = 0.105f,
            showPaletteIcon = true,
            showVisualizer = true,
            visualizerHeight = 1.0f
        ),
        MusicWallpaperLayout(
            id = ID_CLASSIC,
            name = "Classic Poster",
            artScale = 0.84f,
            artCenterY = 0.45f,
            cornerRadiusDp = 5f,
            controlsY = 0.84f,
            controlsMarginX = 0.12f,
            paletteX = 0.50f,
            paletteY = 0.095f,
            showPaletteIcon = true,
            showVisualizer = true,
            visualizerHeight = 1.1f
        ),
        MusicWallpaperLayout(
            id = ID_COMPACT_TOP,
            name = "Compact Top",
            artScale = 0.58f,
            artCenterY = 0.28f,
            cornerRadiusDp = 10f,
            controlsY = 0.89f,
            controlsMarginX = 0.17f,
            paletteX = 0.50f,
            paletteY = 0.085f,
            showPaletteIcon = true,
            showVisualizer = true,
            visualizerHeight = 0.9f
        ),
        defaultLockPreset()
    )

    private fun persist(
        context: Context,
        presets: List<MusicWallpaperLayout>,
        activeHomeId: String,
        activeLockId: String
    ) {
        val arr = JSONArray()
        for (p in presets) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("artScale", p.artScale.toDouble())
                    .put("artCenterX", p.artCenterX.toDouble())
                    .put("artCenterY", p.artCenterY.toDouble())
                    .put("cornerRadiusDp", p.cornerRadiusDp.toDouble())
                    .put("artShadowAlpha", p.artShadowAlpha.toDouble())
                    .put("artShadowOffsetX", p.artShadowOffsetX.toDouble())
                    .put("artShadowOffsetY", p.artShadowOffsetY.toDouble())
                    .put("controlsCenterX", p.controlsCenterX.toDouble())
                    .put("controlsY", p.controlsY.toDouble())
                    .put("controlsMarginX", p.controlsMarginX.toDouble())
                    .put("paletteX", p.paletteX.toDouble())
                    .put("paletteY", p.paletteY.toDouble())
                    .put("showPaletteIcon", p.showPaletteIcon)
                    .put("showVisualizer", p.showVisualizer)
                    .put("visualizerHeight", p.visualizerHeight.toDouble())
                    .put("backgroundStyle", p.backgroundStyle.key)
                    .put("sfxPlayPause", p.sfxPlayPause.key)
                    .put("sfxPrevNext", p.sfxPrevNext.key)
                    .put("sfxMode", p.sfxMode.key)
                    .put("sfxQueue", p.sfxQueue.key)
                    .put("sfxQueueItem", p.sfxQueueItem.key)
                    .put("sfxPalette", p.sfxPalette.key)
                    .put("sfxVolume", p.sfxVolume.toDouble())
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESETS, arr.toString())
            .putString(KEY_ACTIVE_HOME_ID, activeHomeId)
            .putString(KEY_ACTIVE_LOCK_ID, activeLockId)
            .apply()
    }

    private fun parsePresets(raw: String): List<MusicWallpaperLayout> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val list = ArrayList<MusicWallpaperLayout>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) {
                continue
            }
            list.add(
                MusicWallpaperLayout(
                    id = id,
                    name = name,
                    artScale = o.optDouble("artScale", 0.72).toFloat().coerceIn(0.40f, 0.96f),
                    artCenterX = o.optDouble("artCenterX", 0.50).toFloat().coerceIn(0.15f, 0.85f),
                    artCenterY = o.optDouble("artCenterY", 0.37).toFloat().coerceIn(0.18f, 0.75f),
                    cornerRadiusDp = o.optDouble("cornerRadiusDp", 6.0).toFloat().coerceIn(0f, 32f),
                    artShadowAlpha = o.optDouble("artShadowAlpha", 0.33).toFloat().coerceIn(0f, 0.85f),
                    artShadowOffsetX = o.optDouble("artShadowOffsetX", 0.004).toFloat().coerceIn(-0.04f, 0.04f),
                    artShadowOffsetY = o.optDouble("artShadowOffsetY", 0.012).toFloat().coerceIn(-0.04f, 0.04f),
                    controlsCenterX = o.optDouble("controlsCenterX", 0.50).toFloat().coerceIn(0.20f, 0.80f),
                    controlsY = o.optDouble("controlsY", 0.875).toFloat().coerceIn(0.20f, 0.95f),
                    controlsMarginX = o.optDouble("controlsMarginX", 0.15).toFloat().coerceIn(0.04f, 0.30f),
                    paletteX = o.optDouble("paletteX", 0.50).toFloat().coerceIn(0.10f, 0.90f),
                    paletteY = o.optDouble("paletteY", 0.105).toFloat().coerceIn(0.05f, 0.94f),
                    showPaletteIcon = o.optBoolean("showPaletteIcon", true),
                    showVisualizer = o.optBoolean("showVisualizer", true),
                    visualizerHeight = o.optDouble("visualizerHeight", 1.0).toFloat().coerceIn(0.4f, 2.2f),
                    backgroundStyle = MusicBackgroundStyle.fromKey(o.optString("backgroundStyle")),
                    sfxPlayPause = MusicTapSound.fromKey(o.optString("sfxPlayPause")),
                    sfxPrevNext = MusicTapSound.fromKey(o.optString("sfxPrevNext")),
                    sfxMode = MusicTapSound.fromKey(o.optString("sfxMode")),
                    sfxQueue = MusicTapSound.fromKey(o.optString("sfxQueue")),
                    sfxQueueItem = MusicTapSound.fromKey(o.optString("sfxQueueItem")),
                    sfxPalette = MusicTapSound.fromKey(o.optString("sfxPalette")),
                    sfxVolume = o.optDouble("sfxVolume", 0.85).toFloat().coerceIn(0f, 1f)
                )
            )
        }
        return list
    }
}
