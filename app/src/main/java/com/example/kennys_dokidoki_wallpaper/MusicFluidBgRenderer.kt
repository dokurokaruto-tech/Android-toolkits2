package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.os.SystemClock
import android.util.Half
import java.nio.ShortBuffer
import kotlin.math.PI
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * QQ音楽風の4極2色流体グラデーション背景レンダラー。
 *
 * 画面外周の楕円軌道上に色A×2極（180°対向）と色B×2極（90°位相ずれ・180°対向）を配置し、
 * ピクセル等方空間の逆二乗重み (1 / (d^2 + eps)) で対等にブレンドしながら反時計回りに回転させる。
 *
 *   [曲切替時1回]  colorA / colorB を OKLab 知覚均等色空間で 512 段階補間 → F16/8bit LUT 生成
 *   [毎フレーム]   X/Y の 1D 二乗距離配列を事前計算 → 4極 IDW で LUT 引きし RGBA_F16 へ書き込み
 *   [GPU描画]      BitmapShader + drawRect のバイリニア拡大 + ハードウェアディザで段差ゼロ出力
 */
internal class MusicFluidBgRenderer {

    private companion object {
        const val REVOLUTION_SECONDS = 12.6
        const val ORBIT_RADIUS_X_RATIO = 0.52f
        const val ORBIT_RADIUS_Y_RATIO = 0.48f
        const val POLE_EPSILON_RATIO = 0.008f
        const val SCRIM_FACTOR = 0.96f

        // 低周波フィールドは長辺 96 セルでナイキスト余裕十分
        const val FIELD_LONG_CELLS = 96
        const val LUT_SIZE = 512
        const val LUT_MAX_INDEX = LUT_SIZE - 1
        const val CHANNELS = 4
    }

    private enum class FieldFormat {
        HALF_FLOAT,
        BYTE
    }

    private var fieldBitmap: Bitmap? = null
    private var fieldFormat = FieldFormat.HALF_FLOAT
    private var fieldW = 0
    private var fieldH = 0
    private var halfPixels = ShortArray(0)
    private var halfBuffer: ShortBuffer = ShortBuffer.wrap(halfPixels)
    private var bytePixels = IntArray(0)

    // 4極 (A1, A2, B1, B2) 用の 1D 二乗距離キャッシュ（毎フレームのアロケーションゼロ）
    private var dx2A1 = FloatArray(0)
    private var dx2A2 = FloatArray(0)
    private var dx2B1 = FloatArray(0)
    private var dx2B2 = FloatArray(0)
    private var dy2A1 = FloatArray(0)
    private var dy2A2 = FloatArray(0)
    private var dy2B1 = FloatArray(0)
    private var dy2B2 = FloatArray(0)

    // OKLab 補間済み 512 段階カラー LUT（曲変更時のみ再構築）
    private var cachedBase = 0
    private var cachedOrb = 0
    private var hasPalette = false
    private val lutHalfR = ShortArray(LUT_SIZE)
    private val lutHalfG = ShortArray(LUT_SIZE)
    private val lutHalfB = ShortArray(LUT_SIZE)
    private val lutByte = IntArray(LUT_SIZE)

