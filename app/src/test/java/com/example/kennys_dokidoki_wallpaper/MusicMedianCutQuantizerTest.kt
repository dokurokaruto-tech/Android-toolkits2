package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicMedianCutQuantizerTest {

    @Test
    fun quantizesDominantColorRegionsByPopulation() {
        val pixels = IntArray(100) { idx ->
            when {
                idx < 60 -> 0xFFDC6E7E.toInt()
                idx < 85 -> 0xFF5A98A8.toInt()
                else -> 0xFFF0E68C.toInt()
            }
        }
        val swatches = MusicMedianCutQuantizer.quantize(pixels, maxColors = 4)
        assertTrue(swatches.isNotEmpty())
        assertEquals(60, swatches.first().population)
        assertEquals(0xDC, swatches.first().r)
    }

    @Test
    fun returnsEmptyListForEmptyInput() {
        assertTrue(MusicMedianCutQuantizer.quantize(IntArray(0)).isEmpty())
    }
}
