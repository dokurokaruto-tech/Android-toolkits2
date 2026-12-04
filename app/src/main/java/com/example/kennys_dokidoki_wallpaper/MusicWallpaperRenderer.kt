package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

sealed class MusicWallpaperHit {
    data object None : MusicWallpaperHit()
    data object PlayPause : MusicWallpaperHit()
    data object Previous : MusicWallpaperHit()
    data object Next : MusicWallpaperHit()
    data object Repeat : MusicWallpaperHit()
    data object Shuffle : MusicWallpaperHit()
    data object OpenColorPicker : MusicWallpaperHit()
    data class Seek(val fraction: Float) : MusicWallpaperHit()
}

/**
 * 単色背景（ジャケット自動抽出／曲別手動設定）＋中央正方形ジャケット＋上下UI配置の
 * ミニマルなライブ壁紙ミュージックプレイヤーレンダラー。
 *
 *   [上部UI]   アーティスト・タグ   🎨(背景色)
 *   [中央]     イコライザーバー ＋ 正方形ジャケット（ホームアイコン領域のためタップ非占有）
 *   [下部UI]   曲名 / シークバー / ↺ << ▶ >> 🔀
 */
internal class MusicWallpaperRenderer {

    companion object {
        private const val MAX_ART_DECODE_PX = 960
        private const val HIT_SLOP_RATIO = 0.45f
        private const val EQUALIZER_BAR_COUNT = 56
    }

