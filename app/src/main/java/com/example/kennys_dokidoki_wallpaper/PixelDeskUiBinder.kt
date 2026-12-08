package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * MainActivity のビジュアル4画面を「暖かいピクセル仕事机」デザインへ統合するバインダー層。
 * MainActivity 本体の業務ロジックには触れず、見た目・バインダーページ表示・飾り棚更新を担う。
 */
internal class PixelDeskUiBinder(
    private val activity: Activity,
    private val onSelectTab: (Int) -> Unit
) {

    private val boothHeader: PixelDeskBoothHeaderView =
        activity.findViewById(R.id.pixel_booth_header)
    private val navDock: PixelDeskNavDockView =
        activity.findViewById(R.id.pixel_desk_nav_dock)
    private val albumBinderFrame: PixelAlbumBinderFrameView =
        activity.findViewById(R.id.album_binder_frame)
    private val imageSetsDeskContainer: View =
        activity.findViewById(R.id.layout_image_sets_desk)
    private val cardStandShowcase: PixelCardStandShowcaseView =
        activity.findViewById(R.id.card_stand_showcase)
    private val recyclerAllImages: RecyclerView =
        activity.findViewById(R.id.recycler_view_all_images)
    private val recyclerSets: RecyclerView =
        activity.findViewById(R.id.recycler_view_sets)
    private val recyclerTagPrompts: RecyclerView =
        activity.findViewById(R.id.recycler_view_tag_prompts)
    private val layoutBuilder: View =
        activity.findViewById(R.id.layout_builder)
    private val actionBarContainer: View =
        activity.findViewById(R.id.action_bar_container)
    private val selectionActionBar: View =
        activity.findViewById(R.id.selection_action_bar)

    private var activeTab: VisualDeskTab = VisualDeskTab.ALBUM

    fun attach() {
        navDock.setOnDeskTabSelectedListener { tab ->
            onSelectTab(tab.sectionId)
        }

        // ピクセルフォントをヘッダーバー・作業台全体へ一括適用
        PixelFontHelper.applyTree(actionBarContainer, PixelFontRole.BODY_JP)
        PixelFontHelper.applyTree(selectionActionBar, PixelFontRole.BODY_JP)
        PixelFontHelper.applyTree(layoutBuilder, PixelFontRole.BODY_JP)
        activity.findViewById<TextView?>(R.id.tv_builder_title)?.let {
            PixelFontHelper.applyToView(it, PixelFontRole.DISPLAY_HUD)
        }
        activity.findViewById<TextView?>(R.id.tv_filter_count)?.let {
            PixelFontHelper.applyToView(it, PixelFontRole.DISPLAY_HUD)
        }

        // タグ棚：暖かいコルクボード背景
        recyclerTagPrompts.background = PixelDeskDrawables.corkPanel(activity)

        // イメージセット棚：各行の下に木製ディスプレイ棚板を描画
        recyclerSets.addItemDecoration(PixelDisplayShelfDecoration(activity))
        cardStandShowcase.setOnStandClickListener { set -> openImageSetFromStand(set) }

        // 全画像バインダー：スクロールに応じて P.X / Y をライブ更新
        recyclerAllImages.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                refreshAlbumPageIndicator()
            }
        })
    }

    fun observeSetsAdapter(adapter: RecyclerView.Adapter<*>) {
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                refreshImageSetsShowcase()
            }

            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) {
                refreshImageSetsShowcase()
            }
        })
        refreshImageSetsShowcase()
    }

    fun onSectionChanged(sectionId: Int) {
        val tab = VisualDeskTab.fromSectionId(sectionId)
        val isVisual = tab != null
        boothHeader.visibility = if (isVisual) View.VISIBLE else View.GONE
        navDock.visibility = if (isVisual) View.VISIBLE else View.GONE
        albumBinderFrame.visibility = if (sectionId == R.id.nav_all_images) View.VISIBLE else View.GONE
        imageSetsDeskContainer.visibility = if (sectionId == R.id.nav_sets) View.VISIBLE else View.GONE

        if (tab == null) {
            return
        }
        activeTab = tab
        navDock.setSelectedTab(tab)
        refreshCurrentTabDecor()
    }

    fun refreshAllImagesHud(displayedCount: Int) {
        refreshAlbumPageIndicator(overrideCount = displayedCount)
        if (activeTab == VisualDeskTab.ALBUM) {
            boothHeader.updateBooth(VisualDeskTab.ALBUM, "$displayedCount CARDS")
        }
    }

    fun refreshImageSetsShowcase() {
        cardStandShowcase.renderSets(DataManager.imageSetList, DataManager.allImages)
        if (activeTab == VisualDeskTab.STANDS) {
            boothHeader.updateBooth(VisualDeskTab.STANDS, "${DataManager.imageSetList.size} SETS")
        }
    }

    fun refreshCurrentTabDecor() {
        when (activeTab) {
            VisualDeskTab.ALBUM -> {
                val count = recyclerAllImages.adapter?.itemCount ?: DataManager.allImages.size
                refreshAlbumPageIndicator(overrideCount = count)
                boothHeader.updateBooth(VisualDeskTab.ALBUM, "$count CARDS")
            }
            VisualDeskTab.STANDS -> {
                cardStandShowcase.renderSets(DataManager.imageSetList, DataManager.allImages)
                boothHeader.updateBooth(VisualDeskTab.STANDS, "${DataManager.imageSetList.size} SETS")
            }
            VisualDeskTab.TAGS -> {
                boothHeader.updateBooth(VisualDeskTab.TAGS, "${TagManager.allTags.size} TAGS")
            }
            VisualDeskTab.BUILDER -> {
                val selected = PromptCardManager.selectionLevels.size
                val label = if (selected > 0) "$selected EQUIP" else "${PromptCardManager.promptCards.size} CARDS"
                boothHeader.updateBooth(VisualDeskTab.BUILDER, label)
            }
        }
    }

    private fun refreshAlbumPageIndicator(overrideCount: Int? = null) {
        val total = overrideCount ?: recyclerAllImages.adapter?.itemCount ?: 0
        val lm = recyclerAllImages.layoutManager as? GridLayoutManager
        val firstVisible = lm?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
        val info = PixelDeskThemePolicy.albumPageInfo(firstVisible, total)
        albumBinderFrame.updateFolio(info.formatBadge())
    }

    private fun openImageSetFromStand(set: ImageSet) {
        if (set.sourceKind == WallpaperSourceKind.THREE_JS || set.sourceKind == WallpaperSourceKind.MUSIC) {
            val intent = Intent(activity, ImageTagEditorActivity::class.java).apply {
                putExtra("SET_NAME", set.name)
                putExtra("CREATE_NEW_SET", false)
            }
            activity.startActivity(intent)
            return
        }
        val intent = Intent(activity, AlbumDetailActivity::class.java).apply {
            putExtra("ALBUM_NAME", set.name)
        }
        activity.startActivity(intent)
    }
}
