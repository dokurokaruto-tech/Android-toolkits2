package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable

internal object PixelDeskPalette {
    const val INK_OUTLINE = 0xFF150C08.toInt()
    const val INK_TEXT = 0xFF2B1A12.toInt()

    const val WOOD_DEEP = 0xFF23140E.toInt()
    const val WOOD_DARK = 0xFF331E15.toInt()
    const val WOOD_MID = 0xFF4A2D1F.toInt()
    const val WOOD_LIGHT = 0xFF69422D.toInt()
    const val WOOD_HIGHLIGHT = 0xFF8B5B3E.toInt()

    const val LEATHER_DEEP = 0xFF1B0D17.toInt()
    const val LEATHER_BASE = 0xFF2C1525.toInt()
    const val LEATHER_LIGHT = 0xFF442139.toInt()
    const val LEATHER_STITCH = 0xFF754362.toInt()
    const val POCKET_BG = 0xFF160B13.toInt()
    const val POCKET_BORDER = 0xFF5A314C.toInt()

    const val CREAM_TEXT = 0xFFF7E8D0.toInt()
    const val PARCHMENT_SOFT = 0xFFD9C1A3.toInt()
    const val PARCHMENT_MUTED = 0xFFA6896D.toInt()
    const val PARCHMENT_CARD = 0xFFF2DFC1.toInt()
    const val PARCHMENT_SHADOW = 0xFFCBB089.toInt()

    const val BRASS_BRIGHT = 0xFFF5D47A.toInt()
    const val BRASS_GOLD = 0xFFD9A648.toInt()
    const val BRASS_DARK = 0xFF8C6423.toInt()

    const val STAMP_CRIMSON = 0xFFD6493E.toInt()
    const val STAMP_CRIMSON_LIGHT = 0xFFF06C5E.toInt()
    const val STAMP_CRIMSON_DARK = 0xFF8F2822.toInt()
    const val STAMP_SAGE = 0xFF5DB572.toInt()
    const val STAMP_ROSE = 0xFFE88BA7.toInt()
    const val LAMP_GLOW = 0xFFFFE59E.toInt()

    const val CORK_DARK = 0xFF422A1B.toInt()
    const val CORK_BASE = 0xFF5A3B27.toInt()
    const val CORK_SPECK = 0xFF6F4B33.toInt()

    const val SKY_TOP = 0xFF10152B.toInt()
    const val SKY_BOTTOM = 0xFF1E2445.toInt()
    const val CURTAIN_BASE = 0xFFA85A63.toInt()
    const val CURTAIN_SHADOW = 0xFF733942.toInt()
}

internal enum class PixelTextureKind {
    NONE,
    WOOD_GRAIN,
    LEATHER_STITCH,
    CORK_DITHER,
    RIVETS
}

internal enum class PixelBevelState {
    RAISED,
    PRESSED,
    RECESSED
}

/**
 * 16bit ゲーム風の段差コーナー＆ハードエッジ陰影を描くピクセルパネル Drawable。
 * ぼかしを使わずピクセルグリッド単位（pixelUnit）で輪郭と立体感を刻む。
 */
