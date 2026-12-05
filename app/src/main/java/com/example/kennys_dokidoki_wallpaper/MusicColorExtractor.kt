package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.Color
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

data class MusicThemeColors(
    val backgroundArgb: Int,
    val accentArgb: Int,
    val foregroundArgb: Int,
    val mutedForegroundArgb: Int
)

data class MusicFluidPalette(
    val baseArgb: Int,
    val orb1Argb: Int,
    val orb2Argb: Int,
    val orb3Argb: Int,
    val orb4Argb: Int
)

/**
 * ジャケット画像から洗練された単色背景・アクセント色・文字コントラスト色を自動抽出する。
 * 外周ピクセルの重みを高めることで、枠色や支配的なテーマカラーを自然に拾う。
 */
internal object MusicColorExtractor {

    private const val DEFAULT_BG = 0xFF1A1423.toInt()
    private const val DEFAULT_ACCENT = 0xFFD0BCFF.toInt()
    private const val HUE_BUCKETS = 36
    private const val SAMPLE_GRID = 24
    private const val TARGET_BG_VALUE = 0.34f
    private const val MIN_BG_VALUE = 0.20f
    private const val MAX_BG_VALUE = 0.42f
    private const val LIGHT_LUMA_THRESHOLD = 0.62f

    private val cache = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val fluidCache = ConcurrentHashMap<String, MusicFluidPalette>()

    /** QQ音楽風の動くグラデーション用に、ジャケットの4象限＋代表色から調和する4〜5色を抽出する */
    fun extractFluidPalette(cacheKey: String?, bitmap: Bitmap?): MusicFluidPalette {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return MusicFluidPalette(
                baseArgb = 0xFF161322.toInt(),
                orb1Argb = 0xFF3A2C5E.toInt(),
                orb2Argb = 0xFF224258.toInt(),
                orb3Argb = 0xFF5A2A48.toInt(),
                orb4Argb = 0xFF28345C.toInt()
            )
        }
        if (!cacheKey.isNullOrBlank()) {
            fluidCache[cacheKey]?.let { return it }
        }

        val w = bitmap.width
        val h = bitmap.height
        val q1 = sampleRegionColor(bitmap, 0, 0, w / 2, h / 2)
        val q2 = sampleRegionColor(bitmap, w / 2, 0, w, h / 2)
        val q3 = sampleRegionColor(bitmap, 0, h / 2, w / 2, h)
        val q4 = sampleRegionColor(bitmap, w / 2, h / 2, w, h)

        val base = tuneFluidColor(q1, minVal = 0.16f, maxVal = 0.26f, satBoost = 0.95f)
        val orb1 = tuneFluidColor(q1, minVal = 0.34f, maxVal = 0.54f, satBoost = 1.25f)
        val orb2 = tuneFluidColor(q2, minVal = 0.32f, maxVal = 0.52f, satBoost = 1.25f)
        val orb3 = tuneFluidColor(q3, minVal = 0.30f, maxVal = 0.50f, satBoost = 1.20f)
        val orb4 = tuneFluidColor(q4, minVal = 0.34f, maxVal = 0.54f, satBoost = 1.25f)

