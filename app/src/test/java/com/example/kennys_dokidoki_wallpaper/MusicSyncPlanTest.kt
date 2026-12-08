package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            localPath = "/tmp/t1.ogg",
            artPath = null,
            driveFolderId = null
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
    fun buildChangeReasonsExcludesJsonManagedMetadataAndEmbeddedCover() {
        val localTrack = MusicTrack(
            id = "t1",
            driveFileId = "d1",
            title = "Song",
            artist = "Cleansed Artist",
            album = "Cleansed Album",
            durationMs = 180_000L,
            localPath = "/tmp/t1.ogg",
            artPath = null,
            driveFolderId = null,
            loopEnabled = true,
            loopStartMs = 12_500L,
            loopEndMs = 105_000L,
            tags = listOf("beatmania IIDX", "Game"),
            leadingSilenceMs = 980L
        )
        val remoteMeta = ExtractedTrackMeta(
            title = "Song",
            artist = "Old OGG Artist",
            album = "Old OGG Album",
            durationMs = 185_000L,
            artPath = null,
            thumbPath = null
        )
        val reasons = MusicDriveDiffSync.buildChangeReasons(
            localTrack = localTrack,
            remoteMeta = remoteMeta,
            localBytes = 5_000_000L,
            remoteBytes = 5_020_480L,
            localModifiedMs = 2_000_000L,
            remoteModifiedMs = 1_000_000L
        )
        assertFalse("Must not show loop diff in OGG sync", reasons.any { it.contains("ループ時間") })
        assertFalse("Must not show custom tags diff in OGG sync", reasons.any { it.contains("カスタムタグ") })
        assertFalse("Must not show intro skip diff in OGG sync", reasons.any { it.contains("イントロスキップ") })
        assertFalse("Must not show artist diff in OGG sync", reasons.any { it.contains("アーティスト") })
        assertFalse("Must not show album diff in OGG sync", reasons.any { it.contains("アルバム") })
        assertFalse("Must not show embedded jacket diff in OGG sync", reasons.any { it.contains("ジャケット") })
        assertTrue(reasons.any { it.contains("この端末が新しい") })
        assertTrue(reasons.any { it.contains("再生時間") && it.contains("3:00") && it.contains("3:05") })
        assertTrue(reasons.any { it.contains("ファイルサイズ差分") })
    }

    @Test
    fun evaluateJacketDiff_migrationTrackAutoLinksDriveJacketWithoutFalseDiff() {
        val track = MusicTrack(
            id = "t_love",
            driveFileId = "drv_audio_love",
            title = "ラブソングが歌えない",
            artist = "Artist",
            album = "",
            durationMs = 210_000L,
            localPath = "/tmp/love.ogg",
            artPath = "/tmp/love_art.jpg",
            driveFolderId = "f_music",
            artDriveFileId = null,
            artMd5 = null
        )
        val remoteAudio = DriveFileMeta("drv_audio_love", "ラブソングが歌えない.ogg", "md5_audio", 8_000_000L)
        val jacketFiles = listOf(
            DriveFileMeta("j_love_0", "ラブソングが歌えない_0.jpg", "md5_low", 20_000L),
            DriveFileMeta("j_love_4", "ラブソングが歌えない_4.jpg", "md5_hi", 180_000L)
        )

        val decision = MusicDriveDiffSync.evaluateJacketDiff(
            track = track,
            remoteAudio = remoteAudio,
            localArtState = LocalArtPresence.PRESENT,
            jacketFiles = jacketFiles
        )
        assertEquals(JacketDiffKind.IN_SYNC, decision.kind)
        assertEquals("j_love_4", decision.autoLinkFileId)
        assertEquals("md5_hi", decision.autoLinkMd5)
    }

    @Test
    fun evaluateJacketDiff_handlesLinkedSyncJsonUpdateAndLocalEditWithDedup() {
        val jacketA = DriveFileMeta("j_a", "Song_4.jpg", "md5_aaa", 100_000L)
        val jacketB = DriveFileMeta("j_b", "NewCover.jpg", "md5_bbb", 120_000L)
        val base = MusicTrack(
            id = "t_song",
            driveFileId = "drv_song",
            title = "Song",
            artist = "Artist",
            album = "",
            durationMs = 180_000L,
            localPath = "/tmp/song.ogg",
            artPath = "/tmp/song_art.jpg",
            driveFolderId = "f_music"
        )

        // 1. Linked & MD5 matches -> IN_SYNC
        val synced = MusicDriveDiffSync.evaluateJacketDiff(
            track = base.copy(artDriveFileId = "j_a", artMd5 = "md5_aaa"),
            remoteAudio = null,
            localArtState = LocalArtPresence.PRESENT,
            jacketFiles = listOf(jacketA, jacketB)
        )
        assertEquals(JacketDiffKind.IN_SYNC, synced.kind)

        // 2. artDriveFileId updated via JSON (artMd5 cleared) -> CLOUD_TO_PHONE
        val jsonUpdated = MusicDriveDiffSync.evaluateJacketDiff(
            track = base.copy(artDriveFileId = "j_b", artMd5 = null),
            remoteAudio = null,
            localArtState = LocalArtPresence.PRESENT,
            jacketFiles = listOf(jacketA, jacketB)
        ) { "md5_old_local" }
        assertEquals(JacketDiffKind.CLOUD_TO_PHONE, jsonUpdated.kind)
        assertEquals("j_b", jsonUpdated.remoteFile?.id)

        // 3. Locally edited image matching existing Drive MD5 -> IN_SYNC + auto-link (dedup)
        val deduped = MusicDriveDiffSync.evaluateJacketDiff(
            track = base.copy(artDriveFileId = null, artMd5 = "md5_bbb"),
            remoteAudio = null,
            localArtState = LocalArtPresence.PRESENT,
            jacketFiles = listOf(jacketA, jacketB)
        )
        assertEquals(JacketDiffKind.IN_SYNC, deduped.kind)
        assertEquals("j_b", deduped.autoLinkFileId)

        // 4. Locally edited brand-new image with no Drive match -> PHONE_TO_DRIVE
        val uploadOnly = MusicDriveDiffSync.evaluateJacketDiff(
            track = base.copy(artDriveFileId = null, artMd5 = "md5_brand_new"),
            remoteAudio = null,
            localArtState = LocalArtPresence.PRESENT,
            jacketFiles = emptyList()
        )
        assertEquals(JacketDiffKind.PHONE_TO_DRIVE, uploadOnly.kind)

        // 5. Coverless local track with Drive jacket available -> CLOUD_TO_PHONE
        val addMissing = MusicDriveDiffSync.evaluateJacketDiff(
            track = base.copy(artPath = null, artDriveFileId = null, artMd5 = null),
            remoteAudio = null,
            localArtState = LocalArtPresence.MISSING,
            jacketFiles = listOf(jacketA)
        )
        assertEquals(JacketDiffKind.CLOUD_TO_PHONE, addMissing.kind)
        assertEquals("j_a", addMissing.remoteFile?.id)
    }

    @Test
    fun shouldNotRenameDriveFileUnlessTitleWasEditedLocally() {
        val uneditedCases = listOf(
            "ワールドイズマイン" to "ワールドイズマイン (かぐや&月見ヤチヨ ver_) (CPK! Remix).ogg",
            "メルト" to "メルト (かぐや ver_) (CPK! Remix).ogg",
            "ハッピーシンセサイザ (Cover)" to "ハッピーシンセサイザ (COVER版).ogg",
            "ray (超かぐや姫！ Version)" to "ray (超かぐや姫! Version).ogg"
        )
        for ((embeddedTitle, driveName) in uneditedCases) {
            val track = MusicTrack(
                id = "t1",
                driveFileId = "d1",
                title = embeddedTitle,
                artist = "Artist",
                album = "",
                durationMs = 180_000L,
                localPath = "/tmp/t1.ogg",
                artPath = null,
                driveFolderId = "f1",
                titleEditedLocally = false
            )
            assertFalse(
                "Unedited track must not trigger Drive rename: $driveName",
                MusicDriveDiffSync.shouldRenameDriveFile(track, driveName)
            )
            assertTrue(
                "Unedited track with mismatched title must still appear in diff review: $driveName",
                MusicDriveDiffSync.hasTitleDiff(track, driveName)
            )
            assertTrue(MusicDriveDiffSync.titleDiffReason(track, driveName).contains("→"))
            assertEquals(driveName, MusicDriveDiffSync.resolvedDriveFileName(track, driveName))
        }

        val uneditedCand = sampleNameOnlyModified().diffCandidate!!.copy(
            track = sampleNameOnlyModified().diffCandidate!!.track.copy(titleEditedLocally = false),
            localModifiedMs = 2_000_000L,
            remoteModifiedMs = 1_000_000L
        )
        val uneditedItems = MusicDriveDiffSync.buildUnifiedItems(
            DiffScanResult(checkedTrackCount = 1, candidates = listOf(uneditedCand))
        )
        assertEquals(SyncAction.DRIVE_TO_PHONE, uneditedItems.first().action)

        val edited = MusicTrack(
            id = "t2",
            driveFileId = "d2",
            title = "ワールドイズマイン (Custom)",
            artist = "ryo",
            album = "",
            durationMs = 180_000L,
            localPath = "/tmp/t2.ogg",
            artPath = null,
            driveFolderId = "f1",
            titleEditedLocally = true
        )
        val oldDriveName = "ワールドイズマイン (かぐや&月見ヤチヨ ver_) (CPK! Remix).ogg"
        assertTrue(MusicDriveDiffSync.shouldRenameDriveFile(edited, oldDriveName))
        assertEquals(
            "ワールドイズマイン (Custom).ogg",
            MusicDriveDiffSync.resolvedDriveFileName(edited, oldDriveName)
        )
    }
}
