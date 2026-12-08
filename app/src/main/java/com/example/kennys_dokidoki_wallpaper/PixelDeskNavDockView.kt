package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 下部の木製デスク引き出しタブバー（Papers Please の道具切り替えボタン風）。
 * 4つのピクセルアイコン（アルバム／飾り棚／タグ棚／作業台）を自前 Canvas 描画し、
 * 選択タブは真鍮のランプ光枠で浮き上がる。
 */
internal class PixelDeskNavDockView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private var selectedTab: VisualDeskTab = VisualDeskTab.ALBUM
    private var onTabSelected: ((VisualDeskTab) -> Unit)? = null
    private val slotViews = LinkedHashMap<VisualDeskTab, TabSlotView>()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val dp = context.resources.displayMetrics.density
        val padH = (6 * dp).toInt()
        val padV = (5 * dp).toInt()
        setPadding(padH, padV, padH, padV)
        background = PixelDeskDrawables.woodBar(context)

        for (tab in VisualDeskTab.entries) {
            val slot = TabSlotView(context, tab).apply {
                layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (3 * dp).toInt()
                    marginEnd = (3 * dp).toInt()
                }
                setOnClickListener {
                    if (selectedTab != tab) {
                        setSelectedTab(tab)
                        onTabSelected?.invoke(tab)
                    }
                }
            }
            slotViews[tab] = slot
            addView(slot)
        }
        setSelectedTab(VisualDeskTab.ALBUM)
    }

    fun setOnDeskTabSelectedListener(listener: (VisualDeskTab) -> Unit) {
        onTabSelected = listener
    }

    fun setSelectedTab(tab: VisualDeskTab) {
        selectedTab = tab
        for ((t, view) in slotViews) {
            view.setTabActive(t == tab)
        }
    }

    private class TabSlotView(
        context: Context,
        private val tab: VisualDeskTab
    ) : LinearLayout(context) {

        private val iconView: PixelTabIconView
        private val labelView: TextView
        private val dp = context.resources.displayMetrics.density

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            minimumHeight = (48 * dp).toInt()
            val padV = (5 * dp).toInt()
            val padH = (2 * dp).toInt()
            setPadding(padH, padV, padH, padV)
            contentDescription = tab.jpLabel

            iconView = PixelTabIconView(context, tab).apply {
                val size = (22 * dp).toInt()
                layoutParams = LayoutParams(size, size)
            }
            labelView = TextView(context).apply {
                text = tab.jpLabel
                textSize = 10.5f
                gravity = Gravity.CENTER
                maxLines = 1
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = (2 * dp).toInt()
                }
                PixelFontHelper.applyToView(this, PixelFontRole.BODY_JP)
            }
            addView(iconView)
            addView(labelView)
        }

        fun setTabActive(active: Boolean) {
            isSelected = active
            iconView.setIconActive(active)
            val px = PixelDeskDrawables.pixelUnit(context)
            if (active) {
                background = PixelPanelDrawable(
                    pixelUnit = px,
                    fillColor = PixelDeskPalette.WOOD_LIGHT,
                    highlightColor = PixelDeskPalette.BRASS_BRIGHT,
                    shadowColor = PixelDeskPalette.BRASS_DARK,
                    bevelState = PixelBevelState.RAISED
                )
                labelView.setTextColor(PixelDeskPalette.BRASS_BRIGHT)
                translationY = -2f * dp
            } else {
                background = PixelPanelDrawable(
                    pixelUnit = px,
                    fillColor = PixelDeskPalette.WOOD_DEEP,
                    highlightColor = PixelDeskPalette.WOOD_MID,
                    shadowColor = PixelDeskPalette.INK_OUTLINE,
                    bevelState = PixelBevelState.RECESSED
                )
                labelView.setTextColor(PixelDeskPalette.PARCHMENT_MUTED)
                translationY = 0f
            }
        }
    }

    /** 10x10 ドットグリッドで各タブ専用のピクセルアイコンを描く */
    private class PixelTabIconView(
        context: Context,
        private val tab: VisualDeskTab
    ) : View(context) {

        private val paint = Paint().apply {
            isAntiAlias = false
            style = Paint.Style.FILL
        }
        private var active: Boolean = false

        fun setIconActive(isActive: Boolean) {
            if (active == isActive) {
                return
            }
            active = isActive
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val u = (minOf(width, height) / 10f).coerceAtLeast(1f)
            val primary = if (active) PixelDeskPalette.BRASS_BRIGHT else PixelDeskPalette.PARCHMENT_MUTED
            val accent = if (active) PixelDeskPalette.STAMP_CRIMSON else PixelDeskPalette.WOOD_HIGHLIGHT
            val cover = if (active) PixelDeskPalette.LEATHER_LIGHT else PixelDeskPalette.WOOD_MID

            when (tab) {
                VisualDeskTab.ALBUM -> {
                    // 分厚いレザーアルバム＋背表紙リング＋三日月箔押し
                    dotRect(canvas, u, 1, 1, 9, 9, PixelDeskPalette.INK_OUTLINE)
                    dotRect(canvas, u, 2, 2, 8, 8, cover)
                    dotRect(canvas, u, 2, 2, 3, 8, primary)
                    dotRect(canvas, u, 5, 4, 7, 6, primary)
                    dotRect(canvas, u, 6, 4, 7, 5, cover)
                }
                VisualDeskTab.STANDS -> {
                    // 木製イーゼルに飾られたカード
                    dotRect(canvas, u, 2, 1, 8, 7, PixelDeskPalette.INK_OUTLINE)
                    dotRect(canvas, u, 3, 2, 7, 6, primary)
                    dotRect(canvas, u, 4, 3, 6, 5, accent)
                    dotRect(canvas, u, 1, 7, 9, 9, PixelDeskPalette.WOOD_HIGHLIGHT)
                    dotRect(canvas, u, 2, 8, 8, 9, PixelDeskPalette.WOOD_DEEP)
                }
                VisualDeskTab.TAGS -> {
                    // 赤ピン付き付箋メモ
                    dotRect(canvas, u, 1, 2, 9, 9, PixelDeskPalette.INK_OUTLINE)
                    dotRect(canvas, u, 2, 3, 8, 8, if (active) TagNoteTone.HONEY.fillColor else PixelDeskPalette.PARCHMENT_MUTED)
                    dotRect(canvas, u, 4, 1, 6, 3, accent)
                    dotRect(canvas, u, 3, 5, 7, 6, PixelDeskPalette.INK_TEXT)
                    dotRect(canvas, u, 3, 7, 6, 8, PixelDeskPalette.INK_TEXT)
                }
                VisualDeskTab.BUILDER -> {
                    // 工房の判子＆スパークル
                    dotRect(canvas, u, 4, 1, 6, 4, primary)
                    dotRect(canvas, u, 2, 4, 8, 7, accent)
                    dotRect(canvas, u, 1, 7, 9, 9, primary)
                    dotRect(canvas, u, 7, 1, 9, 3, PixelDeskPalette.LAMP_GLOW)
                }
            }
        }

        private fun dotRect(canvas: Canvas, u: Float, l: Int, t: Int, r: Int, b: Int, color: Int) {
            paint.color = color
            canvas.drawRect(l * u, t * u, r * u, b * u, paint)
        }
    }
}
