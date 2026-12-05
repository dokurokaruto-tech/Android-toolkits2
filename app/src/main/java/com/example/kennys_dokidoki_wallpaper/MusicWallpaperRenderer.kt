package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import java.io.File
import kotlin.math.min

sealed class MusicWallpaperHit {
    data object None : MusicWallpaperHit()
    data object PlayPause : MusicWallpaperHit()
    data object Previous : MusicWallpaperHit()
    data object Next : MusicWallpaperHit()
    data object CyclePlayMode : MusicWallpaperHit()
    data object OpenQueue : MusicWallpaperHit()
    data object OpenColorPicker : MusicWallpaperHit()
    data class Seek(val fraction: Float) : MusicWallpaperHit()
}

enum class RenderCacheMode {
    CACHED,
    DIRECT
}

/**
 * 単色背景（ジャケット自動抽出／曲別手動設定）＋自由配置可能なジャケット・操作パネル・
 * 実音声FFT連動ビジュアライザーを描画するライブ壁紙レンダラー。
 */
internal class MusicWallpaperRenderer {

    companion object {
        private const val MAX_ART_DECODE_PX = 960
        private const val HIT_SLOP_RATIO = 0.25f
        private const val MIN_VISUALIZER_BAR_RATIO = 0.003f

        /** 画面サイズと現在レイアウトから直接タップ判定を行う（ロック画面透明オーバーレイ共用） */
        fun hitTestForBounds(
            w: Float,
            h: Float,
            x: Float,
            y: Float,
            layout: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value
        ): MusicWallpaperHit {
            if (w <= 0f || h <= 0f) {
                return MusicWallpaperHit.None
            }
            val unit = min(w, h)

            if (layout.showPaletteIcon && layout.backgroundStyle == MusicBackgroundStyle.SOLID) {
                val pSize = unit * 0.092f
                val px = w * layout.paletteX.coerceIn(0.10f, 0.90f)
                val py = h * layout.paletteY.coerceIn(0.05f, 0.94f)
                val pRect = RectF(px - pSize / 2f, py - pSize / 2f, px + pSize / 2f, py + pSize / 2f)
                if (rectContainsWithSlop(pRect, x, y)) {
                    return MusicWallpaperHit.OpenColorPicker
                }
            }

            val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
            val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
            val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
                .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
            val panelLeft = panelCenterX - panelWidth / 2f
            val panelRight = panelCenterX + panelWidth / 2f

            val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
            val seekY = controlsY - unit * 0.095f
            val timeBlockW = unit * 0.105f
            val barLeft = panelLeft + timeBlockW
            val barRight = (panelRight - timeBlockW).coerceAtLeast(barLeft + unit * 0.12f)
            val barHeight = (unit * 0.011f).coerceAtLeast(4f)
            val sRect = RectF(barLeft, seekY - barHeight / 2f, barRight, seekY + barHeight / 2f)

            val btnSize = unit * 0.090f
            val half = btnSize / 2f
            val span = ((panelWidth - btnSize * 0.4f) / 4f).coerceAtLeast(btnSize * 0.85f)
            val startX = panelCenterX - span * 2f

            val mRect = RectF(startX - half, controlsY - half, startX + half, controlsY + half)
            val prRect = RectF(startX + span - half, controlsY - half, startX + span + half, controlsY + half)
            val ppRect = RectF(panelCenterX - half * 1.15f, controlsY - half * 1.15f, panelCenterX + half * 1.15f, controlsY + half * 1.15f)
            val nxRect = RectF(startX + span * 3f - half, controlsY - half, startX + span * 3f + half, controlsY + half)
            val qRect = RectF(startX + span * 4f - half, controlsY - half, startX + span * 4f + half, controlsY + half)

            return when {
                rectContainsWithSlop(ppRect, x, y) -> MusicWallpaperHit.PlayPause
                rectContainsWithSlop(prRect, x, y) -> MusicWallpaperHit.Previous
                rectContainsWithSlop(nxRect, x, y) -> MusicWallpaperHit.Next
                rectContainsWithSlop(mRect, x, y) -> MusicWallpaperHit.CyclePlayMode
                rectContainsWithSlop(qRect, x, y) -> MusicWallpaperHit.OpenQueue
                x >= sRect.left && x <= sRect.right &&
                    y >= sRect.top - sRect.height() * 2.5f &&
                    y <= sRect.bottom + sRect.height() * 2.5f -> {
                    val frac = ((x - sRect.left) / sRect.width()).coerceIn(0f, 1f)
                    MusicWallpaperHit.Seek(frac)
                }
                else -> MusicWallpaperHit.None
            }
        }

        /** 下部操作パネル（シークバー＋5ボタン）の正確な外接矩形を返す（ロック画面の透明タッチ帯用） */
        fun controlsStripBounds(
            w: Float,
            h: Float,
            layout: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value
        ): RectF {
            val unit = min(w, h)
            val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
            val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
            val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
                .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
            val panelLeft = panelCenterX - panelWidth / 2f
            val panelRight = panelCenterX + panelWidth / 2f

            val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
            val seekY = controlsY - unit * 0.095f
            val btnSize = unit * 0.090f
            val half = btnSize / 2f
            val slop = btnSize * HIT_SLOP_RATIO

            val top = (seekY - unit * 0.045f).coerceAtLeast(0f)
            val bottom = (controlsY + half * 1.25f + slop).coerceAtMost(h)
            val left = (panelLeft - slop).coerceAtLeast(0f)
            val right = (panelRight + slop).coerceAtMost(w)
            return RectF(left, top, right, bottom)
        }

        private fun rectContainsWithSlop(rect: RectF, x: Float, y: Float): Boolean {
            if (rect.isEmpty) {
                return false
            }
            val slop = rect.width() * HIT_SLOP_RATIO
            return x >= rect.left - slop &&
                x <= rect.right + slop &&
                y >= rect.top - slop &&
                y <= rect.bottom + slop
        }
    }

