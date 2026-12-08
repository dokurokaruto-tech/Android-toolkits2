package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicJacketSeparationTest {

    @Test
    fun saveEditsWithNewCover_leavesOggBytesSizeMd5AndTimestampUntouched() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        MusicLibraryStore.ensureLoaded(context)

        val workDir = File(context.cacheDir, "test_jacket_edit").apply {
            deleteRecursively()
            mkdirs()
        }
        val oggFile = File(workDir, "immutable_song.ogg").apply {
            writeBytes(ByteArray(2048) { i -> ((i * 31) and 0xFF).toByte() })
            setLastModified(1_700_000_000_000L)
        }
        val sizeBefore = oggFile.length()
        val md5Before = md5Of(oggFile.readBytes())
        val mtimeBefore = oggFile.lastModified()

        val track = MusicTrack(
            id = "trk_immut_1",
            driveFileId = "drv_audio_1",
            title = "Immutable Song",
            artist = "Artist A",
            album = "Album A",
            durationMs = 180_000L,
            localPath = oggFile.absolutePath,
            artPath = null,
            driveFolderId = "f_music",
            artDriveFileId = "old_jacket_id",
            artMd5 = "old_md5"
        )
        MusicLibraryStore.upsertTrack(context, track)

        val jpegBytes = createSampleJpegBytes(Color.MAGENTA)
        val result = MusicTrackEditor.saveEdits(
            context = context,
            track = track,
            newTitle = "Immutable Song",
            newArtist = "Artist B",
            newAlbum = "Album B",
            newCoverRawBytes = jpegBytes
        )

        assertFalse("Cover edit must not rewrite or embed into .ogg", result.embeddedInAudio)
        assertEquals("OGG size must be untouched", sizeBefore, oggFile.length())
        assertEquals("OGG MD5 must be untouched", md5Before, md5Of(oggFile.readBytes()))
        assertEquals("OGG lastModified must be untouched", mtimeBefore, oggFile.lastModified())

        val savedArtPath = result.track.artPath
        assertNotNull("Standalone artPath must be created", savedArtPath)
        val savedArtFile = File(savedArtPath!!)
        assertTrue(savedArtFile.isFile && savedArtFile.length() > 0L)
        assertEquals(md5Of(savedArtFile.readBytes()), result.track.artMd5)
        assertNull("artDriveFileId must clear after cover replacement until uploaded", result.track.artDriveFileId)
    }

    @Test
    fun musicLibraryStore_persistsAndReloadsArtDriveFileIdAndArtMd5() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        MusicLibraryStore.ensureLoaded(context)

        val track = MusicTrack(
            id = "trk_persist_art",
            driveFileId = "drv_p1",
            title = "Persist Art Song",
            artist = "Artist",
            album = "Album",
            durationMs = 150_000L,
            localPath = "/tmp/p1.ogg",
            artPath = "/tmp/p1.jpg",
            thumbPath = "/tmp/p1_t.jpg",
            driveFolderId = "f1",
            artDriveFileId = "drv_jacket_abc",
            artMd5 = "0123456789abcdef0123456789abcdef"
        )
        MusicLibraryStore.upsertTrack(context, track)

        val reloaded = MusicLibraryStore.snapshot.value.tracks.first { it.id == "trk_persist_art" }
        assertEquals("drv_jacket_abc", reloaded.artDriveFileId)
        assertEquals("0123456789abcdef0123456789abcdef", reloaded.artMd5)

        MusicLibraryStore.updateTrackArtLinks(
            context = context,
            linksByTrackId = mapOf("trk_persist_art" to ("drv_jacket_xyz" to "fedcba9876543210")),
            triggerAutoBackup = false
        )
        val updated = MusicLibraryStore.snapshot.value.tracks.first { it.id == "trk_persist_art" }
        assertEquals("drv_jacket_xyz", updated.artDriveFileId)
        assertEquals("fedcba9876543210", updated.artMd5)
    }

    @Test
    fun applySelected_withCoverlessCloudOgg_preservesExistingLocalArtFilesAndLinks() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        MusicLibraryStore.ensureLoaded(context)

        val dir = File(context.cacheDir, "test_apply_keep_art").apply {
            deleteRecursively()
            mkdirs()
        }
        val localAudio = File(dir, "song.ogg").apply { writeBytes(ByteArray(256) { 1 }) }
        val localArt = File(dir, "song_art.jpg").apply { writeBytes(createSampleJpegBytes(Color.CYAN)) }
        val localThumb = File(dir, "song_thumb.jpg").apply { writeBytes(createSampleJpegBytes(Color.CYAN)) }

        val track = MusicTrack(
            id = "trk_keep_art",
            driveFileId = "drv_keep_audio",
            title = "Keep Art Track",
            artist = "Clean Artist",
            album = "Clean Album",
            durationMs = 200_000L,
            localPath = localAudio.absolutePath,
            artPath = localArt.absolutePath,
            thumbPath = localThumb.absolutePath,
            driveFolderId = "f_music",
            artDriveFileId = "drv_jacket_keep",
            artMd5 = "md5_keep_999"
        )
        MusicLibraryStore.upsertTrack(context, track)

        val cand = TrackDiffCandidate(
            track = track,
            remoteMeta = DriveFileMeta("drv_keep_audio", "Keep Art Track.ogg", "remote_md5", 512L),
            stagedAudioFile = null,
            stagedArtFile = null,
            stagedThumbFile = null,
            remoteExtracted = ExtractedTrackMeta("Keep Art Track", "Old", "Old", 200_000L, null, null),
            localArtWidth = 16,
            localArtHeight = 16,
            remoteArtWidth = 0,
            remoteArtHeight = 0,
            localFileSizeBytes = 256L,
            remoteFileSizeBytes = 512L,
            coverChanged = false,
            contentChanged = true,
            nameChanged = false,
            expectedDriveName = "Keep Art Track.ogg",
            changeReasons = listOf("ファイルサイズ差分")
        )

        val applied = MusicDriveDiffSync.applySelected(
            context = context,
            selected = listOf(cand),
            accessTokenOverride = "ya29.test",
            downloader = { _, _, destFile, onBytesRead ->
                val payload = ByteArray(512) { 0x55 }
                destFile.parentFile?.mkdirs()
                destFile.writeBytes(payload)
                onBytesRead(payload.size.toLong())
                destFile to "remote_md5"
            }
        )

        assertEquals(1, applied)
        assertTrue("Existing local art file must not be deleted", localArt.isFile)
        assertTrue("Existing local thumb file must not be deleted", localThumb.isFile)

        val saved = MusicLibraryStore.snapshot.value.tracks.first { it.id == "trk_keep_art" }
        assertEquals(localArt.absolutePath, saved.artPath)
        assertEquals(localThumb.absolutePath, saved.thumbPath)
        assertEquals("drv_jacket_keep", saved.artDriveFileId)
        assertEquals("md5_keep_999", saved.artMd5)
    }

    private fun createSampleJpegBytes(color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun md5Of(bytes: ByteArray): String {
        return MessageDigest.getInstance("MD5")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}
