package com.example.kennys_dokidoki_wallpaper

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * QQ音楽風の2色流体グラデーション背景レンダラー。
 * ジャケットから抽出した第1色をベースに塗り、対照的な第2色を持つ2つの柔らかな円形オーブを
 * 180度対角配置で画面中心のまわりに反時計回りで周回させる。
 * 単位 RadialGradient シェーダーを1回だけ生成し、毎フレームは Matrix 更新のみで描画する。
 */
internal class MusicFluidBgRenderer {

    private companion object {
        const val REVOLUTION_SECONDS = 16.0
        const val ORBIT_RADIUS_X_RATIO = 0.50f
        const val ORBIT_RADIUS_Y_RATIO = 0.44f
        const val ORB_SIZE_RATIO = 0.64f
        const val SCRIM_COLOR = 0x14000000
    }

    private var cachedOrbArgb: Int? = null
    private val orbPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var orbShader: RadialGradient? = null
    private val matrix = Matrix()
    private val scrimPaint = Paint().apply { color = SCRIM_COLOR }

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

        // 白文字の視認性を保つ極薄スクリム
        canvas.drawRect(0f, 0f, w, h, scrimPaint)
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
        val stops = floatArrayOf(0f, 0.30f, 0.60f, 0.84f, 1f)
        val colors = intArrayOf(
            rgb or (0xFA shl 24),
            rgb or (0xD4 shl 24),
            rgb or (0x72 shl 24),
            rgb or (0x20 shl 24),
            rgb
        )
        val grad = RadialGradient(0f, 0f, 1f, colors, stops, Shader.TileMode.CLAMP)
        orbShader = grad
        orbPaint.shader = grad
    }
}