    private var cachedArtPath: String? = null
    private var cachedArtBitmap: Bitmap? = null
    private var staticCacheKey: String? = null
    private var staticCacheBitmap: Bitmap? = null
    private var staticCacheTheme: MusicThemeColors? = null
    private var cachedFluidPalette: MusicFluidPalette? = null
    private val fluidBgRenderer = MusicFluidBgRenderer()
    private val reusablePath = Path()
    private val reusableOval = RectF()
    private val reusableShadowRect = RectF()
    private val reusableSrcRect = Rect()
    private val emptyBands = FloatArray(0)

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
    private val modeRect = RectF()
    private val prevRect = RectF()
    private val playPauseRect = RectF()
    private val nextRect = RectF()
    private val queueRect = RectF()

    fun draw(
        canvas: Canvas,
        state: MusicPlaybackState,
        library: MusicLibrarySnapshot,
        layout: MusicWallpaperLayout = MusicWallpaperLayoutStore.activeLayout.value,
        visualizerBands: FloatArray = emptyBands,
        renderMode: RenderCacheMode = RenderCacheMode.CACHED
    ) {
        val cw = canvas.width
        val ch = canvas.height
        if (cw <= 0 || ch <= 0) {
            return
        }
        val w = cw.toFloat()
        val h = ch.toFloat()
        val unit = min(w, h)
        val track = state.currentTrack ?: library.tracks.firstOrNull()
        val isFluid = layout.backgroundStyle == MusicBackgroundStyle.FLUID_GRADIENT

        // 1. 動くグラデーション背景（FLUID_GRADIENT 時のみ先に描画）
        val theme = if (renderMode == RenderCacheMode.DIRECT) {
            drawStaticDirect(canvas, w, h, unit, track, layout, isFluid)
        } else {
            drawOrReuseStaticLayer(canvas, cw, ch, unit, track, layout, isFluid)
        }

        // 2. 実音声FFT連動ビジュアライザー（ONかつ残存バーがある間のみ描画）
        if (layout.showVisualizer && hasVisibleVisualizer(visualizerBands)) {
            val cornerPx = (layout.cornerRadiusDp * (unit / 360f)).coerceAtLeast(0f)
            drawAudioVisualizer(
                canvas = canvas,
                artRect = artRect,
                cornerPx = cornerPx,
                bands = visualizerBands,
                heightScale = layout.visualizerHeight,
                accentArgb = theme.accentArgb,
                unit = unit
            )
        }

        // 3. 動的コントロール部（シークバー・再生時間・5ボタン）
        drawDynamicControls(canvas, w, h, unit, layout, track, state, theme)
    }

