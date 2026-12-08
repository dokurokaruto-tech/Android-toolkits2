package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicSyncTransferProgressTest {

    @Test
    fun applySelected_emitsProgressBytesCompletedAndFailedKeysWhilePreservingJsonMeta() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val audioDir = File(context.cacheDir, "test_apply_audio").apply {
            deleteRecursively()
            mkdirs()
        }

        val f1 = File(audioDir, "t1.ogg").apply { writeBytes(ByteArray(128) { 1 }) }
        val f2 = File(audioDir, "t2.ogg").apply { writeBytes(ByteArray(128) { 2 }) }
        val f3 = File(audioDir, "t3.ogg").apply { writeBytes(ByteArray(128) { 3 }) }

        val t1 = sampleTrack("t1", "d1", "Track One", f1.absolutePath)
        val t2 = sampleTrack("t2", "d2", "Track Two", f2.absolutePath)
        val t3 = sampleTrack("t3", "d3", "Track Fail", f3.absolutePath)
        MusicLibraryStore.ensureLoaded(context)
        MusicLibraryStore.upsertTracksBatch(context, listOf(t1, t2, t3), triggerAutoBackup = false)

        val candidates = listOf(
            sampleCandidate(t1, "d1", "Track One Cloud.ogg", 200_000L),
            sampleCandidate(t2, "d2", "Track Two Cloud.ogg", 100_000L),
            sampleCandidate(t3, "d3", "Track Fail Cloud.ogg", 150_000L)
        )

        val snapshots = Collections.synchronizedList(ArrayList<SyncProgressSnapshot>())
        val fakeClock = AtomicLong(1_000L)
        val tracker = SyncTransferTracker(clockMs = { fakeClock.get() }) { snap ->
            snapshots.add(snap)
        }

        val applied = MusicDriveDiffSync.applySelected(
            context = context,
            selected = candidates,
            tracker = tracker,
            accessTokenOverride = "ya29.test",
            downloader = { _, fileId, destFile, onBytesRead ->
                if (fileId == "d3") {
                    throw IOException("Simulated download failure")
                }
                val size = if (fileId == "d1") 200_000 else 100_000
                val payload = ByteArray(size) { 0x42 }
                destFile.parentFile?.mkdirs()
                destFile.writeBytes(payload)

                // チャンク単位で進捗コールバックと仮想時計を進めてリアルタイム更新を再現する
                val chunk = size / 4
                for (step in 1..4) {
                    fakeClock.addAndGet(200L)
                    onBytesRead(chunk.toLong())
                }
                destFile to "deadbeef$fileId"
            }
        )

        assertEquals(2, applied)
        assertTrue(snapshots.any { it.phaseTitle.contains("クラウドの変更") && it.totalCount == 3 })
        assertTrue(snapshots.any { "mod_t1" in it.itemProgress || "mod_t2" in it.itemProgress })
        assertTrue(snapshots.any { it.activeTasks.any { task -> task.startsWith("↓ ") } })

        val finalSnap = tracker.currentSnapshot()
        assertEquals(3, finalSnap.completedCount)
        assertEquals(3, finalSnap.totalCount)
        assertEquals(100, finalSnap.percent)
        assertEquals(300_000L, finalSnap.bytesTransferred)
        assertTrue(finalSnap.speedBytesPerSec > 0.0)
        assertEquals(setOf("mod_t1", "mod_t2"), finalSnap.completedKeys)
        assertEquals(setOf("mod_t3"), finalSnap.failedKeys)
        assertTrue(finalSnap.itemProgress.isEmpty())

        // 端末側の JSON 管理項目（artist/album/tags/isFavorite/loop/leadingSilenceMs）が保護されていること
        val savedT1 = MusicLibraryStore.snapshot.value.tracks.first { it.id == "t1" }
        assertEquals("Track One Cloud", savedT1.title)
        assertEquals("Clean Artist", savedT1.artist)
        assertEquals("Clean Album", savedT1.album)
        assertEquals(listOf("chill", "boss"), savedT1.tags)
        assertTrue(savedT1.isFavorite)
        assertTrue(savedT1.loopEnabled)
        assertEquals(5_000L, savedT1.loopStartMs)
        assertEquals(95_000L, savedT1.loopEndMs)
        assertEquals(420L, savedT1.leadingSilenceMs)
    }

    @Test
    fun syncTransferTracker_tickRefreshesElapsedMsAndStopBlocksLateEmits() {
        var now = 10_000L
        val emitted = ArrayList<SyncProgressSnapshot>()
        val tracker = SyncTransferTracker(clockMs = { now }) { snap ->
            emitted.add(snap)
        }

        tracker.startPhase("リネーム中", 2)
        assertEquals(1, emitted.size)
        assertEquals(0L, emitted.last().elapsedMs)

        // 850ms 未満の tick は重複 emit しない
        now += 400L
        tracker.tick()
        assertEquals(1, emitted.size)

        // 1秒以上経過するとバイト転送が無くても elapsedMs が更新される
        now += 800L
        tracker.tick()
        assertEquals(2, emitted.size)
        assertEquals(1_200L, emitted.last().elapsedMs)

        // stop() 後は tick も recordBytes も emit されない
        tracker.stop()
        now += 2_000L
        tracker.tick()
        tracker.recordBytes(4096L)
        assertEquals(2, emitted.size)
    }

    @Test
    fun writeBytesWithProgress_streamsChunksAndPreservesPayload() {
        val totalSize = 200 * 1024
        val source = ByteArray(totalSize) { i -> (i % 251).toByte() }
        val out = ByteArrayOutputStream()
        val reportedChunks = ArrayList<Long>()

        GoogleDriveClient.writeBytesWithProgress(out, source) { delta ->
            reportedChunks.add(delta)
        }

        assertArrayEquals(source, out.toByteArray())
        assertEquals(listOf(65536L, 65536L, 65536L, 8192L), reportedChunks)
        assertEquals(totalSize.toLong(), reportedChunks.sum())
    }

    @Test
    fun syncKeysMatchUnifiedSyncItemKeysAcrossAllKinds() {
        val track = sampleTrack("trk_99", "drv_99", "Song", "/tmp/s.ogg")
        val remote = DriveFileMeta("drv_99", "Song.ogg", "md5", 1024L)
        val cand = sampleCandidate(track, "drv_99", "Song.ogg", 1024L)

        val driveOnly = UnifiedSyncItem(SyncItemKind.DRIVE_ONLY, remoteMeta = remote, action = SyncAction.DRIVE_TO_PHONE)
        val modified = UnifiedSyncItem(SyncItemKind.MODIFIED, diffCandidate = cand, action = SyncAction.DRIVE_TO_PHONE)
        val phoneOnly = UnifiedSyncItem(SyncItemKind.PHONE_ONLY, phoneTrack = track, action = SyncAction.PHONE_TO_DRIVE)

        assertEquals(driveOnly.syncKey(), MusicDriveDiffSync.driveOnlySyncKey("drv_99"))
        assertEquals(modified.syncKey(), MusicDriveDiffSync.modifiedSyncKey("trk_99"))
        assertEquals(phoneOnly.syncKey(), MusicDriveDiffSync.phoneOnlySyncKey("trk_99"))
        assertFalse(modified.syncKey() == driveOnly.syncKey())
    }

    private fun sampleTrack(id: String, driveId: String, title: String, path: String): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = driveId,
            title = title,
            artist = "Clean Artist",
            album = "Clean Album",
            durationMs = 180_000L,
            localPath = path,
            artPath = null,
            driveFolderId = "folder_music",
            isFavorite = true,
            tags = listOf("chill", "boss"),
            loopEnabled = true,
            loopStartMs = 5_000L,
            loopEndMs = 95_000L,
            leadingSilenceMs = 420L
        )
    }

    private fun sampleCandidate(
        track: MusicTrack,
        remoteId: String,
        remoteName: String,
        remoteSize: Long
    ): TrackDiffCandidate {
        return TrackDiffCandidate(
            track = track,
            remoteMeta = DriveFileMeta(
                id = remoteId,
                name = remoteName,
                md5Checksum = "remote_md5_$remoteId",
                sizeBytes = remoteSize
            ),
            stagedAudioFile = null,
            stagedArtFile = null,
            stagedThumbFile = null,
            remoteExtracted = ExtractedTrackMeta(
                title = remoteName.substringBeforeLast('.'),
                artist = "Stale Ogg Artist",
                album = "Stale Ogg Album",
                durationMs = 180_000L,
                artPath = null,
                thumbPath = null
            ),
            localArtWidth = 0,
            localArtHeight = 0,
            remoteArtWidth = 0,
            remoteArtHeight = 0,
            localFileSizeBytes = 128L,
            remoteFileSizeBytes = remoteSize,
            coverChanged = false,
            contentChanged = true,
            nameChanged = false,
            expectedDriveName = remoteName,
            changeReasons = listOf("ファイルサイズ差分")
        )
    }
}
