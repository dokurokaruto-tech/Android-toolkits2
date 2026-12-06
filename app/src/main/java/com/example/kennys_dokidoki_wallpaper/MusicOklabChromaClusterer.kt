package com.example.kennys_dokidoki_wallpaper

import kotlin.math.cbrt
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * OKLab 色度平面 (a, b) 上で重み付き K-Means クラスタリングを行い、
 * 明度差（白・肌色・影）に惑わされないジャケットの支配色クラスタを抽出する。
 *
 *   [RGB IntArray] ──▶ OKLab (L, a, b) ──▶ Chroma-weighted K-Means (k=4) on (a, b) ──▶ [OklabChromaCluster]
 */
internal data class OklabChromaCluster(
    val a: Float,
    val b: Float,
    val chroma: Float,
    val avgLightness: Float,
    val weightFraction: Float
)

internal object MusicOklabChromaClusterer {

    private const val CHANNEL_MASK = 0xFF
    private const val SHIFT_RED = 16
    private const val SHIFT_GREEN = 8
    private const val DEFAULT_K = 4
    private const val KMEANS_ITERATIONS = 15
    private const val MIN_CHROMA = 0.03f
    private const val FALLBACK_MIN_CHROMA = 0.01f
    private const val MIN_LIGHTNESS = 0.18f
    private const val MAX_LIGHTNESS = 0.94f
    private const val MIN_FILTERED_PIXELS = 20

    fun cluster(rgbPixels: IntArray, k: Int = DEFAULT_K): List<OklabChromaCluster> {
        if (rgbPixels.isEmpty() || k <= 0) {
            return emptyList()
        }

        val n = rgbPixels.size
        val allL = FloatArray(n)
        val allA = FloatArray(n)
        val allB = FloatArray(n)
        val allC = FloatArray(n)
        var filteredCount = 0

        for (i in 0 until n) {
            val p = rgbPixels[i]
            val r = srgbToLinear(((p ushr SHIFT_RED) and CHANNEL_MASK) / 255f)
            val g = srgbToLinear(((p ushr SHIFT_GREEN) and CHANNEL_MASK) / 255f)
            val b = srgbToLinear((p and CHANNEL_MASK) / 255f)

            val l = cbrt((0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)).toFloat()
            val m = cbrt((0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)).toFloat()
            val s = cbrt((0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)).toFloat()

            val lv = 0.2104542553f * l + 0.7936177850f * m - 0.0040720468f * s
            val av = 1.9779984951f * l - 2.4285922050f * m + 0.4505937099f * s
            val bv = 0.0259040371f * l + 0.7827717662f * m - 0.8086757660f * s
            val cv = hypot(av, bv)

            allL[i] = lv
            allA[i] = av
            allB[i] = bv
            allC[i] = cv
            if (cv >= MIN_CHROMA && lv >= MIN_LIGHTNESS && lv <= MAX_LIGHTNESS) {
                filteredCount++
            }
        }

        val useStrict = filteredCount >= MIN_FILTERED_PIXELS
        val count = if (useStrict) {
            filteredCount
        } else {
            var relaxed = 0
            for (i in 0 until n) {
                if (allC[i] >= FALLBACK_MIN_CHROMA) {
                    relaxed++
                }
            }
            relaxed
        }
        if (count == 0) {
            return emptyList()
        }

        val ptsA = FloatArray(count)
        val ptsB = FloatArray(count)
        val ptsL = FloatArray(count)
        val ptsW = FloatArray(count)
        var idx = 0
        for (i in 0 until n) {
            val keep = if (useStrict) {
                allC[i] >= MIN_CHROMA && allL[i] >= MIN_LIGHTNESS && allL[i] <= MAX_LIGHTNESS
            } else {
                allC[i] >= FALLBACK_MIN_CHROMA
            }
            if (!keep) {
                continue
            }
            ptsA[idx] = allA[i]
            ptsB[idx] = allB[i]
            ptsL[idx] = allL[i]
            ptsW[idx] = sqrt(allC[i])
            idx++
        }

        val actualK = if (count < k) count else k
        return runWeightedKMeans(ptsA, ptsB, ptsL, ptsW, actualK)
    }

