package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import java.io.File
import kotlin.math.min

enum class MusicWallpaperAction {
    PLAY_PAUSE,
    PREVIOUS,
    NEXT,
    NONE
}

/**
 * ミュージック再生画面をライブ壁紙 Canvas 上へ直接描画し、
 * ホーム画面タップのボタン当たり判定を提供するレンダラー。
 */
internal class MusicWallpaperRenderer {

    companion object {
        private const val BG_TOP_COLOR = 0xFF14111C.toInt()
        private const val BG_BOTTOM_COLOR = 0xFF0A090F.toInt()
        private const val ACCENT_COLOR = 0xFFD0BCFF.toInt()
        private const val SURFACE_COLOR = 0xFF231F2E.toInt()
        private const val MUTED_TEXT_COLOR = 0xFFB8B2C8.toInt()
        private const val TRACK_BAR_BG = 0x44FFFFFF
        private const val MAX_ART_DECODE_PX = 720
        private const val HIT_SLOP_RATIO = 0.25f
    }

    private var cachedArtPath: String? = null
    private var cachedArtBitmap: Bitmap? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        alpha = 56
    }
    private val scrimPaint = Paint().apply {
        color = 0xB80E0C14.toInt()
    }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = SURFACE_COLOR
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MUTED_TEXT_COLOR
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val tagPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT_COLOR
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MUTED_TEXT_COLOR
        typeface = Typeface.MONOSPACE
    }
    private val barBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TRACK_BAR_BG
    }
    private val barFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT_COLOR
    }
    private val playCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ACCENT_COLOR
    }
    private val sideCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33FFFFFF
    }
    private val iconDarkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF14111C.toInt()
        style = Paint.Style.FILL
    }
    private val iconLightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val prevRect = RectF()
    private val playPauseRect = RectF()
    private val nextRect = RectF()
    private val artRect = RectF()

    fun draw(canvas: Canvas, state: MusicPlaybackState, library: MusicLibrarySnapshot) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        if (w <= 0f || h <= 0f) {
            return
        }
        val track = state.currentTrack ?: library.tracks.firstOrNull()
        val art = resolveArtBitmap(track?.artPath ?: track?.thumbPath)

        drawBackground(canvas, w, h, art)

        val unit = min(w, h)
        val artSize = unit * 0.62f
        val artLeft = (w - artSize) / 2f
        val artTop = h * 0.16f
        artRect.set(artLeft, artTop, artLeft + artSize, artTop + artSize)
        drawAlbumArt(canvas, art, artRect, unit * 0.045f)

        val contentWidth = w * 0.84f
        titlePaint.textSize = unit * 0.056f
        artistPaint.textSize = unit * 0.038f
        tagPaint.textSize = unit * 0.031f
        timePaint.textSize = unit * 0.030f

        val titleY = artRect.bottom + unit * 0.10f
        val titleText = track?.title?.ifBlank { "No Title" } ?: "再生する曲がありません"
        val ellipsizedTitle = TextUtils.ellipsize(titleText, titlePaint, contentWidth, TextUtils.TruncateAt.END).toString()
        canvas.drawText(ellipsizedTitle, w / 2f, titleY, titlePaint)

        val artistY = titleY + unit * 0.062f
        val artistText = if (track != null) {
            val sub = listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" · ")
            sub.ifBlank { "Unknown Artist" }
        } else {
            "タップで再生を開始"
        }
        val ellipsizedArtist = TextUtils.ellipsize(artistText, artistPaint, contentWidth, TextUtils.TruncateAt.END).toString()
        canvas.drawText(ellipsizedArtist, w / 2f, artistY, artistPaint)

        val tagsY = artistY + unit * 0.052f
        val tagsLine = track?.effectiveTags()?.take(5)?.joinToString("  ") { "#$it" }.orEmpty()
        if (tagsLine.isNotEmpty()) {
            val ellipsizedTags = TextUtils.ellipsize(tagsLine, tagPaint, contentWidth, TextUtils.TruncateAt.END).toString()
            canvas.drawText(ellipsizedTags, w / 2f, tagsY, tagPaint)
        }

        // 再生プログレスバー
        val barTop = tagsY + unit * 0.065f
        val barLeft = (w - contentWidth) / 2f
        val barRight = barLeft + contentWidth
        val barHeight = (unit * 0.012f).coerceAtLeast(4f)
        val barRadius = barHeight / 2f
        canvas.drawRoundRect(barLeft, barTop, barRight, barTop + barHeight, barRadius, barRadius, barBgPaint)

        val fraction = if (state.durationMs > 0L) {
            (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        if (fraction > 0f) {
            canvas.drawRoundRect(
                barLeft,
                barTop,
                barLeft + contentWidth * fraction,
                barTop + barHeight,
                barRadius,
                barRadius,
                barFillPaint
            )
        }

        val timeY = barTop + barHeight + unit * 0.044f
        timePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(MusicDrivePolicy.formatDuration(state.positionMs), barLeft, timeY, timePaint)
        timePaint.textAlign = Paint.Align.RIGHT
        val durMs = if (state.durationMs > 0L) state.durationMs else (track?.durationMs ?: 0L)
        canvas.drawText(MusicDrivePolicy.formatDuration(durMs), barRight, timeY, timePaint)

        // コントロールボタン (前へ / 再生・停止 / 次へ)
        val controlsCenterY = timeY + unit * 0.13f
        val playRadius = unit * 0.095f
        val sideRadius = unit * 0.068f
        val spacing = unit * 0.24f

        playPauseRect.set(
            w / 2f - playRadius,
            controlsCenterY - playRadius,
            w / 2f + playRadius,
            controlsCenterY + playRadius
        )
        prevRect.set(
            w / 2f - spacing - sideRadius,
            controlsCenterY - sideRadius,
            w / 2f - spacing + sideRadius,
            controlsCenterY + sideRadius
        )
        nextRect.set(
            w / 2f + spacing - sideRadius,
            controlsCenterY - sideRadius,
            w / 2f + spacing + sideRadius,
            controlsCenterY + sideRadius
        )

        canvas.drawCircle(prevRect.centerX(), prevRect.centerY(), sideRadius, sideCirclePaint)
        canvas.drawCircle(nextRect.centerX(), nextRect.centerY(), sideRadius, sideCirclePaint)
        canvas.drawCircle(playPauseRect.centerX(), playPauseRect.centerY(), playRadius, playCirclePaint)

        drawPrevIcon(canvas, prevRect.centerX(), prevRect.centerY(), sideRadius * 0.45f)
        drawNextIcon(canvas, nextRect.centerX(), nextRect.centerY(), sideRadius * 0.45f)
        if (state.isPlaying) {
            drawPauseIcon(canvas, playPauseRect.centerX(), playPauseRect.centerY(), playRadius * 0.42f)
        } else {
            drawPlayIcon(canvas, playPauseRect.centerX(), playPauseRect.centerY(), playRadius * 0.44f)
        }
    }

    fun hitTest(x: Float, y: Float): MusicWallpaperAction {
        if (containsWithSlop(playPauseRect, x, y) || artRect.contains(x, y)) {
            return MusicWallpaperAction.PLAY_PAUSE
        }
        if (containsWithSlop(prevRect, x, y)) {
            return MusicWallpaperAction.PREVIOUS
        }
        if (containsWithSlop(nextRect, x, y)) {
            return MusicWallpaperAction.NEXT
        }
        return MusicWallpaperAction.NONE
    }

    fun release() {
        cachedArtBitmap?.recycle()
        cachedArtBitmap = null
        cachedArtPath = null
    }

    private fun containsWithSlop(rect: RectF, x: Float, y: Float): Boolean {
        if (rect.isEmpty) {
            return false
        }
        val slop = rect.width() * HIT_SLOP_RATIO
        return x >= rect.left - slop &&
            x <= rect.right + slop &&
            y >= rect.top - slop &&
            y <= rect.bottom + slop
    }

    private fun drawBackground(canvas: Canvas, w: Float, h: Float, art: Bitmap?) {
        bgPaint.shader = LinearGradient(0f, 0f, 0f, h, BG_TOP_COLOR, BG_BOTTOM_COLOR, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        if (art == null || art.isRecycled) {
            return
        }
        val scale = maxOf(w / art.width.toFloat(), h / art.height.toFloat())
        val dw = art.width * scale
        val dh = art.height * scale
        val left = (w - dw) / 2f
        val top = (h - dh) / 2f
        canvas.drawBitmap(art, null, RectF(left, top, left + dw, top + dh), backdropPaint)
        canvas.drawRect(0f, 0f, w, h, scrimPaint)
    }

    private fun drawAlbumArt(canvas: Canvas, art: Bitmap?, rect: RectF, radius: Float) {
        canvas.drawRoundRect(rect, radius, radius, cardPaint)
        if (art == null || art.isRecycled) {
            // ジャケット未設定時は音符シンボルを描画
            val cx = rect.centerX()
            val cy = rect.centerY()
            val r = rect.width() * 0.08f
            canvas.drawCircle(cx - r * 0.4f, cy + r * 0.7f, r, playCirclePaint)
            canvas.drawRect(cx + r * 0.2f, cy - r * 1.5f, cx + r * 0.65f, cy + r * 0.7f, playCirclePaint)
            canvas.drawRect(cx + r * 0.2f, cy - r * 1.5f, cx + r * 1.6f, cy - r * 1.0f, playCirclePaint)
            return
        }
        val save = canvas.save()
        val clip = Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }
        canvas.clipPath(clip)
        val src = centerCropSrc(art.width, art.height)
        canvas.drawBitmap(art, src, rect, artPaint)
        canvas.restoreToCount(save)
    }

    private fun centerCropSrc(bw: Int, bh: Int): Rect {
        val edge = min(bw, bh)
        val left = (bw - edge) / 2
        val top = (bh - edge) / 2
        return Rect(left, top, left + edge, top + edge)
    }

    private fun drawPlayIcon(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val path = Path().apply {
            moveTo(cx - s * 0.55f, cy - s * 0.85f)
            lineTo(cx + s * 0.95f, cy)
            lineTo(cx - s * 0.55f, cy + s * 0.85f)
            close()
        }
        canvas.drawPath(path, iconDarkPaint)
    }

    private fun drawPauseIcon(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val barW = s * 0.42f
        val gap = s * 0.24f
        canvas.drawRoundRect(cx - gap - barW, cy - s * 0.8f, cx - gap, cy + s * 0.8f, 4f, 4f, iconDarkPaint)
        canvas.drawRoundRect(cx + gap, cy - s * 0.8f, cx + gap + barW, cy + s * 0.8f, 4f, 4f, iconDarkPaint)
    }

    private fun drawPrevIcon(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val barW = s * 0.26f
        canvas.drawRect(cx - s * 0.85f, cy - s * 0.75f, cx - s * 0.85f + barW, cy + s * 0.75f, iconLightPaint)
        val tri = Path().apply {
            moveTo(cx + s * 0.85f, cy - s * 0.75f)
            lineTo(cx - s * 0.45f, cy)
            lineTo(cx + s * 0.85f, cy + s * 0.75f)
            close()
        }
        canvas.drawPath(tri, iconLightPaint)
    }

    private fun drawNextIcon(canvas: Canvas, cx: Float, cy: Float, s: Float) {
        val barW = s * 0.26f
        canvas.drawRect(cx + s * 0.85f - barW, cy - s * 0.75f, cx + s * 0.85f, cy + s * 0.75f, iconLightPaint)
        val tri = Path().apply {
            moveTo(cx - s * 0.85f, cy - s * 0.75f)
            lineTo(cx + s * 0.45f, cy)
            lineTo(cx - s * 0.85f, cy + s * 0.75f)
            close()
        }
        canvas.drawPath(tri, iconLightPaint)
    }

    private fun resolveArtBitmap(path: String?): Bitmap? {
        if (path == cachedArtPath && cachedArtBitmap?.isRecycled == false) {
            return cachedArtBitmap
        }
        cachedArtBitmap?.recycle()
        cachedArtBitmap = null
        cachedArtPath = path
        if (path.isNullOrBlank()) {
            return null
        }
        val file = File(path)
        if (!file.isFile) {
            return null
        }
        val decoded = decodeSampled(file)
        cachedArtBitmap = decoded
        return decoded
    }

    private fun decodeSampled(file: File): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (maxDim / sample > MAX_ART_DECODE_PX) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()
    }
}
