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
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * QQ音楽風の2色流体グラデーション背景レンダラー。
 *
 * RadialGradient は「区分線形補間（傾きの折れ目＝マッハバンド）」と
 * 「8bit乗算済みアルファの量子化（同心円の段差）」で輪郭が出るため使わない。
 * 代わりに低解像度の半精度浮動小数 (RGBA_F16) カラーフィールドを毎フレーム数式で直接計算し、
 * GPU のバイリニア補間で全画面に引き伸ばす。
 *
 *   [CPU: ~70x160 の連続ガウス場を float で計算]
 *            │  (F16 = 8bit の約8倍の階調)
 *            ▼
 *   [GPU: BitmapShader でバイリニア拡大 + 出力時ディザ] ──▶ 8bit 画面
 *
 * drawBitmap の高速テクスチャ経路はディザを無視するため、必ずシェーダー経路 (drawRect) で描く。
 *
 * 色は全て不透明で合成済みのため、アルファ由来の量子化は発生しない。
 */
internal class MusicFluidBgRenderer {

    private companion object {
        const val REVOLUTION_SECONDS = 16.0
        const val ORBIT_RADIUS_X_RATIO = 0.50f
        const val ORBIT_RADIUS_Y_RATIO = 0.44f

        // オーブの柔らかさ（画面長辺に対するガウス σ）
        const val ORB_SIGMA_RATIO = 0.30f
        const val ORB_STRENGTH = 0.92f

        // 白文字の視認性を保つための明度係数（旧スクリム相当）
        const val SCRIM_FACTOR = 0.93f

        // フィールドの長辺セル数。滑らかな低周波場なので 160 で十分
        const val FIELD_LONG_CELLS = 160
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

    // パレットを 0..1 の float に展開したキャッシュ
    private var cachedBase = 0
    private var cachedOrb = 0
    private var hasPalette = false
    private var baseR = 0f
    private var baseG = 0f
    private var baseB = 0f
    private var diffR = 0f
    private var diffG = 0f
    private var diffB = 0f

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
        updatePalette(palette)
        val bmp = ensureField(w, h) ?: return

        // 反時計回り（画面座標は +Y が下なので y 成分を反転）に周回する対角2オーブ
        val t = SystemClock.uptimeMillis() / 1000.0
        val angle = (t / REVOLUTION_SECONDS) * (2.0 * PI)
        val dx = w * ORBIT_RADIUS_X_RATIO * cos(angle).toFloat()
        val dy = -h * ORBIT_RADIUS_Y_RATIO * sin(angle).toFloat()
        val cx = w * 0.5f
        val cy = h * 0.5f

        fillField(w, h, cx + dx, cy + dy, cx - dx, cy - dy)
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

    /** 各セル中心で2オーブのガウス重みを合成し、ベース色→オーブ色を連続的に補間する */
    private fun fillField(w: Float, h: Float, ax: Float, ay: Float, bx: Float, by: Float) {
        val sigma = max(w, h) * ORB_SIGMA_RATIO
        val inv2Sigma2 = 1f / (2f * sigma * sigma)
        val cellW = w / fieldW
        val cellH = h / fieldH

        var idx = 0
        for (j in 0 until fieldH) {
            val py = (j + 0.5f) * cellH
            val ay2 = (py - ay) * (py - ay)
            val by2 = (py - by) * (py - by)
            for (i in 0 until fieldW) {
                val px = (i + 0.5f) * cellW

                // 2つのオーブを「スクリーン合成」で結合: 重なっても飽和せず滑らか
                val wa = exp(-((px - ax) * (px - ax) + ay2) * inv2Sigma2)
                val wb = exp(-((px - bx) * (px - bx) + by2) * inv2Sigma2)
                val mix = (1f - (1f - wa) * (1f - wb)) * ORB_STRENGTH

                val r = (baseR + diffR * mix) * SCRIM_FACTOR
                val g = (baseG + diffG * mix) * SCRIM_FACTOR
                val b = (baseB + diffB * mix) * SCRIM_FACTOR
                writePixel(idx, r, g, b)
                idx++
            }
        }
    }

    private fun writePixel(idx: Int, r: Float, g: Float, b: Float) {
        if (fieldFormat == FieldFormat.HALF_FLOAT) {
            val o = idx * CHANNELS
            halfPixels[o] = Half.toHalf(r)
            halfPixels[o + 1] = Half.toHalf(g)
            halfPixels[o + 2] = Half.toHalf(b)
            halfPixels[o + 3] = HALF_ONE
            return
        }
        bytePixels[idx] = Color.rgb(
            (r * 255f).roundToInt().coerceIn(0, 255),
            (g * 255f).roundToInt().coerceIn(0, 255),
            (b * 255f).roundToInt().coerceIn(0, 255)
        )
    }

    private fun uploadField(bmp: Bitmap) {
        if (fieldFormat == FieldFormat.HALF_FLOAT) {
            halfBuffer.rewind()
            bmp.copyPixelsFromBuffer(halfBuffer)
            return
        }
        bmp.setPixels(bytePixels, 0, fieldW, 0, 0, fieldW, fieldH)
    }

    /** 画面アスペクトに合わせたフィールドを確保。F16 が使えない端末は 8bit にフォールバック */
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

    private fun updatePalette(palette: MusicFluidPalette) {
        if (hasPalette && cachedBase == palette.baseArgb && cachedOrb == palette.orbArgb) {
            return
        }
        hasPalette = true
        cachedBase = palette.baseArgb
        cachedOrb = palette.orbArgb
        baseR = Color.red(cachedBase) / 255f
        baseG = Color.green(cachedBase) / 255f
        baseB = Color.blue(cachedBase) / 255f
        diffR = Color.red(cachedOrb) / 255f - baseR
        diffG = Color.green(cachedOrb) / 255f - baseG
        diffB = Color.blue(cachedOrb) / 255f - baseB
    }
}

private val HALF_ONE: Short = Half.toHalf(1f)