    /** 決定論的 furthest-point 初期化 + 重み付き K-Means で (a, b) クラスタを求める */
    private fun runWeightedKMeans(
        ptsA: FloatArray,
        ptsB: FloatArray,
        ptsL: FloatArray,
        ptsW: FloatArray,
        k: Int
    ): List<OklabChromaCluster> {
        val count = ptsA.size
        val centerA = FloatArray(k)
        val centerB = FloatArray(k)

        // 初期中心 0: 最大重みの点
        var maxWIdx = 0
        for (i in 1 until count) {
            if (ptsW[i] > ptsW[maxWIdx]) {
                maxWIdx = i
            }
        }
        centerA[0] = ptsA[maxWIdx]
        centerB[0] = ptsB[maxWIdx]

        // 残りの初期中心: 既存中心群からの最短二乗距離 × 重みが最大の点
        val minDistSq = FloatArray(count) { Float.MAX_VALUE }
        for (c in 1 until k) {
            val prevA = centerA[c - 1]
            val prevB = centerB[c - 1]
            var bestIdx = 0
            var bestScore = -1f
            for (i in 0 until count) {
                val da = ptsA[i] - prevA
                val db = ptsB[i] - prevB
                val d2 = da * da + db * db
                if (d2 < minDistSq[i]) {
                    minDistSq[i] = d2
                }
                val score = minDistSq[i] * ptsW[i]
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            centerA[c] = ptsA[bestIdx]
            centerB[c] = ptsB[bestIdx]
        }

        val labels = IntArray(count)
        val sumA = FloatArray(k)
        val sumB = FloatArray(k)
        val sumW = FloatArray(k)

        for (iter in 0 until KMEANS_ITERATIONS) {
            sumA.fill(0f)
            sumB.fill(0f)
            sumW.fill(0f)
            for (i in 0 until count) {
                val pa = ptsA[i]
                val pb = ptsB[i]
                var bestC = 0
                var bestD = Float.MAX_VALUE
                for (c in 0 until k) {
                    val da = pa - centerA[c]
                    val db = pb - centerB[c]
                    val d2 = da * da + db * db
                    if (d2 < bestD) {
                        bestD = d2
                        bestC = c
                    }
                }
                labels[i] = bestC
                val w = ptsW[i]
                sumA[bestC] += pa * w
                sumB[bestC] += pb * w
                sumW[bestC] += w
            }
            for (c in 0 until k) {
                if (sumW[c] > 1e-6f) {
                    centerA[c] = sumA[c] / sumW[c]
                    centerB[c] = sumB[c] / sumW[c]
                }
            }
        }

        val sumL = FloatArray(k)
        val cntL = IntArray(k)
        var totalW = 0f
        for (c in 0 until k) {
            totalW += sumW[c]
        }
        if (totalW <= 1e-6f) {
            return emptyList()
        }
        for (i in 0 until count) {
            val c = labels[i]
            sumL[c] += ptsL[i]
            cntL[c]++
        }

        val result = ArrayList<OklabChromaCluster>(k)
        for (c in 0 until k) {
            if (cntL[c] == 0) {
                continue
            }
            val ca = centerA[c]
            val cb = centerB[c]
            result.add(
                OklabChromaCluster(
                    a = ca,
                    b = cb,
                    chroma = hypot(ca, cb),
                    avgLightness = sumL[c] / cntL[c].toFloat(),
                    weightFraction = sumW[c] / totalW
                )
            )
        }
        return result
    }

    /** OKLab (L=0.60, a, b) を sRGB へ逆変換し、標準 HSV 色相角 (0..360°) を返す */
    fun oklabToHueDeg(aVal: Float, bVal: Float): Float {
        val lVal = 0.60f
        val lCube = lVal + 0.3963377774f * aVal + 0.2158037573f * bVal
        val mCube = lVal - 0.1055613458f * aVal - 0.0638541728f * bVal
        val sCube = lVal - 0.0894841775f * aVal - 1.2914855480f * bVal

        val l = lCube * lCube * lCube
        val m = mCube * mCube * mCube
        val s = sCube * sCube * sCube

        val r = linearToSrgb(+4.0767416621f * l - 3.3077115913f * m + 0.2309699292f * s)
        val g = linearToSrgb(-1.2684380046f * l + 2.6097574011f * m - 0.3413193965f * s)
        val b = linearToSrgb(-0.0041960863f * l - 0.7034186147f * m + 1.7076147010f * s)

        val cMax = maxOf(r, g, b)
        val cMin = minOf(r, g, b)
        val delta = cMax - cMin
        if (delta <= 1e-6f) {
            return 0f
        }
        val rawHue = when (cMax) {
            r -> ((g - b) / delta) % 6f
            g -> (b - r) / delta + 2f
            else -> (r - g) / delta + 4f
        } * 60f
        return (rawHue + 360f) % 360f
    }

    private fun srgbToLinear(c: Float): Float {
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    private fun linearToSrgb(c: Float): Float {
        val v = c.coerceIn(0f, 1f)
        return if (v <= 0.0031308f) v * 12.92f else 1.055f * v.pow(1f / 2.4f) - 0.055f
    }
}
