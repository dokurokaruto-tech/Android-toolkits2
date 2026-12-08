package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicIntroSkipSyncAndBackupTest {

    @Test
    fun oggUpdateTags_roundTripsIntroSkipAndPreservesWhenUnset() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val oggFile = File(context.cacheDir, "intro_skip_vorbis_${System.nanoTime()}.ogg")
        try {
            oggFile.writeBytes(buildMinimalVorbisOgg())

            OggVorbisTagWriter.updateTags(
                oggFile = oggFile,
                title = "Star Song",
                artist = "Band",
                album = "Album",
                coverMode = CoverUpdateMode.KEEP,
                customMeta = OggCustomMeta(
                    loopEnabled = true,
                    loopStartMs = 1_000L,
                    loopEndMs = 9_500L,
                    tags = listOf("chill", "night"),
                    hasLoopTags = true,
                    hasCustomTags = true,
                    leadingSilenceMs = 470L,
                    hasLeadingSilenceTag = true
                )
            )

            val meta = OggVorbisTagWriter.readCustomMeta(oggFile)
            assertTrue(meta.hasLeadingSilenceTag)
            assertEquals(470L, meta.leadingSilenceMs)
            assertTrue(meta.hasLoopTags)
            assertEquals(1_000L, meta.loopStartMs)
            assertEquals(listOf("chill", "night"), meta.tags)

            // Updating title without intro-skip tag must preserve existing LUNARTUNE_INTRO_SKIP_MS.
            OggVorbisTagWriter.updateTags(
                oggFile = oggFile,
                title = "Star Song v2",
                artist = "Band",
                album = "Album",
                coverMode = CoverUpdateMode.KEEP,
                customMeta = null
            )
            val afterTitleEdit = OggVorbisTagWriter.readCustomMeta(oggFile)
            assertTrue(afterTitleEdit.hasLeadingSilenceTag)
            assertEquals(470L, afterTitleEdit.leadingSilenceMs)
        } finally {
            oggFile.delete()
        }
    }

    @Test
    fun oggUpdateIntroSkipTag_embedsOnceAndChangesBytesForDriveDiff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val oggFile = File(context.cacheDir, "intro_skip_opus_${System.nanoTime()}.ogg")
        try {
            oggFile.writeBytes(buildMinimalOpusOgg())
            val beforeBytes = oggFile.readBytes()

            val changedFirst = OggVorbisTagWriter.updateIntroSkipTag(oggFile, 620L)
            assertTrue(changedFirst)
            val afterBytes = oggFile.readBytes()
            assertFalse(beforeBytes.contentEquals(afterBytes))

            val meta = OggVorbisTagWriter.readCustomMeta(oggFile)
            assertTrue(meta.hasLeadingSilenceTag)
            assertEquals(620L, meta.leadingSilenceMs)

            // Re-applying identical value must be a no-op so file mtime/bytes stay stable.
            val changedSecond = OggVorbisTagWriter.updateIntroSkipTag(oggFile, 620L)
            assertFalse(changedSecond)
        } finally {
            oggFile.delete()
        }
    }

    @Test
    fun buildChangeReasons_includesIntroSkipReasonOnlyWhenDifferent() {
        val track = MusicTrack(
            id = "t1",
            driveFileId = "d1",
            title = "Track",
            artist = "Artist",
            album = "Album",
            durationMs = 120_000L,
            localPath = "/tmp/a.ogg",
            artPath = null,
            driveFolderId = null,
            leadingSilenceMs = 450L
        )
        val remoteMeta = ExtractedTrackMeta(
            title = "Track",
            artist = "Artist",
            album = "Album",
            durationMs = 120_000L,
            artPath = null,
            thumbPath = null
        )

        val diffFromNone = MusicDriveDiffSync.buildChangeReasons(
            localTrack = track,
            remoteMeta = remoteMeta,
            remoteCustom = OggCustomMeta(),
            localArtW = 0,
            localArtH = 0,
            remoteArtW = 0,
            remoteArtH = 0,
            coverChanged = false,
            localBytes = 1024L,
            remoteBytes = 1000L,
            localCustom = OggCustomMeta(leadingSilenceMs = 450L, hasLeadingSilenceTag = true)
        )
        assertTrue(diffFromNone.any { it.contains("イントロスキップ: 端末 0.45s ↔ クラウド なし") })

        val sameReasons = MusicDriveDiffSync.buildChangeReasons(
            localTrack = track,
            remoteMeta = remoteMeta,
            remoteCustom = OggCustomMeta(leadingSilenceMs = 450L, hasLeadingSilenceTag = true),
            localArtW = 0,
            localArtH = 0,
            remoteArtW = 0,
            remoteArtH = 0,
            coverChanged = false,
            localBytes = 1024L,
            remoteBytes = 1024L,
            localCustom = OggCustomMeta(leadingSilenceMs = 450L, hasLeadingSilenceTag = true)
        )
        assertFalse(sameReasons.any { it.contains("イントロスキップ") })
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

            // Export backup immediately (without waiting for async persist thread).
            val exportOut = ByteArrayOutputStream()
            assertTrue(BackupManager.exportBackup(context, exportOut))
            val backupBytes = exportOut.toByteArray()
            assertNotEquals(0, backupBytes.size)
            val exportedRoot = org.json.JSONObject(backupBytes.toString(Charsets.UTF_8))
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

            // Overwrite in-memory value, then import backup and confirm 830ms is restored.
            MusicLibraryStore.updateLeadingSilence(
                context = context,
                trackId = trackId,
                leadingSilenceMs = 120L,
                mode = SilenceUpdateMode.USER_EDIT
            )
            assertEquals(120L, MusicLibraryStore.leadingSilenceOf(trackId))

            assertTrue(BackupManager.importBackup(context, ByteArrayInputStream(backupBytes)))
            assertEquals(830L, MusicLibraryStore.leadingSilenceOf(trackId))

            // Delete primary library.json and verify fallback recovery from library.backup.json.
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

    private fun buildMinimalVorbisOgg(): ByteArray {
        val idPacket = ByteArray(30).apply {
            this[0] = 0x01
            "vorbis".toByteArray(Charsets.US_ASCII).copyInto(this, 1)
        }
        val commentPacket = buildCommentPacket(isOpus = false, vendor = "test", comments = listOf("TITLE=Init"))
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

    private fun buildMinimalOpusOgg(): ByteArray {
        val idPacket = ByteArray(19).apply {
            "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
            this[8] = 1
            this[9] = 2
        }
        val commentPacket = buildCommentPacket(isOpus = true, vendor = "test", comments = listOf("TITLE=OpusInit"))
        val audioPacket = ByteArray(16) { 0x33 }
        return buildOggStream(
            serial = 0x23456789,
            pages = listOf(
                Triple(0x02, 0L, idPacket),
                Triple(0x00, 0L, commentPacket),
                Triple(0x04, 960L, audioPacket)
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
