package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicStep3And4ArchitectureTest {

    @After
    fun tearDown() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        MusicPlayerController.stop()
        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ALL)
        MusicDriveDiffSync.cancelBackgroundSync(ctx)
        DriveSessionCache.invalidate(ctx)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun track(
        id: String,
        file: File,
        durationMs: Long = 180_000L,
        leadingSilenceMs: Long = 0L,
        loopEnabled: Boolean = false,
        loopStartMs: Long = 0L,
        loopEndMs: Long = 0L
    ): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = "drv_$id",
            title = "Title $id",
            artist = "Artist $id",
            album = "Album $id",
            durationMs = durationMs,
            localPath = file.absolutePath,
            artPath = null,
            driveFolderId = null,
            loopEnabled = loopEnabled,
            loopStartMs = loopStartMs,
            loopEndMs = loopEndMs,
            leadingSilenceMs = leadingSilenceMs
        )
    }

    @Test
    fun secureSecretStore_encryptsWithRandomIvAndMigratesLegacyPlaintext() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_secure_secrets", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val c1 = SecureSecretStore.encrypt(context, "top-secret-token")
        val c2 = SecureSecretStore.encrypt(context, "top-secret-token")
        assertTrue(SecureSecretStore.isEncryptedValue(c1))
        assertTrue(SecureSecretStore.isEncryptedValue(c2))
        assertNotEquals("Each encryption must use a fresh random IV", c1, c2)
        assertEquals("top-secret-token", SecureSecretStore.decrypt(context, c1))
        assertEquals("top-secret-token", SecureSecretStore.decrypt(context, c2))

        // Legacy plaintext stored directly in SharedPreferences must migrate transparently on read
        prefs.edit().putString("legacy_key", "old-plain-token").commit()
        val readBack = SecureSecretStore.readSecret(context, prefs, "legacy_key")
        assertEquals("old-plain-token", readBack)
        val rawAfterMigration = prefs.getString("legacy_key", "").orEmpty()
        assertTrue(
            "Legacy plaintext must be re-saved encrypted after first read",
            SecureSecretStore.isEncryptedValue(rawAfterMigration)
        )
        assertFalse(rawAfterMigration.contains("old-plain-token"))
    }

    @Test
    fun driveCredentialsAndSessionCache_neverStoreTokensInPlaintext() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prevFetcher = DriveSessionCache.sessionFetcher
        try {
            MusicLibraryStore.saveDriveSyncConfig(
                context = context,
                webAppUrl = "https://example.invalid/gas",
                token = "my-gas-secret-999",
                persistToExternal = false
            )
            val syncPrefs = context.getSharedPreferences("music_drive_sync_prefs", Context.MODE_PRIVATE)
            val rawStoredToken = syncPrefs.getString("gas_secret_token", "").orEmpty()
            assertTrue(SecureSecretStore.isEncryptedValue(rawStoredToken))
            assertFalse(rawStoredToken.contains("my-gas-secret-999"))

            val (loadedUrl, loadedToken) = MusicLibraryStore.loadDriveSyncConfigRaw(context)
            assertEquals("https://example.invalid/gas", loadedUrl)
            assertEquals("my-gas-secret-999", loadedToken)

            DriveSessionCache.invalidate(context)
            DriveSessionCache.sessionFetcher = { _, _ ->
                DriveDirectSession(
                    accessToken = "ya29.super-secret-oauth-token",
                    folderId = "folder_1",
                    expiresAtMs = System.currentTimeMillis() + 3_600_000L
                )
            }
            val session = DriveSessionCache.acquire(context, loadedUrl, loadedToken)
            assertEquals("ya29.super-secret-oauth-token", session.accessToken)

            val sessionPrefs = context.getSharedPreferences("drive_session_cache_prefs", Context.MODE_PRIVATE)
            val rawSession = sessionPrefs.getString("stored_direct_session_v1", "").orEmpty()
            assertTrue(SecureSecretStore.isEncryptedValue(rawSession))
            assertFalse(rawSession.contains("ya29.super-secret-oauth-token"))
        } finally {
            DriveSessionCache.sessionFetcher = prevFetcher
            DriveSessionCache.invalidate(context)
        }
    }

    @Test
    fun musicSyncForegroundService_buildsProgressNotificationAndSupportsCancel() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val state = MusicSyncSessionState(
            running = true,
            progressMessage = "3 / 10 曲を送信中...",
            telemetry = SyncProgressSnapshot(
                running = true,
                phaseTitle = "音声ファイルをアップロード中...",
                detailMessage = "3 / 10 曲を送信中...",
                totalTasks = 10,
                completedTasks = 3
            )
        )
        val notification = MusicSyncForegroundService.buildSyncNotification(context, state)
        assertNotNull(notification)
        assertEquals(1, notification.actions?.size ?: 0)
        assertEquals("キャンセル", notification.actions?.firstOrNull()?.title?.toString())

        // Verify startBackgroundSync starts MusicSyncForegroundService and cancelBackgroundSync stops it cleanly
        val prevFetcher = DriveSessionCache.sessionFetcher
        val gate = CompletableDeferred<DriveDirectSession>()
        try {
            MusicLibraryStore.saveDriveSyncConfig(
                context,
                "https://example.invalid/gas",
                "tok-sync-fgs",
                persistToExternal = false
            )
            DriveSessionCache.invalidate(context)
            DriveSessionCache.sessionFetcher = { _, _ -> gate.await() }

            val item = UnifiedSyncItem(
                kind = SyncItemKind.DRIVE_ONLY,
                driveOnlyFile = DriveFileMeta(id = "f1", name = "song.ogg", md5Checksum = "abc", sizeBytes = 1024L),
                action = SyncAction.CLOUD_TO_PHONE
            )
            val started = MusicDriveDiffSync.startBackgroundSync(
                context = context,
                items = listOf(item),
                targetFolderId = "folder_music",
                activeTagDiff = null
            )
            assertTrue(started)
            assertTrue(MusicDriveDiffSync.isSyncRunning())

            MusicDriveDiffSync.cancelBackgroundSync(context)
            assertFalse(MusicDriveDiffSync.isSyncRunning())
            assertEquals("同期をキャンセルしました", MusicDriveDiffSync.consumeCompletedSummary())
        } finally {
            gate.cancel()
            DriveSessionCache.sessionFetcher = prevFetcher
        }
    }

    @Test
    fun memoryPool_doesNotCopyAudioBytesIntoJavaHeap() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_zero_ram_${System.nanoTime()}").apply { mkdirs() }
        val file = File(tmpDir, "big.ogg").apply { writeBytes(ByteArray(4096) { 0x42 }) }
        try {
            val t = track("zero_ram_1", file, leadingSilenceMs = 500L)
            val (slot, _) = MusicTrackMemoryPool.prepareFreshSlot(
                context = context,
                track = t,
                file = file,
                budgetMs = 50L,
                onLateSilence = {}
            )
            assertNull("Audio bytes must not be copied into Java heap RAM", slot.audioBytes)
            assertEquals(500L, slot.leadingSilenceMs)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun exoQueue_gaplessTransitionsToNextTrackAndUpdatesOnReorder() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_gapless_q_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "q1.ogg").apply { writeBytes(ByteArray(1024) { 0x11 }) }
        val f2 = File(tmpDir, "q2.ogg").apply { writeBytes(ByteArray(1024) { 0x22 }) }
        val f3 = File(tmpDir, "q3.ogg").apply { writeBytes(ByteArray(1024) { 0x33 }) }
        val t1 = track("q1", f1, durationMs = 150_000L, leadingSilenceMs = 0L)
        val t2 = track("q2", f2, durationMs = 160_000L, leadingSilenceMs = 1_200L)
        val t3 = track("q3", f3, durationMs = 170_000L, leadingSilenceMs = 0L)
        try {
            MusicPlayerController.playQueue(context, listOf(t1, t2, t3), startIndex = 0)
            val exo = awaitExo(expectedCount = 2, expectedTrackId = "q1")
            assertEquals("clip_single", exo.getMediaItemAt(0).mediaId)
            assertEquals("next_queue:q2", exo.getMediaItemAt(1).mediaId)

            // Reordering t3 ahead of t2 must update ExoPlayer index 1 in-place without replacing index 0
            MusicPlayerController.moveQueueItem(fromIndex = 2, toIndex = 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("clip_single", exo.getMediaItemAt(0).mediaId)
            assertEquals("next_queue:q3", exo.getMediaItemAt(1).mediaId)

            // Reorder back [t1, t2, t3] so t2 (with 1_200ms leading silence) is next
            MusicPlayerController.moveQueueItem(fromIndex = 2, toIndex = 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("next_queue:q2", exo.getMediaItemAt(1).mediaId)

            // Simulate ExoPlayer seamlessly transitioning into index 1 (next_queue:q2)
            val listenerField = MusicPlayerController::class.java.getDeclaredField("playerListener")
            listenerField.isAccessible = true
            val listener = listenerField.get(MusicPlayerController) as Player.Listener
            listener.onMediaItemTransition(
                exo.getMediaItemAt(1),
                Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
            )
            shadowOf(Looper.getMainLooper()).idle()

            val stateAfter = MusicPlayerController.state.value
            assertEquals("q2", stateAfter.currentTrack?.id)
            assertEquals(1, stateAfter.queueIndex)
            assertEquals(1_200L, stateAfter.positionMs)
            assertEquals(2, exo.mediaItemCount)
            assertEquals("next_queue:q2", exo.getMediaItemAt(0).mediaId)
            assertEquals("next_queue:q3", exo.getMediaItemAt(1).mediaId)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun musicSessionPlayer_exposesMetadataCommandsAndRoutesNextPrevToAppQueue() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_session_${System.nanoTime()}").apply { mkdirs() }
        val f1 = File(tmpDir, "s1.ogg").apply { writeBytes(ByteArray(1024) { 0x51 }) }
        val f2 = File(tmpDir, "s2.ogg").apply { writeBytes(ByteArray(1024) { 0x52 }) }
        val t1 = track(
            id = "s1",
            file = f1,
            durationMs = 200_000L,
            loopEnabled = true,
            loopStartMs = 20_000L,
            loopEndMs = 60_000L
        )
        val t2 = track(id = "s2", file = f2, durationMs = 150_000L)
        try {
            MusicPlayerController.playQueue(context, listOf(t1, t2), startIndex = 0)
            val exo = awaitExo(expectedCount = 2, expectedTrackId = "s1")
            val sessionPlayer = MusicSessionPlayer(context, exo)

            assertTrue(sessionPlayer.isCommandAvailable(Player.COMMAND_PLAY_PAUSE))
            assertTrue(sessionPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
            assertTrue(sessionPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS))
            assertEquals("Title s1", sessionPlayer.mediaMetadata.title?.toString())
            assertEquals("Artist s1", sessionPlayer.mediaMetadata.artist?.toString())
            assertEquals(200_000L, sessionPlayer.duration)

            // Even in REPEAT_ONE A-B loop, Bluetooth/lockscreen Next must advance app queue to s2
            MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
            shadowOf(Looper.getMainLooper()).idle()
            sessionPlayer.seekToNext()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("s2", MusicPlayerController.state.value.currentTrack?.id)
            assertEquals("Title s2", sessionPlayer.mediaMetadata.title?.toString())

            // Previous returns to s1
            sessionPlayer.seekToPrevious()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("s1", MusicPlayerController.state.value.currentTrack?.id)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun awaitExo(expectedCount: Int, expectedTrackId: String): ExoPlayer {
        val exoField = MusicPlayerController::class.java.getDeclaredField("exoPlayer").apply {
            isAccessible = true
        }
        val slotField = MusicPlayerController::class.java.getDeclaredField("activeSlot").apply {
            isAccessible = true
        }
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            val exo = exoField.get(MusicPlayerController) as? ExoPlayer
            val slot = slotField.get(MusicPlayerController) as? PreparedTrackSlot
            if (exo != null && slot?.trackId == expectedTrackId && exo.mediaItemCount == expectedCount) {
                return exo
            }
            Thread.sleep(20L)
        }
        val exo = exoField.get(MusicPlayerController) as? ExoPlayer
        assertNotNull("ExoPlayer was not initialized in time", exo)
        return exo!!
    }
}