    private var cachedArtPath: String? = null
    private var cachedArtBitmap: Bitmap? = null

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x55000000
    }
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26000000
    }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val eqPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val topMetaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
    }
    private val topTagPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.LEFT
    }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val barUnfilledPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barFilledPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val artRect = RectF()
    private val paletteRect = RectF()
    private val seekBarRect = RectF()
    private val repeatRect = RectF()
    private val prevRect = RectF()
    private val playPauseRect = RectF()
    private val nextRect = RectF()
    private val shuffleRect = RectF()

    fun draw(canvas: Canvas, state: MusicPlaybackState, library: MusicLibrarySnapshot) {
        val w = canvas.width.toFloat()
        val h = canvas.height.toFloat()
        if (w <= 0f || h <= 0f) {
            return
        }
        val track = state.currentTrack ?: library.tracks.firstOrNull()
        val art = resolveArtBitmap(track?.artPath ?: track?.thumbPath)
        val theme = MusicColorExtractor.resolve(track, art)

        // 1. 単色背景
        canvas.drawColor(theme.backgroundArgb)

        val unit = min(w, h)
        val horizontalMargin = w * 0.08f
        val artSize = w - horizontalMargin * 2f
        val centerY = h * 0.485f
        val artTop = centerY - artSize / 2f
        val artBottom = centerY + artSize / 2f
        artRect.set(horizontalMargin, artTop, w - horizontalMargin, artBottom)

        // 2. 上部UI（アーティスト・タグ＋右上に背景色パレットアイコン）
        drawTopZone(canvas, w, h, unit, horizontalMargin, track, theme)

        // 3. 中央正方形ジャケット＋上辺の繊細なイコライザーバー
        drawEqualizerEdge(canvas, artRect, state, theme.accentArgb, unit)
        drawAlbumArt(canvas, art, artRect, unit * 0.016f, theme)

        // 4. 下部UI（曲名 / シークバー / ミニマル操作ボタン列）
        drawBottomZone(canvas, w, h, unit, horizontalMargin, artBottom, track, state, theme)
    }

    fun hitTest(x: Float, y: Float): MusicWallpaperHit {
        if (containsWithSlop(paletteRect, x, y)) {
            return MusicWallpaperHit.OpenColorPicker
        }
        if (containsWithSlop(playPauseRect, x, y)) {
            return MusicWallpaperHit.PlayPause
        }
        if (containsWithSlop(prevRect, x, y)) {
            return MusicWallpaperHit.Previous
        }
        if (containsWithSlop(nextRect, x, y)) {
            return MusicWallpaperHit.Next
        }
        if (containsWithSlop(repeatRect, x, y)) {
            return MusicWallpaperHit.Repeat
        }
        if (containsWithSlop(shuffleRect, x, y)) {
            return MusicWallpaperHit.Shuffle
        }
        if (!seekBarRect.isEmpty &&
            x >= seekBarRect.left &&
            x <= seekBarRect.right &&
            y >= seekBarRect.top - seekBarRect.height() * 2.5f &&
            y <= seekBarRect.bottom + seekBarRect.height() * 2.5f
        ) {
            val frac = ((x - seekBarRect.left) / seekBarRect.width()).coerceIn(0f, 1f)
            return MusicWallpaperHit.Seek(frac)
        }
        return MusicWallpaperHit.None
    }

    fun release() {
        cachedArtBitmap?.recycle()
        cachedArtBitmap = null
        cachedArtPath = null
    }

    private fun drawTopZone(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        margin: Float,
        track: MusicTrack?,
        theme: MusicThemeColors
    ) {
        val topCenterY = (h * 0.095f).coerceAtMost(artRect.top - unit * 0.10f)
        val paletteSize = unit * 0.092f
        paletteRect.set(
            w - margin - paletteSize,
            topCenterY - paletteSize / 2f,
            w - margin,
            topCenterY + paletteSize / 2f
        )

        // 右上の背景色設定ボタン（半透明丸＋パレットアイコン）
        pillBgPaint.color = withAlpha(theme.foregroundArgb, 34)
        canvas.drawCircle(paletteRect.centerX(), paletteRect.centerY(), paletteSize / 2f, pillBgPaint)
        drawPaletteIcon(canvas, paletteRect.centerX(), paletteRect.centerY(), paletteSize * 0.28f, theme.foregroundArgb)

        val textMaxW = (paletteRect.left - margin - unit * 0.04f).coerceAtLeast(unit * 0.3f)
        topMetaPaint.color = theme.foregroundArgb
        topMetaPaint.textSize = unit * 0.036f
        val artistLine = track?.artist?.ifBlank { "Music" } ?: "Music"
        val clippedArtist = TextUtils.ellipsize(artistLine, topMetaPaint, textMaxW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(clippedArtist, margin, topCenterY - unit * 0.004f, topMetaPaint)

        val tagsText = track?.effectiveTags()?.take(4)?.joinToString("  ") { "#$it" }.orEmpty()
        if (tagsText.isNotEmpty()) {
            topTagPaint.color = theme.mutedForegroundArgb
            topTagPaint.textSize = unit * 0.027f
            val clippedTags = TextUtils.ellipsize(tagsText, topTagPaint, textMaxW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(clippedTags, margin, topCenterY + unit * 0.036f, topTagPaint)
        }
    }

    private fun drawEqualizerEdge(
        canvas: Canvas,
        artRect: RectF,
        state: MusicPlaybackState,
        accentArgb: Int,
        unit: Float
    ) {
        eqPaint.color = withAlpha(accentArgb, 185)
        val barAreaW = artRect.width()
        val slotW = barAreaW / EQUALIZER_BAR_COUNT
        val barW = (slotW * 0.52f).coerceAtLeast(2f)
        val maxBarH = unit * 0.028f
        val minBarH = unit * 0.005f
        val phase = if (state.isPlaying) (state.positionMs / 220.0) else 0.0

        for (i in 0 until EQUALIZER_BAR_COUNT) {
            val wave = if (state.isPlaying) {
                val a = abs(sin(phase + i * 0.47))
                val b = abs(sin(phase * 0.63 + i * 1.13))
                ((a * 0.6 + b * 0.4).toFloat()).coerceIn(0.12f, 1.0f)
            } else {
                val staticWave = abs(sin(i * 0.72)).toFloat()
                (0.12f + staticWave * 0.22f)
            }
            val bh = minBarH + (maxBarH - minBarH) * wave
            val left = artRect.left + i * slotW + (slotW - barW) / 2f
            val top = artRect.top - bh
            canvas.drawRoundRect(left, top, left + barW, artRect.top + 1f, barW / 2f, barW / 2f, eqPaint)
        }
    }

    private fun drawAlbumArt(
        canvas: Canvas,
        art: Bitmap?,
        rect: RectF,
        radius: Float,
        theme: MusicThemeColors
    ) {
        val shadowOffset = rect.width() * 0.012f
        val shadowRect = RectF(
            rect.left + shadowOffset * 0.3f,
            rect.top + shadowOffset,
            rect.right + shadowOffset * 0.3f,
            rect.bottom + shadowOffset
        )
        canvas.drawRoundRect(shadowRect, radius, radius, shadowPaint)
        canvas.drawRoundRect(rect, radius, radius, cardPaint)

        if (art == null || art.isRecycled) {
            iconFillPaint.color = theme.mutedForegroundArgb
            val cx = rect.centerX()
            val cy = rect.centerY()
            val r = rect.width() * 0.07f
            canvas.drawCircle(cx - r * 0.4f, cy + r * 0.7f, r, iconFillPaint)
            canvas.drawRect(cx + r * 0.2f, cy - r * 1.5f, cx + r * 0.65f, cy + r * 0.7f, iconFillPaint)
            canvas.drawRect(cx + r * 0.2f, cy - r * 1.5f, cx + r * 1.6f, cy - r * 1.0f, iconFillPaint)
            return
        }

        val save = canvas.save()
        val clip = Path().apply { addRoundRect(rect, radius, radius, Path.Direction.CW) }
        canvas.clipPath(clip)
        val src = centerCropSrc(art.width, art.height)
        canvas.drawBitmap(art, src, rect, artPaint)
        canvas.restoreToCount(save)
    }

    private fun drawBottomZone(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        margin: Float,
        artBottom: Float,
        track: MusicTrack?,
        state: MusicPlaybackState,
        theme: MusicThemeColors
    ) {
        val bottomSpace = (h - artBottom).coerceAtLeast(unit * 0.28f)
        val titleY = artBottom + (bottomSpace * 0.19f).coerceIn(unit * 0.065f, unit * 0.11f)

        titlePaint.color = theme.foregroundArgb
        titlePaint.textSize = unit * 0.044f
        val titleText = track?.title?.ifBlank { "No Title" } ?: "再生する曲がありません"
        val ellipsizedTitle = TextUtils.ellipsize(
            titleText,
            titlePaint,
            w - margin * 2f,
            TextUtils.TruncateAt.END
        ).toString()
        canvas.drawText(ellipsizedTitle, w / 2f, titleY, titlePaint)

        // シークバー（左に経過時間・右に総時間）
        val seekY = titleY + unit * 0.064f
        timePaint.color = theme.mutedForegroundArgb
        timePaint.textSize = unit * 0.029f

        val elapsedStr = MusicDrivePolicy.formatDuration(state.positionMs)
        val durMs = if (state.durationMs > 0L) state.durationMs else (track?.durationMs ?: 0L)
        val durStr = MusicDrivePolicy.formatDuration(durMs)

        val timeBlockW = unit * 0.115f
        val barLeft = margin + timeBlockW
        val barRight = w - margin - timeBlockW
        val barHeight = (unit * 0.011f).coerceAtLeast(4f)
        val barRadius = barHeight / 2f
        seekBarRect.set(barLeft, seekY - barHeight / 2f, barRight, seekY + barHeight / 2f)

        val timeBaseline = seekY + timePaint.textSize * 0.34f
        timePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(elapsedStr, margin, timeBaseline, timePaint)
        timePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(durStr, w - margin, timeBaseline, timePaint)

        barUnfilledPaint.color = withAlpha(theme.foregroundArgb, 220)
        canvas.drawRoundRect(seekBarRect, barRadius, barRadius, barUnfilledPaint)

        val fraction = if (durMs > 0L) (state.positionMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
        val thumbX = barLeft + seekBarRect.width() * fraction
        barFilledPaint.color = theme.accentArgb
        if (fraction > 0f) {
            canvas.drawRoundRect(barLeft, seekBarRect.top, thumbX, seekBarRect.bottom, barRadius, barRadius, barFilledPaint)
        }
        canvas.drawCircle(thumbX, seekY, barHeight * 1.15f, barFilledPaint)

        // 操作ボタン列（画面下部に余裕をもって配置: ↺  <<  ▶/❚❚  >>  🔀）
        val controlsY = seekY + unit * 0.105f
        val btnSize = unit * 0.095f
        val half = btnSize / 2f
        val span = (w - margin * 2.4f) / 4f
        val startX = w / 2f - span * 2f

        repeatRect.set(startX - half, controlsY - half, startX + half, controlsY + half)
        prevRect.set(startX + span - half, controlsY - half, startX + span + half, controlsY + half)
        playPauseRect.set(w / 2f - half * 1.15f, controlsY - half * 1.15f, w / 2f + half * 1.15f, controlsY + half * 1.15f)
        nextRect.set(startX + span * 3f - half, controlsY - half, startX + span * 3f + half, controlsY + half)
        shuffleRect.set(startX + span * 4f - half, controlsY - half, startX + span * 4f + half, controlsY + half)

        val fg = theme.foregroundArgb
        val strokeW = (unit * 0.0065f).coerceAtLeast(3f)

        // Repeat
        if (state.repeatMode != RepeatMode.OFF) {
            pillBgPaint.color = withAlpha(fg, 46)
            canvas.drawCircle(repeatRect.centerX(), repeatRect.centerY(), half * 0.78f, pillBgPaint)
        }
        drawRepeatIcon(
            canvas,
            repeatRect.centerX(),
            repeatRect.centerY(),
            half * 0.44f,
            if (state.repeatMode == RepeatMode.OFF) theme.mutedForegroundArgb else fg,
            strokeW,
            state.repeatMode == RepeatMode.ONE
        )

        // Prev (<<)
        drawDoubleChevron(canvas, prevRect.centerX(), prevRect.centerY(), half * 0.48f, fg, strokeW, isNext = false)

        // Play / Pause
        if (state.isPlaying) {
            drawPauseBars(canvas, playPauseRect.centerX(), playPauseRect.centerY(), half * 0.56f, fg)
        } else {
            drawPlayTriangle(canvas, playPauseRect.centerX(), playPauseRect.centerY(), half * 0.58f, fg)
        }

        // Next (>>)
        drawDoubleChevron(canvas, nextRect.centerX(), nextRect.centerY(), half * 0.48f, fg, strokeW, isNext = true)

        // Shuffle
        if (state.shuffleEnabled) {
            pillBgPaint.color = fg
            canvas.drawCircle(shuffleRect.centerX(), shuffleRect.centerY(), half * 0.72f, pillBgPaint)
            drawShuffleIcon(canvas, shuffleRect.centerX(), shuffleRect.centerY(), half * 0.40f, theme.backgroundArgb, strokeW)
        } else {
            drawShuffleIcon(canvas, shuffleRect.centerX(), shuffleRect.centerY(), half * 0.40f, theme.mutedForegroundArgb, strokeW)
        }
    }

    private fun drawPlayTriangle(canvas: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        iconFillPaint.color = color
        val path = Path().apply {
            moveTo(cx - s * 0.55f, cy - s * 0.85f)
            lineTo(cx + s * 0.90f, cy)
            lineTo(cx - s * 0.55f, cy + s * 0.85f)
            close()
        }
        canvas.drawPath(path, iconFillPaint)
    }

    private fun drawPauseBars(canvas: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        iconFillPaint.color = color
        val barW = s * 0.38f
        val gap = s * 0.24f
        canvas.drawRoundRect(cx - gap - barW, cy - s * 0.8f, cx - gap, cy + s * 0.8f, 4f, 4f, iconFillPaint)
        canvas.drawRoundRect(cx + gap, cy - s * 0.8f, cx + gap + barW, cy + s * 0.8f, 4f, 4f, iconFillPaint)
    }

    private fun drawDoubleChevron(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        s: Float,
        color: Int,
        strokeW: Float,
        isNext: Boolean
    ) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW
        val dir = if (isNext) 1f else -1f
        val offsets = floatArrayOf(-s * 0.36f, s * 0.26f)
        for (ox in offsets) {
            val path = Path().apply {
                moveTo(cx + ox - dir * s * 0.32f, cy - s * 0.65f)
                lineTo(cx + ox + dir * s * 0.32f, cy)
                lineTo(cx + ox - dir * s * 0.32f, cy + s * 0.65f)
            }
            canvas.drawPath(path, iconStrokePaint)
        }
    }

    private fun drawRepeatIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        color: Int,
        strokeW: Float,
        isOne: Boolean
    ) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW * 0.9f
        val oval = RectF(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(oval, -55f, 300f, false, iconStrokePaint)
        val ax = cx + r * 0.56f
        val ay = cy - r * 0.82f
        val arrow = Path().apply {
            moveTo(ax - r * 0.32f, ay + r * 0.08f)
            lineTo(ax + r * 0.14f, ay + r * 0.06f)
            lineTo(ax + r * 0.04f, ay - r * 0.36f)
        }
        canvas.drawPath(arrow, iconStrokePaint)
        if (isOne) {
            timePaint.color = color
            timePaint.textAlign = Paint.Align.CENTER
            timePaint.textSize = r * 0.95f
            canvas.drawText("1", cx, cy + r * 0.34f, timePaint)
        }
    }

    private fun drawShuffleIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        s: Float,
        color: Int,
        strokeW: Float
    ) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW * 0.9f
        val p1 = Path().apply {
            moveTo(cx - s, cy - s * 0.55f)
            lineTo(cx - s * 0.2f, cy - s * 0.55f)
            lineTo(cx + s * 0.35f, cy + s * 0.55f)
            lineTo(cx + s, cy + s * 0.55f)
        }
        val p2 = Path().apply {
            moveTo(cx - s, cy + s * 0.55f)
            lineTo(cx - s * 0.2f, cy + s * 0.55f)
            lineTo(cx + s * 0.35f, cy - s * 0.55f)
            lineTo(cx + s, cy - s * 0.55f)
        }
        canvas.drawPath(p1, iconStrokePaint)
        canvas.drawPath(p2, iconStrokePaint)
    }

    private fun drawPaletteIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = (r * 0.16f).coerceAtLeast(2.5f)
        canvas.drawCircle(cx, cy, r, iconStrokePaint)
        iconFillPaint.color = color
        val dotR = r * 0.17f
        canvas.drawCircle(cx - r * 0.38f, cy - r * 0.20f, dotR, iconFillPaint)
        canvas.drawCircle(cx, cy - r * 0.44f, dotR, iconFillPaint)
        canvas.drawCircle(cx + r * 0.38f, cy - r * 0.20f, dotR, iconFillPaint)
        canvas.drawCircle(cx + r * 0.22f, cy + r * 0.28f, dotR * 1.2f, iconFillPaint)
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

    private fun withAlpha(argb: Int, alpha: Int): Int =
        (argb and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private fun centerCropSrc(bw: Int, bh: Int): Rect {
        val edge = min(bw, bh)
        val left = (bw - edge) / 2
        val top = (bh - edge) / 2
        return Rect(left, top, left + edge, top + edge)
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
