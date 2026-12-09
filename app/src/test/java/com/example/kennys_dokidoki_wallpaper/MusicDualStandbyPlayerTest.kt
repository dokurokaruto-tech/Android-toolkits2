package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
@OptIn(UnstableApi::class)
class MusicDualStandbyPlayerTest {

    @After
    fun tearDown() {
        MusicPlayerController.stop()
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ALL)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun track(id: String, file: File, leadingSilenceMs: Long = 0L): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = "drv_$id",
            title = "Title $id",
            artist = "Artist $id",
            album = "Album $id",
            durationMs = 180_000L,
            localPath = file.absolutePath,
            artPath = null,
            driveFolderId = null,
            leadingSilenceMs = leadingSilenceMs
        )
    }

    @Test
    fun standbyPlayer_preparesNextTrackAndReleasesCleanlyOnStopAndLowMemory() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_dual_standby_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "ds1.ogg").apply { writeBytes(ByteArray(1024) { 0x11 }) }
        val f2 = File(tmpDir, "ds2.ogg").apply { writeBytes(ByteArray(1024) { 0x22 }) }
        val f3 = File(tmpDir, "ds3.ogg").apply { writeBytes(ByteArray(1024) { 0x33 }) }
        val t1 = track("ds1", f1, leadingSilenceMs = 0L)
        val t2 = track("ds2", f2, leadingSilenceMs = 500L)
        val t3 = track("ds3", f3, leadingSilenceMs = 0L)
        try {
            MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 0)
            awaitActiveTrack("ds1")

            val standbyField = MusicPlayerController::class.java.getDeclaredField("standbyExoPlayer").apply {
                isAccessible = true
            }
            val standbyIdField = MusicPlayerController::class.java.getDeclaredField("standbyTrackId").apply {
                isAccessible = true
            }
            val prevStandbyField = MusicPlayerController::class.java.getDeclaredField("prevStandbyExoPlayer").apply {
                isAccessible = true
            }
            val prevStandbyIdField = MusicPlayerController::class.java.getDeclaredField("prevStandbyTrackId").apply {
                isAccessible = true
            }
            assertNotNull("Next standby ExoPlayer should be pre-warmed", standbyField.get(MusicPlayerController))
            assertEquals("ds2", standbyIdField.get(MusicPlayerController))
            assertNotNull("Prev standby ExoPlayer should be pre-warmed", prevStandbyField.get(MusicPlayerController))
            assertEquals("ds3", prevStandbyIdField.get(MusicPlayerController))

            // Reordering t3 to index 1 updates next standby target to ds3 and prev standby target to ds2
            MusicPlayerController.moveQueueItem(fromIndex = 2, toIndex = 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("ds3", standbyIdField.get(MusicPlayerController))
            assertEquals("ds2", prevStandbyIdField.get(MusicPlayerController))

            // Low memory releases both standby players without crashing active playback
            MusicPlayerController.onLowMemory()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(standbyField.get(MusicPlayerController))
            assertNull(standbyIdField.get(MusicPlayerController))
            assertNull(prevStandbyField.get(MusicPlayerController))
            assertNull(prevStandbyIdField.get(MusicPlayerController))

            // Stop cleans up cleanly
            MusicPlayerController.stop()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(standbyField.get(MusicPlayerController))
            assertNull(prevStandbyField.get(MusicPlayerController))
        } finally {
            tmpDir.deleteRecursively()
        }
    }


    @Test
    fun tripleStandby_allPlayersShareSingleAudioSessionId() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_shared_sid_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "sid1.ogg").apply { writeBytes(ByteArray(1024) { 0x11 }) }
        val f2 = File(tmpDir, "sid2.ogg").apply { writeBytes(ByteArray(1024) { 0x22 }) }
        val f3 = File(tmpDir, "sid3.ogg").apply { writeBytes(ByteArray(1024) { 0x33 }) }
        val t1 = track("sid1", f1)
        val t2 = track("sid2", f2)
        val t3 = track("sid3", f3)
        try {
            MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 0)
            awaitActiveTrack("sid1")

            val exo = MusicPlayerController::class.java.getDeclaredField("exoPlayer")
                .apply { isAccessible = true }.get(MusicPlayerController) as ExoPlayer
            val standby = MusicPlayerController::class.java.getDeclaredField("standbyExoPlayer")
                .apply { isAccessible = true }.get(MusicPlayerController) as ExoPlayer
            val prevStandby = MusicPlayerController::class.java.getDeclaredField("prevStandbyExoPlayer")
                .apply { isAccessible = true }.get(MusicPlayerController) as ExoPlayer

            assertEquals(exo.audioSessionId, standby.audioSessionId)
            assertEquals(exo.audioSessionId, prevStandby.audioSessionId)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun sessionPlayerStop_preservesQueueOrderAndAllSongsLabel() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_session_stop_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "st1.ogg").apply { writeBytes(ByteArray(1024) { 0x11 }) }
        val f2 = File(tmpDir, "st2.ogg").apply { writeBytes(ByteArray(1024) { 0x22 }) }
        val f3 = File(tmpDir, "st3.ogg").apply { writeBytes(ByteArray(1024) { 0x33 }) }
        val t1 = track("st1", f1)
        val t2 = track("st2", f2)
        val t3 = track("st3", f3)
        try {
            MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 1, queueLabel = "All Songs")
            awaitActiveTrack("st2")

            val exo = MusicPlayerController::class.java.getDeclaredField("exoPlayer")
                .apply { isAccessible = true }.get(MusicPlayerController) as ExoPlayer
            val sessionPlayer = MusicSessionPlayer(context, exo)
            sessionPlayer.stop()
            shadowOf(Looper.getMainLooper()).idle()

            val state = MusicPlayerController.state.value
            assertFalse("Session stop should pause playback", state.isPlaying)
            assertEquals("All Songs", state.queueLabel)
            assertEquals(listOf("st1", "st2", "st3"), state.queue.map { it.id })
            assertEquals("st2", state.currentTrack?.id)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun audioVisualizer_staleFftDecaysToZeroInsteadOfFreezing() {
        MusicAudioVisualizer.seedStateForTest(
            targetValue = 0.85f,
            currentValue = 0.85f,
            lastFftAgeMs = 1_000L,
            isCapturing = true
        )
        val out = FloatArray(MusicAudioVisualizer.BAND_COUNT)
        MusicAudioVisualizer.sampleInto(out)
        assertTrue(
            "Stale FFT should decay bars below frozen target (got ${out[0]})",
            out[0] < 0.85f
        )
        MusicAudioVisualizer.release()
    }


    @Test
    fun repeatOne_keepsBothStandbyPlayersPreWarmedAndSwapsWithoutRePrepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_repeat_one_standby_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "r1.ogg").apply { writeBytes(ByteArray(1024) { 0x11 }) }
        val f2 = File(tmpDir, "r2.ogg").apply { writeBytes(ByteArray(1024) { 0x22 }) }
        val f3 = File(tmpDir, "r3.ogg").apply { writeBytes(ByteArray(1024) { 0x33 }) }
        val t1 = track("r1", f1)
        val t2 = track("r2", f2)
        val t3 = track("r3", f3)
        try {
            MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 0)
            awaitActiveTrack("r1")

            MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
            shadowOf(Looper.getMainLooper()).idle()

            val standbyField = MusicPlayerController::class.java.getDeclaredField("standbyExoPlayer")
                .apply { isAccessible = true }
            val standbyIdField = MusicPlayerController::class.java.getDeclaredField("standbyTrackId")
                .apply { isAccessible = true }
            val prevStandbyField = MusicPlayerController::class.java.getDeclaredField("prevStandbyExoPlayer")
                .apply { isAccessible = true }
            val prevStandbyIdField = MusicPlayerController::class.java.getDeclaredField("prevStandbyTrackId")
                .apply { isAccessible = true }

            assertNotNull("Next standby ExoPlayer must stay pre-warmed in REPEAT_ONE", standbyField.get(MusicPlayerController))
            assertEquals("r2", standbyIdField.get(MusicPlayerController))
            assertNotNull("Prev standby ExoPlayer must stay pre-warmed in REPEAT_ONE", prevStandbyField.get(MusicPlayerController))
            assertEquals("r3", prevStandbyIdField.get(MusicPlayerController))

            MusicPlayerController.next(context)
            awaitActiveTrack("r2")
            assertEquals(PlaybackMode.REPEAT_ONE, MusicPlayerController.state.value.playbackMode)
            assertEquals("r3", standbyIdField.get(MusicPlayerController))
            assertEquals("r1", prevStandbyIdField.get(MusicPlayerController))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun playAtQueueIndex_clearsHistorySoPreviousGoesToAdjacentQueueTrack() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_queue_jump_prev_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "q1.ogg").apply { writeBytes(ByteArray(1024) { 0x11 }) }
        val f2 = File(tmpDir, "q2.ogg").apply { writeBytes(ByteArray(1024) { 0x22 }) }
        val f3 = File(tmpDir, "q3.ogg").apply { writeBytes(ByteArray(1024) { 0x33 }) }
        val f4 = File(tmpDir, "q4.ogg").apply { writeBytes(ByteArray(1024) { 0x44 }) }
        val tracks = listOf(track("q1", f1), track("q2", f2), track("q3", f3), track("q4", f4))
        try {
            MusicPlayerController.playQueue(context, tracks, startIndex = 0)
            awaitActiveTrack("q1")

            // 再生リストから離れた位置（index 3 = q4）の曲を選択して再生開始
            MusicPlayerController.playAtQueueIndex(context, 3)
            awaitActiveTrack("q4")

            val prevStandbyIdField = MusicPlayerController::class.java.getDeclaredField("prevStandbyTrackId")
                .apply { isAccessible = true }
            assertEquals("q3", prevStandbyIdField.get(MusicPlayerController))

            // 3秒以内に「戻る」を押したとき、最初に再生していた q1 ではなく q4 の前の曲 q3 に戻ること
            MusicPlayerController.previous(context)
            awaitActiveTrack("q3")
            assertEquals(2, MusicPlayerController.state.value.queueIndex)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun syncLibrary_updatesLeadingSilenceWithoutStoppingPlaybackAndRefreshesStandby() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_sync_silence_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "s1.ogg").apply { writeBytes(ByteArray(1024) { 0x11 }) }
        val f2 = File(tmpDir, "s2.ogg").apply { writeBytes(ByteArray(1024) { 0x22 }) }
        val t1 = track("s1", f1).copy(leadingSilenceMs = 100L)
        val t2 = track("s2", f2).copy(leadingSilenceMs = 200L)
        try {
            MusicPlayerController.playQueue(context, listOf(t1, t2), startIndex = 0)
            awaitActiveTrack("s1")

            val exoField = MusicPlayerController::class.java.getDeclaredField("exoPlayer")
                .apply { isAccessible = true }
            val slotField = MusicPlayerController::class.java.getDeclaredField("activeSlot")
                .apply { isAccessible = true }
            val clipSpecField = MusicPlayerController::class.java.getDeclaredField("activeClipSpec")
                .apply { isAccessible = true }
            val standbyClipField = MusicPlayerController::class.java.getDeclaredField("standbyClipStartMs")
                .apply { isAccessible = true }

            val exoBefore = exoField.get(MusicPlayerController) as ExoPlayer
            assertEquals(true, MusicPlayerController.state.value.isPlaying)

            val updatedT1 = t1.copy(leadingSilenceMs = 1_500L)
            val updatedT2 = t2.copy(leadingSilenceMs = 2_400L)
            MusicPlayerController.syncLibrary(listOf(updatedT1, updatedT2))
            shadowOf(Looper.getMainLooper()).idle()

            assertSame(exoBefore, exoField.get(MusicPlayerController))
            assertEquals(true, MusicPlayerController.state.value.isPlaying)
            assertEquals(1_500L, (slotField.get(MusicPlayerController) as PreparedTrackSlot).leadingSilenceMs)
            assertEquals(1_500L, (clipSpecField.get(MusicPlayerController) as PlaybackClipSpec).initialSeekUiMs)
            assertEquals(2_400L, standbyClipField.get(MusicPlayerController))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun awaitActiveTrack(expectedTrackId: String) {
        val exoField = MusicPlayerController::class.java.getDeclaredField("exoPlayer").apply {
            isAccessible = true
        }
        val slotField = MusicPlayerController::class.java.getDeclaredField("activeSlot").apply {
            isAccessible = true
        }
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val exo = exoField.get(MusicPlayerController) as? ExoPlayer
            val slot = slotField.get(MusicPlayerController) as? PreparedTrackSlot
            if (exo != null && slot?.trackId == expectedTrackId) {
                return
            }
            Thread.sleep(20L)
        }
        assertEquals(expectedTrackId, (slotField.get(MusicPlayerController) as? PreparedTrackSlot)?.trackId)
    }
}
