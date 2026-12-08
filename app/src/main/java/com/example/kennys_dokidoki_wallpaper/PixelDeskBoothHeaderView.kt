package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.roundToInt

/**
 * 「Papers, Please」の仕事ブース上部ビューポート × 暖かい夜のコレクターズデスクを
 * プロシージャル・ピクセルアートで描くヘッダービュー。
 *
 * 画面が表示されている間だけ緩やかにフェアリーライトと湯気を瞬かせ、
 * 非表示・デタッチ時は即座にフレーム更新を止めて電池消費を抑える。
 */
internal class PixelDeskBoothHeaderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val px: Float = (context.resources.displayMetrics.density * 2f).coerceAtLeast(2f)
    private val rectPaint = Paint().apply {
        isAntiAlias = false
        style = Paint.Style.FILL
    }
    private val hudPaint = Paint().apply {
        isAntiAlias = false
        color = PixelDeskPalette.BRASS_BRIGHT
        typeface = PixelFontHelper.typeface(context, PixelFontRole.DISPLAY_HUD)
        textSize = 11f * context.resources.displayMetrics.scaledDensity
    }
    private val jpPaint = Paint().apply {
        isAntiAlias = false
        color = PixelDeskPalette.CREAM_TEXT
        typeface = PixelFontHelper.typeface(context, PixelFontRole.BODY_JP)
        textSize = 13f * context.resources.displayMetrics.scaledDensity
    }
    private val badgePaint = Paint().apply {
        isAntiAlias = false
        color = PixelDeskPalette.INK_TEXT
        typeface = PixelFontHelper.typeface(context, PixelFontRole.DISPLAY_HUD)
        textSize = 10f * context.resources.displayMetrics.scaledDensity
    }

    private var activeTab: VisualDeskTab = VisualDeskTab.ALBUM
    private var counterText: String = "0 ITEMS"
    private var animTick: Int = 0
    private var tickerRunning: Boolean = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!tickerRunning) {
                return
            }
            animTick = (animTick + 1) % 8
            invalidate()
            postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    fun updateBooth(tab: VisualDeskTab, counter: String) {
        if (activeTab == tab && counterText == counter) {
            return
        }
        activeTab = tab
        counterText = counter
        contentDescription = "${tab.jpLabel} $counter"
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        stopTicker()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncTicker()
    }

    private fun syncTicker() {
        if (isAttachedToWindow && visibility == VISIBLE) {
            if (!tickerRunning) {
                tickerRunning = true
                postDelayed(tickRunnable, TICK_INTERVAL_MS)
            }
        } else {
            stopTicker()
        }
    }

    private fun stopTicker() {
        tickerRunning = false
        removeCallbacks(tickRunnable)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= px * 8f || h <= px * 8f) {
            return
        }

        val sillH = (px * 6f).coerceAtMost(h * 0.24f)
        val windowBottom = h - sillH

        drawNightWindow(canvas, w, windowBottom)
        drawCurtains(canvas, w, windowBottom)
        drawFairyLights(canvas, w, windowBottom)
        drawWoodenSill(canvas, w, windowBottom, h)
        drawLeftLampAndMug(canvas, w, windowBottom)
        drawRightCandleAndNotes(canvas, w, windowBottom)
        drawCenterBoothPlaque(canvas, w, windowBottom)

        // 外周のダークインク枠
        rectPaint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(0f, 0f, w, px, rectPaint)
        canvas.drawRect(0f, h - px, w, h, rectPaint)
    }

    private fun drawNightWindow(canvas: Canvas, w: Float, bottom: Float) {
        // 3段の夜空グラデーション（ピクセルバンド）
        val band1 = bottom * 0.42f
        val band2 = bottom * 0.74f
        rectPaint.color = PixelDeskPalette.SKY_TOP
        canvas.drawRect(0f, 0f, w, band1, rectPaint)
        rectPaint.color = 0xFF171C38.toInt()
        canvas.drawRect(0f, band1, w, band2, rectPaint)
        rectPaint.color = PixelDeskPalette.SKY_BOTTOM
        canvas.drawRect(0f, band2, w, bottom, rectPaint)

        // 窓格子（木の桟）
        val centerX = snap(w * 0.5f)
        rectPaint.color = PixelDeskPalette.WOOD_MID
        canvas.drawRect(centerX - px, 0f, centerX + px, bottom, rectPaint)
        rectPaint.color = PixelDeskPalette.WOOD_LIGHT
        canvas.drawRect(centerX - px, 0f, centerX, bottom, rectPaint)

        // 瞬くピクセル星と暖かい街のボケ光
        val starCoords = floatArrayOf(0.22f, 0.28f, 0.34f, 0.66f, 0.76f, 0.82f)
        val starY = floatArrayOf(0.24f, 0.52f, 0.30f, 0.22f, 0.45f, 0.28f)
        for (i in starCoords.indices) {
            val sx = snap(w * starCoords[i])
            val sy = snap(bottom * starY[i])
            val bright = (animTick + i) % 4 == 0
            rectPaint.color = if (bright) PixelDeskPalette.LAMP_GLOW else 0xFF8CA0D8.toInt()
            canvas.drawRect(sx, sy, sx + px, sy + px, rectPaint)
        }
        // 雨粒（2ドット斜め）
        rectPaint.color = 0x5594B4E8
        val rainX = floatArrayOf(0.26f, 0.42f, 0.58f, 0.72f)
        for (i in rainX.indices) {
            val rx = snap(w * rainX[i])
            val ry = snap(bottom * (0.35f + ((animTick + i * 2) % 4) * 0.12f))
            canvas.drawRect(rx, ry, rx + px, ry + px * 2f, rectPaint)
        }
    }

    private fun drawCurtains(canvas: Canvas, w: Float, bottom: Float) {
        val curtainW = snap((w * 0.14f).coerceIn(px * 12f, px * 26f))
        // 左カーテン
        rectPaint.color = PixelDeskPalette.CURTAIN_BASE
        canvas.drawRect(0f, 0f, curtainW, bottom, rectPaint)
        rectPaint.color = PixelDeskPalette.CURTAIN_SHADOW
        canvas.drawRect(curtainW - px * 2f, 0f, curtainW, bottom, rectPaint)
        canvas.drawRect(curtainW * 0.45f, 0f, curtainW * 0.45f + px, bottom, rectPaint)

        // 右カーテン
        val rightL = w - curtainW
        rectPaint.color = PixelDeskPalette.CURTAIN_BASE
        canvas.drawRect(rightL, 0f, w, bottom, rectPaint)
        rectPaint.color = PixelDeskPalette.CURTAIN_SHADOW
        canvas.drawRect(rightL, 0f, rightL + px * 2f, bottom, rectPaint)
        canvas.drawRect(rightL + curtainW * 0.55f, 0f, rightL + curtainW * 0.55f + px, bottom, rectPaint)

        // カーテンの小さな星ドット柄
        rectPaint.color = 0xFFE3A6A1.toInt()
        for (row in 1..3) {
            val cy = snap(bottom * row * 0.24f)
            canvas.drawRect(px * 3f, cy, px * 4f, cy + px, rectPaint)
            canvas.drawRect(w - px * 5f, cy + px, w - px * 4f, cy + px * 2f, rectPaint)
        }
    }

    private fun drawFairyLights(canvas: Canvas, w: Float, bottom: Float) {
        val startX = w * 0.13f
        val endX = w * 0.87f
        val span = endX - startX
        val count = 11
        rectPaint.color = PixelDeskPalette.INK_OUTLINE
        var prevX = startX
        var prevY = px * 2f
        for (i in 0..count) {
            val t = i.toFloat() / count.toFloat()
            val sag = 4f * t * (1f - t)
            val lx = snap(startX + span * t)
            val ly = snap(px * 2f + sag * (bottom * 0.22f))
            // 紐
            if (i > 0) {
                val midX = snap((prevX + lx) * 0.5f)
                val midY = snap((prevY + ly) * 0.5f)
                rectPaint.color = 0xFF3A2922.toInt()
                canvas.drawRect(midX, midY, midX + px * 2f, midY + px, rectPaint)
            }
            // 電球
            if (i in 1 until count) {
                val glow = (animTick + i) % 3 == 0
                rectPaint.color = if (glow) 0x55FFE59E else 0x33FFB84D
                canvas.drawRect(lx - px, ly - px, lx + px * 2f, ly + px * 2f, rectPaint)
                rectPaint.color = if (glow) 0xFFFFF5C8.toInt() else PixelDeskPalette.BRASS_BRIGHT
                canvas.drawRect(lx, ly, lx + px, ly + px, rectPaint)
            }
            prevX = lx
            prevY = ly
        }
    }

    private fun drawWoodenSill(canvas: Canvas, w: Float, top: Float, bottom: Float) {
        rectPaint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(0f, top, w, top + px, rectPaint)
        rectPaint.color = PixelDeskPalette.WOOD_HIGHLIGHT
        canvas.drawRect(0f, top + px, w, top + px * 2f, rectPaint)
        rectPaint.color = PixelDeskPalette.WOOD_LIGHT
        canvas.drawRect(0f, top + px * 2f, w, bottom - px * 2f, rectPaint)
        rectPaint.color = PixelDeskPalette.WOOD_DARK
        canvas.drawRect(0f, bottom - px * 2f, w, bottom, rectPaint)
    }

    private fun drawLeftLampAndMug(canvas: Canvas, w: Float, sillY: Float) {
        val lampX = snap((w * 0.08f).coerceAtLeast(px * 6f))
        // ランプの暖かい光輪
        rectPaint.color = 0x2AFFD580
        canvas.drawRect(lampX - px * 4f, sillY - px * 16f, lampX + px * 11f, sillY, rectPaint)
        // 台座・支柱
        rectPaint.color = PixelDeskPalette.BRASS_GOLD
        canvas.drawRect(lampX + px, sillY - px * 2f, lampX + px * 6f, sillY, rectPaint)
        canvas.drawRect(lampX + px * 3f, sillY - px * 9f, lampX + px * 4f, sillY - px * 2f, rectPaint)
        // クリーム色の傘
        rectPaint.color = PixelDeskPalette.CREAM_TEXT
        canvas.drawRect(lampX, sillY - px * 13f, lampX + px * 7f, sillY - px * 9f, rectPaint)
        rectPaint.color = PixelDeskPalette.PARCHMENT_CARD
        canvas.drawRect(lampX + px, sillY - px * 15f, lampX + px * 6f, sillY - px * 13f, rectPaint)
        rectPaint.color = PixelDeskPalette.LAMP_GLOW
        canvas.drawRect(lampX + px, sillY - px * 9f, lampX + px * 6f, sillY - px * 8f, rectPaint)

        // マグカップ＋湯気
        val mugX = lampX + px * 9f
        rectPaint.color = PixelDeskPalette.CREAM_TEXT
        canvas.drawRect(mugX, sillY - px * 5f, mugX + px * 4f, sillY, rectPaint)
        canvas.drawRect(mugX + px * 4f, sillY - px * 4f, mugX + px * 5f, sillY - px, rectPaint)
        rectPaint.color = PixelDeskPalette.STAMP_CRIMSON
        canvas.drawRect(mugX + px, sillY - px * 3f, mugX + px * 3f, sillY - px * 2f, rectPaint)
        // ゆらぐ湯気
        val steamShift = if (animTick % 2 == 0) 0f else px
        rectPaint.color = 0x88FFF4DC.toInt()
        canvas.drawRect(mugX + px + steamShift, sillY - px * 7f, mugX + px * 2f + steamShift, sillY - px * 6f, rectPaint)
        canvas.drawRect(mugX + px * 2f - steamShift, sillY - px * 9f, mugX + px * 3f - steamShift, sillY - px * 8f, rectPaint)
    }

    private fun drawRightCandleAndNotes(canvas: Canvas, w: Float, sillY: Float) {
        val candleX = snap(w - (w * 0.11f).coerceAtLeast(px * 12f))
        // キャンドルの炎＋光
        val flameShift = if (animTick % 2 == 0) 0f else px
        rectPaint.color = 0x33FFB84D
        canvas.drawRect(candleX - px * 2f, sillY - px * 12f, candleX + px * 6f, sillY - px * 4f, rectPaint)
        rectPaint.color = PixelDeskPalette.LAMP_GLOW
        canvas.drawRect(candleX + px + flameShift * 0.5f, sillY - px * 9f, candleX + px * 2f + flameShift * 0.5f, sillY - px * 7f, rectPaint)
        rectPaint.color = PixelDeskPalette.BRASS_GOLD
        canvas.drawRect(candleX + px, sillY - px * 7f, candleX + px * 3f, sillY - px * 6f, rectPaint)
        // ガラス瓶キャンドル
        rectPaint.color = PixelDeskPalette.PARCHMENT_CARD
        canvas.drawRect(candleX, sillY - px * 6f, candleX + px * 4f, sillY, rectPaint)
        rectPaint.color = PixelDeskPalette.WOOD_MID
        canvas.drawRect(candleX, sillY - px * 3f, candleX + px * 4f, sillY - px, rectPaint)

        // 窓枠に貼った小さな付箋（タブに応じたアクセント色）
        val noteX = candleX - px * 7f
        rectPaint.color = when (activeTab) {
            VisualDeskTab.ALBUM -> TagNoteTone.HONEY.fillColor
            VisualDeskTab.STANDS -> TagNoteTone.PEACH.fillColor
            VisualDeskTab.TAGS -> TagNoteTone.SAGE.fillColor
            VisualDeskTab.BUILDER -> TagNoteTone.LAVENDER.fillColor
        }
        canvas.drawRect(noteX, sillY - px * 6f, noteX + px * 5f, sillY - px, rectPaint)
        rectPaint.color = PixelDeskPalette.STAMP_CRIMSON
        canvas.drawRect(noteX + px * 2f, sillY - px * 6f, noteX + px * 3f, sillY - px * 5f, rectPaint)
    }

    private fun drawCenterBoothPlaque(canvas: Canvas, w: Float, sillY: Float) {
        val plaqueW = (w * 0.54f).coerceIn(px * 64f, px * 140f)
        val plaqueH = (sillY - px * 6f).coerceAtLeast(px * 16f)
        val left = snap((w - plaqueW) * 0.5f)
        val top = snap((sillY - plaqueH) * 0.55f)
        val right = left + plaqueW
        val bottom = top + plaqueH

        // 外枠（暗いインク＋木製プレート＋真鍮リベット）
        rectPaint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(left - px, top, right + px, bottom, rectPaint)
        canvas.drawRect(left, top - px, right, bottom + px, rectPaint)

        rectPaint.color = PixelDeskPalette.WOOD_DARK
        canvas.drawRect(left, top, right, bottom, rectPaint)

        rectPaint.color = PixelDeskPalette.WOOD_HIGHLIGHT
        canvas.drawRect(left, top, right - px, top + px, rectPaint)
        canvas.drawRect(left, top, left + px, bottom - px, rectPaint)

        rectPaint.color = PixelDeskPalette.WOOD_DEEP
        canvas.drawRect(left + px, bottom - px, right, bottom, rectPaint)
        canvas.drawRect(right - px, top + px, right, bottom, rectPaint)

        // 四隅の真鍮鋲
        rectPaint.color = PixelDeskPalette.BRASS_GOLD
        canvas.drawRect(left + px * 2f, top + px * 2f, left + px * 3f, top + px * 3f, rectPaint)
        canvas.drawRect(right - px * 3f, top + px * 2f, right - px * 2f, top + px * 3f, rectPaint)

        // タイトル（英字コード + 日本語ラベル）
        val textLeft = left + px * 5f
        val codeY = top + plaqueH * 0.42f
        canvas.drawText(activeTab.codeLabel, textLeft, codeY, hudPaint)

        val jpY = bottom - px * 3.5f
        canvas.drawText(activeTab.jpLabel, textLeft, jpY, jpPaint)

        // 右側の真鍮カウンター札
        val badgeTextW = badgePaint.measureText(counterText)
        val badgePadX = px * 3f
        val badgeW = badgeTextW + badgePadX * 2f
        val badgeH = px * 8.5f
        val badgeRight = right - px * 4f
        val badgeLeft = (badgeRight - badgeW).coerceAtLeast(textLeft + px * 28f)
        val badgeTop = snap(top + (plaqueH - badgeH) * 0.5f)
        if (badgeRight - badgeLeft >= badgeTextW + px * 2f) {
            rectPaint.color = PixelDeskPalette.INK_OUTLINE
            canvas.drawRect(badgeLeft - px, badgeTop - px, badgeRight + px, badgeTop + badgeH + px, rectPaint)
            rectPaint.color = PixelDeskPalette.BRASS_GOLD
            canvas.drawRect(badgeLeft, badgeTop, badgeRight, badgeTop + badgeH, rectPaint)
            rectPaint.color = PixelDeskPalette.BRASS_BRIGHT
            canvas.drawRect(badgeLeft, badgeTop, badgeRight, badgeTop + px, rectPaint)
            val fm = badgePaint.fontMetrics
            val textY = badgeTop + (badgeH - fm.ascent - fm.descent) * 0.5f
            canvas.drawText(counterText, badgeLeft + badgePadX, textY, badgePaint)
        }
    }

    private fun snap(v: Float): Float = (v / px).roundToInt() * px

    companion object {
        private const val TICK_INTERVAL_MS = 850L
    }
}
