package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * QQ音楽風の2色流体グラデーション背景レンダラー。
 * 17分割の滑らかなガウス減衰カーブ（マッハバンド防止）と、静的128x128 TPDFディザテクスチャ
 * （8bit量子化による同心円バンディング防止）を組み合わせ、ゼロアロケーションで滑らかに描画する。
 */
internal class MusicFluidBgRenderer {

    private companion object {
        const val REVOLUTION_SECONDS = 16.0
        const val ORBIT_RADIUS_X_RATIO = 0.50f
        const val ORBIT_RADIUS_Y_RATIO = 0.44f
        const val ORB_SIZE_RATIO = 0.72f
        const val GRADIENT_STOP_COUNT = 17
        const val MAX_ORB_ALPHA = 244
        const val GAUSSIAN_FALLOFF = 3.2
        const val SCRIM_COLOR = 0x14000000
        const val DITHER_TILE_SIZE = 128
        const val DITHER_MAX_ALPHA = 7

        /** 8bitグラデーションの同心円状の階調段差を消すための極薄ディザ用シェーダー（全インスタンス共有） */
        val ditherShader: BitmapShader by lazy {
            val bmp = Bitmap.createBitmap(DITHER_TILE_SIZE, DITHER_TILE_SIZE, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(DITHER_TILE_SIZE * DITHER_TILE_SIZE)
            val rng = Random(0x517CC1B727220A95L)
            for (i in pixels.indices) {
                // 三角分布 (TPDF) の ±微細ノイズで8bit量子化境界を完全に分散させる
                val tri = rng.nextFloat() - rng.nextFloat()
                val alpha = (kotlin.math.abs(tri) * DITHER_MAX_ALPHA).roundToInt().coerceIn(0, DITHER_MAX_ALPHA)
                pixels[i] = if (tri >= 0f) {
                    Color.argb(alpha, 255, 255, 255)
                } else {
                    Color.argb(alpha, 0, 0, 0)
                }
            }
            bmp.setPixels(pixels, 0, DITHER_TILE_SIZE, 0, 0, DITHER_TILE_SIZE, DITHER_TILE_SIZE)
            BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        }
    }

    private var cachedOrbArgb: Int? = null
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        isDither = true
    }
    private var orbShader: RadialGradient? = null
    private val matrix = Matrix()
    private val scrimPaint = Paint(Paint.DITHER_FLAG).apply {
        color = SCRIM_COLOR
        isDither = true
    }
    private val ditherPaint = Paint(Paint.DITHER_FLAG).apply {
        shader = ditherShader
        isDither = true
    }

    fun draw(canvas: Canvas, w: Float, h: Float, palette: MusicFluidPalette) {
        if (w <= 0f || h <= 0f) {
            return
        }
        ensureShader(palette.orbArgb)

        // 第1色（ベース色）で全面を塗る
        canvas.drawColor(palette.baseArgb)

        // 画面座標系 (+Yが下) で角度が増えると反時計回りになるよう y 成分にマイナスを掛ける
        val t = SystemClock.uptimeMillis() / 1000.0
        val angle = (t / REVOLUTION_SECONDS) * (2.0 * PI)
        val centerX = w * 0.5f
        val centerY = h * 0.5f
        val orbitRx = w * ORBIT_RADIUS_X_RATIO
        val orbitRy = h * ORBIT_RADIUS_Y_RATIO
        val orbRadius = max(w, h) * ORB_SIZE_RATIO

        val dx = orbitRx * cos(angle).toFloat()
        val dy = -orbitRy * sin(angle).toFloat()

        // 180度対角に配置された第2色の2つのオーブを反時計回りで描画
        drawOrb(canvas, centerX + dx, centerY + dy, orbRadius, w, h)
        drawOrb(canvas, centerX - dx, centerY - dy, orbRadius, w, h)

        // 白文字の視認性を保つ極薄スクリム + バンディング除去ディザ
        canvas.drawRect(0f, 0f, w, h, scrimPaint)
        canvas.drawRect(0f, 0f, w, h, ditherPaint)
    }

    private fun drawOrb(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        w: Float,
        h: Float
    ) {
        val shader = orbShader ?: return
        matrix.reset()
        matrix.setScale(radius, radius)
        matrix.postTranslate(cx, cy)
        shader.setLocalMatrix(matrix)
        canvas.drawRect(0f, 0f, w, h, orbPaint)
    }

    private fun ensureShader(orbArgb: Int) {
        if (cachedOrbArgb == orbArgb && orbShader != null) {
            return
        }
        cachedOrbArgb = orbArgb
        val rgb = orbArgb and 0x00FFFFFF
        val stops = FloatArray(GRADIENT_STOP_COUNT)
        val colors = IntArray(GRADIENT_STOP_COUNT)

        // ガウス曲線 × コサイン窓で中心〜外縁の傾きを完全に連続にし、輪郭（マッハバンド）を無くす
        for (i in 0 until GRADIENT_STOP_COUNT) {
            val r = i.toFloat() / (GRADIENT_STOP_COUNT - 1).toFloat()
            stops[i] = r
            val gaussian = exp(-GAUSSIAN_FALLOFF * r * r)
            val window = 0.5 * (1.0 + cos(PI * r))
            val alpha = (MAX_ORB_ALPHA * gaussian * window).roundToInt().coerceIn(0, 255)
            colors[i] = rgb or (alpha shl 24)
        }
        colors[GRADIENT_STOP_COUNT - 1] = rgb

        val grad = RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP)
        orbShader = grad
        orbPaint.shader = grad
    }
}
