package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.FrameLayout
import kotlin.math.roundToInt

/**
 * 「全画像」を机の上に置かれた分厚いレザーアルバム（コレクターズバインダー）に見せる枠組みコンテナ。
 *
 * - 外周：暖かいウォールナット木目の作業机
 * - 右辺・下辺：何層にも重なった紙の厚み（分厚い本エッジ）
 * - 左辺：プラム色レザー背表紙と金属製バインダーリング
 * - 内側：金箔ステッチとビロード調ポケットページ
 */
internal class PixelAlbumBinderFrameView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val dp = context.resources.displayMetrics.density
    private val px = (dp * 2f).coerceAtLeast(2f)
    private val paint = Paint().apply {
        isAntiAlias = false
        style = Paint.Style.FILL
    }
    private val folioPaint = Paint().apply {
        isAntiAlias = false
        color = PixelDeskPalette.BRASS_GOLD
        typeface = PixelFontHelper.typeface(context, PixelFontRole.DISPLAY_HUD)
        textSize = 9.5f * context.resources.displayMetrics.scaledDensity
    }

    private var pageBadgeText: String = "P.1 / 1"
    private var albumTitleText: String = "MY COLLECTION"

    init {
        setWillNotDraw(false)
        val padLeft = (22 * dp).toInt()
        val padTop = (18 * dp).toInt()
        val padRight = (16 * dp).toInt()
        val padBottom = (16 * dp).toInt()
        setPadding(padLeft, padTop, padRight, padBottom)
    }

    fun updateFolio(pageBadge: String, title: String = "MY COLLECTION") {
        if (pageBadgeText == pageBadge && albumTitleText == title) {
            return
        }
        pageBadgeText = pageBadge
        albumTitleText = title
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= px * 16f || h <= px * 16f) {
            return
        }

        drawDeskWoodBackdrop(canvas, w, h)

        val deskMarginH = snap(px * 2f)
        val deskMarginTop = snap(px * 2f)
        val thickness = snap(px * 4f)
        val coverL = deskMarginH
        val coverT = deskMarginTop
        val coverR = w - deskMarginH - thickness
        val coverB = h - deskMarginTop - thickness

        drawBookThickness(canvas, coverL, coverT, coverR, coverB, thickness)
        drawLeatherCoverAndPage(canvas, coverL, coverT, coverR, coverB)
        drawBinderRings(canvas, coverL, coverT, coverB)
        drawFolioHeader(canvas, coverL, coverT, coverR)
    }

    private fun drawDeskWoodBackdrop(canvas: Canvas, w: Float, h: Float) {
        paint.color = PixelDeskPalette.WOOD_DEEP
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.color = PixelDeskPalette.WOOD_DARK
        var y = px * 3f
        while (y < h) {
            canvas.drawRect(0f, y, w, y + px * 2f, paint)
            y += px * 7f
        }
    }

    private fun drawBookThickness(
        canvas: Canvas,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        thickness: Float
    ) {
        // 机へのハード影
        paint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(l + thickness, t + thickness, r + thickness + px, b + thickness + px, paint)

        // 右側の何層ものページ断面（クリームと影の交互ピクセル縞）
        var step = 0f
        var layer = 0
        while (step < thickness) {
            paint.color = when (layer % 3) {
                0 -> PixelDeskPalette.PARCHMENT_CARD
                1 -> PixelDeskPalette.PARCHMENT_SHADOW
                else -> PixelDeskPalette.WOOD_HIGHLIGHT
            }
            canvas.drawRect(r + step, t + px * 2f + step * 0.5f, r + step + px, b + step, paint)
            canvas.drawRect(l + px * 3f + step * 0.5f, b + step, r + step + px, b + step + px, paint)
            step += px
            layer++
        }

        // 裏表紙のプラム革縁
        paint.color = PixelDeskPalette.LEATHER_DEEP
        canvas.drawRect(r + thickness - px, t + px * 2f, r + thickness, b + thickness, paint)
        canvas.drawRect(l + px * 2f, b + thickness - px, r + thickness, b + thickness, paint)
    }

    private fun drawLeatherCoverAndPage(canvas: Canvas, l: Float, t: Float, r: Float, b: Float) {
        // 外枠ダークインク
        paint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(l - px, t, r + px, b, paint)
        canvas.drawRect(l, t - px, r, b + px, paint)

        // プラム・バーガンディの厚手レザー表紙
        paint.color = PixelDeskPalette.LEATHER_BASE
        canvas.drawRect(l, t, r, b, paint)

        // 左背表紙の少し明るい革帯
        val spineW = snap(px * 8f)
        paint.color = PixelDeskPalette.LEATHER_LIGHT
        canvas.drawRect(l + px, t + px, l + spineW, b - px, paint)
        paint.color = PixelDeskPalette.LEATHER_DEEP
        canvas.drawRect(l + spineW, t + px, l + spineW + px, b - px, paint)

        // 内側ビロード・カードポケット台紙
        val pageL = l + spineW + px * 2f
        val pageT = t + px * 7f
        val pageR = r - px * 3f
        val pageB = b - px * 3f
        paint.color = PixelDeskPalette.INK_OUTLINE
        canvas.drawRect(pageL - px, pageT - px, pageR + px, pageB + px, paint)
        paint.color = PixelDeskPalette.LEATHER_DEEP
        canvas.drawRect(pageL, pageT, pageR, pageB, paint)

        // 金箔ステッチ（上辺・下辺）
        paint.color = PixelDeskPalette.BRASS_DARK
        var sx = pageL + px
        while (sx + px * 2f < pageR) {
            canvas.drawRect(sx, t + px * 1.5f, sx + px * 2f, t + px * 2.5f, paint)
            canvas.drawRect(sx, b - px * 2f, sx + px * 2f, b - px, paint)
            sx += px * 4f
        }

        // 右上・右下の真鍮コーナー金具
        paint.color = PixelDeskPalette.BRASS_GOLD
        canvas.drawRect(r - px * 5f, t + px, r - px, t + px * 2f, paint)
        canvas.drawRect(r - px * 2f, t + px, r - px, t + px * 5f, paint)
        canvas.drawRect(r - px * 5f, b - px * 2f, r - px, b - px, paint)
        canvas.drawRect(r - px * 2f, b - px * 5f, r - px, b - px, paint)
    }

    private fun drawBinderRings(canvas: Canvas, l: Float, t: Float, b: Float) {
        val usableH = b - t - px * 16f
        if (usableH <= px * 16f) {
            return
        }
        val ringCount = 5
        val ringL = l + px * 1.5f
        val ringR = l + px * 10.5f
        for (i in 0 until ringCount) {
            val frac = (i + 0.5f) / ringCount.toFloat()
            val ry = snap(t + px * 10f + usableH * frac)
            // 穴（パンチホール）
            paint.color = PixelDeskPalette.INK_OUTLINE
            canvas.drawRect(ringR - px * 2f, ry - px, ringR + px, ry + px * 3f, paint)
            // リング本体（金属真鍮ハイライト＋影）
            paint.color = PixelDeskPalette.INK_OUTLINE
            canvas.drawRect(ringL - px, ry - px, ringR + px, ry + px * 3f, paint)
            paint.color = PixelDeskPalette.BRASS_DARK
            canvas.drawRect(ringL, ry + px, ringR, ry + px * 2f, paint)
            paint.color = PixelDeskPalette.BRASS_GOLD
            canvas.drawRect(ringL, ry, ringR, ry + px, paint)
            paint.color = PixelDeskPalette.BRASS_BRIGHT
            canvas.drawRect(ringL + px * 2f, ry, ringL + px * 5f, ry + px, paint)
        }
    }

    private fun drawFolioHeader(canvas: Canvas, l: Float, t: Float, r: Float) {
        val spineW = snap(px * 8f)
        val textY = t + px * 5.6f
        // 三日月エンブレム（5x5ピクセル）
        val moonX = l + spineW + px * 2.5f
        val moonY = t + px * 2.4f
        paint.color = PixelDeskPalette.BRASS_BRIGHT
        canvas.drawRect(moonX + px, moonY, moonX + px * 3f, moonY + px * 3f, paint)
        canvas.drawRect(moonX, moonY + px, moonX + px * 2f, moonY + px * 2f, paint)
        paint.color = PixelDeskPalette.LEATHER_BASE
        canvas.drawRect(moonX + px * 2f, moonY + px, moonX + px * 3f, moonY + px * 2f, paint)

        canvas.drawText(albumTitleText, moonX + px * 5f, textY, folioPaint)

        val badgeW = folioPaint.measureText(pageBadgeText)
        canvas.drawText(pageBadgeText, (r - px * 6f - badgeW).coerceAtLeast(moonX + px * 42f), textY, folioPaint)
    }

    private fun snap(v: Float): Float = (v / px).roundToInt() * px
}
