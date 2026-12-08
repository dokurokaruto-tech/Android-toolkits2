package com.example.kennys_dokidoki_wallpaper

import android.app.Application
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicIntroSkipSyncAndBackupTest {

    @Test
    fun legacyOggCustomMetaRead_stillParsesEmbeddedIntroSkip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val oggFile = File(context.cacheDir, "legacy_intro_skip_${System.nanoTime()}.ogg")
        try {
            oggFile.writeBytes(
                buildMinimalVorbisOgg(
                    comments = listOf(
                        "TITLE=Legacy Song",
                        "LUNARTUNE_LOOP_ENABLED=1",
                        "LUNARTUNE_LOOP_START_MS=1500",
                        "LUNARTUNE_LOOP_END_MS=9500",
                        "LUNARTUNE_INTRO_SKIP_MS=470"
                    )
                )
            )
            val meta = OggVorbisTagWriter.readCustomMeta(oggFile)
            assertTrue(meta.hasLeadingSilenceTag)
            assertEquals(470L, meta.leadingSilenceMs)
            assertTrue(meta.hasLoopTags)
            assertTrue(meta.loopEnabled)
            assertEquals(1_500L, meta.loopStartMs)
            assertEquals(9_500L, meta.loopEndMs)
        } finally {
            oggFile.delete()
        }
    }

    @Test
    fun tagCloudSync_syncsLoopAndLeadingSilenceViaJson() {
        val localTrack = MusicTrack(
            id = "t1",
            driveFileId = "drv_1",
            title = "Song One",
            artist = "Artist",
            album = "Album",
            durationMs = 180_000L,
            localPath = "/local/t1.ogg",
            artPath = "/local/t1.jpg",
            driveFolderId = "folder_1",
            loopEnabled = false,
            loopStartMs = 0L,
            loopEndMs = 0L,
            leadingSilenceMs = 120L
        )
        val local = MusicLibrarySnapshot(tracks = listOf(localTrack))

        val remoteJson = JSONObject().apply {
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t1")
                    put("driveFileId", "drv_1")
                    put("title", "Song One")
                    put("artist", "Artist")
                    put("album", "Album")
                    put("tags", JSONArray())
                    put("isFavorite", false)
                    put("loopEnabled", true)
                    put("loopStartMs", 12_500L)
                    put("loopEndMs", 95_000L)
                    put("leadingSilenceMs", 480L)
                })
            })
        }.toString()

        val diff = MusicTagCloudSync.computeDiff(local, remoteJson, remoteModifiedMs = 10_000L)
        assertTrue(diff.hasChanges)
        assertEquals(1, diff.trackTagChanges.size)
        val change = diff.trackTagChanges.first()
        assertTrue(change.loopChanged)
        assertTrue(change.leadingSilenceChanged)
        assertEquals(true, change.newLoopEnabled)
        assertEquals(12_500L, change.newLoopStartMs)
        assertEquals(95_000L, change.newLoopEndMs)
        assertEquals(480L, change.newLeadingSilenceMs)

        val summary = diff.buildSummaryText()
        assertTrue("Summary should mention loop change: $summary", summary.contains("ループ"))
        assertTrue("Summary should mention intro skip change: $summary", summary.contains("冒頭無音") && summary.contains("0.48s"))

        val applied = MusicTagCloudSync.applyDiff(local, diff)
        val updated = applied.tracks.first()
        assertTrue(updated.loopEnabled)
        assertEquals(12_500L, updated.loopStartMs)
        assertEquals(95_000L, updated.loopEndMs)
        assertEquals(480L, updated.leadingSilenceMs)
        assertEquals("/local/t1.ogg", updated.localPath)
        assertEquals("/local/t1.jpg", updated.artPath)
    }

    @Test
    fun tagCloudSync_guardsLegacyMissingKeysAndUnanalyzedSilence() {
        val localTrack = MusicTrack(
            id = "t2",
            driveFileId = "drv_2",
            title = "Song Two",
            artist = "Artist",
            album = "Album",
            durationMs = 180_000L,
            localPath = "/local/t2.ogg",
            artPath = null,
            driveFolderId = null,
            loopEnabled = true,
            loopStartMs = 5_000L,
            loopEndMs = 60_000L,
            leadingSilenceMs = 630L
        )
        val local = MusicLibrarySnapshot(tracks = listOf(localTrack))

        // 1. Old JSON without loop/leadingSilence keys must NOT overwrite local values.
        val legacyJson = JSONObject().apply {
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t2")
                    put("driveFileId", "drv_2")
                    put("title", "Song Two")
                    put("artist", "Artist")
                    put("album", "Album")
                    put("tags", JSONArray())
                    put("isFavorite", false)
                })
            })
        }.toString()

        val legacyDiff = MusicTagCloudSync.computeDiff(local, legacyJson, remoteModifiedMs = 10_000L)
        assertFalse(legacyDiff.hasChanges)
        val afterLegacy = MusicTagCloudSync.applyDiff(local, legacyDiff).tracks.first()
        assertTrue(afterLegacy.loopEnabled)
        assertEquals(5_000L, afterLegacy.loopStartMs)
        assertEquals(60_000L, afterLegacy.loopEndMs)
        assertEquals(630L, afterLegacy.leadingSilenceMs)

        // 2. Remote unanalyzed (-1) must NOT overwrite analyzed local value (630ms).
        val unanalyzedJson = JSONObject().apply {
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t2")
                    put("driveFileId", "drv_2")
                    put("title", "Song Two")
                    put("artist", "Artist")
                    put("album", "Album")
                    put("tags", JSONArray())
                    put("isFavorite", false)
                    put("leadingSilenceMs", MusicLeadingSilencePolicy.UNANALYZED_MS)
                })
            })
        }.toString()

        val unanalyzedDiff = MusicTagCloudSync.computeDiff(local, unanalyzedJson, remoteModifiedMs = 11_000L)
        assertFalse(unanalyzedDiff.hasChanges)

        // 3. Explicit remote 0ms IS valid and must sync.
        val zeroSkipJson = JSONObject().apply {
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t2")
                    put("driveFileId", "drv_2")
                    put("title", "Song Two")
                    put("artist", "Artist")
                    put("album", "Album")
                    put("tags", JSONArray())
                    put("isFavorite", false)
                    put("leadingSilenceMs", 0L)
                })
            })
        }.toString()

        val zeroDiff = MusicTagCloudSync.computeDiff(local, zeroSkipJson, remoteModifiedMs = 12_000L)
        assertTrue(zeroDiff.hasChanges)
        val afterZero = MusicTagCloudSync.applyDiff(local, zeroDiff).tracks.first()
        assertEquals(0L, afterZero.leadingSilenceMs)
    }

    @Test
    fun diffFormatters_clearlyShowDeviceVsCloudAndByteDeltaAndDeferredNote() {
        val localMb1642 = 17_217_618L // ~16.42 MB
        val remoteMb1644 = localMb1642 + (20L * 1024L)
        val kbReason = MusicDriveDiffSync.formatFileDataDiffReason(localMb1642, remoteMb1644)
        assertTrue(kbReason.contains("ファイルサイズ差分: 端末 "))
        assertTrue(kbReason.contains("/ クラウド "))
        assertTrue(kbReason.contains("（端末が -20 KB）"))
        assertFalse(kbReason.contains("→"))

        val localMb515 = 5_400_166L
        val remoteMb515Small = localMb515 - 480L
        val byteReason = MusicDriveDiffSync.formatFileDataDiffReason(localMb515, remoteMb515Small)
        assertTrue(byteReason.contains("ファイルサイズ差分: 端末 "))
        assertTrue(byteReason.contains("（端末が +480 B）"))

        val sameSizeReason = MusicDriveDiffSync.formatFileDataDiffReason(localMb515, localMb515)
        assertTrue(sameSizeReason.contains("ファイル内容差分: 端末・クラウドとも "))
        assertTrue(sameSizeReason.contains("（ハッシュ不一致）"))

        val deferredReasons = MusicDriveDiffSync.buildDeferredReasons(
            localBytes = localMb515,
            remoteBytes = remoteMb515Small,
            localModifiedMs = 2_000_000L,
            remoteModifiedMs = 1_000_000L,
            titleReason = null,
            previewStatus = DiffPreviewStatus.DEFERRED_LIMIT
        )
        assertTrue(deferredReasons.any { it.contains("詳細比較を省略（30件超過）") })
        assertTrue(deferredReasons.any { it.contains("（端末が +480 B）") })
    }

    @Test
    fun scanComparison_doesNotMutateLocalOggWhenLeadingSilenceIsSet() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val oggFile = File(context.cacheDir, "scan_no_mutate_${System.nanoTime()}.ogg")
        try {
            val initialBytes = buildMinimalVorbisOgg()
            oggFile.writeBytes(initialBytes)
            oggFile.setLastModified(1_700_000_000_000L)
            val initialMtime = oggFile.lastModified()
            val initialMd5 = MusicFileHashCache.getOrComputeMd5(context, oggFile)

            val track = MusicTrack(
                id = "t_no_mutate",
                driveFileId = "drv_same",
                title = "Init",
                artist = "Artist",
                album = "Album",
                durationMs = 120_000L,
                localPath = oggFile.absolutePath,
                artPath = null,
                driveFolderId = null,
                leadingSilenceMs = 550L
            )
            val remote = DriveFileMeta(
                id = "drv_same",
                name = "Init.ogg",
                md5Checksum = initialMd5,
                sizeBytes = initialBytes.size.toLong(),
                modifiedTimeMs = 1_699_000_000_000L
            )

            val hasContentDiff = MusicDriveDiffSync.checkLocalContentDiff(context, oggFile, remote)
            assertFalse("Byte-identical OGG must not report contentDiff", hasContentDiff)
            assertArrayEquals(initialBytes, oggFile.readBytes())
            assertEquals(initialBytes.size.toLong(), oggFile.length())
            assertEquals(initialMtime, oggFile.lastModified())
            assertFalse(OggVorbisTagWriter.readCustomMeta(oggFile).hasLeadingSilenceTag)
        } finally {
            oggFile.delete()
        }
    }

    @Test(timeout = 20_000)
    fun detailSaveIntroSkipAndLoopOnly_doesNotRewriteOggFile() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val trackId = "track_skip_no_ogg_rewrite_${System.nanoTime()}"
        val oggFile = MusicLibraryStore.audioFileFor(app, trackId, "ogg")
        val initialBytes = buildMinimalVorbisOgg()
        oggFile.writeBytes(initialBytes)
        oggFile.setLastModified(1_700_000_000_000L)
        val initialMtime = oggFile.lastModified()

        try {
            val track = MusicTrack(
                id = trackId,
                driveFileId = "drv_edit_1",
                title = "Edit Test Song",
                artist = "Test Artist",
                album = "Test Album",
                durationMs = 180_000L,
                localPath = oggFile.absolutePath,
                artPath = null,
                driveFolderId = null,
                loopEnabled = false,
                loopStartMs = 0L,
                loopEndMs = 60_000L,
                leadingSilenceMs = 200L
            )
            MusicLibraryStore.upsertTrack(app, track)

            val intent = MusicTrackDetailActivity.createIntent(app, trackId)
            val controller = Robolectric.buildActivity(MusicTrackDetailActivity::class.java, intent)
            val activity = controller.create().start().resume().get()
            val root = activity.window.decorView

            val textViews = collectTextViews(root)
            val plus01Buttons = textViews.filter { it.text.toString() == "+0.1s" }
            plus01Buttons[0].performClick() // 0.20s -> 0.30s

            val saveBtn = textViews.first { it.text.toString() == "Save" }
            saveBtn.performClick()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()

            // JSON library is updated to 300ms, while .ogg bytes/size/mtime stay untouched.
            assertEquals(300L, MusicLibraryStore.leadingSilenceOf(trackId))
            assertArrayEquals(initialBytes, oggFile.readBytes())
            assertEquals(initialMtime, oggFile.lastModified())

            controller.pause().stop().destroy()
        } finally {
            MusicLibraryStore.deleteTrack(app, trackId)
            oggFile.delete()
        }
    }

    @Test
    fun backupExportImportAndFallbackRestore_preserveLeadingSilenceMs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        MusicLibraryStore.ensureLoaded(context)
        val trackId = "track_backup_${System.nanoTime()}"
        val audioFile = MusicLibraryStore.audioFileFor(context, trackId, "ogg")
        audioFile.writeBytes(buildMinimalVorbisOgg())

        try {
            MusicLibraryStore.upsertTrack(
                context,
                MusicTrack(
                    id = trackId,
                    driveFileId = null,
                    title = "Backup Song",
                    artist = "Artist",
                    album = "Album",
                    durationMs = 90_000L,
                    localPath = audioFile.absolutePath,
                    artPath = null,
                    driveFolderId = null,
                    leadingSilenceMs = 0L
                )
            )
            MusicLibraryStore.updateLeadingSilence(
                context = context,
                trackId = trackId,
                leadingSilenceMs = 830L,
                mode = SilenceUpdateMode.USER_EDIT
            )

            val exportOut = ByteArrayOutputStream()
            assertTrue(BackupManager.exportBackup(context, exportOut))
            val backupBytes = exportOut.toByteArray()
            assertNotEquals(0, backupBytes.size)
            val exportedRoot = JSONObject(backupBytes.toString(Charsets.UTF_8))
            val exportedTracks = exportedRoot.getJSONObject("music_library").getJSONArray("tracks")
            var exportedSkip = -1L
            for (i in 0 until exportedTracks.length()) {
                val obj = exportedTracks.getJSONObject(i)
                if (obj.getString("id") == trackId) {
                    exportedSkip = obj.getLong("leadingSilenceMs")
                    break
                }
            }
            assertEquals(830L, exportedSkip)

            MusicLibraryStore.updateLeadingSilence(
                context = context,
                trackId = trackId,
                leadingSilenceMs = 120L,
                mode = SilenceUpdateMode.USER_EDIT
            )
            assertEquals(120L, MusicLibraryStore.leadingSilenceOf(trackId))

            assertTrue(BackupManager.importBackup(context, ByteArrayInputStream(backupBytes)))
            assertEquals(830L, MusicLibraryStore.leadingSilenceOf(trackId))

            val musicDir = PersistentStorageResolver.musicDir(context)
            val primaryFile = File(musicDir, "library.json")
            val backupFile = File(musicDir, "library.backup.json")
            assertTrue(backupFile.isFile)
            primaryFile.delete()
            assertFalse(primaryFile.exists())

            MusicLibraryStore.reloadFromStorage(context)
            assertEquals(830L, MusicLibraryStore.leadingSilenceOf(trackId))
        } finally {
            MusicLibraryStore.deleteTrack(context, trackId)
            audioFile.delete()
        }
    }

    private fun collectTextViews(view: View): List<TextView> {
        val out = ArrayList<TextView>()
        if (view is TextView) {
            out.add(view)
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                out.addAll(collectTextViews(view.getChildAt(i)))
            }
        }
        return out
    }

    private fun buildMinimalVorbisOgg(comments: List<String> = listOf("TITLE=Init")): ByteArray {
        val idPacket = ByteArray(30).apply {
            this[0] = 0x01
            "vorbis".toByteArray(Charsets.US_ASCII).copyInto(this, 1)
        }
        val commentPacket = buildCommentPacket(isOpus = false, vendor = "test", comments = comments)
        val setupPacket = ByteArray(16).apply {
            this[0] = 0x05
            "vorbis".toByteArray(Charsets.US_ASCII).copyInto(this, 1)
        }
        val audioPacket = ByteArray(16) { 0x22 }
        return buildOggStream(
            serial = 0x12345678,
            pages = listOf(
                Triple(0x02, 0L, idPacket),
                Triple(0x00, 0L, commentPacket),
                Triple(0x00, 0L, setupPacket),
                Triple(0x04, 1024L, audioPacket)
            )
        )
    }

    private fun buildCommentPacket(isOpus: Boolean, vendor: String, comments: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        if (isOpus) {
            out.write("OpusTags".toByteArray(Charsets.US_ASCII))
        } else {
            out.write(0x03)
            out.write("vorbis".toByteArray(Charsets.US_ASCII))
        }
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        out.write(intLe(vendorBytes.size))
        out.write(vendorBytes)
        out.write(intLe(comments.size))
        for (c in comments) {
            val cb = c.toByteArray(Charsets.UTF_8)
            out.write(intLe(cb.size))
            out.write(cb)
        }
        if (!isOpus) {
            out.write(0x01)
        }
        return out.toByteArray()
    }

    private fun buildOggStream(serial: Int, pages: List<Triple<Int, Long, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((seq, page) in pages.withIndex()) {
            val (headerType, granule, payload) = page
            val header = ByteArray(27 + 1 + payload.size)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            buf.put('O'.code.toByte())
            buf.put('g'.code.toByte())
            buf.put('g'.code.toByte())
            buf.put('S'.code.toByte())
            buf.put(0)
            buf.put(headerType.toByte())
            buf.putLong(granule)
            buf.putInt(serial)
            buf.putInt(seq)
            buf.putInt(0)
            buf.put(1)
            buf.put(payload.size.toByte())
            payload.copyInto(header, 28)
            out.write(header)
        }
        return out.toByteArray()
    }

    private fun intLe(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
}
