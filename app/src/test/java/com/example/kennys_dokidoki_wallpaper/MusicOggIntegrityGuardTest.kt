package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest

class MusicOggIntegrityGuardTest {

    @Test
    fun isValidOggAudioFile_acceptsValidVorbisAndOpus() {
        val dir = Files.createTempDirectory("ogg_guard_valid").toFile()
        try {
            val vorbis = File(dir, "valid_vorbis.ogg").apply {
                writeBytes(buildMinimalVorbisOgg())
            }
            val opus = File(dir, "valid_opus.ogg").apply {
                writeBytes(buildMinimalOpusOgg())
            }

            assertNull(OggVorbisTagWriter.validateOggAudioFile(vorbis))
            assertTrue(OggVorbisTagWriter.isValidOggAudioFile(vorbis))
            assertTrue(OggVorbisTagWriter.isValidAudioFileForSync(vorbis))

            assertNull(OggVorbisTagWriter.validateOggAudioFile(opus))
            assertTrue(OggVorbisTagWriter.isValidOggAudioFile(opus))
            assertTrue(OggVorbisTagWriter.isValidAudioFileForSync(opus))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun isValidOggAudioFile_rejectsCorrupted32KbHeaderWithTrailingOggPages() {
        val dir = Files.createTempDirectory("ogg_guard_corrupt").toFile()
        try {
            val validBytes = buildMinimalVorbisOgg()
            val garbagePrefix = ByteArray(32 * 1024) { idx -> ((idx * 37 + 13) and 0xFF).toByte() }
            val corrupted = File(dir, "corrupted.ogg").apply {
                writeBytes(garbagePrefix + validBytes)
            }

            assertNotNull(OggVorbisTagWriter.validateOggAudioFile(corrupted))
            assertFalse(OggVorbisTagWriter.isValidOggAudioFile(corrupted))
            assertFalse(OggVorbisTagWriter.isValidAudioFileForSync(corrupted))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun isValidOggAudioFile_rejectsEmptyAndHtmlErrorPayloads() {
        val dir = Files.createTempDirectory("ogg_guard_invalid").toFile()
        try {
            val empty = File(dir, "empty.ogg").apply { writeBytes(ByteArray(0)) }
            val html = File(dir, "error.ogg").apply {
                writeBytes("<html><body>403 Forbidden - Drive quota exceeded</body></html>".repeat(4).toByteArray())
            }

            assertFalse(OggVorbisTagWriter.isValidOggAudioFile(empty))
            assertFalse(OggVorbisTagWriter.isValidOggAudioFile(html))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun commitVerifiedTempFile_rejectsMismatchesAndPreservesExistingDest() {
        val dir = Files.createTempDirectory("drive_commit_guard").toFile()
        try {
            val originalContent = buildMinimalVorbisOgg()
            val dest = File(dir, "track.ogg").apply { writeBytes(originalContent) }
            val badPayload = ByteArray(128) { 0x5A.toByte() }
            val badMd5 = md5Hex(badPayload)

            // 1. Size mismatch -> throws, preserves dest, deletes partFile
            val partSize = File(dir, "track.ogg.size.part").apply { writeBytes(badPayload) }
            try {
                GoogleDriveClient.commitVerifiedTempFile(
                    partFile = partSize,
                    destFile = dest,
                    copiedBytes = badPayload.size.toLong(),
                    actualMd5Hex = badMd5,
                    expectedSizeBytes = 999L
                )
                fail("Expected IOException on size mismatch")
            } catch (_: IOException) {
                // expected
            }
            assertFalse(partSize.exists())
            assertArrayEquals(originalContent, dest.readBytes())

            // 2. MD5 mismatch -> throws, preserves dest, deletes partFile
            val partMd5 = File(dir, "track.ogg.md5.part").apply { writeBytes(badPayload) }
            try {
                GoogleDriveClient.commitVerifiedTempFile(
                    partFile = partMd5,
                    destFile = dest,
                    copiedBytes = badPayload.size.toLong(),
                    actualMd5Hex = badMd5,
                    expectedMd5 = "00000000000000000000000000000000"
                )
                fail("Expected IOException on MD5 mismatch")
            } catch (_: IOException) {
                // expected
            }
            assertFalse(partMd5.exists())
            assertArrayEquals(originalContent, dest.readBytes())

            // 3. Validator failure (corrupted OGG) -> throws, preserves dest, deletes partFile
            val partValidator = File(dir, "track.ogg.val.part").apply { writeBytes(badPayload) }
            try {
                GoogleDriveClient.commitVerifiedTempFile(
                    partFile = partValidator,
                    destFile = dest,
                    copiedBytes = badPayload.size.toLong(),
                    actualMd5Hex = badMd5,
                    expectedMd5 = badMd5,
                    expectedSizeBytes = badPayload.size.toLong(),
                    validateBeforeCommit = { OggVorbisTagWriter.isValidAudioFileForSync(it, dest.name) }
                )
                fail("Expected IOException on validator failure")
            } catch (_: IOException) {
                // expected
            }
            assertFalse(partValidator.exists())
            assertArrayEquals(originalContent, dest.readBytes())

            // 4. All checks pass -> atomically replaces dest
            val newValid = buildMinimalOpusOgg()
            val newMd5 = md5Hex(newValid)
            val partOk = File(dir, "track.ogg.ok.part").apply { writeBytes(newValid) }
            GoogleDriveClient.commitVerifiedTempFile(
                partFile = partOk,
                destFile = dest,
                copiedBytes = newValid.size.toLong(),
                actualMd5Hex = newMd5,
                expectedMd5 = newMd5,
                expectedSizeBytes = newValid.size.toLong(),
                validateBeforeCommit = { OggVorbisTagWriter.isValidAudioFileForSync(it, dest.name) }
            )
            assertFalse(partOk.exists())
            assertArrayEquals(newValid, dest.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun buildUnifiedItems_forcesDriveToPhoneWhenLocalOggIsCorruptedEvenIfLocalIsNewer() {
        val dir = Files.createTempDirectory("sync_plan_corrupt").toFile()
        try {
            val corruptedLocal = File(dir, "broken.ogg").apply {
                writeBytes(ByteArray(32 * 1024) { 0x7F.toByte() } + buildMinimalVorbisOgg())
            }
            val validLocal = File(dir, "healthy.ogg").apply {
                writeBytes(buildMinimalVorbisOgg())
            }

            val brokenCand = makeContentCandidate("t_broken", corruptedLocal, localModMs = 2_000_000L, remoteModMs = 1_000_000L)
            val healthyCand = makeContentCandidate("t_healthy", validLocal, localModMs = 2_000_000L, remoteModMs = 1_000_000L)

            val items = MusicDriveDiffSync.buildUnifiedItems(
                DiffScanResult(
                    checkedTrackCount = 2,
                    candidates = listOf(brokenCand, healthyCand)
                )
            )

            assertEquals(SyncAction.DRIVE_TO_PHONE, items[0].action)
            assertEquals(SyncAction.PHONE_TO_DRIVE, items[1].action)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun makeContentCandidate(
        id: String,
        localFile: File,
        localModMs: Long,
        remoteModMs: Long
    ): TrackDiffCandidate {
        val track = MusicTrack(
            id = id,
            driveFileId = "drv_$id",
            title = id,
            artist = "Artist",
            album = "Album",
            durationMs = 180_000L,
            localPath = localFile.absolutePath,
            artPath = null,
            driveFolderId = null
        )
        val remote = DriveFileMeta(
            id = "drv_$id",
            name = "$id.ogg",
            md5Checksum = "remote_md5",
            sizeBytes = localFile.length(),
            modifiedTimeMs = remoteModMs
        )
        return TrackDiffCandidate(
            track = track,
            remoteMeta = remote,
            stagedAudioFile = null,
            stagedArtFile = null,
            stagedThumbFile = null,
            remoteExtracted = ExtractedTrackMeta(track.title, track.artist, track.album, track.durationMs, null, null),
            localArtWidth = 0,
            localArtHeight = 0,
            remoteArtWidth = 0,
            remoteArtHeight = 0,
            localFileSizeBytes = localFile.length(),
            remoteFileSizeBytes = localFile.length(),
            localModifiedMs = localModMs,
            remoteModifiedMs = remoteModMs,
            coverChanged = false,
            contentChanged = true,
            nameChanged = false,
            expectedDriveName = "$id.ogg",
            changeReasons = listOf("ファイル内容に差分あり")
        )
    }

    private fun buildMinimalVorbisOgg(): ByteArray {
        val idPacket = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x01.toByte())
            put("vorbis".toByteArray(Charsets.US_ASCII))
            putInt(0) // version
            put(2.toByte()) // channels
            putInt(44100) // sample rate
            putInt(0); putInt(192000); putInt(0)
            put(0xB8.toByte())
            put(1.toByte())
        }.array()
        val commentPacket = ByteArrayOutputStream().apply {
            write(0x03)
            write("vorbis".toByteArray(Charsets.US_ASCII))
            val vendor = "test".toByteArray(Charsets.UTF_8)
            write(intLe(vendor.size))
            write(vendor)
            write(intLe(0))
            write(0x01)
        }.toByteArray()
        val setupPacket = byteArrayOf(0x05) + "vorbis".toByteArray(Charsets.US_ASCII) + ByteArray(16)
        return ByteArrayOutputStream().apply {
            write(makeOggPage(0x02, 0L, 12345, 0, idPacket))
            write(makeOggPage(0x00, 0L, 12345, 1, commentPacket))
            write(makeOggPage(0x04, 1024L, 12345, 2, setupPacket))
        }.toByteArray()
    }

    private fun buildMinimalOpusOgg(): ByteArray {
        val headPacket = "OpusHead".toByteArray(Charsets.US_ASCII) + ByteArray(11)
        val tagsPacket = ByteArrayOutputStream().apply {
            write("OpusTags".toByteArray(Charsets.US_ASCII))
            val vendor = "test".toByteArray(Charsets.UTF_8)
            write(intLe(vendor.size))
            write(vendor)
            write(intLe(0))
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            write(makeOggPage(0x02, 0L, 67890, 0, headPacket))
            write(makeOggPage(0x04, 0L, 67890, 1, tagsPacket))
        }.toByteArray()
    }

    private fun makeOggPage(headerType: Int, granule: Long, serial: Int, seq: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("OggS".toByteArray(Charsets.US_ASCII))
        out.write(0)
        out.write(headerType)
        out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(granule).array())
        out.write(intLe(serial))
        out.write(intLe(seq))
        out.write(ByteArray(4)) // crc placeholder
        out.write(1)
        out.write(payload.size)
        out.write(payload)
        return out.toByteArray()
    }

    private fun intLe(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
}
