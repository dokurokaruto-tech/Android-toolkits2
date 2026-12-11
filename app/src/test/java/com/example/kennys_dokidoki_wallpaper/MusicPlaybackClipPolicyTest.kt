package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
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
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ALL)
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

        // Start in normal REPEAT_ALL mode with 2 tracks -> [clip_single, next_queue:dual_t2] + REPEAT_MODE_OFF
        MusicPlayerController.playQueue(context, listOf(track1, track2), startIndex = 0)
        val exoNormal = awaitExoConfigured(expectedCount = 2)
        assertEquals(2, exoNormal.mediaItemCount)
        assertEquals("clip_single", exoNormal.getMediaItemAt(0).mediaId)
        assertEquals("next_queue:dual_t2", exoNormal.getMediaItemAt(1).mediaId)
        assertEquals(Player.REPEAT_MODE_OFF, exoNormal.repeatMode)

        // Switch to REPEAT_ONE in place -> active clip_single stays at index 0 + 2 prerolled loop sources
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()
        val exoLoop = readExoPlayer()
        assertNotNull(exoLoop)
        assertEquals(3, exoLoop!!.mediaItemCount)
        assertEquals("clip_single", exoLoop.getMediaItemAt(0).mediaId)
        assertEquals(Player.REPEAT_MODE_ALL, exoLoop.repeatMode)

        // Manual seek during unclipped first pass keeps 3-item REPEAT_MODE_ALL
        MusicPlayerController.seekTo(28_450L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(28_450L, MusicPlayerController.state.value.positionMs)
        assertEquals(3, exoLoop.mediaItemCount)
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

        // Switching back to REPEAT_ALL restores [current, next_queue:dual_t1] + REPEAT_MODE_OFF
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ALL)
        val exoRestored = awaitExoConfigured(expectedCount = 2)
        assertEquals(2, exoRestored.mediaItemCount)
        assertEquals("next_queue:dual_t1", exoRestored.getMediaItemAt(1).mediaId)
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

    @Test
    fun normalTrackModeSwitch_keepsActiveMediaItemWithoutRebuilding() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_seamless_mode").apply {
            deleteRecursively()
            mkdirs()
        }
        val filePlain = File(tmpDir, "plain.ogg").apply { writeBytes(ByteArray(1024) { 0x61 }) }
        val fileSilent = File(tmpDir, "silent.ogg").apply { writeBytes(ByteArray(1024) { 0x62 }) }

        // Case 1: Normal track with leadingSilenceMs == 0
        val plainTrack = sampleTrack(
            id = "plain_t1",
            localPath = filePlain.absolutePath,
            durationMs = 150_000L,
            leadingSilenceMs = 0L,
            loopEnabled = false
        )
        MusicPlayerController.playQueue(context, listOf(plainTrack), startIndex = 0)
        val exoPlain = awaitExoConfigured(expectedCount = 1, expectedTrackId = "plain_t1")
        assertEquals("clip_single", exoPlain.getMediaItemAt(0).mediaId)
        assertEquals(Player.REPEAT_MODE_OFF, exoPlain.repeatMode)

        // REPEAT_ALL -> REPEAT_ONE must keep active item ("clip_single") at index 0 without replacing it.
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("clip_single", exoPlain.getMediaItemAt(0).mediaId)
        assertEquals(2, exoPlain.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_ALL, exoPlain.repeatMode)

        // REPEAT_ONE -> SHUFFLE must keep active item ("clip_single") at index 0 and drop extras.
        MusicPlayerController.setPlaybackMode(PlaybackMode.SHUFFLE)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("clip_single", exoPlain.getMediaItemAt(0).mediaId)
        assertEquals(1, exoPlain.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_OFF, exoPlain.repeatMode)

        // Case 2: Normal track with leadingSilenceMs > 0
        val silentTrack = sampleTrack(
            id = "silent_t1",
            localPath = fileSilent.absolutePath,
            durationMs = 160_000L,
            leadingSilenceMs = 1_200L,
            loopEnabled = false
        )
        MusicPlayerController.playQueue(context, listOf(silentTrack), startIndex = 0)
        val exoSilent = awaitExoConfigured(expectedCount = 1, expectedTrackId = "silent_t1")
        assertEquals("clip_single", exoSilent.getMediaItemAt(0).mediaId)
        assertEquals(Player.REPEAT_MODE_OFF, exoSilent.repeatMode)

        // REPEAT_ALL -> REPEAT_ONE keeps active unclipped item at index 0 and appends 2 silence-clipped items.
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("clip_single", exoSilent.getMediaItemAt(0).mediaId)
        assertEquals(3, exoSilent.mediaItemCount)
        assertEquals("clip_loop_a", exoSilent.getMediaItemAt(1).mediaId)
        assertEquals("clip_loop_b", exoSilent.getMediaItemAt(2).mediaId)
        assertEquals(Player.REPEAT_MODE_ALL, exoSilent.repeatMode)

        // After 1st pass transitions to index 1 (silence-clipped), index 0 is removed.
        val listenerField = MusicPlayerController::class.java.getDeclaredField("playerListener")
        listenerField.isAccessible = true
        val listener = listenerField.get(MusicPlayerController) as Player.Listener
        listener.onMediaItemTransition(
            exoSilent.getMediaItemAt(1),
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, exoSilent.mediaItemCount)
        assertEquals("clip_loop_a", exoSilent.getMediaItemAt(0).mediaId)

        // Exiting REPEAT_ONE -> SHUFFLE keeps "clip_loop_a" playing without rebuild AND preserves 1_200ms offset!
        MusicPlayerController.setPlaybackMode(PlaybackMode.SHUFFLE)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, exoSilent.mediaItemCount)
        assertEquals("clip_loop_a", exoSilent.getMediaItemAt(0).mediaId)
        assertEquals(Player.REPEAT_MODE_OFF, exoSilent.repeatMode)
        val specField = MusicPlayerController::class.java.getDeclaredField("activeClipSpec")
        specField.isAccessible = true
        val activeAfterExit = specField.get(MusicPlayerController) as PlaybackClipSpec
        assertEquals(1_200L, activeAfterExit.clipStartMs)
        assertEquals(PlayerLoopBehavior.NONE, activeAfterExit.loopBehavior)
    }

    @Test
    fun resolveModeTransitionAction_neverRebuildsNormalTracksAcrossModeCycle() {
        // Normal track without leading silence: REPEAT_ALL -> REPEAT_ONE -> SHUFFLE -> REPEAT_ALL
        val plain = sampleTrack(id = "p1", durationMs = 180_000L, leadingSilenceMs = 0L)
        val plainAll = MusicPlaybackClipPolicy.resolveSpec(plain, PlaybackMode.REPEAT_ALL, 180_000L)
        val plainOne = MusicPlaybackClipPolicy.resolveSpec(plain, PlaybackMode.REPEAT_ONE, 180_000L)
        val plainShuffle = MusicPlaybackClipPolicy.resolveSpec(plain, PlaybackMode.SHUFFLE, 180_000L)

        assertEquals(
            ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(plainAll, plainOne, 45_000L)
        )
        assertEquals(
            ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(plainOne, plainShuffle, 45_000L)
        )
        assertEquals(
            ModeTransitionAction.NO_OP,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(plainShuffle, plainAll, 45_000L)
        )

        // Normal track with leading silence: never rebuilds across full mode cycle, including clipped exit/re-enter
        val silent = sampleTrack(id = "s1", durationMs = 180_000L, leadingSilenceMs = 1_200L)
        val silentAll = MusicPlaybackClipPolicy.resolveSpec(silent, PlaybackMode.REPEAT_ALL, 180_000L)
        val silentOne = MusicPlaybackClipPolicy.resolveSpec(silent, PlaybackMode.REPEAT_ONE, 180_000L)
        val silentShuffle = MusicPlaybackClipPolicy.resolveSpec(silent, PlaybackMode.SHUFFLE, 180_000L)
        val silentExitedClipped = silentOne.copy(loopBehavior = PlayerLoopBehavior.NONE)

        assertEquals(
            ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(silentAll, silentOne, 30_000L)
        )
        assertEquals(
            ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(silentOne, silentShuffle, 30_000L)
        )
        assertEquals(
            ModeTransitionAction.NO_OP,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(silentExitedClipped, silentAll, 30_000L)
        )
        assertEquals(
            ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(silentExitedClipped, silentOne, 30_000L)
        )

        // Custom A-B loop: entering/exiting REPEAT_ONE is always in-place; only editing A-B bounds rebuilds
        val ab = sampleTrack(
            id = "ab1",
            durationMs = 180_000L,
            loopEnabled = true,
            loopStartMs = 20_000L,
            loopEndMs = 80_000L
        )
        val abAll = MusicPlaybackClipPolicy.resolveSpec(ab, PlaybackMode.REPEAT_ALL, 180_000L)
        val abOne = MusicPlaybackClipPolicy.resolveSpec(ab, PlaybackMode.REPEAT_ONE, 180_000L)
        val abOneEdited = MusicPlaybackClipPolicy.resolveSpec(
            ab.copy(loopEndMs = 80_010L),
            PlaybackMode.REPEAT_ONE,
            180_000L
        )
        assertEquals(
            ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(abAll, abOne, 50_000L)
        )
        assertEquals(
            ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(abAll, abOne, 95_000L)
        )
        assertEquals(
            ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(abOne, abAll, 50_000L)
        )
        assertEquals(
            ModeTransitionAction.REBUILD_SOURCE,
            MusicPlaybackClipPolicy.resolveModeTransitionAction(abOne, abOneEdited, 50_000L)
        )

        // UNCLIPPED_PASS preserves 0-based timeline and does not clamp to clipEndMs
        assertEquals(
            95_000L,
            MusicPlaybackClipPolicy.toUiPositionMs(abOne, 95_000L, 180_000L, ClipPassPhase.UNCLIPPED_PASS)
        )
        assertEquals(
            110_000L,
            MusicPlaybackClipPolicy.toPlayerSeekMs(abOne, 110_000L, 180_000L, ClipPassPhase.UNCLIPPED_PASS)
        )
    }

    @Test
    fun abLoopModeSwitch_keepsActiveItemAndTransitionsAtLoopEndViaPlayerMessage() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_ab_gapless").apply {
            deleteRecursively()
            mkdirs()
        }
        val audioFile = File(tmpDir, "ab_gapless.ogg").apply { writeBytes(ByteArray(1024) { 0x71 }) }
        val abTrack = sampleTrack(
            id = "ab_gapless_1",
            localPath = audioFile.absolutePath,
            durationMs = 180_000L,
            leadingSilenceMs = 0L,
            loopEnabled = true,
            loopStartMs = 20_000L,
            loopEndMs = 60_000L
        )

        MusicPlayerController.playQueue(context, listOf(abTrack), startIndex = 0)
        val exo = awaitExoConfigured(expectedCount = 1, expectedTrackId = "ab_gapless_1")
        assertEquals("clip_single", exo.getMediaItemAt(0).mediaId)
        assertEquals(Player.REPEAT_MODE_OFF, exo.repeatMode)

        // Switch REPEAT_ALL -> REPEAT_ONE before loopEndMs: index 0 stays untouched, 2 prerolled loop sources appended
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, exo.mediaItemCount)
        assertEquals("clip_single", exo.getMediaItemAt(0).mediaId)
        assertEquals("clip_loop_a", exo.getMediaItemAt(1).mediaId)
        assertEquals("clip_loop_b", exo.getMediaItemAt(2).mediaId)
        assertEquals(Player.REPEAT_MODE_ALL, exo.repeatMode)
        assertEquals(ClipPassPhase.UNCLIPPED_PASS, readActiveClipPhase())

        val msg = readPendingLoopEndMsg()
        assertNotNull("Expected PlayerMessage scheduled at loopEndMs", msg)
        assertFalse(msg!!.isCanceled)
        assertEquals(0, msg.mediaItemIndex)
        assertEquals(60_000L, msg.positionMs)
        assertTrue(msg.deleteAfterDelivery)

        // Simulate ExoPlayer reaching loopEndMs and delivering the message on Main Looper
        msg.target.handleMessage(msg.type, msg.payload)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(2, exo.mediaItemCount)
        assertEquals("clip_loop_a", exo.getMediaItemAt(0).mediaId)
        assertEquals("clip_loop_b", exo.getMediaItemAt(1).mediaId)
        assertEquals(ClipPassPhase.MAIN, readActiveClipPhase())
        assertEquals(20_000L, MusicPlayerController.state.value.positionMs)
        assertNull(readPendingLoopEndMsg())
    }

    @Test
    fun abLoopModeSwitch_cancelsLoopEndMessageOnExitOrSeekPastEnd() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_ab_cancel").apply {
            deleteRecursively()
            mkdirs()
        }
        val audioFile = File(tmpDir, "ab_cancel.ogg").apply { writeBytes(ByteArray(1024) { 0x72 }) }
        val abTrack = sampleTrack(
            id = "ab_cancel_1",
            localPath = audioFile.absolutePath,
            durationMs = 180_000L,
            leadingSilenceMs = 0L,
            loopEnabled = true,
            loopStartMs = 20_000L,
            loopEndMs = 60_000L
        )

        // Start in SHUFFLE mode and switch to REPEAT_ONE before loopEndMs
        MusicPlayerController.playQueue(context, listOf(abTrack), startIndex = 0, startShuffled = true)
        val exo = awaitExoConfigured(expectedCount = 1, expectedTrackId = "ab_cancel_1")
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()

        val firstMsg = readPendingLoopEndMsg()
        assertNotNull(firstMsg)
        assertFalse(firstMsg!!.isCanceled)

        // Cancel REPEAT_ONE before reaching loopEndMs -> PlayerMessage must be canceled and track plays to end
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ALL)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(firstMsg.isCanceled)
        assertNull(readPendingLoopEndMsg())
        assertEquals(1, exo.mediaItemCount)
        assertEquals("clip_single", exo.getMediaItemAt(0).mediaId)
        assertEquals(Player.REPEAT_MODE_OFF, exo.repeatMode)
        assertEquals(ClipPassPhase.MAIN, readActiveClipPhase())

        // Re-enter REPEAT_ONE, then seek past loopEndMs -> PlayerMessage must be canceled
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()
        val secondMsg = readPendingLoopEndMsg()
        assertNotNull(secondMsg)
        assertFalse(secondMsg!!.isCanceled)

        MusicPlayerController.seekTo(75_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(secondMsg.isCanceled)
        assertNull(readPendingLoopEndMsg())
        assertEquals(3, exo.mediaItemCount)
        assertEquals(Player.REPEAT_MODE_ALL, exo.repeatMode)
    }

    @Test
    fun playQueue_preservesCurrentPlaybackModeAcrossTrackTaps() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_mode_preserve").apply {
            deleteRecursively()
            mkdirs()
        }
        val f1 = File(tmpDir, "m1.ogg").apply { writeBytes(ByteArray(1024) { 0x81.toByte() }) }
        val f2 = File(tmpDir, "m2.ogg").apply { writeBytes(ByteArray(1024) { 0x82.toByte() }) }
        val f3 = File(tmpDir, "m3.ogg").apply { writeBytes(ByteArray(1024) { 0x83.toByte() }) }
        val t1 = sampleTrack(id = "m_t1", localPath = f1.absolutePath, durationMs = 150_000L)
        val t2 = sampleTrack(
            id = "m_t2",
            localPath = f2.absolutePath,
            durationMs = 160_000L,
            loopEnabled = true,
            loopStartMs = 15_000L,
            loopEndMs = 45_000L
        )
        val t3 = sampleTrack(id = "m_t3", localPath = f3.absolutePath, durationMs = 140_000L)

        // Start in REPEAT_ONE and tap another song (startShuffled = false) -> REPEAT_ONE must be preserved
        MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 0)
        awaitExoConfigured(expectedCount = 2, expectedTrackId = "m_t1")
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()

        MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 1, queueLabel = "Search")
        val exoAbRepeat = awaitExoConfigured(expectedCount = 3, expectedTrackId = "m_t2")
        val stateAfterTap = MusicPlayerController.state.value
        assertEquals(PlaybackMode.REPEAT_ONE, stateAfterTap.playbackMode)
        assertEquals(RepeatMode.ONE, stateAfterTap.repeatMode)
        assertFalse(stateAfterTap.shuffleEnabled)
        assertEquals("m_t2", stateAfterTap.currentTrack?.id)
        assertEquals(Player.REPEAT_MODE_ALL, exoAbRepeat.repeatMode)
        assertEquals("clip_intro", exoAbRepeat.getMediaItemAt(0).mediaId)

        // switchQueuePreservingMode also preserves REPEAT_ONE via playQueue
        MusicPlayerController.switchQueuePreservingMode(context, listOf(t3, t1), "Playlist")
        val exoSwitched = awaitExoConfigured(expectedCount = 2, expectedTrackId = "m_t3")
        assertEquals(PlaybackMode.REPEAT_ONE, MusicPlayerController.state.value.playbackMode)
        assertEquals(RepeatMode.ONE, MusicPlayerController.state.value.repeatMode)
        assertEquals(Player.REPEAT_MODE_ALL, exoSwitched.repeatMode)

        // In SHUFFLE mode, tapping a track keeps SHUFFLE and puts the tapped track at queueIndex 0
        MusicPlayerController.setPlaybackMode(PlaybackMode.SHUFFLE)
        shadowOf(Looper.getMainLooper()).idle()
        MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 1, queueLabel = "Home")
        awaitExoConfigured(expectedCount = 2, expectedTrackId = "m_t2")
        val shuffleState = MusicPlayerController.state.value
        assertEquals(PlaybackMode.SHUFFLE, shuffleState.playbackMode)
        assertTrue(shuffleState.shuffleEnabled)
        assertEquals(RepeatMode.ALL, shuffleState.repeatMode)
        assertEquals(0, shuffleState.queueIndex)
        assertEquals("m_t2", shuffleState.currentTrack?.id)

        // Explicit startShuffled = true overrides REPEAT_ONE to SHUFFLE
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
        shadowOf(Looper.getMainLooper()).idle()
        MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 0, startShuffled = true)
        awaitExoConfigured(expectedCount = 2, expectedTrackId = "m_t1")
        assertEquals(PlaybackMode.SHUFFLE, MusicPlayerController.state.value.playbackMode)
        assertTrue(MusicPlayerController.state.value.shuffleEnabled)
        assertEquals(RepeatMode.ALL, MusicPlayerController.state.value.repeatMode)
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

    private fun readPendingLoopEndMsg(): PlayerMessage? {
        val field = MusicPlayerController::class.java.getDeclaredField("pendingLoopEndMsg")
        field.isAccessible = true
        return field.get(MusicPlayerController) as? PlayerMessage
    }

    private fun readActiveClipPhase(): ClipPassPhase {
        val field = MusicPlayerController::class.java.getDeclaredField("activeClipPhase")
        field.isAccessible = true
        return field.get(MusicPlayerController) as ClipPassPhase
    }

    private fun readActiveTrackId(): String? {
        val field = MusicPlayerController::class.java.getDeclaredField("activeSlot")
        field.isAccessible = true
        val slot = field.get(MusicPlayerController) ?: return null
        val idField = slot.javaClass.getDeclaredField("trackId")
        idField.isAccessible = true
        return idField.get(slot) as? String
    }

    private fun awaitExoConfigured(expectedCount: Int, expectedTrackId: String? = null): ExoPlayer {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val exo = readExoPlayer()
            val activeId = readActiveTrackId()
            val trackMatches = if (expectedTrackId != null) {
                activeId == expectedTrackId
            } else {
                activeId != null
            }
            if (exo != null && trackMatches && exo.mediaItemCount == expectedCount) {
                return exo
            }
            Thread.sleep(20L)
        }
        val exo = readExoPlayer()
        assertNotNull("ExoPlayer was not initialized within timeout", exo)
        return exo!!
    }

    @Test
    fun shouldReconfigureOnLibrarySync_normalModeGaplessClipDoesNotTriggerReconfigure() {
        val gaplessActiveSpec = PlaybackClipSpec(
            kind = PlaybackClipKind.LEADING_SILENCE_REPEAT,
            clipStartMs = 450L,
            clipEndMs = null,
            initialSeekUiMs = 450L,
            loopBehavior = PlayerLoopBehavior.NONE
        )
        val resolvedNormalSpec = PlaybackClipSpec(
            kind = PlaybackClipKind.FULL,
            clipStartMs = 0L,
            clipEndMs = null,
            initialSeekUiMs = 450L,
            loopBehavior = PlayerLoopBehavior.NONE
        )
        assertFalse(
            MusicPlaybackClipPolicy.shouldReconfigureOnLibrarySync(
                activeSpec = gaplessActiveSpec,
                newSpec = resolvedNormalSpec
            )
        )
    }

    @Test
    fun shouldReconfigureOnLibrarySync_repeatOneSilenceChangeStillTriggersReconfigure() {
        val oldRepeatSpec = PlaybackClipSpec(
            kind = PlaybackClipKind.LEADING_SILENCE_REPEAT,
            clipStartMs = 450L,
            clipEndMs = null,
            initialSeekUiMs = 450L,
            loopBehavior = PlayerLoopBehavior.REPEAT_ONE
        )
        val newRepeatSpec = PlaybackClipSpec(
            kind = PlaybackClipKind.LEADING_SILENCE_REPEAT,
            clipStartMs = 800L,
            clipEndMs = null,
            initialSeekUiMs = 800L,
            loopBehavior = PlayerLoopBehavior.REPEAT_ONE
        )
        assertTrue(
            MusicPlaybackClipPolicy.shouldReconfigureOnLibrarySync(
                activeSpec = oldRepeatSpec,
                newSpec = newRepeatSpec
            )
        )
    }
}
