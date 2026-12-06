package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicSyncPlanTest {

    private fun sampleNameOnlyModified(): UnifiedSyncItem {
        val track = MusicTrack(
            id = "t1",
            driveFileId = "d1",
            title = "Okay, Everyone! (Yuri)",
            artist = "Dan Salvato",
            album = "",
            durationMs = 120_000L,
            localPath = "/tmp/t1.ogg"
        )
        val remote = DriveFileMeta(
            id = "d1",
            name = "Dan Salvato - Okay, Everyone! (Yuri).ogg",
            md5Checksum = "abc",
            sizeBytes = 1000L
        )
        val cand = TrackDiffCandidate(
            track = track,
            remoteMeta = remote,
            stagedAudioFile = null,
            stagedArtFile = null,
            stagedThumbFile = null,
            remoteExtracted = ExtractedTrackMeta(track.title, track.artist, track.album, track.durationMs, null, null),
            localArtWidth = 600,
            localArtHeight = 600,
            remoteArtWidth = 600,
            remoteArtHeight = 600,
            localFileSizeBytes = 1000L,
            remoteFileSizeBytes = 1000L,
            coverChanged = false,
            contentChanged = false,
            nameChanged = true,
            expectedDriveName = "Okay, Everyone! (Yuri).ogg",
            changeReasons = listOf("Drive ファイル名: Dan Salvato - Okay, Everyone! (Yuri).ogg → Okay, Everyone! (Yuri).ogg")
        )
        return UnifiedSyncItem(
            kind = SyncItemKind.MODIFIED,
            diffCandidate = cand,
            action = SyncAction.PHONE_TO_DRIVE
        )
    }

    @Test
    fun nameOnlyModifiedSupportsCloudToPhoneAndPreferCloudPreset() {
        val item = sampleNameOnlyModified()
        assertTrue(SyncAction.DRIVE_TO_PHONE in item.availableActions())

        MusicDriveDiffSync.applyPreset(listOf(item), SyncPreset.PREFER_CLOUD)
        assertEquals(SyncAction.DRIVE_TO_PHONE, item.action)
    }
}
