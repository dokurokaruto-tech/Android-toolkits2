package com.example.kennys_dokidoki_wallpaper

/**
 * カルーセルホームに並ぶ機能。1機能 = 1アイコン = 1色。
 * 機能を増やすときはここへ1行足すだけでよく、既存の並び順の後ろへ自動で追加される。
 *
 * navId が null の機能は MainActivity の一画面ではなく、専用の Activity を開く。
 */
enum class HomeSection(
    val label: String,
    val iconRes: Int,
    val containerColorRes: Int,
    val iconColorRes: Int,
    val navId: Int?
) {
    VISUAL(
        "ビジュアル", R.drawable.ic_home_visual,
        R.color.home_visual_container, R.color.home_visual_icon, R.id.nav_all_images
    ),
    MUSIC(
        "ミュージック", R.drawable.ic_home_music,
        R.color.home_music_container, R.color.home_music_icon, null
    ),
    DIARY(
        "日記", R.drawable.ic_home_diary,
        R.color.home_diary_container, R.color.home_diary_icon, null
    ),
    SCRIPTS(
        "Terminal", R.drawable.ic_home_scripts,
        R.color.home_scripts_container, R.color.home_scripts_icon, null
    ),
    SETTINGS(
        "設定", R.drawable.ic_home_settings,
        R.color.home_settings_container, R.color.home_settings_icon, R.id.nav_settings
    );

    companion object {
        const val EXTRA_KEY = "HOME_SECTION"

        fun of(key: String?): HomeSection = entries.firstOrNull { it.name == key } ?: VISUAL
    }
}
