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

    private const val FLUID_GRID = 48
    private const val FLUID_QUANTIZE_COLORS = 16
    private const val MIN_SWATCH_FRACTION = 0.035f
    private const val MIN_HSL_LIGHTNESS = 0.14f
    private const val MAX_HSL_LIGHTNESS = 0.86f
    private const val MIN_HSL_SATURATION = 0.14f
    private const val MIN_HSV_SATURATION = 0.10f
    private const val IDEAL_HSL_LIGHTNESS = 0.56f
    private const val PRIMARY_HUE_GAP_DEG = 45f
    private const val RELAXED_HUE_GAP_DEG = 18f
    private const val MONO_HUE_SHIFT_DEG = 24f
    private const val QQ_TARGET_VALUE = 0.47f
    private const val QQ_MIN_SAT = 0.44f
    private const val QQ_MAX_SAT = 0.52f

    private data class SwatchCandidate(
        val score: Float,
        val hueDeg: Float,
        val satHsl: Float
    )

    /**
     * QQ音楽風の4極2色流体グラデーション用に、Median Cut 16色量子化と HSL スウォッチ評価から
     * ジャケットを代表する2色を抽出し、QQ音楽実測トーン (V≈0.45, S≈0.46..0.52) へ整える。
     */
    fun extractFluidPalette(cacheKey: String?, bitmap: Bitmap?): MusicFluidPalette {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return MusicFluidPalette(
                baseArgb = 0xFF6E385B.toInt(),
                orbArgb = 0xFF3E5A72.toInt()
            )
        }
        if (!cacheKey.isNullOrBlank()) {
            fluidCache[cacheKey]?.let { return it }
        }

        val sampled = sampleOpaquePixels(bitmap)
        val swatches = MusicMedianCutQuantizer.quantize(sampled, FLUID_QUANTIZE_COLORS)
        val totalPop = swatches.sumOf { it.population }.coerceAtLeast(1)
        val candidates = buildSwatchCandidates(swatches, totalPop)

        val palette = if (candidates.isEmpty()) {
            // 無彩色ジャケット向けフォールバック（落ち着いたダークグレー2色）
            MusicFluidPalette(
                baseArgb = 0xFF3E424D.toInt(),
                orbArgb = 0xFF5A6070.toInt()
            )
        } else {
            val primary = candidates[0]
            val secondary = pickSecondaryCandidate(primary, candidates)
            val colorA = toQqToneColor(primary.hueDeg, primary.satHsl)
            val colorB = if (secondary != null) {
                toQqToneColor(secondary.hueDeg, secondary.satHsl)
            } else {
                toQqToneColor((primary.hueDeg + MONO_HUE_SHIFT_DEG) % 360f, primary.satHsl)
            }
            MusicFluidPalette(baseArgb = colorA, orbArgb = colorB)
        }

        if (!cacheKey.isNullOrBlank()) {
            fluidCache[cacheKey] = palette
        }
        return palette
    }

    private fun sampleOpaquePixels(bitmap: Bitmap): IntArray {
        val stepX = max(1, bitmap.width / FLUID_GRID)
        val stepY = max(1, bitmap.height / FLUID_GRID)
        val cols = (bitmap.width + stepX - 1) / stepX
        val rows = (bitmap.height + stepY - 1) / stepY
        val out = IntArray(cols * rows)
        var count = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.alpha(pixel) >= 200) {
                    out[count++] = pixel
                }
                x += stepX
            }
            y += stepY
        }
        return if (count == out.size) out else out.copyOf(count)
    }

    private fun buildSwatchCandidates(
        swatches: List<ColorSwatch>,
        totalPop: Int
    ): List<SwatchCandidate> {
        val hsv = FloatArray(3)
        val out = ArrayList<SwatchCandidate>(swatches.size)
        for (sw in swatches) {
            val fraction = sw.population.toFloat() / totalPop.toFloat()
            if (fraction < MIN_SWATCH_FRACTION) {
                continue
            }
            Color.RGBToHSV(sw.r, sw.g, sw.b, hsv)
            val rNorm = sw.r / 255f
            val gNorm = sw.g / 255f
            val bNorm = sw.b / 255f
            val cMax = max(rNorm, max(gNorm, bNorm))
            val cMin = min(rNorm, min(gNorm, bNorm))
            val lHsl = (cMax + cMin) * 0.5f
            val delta = cMax - cMin
            val sHsl = if (delta <= 1e-5f) {
                0f
            } else {
                delta / (1f - kotlin.math.abs(2f * lHsl - 1f)).coerceAtLeast(1e-5f)
            }
            val sHsv = hsv[1]
            if (lHsl < MIN_HSL_LIGHTNESS ||
                lHsl > MAX_HSL_LIGHTNESS ||
                sHsl < MIN_HSL_SATURATION ||
                sHsv < MIN_HSV_SATURATION
            ) {
                continue
            }
            val lPref = max(0.20f, 1f - kotlin.math.abs(lHsl - IDEAL_HSL_LIGHTNESS) / 0.50f)
            val satFactor = 0.25f + 0.75f * min(1f, sHsl / 0.45f)
            val score = fraction * satFactor * lPref
            out.add(SwatchCandidate(score = score, hueDeg = hsv[0], satHsl = sHsl))
        }
        out.sortByDescending { it.score }
        return out
    }

    private fun pickSecondaryCandidate(
        primary: SwatchCandidate,
        candidates: List<SwatchCandidate>
    ): SwatchCandidate? {
        for (minGap in floatArrayOf(PRIMARY_HUE_GAP_DEG, RELAXED_HUE_GAP_DEG)) {
            var best: SwatchCandidate? = null
            var bestScore = 0f
            for (i in 1 until candidates.size) {
                val cand = candidates[i]
                val dist = hueDistanceDeg(primary.hueDeg, cand.hueDeg)
                if (dist < minGap) {
                    continue
                }
                val pairScore = cand.score * (0.35f + 0.65f * min(1f, dist / 110f))
                if (pairScore > bestScore) {
                    bestScore = pairScore
                    best = cand
                }
            }
            if (best != null) {
                return best
            }
        }
        return null
    }

    private fun hueDistanceDeg(h1: Float, h2: Float): Float {
        val diff = kotlin.math.abs(h1 - h2) % 360f
        return min(diff, 360f - diff)
    }

    private fun toQqToneColor(hueDeg: Float, satHsl: Float): Int {
        val sat = (QQ_MIN_SAT + min(satHsl, 0.55f) * 0.14f).coerceIn(QQ_MIN_SAT, QQ_MAX_SAT)
        return Color.HSVToColor(floatArrayOf(hueDeg, sat, QQ_TARGET_VALUE))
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
