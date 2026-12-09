package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

internal enum class WaveformTarget {
    PLAYHEAD,
    INTRO_SKIP,
    LOOP_START,
    LOOP_END
}

/**
 * 波形タイムラインのズーム・パン・座標変換を担う純粋ロジック（ユニットテスト対応）。
 */
internal object MusicWaveformViewport {

    const val MIN_WINDOW_MS = 1_500L
    const val MAX_ZOOM_FACTOR = 60f

    data class Window(val startMs: Long, val endMs: Long) {
        val spanMs: Long get() = (endMs - startMs).coerceAtLeast(1L)
    }

    fun xToMs(x: Float, widthPx: Float, window: Window): Long {
        if (widthPx <= 0f) {
            return window.startMs
        }
        val ratio = (x / widthPx).coerceIn(0f, 1f)
        return (window.startMs + (window.spanMs * ratio).toLong()).coerceIn(window.startMs, window.endMs)
    }

    fun msToX(ms: Long, widthPx: Float, window: Window): Float {
        if (widthPx <= 0f || window.spanMs <= 0L) {
            return 0f
        }
        val ratio = (ms - window.startMs).toFloat() / window.spanMs.toFloat()
        return ratio * widthPx
    }

    fun zoomAroundFocal(
        current: Window,
        durationMs: Long,
        scaleFactor: Float,
        focalRatio: Float
    ): Window {
        if (durationMs <= 0L || scaleFactor <= 0f) {
            return Window(0L, durationMs.coerceAtLeast(1L))
        }
        val minSpan = min(durationMs, max(MIN_WINDOW_MS, (durationMs / MAX_ZOOM_FACTOR).toLong()))
        val newSpan = (current.spanMs / scaleFactor).toLong().coerceIn(minSpan, durationMs)
        val clampedFocal = focalRatio.coerceIn(0f, 1f)
        val anchorMs = current.startMs + (current.spanMs * clampedFocal).toLong()
        var newStart = anchorMs - (newSpan * clampedFocal).toLong()
        var newEnd = newStart + newSpan
        if (newStart < 0L) {
            newStart = 0L
            newEnd = newSpan
        }
        if (newEnd > durationMs) {
            newEnd = durationMs
            newStart = (durationMs - newSpan).coerceAtLeast(0L)
        }
        return Window(newStart, newEnd)
    }

    fun panByPixels(
        current: Window,
        durationMs: Long,
        deltaXPx: Float,
        widthPx: Float
    ): Window {
        if (durationMs <= 0L || widthPx <= 0f || current.spanMs >= durationMs) {
            return Window(0L, durationMs.coerceAtLeast(1L))
        }
        val deltaMs = (-deltaXPx / widthPx * current.spanMs).toLong()
        val maxStart = (durationMs - current.spanMs).coerceAtLeast(0L)
        val newStart = (current.startMs + deltaMs).coerceIn(0L, maxStart)
        return Window(newStart, newStart + current.spanMs)
    }

    fun resolveRulerStepMs(spanMs: Long): Long = when {
        spanMs <= 3_000L -> 500L
        spanMs <= 8_000L -> 1_000L
        spanMs <= 20_000L -> 2_000L
        spanMs <= 45_000L -> 5_000L
        spanMs <= 120_000L -> 10_000L
        spanMs <= 300_000L -> 30_000L
        else -> 60_000L
    }
}

/**
 * ピンチズーム・横スクロール・タップによる秒数指定に対応した音声波形タイムラインビュー。
 */
internal class MusicWaveformTimelineView(context: Context) : View(context) {

