package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Looper
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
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
            assertNotNull("Standby ExoPlayer should be pre-warmed for next track", standbyField.get(MusicPlayerController))
            assertEquals("ds2", standbyIdField.get(MusicPlayerController))

            // Reordering t3 to index 1 updates standby target to ds3
            MusicPlayerController.moveQueueItem(fromIndex = 2, toIndex = 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("ds3", standbyIdField.get(MusicPlayerController))

            // Low memory releases standby player without crashing active playback
            MusicPlayerController.onLowMemory()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(standbyField.get(MusicPlayerController))
            assertNull(standbyIdField.get(MusicPlayerController))

            // Stop cleans up cleanly
            MusicPlayerController.stop()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(standbyField.get(MusicPlayerController))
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