        val palette = MusicFluidPalette(base, orb1, orb2, orb3, orb4)
        if (!cacheKey.isNullOrBlank()) {
            fluidCache[cacheKey] = palette
        }
        return palette
    }

    private fun sampleRegionColor(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Int {
        val rw = (right - left).coerceAtLeast(1)
        val rh = (bottom - top).coerceAtLeast(1)
        val stepX = max(1, rw / 12)
        val stepY = max(1, rh / 12)
        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var wSum = 0L
        val hsv = FloatArray(3)

        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val pixel = bitmap.getPixel(x, y)
                val r = Color.red(pixel)
                val g = Color.green(pixel)
                val b = Color.blue(pixel)
                Color.RGBToHSV(r, g, b, hsv)
                val satWeight = (1 + (hsv[1] * 4f).toInt()).toLong()
                rSum += r * satWeight
                gSum += g * satWeight
                bSum += b * satWeight
                wSum += satWeight
                x += stepX
            }
            y += stepY
        }
        if (wSum <= 0L) {
            return DEFAULT_BG
        }
        return Color.rgb((rSum / wSum).toInt(), (gSum / wSum).toInt(), (bSum / wSum).toInt())
    }

    private fun tuneFluidColor(argb: Int, minVal: Float, maxVal: Float, satBoost: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(argb, hsv)
        hsv[1] = (hsv[1] * satBoost).coerceIn(0.22f, 0.72f)
        hsv[2] = hsv[2].coerceIn(minVal, maxVal)
        return Color.HSVToColor(hsv)
    }

    fun resolve(track: MusicTrack?, artBitmap: Bitmap?): MusicThemeColors {
        val manual = track?.bgColorArgb
        val extracted = extractBaseColors(track?.artPath ?: track?.thumbPath, artBitmap)
        val bg = manual ?: extracted.first
        val accent = if (manual != null) deriveAccentFromBg(manual) else extracted.second
        return buildTheme(bg, accent)
    }

    fun buildTheme(backgroundArgb: Int, accentArgb: Int): MusicThemeColors {
        val isLight = relativeLuminance(backgroundArgb) >= LIGHT_LUMA_THRESHOLD
        val fg = if (isLight) 0xFF17151C.toInt() else Color.WHITE
        val muted = if (isLight) 0xB317151C.toInt() else 0xB8FFFFFF.toInt()
        return MusicThemeColors(
            backgroundArgb = backgroundArgb,
            accentArgb = accentArgb,
            foregroundArgb = fg,
            mutedForegroundArgb = muted
        )
    }

    private fun extractBaseColors(cacheKey: String?, bitmap: Bitmap?): Pair<Int, Int> {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return DEFAULT_BG to DEFAULT_ACCENT
        }
        if (!cacheKey.isNullOrBlank()) {
            cache[cacheKey]?.let { return it }
        }

        val hueWeights = FloatArray(HUE_BUCKETS)
        val hueSatSum = FloatArray(HUE_BUCKETS)
        val hueValSum = FloatArray(HUE_BUCKETS)
        val hsv = FloatArray(3)

        val stepX = max(1, bitmap.width / SAMPLE_GRID)
        val stepY = max(1, bitmap.height / SAMPLE_GRID)
        val borderMarginX = bitmap.width * 0.14f
        val borderMarginY = bitmap.height * 0.14f

        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var totalSamples = 0

        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                val alpha = Color.alpha(pixel)
                if (alpha >= 200) {
                    val r = Color.red(pixel)
                    val g = Color.green(pixel)
                    val b = Color.blue(pixel)
                    rSum += r
                    gSum += g
                    bSum += b
                    totalSamples++

                    Color.RGBToHSV(r, g, b, hsv)
                    val sat = hsv[1]
                    val value = hsv[2]
                    if (sat >= 0.18f && value >= 0.12f) {
                        val isBorder = x < borderMarginX || x > bitmap.width - borderMarginX ||
                            y < borderMarginY || y > bitmap.height - borderMarginY
                        val weight = (sat * sat) * (0.4f + value) * if (isBorder) 2.2f else 1.0f
                        val bucket = ((hsv[0] / 360f) * HUE_BUCKETS).toInt().coerceIn(0, HUE_BUCKETS - 1)
                        hueWeights[bucket] += weight
                        hueSatSum[bucket] += sat * weight
                        hueValSum[bucket] += value * weight
                    }
                }
                x += stepX
            }
            y += stepY
        }

        val bestBucket = hueWeights.indices.maxByOrNull { hueWeights[it] } ?: -1
        val result = if (bestBucket >= 0 && hueWeights[bestBucket] > 0.5f) {
            val w = hueWeights[bestBucket]
            val hue = (bestBucket + 0.5f) * (360f / HUE_BUCKETS)
            val avgSat = (hueSatSum[bestBucket] / w).coerceIn(0.30f, 0.92f)
            val avgVal = (hueValSum[bestBucket] / w).coerceIn(0.20f, 0.95f)

            // 鮮やかなジャケットほど深く落ち着いた単色背景に落とし込む
            val bgSat = (avgSat * 0.92f).coerceIn(0.32f, 0.85f)
            val bgVal = (avgVal * 0.42f).coerceIn(MIN_BG_VALUE, min(MAX_BG_VALUE, TARGET_BG_VALUE + 0.06f))
            val bgColor = Color.HSVToColor(floatArrayOf(hue, bgSat, bgVal))

            val accentSat = (avgSat * 0.88f).coerceIn(0.45f, 0.95f)
            val accentVal = max(0.78f, avgVal)
            val accentColor = Color.HSVToColor(floatArrayOf(hue, accentSat, accentVal))
            bgColor to accentColor
        } else if (totalSamples > 0) {
            val avgR = (rSum / totalSamples).toInt()
            val avgG = (gSum / totalSamples).toInt()
            val avgB = (bSum / totalSamples).toInt()
            Color.RGBToHSV(avgR, avgG, avgB, hsv)
            val bgColor = Color.HSVToColor(floatArrayOf(hsv[0], hsv[1].coerceAtMost(0.45f), 0.24f))
            bgColor to DEFAULT_ACCENT
        } else {
            DEFAULT_BG to DEFAULT_ACCENT
        }

        if (!cacheKey.isNullOrBlank()) {
            cache[cacheKey] = result
        }
        return result
    }

    private fun deriveAccentFromBg(bgArgb: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(bgArgb, hsv)
        val isLight = relativeLuminance(bgArgb) >= LIGHT_LUMA_THRESHOLD
        val accentSat = if (hsv[1] < 0.15f) 0.45f else (hsv[1] * 0.9f).coerceIn(0.45f, 0.92f)
        val accentVal = if (isLight) 0.45f else 0.88f
        return Color.HSVToColor(floatArrayOf(hsv[0], accentSat, accentVal))
    }

    private fun relativeLuminance(argb: Int): Float {
        val r = Color.red(argb) / 255f
        val g = Color.green(argb) / 255f
        val b = Color.blue(argb) / 255f
        return 0.299f * r + 0.587f * g + 0.114f * b
    }
}