    var onTimestampSelected: ((WaveformTarget, Long) -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private var peaks: FloatArray = FloatArray(0)
    private var loading: Boolean = true
    private var durationMs: Long = 0L
    private var window = MusicWaveformViewport.Window(0L, 1_000L)

    private var playheadMs: Long = 0L
    private var introSkipMs: Long = 0L
    private var loopEnabled: Boolean = false
    private var loopStartMs: Long = 0L
    private var loopEndMs: Long = 0L
    private var activeTarget: WaveformTarget = WaveformTarget.INTRO_SKIP

    private var accentColor: Int = Color.parseColor("#FF4F87")
    private val bgRect = RectF()
    private val pillRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF16141E.toInt()
        style = Paint.Style.FILL
    }
    private val rulerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1E1B29.toInt()
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x22FFFFFF
        strokeWidth = 1f * dp
    }
    private val rulerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF9B96A8.toInt()
        textSize = 9.5f * dp
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7A7490.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val waveActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFCE93D8.toInt()
        strokeCap = Paint.Cap.ROUND
    }
    private val skipShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x224FC3F7
        style = Paint.Style.FILL
    }
    private val loopShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x2666BB6A
        style = Paint.Style.FILL
    }
    private val markerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2f * dp
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 9f * dp
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val playheadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 1.8f * dp
    }
    private val centerHintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8E8A9B.toInt()
        textSize = 11.5f * dp
        textAlign = Paint.Align.CENTER
    }

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var isDragging = false
    private var isScrubbingMarker = false
    private var multiTouchOccurred = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (durationMs <= 0L || width <= 0) {
                    return false
                }
                val focalRatio = (detector.focusX / width.toFloat()).coerceIn(0f, 1f)
                window = MusicWaveformViewport.zoomAroundFocal(
                    current = window,
                    durationMs = durationMs,
                    scaleFactor = detector.scaleFactor,
                    focalRatio = focalRatio
                )
                onZoomChanged?.invoke(currentZoomFactor())
                invalidate()
                return true
            }
        }
    )

    fun setAccentColor(color: Int) {
        accentColor = color
        waveActivePaint.color = color
        invalidate()
    }

    fun setLoading(isLoading: Boolean) {
        loading = isLoading
        invalidate()
    }

    fun setWaveform(durationMs: Long, peaks: FloatArray?) {
        val safeDur = durationMs.coerceAtLeast(1L)
        val durChanged = this.durationMs != safeDur
        this.durationMs = safeDur
        this.peaks = peaks ?: FloatArray(0)
        this.loading = false
        if (durChanged || window.endMs > safeDur) {
            window = MusicWaveformViewport.Window(0L, safeDur)
            onZoomChanged?.invoke(1f)
        }
        invalidate()
    }

    fun updateMarkers(
        durationMs: Long,
        playheadMs: Long,
        introSkipMs: Long,
        loopEnabled: Boolean,
        loopStartMs: Long,
        loopEndMs: Long
    ) {
        val safeDur = durationMs.coerceAtLeast(1L)
        if (this.durationMs <= 1L && safeDur > 1L) {
            this.durationMs = safeDur
            window = MusicWaveformViewport.Window(0L, safeDur)
        }
        this.playheadMs = playheadMs.coerceIn(0L, safeDur)
        this.introSkipMs = introSkipMs.coerceIn(0L, safeDur)
        this.loopEnabled = loopEnabled
        this.loopStartMs = loopStartMs.coerceIn(0L, safeDur)
        this.loopEndMs = loopEndMs.coerceIn(0L, safeDur)
        invalidate()
    }

    fun setActiveTarget(target: WaveformTarget) {
        activeTarget = target
        invalidate()
    }

    fun currentZoomFactor(): Float {
        if (durationMs <= 0L) {
            return 1f
        }
        return (durationMs.toFloat() / window.spanMs.toFloat()).coerceAtLeast(1f)
    }

    fun zoomBy(factor: Float) {
        if (durationMs <= 0L) {
            return
        }
        val focusMs = activeTargetMs()
        val focalRatio = if (focusMs in window.startMs..window.endMs) {
            (focusMs - window.startMs).toFloat() / window.spanMs.toFloat()
        } else {
            0.5f
        }
        window = MusicWaveformViewport.zoomAroundFocal(window, durationMs, factor, focalRatio)
        onZoomChanged?.invoke(currentZoomFactor())
        invalidate()
    }

    fun resetZoom() {
        if (durationMs <= 0L) {
            return
        }
        window = MusicWaveformViewport.Window(0L, durationMs)
        onZoomChanged?.invoke(1f)
        invalidate()
    }

    fun focusOnActiveTarget() {
        if (durationMs <= 0L || window.spanMs >= durationMs) {
            return
        }
        val targetMs = activeTargetMs()
        val half = window.spanMs / 2L
        val maxStart = (durationMs - window.spanMs).coerceAtLeast(0L)
        val newStart = (targetMs - half).coerceIn(0L, maxStart)
        window = MusicWaveformViewport.Window(newStart, newStart + window.spanMs)
        invalidate()
    }

    private fun activeTargetMs(): Long = when (activeTarget) {
        WaveformTarget.PLAYHEAD -> playheadMs
        WaveformTarget.INTRO_SKIP -> introSkipMs
        WaveformTarget.LOOP_START -> loopStartMs
        WaveformTarget.LOOP_END -> loopEndMs
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (durationMs <= 0L || width <= 0) {
            return super.onTouchEvent(event)
        }
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x
                downY = event.y
                lastX = event.x
                isDragging = false
                multiTouchOccurred = false
                val activeX = MusicWaveformViewport.msToX(activeTargetMs(), width.toFloat(), window)
                val nearActiveMarker = abs(event.x - activeX) <= 22f * dp
                isScrubbingMarker = currentZoomFactor() <= 1.05f || nearActiveMarker
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                multiTouchOccurred = true
                isScrubbingMarker = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector.isInProgress || event.pointerCount > 1) {
                    multiTouchOccurred = true
                    return true
                }
                val dxTotal = event.x - downX
                val dyTotal = event.y - downY
                if (!isDragging && (abs(dxTotal) > touchSlop || abs(dyTotal) > touchSlop)) {
                    isDragging = true
                }
                if (isDragging) {
                    if (isScrubbingMarker) {
                        val ms = MusicWaveformViewport.xToMs(event.x, width.toFloat(), window)
                        onTimestampSelected?.invoke(activeTarget, ms)
                    } else {
                        val deltaX = event.x - lastX
                        window = MusicWaveformViewport.panByPixels(window, durationMs, deltaX, width.toFloat())
                        invalidate()
                    }
                }
                lastX = event.x
                return true
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!multiTouchOccurred && !isDragging) {
                    val ms = MusicWaveformViewport.xToMs(event.x, width.toFloat(), window)
                    onTimestampSelected?.invoke(activeTarget, ms)
                    performClick()
                }
                isDragging = false
                isScrubbingMarker = false
                multiTouchOccurred = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                isDragging = false
                isScrubbingMarker = false
                multiTouchOccurred = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            return
        }

        val radius = 10f * dp
        val rulerHeight = 20f * dp
        bgRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)

        // 上部タイムルーラー帯
        canvas.save()
        canvas.clipRect(0f, 0f, w, rulerHeight)
        canvas.drawRoundRect(bgRect, radius, radius, rulerBgPaint)
        canvas.restore()

        val waveTop = rulerHeight + 6f * dp
        val waveBottom = h - 8f * dp
        val waveCenterY = (waveTop + waveBottom) * 0.5f
        val maxHalfAmp = ((waveBottom - waveTop) * 0.46f).coerceAtLeast(4f)

        if (durationMs > 0L) {
            drawRuler(canvas, w, rulerHeight, h)
            drawShadedRegions(canvas, w, rulerHeight, h)
        }

        if (loading) {
            canvas.drawText("波形を読み込み中...", w * 0.5f, waveCenterY + 4f * dp, centerHintPaint)
        } else if (peaks.isEmpty()) {
            canvas.drawText("波形データを利用できません（タップで秒数指定可能）", w * 0.5f, waveCenterY + 4f * dp, centerHintPaint)
        } else {
            drawWaveformBars(canvas, w, waveCenterY, maxHalfAmp)
        }

        if (durationMs > 0L) {
            drawMarkers(canvas, w, rulerHeight, h)
        }
    }

    private fun drawRuler(canvas: Canvas, w: Float, rulerHeight: Float, h: Float) {
        val stepMs = MusicWaveformViewport.resolveRulerStepMs(window.spanMs)
        val firstTick = ceil(window.startMs.toDouble() / stepMs.toDouble()).toLong() * stepMs
        var tick = firstTick
        while (tick <= window.endMs) {
            val x = MusicWaveformViewport.msToX(tick, w, window)
            if (x in 0f..w) {
                canvas.drawLine(x, rulerHeight, x, h, gridPaint)
                val label = formatRulerLabel(tick, stepMs)
                val tx = x.coerceIn(4f * dp, w - 36f * dp)
                canvas.drawText(label, tx + 2f * dp, rulerHeight - 6f * dp, rulerTextPaint)
            }
            tick += stepMs
        }
    }

    private fun drawShadedRegions(canvas: Canvas, w: Float, top: Float, bottom: Float) {
        if (introSkipMs > 0L) {
            val skipX = MusicWaveformViewport.msToX(introSkipMs, w, window).coerceIn(0f, w)
            if (skipX > 0f) {
                canvas.drawRect(0f, top, skipX, bottom, skipShadePaint)
            }
        }
        if (loopEnabled && loopEndMs > loopStartMs) {
            val sx = MusicWaveformViewport.msToX(loopStartMs, w, window).coerceIn(0f, w)
            val ex = MusicWaveformViewport.msToX(loopEndMs, w, window).coerceIn(0f, w)
            if (ex > sx) {
                canvas.drawRect(sx, top, ex, bottom, loopShadePaint)
            }
        }
    }

    private fun drawWaveformBars(canvas: Canvas, w: Float, centerY: Float, maxHalfAmp: Float) {
        val barStep = (3f * dp).coerceAtLeast(2f)
        val barWidth = (barStep * 0.65f).coerceAtLeast(1.5f)
        wavePaint.strokeWidth = barWidth
        waveActivePaint.strokeWidth = barWidth

        val binCount = peaks.size
        var x = barStep * 0.5f
        while (x < w) {
            val ms0 = MusicWaveformViewport.xToMs(x - barStep * 0.5f, w, window)
            val ms1 = MusicWaveformViewport.xToMs(x + barStep * 0.5f, w, window)
            val b0 = floor((ms0.toDouble() / durationMs.toDouble()) * binCount).toInt().coerceIn(0, binCount - 1)
            val b1 = ceil((ms1.toDouble() / durationMs.toDouble()) * binCount).toInt().coerceIn(b0, binCount - 1)
            var amp = 0f
            for (b in b0..b1) {
                if (peaks[b] > amp) {
                    amp = peaks[b]
                }
            }
            val halfH = max(2f * dp, amp * maxHalfAmp)
            val midMs = (ms0 + ms1) / 2L
            val inLoop = loopEnabled && midMs in loopStartMs..loopEndMs
            val paint = if (inLoop) waveActivePaint else wavePaint
            canvas.drawLine(x, centerY - halfH, x, centerY + halfH, paint)
            x += barStep
        }
    }

    private fun drawMarkers(canvas: Canvas, w: Float, rulerHeight: Float, h: Float) {
        // Intro Skip マーカー（シアン）
        drawLabeledMarker(
            canvas = canvas,
            w = w,
            ms = introSkipMs,
            color = 0xFF4FC3F7.toInt(),
            label = "SKIP",
            rulerHeight = rulerHeight,
            h = h,
            emphasized = activeTarget == WaveformTarget.INTRO_SKIP
        )

        if (loopEnabled) {
            drawLabeledMarker(
                canvas = canvas,
                w = w,
                ms = loopStartMs,
                color = 0xFF66BB6A.toInt(),
                label = "A",
                rulerHeight = rulerHeight,
                h = h,
                emphasized = activeTarget == WaveformTarget.LOOP_START
            )
            drawLabeledMarker(
                canvas = canvas,
                w = w,
                ms = loopEndMs,
                color = 0xFFFF7043.toInt(),
                label = "B",
                rulerHeight = rulerHeight,
                h = h,
                emphasized = activeTarget == WaveformTarget.LOOP_END
            )
        }

        // 現在再生位置（ホワイト）
        val px = MusicWaveformViewport.msToX(playheadMs, w, window)
        if (px in 0f..w) {
            canvas.drawLine(px, rulerHeight, px, h, playheadPaint)
            canvas.drawCircle(px, rulerHeight + 4f * dp, 3.5f * dp, playheadPaint)
        }
    }

    private fun drawLabeledMarker(
        canvas: Canvas,
        w: Float,
        ms: Long,
        color: Int,
        label: String,
        rulerHeight: Float,
        h: Float,
        emphasized: Boolean
    ) {
        val x = MusicWaveformViewport.msToX(ms, w, window)
        if (x < -2f || x > w + 2f) {
            return
        }
        markerLinePaint.color = color
        markerLinePaint.strokeWidth = if (emphasized) 2.5f * dp else 1.5f * dp
        canvas.drawLine(x, rulerHeight, x, h, markerLinePaint)

        val pillW = (label.length * 6.5f + 10f) * dp
        val pillH = 14f * dp
        val cx = x.coerceIn(pillW * 0.5f + 2f * dp, w - pillW * 0.5f - 2f * dp)
        pillRect.set(cx - pillW * 0.5f, rulerHeight + 2f * dp, cx + pillW * 0.5f, rulerHeight + 2f * dp + pillH)
        pillPaint.color = color
        canvas.drawRoundRect(pillRect, 4f * dp, 4f * dp, pillPaint)
        canvas.drawText(label, cx, pillRect.bottom - 3.5f * dp, pillTextPaint)
    }

    private fun formatRulerLabel(ms: Long, stepMs: Long): String {
        val totalSec = ms / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return if (stepMs < 1_000L) {
            val tenths = (ms % 1000L) / 100L
            "%d:%02d.%d".format(min, sec, tenths)
        } else {
            "%d:%02d".format(min, sec)
        }
    }
}
