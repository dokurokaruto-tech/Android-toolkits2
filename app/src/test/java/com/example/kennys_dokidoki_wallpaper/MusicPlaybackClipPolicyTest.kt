package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicPlaybackClipPolicyTest {

    @After
    fun tearDown() {
        MusicPlayerController.stop()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun sampleTrack(
        id: String = "t1",
        localPath: String = "/tmp/song.ogg",
        durationMs: Long = 180_000L,
        leadingSilenceMs: Long = 0L,
        loopEnabled: Boolean = false,
        loopStartMs: Long = 0L,
        loopEndMs: Long = 0L
    ): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = "drv_$id",
            title = "Test Song",
            artist = "Artist",
            album = "Album",
            durationMs = durationMs,
            localPath = localPath,
            artPath = null,
            driveFolderId = null,
            loopEnabled = loopEnabled,
            loopStartMs = loopStartMs,
            loopEndMs = loopEndMs,
            leadingSilenceMs = leadingSilenceMs
        )
    }

    @Test
    fun resolveSpec_usesCustomAbLoopClipOnlyInRepeatOneAndPreservesTenMsPrecision() {
        val track = sampleTrack(
            durationMs = 180_000L,
            leadingSilenceMs = 740L,
            loopEnabled = true,
            loopStartMs = 12_340L,
            loopEndMs = 45_670L
        )

        val loopSpec = MusicPlaybackClipPolicy.resolveSpec(track, PlaybackMode.REPEAT_ONE, 180_000L)
        assertEquals(PlaybackClipKind.CUSTOM_AB_LOOP, loopSpec.kind)
        assertEquals(12_340L, loopSpec.clipStartMs)
        assertEquals(45_670L, loopSpec.clipEndMs)
        assertEquals(12_340_000L, loopSpec.clipStartUs)
        assertEquals(45_670_000L, loopSpec.clipEndUs)
        assertEquals(PlayerLoopBehavior.REPEAT_ONE, loopSpec.loopBehavior)
        assertTrue(loopSpec.isClipped)

        // 0.01s (10ms) micro-adjustment produces distinct microsecond boundaries.
        val nudged = track.copy(loopStartMs = 12_350L, loopEndMs = 45_680L)
        val nudgedSpec = MusicPlaybackClipPolicy.resolveSpec(nudged, PlaybackMode.REPEAT_ONE, 180_000L)
        assertEquals(12_350_000L, nudgedSpec.clipStartUs)
        assertEquals(45_680_000L, nudgedSpec.clipEndUs)
        assertFalse(loopSpec == nudgedSpec)

        // REPEAT_ALL uses unclipped full source starting at exact leadingSilenceMs.
        val normalSpec = MusicPlaybackClipPolicy.resolveSpec(track, PlaybackMode.REPEAT_ALL, 180_000L)
        assertEquals(PlaybackClipKind.FULL, normalSpec.kind)
        assertEquals(0L, normalSpec.clipStartMs)
        assertEquals(null, normalSpec.clipEndMs)
        assertEquals(740L, normalSpec.initialSeekUiMs)
        assertEquals(PlayerLoopBehavior.NONE, normalSpec.loopBehavior)
        assertFalse(normalSpec.isClipped)
    }

    @Test
    fun resolveSpec_clipsLeadingSilenceInRepeatOneWhenNoCustomLoop() {
        val track = sampleTrack(
            durationMs = 180_000L,
            leadingSilenceMs = 1_230L,
            loopEnabled = false
        )

        val repeatSpec = MusicPlaybackClipPolicy.resolveSpec(track, PlaybackMode.REPEAT_ONE, 180_000L)
        assertEquals(PlaybackClipKind.LEADING_SILENCE_REPEAT, repeatSpec.kind)
        assertEquals(1_230L, repeatSpec.clipStartMs)
        assertEquals(1_230_000L, repeatSpec.clipStartUs)
        assertEquals(null, repeatSpec.clipEndMs)
        assertEquals(PlayerLoopBehavior.REPEAT_ONE, repeatSpec.loopBehavior)

        // 0.01s nudge to 1.24s updates clipStartUs cleanly.
        val nudgedSpec = MusicPlaybackClipPolicy.resolveSpec(
            track.copy(leadingSilenceMs = 1_240L),
            PlaybackMode.REPEAT_ONE,
            180_000L
        )
        assertEquals(1_240_000L, nudgedSpec.clipStartUs)
        assertFalse(repeatSpec == nudgedSpec)
    }

    @Test
    fun positionAndSeekMapping_alignsClippedLoopWithFullTrackSeekbar() {
        val track = sampleTrack(
            durationMs = 200_000L,
            loopEnabled = true,
            loopStartMs = 30_000L,
            loopEndMs = 90_000L
        )
        val spec = MusicPlaybackClipPolicy.resolveSpec(track, PlaybackMode.REPEAT_ONE, 200_000L)

        // ExoPlayer relative position 0ms -> UI 30,000ms; relative 15,250ms -> UI 45,250ms.
        assertEquals(30_000L, MusicPlaybackClipPolicy.toUiPositionMs(spec, 0L, 200_000L))
        assertEquals(45_250L, MusicPlaybackClipPolicy.toUiPositionMs(spec, 15_250L, 200_000L))
        assertEquals(90_000L, MusicPlaybackClipPolicy.toUiPositionMs(spec, 65_000L, 200_000L))

        // Manual seek inside loop -> exact relative offset.
        assertEquals(15_250L, MusicPlaybackClipPolicy.toPlayerSeekMs(spec, 45_250L, 200_000L))
        assertEquals(45_250L, MusicPlaybackClipPolicy.clampUiSeekMs(spec, 45_250L, 200_000L))

        // Manual seek before loopStart clamps to loopStart (relative 0).
        assertEquals(0L, MusicPlaybackClipPolicy.toPlayerSeekMs(spec, 5_000L, 200_000L))
        assertEquals(30_000L, MusicPlaybackClipPolicy.clampUiSeekMs(spec, 5_000L, 200_000L))

        // Manual seek beyond loopEnd clamps safely before loopEnd.
        val expectedMaxRel = (90_000L - MusicPlaybackClipPolicy.LOOP_END_SEEK_MARGIN_MS) - 30_000L
        assertEquals(expectedMaxRel, MusicPlaybackClipPolicy.toPlayerSeekMs(spec, 150_000L, 200_000L))
    }

    @Test
    fun resolveResumeUiMs_preservesPositionDuringMicroEditsAndModeSwitches() {
        val track = sampleTrack(
            durationMs = 180_000L,
            loopEnabled = true,
            loopStartMs = 20_000L,
            loopEndMs = 60_000L
        )
        val fullSpec = MusicPlaybackClipPolicy.resolveSpec(track, PlaybackMode.REPEAT_ALL, 180_000L)
        val loopSpec = MusicPlaybackClipPolicy.resolveSpec(track, PlaybackMode.REPEAT_ONE, 180_000L)

        // Switching into REPEAT_ONE while inside loop keeps current position.
        assertEquals(
            35_000L,
            MusicPlaybackClipPolicy.resolveResumeUiMs(fullSpec, loopSpec, 35_000L, 180_000L)
        )
        // Switching into REPEAT_ONE while outside loop starts at loopStart.
        assertEquals(
            20_000L,
            MusicPlaybackClipPolicy.resolveResumeUiMs(fullSpec, loopSpec, 10_000L, 180_000L)
        )
        // Switching out of REPEAT_ONE preserves exact current position on full timeline.
        assertEquals(
            42_500L,
            MusicPlaybackClipPolicy.resolveResumeUiMs(loopSpec, fullSpec, 42_500L, 180_000L)
        )
        // Adjusting loopEnd earlier than current position auditions right before new end.
        val shorterLoop = MusicPlaybackClipPolicy.resolveSpec(
            track.copy(loopEndMs = 55_000L),
            PlaybackMode.REPEAT_ONE,
            180_000L
        )
        val resumed = MusicPlaybackClipPolicy.resolveResumeUiMs(loopSpec, shorterLoop, 58_000L, 180_000L)
        assertTrue(resumed in 20_000L until 55_000L)
    }

    @Test
    fun controller_auditionAndSyncLibraryKeepSeekbarConsistentOnLoopAndIntroSkip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_exo_ctrl").apply {
            deleteRecursively()
            mkdirs()
        }
        val audioFile = File(tmpDir, "sample.ogg").apply {
            writeBytes(ByteArray(1024) { 0x11 })
        }
        val track = sampleTrack(
            id = "exo_t1",
            localPath = audioFile.absolutePath,
            durationMs = 120_000L,
            leadingSilenceMs = 830L,
            loopEnabled = true,
            loopStartMs = 10_000L,
            loopEndMs = 40_000L
        )

        MusicPlayerController.auditionFromExactMs(context, track, 830L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlaybackMode.REPEAT_ALL, MusicPlayerController.state.value.playbackMode)
        assertEquals(830L, MusicPlayerController.state.value.positionMs)
        assertEquals(120_000L, MusicPlayerController.state.value.durationMs)

        // Switching to custom loop audition sets REPEAT_ONE and clamps position inside loop window.
        MusicPlayerController.auditionCustomLoop(context, track, 36_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlaybackMode.REPEAT_ONE, MusicPlayerController.state.value.playbackMode)
        assertEquals(36_000L, MusicPlayerController.state.value.positionMs)
        assertEquals(120_000L, MusicPlayerController.state.value.durationMs)

        // 0.01s loop adjustment via syncLibrary updates currentTrack immediately.
        val nudged = track.copy(loopStartMs = 10_010L, loopEndMs = 40_010L)
        MusicPlayerController.syncLibrary(listOf(nudged))
        shadowOf(Looper.getMainLooper()).idle()
        val updated = MusicPlayerController.state.value.currentTrack
        assertEquals(10_010L, updated?.loopStartMs)
        assertEquals(40_010L, updated?.loopEndMs)
    }
}
