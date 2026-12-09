package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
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
        // Switching into REPEAT_ONE while inside intro keeps current position for smooth intro pass.
        assertEquals(
            10_000L,
            MusicPlaybackClipPolicy.resolveResumeUiMs(fullSpec, loopSpec, 10_000L, 180_000L)
        )
        // Switching into REPEAT_ONE while past loopEnd jumps to loopStart.
        assertEquals(
            20_000L,
            MusicPlaybackClipPolicy.resolveResumeUiMs(fullSpec, loopSpec, 80_000L, 180_000L)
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
        val exoAudition = awaitExoConfigured(expectedCount = 2)
        assertEquals(PlaybackMode.REPEAT_ONE, MusicPlayerController.state.value.playbackMode)
        assertEquals(36_000L, MusicPlayerController.state.value.positionMs)
        assertEquals(120_000L, MusicPlayerController.state.value.durationMs)
        assertEquals(Player.REPEAT_MODE_ALL, exoAudition.repeatMode)

        // 0.01s loop adjustment via syncLibrary updates currentTrack immediately.
        val nudged = track.copy(loopStartMs = 10_010L, loopEndMs = 40_010L)
        MusicPlayerController.syncLibrary(listOf(nudged))
        shadowOf(Looper.getMainLooper()).idle()
        val updated = MusicPlayerController.state.value.currentTrack
        assertEquals(10_010L, updated?.loopStartMs)
        assertEquals(40_010L, updated?.loopEndMs)
    }

    @Test
    fun buildSource_disablesInitialDiscontinuityAndCreatesDistinctInstances() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_clip_source").apply {
            deleteRecursively()
            mkdirs()
        }
        val audioFile = File(tmpDir, "loop.ogg").apply {
            writeBytes(ByteArray(512) { 0x22 })
        }
        val ramBytes = audioFile.readBytes()

        val abSpec = PlaybackClipSpec(
            kind = PlaybackClipKind.CUSTOM_AB_LOOP,
            clipStartMs = 12_340L,
            clipEndMs = 45_670L,
            initialSeekUiMs = 12_340L,
            loopBehavior = PlayerLoopBehavior.REPEAT_ONE
        )
        val sourceA = invokeBuildSource(context, audioFile, ramBytes, abSpec)
        val sourceB = invokeBuildSource(context, audioFile, ramBytes, abSpec)

        assertTrue(sourceA is ClippingMediaSource)
        assertTrue(sourceB is ClippingMediaSource)
        assertNotSame(sourceA, sourceB)
        assertFalse(readInitialDiscontinuity(sourceA as ClippingMediaSource))
        assertFalse(readInitialDiscontinuity(sourceB as ClippingMediaSource))

        val silenceSpec = PlaybackClipSpec(
            kind = PlaybackClipKind.LEADING_SILENCE_REPEAT,
            clipStartMs = 850L,
            clipEndMs = null,
            initialSeekUiMs = 850L,
            loopBehavior = PlayerLoopBehavior.REPEAT_ONE
        )
        val silenceSource = invokeBuildSource(context, audioFile, ramBytes, silenceSpec)
        assertTrue(silenceSource is ClippingMediaSource)
        assertFalse(readInitialDiscontinuity(silenceSource as ClippingMediaSource))
    }

    @Test
    fun loopPlayback_usesDualPrerollSourcesAndRepeatAllWhileNormalUsesSingle() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_dual_loop").apply {
            deleteRecursively()
            mkdirs()
        }
        val file1 = File(tmpDir, "track1.ogg").apply { writeBytes(ByteArray(1024) { 0x33 }) }
        val file2 = File(tmpDir, "track2.ogg").apply { writeBytes(ByteArray(1024) { 0x44 }) }
        val track1 = sampleTrack(
            id = "dual_t1",
            localPath = file1.absolutePath,
            durationMs = 120_000L,
            leadingSilenceMs = 0L,
            loopEnabled = true,
            loopStartMs = 0L,
            loopEndMs = 45_000L
        )
        val track2 = sampleTrack(
            id = "dual_t2",
            localPath = file2.absolutePath,
            durationMs = 95_000L,
            leadingSilenceMs = 0L,
            loopEnabled = false
        )

        // Start in normal REPEAT_ALL mode -> single source + REPEAT_MODE_OFF
        MusicPlayerController.playQueue(context, listOf(track1, track2), startIndex = 0)
        val exoNormal = awaitExoConfigured(expectedCount = 1)
        assertEquals(1, exoNormal.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_OFF, exoNormal.repeatMode)

        // Switch to REPEAT_ONE (no intro because loopStartMs == introStartMs) -> 2 independent sources + REPEAT_MODE_ALL
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()
        val exoLoop = readExoPlayer()
        assertNotNull(exoLoop)
        assertEquals(2, exoLoop!!.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_ALL, exoLoop.repeatMode)

        // Manual seek during 2-item loop stays within loop range and keeps 2-item REPEAT_MODE_ALL
        MusicPlayerController.seekTo(28_450L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(28_450L, MusicPlayerController.state.value.positionMs)
        assertEquals(2, exoLoop.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_ALL, exoLoop.repeatMode)

        // 0.01s micro-edit via syncLibrary keeps 2-item REPEAT_MODE_ALL
        val nudged = track1.copy(loopEndMs = 45_010L)
        MusicPlayerController.syncLibrary(listOf(nudged, track2))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, exoLoop.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_ALL, exoLoop.repeatMode)

        // Next button advances app queue to track2 (not ExoPlayer's 2nd item of track1)
        MusicPlayerController.next(context)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("dual_t2", MusicPlayerController.state.value.currentTrack?.id)
        assertEquals(1, MusicPlayerController.state.value.queueIndex)

        // Switching back to REPEAT_ALL restores single source + REPEAT_MODE_OFF
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ALL)
        val exoRestored = awaitExoConfigured(expectedCount = 1)
        assertEquals(1, exoRestored.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_OFF, exoRestored.repeatMode)
    }

    @Test
    fun customLoop_startsFromIntroDropsIntroOnTransitionAndRebuildsOnIntroSeek() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_intro_loop").apply {
            deleteRecursively()
            mkdirs()
        }
        val audioFile = File(tmpDir, "intro_loop.ogg").apply {
            writeBytes(ByteArray(1024) { 0x55 })
        }
        val introTrack = sampleTrack(
            id = "intro_t1",
            localPath = audioFile.absolutePath,
            durationMs = 180_000L,
            leadingSilenceMs = 740L,
            loopEnabled = true,
            loopStartMs = 30_000L,
            loopEndMs = 90_000L
        )

        val spec = MusicPlaybackClipPolicy.resolveSpec(introTrack, PlaybackMode.REPEAT_ONE, 180_000L)
        assertEquals(PlaybackClipKind.CUSTOM_AB_LOOP, spec.kind)
        assertEquals(740L, spec.initialSeekUiMs)
        assertEquals(30_000L, spec.clipStartMs)
        assertEquals(90_000L, spec.clipEndMs)

        // Play queue and switch to REPEAT_ONE before starting fresh playback of introTrack.
        MusicPlayerController.playQueue(context, listOf(introTrack), startIndex = 0)
        awaitExoConfigured(expectedCount = 1)
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()

        // Restart fresh in REPEAT_ONE -> should start at intro (740ms) with 3-item playlist [intro, loopA, loopB].
        MusicPlayerController.playAtQueueIndex(context, 0)
        val exoIntro = awaitExoConfigured(expectedCount = 3)
        assertEquals(740L, MusicPlayerController.state.value.positionMs)
        assertEquals(3, exoIntro.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_ALL, exoIntro.repeatMode)
        assertEquals("clip_intro", exoIntro.getMediaItemAt(0).mediaId)
        assertEquals("clip_loop_a", exoIntro.getMediaItemAt(1).mediaId)
        assertEquals("clip_loop_b", exoIntro.getMediaItemAt(2).mediaId)

        // Simulate seamless ExoPlayer transition from index 0 (intro) to index 1 (loopA).
        val listenerField = MusicPlayerController::class.java.getDeclaredField("playerListener")
        listenerField.isAccessible = true
        val listener = listenerField.get(MusicPlayerController) as Player.Listener
        listener.onMediaItemTransition(
            exoIntro.getMediaItemAt(1),
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        )
        shadowOf(Looper.getMainLooper()).idle()

        // Index 0 (intro) must be removed so only 2 loop sources remain in REPEAT_MODE_ALL.
        assertEquals(2, exoIntro.mediaItemCount)
        assertEquals("clip_loop_a", exoIntro.getMediaItemAt(0).mediaId)
        assertEquals("clip_loop_b", exoIntro.getMediaItemAt(1).mediaId)
        assertEquals(Player.REPEAT_MODE_ALL, exoIntro.repeatMode)

        // Seeking inside loop [30s..90s) keeps 2-item playlist.
        MusicPlayerController.seekTo(50_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(50_000L, MusicPlayerController.state.value.positionMs)
        assertEquals(2, exoIntro.mediaItemCount)

        // Seeking back into intro (< 30s) rebuilds 3-item intro playlist at 10_000ms.
        MusicPlayerController.seekTo(10_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(10_000L, MusicPlayerController.state.value.positionMs)
        assertEquals(3, exoIntro.mediaItemCount)
        assertEquals("clip_intro", exoIntro.getMediaItemAt(0).mediaId)
        assertEquals(Player.REPEAT_MODE_ALL, exoIntro.repeatMode)
    }

    private fun invokeBuildSource(
        context: Context,
        file: File,
        ramBytes: ByteArray?,
        spec: PlaybackClipSpec
    ): MediaSource {
        val method = MusicPlayerController::class.java.getDeclaredMethod(
            "buildMediaSource",
            Context::class.java,
            File::class.java,
            ByteArray::class.java,
            PlaybackClipSpec::class.java
        )
        method.isAccessible = true
        return method.invoke(MusicPlayerController, context, file, ramBytes, spec) as MediaSource
    }

    private fun readInitialDiscontinuity(source: ClippingMediaSource): Boolean {
        val field = ClippingMediaSource::class.java.getDeclaredField("enableInitialDiscontinuity")
        field.isAccessible = true
        return field.getBoolean(source)
    }

    private fun readExoPlayer(): ExoPlayer? {
        val field = MusicPlayerController::class.java.getDeclaredField("exoPlayer")
        field.isAccessible = true
        return field.get(MusicPlayerController) as? ExoPlayer
    }

    private fun awaitExoConfigured(expectedCount: Int): ExoPlayer {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val exo = readExoPlayer()
            if (exo != null && exo.mediaItemCount == expectedCount) {
                return exo
            }
            Thread.sleep(20L)
        }
        val exo = readExoPlayer()
        assertNotNull("ExoPlayer was not initialized within timeout", exo)
        return exo!!
    }
}
