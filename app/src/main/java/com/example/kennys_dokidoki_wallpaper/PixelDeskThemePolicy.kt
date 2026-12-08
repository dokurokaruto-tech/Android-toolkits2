package com.example.kennys_dokidoki_wallpaper

/**
 * 暖かいピクセル仕事机（Papers Please × コレクターズデスク）のUI判定ロジック。
 * 描画やAndroidフレームワークから分離し、単体テスト可能に保つ。
 */
internal enum class VisualDeskTab(
    val sectionId: Int,
    val codeLabel: String,
    val jpLabel: String,
    val deskSubtitle: String
) {
    ALBUM(
        sectionId = R.id.nav_all_images,
        codeLabel = "ALBUM",
        jpLabel = "アルバム",
        deskSubtitle = "MY COLLECTION BINDER"
    ),
    STANDS(
        sectionId = R.id.nav_sets,
        codeLabel = "STANDS",
        jpLabel = "飾り棚",
        deskSubtitle = "CARD DISPLAY SHELF"
    ),
    TAGS(
        sectionId = R.id.nav_tag_prompts,
        codeLabel = "INDEX",
        jpLabel = "タグ棚",
        deskSubtitle = "STAMP & NOTE CABINET"
    ),
    BUILDER(
        sectionId = R.id.nav_builder,
        codeLabel = "BENCH",
        jpLabel = "作業台",
        deskSubtitle = "PROMPT DRAFTING DESK"
    );

    companion object {
        fun fromSectionId(sectionId: Int): VisualDeskTab? =
            entries.firstOrNull { it.sectionId == sectionId }
    }
}

internal enum class TagNoteTone(
    val fillColor: Int,
    val highlightColor: Int,
    val shadowColor: Int,
    val pinColor: Int
) {
    HONEY(
        fillColor = 0xFFF5D77F.toInt(),
        highlightColor = 0xFFFFEBAB.toInt(),
        shadowColor = 0xFFCBA84B.toInt(),
        pinColor = 0xFFD6493E.toInt()
    ),
    PEACH(
        fillColor = 0xFFF2B8A2.toInt(),
        highlightColor = 0xFFFFD5C4.toInt(),
        shadowColor = 0xFFC5846D.toInt(),
        pinColor = 0xFF8C6423.toInt()
    ),
    SAGE(
        fillColor = 0xFFBFE0C3.toInt(),
        highlightColor = 0xFFDDF5E0.toInt(),
        shadowColor = 0xFF88B08E.toInt(),
        pinColor = 0xFFD6493E.toInt()
    ),
    CREAM(
        fillColor = 0xFFF4E4C1.toInt(),
        highlightColor = 0xFFFFF4DC.toInt(),
        shadowColor = 0xFFC7B289.toInt(),
        pinColor = 0xFF5DB572.toInt()
    ),
    LAVENDER(
        fillColor = 0xFFDFC8EB.toInt(),
        highlightColor = 0xFFF2E2FA.toInt(),
        shadowColor = 0xFFAE90BE.toInt(),
        pinColor = 0xFFD9A648.toInt()
    )
}

internal enum class StandSlotRole(val plaqueText: String) {
    HOME("HOME"),
    CHAT("CHAT"),
    FEATURED("STAND")
}

internal data class AlbumPageInfo(
    val currentPage: Int,
    val totalPages: Int,
    val itemCount: Int
) {
    fun formatBadge(): String {
        if (itemCount <= 0) {
            return "P.0 / 0"
        }
        return "P.$currentPage / $totalPages"
    }
}

internal data class StandShowcaseSlot(
    val setName: String,
    val role: StandSlotRole
)

internal object PixelDeskThemePolicy {

    const val ALBUM_CARDS_PER_PAGE = 9
    const val MAX_SHOWCASE_STANDS = 3

    /** 3x3 バインダー見開き単位で現在ページと総ページ数を計算する */
    fun albumPageInfo(firstVisibleIndex: Int, totalItems: Int): AlbumPageInfo {
        if (totalItems <= 0) {
            return AlbumPageInfo(currentPage = 0, totalPages = 0, itemCount = 0)
        }
        val totalPages = ((totalItems - 1) / ALBUM_CARDS_PER_PAGE) + 1
        val safeFirst = firstVisibleIndex.coerceIn(0, totalItems - 1)
        val currentPage = (safeFirst / ALBUM_CARDS_PER_PAGE) + 1
        return AlbumPageInfo(
            currentPage = currentPage.coerceIn(1, totalPages),
            totalPages = totalPages,
            itemCount = totalItems
        )
    }

    /** タグカテゴリーごとに暖かい付箋紙カラーを安定割り当てする */
    fun tagNoteTone(categoryIndex: Int): TagNoteTone {
        val values = TagNoteTone.entries
        val safe = ((categoryIndex % values.size) + values.size) % values.size
        return values[safe]
    }

    /** 窓辺のカードスタンド（最大3枠）に飾るイメージセットを優先順で選ぶ */
    fun pickShowcaseSlots(
        setNames: List<String>,
        homeSetName: String?,
        chatSetName: String?
    ): List<StandShowcaseSlot> {
        if (setNames.isEmpty()) {
            return emptyList()
        }
        val result = ArrayList<StandShowcaseSlot>(MAX_SHOWCASE_STANDS)
        val used = HashSet<String>()

        if (!homeSetName.isNullOrBlank() && setNames.contains(homeSetName)) {
            result.add(StandShowcaseSlot(homeSetName, StandSlotRole.HOME))
            used.add(homeSetName)
        }
        if (!chatSetName.isNullOrBlank() && setNames.contains(chatSetName) && used.add(chatSetName)) {
            result.add(StandShowcaseSlot(chatSetName, StandSlotRole.CHAT))
        }
        for (name in setNames) {
            if (result.size >= MAX_SHOWCASE_STANDS) {
                break
            }
            if (used.add(name)) {
                result.add(StandShowcaseSlot(name, StandSlotRole.FEATURED))
            }
        }
        return result
    }
}