    private fun drawStaticDirect(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        track: MusicTrack?,
        layout: MusicWallpaperLayout,
        isFluid: Boolean
    ): MusicThemeColors {
        val artSize = w * layout.artScale.coerceIn(0.40f, 0.96f)
        val artCenterX = w * layout.artCenterX.coerceIn(0.15f, 0.85f)
        val artLeft = (artCenterX - artSize / 2f).coerceIn(0f, (w - artSize).coerceAtLeast(0f))
        val artCenterY = h * layout.artCenterY.coerceIn(0.18f, 0.75f)
        val artTop = artCenterY - artSize / 2f
        artRect.set(artLeft, artTop, artLeft + artSize, artTop + artSize)

        val artKey = track?.artPath ?: track?.thumbPath
        val art = resolveArtBitmap(artKey)
        val baseTheme = MusicColorExtractor.resolve(track, art)
        val theme = if (isFluid) {
            baseTheme.copy(foregroundArgb = 0xFFFFFFFF.toInt(), mutedForegroundArgb = 0xB8FFFFFF.toInt())
        } else {
            baseTheme
        }
        if (isFluid) {
            val palette = MusicColorExtractor.extractFluidPalette(artKey, art)
            fluidBgRenderer.draw(canvas, w, h, palette)
        }
        renderStaticElements(canvas, w, h, unit, track, art, layout, theme, drawSolidBg = !isFluid)
        return theme
    }

    private fun drawOrReuseStaticLayer(
        canvas: Canvas,
        cw: Int,
        ch: Int,
        unit: Float,
        track: MusicTrack?,
        layout: MusicWallpaperLayout,
        isFluid: Boolean
    ): MusicThemeColors {
        val w = cw.toFloat()
        val h = ch.toFloat()
        val artSize = w * layout.artScale.coerceIn(0.40f, 0.96f)
        val artCenterX = w * layout.artCenterX.coerceIn(0.15f, 0.85f)
        val artLeft = (artCenterX - artSize / 2f).coerceIn(0f, (w - artSize).coerceAtLeast(0f))
        val artCenterY = h * layout.artCenterY.coerceIn(0.18f, 0.75f)
        val artTop = artCenterY - artSize / 2f
        artRect.set(artLeft, artTop, artLeft + artSize, artTop + artSize)

        val key = "$cw:$ch:${track?.id}:${track?.artPath}:${track?.thumbPath}:${track?.title}:${track?.bgColorArgb}:$layout"
        val existingBmp = staticCacheBitmap
        val existingTheme = staticCacheTheme
        if (key == staticCacheKey && existingBmp != null && !existingBmp.isRecycled && existingTheme != null) {
            if (isFluid) {
                cachedFluidPalette?.let { fluidBgRenderer.draw(canvas, w, h, it) }
            }
            canvas.drawBitmap(existingBmp, 0f, 0f, null)
            return existingTheme
        }

        val artKey = track?.artPath ?: track?.thumbPath
        val art = resolveArtBitmap(artKey)
        val baseTheme = MusicColorExtractor.resolve(track, art)
        val theme = if (isFluid) {
            baseTheme.copy(foregroundArgb = 0xFFFFFFFF.toInt(), mutedForegroundArgb = 0xB8FFFFFF.toInt())
        } else {
            baseTheme
        }
        val fluidPalette = if (isFluid) {
            MusicColorExtractor.extractFluidPalette(artKey, art)
        } else {
            null
        }
        cachedFluidPalette = fluidPalette

        val targetBmp = if (existingBmp != null && !existingBmp.isRecycled && existingBmp.width == cw && existingBmp.height == ch) {
            existingBmp.eraseColor(0)
            existingBmp
        } else {
            existingBmp?.recycle()
            runCatching { Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888) }.getOrNull()
        }

        if (isFluid && fluidPalette != null) {
            fluidBgRenderer.draw(canvas, w, h, fluidPalette)
        }
        if (targetBmp == null) {
            renderStaticElements(canvas, w, h, unit, track, art, layout, theme, drawSolidBg = !isFluid)
            return theme
        }

        val cacheCanvas = Canvas(targetBmp)
        renderStaticElements(cacheCanvas, w, h, unit, track, art, layout, theme, drawSolidBg = !isFluid)
        staticCacheBitmap = targetBmp
        staticCacheKey = key
        staticCacheTheme = theme

