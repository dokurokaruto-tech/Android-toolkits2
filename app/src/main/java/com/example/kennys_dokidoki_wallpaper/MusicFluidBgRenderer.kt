package com.example.kennys_dokidoki_wallpaper

import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * QQ音楽・Apple Music 風の「ジャケット色から抽出した動く流体グラデーション背景」レンダラー。
 * 単位 RadialGradient シェーダーを曲変更時に1回だけ生成し、毎フレームは Matrix 更新のみで
 * ゼロアロケーション・GPU高速描画する。
 */
internal class MusicFluidBgRenderer {

    private companion object {
        const val SCRIM_COLOR = 0x1A000000
    }

    private var cachedPalette: MusicFluidPalette? = null
    private val orbPaints = Array(4) { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val orbShaders = arrayOfNulls<RadialGradient>(4)
    private val matrix = Matrix()
    private val scrimPaint = Paint().apply { color = SCRIM_COLOR }

    fun draw(canvas: Canvas, w: Float, h: Float, palette: MusicFluidPalette) {
        if (w <= 0f || h <= 0f) {
            return
        }
        ensureShaders(palette)
        val t = SystemClock.uptimeMillis() / 1000.0

        // ベース色
        canvas.drawColor(palette.baseArgb)

        val maxDim = max(w, h)

        // 4つの大きなカラーオーブが滑らかなリサージュ軌道でゆっくり溶け合いながら移動する
        drawOrb(
            canvas = canvas,
            index = 0,
            cx = w * (0.28f + 0.34f * sin(t * 0.27).toFloat()),
            cy = h * (0.24f + 0.28f * cos(t * 0.21).toFloat()),
            radius = maxDim * (0.72f + 0.08f * sin(t * 0.19).toFloat()),
            w = w,
            h = h
        )
        drawOrb(
            canvas = canvas,
            index = 1,
            cx = w * (0.76f + 0.30f * cos(t * 0.23 + 1.1).toFloat()),
            cy = h * (0.34f + 0.32f * sin(t * 0.18 + 0.7).toFloat()),
            radius = maxDim * (0.76f + 0.08f * cos(t * 0.16).toFloat()),
            w = w,
            h = h
        )
        drawOrb(
            canvas = canvas,
            index = 2,
            cx = w * (0.32f + 0.34f * cos(t * 0.19 + 2.4).toFloat()),
            cy = h * (0.74f + 0.24f * sin(t * 0.25 + 1.8).toFloat()),
            radius = maxDim * (0.78f + 0.07f * sin(t * 0.22 + 1.0).toFloat()),
            w = w,
            h = h
        )
        drawOrb(
            canvas = canvas,
            index = 3,
            cx = w * (0.72f + 0.32f * sin(t * 0.21 + 3.6).toFloat()),
            cy = h * (0.78f + 0.22f * cos(t * 0.24 + 2.9).toFloat()),
            radius = maxDim * (0.70f + 0.09f * cos(t * 0.17 + 0.5).toFloat()),
            w = w,
            h = h
        )

        // テキスト視認性を整える極薄スクリム
        canvas.drawRect(0f, 0f, w, h, scrimPaint)
    }

    private fun drawOrb(
        canvas: Canvas,
        index: Int,
        cx: Float,
        cy: Float,
        radius: Float,
        w: Float,
        h: Float
    ) {
        val shader = orbShaders[index] ?: return
        matrix.reset()
        matrix.setScale(radius, radius)
        matrix.postTranslate(cx, cy)
        shader.setLocalMatrix(matrix)
        canvas.drawRect(0f, 0f, w, h, orbPaints[index])
    }

    private fun ensureShaders(palette: MusicFluidPalette) {
        if (cachedPalette == palette && orbShaders[0] != null) {
            return
        }
        cachedPalette = palette
        val colors = intArrayOf(palette.orb1Argb, palette.orb2Argb, palette.orb3Argb, palette.orb4Argb)
        val stops = floatArrayOf(0f, 0.38f, 0.72f, 1f)
        for (i in 0 until 4) {
            val rgb = colors[i] and 0x00FFFFFF
            val stopsColors = intArrayOf(
                rgb or (0xD8 shl 24),
                rgb or (0x98 shl 24),
                rgb or (0x38 shl 24),
                rgb
            )
            val grad = RadialGradient(0f, 0f, 1f, stopsColors, stops, Shader.TileMode.CLAMP)
            orbShaders[i] = grad
            orbPaints[i].shader = grad
        }
    }
}
