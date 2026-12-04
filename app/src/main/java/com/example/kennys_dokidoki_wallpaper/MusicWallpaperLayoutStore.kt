package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class MusicWallpaperLayout(
    val id: String,
    val name: String,
    val artScale: Float = 0.72f,
    val artCenterX: Float = 0.50f,
    val artCenterY: Float = 0.37f,
    val cornerRadiusDp: Float = 6f,
    val controlsCenterX: Float = 0.50f,
    val controlsY: Float = 0.875f,
    val controlsMarginX: Float = 0.15f,
    val paletteX: Float = 0.50f,
    val paletteY: Float = 0.105f,
    val showPaletteIcon: Boolean = true,
    val showVisualizer: Boolean = true,
    val visualizerHeight: Float = 1.0f
)

/**
 * ミュージック壁紙プレイヤーの配置設定とプリセット一覧を永続化するストア。
 * StateFlow を通じてライブ壁紙へリアルタイム反映する。
 */
internal object MusicWallpaperLayoutStore {

    private const val PREFS_NAME = "music_wallpaper_layout_prefs"
    private const val KEY_PRESETS = "layout_presets_json"
    private const val KEY_ACTIVE_ID = "active_layout_preset_id"

    private const val ID_DEFAULT = "preset_default_icon_safe"
    private const val ID_CLASSIC = "preset_classic_poster"
    private const val ID_COMPACT_TOP = "preset_compact_top"

    private val lock = Any()
    private var loaded = false
    private var cachedPresets: List<MusicWallpaperLayout> = defaultPresets()

    private val _activeLayout = MutableStateFlow(cachedPresets.first())
    val activeLayout: StateFlow<MusicWallpaperLayout> = _activeLayout.asStateFlow()

    fun ensureLoaded(context: Context) {
        synchronized(lock) {
            if (loaded) {
                return
            }
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_PRESETS, null)
            val parsed = if (raw.isNullOrBlank()) emptyList() else parsePresets(raw)
            cachedPresets = if (parsed.isNotEmpty()) parsed else defaultPresets()
            val activeId = prefs.getString(KEY_ACTIVE_ID, ID_DEFAULT)
            _activeLayout.value = cachedPresets.firstOrNull { it.id == activeId } ?: cachedPresets.first()
            loaded = true
        }
    }

    fun getPresets(context: Context): List<MusicWallpaperLayout> {
        ensureLoaded(context)
        return synchronized(lock) { cachedPresets.toList() }
    }

    fun selectPreset(context: Context, presetId: String): MusicWallpaperLayout {
        ensureLoaded(context)
        return synchronized(lock) {
            val found = cachedPresets.firstOrNull { it.id == presetId } ?: cachedPresets.first()
            _activeLayout.value = found
            persist(context, cachedPresets, found.id)
            found
        }
    }

    /** デザイナー操作中のライブ反映用（保存ボタンを押す前でも壁紙に即時反映） */
    fun applyLiveLayout(layout: MusicWallpaperLayout) {
        _activeLayout.value = layout
    }

    fun saveLayoutToPreset(context: Context, layout: MusicWallpaperLayout): List<MusicWallpaperLayout> {
        ensureLoaded(context)
        return synchronized(lock) {
            val updated = cachedPresets.map { if (it.id == layout.id) layout else it }
            cachedPresets = updated
            _activeLayout.value = layout
            persist(context, updated, layout.id)
            updated
        }
    }

    fun addPreset(context: Context, name: String, base: MusicWallpaperLayout): MusicWallpaperLayout {
        ensureLoaded(context)
        return synchronized(lock) {
            val created = base.copy(
                id = UUID.randomUUID().toString(),
                name = name.trim().ifBlank { "プリセット ${cachedPresets.size + 1}" }
            )
            cachedPresets = cachedPresets + created
            _activeLayout.value = created
            persist(context, cachedPresets, created.id)
            created
        }
    }

    fun deletePreset(context: Context, presetId: String): List<MusicWallpaperLayout> {
        ensureLoaded(context)
        return synchronized(lock) {
            val remaining = cachedPresets.filterNot { it.id == presetId }
            cachedPresets = if (remaining.isEmpty()) defaultPresets() else remaining
            val nextActive = cachedPresets.first()
            _activeLayout.value = nextActive
            persist(context, cachedPresets, nextActive.id)
            cachedPresets
        }
    }

    private fun defaultPresets(): List<MusicWallpaperLayout> = listOf(
        MusicWallpaperLayout(
            id = ID_DEFAULT,
            name = "デフォルト（中央アイコン回避）",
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
            name = "クラシック（ジャケット大きめ）",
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
            name = "コンパクト上部",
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
        )
    )

    private fun persist(context: Context, presets: List<MusicWallpaperLayout>, activeId: String) {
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
                    .put("controlsCenterX", p.controlsCenterX.toDouble())
                    .put("controlsY", p.controlsY.toDouble())
                    .put("controlsMarginX", p.controlsMarginX.toDouble())
                    .put("paletteX", p.paletteX.toDouble())
                    .put("paletteY", p.paletteY.toDouble())
                    .put("showPaletteIcon", p.showPaletteIcon)
                    .put("showVisualizer", p.showVisualizer)
                    .put("visualizerHeight", p.visualizerHeight.toDouble())
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESETS, arr.toString())
            .putString(KEY_ACTIVE_ID, activeId)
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
                    controlsCenterX = o.optDouble("controlsCenterX", 0.50).toFloat().coerceIn(0.20f, 0.80f),
                    controlsY = o.optDouble("controlsY", 0.875).toFloat().coerceIn(0.20f, 0.95f),
                    controlsMarginX = o.optDouble("controlsMarginX", 0.15).toFloat().coerceIn(0.04f, 0.30f),
                    paletteX = o.optDouble("paletteX", 0.50).toFloat().coerceIn(0.10f, 0.90f),
                    paletteY = o.optDouble("paletteY", 0.105).toFloat().coerceIn(0.05f, 0.94f),
                    showPaletteIcon = o.optBoolean("showPaletteIcon", true),
                    showVisualizer = o.optBoolean("showVisualizer", true),
                    visualizerHeight = o.optDouble("visualizerHeight", 1.0).toFloat().coerceIn(0.4f, 2.2f)
                )
            )
        }
        return list
    }
}
