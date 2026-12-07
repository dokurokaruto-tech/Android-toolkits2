package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Search タブで利用可能な外部音楽検索アドオン定義。
 */
enum class MusicSearchAddon(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val badgeLabel: String,
    val accentColorInt: Int
) {
    YOUTUBE_MUSIC(
        id = "youtube_music",
        displayName = "YouTube Music",
        subtitle = "YouTube Music の楽曲を検索・ストリーム再生・端末保存",
        badgeLabel = "YT Music",
        accentColorInt = 0xFFFF2D55.toInt()
    ),
    SOUNDCLOUD(
        id = "soundcloud",
        displayName = "SoundCloud",
        subtitle = "SoundCloud のトラックを検索・ストリーム再生・端末保存",
        badgeLabel = "SoundCloud",
        accentColorInt = 0xFFFF5500.toInt()
    );

    companion object {
        fun fromId(raw: String): MusicSearchAddon? =
            entries.firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) }
    }
}

/**
 * 外部アドオン（YouTube Music / SoundCloud）の検索結果モデル。
 */
data class OnlineTrackResult(
    val id: String,
    val addon: MusicSearchAddon,
    val sourceId: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val artworkUrl: String?,
    val streamHintUrl: String? = null
)

/**
 * 有効化済み検索アドオンの永続化ストア。
 */
internal object MusicSearchAddonStore {

    private const val PREFS_NAME = "music_search_addons_prefs"
    private const val KEY_ENABLED_IDS = "enabled_addon_ids"

    private val lock = Any()
    private var loaded = false
    private val _enabledAddons = MutableStateFlow<Set<MusicSearchAddon>>(emptySet())
    val enabledAddons: StateFlow<Set<MusicSearchAddon>> = _enabledAddons.asStateFlow()

    fun ensureLoaded(context: Context) {
        synchronized(lock) {
            if (loaded) {
                return
            }
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val rawSet = prefs.getStringSet(KEY_ENABLED_IDS, emptySet()).orEmpty()
            val parsed = rawSet.mapNotNull { MusicSearchAddon.fromId(it) }.toSet()
            _enabledAddons.value = parsed
            loaded = true
        }
    }

    fun isEnabled(addon: MusicSearchAddon): Boolean = addon in _enabledAddons.value

    fun setEnabled(context: Context, addon: MusicSearchAddon, enabled: Boolean) {
        ensureLoaded(context)
        synchronized(lock) {
            val next = _enabledAddons.value.toMutableSet()
            if (enabled) {
                next.add(addon)
            } else {
                next.remove(addon)
            }
            _enabledAddons.value = next
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putStringSet(KEY_ENABLED_IDS, next.map { it.id }.toSet())
                .apply()
        }
    }

    fun toggle(context: Context, addon: MusicSearchAddon): Boolean {
        val nextEnabled = !isEnabled(addon)
        setEnabled(context, addon, nextEnabled)
        return nextEnabled
    }
}
