package com.example.kennys_dokidoki_wallpaper

import java.util.PriorityQueue
import kotlin.math.max
import kotlin.math.min

/**
 * RGB ピクセル配列から Median Cut 法で代表色スウォッチを抽出する量子化器。
 *
 *   [RGB IntArray] ──▶ 最大レンジ軸で再帰分割 (VBox) ──▶ [ColorSwatch (平均RGB, ピクセル数)]
 */
internal data class ColorSwatch(
    val r: Int,
    val g: Int,
    val b: Int,
    val population: Int
)

internal object MusicMedianCutQuantizer {

    private const val DEFAULT_MAX_COLORS = 16
    private const val CHANNEL_MASK = 0xFF
    private const val SHIFT_RED = 16
    private const val SHIFT_GREEN = 8

    private enum class Channel {
        RED,
        GREEN,
        BLUE
    }

    private class ColorBox(
        val pixels: IntArray,
        val start: Int,
        val end: Int
    ) : Comparable<ColorBox> {
        var minR = 255
        var maxR = 0
        var minG = 255
        var maxG = 0
        var minB = 255
        var maxB = 0

        val count: Int get() = end - start

        init {
            fitBounds()
        }

        private fun fitBounds() {
            var loR = 255
            var hiR = 0
            var loG = 255
            var hiG = 0
            var loB = 255
            var hiB = 0
            for (i in start until end) {
                val p = pixels[i]
                val r = (p ushr SHIFT_RED) and CHANNEL_MASK
                val g = (p ushr SHIFT_GREEN) and CHANNEL_MASK
                val b = p and CHANNEL_MASK
                if (r < loR) { loR = r }
                if (r > hiR) { hiR = r }
                if (g < loG) { loG = g }
                if (g > hiG) { hiG = g }
                if (b < loB) { loB = b }
                if (b > hiB) { hiB = b }
            }
            minR = loR
            maxR = hiR
            minG = loG
            maxG = hiG
            minB = loB
            maxB = hiB
        }

        fun canSplit(): Boolean = count > 1 && longestRange() > 0

        private fun longestRange(): Int {
            return max(maxR - minR, max(maxG - minG, maxB - minB))
        }

        private fun longestChannel(): Channel {
            val rLen = maxR - minR
            val gLen = maxG - minG
            val bLen = maxB - minB
            if (rLen >= gLen && rLen >= bLen) {
                return Channel.RED
            }
            if (gLen >= rLen && gLen >= bLen) {
                return Channel.GREEN
            }
            return Channel.BLUE
        }

        fun split(): Pair<ColorBox, ColorBox> {
            val channel = longestChannel()
            sortRangeByChannel(pixels, start, end, channel)
            val mid = (start + end) ushr 1
            return ColorBox(pixels, start, mid) to ColorBox(pixels, mid, end)
        }

        fun toSwatch(): ColorSwatch {
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            for (i in start until end) {
                val p = pixels[i]
                sumR += (p ushr SHIFT_RED) and CHANNEL_MASK
                sumG += (p ushr SHIFT_GREEN) and CHANNEL_MASK
                sumB += p and CHANNEL_MASK
            }
            val n = max(1, count)
            return ColorSwatch(
                r = (sumR / n).toInt().coerceIn(0, 255),
                g = (sumG / n).toInt().coerceIn(0, 255),
                b = (sumB / n).toInt().coerceIn(0, 255),
                population = count
            )
        }

        private fun priorityScore(): Long {
            return longestRange().toLong() * count.toLong()
        }

        override fun compareTo(other: ColorBox): Int {
            return other.priorityScore().compareTo(this.priorityScore())
        }
    }

    fun quantize(rgbPixels: IntArray, maxColors: Int = DEFAULT_MAX_COLORS): List<ColorSwatch> {
        if (rgbPixels.isEmpty() || maxColors <= 0) {
            return emptyList()
        }
        val work = rgbPixels.copyOf()
        val queue = PriorityQueue<ColorBox>(maxColors)
        queue.offer(ColorBox(work, 0, work.size))

        while (queue.size < maxColors) {
            val box = queue.poll() ?: break
            if (!box.canSplit()) {
                queue.offer(box)
                break
            }
            val (left, right) = box.split()
            queue.offer(left)
            queue.offer(right)
        }

        return queue.map { it.toSwatch() }.sortedByDescending { it.population }
    }

    /** チャネル値 (0..255) のカウントソートで O(N + 256) の高速分割ソートを行う */
    private fun sortRangeByChannel(pixels: IntArray, start: Int, end: Int, channel: Channel) {
        val len = end - start
        val counts = IntArray(256)
        for (i in start until end) {
            counts[channelValue(pixels[i], channel)]++
        }
        var offset = 0
        for (v in 0 until 256) {
            val c = counts[v]
            counts[v] = offset
            offset += c
        }
        val sorted = IntArray(len)
        for (i in start until end) {
            val p = pixels[i]
            val key = channelValue(p, channel)
            sorted[counts[key]++] = p
        }
        sorted.copyInto(pixels, destinationOffset = start)
    }

    private fun channelValue(pixel: Int, channel: Channel): Int {
        return when (channel) {
            Channel.RED -> (pixel ushr SHIFT_RED) and CHANNEL_MASK
            Channel.GREEN -> (pixel ushr SHIFT_GREEN) and CHANNEL_MASK
            Channel.BLUE -> pixel and CHANNEL_MASK
        }
    }
}
