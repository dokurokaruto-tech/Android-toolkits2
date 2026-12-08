package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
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
import java.io.IOException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicSyncSafetyAndCleanupTest {

    @Test
    fun offlineDnsErrorDuringRemoteListing_abortsWithErrorAndNeverReturnsEmpty() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val result = MusicDriveDiffSync.fetchRemoteFolderMetas(
            context = context,
            gasUrl = "https://script.google.com/macros/s/test/exec",
            gasToken = "tok",
            folderIds = listOf("folder_music"),
            sessionExecutor = { block ->
                block(
                    DriveDirectSession(
                        accessToken = "ya29.valid",
                        folderIds = emptyMap(),
                        expiresAtMs = System.currentTimeMillis() + 3_600_000L
                    )
                )
            },
            folderLister = { _, _ ->
                throw UnknownHostException("Unable to resolve host \"www.googleapis.com\": No address associated with hostname")
            }
        )

        assertTrue("DNS/network error must fail instead of returning empty map", result.isFailure)
        val err = MusicDriveDiffSync.formatDriveErrorMessage(result.exceptionOrNull()!!)
        assertTrue("Error message must clearly report network failure: $err", err.contains("ネットワーク"))
    }

    @Test
    fun suspiciousEmptyRemote_blocksMassUploadWhenSyncedTracksExist() {
        val syncedLocalTracks = (1..12).map { i ->
            MusicTrack(
                id = "t_$i",
                driveFileId = "drv_$i",
                title = "Song $i",
                artist = "Artist",
                album = "Album",
                durationMs = 120_000L,
                localPath = "/local/t_$i.ogg",
                artPath = null,
                driveFolderId = "folder_music"
            )
        }
        val guardError = MusicDriveDiffSync.checkSuspiciousEmptyRemote(
            localTracks = syncedLocalTracks,
            remoteCount = 0
        )
        assertNotNull("Empty remote with >=10 local tracks including synced driveFileIds must be blocked", guardError)
        assertTrue(guardError!!.contains("0件"))

        // When remote is non-empty, guard allows normal diffing.
        assertNull(MusicDriveDiffSync.checkSuspiciousEmptyRemote(syncedLocalTracks, remoteCount = 5))

        // When local tracks have no driveFileId (brand new local-only library), allow upload.
        val unsyncedLocalTracks = syncedLocalTracks.map { it.copy(driveFileId = null) }
        assertNull(MusicDriveDiffSync.checkSuspiciousEmptyRemote(unsyncedLocalTracks, remoteCount = 0))
    }

    @Test
    fun expiredTokenWithinFiveMinutes_andHttp401AutoRefreshRetrySucceeds() = runBlocking {
        val now = 2_000_000L
        val url = "https://script.google.com/macros/s/retry_test/exec"
        val secret = "sec_retry"
        val fp = DriveSessionCachePolicy.fingerprint(url, secret)
        val almostExpired = DriveSessionCachePolicy.StoredSession(
            fingerprint = fp,
            session = DriveDirectSession(
                accessToken = "ya29.expiring",
                folderIds = emptyMap(),
                expiresAtMs = now + 4 * 60 * 1000L // 4 min left (< 5 min margin)
            )
        )
        assertEquals(
            "Token within 5 minutes of expiry must require synchronous refresh",
            SessionCacheState.EXPIRED,
            DriveSessionCachePolicy.evaluate(almostExpired, fp, now)
        )

        val context = ApplicationProvider.getApplicationContext<Context>()
        DriveSessionCache.invalidate(context)
        val seenTokens = ArrayList<String>()
        var fetchCalls = 0
        val prevFetcher = DriveSessionCache.sessionFetcher
        try {
            DriveSessionCache.sessionFetcher = { _, _ ->
                fetchCalls++
                val token = if (fetchCalls == 1) "ya29.stale_cached" else "ya29.fresh_refreshed"
                DriveDirectSession(
                    accessToken = token,
                    folderIds = emptyMap(),
                    expiresAtMs = System.currentTimeMillis() + 3_600_000L
                )
            }

            // Prime cache with first token, then simulate Drive returning HTTP 401 for it.
            val outcome = DriveSessionCache.withValidSession(context, url, secret) { session ->
                seenTokens.add(session.accessToken)
                if (session.accessToken == "ya29.stale_cached") {
                    throw IOException("Drive API メタデータ取得エラー (HTTP 401): Invalid Credentials")
                }
                "SYNC_OK"
            }

            assertEquals("SYNC_OK", outcome)
            assertEquals(listOf("ya29.stale_cached", "ya29.fresh_refreshed"), seenTokens)
            assertEquals(2, fetchCalls)

            // Double HTTP 401 must stop after 1 retry and report re-auth needed.
            var doubleFailAttempts = 0
            val thrown = runCatching {
                DriveSessionCache.withValidSession(context, url, secret) {
                    doubleFailAttempts++
                    throw IOException("Drive API 一覧取得エラー (HTTP 401): Unauthorized")
                }
            }.exceptionOrNull()
            assertNotNull(thrown)
            assertEquals(2, doubleFailAttempts)
            assertTrue(
                "Error must tell user re-auth is required: ${thrown?.message}",
                thrown!!.message.orEmpty().contains("再認証が必要")
            )
        } finally {
            DriveSessionCache.sessionFetcher = prevFetcher
            DriveSessionCache.invalidate(context)
        }
    }

    @Test
    fun removeIntroSkipTag_stripsOnlyIntroSkipPreservesOtherTagsCoverAudioAndJsonSilence() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        MusicLibraryStore.ensureLoaded(context)
        val trackId = "track_clean_ogg_${System.nanoTime()}"
        val oggFile = MusicLibraryStore.audioFileFor(context, trackId, "ogg")
        val audioPayload = ByteArray(24) { (0x30 + it).toByte() }
        val fakeCoverB64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo="

        try {
            oggFile.writeBytes(
                buildVorbisOggWithAudio(
                    comments = listOf(
                        "TITLE=Clean Me Song",
                        "ARTIST=Keep Artist",
                        "ALBUM=Keep Album",
                        "METADATA_BLOCK_PICTURE=$fakeCoverB64",
                        "LUNARTUNE_TAGS=chill,anime",
                        "LUNARTUNE_LOOP_ENABLED=1",
                        "LUNARTUNE_LOOP_START_MS=2000",
                        "LUNARTUNE_LOOP_END_MS=80000",
                        "LUNARTUNE_INTRO_SKIP_MS=640"
                    ),
                    audioPayload = audioPayload
                )
            )
            val beforeMd5 = MusicFileHashCache.getOrComputeMd5(context, oggFile)
            MusicLibraryStore.upsertTrack(
                context,
                MusicTrack(
                    id = trackId,
                    driveFileId = "drv_clean",
                    title = "Clean Me Song",
                    artist = "Keep Artist",
                    album = "Keep Album",
                    durationMs = 120_000L,
                    localPath = oggFile.absolutePath,
                    artPath = null,
                    driveFolderId = null,
                    leadingSilenceMs = 640L
                )
            )

            assertTrue(OggVorbisTagWriter.readCustomMeta(oggFile).hasLeadingSilenceTag)

            // Run library-wide cleaner.
            val cleanup = MusicOggTagCleaner.removeIntroSkipTagsFromLibrary(context)
            assertTrue("At least 1 OGG must be cleaned", cleanup.cleanedCount >= 1)
            assertEquals(0, cleanup.failedCount)

            // 1. LUNARTUNE_INTRO_SKIP_MS is gone, other custom meta preserved.
            val afterCustom = OggVorbisTagWriter.readCustomMeta(oggFile)
            assertFalse(afterCustom.hasLeadingSilenceTag)
            assertEquals(listOf("chill", "anime"), afterCustom.tags)
            assertTrue(afterCustom.loopEnabled)
            assertEquals(2_000L, afterCustom.loopStartMs)
            assertEquals(80_000L, afterCustom.loopEndMs)

            // 2. TITLE / ARTIST / ALBUM / METADATA_BLOCK_PICTURE / audio payload preserved verbatim.
            val rawAfter = oggFile.readBytes()
            val rawText = String(rawAfter, Charsets.ISO_8859_1)
            assertTrue(rawText.contains("TITLE=Clean Me Song"))
            assertTrue(rawText.contains("ARTIST=Keep Artist"))
            assertTrue(rawText.contains("ALBUM=Keep Album"))
            assertTrue(rawText.contains("METADATA_BLOCK_PICTURE=$fakeCoverB64"))
            assertFalse(rawText.contains("LUNARTUNE_INTRO_SKIP_MS"))
            assertArrayEquals(
                "Audio payload bytes must stay identical",
                audioPayload,
                rawAfter.copyOfRange(rawAfter.size - audioPayload.size, rawAfter.size)
            )

            // 3. JSON leadingSilenceMs is completely preserved.
            assertEquals(640L, MusicLibraryStore.leadingSilenceOf(trackId))

            // 4. MusicFileHashCache is updated to the new file MD5.
            val afterMd5 = MusicFileHashCache.computeFileMd5(oggFile)
            assertTrue(afterMd5.isNotEmpty() && afterMd5 != beforeMd5)
            assertEquals(afterMd5, MusicFileHashCache.getOrComputeMd5(context, oggFile))

            // 5. Running removeIntroSkipTag again when tag is absent returns false without touching file.
            oggFile.setLastModified(1_710_000_000_000L)
            val mtimeBefore = oggFile.lastModified()
            val bytesBefore = oggFile.readBytes()
            assertFalse(OggVorbisTagWriter.removeIntroSkipTag(oggFile))
            assertEquals(mtimeBefore, oggFile.lastModified())
            assertArrayEquals(bytesBefore, oggFile.readBytes())
        } finally {
            MusicLibraryStore.deleteTrack(context, trackId)
            oggFile.delete()
        }
    }

    private fun buildVorbisOggWithAudio(comments: List<String>, audioPayload: ByteArray): ByteArray {
        val idPacket = ByteArray(30).apply {
            this[0] = 0x01
            "vorbis".toByteArray(Charsets.US_ASCII).copyInto(this, 1)
        }
        val out = ByteArrayOutputStream()
        out.write(0x03)
        out.write("vorbis".toByteArray(Charsets.US_ASCII))
        val vendor = "test".toByteArray(Charsets.UTF_8)
        out.write(intLe(vendor.size))
        out.write(vendor)
        out.write(intLe(comments.size))
        for (c in comments) {
            val cb = c.toByteArray(Charsets.UTF_8)
            out.write(intLe(cb.size))
            out.write(cb)
        }
        out.write(0x01)
        val commentPacket = out.toByteArray()

        val setupPacket = ByteArray(16).apply {
            this[0] = 0x05
            "vorbis".toByteArray(Charsets.US_ASCII).copyInto(this, 1)
        }

        val pages = listOf(
            Triple(0x02, 0L, idPacket),
            Triple(0x00, 0L, commentPacket),
            Triple(0x00, 0L, setupPacket),
            Triple(0x04, 2048L, audioPayload)
        )
        val stream = ByteArrayOutputStream()
        for ((seq, page) in pages.withIndex()) {
            val (headerType, granule, payload) = page
            val segs = ByteArrayOutputStream()
            var remaining = payload.size
            while (remaining >= 255) {
                segs.write(255)
                remaining -= 255
            }
            segs.write(remaining)
            val segBytes = segs.toByteArray()

            val header = ByteArray(27 + segBytes.size + payload.size)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            buf.put('O'.code.toByte())
            buf.put('g'.code.toByte())
            buf.put('g'.code.toByte())
            buf.put('S'.code.toByte())
            buf.put(0)
            buf.put(headerType.toByte())
            buf.putLong(granule)
            buf.putInt(0x11223344)
            buf.putInt(seq)
            buf.putInt(0)
            buf.put(segBytes.size.toByte())
            segBytes.copyInto(header, 27)
            payload.copyInto(header, 27 + segBytes.size)
            stream.write(header)
        }
        return stream.toByteArray()
    }

    private fun intLe(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
}
