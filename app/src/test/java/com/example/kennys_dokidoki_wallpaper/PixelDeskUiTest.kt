package com.example.kennys_dokidoki_wallpaper

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric による実Androidフレームワーク上のUIデバッグテスト。
 *
 * - MainActivity の起動・4タブ切替（アルバム / 飾り棚 / タグ棚 / 作業台）のレイアウト破綻がないこと
 * - 実データ投入時の全RecyclerView・カスタムピクセルView（窓辺ヘッダー・木製ドック・
 *   分厚いバインダー枠・カードスタンド飾り棚）が実Canvasへエラーなく描画完了すること
 * - AlbumDetailActivity と各ピクセルアイテムレイアウトが問題なく inflate できること
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = android.app.Application::class)
class PixelDeskUiTest {

    @Test
    fun mainActivity_switchesAllFourVisualDeskTabsAndDrawsWithData() {
        DataManager.allImages.clear()
        DataManager.imageSetList.clear()
        val sampleUri = Uri.parse("content://example/sample_1.png")
        DataManager.allImages.add(
            ImageEntry(uri = sampleUri, tags = mutableSetOf("cozy", "night"))
        )
        DataManager.imageSetList.add(
            ImageSet(name = "Starlight Desk", targetTags = mutableSetOf("night"))
        )
        DataManager.imageSetList.add(
            ImageSet(name = "Cozy Shelf", targetTags = mutableSetOf("cozy"))
        )

        val intent = Intent().apply {
            putExtra(MainActivity.EXTRA_SECTION_ID, R.id.nav_all_images)
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent).setup()
        val activity = controller.get()

        val rootView = activity.findViewById<View>(android.R.id.content)
        val boothHeader = activity.findViewById<PixelDeskBoothHeaderView>(R.id.pixel_booth_header)
        val navDock = activity.findViewById<PixelDeskNavDockView>(R.id.pixel_desk_nav_dock)
        val albumFrame = activity.findViewById<PixelAlbumBinderFrameView>(R.id.album_binder_frame)
        val setsDesk = activity.findViewById<View>(R.id.layout_image_sets_desk)
        val standShowcase = activity.findViewById<PixelCardStandShowcaseView>(R.id.card_stand_showcase)
        val tagsRv = activity.findViewById<View>(R.id.recycler_view_tag_prompts)
        val builderLayout = activity.findViewById<View>(R.id.layout_builder)
        val legacyBottomNav = activity.findViewById<View>(R.id.bottom_nav_visual)

        assertNotNull(boothHeader)
        assertNotNull(navDock)
        assertNotNull(albumFrame)
        assertNotNull(setsDesk)
        assertNotNull(standShowcase)

        // 1. 全画像（分厚いアルバム）
        assertEquals(View.VISIBLE, boothHeader.visibility)
        assertEquals(View.VISIBLE, navDock.visibility)
        assertEquals(View.VISIBLE, albumFrame.visibility)
        assertEquals(View.GONE, setsDesk.visibility)
        assertEquals(View.GONE, legacyBottomNav.visibility)
        renderViewToBitmap(rootView, 1080, 2200)

        // 2. イメージセット（カードスタンド飾り棚）
        navDock.getChildAt(1).performClick()
        assertEquals(View.GONE, albumFrame.visibility)
        assertEquals(View.VISIBLE, setsDesk.visibility)
        renderViewToBitmap(rootView, 1080, 2200)

        // 3. タグ棚（コルクボード＆付箋）
        navDock.getChildAt(2).performClick()
        assertEquals(View.GONE, setsDesk.visibility)
        assertEquals(View.VISIBLE, tagsRv.visibility)
        renderViewToBitmap(rootView, 1080, 2200)

        // 4. プロンプトビルダー（木製作業台）
        navDock.getChildAt(3).performClick()
        assertEquals(View.GONE, tagsRv.visibility)
        assertEquals(View.VISIBLE, builderLayout.visibility)
        renderViewToBitmap(rootView, 1080, 2200)

        // カスタムピクセルView単体描画チェック
        renderViewToBitmap(boothHeader, 1080, 240)
        renderViewToBitmap(navDock, 1080, 180)
        renderViewToBitmap(albumFrame, 1080, 1400)
        renderViewToBitmap(standShowcase, 1080, 480)

        controller.pause().stop().destroy()
    }

    @Test
    fun albumDetailActivity_opensWithBinderFrameAndDrawsCleanly() {
        val intent = Intent().apply {
            putExtra("ALBUM_NAME", "テストセット")
        }
        val controller = Robolectric.buildActivity(AlbumDetailActivity::class.java, intent).setup()
        val activity = controller.get()

        val binderFrame = activity.findViewById<PixelAlbumBinderFrameView>(R.id.album_detail_binder_frame)
        assertNotNull(binderFrame)
        renderViewToBitmap(binderFrame, 1080, 1400)

        controller.pause().stop().destroy()
    }

    @Test
    fun allRedesignedItemLayouts_inflateWithoutMissingResources() {
        val controller = Robolectric.buildActivity(AlbumDetailActivity::class.java).create()
        val ctx = controller.get()
        val inflater = LayoutInflater.from(ctx)
        val parent = FrameLayout(ctx)

        val layouts = listOf(
            R.layout.item_image_with_tags,
            R.layout.item_image,
            R.layout.item_album,
            R.layout.item_tag_header,
            R.layout.item_tag_prompt,
            R.layout.item_base_model,
            R.layout.item_preset,
            R.layout.item_preset_add_new,
            R.layout.item_prompt_card,
            R.layout.item_prompt_card_header,
            R.layout.item_prompt_card_add_new,
            R.layout.item_selected_card_strip
        )
        for (layoutRes in layouts) {
            val view = inflater.inflate(layoutRes, parent, false)
            assertNotNull("Failed inflating $layoutRes", view)
            PixelFontHelper.applyTree(view, PixelFontRole.BODY_JP)
        }

        // 各種手続き生成ピクセルDrawableがエラーなく描画できることも検証
        val bmp = Bitmap.createBitmap(200, 80, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        listOf(
            PixelDeskDrawables.woodBar(ctx),
            PixelDeskDrawables.woodButton(ctx),
            PixelDeskDrawables.stampButton(ctx),
            PixelDeskDrawables.brassPlaque(ctx),
            PixelDeskDrawables.stickyNote(ctx, TagNoteTone.HONEY),
            PixelDeskDrawables.corkPanel(ctx),
            PixelDeskDrawables.leatherCover(ctx),
            PixelDeskDrawables.leatherPocket(ctx),
            PixelDeskDrawables.deskTray(ctx)
        ).forEach { drawable ->
            drawable.setBounds(0, 0, 200, 80)
            drawable.draw(canvas)
        }
        assertTrue(bmp.width == 200)
        bmp.recycle()
        controller.destroy()
    }

    private fun renderViewToBitmap(view: View, width: Int, height: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        view.measure(wSpec, hSpec)
        view.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        view.draw(canvas)
        bitmap.recycle()
    }
}
