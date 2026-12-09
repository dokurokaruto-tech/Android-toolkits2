package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicWaveformTimelineTest {

    @Test
    fun viewport_xToMsAndMsToXAreSymmetric() {
        val window = MusicWaveformViewport.Window(startMs = 20_000L, endMs = 60_000L)
        val width = 400f

        assertEquals(20_000L, MusicWaveformViewport.xToMs(0f, width, window))
        assertEquals(40_000L, MusicWaveformViewport.xToMs(200f, width, window))
        assertEquals(60_000L, MusicWaveformViewport.xToMs(400f, width, window))

        assertEquals(0f, MusicWaveformViewport.msToX(20_000L, width, window), 0.01f)
        assertEquals(200f, MusicWaveformViewport.msToX(40_000L, width, window), 0.01f)
        assertEquals(400f, MusicWaveformViewport.msToX(60_000L, width, window), 0.01f)
    }

    @Test
    fun viewport_zoomAroundFocalKeepsAnchorPointFixedAndClampsToMinWindow() {
        val dur = 180_000L
        val full = MusicWaveformViewport.Window(0L, dur)

        // 2x zoom anchored at 25% (45_000ms) -> span becomes 90_000ms, 45_000ms stays at 25%
        val z2 = MusicWaveformViewport.zoomAroundFocal(full, dur, scaleFactor = 2f, focalRatio = 0.25f)
        assertEquals(90_000L, z2.spanMs)
        assertEquals(22_500L, z2.startMs)
        assertEquals(112_500L, z2.endMs)

        // Extreme zoom clamps to max zoom / min window
        val zMax = MusicWaveformViewport.zoomAroundFocal(z2, dur, scaleFactor = 1_000f, focalRatio = 0.5f)
        assertTrue(zMax.spanMs >= MusicWaveformViewport.MIN_WINDOW_MS)
        assertTrue(zMax.startMs >= 0L && zMax.endMs <= dur)
    }

    @Test
    fun viewport_panByPixelsClampsWithinTrackBounds() {
        val dur = 100_000L
        val win = MusicWaveformViewport.Window(20_000L, 40_000L)

        // Dragging right (positive deltaX) moves viewport earlier in time
        val earlier = MusicWaveformViewport.panByPixels(win, dur, deltaXPx = 200f, widthPx = 400f)
        assertEquals(10_000L, earlier.startMs)
        assertEquals(30_000L, earlier.endMs)

        // Dragging far left clamps at track end
        val clampedEnd = MusicWaveformViewport.panByPixels(win, dur, deltaXPx = -5_000f, widthPx = 400f)
        assertEquals(80_000L, clampedEnd.startMs)
        assertEquals(100_000L, clampedEnd.endMs)
    }

    @Test
    fun extractor_computePeakBinsNormalizesAmplitudes() {
        val samples = ShortArray(8)
        samples[0] = 0
        samples[1] = 4096
        samples[2] = 0
        samples[3] = 16384
        samples[4] = -8192
        samples[5] = 0
        samples[6] = 0
        samples[7] = 0

        val peaks = MusicWaveformExtractor.computePeakBins(samples, samples.size, binCount = 4)
        assertEquals(4, peaks.size)
        assertEquals(0.25f, peaks[0], 0.01f)
        assertEquals(1.0f, peaks[1], 0.01f)
        assertEquals(0.5f, peaks[2], 0.01f)
        assertEquals(0.0f, peaks[3], 0.01f)
    }
}