        canvas.drawBitmap(targetBmp, 0f, 0f, null)
        return theme
    }

    private fun renderStaticElements(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        track: MusicTrack?,
        art: Bitmap?,
        layout: MusicWallpaperLayout,
        theme: MusicThemeColors,
        drawSolidBg: Boolean
    ) {
        if (drawSolidBg) {
            canvas.drawColor(theme.backgroundArgb)
        }
        if (layout.showPaletteIcon && layout.backgroundStyle == MusicBackgroundStyle.SOLID) {
            drawPaletteButton(canvas, w, h, unit, layout, theme)
        } else {
            paletteRect.setEmpty()
        }
        val cornerPx = (layout.cornerRadiusDp * (unit / 360f)).coerceAtLeast(0f)
        drawAlbumArt(canvas, art, artRect, cornerPx, layout, theme)
        drawStaticTitle(canvas, w, h, unit, layout, track, theme)
    }

    private fun drawStaticTitle(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        layout: MusicWallpaperLayout,
        track: MusicTrack?,
        theme: MusicThemeColors
    ) {
        val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
        val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
        val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
            .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
        val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
        val seekY = controlsY - unit * 0.095f
        val titleY = seekY - unit * 0.064f

        titlePaint.color = theme.foregroundArgb
        titlePaint.textSize = unit * 0.042f
        val titleText = track?.title?.ifBlank { "No Title" } ?: "No Songs"
        val ellipsizedTitle = TextUtils.ellipsize(
            titleText,
            titlePaint,
            panelWidth,
            TextUtils.TruncateAt.END
        ).toString()
        canvas.drawText(ellipsizedTitle, panelCenterX, titleY, titlePaint)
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
        if (containsWithSlop(modeRect, x, y)) {
            return MusicWallpaperHit.CyclePlayMode
        }
        if (containsWithSlop(queueRect, x, y)) {
            return MusicWallpaperHit.OpenQueue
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
        staticCacheBitmap?.recycle()
        staticCacheBitmap = null
        staticCacheKey = null
        staticCacheTheme = null
        fluidBgRenderer.release()
    }

    private fun drawPaletteButton(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        layout: MusicWallpaperLayout,
        theme: MusicThemeColors
    ) {
        val size = unit * 0.092f
        val cx = w * layout.paletteX.coerceIn(0.10f, 0.90f)
        val cy = h * layout.paletteY.coerceIn(0.05f, 0.94f)
        paletteRect.set(cx - size / 2f, cy - size / 2f, cx + size / 2f, cy + size / 2f)

        pillBgPaint.color = withAlpha(theme.foregroundArgb, 38)
        canvas.drawCircle(cx, cy, size / 2f, pillBgPaint)
        drawPaletteIcon(canvas, cx, cy, size * 0.28f, theme.foregroundArgb)
    }

    private fun hasVisibleVisualizer(bands: FloatArray): Boolean {
        for (i in bands.indices) {
            if (bands[i] >= 0.01f) {
                return true
            }
        }
        return false
    }

    private fun drawAudioVisualizer(
        canvas: Canvas,
        artRect: RectF,
        cornerPx: Float,
        bands: FloatArray,
        heightScale: Float,
        accentArgb: Int,
        unit: Float
    ) {
        val count = bands.size
        if (count <= 0) {
            return
        }
        // ジャケットの角丸半径ぶん左右を自動で内側に寄せ、上辺の直線部分だけに収める
        val inset = cornerPx.coerceIn(0f, artRect.width() * 0.42f)
        val spanW = (artRect.width() - inset * 2f).coerceAtLeast(artRect.width() * 0.16f)
        val startX = artRect.left + (artRect.width() - spanW) / 2f
        val slotW = spanW / count
        val barW = (slotW * 0.56f).coerceAtLeast(2f)
        val maxBarH = unit * 0.055f * heightScale.coerceIn(0.4f, 2.2f)

        for (i in 0 until count) {
            val level = bands[i].coerceIn(0f, 1f)
            if (level < 0.01f) {
                continue
            }
            val fadeAlpha = (215f * (level / 0.14f).coerceIn(0f, 1f)).toInt()
            eqPaint.color = withAlpha(accentArgb, fadeAlpha)
            val bh = maxBarH * level
            val left = startX + i * slotW + (slotW - barW) / 2f
            val top = artRect.top - bh
            canvas.drawRoundRect(left, top, left + barW, artRect.top + 1f, barW / 2f, barW / 2f, eqPaint)
        }
    }

    private fun drawAlbumArt(
        canvas: Canvas,
        art: Bitmap?,
        rect: RectF,
        radius: Float,
        layout: MusicWallpaperLayout,
        theme: MusicThemeColors
    ) {
        val shadowAlpha = layout.artShadowAlpha.coerceIn(0f, 0.85f)
        if (shadowAlpha > 0.001f) {
            val dx = rect.width() * layout.artShadowOffsetX.coerceIn(-0.04f, 0.04f)
            val dy = rect.width() * layout.artShadowOffsetY.coerceIn(-0.04f, 0.04f)
            reusableShadowRect.set(rect.left + dx, rect.top + dy, rect.right + dx, rect.bottom + dy)
            shadowPaint.color = withAlpha(0xFF000000.toInt(), (shadowAlpha * 255f).toInt())
            canvas.drawRoundRect(reusableShadowRect, radius, radius, shadowPaint)
        }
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

    private fun drawDynamicControls(
        canvas: Canvas,
        w: Float,
        h: Float,
        unit: Float,
        layout: MusicWallpaperLayout,
        track: MusicTrack?,
        state: MusicPlaybackState,
        theme: MusicThemeColors
    ) {
        val safeMargin = w * layout.controlsMarginX.coerceIn(0.04f, 0.30f)
        val panelWidth = (w - safeMargin * 2f).coerceAtLeast(unit * 0.38f)
        val panelCenterX = (w * layout.controlsCenterX.coerceIn(0.20f, 0.80f))
            .coerceIn(panelWidth / 2f, (w - panelWidth / 2f).coerceAtLeast(panelWidth / 2f))
        val panelLeft = panelCenterX - panelWidth / 2f
        val panelRight = panelCenterX + panelWidth / 2f

        val controlsY = h * layout.controlsY.coerceIn(0.20f, 0.95f)
        val seekY = controlsY - unit * 0.095f

        timePaint.color = theme.mutedForegroundArgb
        timePaint.textSize = unit * 0.027f

        val elapsedStr = MusicDrivePolicy.formatDuration(state.positionMs)
        val durMs = if (state.durationMs > 0L) state.durationMs else (track?.durationMs ?: 0L)
        val durStr = MusicDrivePolicy.formatDuration(durMs)

        val timeBlockW = unit * 0.105f
        val barLeft = panelLeft + timeBlockW
        val barRight = (panelRight - timeBlockW).coerceAtLeast(barLeft + unit * 0.12f)
        val barHeight = (unit * 0.011f).coerceAtLeast(4f)
        val barRadius = barHeight / 2f
        seekBarRect.set(barLeft, seekY - barHeight / 2f, barRight, seekY + barHeight / 2f)

        val timeBaseline = seekY + timePaint.textSize * 0.34f
        timePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(elapsedStr, panelLeft, timeBaseline, timePaint)
        timePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(durStr, panelRight, timeBaseline, timePaint)

        barUnfilledPaint.color = withAlpha(theme.foregroundArgb, 220)
        canvas.drawRoundRect(seekBarRect, barRadius, barRadius, barUnfilledPaint)

        val fraction = if (durMs > 0L) (state.positionMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
        val thumbX = barLeft + seekBarRect.width() * fraction
        barFilledPaint.color = theme.accentArgb
        if (fraction > 0f) {
            canvas.drawRoundRect(barLeft, seekBarRect.top, thumbX, seekBarRect.bottom, barRadius, barRadius, barFilledPaint)
        }
        canvas.drawCircle(thumbX, seekY, barHeight * 1.15f, barFilledPaint)

        val btnSize = unit * 0.090f
        val half = btnSize / 2f
        val span = ((panelWidth - btnSize * 0.4f) / 4f).coerceAtLeast(btnSize * 0.85f)
        val startX = panelCenterX - span * 2f

        modeRect.set(startX - half, controlsY - half, startX + half, controlsY + half)
        prevRect.set(startX + span - half, controlsY - half, startX + span + half, controlsY + half)
        playPauseRect.set(panelCenterX - half * 1.15f, controlsY - half * 1.15f, panelCenterX + half * 1.15f, controlsY + half * 1.15f)
        nextRect.set(startX + span * 3f - half, controlsY - half, startX + span * 3f + half, controlsY + half)
        queueRect.set(startX + span * 4f - half, controlsY - half, startX + span * 4f + half, controlsY + half)

        val fg = theme.foregroundArgb
        val strokeW = (unit * 0.0065f).coerceAtLeast(3f)

        // 左ボタン: 統合再生モード (リスト繰り返し / 1曲無限リピート / シャッフル)
        pillBgPaint.color = withAlpha(fg, 46)
        canvas.drawCircle(modeRect.centerX(), modeRect.centerY(), half * 0.78f, pillBgPaint)
        when (state.playbackMode) {
            PlaybackMode.REPEAT_ALL -> drawRepeatIcon(
                canvas,
                modeRect.centerX(),
                modeRect.centerY(),
                half * 0.44f,
                fg,
                strokeW,
                isOne = false
            )
            PlaybackMode.REPEAT_ONE -> drawRepeatIcon(
                canvas,
                modeRect.centerX(),
                modeRect.centerY(),
                half * 0.44f,
                fg,
                strokeW,
                isOne = true
            )
            PlaybackMode.SHUFFLE -> drawShuffleIcon(
                canvas,
                modeRect.centerX(),
                modeRect.centerY(),
                half * 0.42f,
                fg,
                strokeW
            )
        }

        drawDoubleChevron(canvas, prevRect.centerX(), prevRect.centerY(), half * 0.48f, fg, strokeW, isNext = false)

        if (state.isPlaying) {
            drawPauseBars(canvas, playPauseRect.centerX(), playPauseRect.centerY(), half * 0.56f, fg)
        } else {
            drawPlayTriangle(canvas, playPauseRect.centerX(), playPauseRect.centerY(), half * 0.58f, fg)
        }

        drawDoubleChevron(canvas, nextRect.centerX(), nextRect.centerY(), half * 0.48f, fg, strokeW, isNext = true)

        // 右ボタン: 再生リスト (Queue) アイコン
        drawQueueIcon(canvas, queueRect.centerX(), queueRect.centerY(), half * 0.44f, fg, strokeW)
    }

    private fun drawPlayTriangle(canvas: Canvas, cx: Float, cy: Float, s: Float, color: Int) {
        iconFillPaint.color = color
        reusablePath.reset()
        reusablePath.moveTo(cx - s * 0.55f, cy - s * 0.85f)
        reusablePath.lineTo(cx + s * 0.90f, cy)
        reusablePath.lineTo(cx - s * 0.55f, cy + s * 0.85f)
        reusablePath.close()
        canvas.drawPath(reusablePath, iconFillPaint)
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
            reusablePath.reset()
            reusablePath.moveTo(cx + ox - dir * s * 0.32f, cy - s * 0.65f)
            reusablePath.lineTo(cx + ox + dir * s * 0.32f, cy)
            reusablePath.lineTo(cx + ox - dir * s * 0.32f, cy + s * 0.65f)
            canvas.drawPath(reusablePath, iconStrokePaint)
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
        reusableOval.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(reusableOval, -55f, 300f, false, iconStrokePaint)
        val ax = cx + r * 0.56f
        val ay = cy - r * 0.82f
        reusablePath.reset()
        reusablePath.moveTo(ax - r * 0.32f, ay + r * 0.08f)
        reusablePath.lineTo(ax + r * 0.14f, ay + r * 0.06f)
        reusablePath.lineTo(ax + r * 0.04f, ay - r * 0.36f)
        canvas.drawPath(reusablePath, iconStrokePaint)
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
        reusablePath.reset()
        reusablePath.moveTo(cx - s, cy - s * 0.55f)
        reusablePath.lineTo(cx - s * 0.2f, cy - s * 0.55f)
        reusablePath.lineTo(cx + s * 0.35f, cy + s * 0.55f)
        reusablePath.lineTo(cx + s, cy + s * 0.55f)
        canvas.drawPath(reusablePath, iconStrokePaint)
        reusablePath.reset()
        reusablePath.moveTo(cx - s, cy + s * 0.55f)
        reusablePath.lineTo(cx - s * 0.2f, cy + s * 0.55f)
        reusablePath.lineTo(cx + s * 0.35f, cy - s * 0.55f)
        reusablePath.lineTo(cx + s, cy - s * 0.55f)
        canvas.drawPath(reusablePath, iconStrokePaint)
    }

    private fun drawQueueIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        s: Float,
        color: Int,
        strokeW: Float
    ) {
        iconStrokePaint.color = color
        iconStrokePaint.strokeWidth = strokeW * 0.9f
        val left = cx - s * 0.9f
        val right = cx + s * 0.9f
        canvas.drawLine(left, cy - s * 0.62f, right, cy - s * 0.62f, iconStrokePaint)
        canvas.drawLine(left, cy, right, cy, iconStrokePaint)
        canvas.drawLine(left, cy + s * 0.62f, cx + s * 0.15f, cy + s * 0.62f, iconStrokePaint)

        iconFillPaint.color = color
        reusablePath.reset()
        reusablePath.moveTo(cx + s * 0.42f, cy + s * 0.30f)
        reusablePath.lineTo(cx + s * 0.96f, cy + s * 0.62f)
        reusablePath.lineTo(cx + s * 0.42f, cy + s * 0.94f)
        reusablePath.close()
        canvas.drawPath(reusablePath, iconFillPaint)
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
