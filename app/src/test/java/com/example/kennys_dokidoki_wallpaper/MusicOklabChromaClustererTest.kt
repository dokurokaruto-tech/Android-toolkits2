package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicOklabChromaClustererTest {

    @Test
    fun separatesTwoDistinctChromaticColorsIgnoringWhiteBackground() {
        val pixels = IntArray(120) { idx ->
            when {
                idx < 50 -> 0xFFF5F3F0.toInt() // near-white background
                idx < 85 -> 0xFFC85A70.toInt() // rose pink (~348 deg)
                else -> 0xFF45489E.toInt()     // indigo blue (~238 deg)
            }
        }
        val clusters = MusicOklabChromaClusterer.cluster(pixels, k = 2)
        assertEquals(2, clusters.size)
        val hues = clusters.map { MusicOklabChromaClusterer.oklabToHueDeg(it.a, it.b) }
        assertTrue(hues.any { it > 320f || it < 15f })
        assertTrue(hues.any { it in 210f..270f })
    }

    @Test
    fun returnsEmptyForAchromaticGrayImage() {
        val grays = IntArray(40) { 0xFF808080.toInt() }
        assertTrue(MusicOklabChromaClusterer.cluster(grays, k = 4).isEmpty())
    }
}
