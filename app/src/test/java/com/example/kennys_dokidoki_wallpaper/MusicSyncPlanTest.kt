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

    @Test
    fun buildUnifiedItemsSelectsNewerSideByModifiedTime() {
        val base = sampleNameOnlyModified().diffCandidate!!
        val phoneNewer = base.copy(
            contentChanged = true,
            localModifiedMs = 2_000_000L,
            remoteModifiedMs = 1_000_000L
        )
        val cloudNewer = base.copy(
            contentChanged = true,
            localModifiedMs = 1_000_000L,
            remoteModifiedMs = 2_000_000L
        )
        val items = MusicDriveDiffSync.buildUnifiedItems(
            DiffScanResult(checkedTrackCount = 2, candidates = listOf(phoneNewer, cloudNewer))
        )
        assertEquals(SyncAction.PHONE_TO_DRIVE, items[0].action)
        assertEquals(SyncAction.DRIVE_TO_PHONE, items[1].action)
    }

    @Test
    fun buildChangeReasonsIncludesLoopTimeAndCustomTags() {
        val localTrack = MusicTrack(
            id = "t1",
            driveFileId = "d1",
            title = "Song",
            artist = "Artist",
            album = "",
            durationMs = 180_000L,
            localPath = "/tmp/t1.ogg",
            loopEnabled = true,
            loopStartMs = 12_500L,
            loopEndMs = 105_000L,
            tags = listOf("Game")
        )
        val remoteMeta = ExtractedTrackMeta("Song", "Artist", "", 180_000L, null, null)
        val remoteCustom = OggCustomMeta(
            loopEnabled = false,
            loopStartMs = 0L,
            loopEndMs = 0L,
            tags = emptyList(),
            hasLoopTags = true,
            hasCustomTags = true
        )
        val reasons = MusicDriveDiffSync.buildChangeReasons(
            localTrack = localTrack,
            remoteMeta = remoteMeta,
            remoteCustom = remoteCustom,
            localArtW = 600,
            localArtH = 600,
            remoteArtW = 600,
            remoteArtH = 600,
            coverChanged = false,
            localBytes = 1000L,
            remoteBytes = 1000L,
            localModifiedMs = 2_000_000L,
            remoteModifiedMs = 1_000_000L
        )
        assertTrue(reasons.any { it.contains("ループ時間") && it.contains("0:12.5") })
        assertTrue(reasons.any { it.contains("カスタムタグ") && it.contains("#Game") })
        assertTrue(reasons.any { it.contains("この端末が新しい") })
    }
}
