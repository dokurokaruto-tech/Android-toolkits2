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
    val orbArgb: Int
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

    private const val FLUID_GRID = 32
    private const val FLUID_HUE_BUCKETS = 36
    private const val MIN_DISTINCT_HUE_DEG = 30f
    private const val RELAXED_DISTINCT_HUE_DEG = 20f
    private const val MIN_SECONDARY_RATIO = 0.08f
    private const val LOW_CONTRAST_HUE_DEG = 28f
    private const val SIGNIFICANT_NEUTRAL_RATIO = 0.18f
    private const val MONO_HUE_SHIFT_DEG = 16f

    private enum class FluidRole {
        BASE,
        ORB
    }

    /**
     * QQ音楽風の2色流体グラデーション用に、ジャケット内で主に使われている
     * できるだけ色相の離れた2色（ベース色＋周回オーブ色）を抽出する。
     */
    fun extractFluidPalette(cacheKey: String?, bitmap: Bitmap?): MusicFluidPalette {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return MusicFluidPalette(
                baseArgb = 0xFF5A2E44.toInt(),
                orbArgb = 0xFF2E5C68.toInt()
            )
        }
        if (!cacheKey.isNullOrBlank()) {
            fluidCache[cacheKey]?.let { return it }
        }

        val weights = FloatArray(FLUID_HUE_BUCKETS)
        val satSum = FloatArray(FLUID_HUE_BUCKETS)
        val valSum = FloatArray(FLUID_HUE_BUCKETS)
        val hsv = FloatArray(3)
        val stepX = max(1, bitmap.width / FLUID_GRID)
        val stepY = max(1, bitmap.height / FLUID_GRID)
        var chromaticPixels = 0
        var neutralPixels = 0

        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.alpha(pixel) >= 200) {
                    Color.RGBToHSV(Color.red(pixel), Color.green(pixel), Color.blue(pixel), hsv)
                    val sat = hsv[1]
                    val value = hsv[2]
                    if (sat >= 0.16f && value >= 0.12f) {
                        chromaticPixels++
                        val bucket = ((hsv[0] / 360f) * FLUID_HUE_BUCKETS)
                            .toInt()
                            .coerceIn(0, FLUID_HUE_BUCKETS - 1)
                        val w = (sat * sat) * (0.35f + 0.65f * value)
                        weights[bucket] += w
                        satSum[bucket] += sat * w
                        valSum[bucket] += value * w
                    } else {
                        neutralPixels++
                    }
                }
                x += stepX
            }
            y += stepY
        }

        // 隣接バケットを軽く平滑化して支配色のピークを安定させる
        val smoothed = FloatArray(FLUID_HUE_BUCKETS) { i ->
            val prev = (i - 1 + FLUID_HUE_BUCKETS) % FLUID_HUE_BUCKETS
            val next = (i + 1) % FLUID_HUE_BUCKETS
            weights[prev] * 0.2f + weights[i] * 0.6f + weights[next] * 0.2f
        }

        val primaryIdx = smoothed.indices.maxByOrNull { smoothed[it] } ?: -1
        val palette = if (primaryIdx < 0 || smoothed[primaryIdx] <= 0.1f) {
            // 無彩色ジャケット向けフォールバック（明暗差のある2色）
            MusicFluidPalette(
                baseArgb = 0xFF262832.toInt(),
                orbArgb = 0xFF525668.toInt()
            )
        } else {
            val secondaryIdx = pickDistinctSecondaryBucket(
                primaryIdx = primaryIdx,
                smoothed = smoothed,
                minDeg = MIN_DISTINCT_HUE_DEG
            ) ?: pickDistinctSecondaryBucket(
                primaryIdx = primaryIdx,
                smoothed = smoothed,
                minDeg = RELAXED_DISTINCT_HUE_DEG
            )

            if (secondaryIdx != null) {
                val primaryColor = bucketToFluidColor(primaryIdx, weights, satSum, valSum, FluidRole.BASE)
                val rawOrb = bucketToFluidColor(secondaryIdx, weights, satSum, valSum, FluidRole.ORB)
                val orbColor = ensureDistinctOrbContrast(
                    primaryColor,
                    rawOrb,
                    hueBucketDistanceDeg(primaryIdx, secondaryIdx)
                )
                MusicFluidPalette(baseArgb = primaryColor, orbArgb = orbColor)
            } else {
                // 単色＋白/黒などのジャケットでは架空の色相を作らず、同系色の低彩度ダーク↔濃色トーンで表現する
                val totalPixels = (chromaticPixels + neutralPixels).coerceAtLeast(1)
                val neutralRatio = neutralPixels.toFloat() / totalPixels.toFloat()
                buildMonochromeFluidPalette(primaryIdx, weights, satSum, valSum, neutralRatio)
            }
        }

        if (!cacheKey.isNullOrBlank()) {
            fluidCache[cacheKey] = palette
        }
        return palette
    }

    private fun pickDistinctSecondaryBucket(
        primaryIdx: Int,
        smoothed: FloatArray,
        minDeg: Float
    ): Int? {
        val primaryWeight = smoothed[primaryIdx]
        val minWeight = primaryWeight * MIN_SECONDARY_RATIO
        var bestIdx = -1
        var bestScore = 0f

        for (i in smoothed.indices) {
            val w = smoothed[i]
            if (w < minWeight) {
                continue
            }
            val distDeg = hueBucketDistanceDeg(primaryIdx, i)
            if (distDeg < minDeg) {
                continue
            }
            // 面積の大きさを重視しつつ適度な色相差のある第2の支配色を選ぶ（QQ音楽実測準拠）
            val distNorm = distDeg / 180f
            val score = kotlin.math.sqrt(w.toDouble()).toFloat() * (0.45f + 0.55f * distNorm)
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return bestIdx.takeIf { it >= 0 }
    }

    private fun hueBucketDistanceDeg(a: Int, b: Int): Float {
        val diff = kotlin.math.abs(a - b)
        val wrapped = min(diff, FLUID_HUE_BUCKETS - diff)
        return wrapped * (360f / FLUID_HUE_BUCKETS)
    }

    private fun bucketToFluidColor(
        idx: Int,
        weights: FloatArray,
        satSum: FloatArray,
        valSum: FloatArray,
        role: FluidRole
    ): Int {
        val prev = (idx - 1 + FLUID_HUE_BUCKETS) % FLUID_HUE_BUCKETS
        val next = (idx + 1) % FLUID_HUE_BUCKETS
        val wTotal = weights[prev] + weights[idx] + weights[next]
        val avgSat = if (wTotal > 0f) (satSum[prev] + satSum[idx] + satSum[next]) / wTotal else 0.5f
        val avgVal = if (wTotal > 0f) (valSum[prev] + valSum[idx] + valSum[next]) / wTotal else 0.5f

        val hue = (idx + 0.5f) * (360f / FLUID_HUE_BUCKETS)
        // QQ音楽実測準拠: 2色とも対等な落ち着いた明度 (V≈0.44..0.50) と上品な彩度 (S≈0.36..0.52) に揃える
        val tunedSat = if (role == FluidRole.BASE) {
            (avgSat * 0.85f).coerceIn(0.34f, 0.52f)
        } else {
            (avgSat * 0.88f).coerceIn(0.38f, 0.54f)
        }
        val tunedVal = if (role == FluidRole.BASE) {
            (0.43f + avgVal * 0.06f).coerceIn(0.43f, 0.49f)
        } else {
            (0.44f + avgVal * 0.06f).coerceIn(0.44f, 0.50f)
        }
        return Color.HSVToColor(floatArrayOf(hue, tunedSat, tunedVal))
    }

    /** 単色＋白/黒系ジャケット向け: 同系色の落ち着いた2トーン（わずかな色相＋明度差）で自然にうねらせる */
    private fun buildMonochromeFluidPalette(
        primaryIdx: Int,
        weights: FloatArray,
        satSum: FloatArray,
        valSum: FloatArray,
        neutralRatio: Float
    ): MusicFluidPalette {
        val prev = (primaryIdx - 1 + FLUID_HUE_BUCKETS) % FLUID_HUE_BUCKETS
        val next = (primaryIdx + 1) % FLUID_HUE_BUCKETS
        val wTotal = weights[prev] + weights[primaryIdx] + weights[next]
        val avgSat = if (wTotal > 0f) (satSum[prev] + satSum[primaryIdx] + satSum[next]) / wTotal else 0.5f
        val hue = (primaryIdx + 0.5f) * (360f / FLUID_HUE_BUCKETS)
        val shiftedHue = (hue + MONO_HUE_SHIFT_DEG) % 360f

        val baseSat = if (neutralRatio >= SIGNIFICANT_NEUTRAL_RATIO) {
            (avgSat * 0.48f).coerceIn(0.24f, 0.38f)
        } else {
            (avgSat * 0.68f).coerceIn(0.32f, 0.46f)
        }
        val baseColor = Color.HSVToColor(floatArrayOf(hue, baseSat, 0.41f))
        val orbSat = (avgSat * 0.86f).coerceIn(0.42f, 0.54f)
        val orbColor = Color.HSVToColor(floatArrayOf(shiftedHue, orbSat, 0.49f))
        return MusicFluidPalette(baseArgb = baseColor, orbArgb = orbColor)
    }

    /** 2色の色相が非常に近い場合、わずかな明度差を加えて動きを視認しやすくする */
    private fun ensureDistinctOrbContrast(baseArgb: Int, orbArgb: Int, hueDistDeg: Float): Int {
        if (hueDistDeg >= LOW_CONTRAST_HUE_DEG) {
            return orbArgb
        }
        val baseHsv = FloatArray(3)
        val orbHsv = FloatArray(3)
        Color.colorToHSV(baseArgb, baseHsv)
        Color.colorToHSV(orbArgb, orbHsv)
        orbHsv[2] = max(orbHsv[2], baseHsv[2] + 0.06f).coerceIn(0.46f, 0.52f)
        orbHsv[1] = (orbHsv[1] * 1.06f).coerceIn(0.40f, 0.56f)
        return Color.HSVToColor(orbHsv)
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