    private val shaderMatrix = Matrix()
    private var fieldShader: BitmapShader? = null
    private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
        isFilterBitmap = true
        isDither = true
    }

    fun draw(canvas: Canvas, w: Float, h: Float, palette: MusicFluidPalette) {
        if (w <= 0f || h <= 0f) {
            return
        }
        rebuildLutIfNeeded(palette)
        val bmp = ensureField(w, h) ?: return

        // 画面座標 (+Y が下) で反時計回りに回転するよう y 成分を反転。
        // 色Bの極を angle / angle+π、色Aの極を 90° ずらした angle+π/2 / angle+3π/2 に配置する。
        val t = SystemClock.uptimeMillis() / 1000.0
        val angle = (t / REVOLUTION_SECONDS) * (2.0 * PI)
        val cosA = cos(angle).toFloat()
        val sinA = sin(angle).toFloat()
        val rx = w * ORBIT_RADIUS_X_RATIO
        val ry = h * ORBIT_RADIUS_Y_RATIO
        val cx = w * 0.5f
        val cy = h * 0.5f

        val bx = rx * cosA
        val by = -ry * sinA
        val ax = -rx * sinA
        val ay = -ry * cosA

        fillField(w, h, cx + ax, cy + ay, cx - ax, cy - ay, cx + bx, cy + by, cx - bx, cy - by)
        uploadField(bmp)

        val shader = fieldShader ?: return
        shaderMatrix.setScale(w / fieldW, h / fieldH)
        shader.setLocalMatrix(shaderMatrix)
        canvas.drawRect(0f, 0f, w, h, drawPaint)
    }

    fun release() {
        drawPaint.shader = null
        fieldShader = null
        fieldBitmap?.recycle()
        fieldBitmap = null
        fieldW = 0
        fieldH = 0
    }

    /** 4極 (色A×2, 色B×2) の逆二乗重み (1 / (d^2 + eps)) + 事前計算 OKLab LUT で流体場を生成する */
    private fun fillField(
        w: Float,
        h: Float,
        a1x: Float,
        a1y: Float,
        a2x: Float,
        a2y: Float,
        b1x: Float,
        b1y: Float,
        b2x: Float,
        b2y: Float
    ) {
        val shortSide = if (w < h) w else h
        val eps = shortSide * shortSide * POLE_EPSILON_RATIO
        val cellW = w / fieldW
        val cellH = h / fieldH

        for (i in 0 until fieldW) {
            val px = (i + 0.5f) * cellW
            val da1 = px - a1x
            val da2 = px - a2x
            val db1 = px - b1x
            val db2 = px - b2x
            dx2A1[i] = da1 * da1 + eps
            dx2A2[i] = da2 * da2 + eps
            dx2B1[i] = db1 * db1 + eps
            dx2B2[i] = db2 * db2 + eps
        }
        for (j in 0 until fieldH) {
            val py = (j + 0.5f) * cellH
            val da1 = py - a1y
            val da2 = py - a2y
            val db1 = py - b1y
            val db2 = py - b2y
            dy2A1[j] = da1 * da1
            dy2A2[j] = da2 * da2
            dy2B1[j] = db1 * db1
            dy2B2[j] = db2 * db2
        }

        if (fieldFormat == FieldFormat.HALF_FLOAT) {
            fillHalfPixels()
            return
        }
        fillBytePixels()
    }

    private fun fillHalfPixels() {
        var o = 0
        for (j in 0 until fieldH) {
            val ya1 = dy2A1[j]
            val ya2 = dy2A2[j]
            val yb1 = dy2B1[j]
            val yb2 = dy2B2[j]
            for (i in 0 until fieldW) {
                val wa = 1f / (dx2A1[i] + ya1) + 1f / (dx2A2[i] + ya2)
                val wb = 1f / (dx2B1[i] + yb1) + 1f / (dx2B2[i] + yb2)
                val k = ((wb / (wa + wb)) * LUT_MAX_INDEX).toInt().coerceIn(0, LUT_MAX_INDEX)
                halfPixels[o] = lutHalfR[k]
                halfPixels[o + 1] = lutHalfG[k]
                halfPixels[o + 2] = lutHalfB[k]
                halfPixels[o + 3] = HALF_ONE
                o += CHANNELS
            }
        }
    }

    private fun fillBytePixels() {
        var idx = 0
        for (j in 0 until fieldH) {
            val ya1 = dy2A1[j]
            val ya2 = dy2A2[j]
            val yb1 = dy2B1[j]
            val yb2 = dy2B2[j]
            for (i in 0 until fieldW) {
                val wa = 1f / (dx2A1[i] + ya1) + 1f / (dx2A2[i] + ya2)
                val wb = 1f / (dx2B1[i] + yb1) + 1f / (dx2B2[i] + yb2)
                val k = ((wb / (wa + wb)) * LUT_MAX_INDEX).toInt().coerceIn(0, LUT_MAX_INDEX)
                bytePixels[idx++] = lutByte[k]
            }
        }
    }

    private fun uploadField(bmp: Bitmap) {
        if (fieldFormat == FieldFormat.HALF_FLOAT) {
            halfBuffer.rewind()
            bmp.copyPixelsFromBuffer(halfBuffer)
            return
        }
        bmp.setPixels(bytePixels, 0, fieldW, 0, 0, fieldW, fieldH)
    }

    private fun ensureField(w: Float, h: Float): Bitmap? {
        val longSide = max(w, h)
        val fw = ((w / longSide) * FIELD_LONG_CELLS).roundToInt().coerceAtLeast(8)
        val fh = ((h / longSide) * FIELD_LONG_CELLS).roundToInt().coerceAtLeast(8)
        val existing = fieldBitmap
        if (existing != null && !existing.isRecycled && fw == fieldW && fh == fieldH) {
            return existing
        }
        existing?.recycle()
        fieldW = fw
        fieldH = fh
        dx2A1 = FloatArray(fw)
        dx2A2 = FloatArray(fw)
        dx2B1 = FloatArray(fw)
        dx2B2 = FloatArray(fw)
        dy2A1 = FloatArray(fh)
        dy2A2 = FloatArray(fh)
        dy2B1 = FloatArray(fh)
        dy2B2 = FloatArray(fh)

        val half = runCatching {
            Bitmap.createBitmap(
                fw,
                fh,
                Bitmap.Config.RGBA_F16,
                false,
                ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB)
            )
        }.getOrNull()
        if (half != null) {
            fieldFormat = FieldFormat.HALF_FLOAT
            halfPixels = ShortArray(fw * fh * CHANNELS)
            halfBuffer = ShortBuffer.wrap(halfPixels)
            attachField(half)
            return half
        }

        val byteBmp = runCatching {
            Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null
        fieldFormat = FieldFormat.BYTE
        bytePixels = IntArray(fw * fh)
        attachField(byteBmp)
        return byteBmp
    }

    private fun attachField(bmp: Bitmap) {
        fieldBitmap = bmp
        val shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        fieldShader = shader
        drawPaint.shader = shader
    }

    /** 2色を OKLab 色空間で 512 段階補間し、F16 / 8bit LUT を事前構築する */
    private fun rebuildLutIfNeeded(palette: MusicFluidPalette) {
        if (hasPalette && cachedBase == palette.baseArgb && cachedOrb == palette.orbArgb) {
            return
        }
        hasPalette = true
        cachedBase = palette.baseArgb
        cachedOrb = palette.orbArgb

        val labA = argbToOklab(cachedBase)
        val labB = argbToOklab(cachedOrb)
        val rgbOut = FloatArray(3)

        for (i in 0 until LUT_SIZE) {
            val t = i.toFloat() / LUT_MAX_INDEX
            val l = labA[0] + (labB[0] - labA[0]) * t
            val a = labA[1] + (labB[1] - labA[1]) * t
            val b = labA[2] + (labB[2] - labA[2]) * t
            oklabToSrgb(l, a, b, rgbOut)

            val r = (rgbOut[0] * SCRIM_FACTOR).coerceIn(0f, 1f)
            val g = (rgbOut[1] * SCRIM_FACTOR).coerceIn(0f, 1f)
            val bl = (rgbOut[2] * SCRIM_FACTOR).coerceIn(0f, 1f)

            lutHalfR[i] = Half.toHalf(r)
            lutHalfG[i] = Half.toHalf(g)
            lutHalfB[i] = Half.toHalf(bl)
            lutByte[i] = Color.rgb(
                (r * 255f).roundToInt().coerceIn(0, 255),
                (g * 255f).roundToInt().coerceIn(0, 255),
                (bl * 255f).roundToInt().coerceIn(0, 255)
            )
        }
    }

    private fun srgbToLinear(c: Float): Float {
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    private fun linearToSrgb(c: Float): Float {
        val v = c.coerceIn(0f, 1f)
        return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
    }

    private fun argbToOklab(argb: Int): FloatArray {
        val r = srgbToLinear(Color.red(argb) / 255f)
        val g = srgbToLinear(Color.green(argb) / 255f)
        val b = srgbToLinear(Color.blue(argb) / 255f)

        val l = cbrt((0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)).toFloat()
        val m = cbrt((0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)).toFloat()
        val s = cbrt((0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)).toFloat()

        return floatArrayOf(
            0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s,
            1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s,
            0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
        )
    }

    private fun oklabToSrgb(lVal: Float, aVal: Float, bVal: Float, out: FloatArray) {
        val lCube = lVal + 0.3963377774f * aVal + 0.2158037573f * bVal
        val mCube = lVal - 0.1055613458f * aVal - 0.0638541728f * bVal
        val sCube = lVal - 0.0894841775f * aVal - 1.2914855480f * bVal

        val l = lCube * lCube * lCube
        val m = mCube * mCube * mCube
        val s = sCube * sCube * sCube

        val rLin = +4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s
        val gLin = -1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s
        val bLin = -0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s

        out[0] = linearToSrgb(rLin)
        out[1] = linearToSrgb(gLin)
        out[2] = linearToSrgb(bLin)
    }
}

private val HALF_ONE: Short = Half.toHalf(1f)
