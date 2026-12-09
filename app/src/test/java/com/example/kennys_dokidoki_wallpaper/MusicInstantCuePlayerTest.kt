package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicInstantCuePlayerTest {

    @Test
    fun decodedHeadPcm_computesExactFrameAndShortOffsets() {
        val pcm = DecodedHeadPcm(
            sampleRate = 44_100,
            channelCount = 2,
            pcmShorts = ShortArray(44_100 * 2 * 2)
        )
        assertEquals(88_200, pcm.totalFrames)
        assertEquals(2_000L, pcm.durationMs)
        assertEquals(0, pcm.frameOffsetForMs(0L))
        assertEquals(44_100, pcm.frameOffsetForMs(1_000L))
        assertEquals(88_200, pcm.shortOffsetForMs(1_000L))
        assertEquals(441, pcm.frameOffsetForMs(10L))
        assertEquals(882, pcm.shortOffsetForMs(10L))

        assertTrue(pcm.canPlayFrom(0L))
        assertTrue(pcm.canPlayFrom(1_500L))
        assertFalse(pcm.canPlayFrom(1_900L))
        assertFalse(pcm.canPlayFrom(-10L))
    }

    @Test
    fun decodedHeadPcm_clampsOutOfRangeTimestampsSafely() {
        val pcm = DecodedHeadPcm(
            sampleRate = 48_000,
            channelCount = 1,
            pcmShorts = ShortArray(48_000)
        )
        assertEquals(1_000L, pcm.durationMs)
        assertEquals(0, pcm.shortOffsetForMs(-500L))
        assertEquals(48_000, pcm.shortOffsetForMs(5_000L))
        assertFalse(pcm.canPlayFrom(1_000L))
    }
}
