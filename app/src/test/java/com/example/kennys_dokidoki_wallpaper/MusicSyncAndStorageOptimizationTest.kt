package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicSyncAndStorageOptimizationTest {

    @Test
    fun scheduleAutoBackupIfEnabled_doesNotLaunchFullVaultMediaWorker() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prevFetcher = DriveSessionCache.sessionFetcher
        val gate = CompletableDeferred<DriveDirectSession>()
        try {
            DriveBackupSync.setAutoBackupMode(context, DriveAutoBackupMode.DISABLED)
            MusicLibraryStore.saveDriveSyncConfig(
                context,
                "https://script.google.com/macros/s/test_opt/exec",
                "secret_token"
            )
            context.getSharedPreferences("drive_backup_sync_prefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("auto_backup_enabled", true)
                .apply()

            DriveSessionCache.invalidate(context)
            DriveSessionCache.sessionFetcher = { _, _ -> gate.await() }

            DriveBackupSync.scheduleAutoBackupIfEnabled(context)

            val summary = DriveBackupSync.getStatusSummary(context)
            assertFalse(
                "Metadata auto-backup must not launch background fullVaultBackupNow media worker",
                summary.backgroundSyncRunning
            )
        } finally {
            gate.cancel()
            DriveBackupSync.setAutoBackupMode(context, DriveAutoBackupMode.DISABLED)
            DriveSessionCache.sessionFetcher = prevFetcher
            DriveSessionCache.invalidate(context)
        }
    }

    @Test
    fun fileHashCache_ensureLoadedPrunesDeletedFilesFromDisk() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.cacheDir, "hash_prune_test_${System.nanoTime()}").apply { mkdirs() }
        val keepFile = File(dir, "keep.ogg").apply { writeBytes(ByteArray(64) { 1 }) }
        val goneFile = File(dir, "gone.ogg").apply { writeBytes(ByteArray(64) { 2 }) }
        try {
            MusicFileHashCache.getOrComputeMd5(context, keepFile)
            MusicFileHashCache.getOrComputeMd5(context, goneFile)
            MusicFileHashCache.flushIfDirty(context)

            assertTrue(goneFile.delete())

            val musicDir = PersistentStorageResolver.musicDir(context)
            val cacheFile = File(musicDir, "md5_cache.json")
            val beforeMap = MusicFileHashCache.decode(AtomicFiles.readUtf8(cacheFile).orEmpty())
            assertTrue(beforeMap.containsKey(keepFile.absolutePath))
            assertTrue(beforeMap.containsKey(goneFile.absolutePath))

            MusicFileHashCache.recordFileHash(context, keepFile)
            val afterMap = MusicFileHashCache.decode(AtomicFiles.readUtf8(cacheFile).orEmpty())
            assertTrue(afterMap.containsKey(keepFile.absolutePath))
            assertFalse(
                "Deleted file path must be pruned from md5_cache.json",
                afterMap.containsKey(goneFile.absolutePath)
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun upsertMusicJson_cachesMusicFolderIdAndReadsModifiedTimeFromWriteResponse() = runBlocking {
        GoogleDriveClient.invalidateFolderCache()
        val getCount = AtomicInteger(0)
        val overwriteCount = AtomicInteger(0)

        val fakeGet: (String, String) -> JSONObject = { _, url ->
            getCount.incrementAndGet()
            when {
                url.contains("diary_media_1?fields=parents") ->
                    JSONObject().put("parents", JSONArray().put("diary_folder_1"))
                url.contains("diary_folder_1?fields=parents") ->
                    JSONObject().put("parents", JSONArray().put("user_data_1"))
                url.contains("name+%3D+%27music%27") ->
                    JSONObject().put("files", JSONArray().put(JSONObject().put("id", "music_folder_1")))
                else ->
                    JSONObject().put(
                        "files",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "tags_file_1")
                                .put("modifiedTime", "2026-01-01T00:00:00Z")
                        )
                    )
            }
        }
        val fakeOverwrite: (String, String, String, String, ByteArray) -> JSONObject = { _, fileId, name, _, _ ->
            overwriteCount.incrementAndGet()
            JSONObject()
                .put("id", fileId)
                .put("name", name)
                .put("modifiedTime", "2026-01-02T03:04:05Z")
        }

        // 1回目（コールド）: 親辿り3 GET + ファイル検索1 GET + 上書き1 PATCH = 合計 5 通信
        val first = GoogleDriveClient.upsertMusicJsonWithOps(
            accessToken = "ya29.tok",
            diaryMediaFolderId = "diary_media_1",
            fileName = "music_tags_pc.json",
            jsonText = "{\"v\":1}",
            getJson = fakeGet,
            overwriteJson = fakeOverwrite
        )
        assertNotNull(first)
        assertEquals("tags_file_1", first!!.fileId)
        assertEquals(java.time.Instant.parse("2026-01-02T03:04:05Z").toEpochMilli(), first.modifiedTimeMs)
        assertEquals(4, getCount.get())
        assertEquals(1, overwriteCount.get())

        // 2回目（ウォーム）: フォルダキャッシュヒットにより ファイル検索1 GET + 上書き1 PATCH = 合計 2 通信
        getCount.set(0)
        val second = GoogleDriveClient.upsertMusicJsonWithOps(
            accessToken = "ya29.tok",
            diaryMediaFolderId = "diary_media_1",
            fileName = "music_tags_pc.json",
            jsonText = "{\"v\":2}",
            getJson = fakeGet,
            overwriteJson = fakeOverwrite
        )
        assertNotNull(second)
        assertEquals(1, getCount.get())
        assertEquals(2, overwriteCount.get())

        // キャッシュ破棄後は再びフォルダ解決が走る
        GoogleDriveClient.invalidateFolderCache()
        getCount.set(0)
        GoogleDriveClient.upsertMusicJsonWithOps(
            accessToken = "ya29.tok",
            diaryMediaFolderId = "diary_media_1",
            fileName = "music_tags_pc.json",
            jsonText = "{\"v\":3}",
            getJson = fakeGet,
            overwriteJson = fakeOverwrite
        )
        assertEquals(4, getCount.get())
    }

    @Test
    fun libraryStore_debouncesRapidUpdatesIntoSingleDiskWrite() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        MusicLibraryStore.ensureLoaded(context)
        MusicLibraryStore.flushPersistNow()

        val trackId = "debounce_track_${System.nanoTime()}"
        val audioFile = MusicLibraryStore.audioFileFor(context, trackId, "ogg").apply {
            writeBytes(ByteArray(64) { 7 })
        }
        try {
            MusicLibraryStore.upsertTrack(
                context,
                MusicTrack(
                    id = trackId,
                    driveFileId = null,
                    title = "Debounce Song",
                    artist = "Artist",
                    album = "Album",
                    durationMs = 60_000L,
                    localPath = audioFile.absolutePath,
                    artPath = null,
                    driveFolderId = null,
                    leadingSilenceMs = 0L
                )
            )
            MusicLibraryStore.flushPersistNow()
            val writesBefore = MusicLibraryStore.persistWriteCountForTest()

            for (step in 1..10) {
                MusicLibraryStore.updateLeadingSilence(
                    context = context,
                    trackId = trackId,
                    leadingSilenceMs = step * 100L,
                    mode = SilenceUpdateMode.AUTO_DETECT
                )
            }

            // メモリ上の export は即時最新値を返す
            val exported = MusicLibraryStore.exportLibraryJsonOrNull(context).orEmpty()
            assertTrue(exported.contains("\"leadingSilenceMs\":1000"))

            MusicLibraryStore.flushPersistNow()
            val writesDelta = MusicLibraryStore.persistWriteCountForTest() - writesBefore
            assertEquals("10 rapid updates must coalesce into 1 disk write", 1, writesDelta)
        } finally {
            MusicLibraryStore.deleteTrack(context, trackId)
            MusicLibraryStore.flushPersistNow()
            audioFile.delete()
        }
    }

    @Test
    fun writeFileWithProgress_streamsExactBytesInChunks() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val totalSize = 180 * 1024
        val source = ByteArray(totalSize) { i -> ((i * 31) % 251).toByte() }
        val tmpFile = File(context.cacheDir, "stream_upload_${System.nanoTime()}.bin").apply {
            writeBytes(source)
        }
        try {
            val out = ByteArrayOutputStream()
            val chunks = ArrayList<Long>()
            GoogleDriveClient.writeFileWithProgress(out, tmpFile) { delta ->
                chunks.add(delta)
            }
            assertArrayEquals(source, out.toByteArray())
            assertEquals(listOf(65536L, 65536L, 53248L), chunks)
            assertEquals(totalSize.toLong(), chunks.sum())
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun withRetryableSession_recoversFrom429And401AndFailsFastOn404() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val url = "https://script.google.com/macros/s/retryable_test/exec"
        val secret = "sec_retryable"
        val prevFetcher = DriveSessionCache.sessionFetcher
        DriveSessionCache.invalidate(context)
        try {
            var tokenSeq = 0
            DriveSessionCache.sessionFetcher = { _, _ ->
                tokenSeq++
                DriveDirectSession(
                    accessToken = "ya29.tok_$tokenSeq",
                    folderIds = emptyMap(),
                    expiresAtMs = System.currentTimeMillis() + 3_600_000L
                )
            }

            // 429 -> バックオフ -> 401 -> トークン更新 -> 成功
            val delays = ArrayList<Long>()
            var calls = 0
            val result = DriveSessionCache.withRetryableSession(
                context = context,
                webAppUrl = url,
                token = secret,
                delayFn = { delays.add(it) }
            ) { session ->
                calls++
                when (calls) {
                    1 -> throw IOException("Drive API error (HTTP 429): Rate limit")
                    2 -> throw IOException("Drive API error (HTTP 401): Invalid Credentials")
                    else -> "OK:${session.accessToken}"
                }
            }
            assertEquals("OK:ya29.tok_2", result)
            assertEquals(listOf(1_000L), delays)
            assertEquals(2, tokenSeq)

            // 404 はリトライせず 1 回で即失敗する
            var notFoundCalls = 0
            val err = runCatching {
                DriveSessionCache.withRetryableSession(
                    context = context,
                    webAppUrl = url,
                    token = secret,
                    delayFn = { delays.add(it) }
                ) {
                    notFoundCalls++
                    throw IOException("Drive API error (HTTP 404): Not Found")
                }
            }.exceptionOrNull()
            assertNotNull(err)
            assertEquals(1, notFoundCalls)
        } finally {
            DriveSessionCache.sessionFetcher = prevFetcher
            DriveSessionCache.invalidate(context)
        }
    }

    @Test
    fun clearStage_preservesActiveProtectedStageDirAndDeletesStaleDir() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val activeDir = MusicDriveDiffSync.createSessionStageDir(context, "scan_active")
        val staleDir = MusicDriveDiffSync.createSessionStageDir(context, "scan_stale")
        val activeFile = File(activeDir, "t1.ogg").apply { writeBytes(ByteArray(32) { 9 }) }
        val staleFile = File(staleDir, "old.ogg").apply { writeBytes(ByteArray(32) { 8 }) }

        MusicDriveDiffSync.retainStageDir(activeDir)
        try {
            MusicDriveDiffSync.clearStage(context)
            assertTrue("Protected stage file must survive clearStage", activeFile.isFile)
            assertFalse("Unprotected stale stage dir must be deleted", staleFile.exists())
        } finally {
            MusicDriveDiffSync.releaseStageDir(activeDir)
            MusicDriveDiffSync.clearStage(context)
        }
        assertFalse("Released stage dir must be deleted on subsequent clearStage", activeDir.exists())
    }

    @Test
    fun applyJacketUpdates_runsInParallelAndCommitsBatchIsolatingFailures() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        MusicLibraryStore.ensureLoaded(context)
        val tmpDir = File(context.cacheDir, "jacket_parallel_${System.nanoTime()}").apply { mkdirs() }
        val validJpeg = createTinyJpegBytes()

        val tracks = (1..4).map { i ->
            val audio = File(tmpDir, "j_$i.ogg").apply { writeBytes(ByteArray(32) { i.toByte() }) }
            MusicTrack(
                id = "jtrk_$i",
                driveFileId = "drv_j_$i",
                title = "Jacket Song $i",
                artist = "Artist",
                album = "Album",
                durationMs = 120_000L,
                localPath = audio.absolutePath,
                artPath = null,
                driveFolderId = "folder_music"
            )
        }
        MusicLibraryStore.upsertTracksBatch(context, tracks, triggerAutoBackup = false)

        val candidates = tracks.mapIndexed { idx, track ->
            val jacketId = "jdrv_${idx + 1}"
            TrackDiffCandidate(
                track = track,
                remoteMeta = DriveFileMeta(track.driveFileId!!, "${track.title}.ogg", "md5", 32L),
                stagedAudioFile = null,
                stagedArtFile = null,
                stagedThumbFile = null,
                remoteExtracted = ExtractedTrackMeta(track.title, track.artist, track.album, track.durationMs, null, null),
                localArtWidth = 0,
                localArtHeight = 0,
                remoteArtWidth = 8,
                remoteArtHeight = 8,
                localFileSizeBytes = 32L,
                remoteFileSizeBytes = validJpeg.size.toLong(),
                coverChanged = true,
                contentChanged = false,
                nameChanged = false,
                expectedDriveName = "${track.title}.ogg",
                changeReasons = listOf("ジャケット追加"),
                remoteJacketFile = DriveFileMeta(jacketId, "${track.title}.jpg", "jmd5_${idx + 1}", validJpeg.size.toLong())
            )
        }

        val activeCount = AtomicInteger(0)
        val peakParallel = AtomicInteger(0)
        try {
            val (updated, failed) = MusicDriveDiffSync.applyJacketUpdates(
                context = context,
                updates = candidates,
                jacketDownloader = { meta, destFile, onBytesRead ->
                    val current = activeCount.incrementAndGet()
                    peakParallel.updateAndGet { prev -> maxOf(prev, current) }
                    try {
                        delay(80L)
                        if (meta.id == "jdrv_3") {
                            return@applyJacketUpdates false
                        }
                        destFile.parentFile?.mkdirs()
                        destFile.writeBytes(validJpeg)
                        onBytesRead(validJpeg.size.toLong())
                        true
                    } finally {
                        activeCount.decrementAndGet()
                    }
                }
            )

            assertEquals(3, updated)
            assertEquals(1, failed)
            assertTrue("Jacket downloads must run in parallel (peak=${peakParallel.get()})", peakParallel.get() >= 2)

            val snap = MusicLibraryStore.snapshot.value.tracks.associateBy { it.id }
            assertEquals("jdrv_1", snap["jtrk_1"]?.artDriveFileId)
            assertEquals("jmd5_1", snap["jtrk_1"]?.artMd5)
            assertNotNull(snap["jtrk_2"]?.artPath)
            assertEquals(null, snap["jtrk_3"]?.artDriveFileId)
            assertEquals("jdrv_4", snap["jtrk_4"]?.artDriveFileId)
        } finally {
            tracks.forEach { MusicLibraryStore.deleteTrack(context, it.id) }
            MusicLibraryStore.flushPersistNow()
            tmpDir.deleteRecursively()
        }
    }

    private fun createTinyJpegBytes(): ByteArray {
        val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        bmp.recycle()
        return out.toByteArray()
    }
}