internal class PixelPanelDrawable(
    private val pixelUnit: Float,
    private val fillColor: Int,
    private val highlightColor: Int,
    private val shadowColor: Int,
    private val outlineColor: Int = PixelDeskPalette.INK_OUTLINE,
    private val bevelState: PixelBevelState = PixelBevelState.RAISED,
    private val textureKind: PixelTextureKind = PixelTextureKind.NONE,
    private val accentColor: Int = PixelDeskPalette.BRASS_GOLD
) : Drawable() {

    private val paint = Paint().apply {
        isAntiAlias = false
        style = Paint.Style.FILL
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val px = pixelUnit.coerceAtLeast(2f)
        if (w <= px * 4f || h <= px * 4f) {
            paint.color = fillColor
            canvas.drawRect(b, paint)
            return
        }

        val left = b.left.toFloat()
        val top = b.top.toFloat()
        val right = b.right.toFloat()
        val bottom = b.bottom.toFloat()

        // 1. 外周1px（pixelUnit）段差インク枠（角を1ドット欠けさせてピクセル感を作る）
        paint.color = outlineColor
        canvas.drawRect(left + px, top, right - px, bottom, paint)
        canvas.drawRect(left, top + px, right, bottom - px, paint)

        // 2. 内側ベース塗り
        val inL = left + px
        val inT = top + px
        val inR = right - px
        val inB = bottom - px
        paint.color = fillColor
        canvas.drawRect(inL, inT, inR, inB, paint)

        // 3. テクスチャディテール（木目 / レザー縫い目 / コルク粒 / 真鍮リベット）
        drawTexture(canvas, inL, inT, inR, inB, px)

        // 4. 立体ベベル（RAISED は上左明・下右暗、RECESSED/PRESSED は反転）
        val topLeftColor = when (bevelState) {
            PixelBevelState.RAISED -> highlightColor
            PixelBevelState.PRESSED, PixelBevelState.RECESSED -> shadowColor
        }
        val bottomRightColor = when (bevelState) {
            PixelBevelState.RAISED -> shadowColor
            PixelBevelState.PRESSED -> fillColor
            PixelBevelState.RECESSED -> highlightColor
        }
        paint.color = topLeftColor
        canvas.drawRect(inL, inT, inR - px, inT + px, paint)
        canvas.drawRect(inL, inT, inL + px, inB - px, paint)

        paint.color = bottomRightColor
        canvas.drawRect(inL + px, inB - px, inR, inB, paint)
        canvas.drawRect(inR - px, inT + px, inR, inB, paint)

        if (textureKind == PixelTextureKind.RIVETS && w > px * 10f && h > px * 8f) {
            drawCornerRivets(canvas, inL, inT, inR, inB, px)
        }
    }

    private fun drawTexture(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, px: Float) {
        when (textureKind) {
            PixelTextureKind.NONE, PixelTextureKind.RIVETS -> Unit
            PixelTextureKind.WOOD_GRAIN -> {
                paint.color = shadowColor
                var y = t + px * 4f
                var row = 0
                while (y < b - px * 2f) {
                    canvas.drawRect(l + px, y, r - px, y + px, paint)
                    if (row % 2 == 0) {
                        val knotX = l + ((r - l) * 0.25f)
                        canvas.drawRect(knotX, y - px, knotX + px * 3f, y, paint)
                    }
                    y += px * 6f
                    row++
                }
            }
            PixelTextureKind.LEATHER_STITCH -> {
                paint.color = accentColor
                val inset = px * 2f
                var x = l + inset
                while (x + px * 2f < r - inset) {
                    canvas.drawRect(x, t + inset, x + px * 2f, t + inset + px, paint)
                    canvas.drawRect(x, b - inset - px, x + px * 2f, b - inset, paint)
                    x += px * 4f
                }
            }
            PixelTextureKind.CORK_DITHER -> {
                paint.color = accentColor
                val step = px * 5f
                var row = 0
                var y = t + px * 2f
                while (y < b - px * 2f) {
                    var x = l + px * 2f + if (row % 2 == 0) 0f else px * 2f
                    while (x < r - px * 2f) {
                        canvas.drawRect(x, y, x + px, y + px, paint)
                        x += step
                    }
                    y += step
                    row++
                }
            }
        }
    }

    private fun drawCornerRivets(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, px: Float) {
        val offset = px * 2f
        paint.color = accentColor
        canvas.drawRect(l + offset, t + offset, l + offset + px, t + offset + px, paint)
        canvas.drawRect(r - offset - px, t + offset, r - offset, t + offset + px, paint)
        canvas.drawRect(l + offset, b - offset - px, l + offset + px, b - offset, paint)
        canvas.drawRect(r - offset - px, b - offset - px, r - offset, b - offset, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal object PixelDeskDrawables {

    fun pixelUnit(context: Context): Float =
        (context.resources.displayMetrics.density * 2f).coerceAtLeast(2f)

    fun woodBar(context: Context): Drawable = PixelPanelDrawable(
        pixelUnit = pixelUnit(context),
        fillColor = PixelDeskPalette.WOOD_DARK,
        highlightColor = PixelDeskPalette.WOOD_LIGHT,
        shadowColor = PixelDeskPalette.WOOD_DEEP,
        textureKind = PixelTextureKind.WOOD_GRAIN
    )

    fun woodButton(
        context: Context,
        fill: Int = PixelDeskPalette.WOOD_MID,
        highlight: Int = PixelDeskPalette.WOOD_HIGHLIGHT,
        shadow: Int = PixelDeskPalette.WOOD_DEEP
    ): Drawable {
        val px = pixelUnit(context)
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                PixelPanelDrawable(px, shadow, fill, PixelDeskPalette.INK_OUTLINE, bevelState = PixelBevelState.PRESSED)
            )
            addState(
                intArrayOf(),
                PixelPanelDrawable(px, fill, highlight, shadow, bevelState = PixelBevelState.RAISED)
            )
        }
    }

    fun stampButton(context: Context): Drawable {
        val px = pixelUnit(context)
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                PixelPanelDrawable(
                    px,
                    PixelDeskPalette.STAMP_CRIMSON_DARK,
                    PixelDeskPalette.STAMP_CRIMSON,
                    PixelDeskPalette.INK_OUTLINE,
                    bevelState = PixelBevelState.PRESSED
                )
            )
            addState(
                intArrayOf(),
                PixelPanelDrawable(
                    px,
                    PixelDeskPalette.STAMP_CRIMSON,
                    PixelDeskPalette.STAMP_CRIMSON_LIGHT,
                    PixelDeskPalette.STAMP_CRIMSON_DARK,
                    bevelState = PixelBevelState.RAISED,
                    textureKind = PixelTextureKind.RIVETS,
                    accentColor = PixelDeskPalette.BRASS_BRIGHT
                )
            )
        }
    }

    fun brassPlaque(context: Context): Drawable = PixelPanelDrawable(
        pixelUnit = pixelUnit(context),
        fillColor = PixelDeskPalette.BRASS_GOLD,
        highlightColor = PixelDeskPalette.BRASS_BRIGHT,
        shadowColor = PixelDeskPalette.BRASS_DARK
    )

    fun stickyNote(context: Context, tone: TagNoteTone): Drawable {
        val px = pixelUnit(context)
        return StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                PixelPanelDrawable(px, tone.shadowColor, tone.fillColor, PixelDeskPalette.INK_OUTLINE, bevelState = PixelBevelState.PRESSED)
            )
            addState(
                intArrayOf(),
                PixelPanelDrawable(px, tone.fillColor, tone.highlightColor, tone.shadowColor, bevelState = PixelBevelState.RAISED)
            )
        }
    }

    fun corkPanel(context: Context): Drawable = PixelPanelDrawable(
        pixelUnit = pixelUnit(context),
        fillColor = PixelDeskPalette.CORK_BASE,
        highlightColor = PixelDeskPalette.WOOD_LIGHT,
        shadowColor = PixelDeskPalette.CORK_DARK,
        bevelState = PixelBevelState.RECESSED,
        textureKind = PixelTextureKind.CORK_DITHER,
        accentColor = PixelDeskPalette.CORK_SPECK
    )

    fun leatherCover(context: Context): Drawable = PixelPanelDrawable(
        pixelUnit = pixelUnit(context),
        fillColor = PixelDeskPalette.LEATHER_BASE,
        highlightColor = PixelDeskPalette.LEATHER_LIGHT,
        shadowColor = PixelDeskPalette.LEATHER_DEEP,
        textureKind = PixelTextureKind.LEATHER_STITCH,
        accentColor = PixelDeskPalette.BRASS_GOLD
    )

    fun leatherPocket(context: Context): Drawable = PixelPanelDrawable(
        pixelUnit = pixelUnit(context),
        fillColor = PixelDeskPalette.POCKET_BG,
        highlightColor = PixelDeskPalette.LEATHER_LIGHT,
        shadowColor = PixelDeskPalette.INK_OUTLINE,
        bevelState = PixelBevelState.RECESSED
    )

    fun deskTray(context: Context): Drawable = PixelPanelDrawable(
        pixelUnit = pixelUnit(context),
        fillColor = PixelDeskPalette.WOOD_DARK,
        highlightColor = PixelDeskPalette.WOOD_HIGHLIGHT,
        shadowColor = PixelDeskPalette.WOOD_DEEP,
        textureKind = PixelTextureKind.RIVETS,
        accentColor = PixelDeskPalette.BRASS_GOLD
    )
}
