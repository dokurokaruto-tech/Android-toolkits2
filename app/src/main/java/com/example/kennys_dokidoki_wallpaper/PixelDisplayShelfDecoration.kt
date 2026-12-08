package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * イメージセット一覧の各行の下に、暖かい木製のディスプレイ棚板を描く ItemDecoration。
 * カードが宙に浮かず、棚の上にずらりと飾られている感触を与える。
 */
internal class PixelDisplayShelfDecoration(context: Context) : RecyclerView.ItemDecoration() {

    private val dp = context.resources.displayMetrics.density
    private val px = (dp * 2f).coerceAtLeast(2f)
    private val shelfHeightPx = (12 * dp).toInt()
    private val paint = Paint().apply {
        isAntiAlias = false
        style = Paint.Style.FILL
    }

    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        outRect.set(
            (4 * dp).toInt(),
            (6 * dp).toInt(),
            (4 * dp).toInt(),
            shelfHeightPx
        )
    }

    override fun onDraw(canvas: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val w = parent.width.toFloat()
        if (w <= px * 4f) {
            return
        }
        val drawnBottoms = HashSet<Int>()
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            val rowBottom = child.bottom
            if (!drawnBottoms.add(rowBottom)) {
                continue
            }
            val top = rowBottom.toFloat() - px
            val bottom = top + shelfHeightPx.toFloat()

            // 棚板の上縁インク・ハイライト・木目・落ち影
            paint.color = PixelDeskPalette.INK_OUTLINE
            canvas.drawRect(0f, top, w, top + px, paint)
            paint.color = PixelDeskPalette.WOOD_HIGHLIGHT
            canvas.drawRect(0f, top + px, w, top + px * 2f, paint)
            paint.color = PixelDeskPalette.WOOD_MID
            canvas.drawRect(0f, top + px * 2f, w, bottom - px * 2f, paint)
            paint.color = PixelDeskPalette.WOOD_DEEP
            canvas.drawRect(0f, bottom - px * 2f, w, bottom, paint)
        }
    }
}
