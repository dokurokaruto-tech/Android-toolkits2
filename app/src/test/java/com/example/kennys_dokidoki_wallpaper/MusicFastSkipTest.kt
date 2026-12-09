package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicFastSkipTest {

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
    fun next_usesQueuedExoItemWithoutRebuildingMediaSources() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_fast_skip_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "fs1.ogg").apply { writeBytes(ByteArray(1024) { 0x11 }) }
        val f2 = File(tmpDir, "fs2.ogg").apply { writeBytes(ByteArray(1024) { 0x22 }) }
        val f3 = File(tmpDir, "fs3.ogg").apply { writeBytes(ByteArray(1024) { 0x33 }) }
        val t1 = track("fs1", f1, leadingSilenceMs = 0L)
        val t2 = track("fs2", f2, leadingSilenceMs = 800L)
        val t3 = track("fs3", f3, leadingSilenceMs = 0L)
        try {
            MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 0)
            val exo = awaitExo(expectedCount = 2, expectedTrackId = "fs1")
            assertEquals("clip_single", exo.getMediaItemAt(0).mediaId)
            assertEquals("next_queue:fs2", exo.getMediaItemAt(1).mediaId)

            val wasFastSkipEligible = exo.playbackState != Player.STATE_IDLE &&
                exo.playbackState != Player.STATE_ENDED

            MusicPlayerController.next(context)
            shadowOf(Looper.getMainLooper()).idle()

            val state = MusicPlayerController.state.value
            assertEquals("fs2", state.currentTrack?.id)
            assertEquals(1, state.queueIndex)
            assertEquals(800L, state.positionMs)
            assertEquals(2, exo.mediaItemCount)
            assertEquals("next_queue:fs3", exo.getMediaItemAt(1).mediaId)
            if (wasFastSkipEligible) {
                assertEquals("next_queue:fs2", exo.getMediaItemAt(0).mediaId)
            }

            MusicPlayerController.next(context)
            shadowOf(Looper.getMainLooper()).idle()

            val state2 = MusicPlayerController.state.value
            assertEquals("fs3", state2.currentTrack?.id)
            assertEquals(2, state2.queueIndex)
            assertEquals("next_queue:fs1", exo.getMediaItemAt(1).mediaId)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun awaitExo(expectedCount: Int, expectedTrackId: String): ExoPlayer {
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
            if (exo != null && slot?.trackId == expectedTrackId && exo.mediaItemCount == expectedCount) {
                return exo
            }
            Thread.sleep(20L)
        }
        val exo = exoField.get(MusicPlayerController) as? ExoPlayer
        assertNotNull("ExoPlayer was not initialized in time", exo)
        return exo!!
    }
}
