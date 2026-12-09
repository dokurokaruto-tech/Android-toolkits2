package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicCloudDirtyBadgePolicyTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        CloudDirtyTracker.init(context)
        CloudDirtyTracker.clearAll(context, SyncDomain.MUSIC)
    }

    @After
    fun tearDown() {
        CloudDirtyTracker.clearAll(context, SyncDomain.MUSIC)
    }

    private fun seedTrack(id: String): MusicTrack {
        val audioFile = File(context.cacheDir, "dirty_badge_$id.ogg").apply {
            writeBytes(ByteArray(256) { 0x10 })
        }
        val track = MusicTrack(
            id = id,
            driveFileId = "drv_$id",
            title = "Badge Song $id",
            artist = "Artist",
            album = "Album",
            durationMs = 120_000L,
            localPath = audioFile.absolutePath,
            artPath = null,
            driveFolderId = "folder_1"
        )
        CloudDirtyTracker.runSuppressed(SyncDomain.MUSIC) {
            MusicLibraryStore.upsertTrack(context, track)
        }
        CloudDirtyTracker.clearAll(context, SyncDomain.MUSIC)
        return track
    }

    @Test
    fun loopAndSilenceEdits_doNotRaiseManualCloudBadge() {
        val track = seedTrack("loop_badge_1")
        assertEquals(0, CloudDirtyTracker.musicCount.value)

        MusicLibraryStore.updateTrackLoop(
            context = context,
            trackId = track.id,
            enabled = true,
            startMs = 20_000L,
            endMs = 80_000L
        )
        assertEquals(0, CloudDirtyTracker.musicCount.value)

        MusicLibraryStore.updateLeadingSilence(
            context = context,
            trackId = track.id,
            leadingSilenceMs = 850L,
            mode = SilenceUpdateMode.USER_EDIT
        )
        assertEquals(0, CloudDirtyTracker.musicCount.value)

        MusicLibraryStore.updateTrackTags(
            context = context,
            trackId = track.id,
            customTags = listOf("chill")
        )
        assertEquals(0, CloudDirtyTracker.musicCount.value)
        assertTrue(CloudDirtyTracker.musicJsonCount.value > 0)

        // Auto-backup completion clears JSON dirty state cleanly.
        CloudDirtyTracker.clearAutoBackupDirty(context)
        assertEquals(0, CloudDirtyTracker.musicJsonCount.value)
        assertEquals(0, CloudDirtyTracker.musicCount.value)
    }

    @Test
    fun newTrackOrCoverChange_stillRaisesManualCloudBadge() {
        val audioFile = File(context.cacheDir, "new_manual_track.ogg").apply {
            writeBytes(ByteArray(256) { 0x20 })
        }
        val brandNew = MusicTrack(
            id = "brand_new_manual",
            driveFileId = null,
            title = "New Local Track",
            artist = "Artist",
            album = "Album",
            durationMs = 100_000L,
            localPath = audioFile.absolutePath,
            artPath = null,
            driveFolderId = null
        )
        MusicLibraryStore.upsertTrack(context, brandNew)
        assertTrue(CloudDirtyTracker.musicCount.value > 0)
    }

    @Test
    fun zeroChangeScan_clearsManualCloudBadgeImmediately() {
        CloudDirtyTracker.markDirty(context, SyncDomain.MUSIC, "track:stale_1")
        assertEquals(1, CloudDirtyTracker.musicCount.value)

        // Non-zero scan keeps badge intact.
        MusicDriveDiffDialog.clearBadgeIfUpToDate(context, totalChanges = 2)
        assertEquals(1, CloudDirtyTracker.musicCount.value)

        // Zero-change scan clears stale badge immediately.
        MusicDriveDiffDialog.clearBadgeIfUpToDate(context, totalChanges = 0)
        assertEquals(0, CloudDirtyTracker.musicCount.value)
    }
}
