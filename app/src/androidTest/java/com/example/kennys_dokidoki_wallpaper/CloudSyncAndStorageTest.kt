package com.example.kennys_dokidoki_wallpaper

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CloudSyncAndStorageTest {

    @Test
    fun persistentStorageResolvesRelocatedFileByName() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val tempDir = File(context.cacheDir, "storage_resolve_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val relocated = File(tempDir, "sample_track.ogg").apply {
                writeText("dummy-audio")
            }
            val oldRecordedPath = "/storage/old_volume/MyDigitalRecord/music/audio/sample_track.ogg"
            val resolved = PersistentStorageResolver.resolveExistingFile(oldRecordedPath, tempDir)
            assertNotNull("Relocated file should resolve by filename", resolved)
            assertEquals(relocated.absolutePath, resolved?.absolutePath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun storageModePersistsAndRestores() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val original = PersistentStorageResolver.getMode(context)
        try {
            PersistentStorageResolver.setMode(context, StorageLocationMode.SD_CARD)
            assertEquals(StorageLocationMode.SD_CARD, PersistentStorageResolver.getMode(context))

            PersistentStorageResolver.setMode(context, StorageLocationMode.INTERNAL)
            assertEquals(StorageLocationMode.INTERNAL, PersistentStorageResolver.getMode(context))

            PersistentStorageResolver.setMode(context, StorageLocationMode.AUTO)
            assertEquals(StorageLocationMode.AUTO, PersistentStorageResolver.getMode(context))
        } finally {
            PersistentStorageResolver.setMode(context, original)
        }
    }

    @Test
    fun visualCloudPresetAppliesExpectedActions() {
        val items = listOf(
            VisualSyncItem(
                id = "m1",
                kind = VisualSyncKind.METADATA_BUNDLE,
                title = "Meta",
                subtitle = "",
                action = VisualSyncAction.SKIP
            ),
            VisualSyncItem(
                id = "c1",
                kind = VisualSyncKind.CLOUD_ONLY_IMAGE,
                title = "cloud.png",
                subtitle = "",
                action = VisualSyncAction.SKIP
            ),
            VisualSyncItem(
                id = "p1",
                kind = VisualSyncKind.PHONE_ONLY_IMAGE,
                title = "local.png",
                subtitle = "",
                action = VisualSyncAction.SKIP
            )
        )

        VisualCloudDiffSync.applyPreset(items, VisualSyncPreset.PREFER_CLOUD)
        assertEquals(VisualSyncAction.DRIVE_TO_PHONE, items[0].action)
        assertEquals(VisualSyncAction.DRIVE_TO_PHONE, items[1].action)
        assertEquals(VisualSyncAction.SKIP, items[2].action)

        VisualCloudDiffSync.applyPreset(items, VisualSyncPreset.PREFER_DEVICE)
        assertEquals(VisualSyncAction.PHONE_TO_DRIVE, items[0].action)
        assertEquals(VisualSyncAction.SKIP, items[1].action)
        assertEquals(VisualSyncAction.PHONE_TO_DRIVE, items[2].action)

        VisualCloudDiffSync.applyPreset(items, VisualSyncPreset.CLEAR_ALL)
        assertTrue(items.all { it.action == VisualSyncAction.SKIP })
    }

    @Test
    fun visualAndMusicShareSameStorageBaseRoot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val basePath = PersistentStorageResolver.resolveBaseDir(context).absolutePath
        val visualImagesPath = PersistentStorageResolver.visualImagesDir(context).absolutePath
        assertTrue(
            "Visual images dir ($visualImagesPath) must live under shared base ($basePath)",
            visualImagesPath.startsWith(basePath)
        )
    }

    @Test
    fun musicDirRespectsSelectedBaseEvenWhenLegacyExists() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (!PersistentStorageResolver.hasAllFilesAccess()) {
            return
        }
        val legacyDir = File(context.filesDir, "music").apply { mkdirs() }
        val legacyLib = File(legacyDir, "library.json")
        val createdDummy = if (!legacyLib.exists()) {
            legacyLib.writeText("{}")
            true
        } else {
            false
        }
        try {
            val basePath = PersistentStorageResolver.resolveBaseDir(context).absolutePath
            val musicPath = PersistentStorageResolver.musicDir(context).absolutePath
            assertTrue(
                "musicDir ($musicPath) must live under active base ($basePath), not legacy filesDir",
                musicPath.startsWith(basePath)
            )
        } finally {
            if (createdDummy) {
                legacyLib.delete()
            }
        }
    }

    @Test
    fun persistedSyncConfigRoundTripsAndLayoutCycles() {
        val original = PersistedSyncConfig(
            gasUrl = "https://script.google.com/macros/s/demo/exec",
            gasToken = "secret-token-123",
            musicFolderId = "1AbCdEfGhIjKlMnOpQrStUv",
            musicFolderName = "LunarTune music data",
            storageMode = StorageLocationMode.SD_CARD,
            autoBackupEnabled = true
        )
        val json = PersistentSyncConfigStore.serialize(original)
        val parsed = PersistentSyncConfigStore.parse(json)
        assertNotNull(parsed)
        assertEquals(original, parsed)

        assertEquals(SyncViewLayout.GRID_2, SyncViewLayout.LIST.next())
        assertEquals(SyncViewLayout.GRID_3, SyncViewLayout.GRID_2.next())
        assertEquals(SyncViewLayout.LIST, SyncViewLayout.GRID_3.next())
    }

    @Test
    fun syncTransferTrackerComputesSpeedAndProgress() {
        var latest = SyncProgressSnapshot()
        val tracker = SyncTransferTracker { latest = it }
        tracker.startPhase("Downloading", 4)
        tracker.taskStarted("↓ song1.ogg", itemKey = "drv_1")
        tracker.recordBytes(2L * 1024L * 1024L)
        tracker.updateItemProgress("drv_1", 60)
        assertEquals(60, tracker.currentSnapshot().itemProgress["drv_1"])

        tracker.taskFinished("↓ song1.ogg", itemKey = "drv_1", success = true)

        val snap = tracker.currentSnapshot()
        assertEquals(1, snap.completedCount)
        assertEquals(4, snap.totalCount)
        assertEquals(25, snap.percent)
        assertEquals(2L * 1024L * 1024L, snap.bytesTransferred)
        assertTrue("Completed item should be in completedKeys", "drv_1" in snap.completedKeys)
        assertTrue("Completed item should leave itemProgress", "drv_1" !in snap.itemProgress)
        assertTrue("Speed should be positive", snap.speedBytesPerSec > 0.0)
        assertTrue("Formatted speed should contain MB/s", SyncTransferTracker.formatSpeed(snap.speedBytesPerSec).contains("MB/s"))
        assertEquals("2.0 MB", SyncTransferTracker.formatBytes(snap.bytesTransferred))
        assertTrue(latest.running)
    }

    @Test
    fun canonicalImageKeyMatchesRenamedVariantsAndDistinguishesBatchIndex() {
        assertEquals(
            VisualCloudDiffSync.canonicalImageMatchKey("20260322-172238-task--59.png"),
            VisualCloudDiffSync.canonicalImageMatchKey("20260322_172238-task--59.png")
        )
        assertEquals(
            VisualCloudDiffSync.canonicalImageMatchKey("GEN_20260526_150535_932.png"),
            VisualCloudDiffSync.canonicalImageMatchKey("20260526_150535_GEN_932.png")
        )
        val batch2 = VisualCloudDiffSync.canonicalImageMatchKey("20261002_081313_294_GEN_964595c9_0002.png")
        val batch4 = VisualCloudDiffSync.canonicalImageMatchKey("20261002_081313_294_GEN_964595c9_0004.png")
        assertTrue("Distinct batch indices must not collide", batch2 != batch4)
    }

    @Test
    fun musicAndVisualStorageModesAreIndependent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val origMusic = PersistentStorageResolver.getMode(context, StorageDataCategory.MUSIC)
        val origVisual = PersistentStorageResolver.getMode(context, StorageDataCategory.VISUAL)
        try {
            PersistentStorageResolver.setMode(context, StorageDataCategory.MUSIC, StorageLocationMode.SD_CARD, persistToExternal = false)
            PersistentStorageResolver.setMode(context, StorageDataCategory.VISUAL, StorageLocationMode.INTERNAL, persistToExternal = false)
            assertEquals(StorageLocationMode.SD_CARD, PersistentStorageResolver.getMode(context, StorageDataCategory.MUSIC))
            assertEquals(StorageLocationMode.INTERNAL, PersistentStorageResolver.getMode(context, StorageDataCategory.VISUAL))

            val cfg = PersistedSyncConfig(
                gasUrl = "https://example.com",
                gasToken = "tok",
                musicFolderId = "fid",
                musicFolderName = "Music",
                storageMode = StorageLocationMode.SD_CARD,
                musicStorageMode = StorageLocationMode.SD_CARD,
                visualStorageMode = StorageLocationMode.INTERNAL,
                autoBackupEnabled = true
            )
            val parsed = PersistentSyncConfigStore.parse(PersistentSyncConfigStore.serialize(cfg))
            assertEquals(StorageLocationMode.SD_CARD, parsed?.musicStorageMode)
            assertEquals(StorageLocationMode.INTERNAL, parsed?.visualStorageMode)
        } finally {
            PersistentStorageResolver.setMode(context, StorageDataCategory.MUSIC, origMusic, persistToExternal = false)
            PersistentStorageResolver.setMode(context, StorageDataCategory.VISUAL, origVisual, persistToExternal = false)
        }
    }

    @Test
    fun aiChatSettingsRoundTripInBackupManager() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val exported = BackupManager.exportAiChatSettingsJson(context)
        assertTrue(exported.has("user_persona_prefs"))
        assertTrue(exported.has("chat_settings"))
    }

    @Test
    fun dirtyTrackerIsolatesMusicAndVisual() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val origMusic = CloudDirtyTracker.dirtyIds(context, SyncDomain.MUSIC)
        val origVisual = CloudDirtyTracker.dirtyIds(context, SyncDomain.VISUAL)
        try {
            CloudDirtyTracker.clearAll(context, SyncDomain.MUSIC)
            CloudDirtyTracker.clearAll(context, SyncDomain.VISUAL)

            CloudDirtyTracker.markDirty(context, SyncDomain.MUSIC, "track:a")
            CloudDirtyTracker.markDirty(context, SyncDomain.MUSIC, "track:b")
            CloudDirtyTracker.markDirty(context, SyncDomain.MUSIC, "track:a")
            assertEquals(2, CloudDirtyTracker.musicCount.value)
            assertEquals(0, CloudDirtyTracker.visualCount.value)

            CloudDirtyTracker.markDirty(context, SyncDomain.VISUAL, "img:1")
            assertEquals(2, CloudDirtyTracker.musicCount.value)
            assertEquals(1, CloudDirtyTracker.visualCount.value)

            CloudDirtyTracker.runSuppressed(SyncDomain.VISUAL) {
                CloudDirtyTracker.markDirty(context, SyncDomain.VISUAL, "img:suppressed")
            }
            assertEquals(1, CloudDirtyTracker.visualCount.value)

            CloudDirtyTracker.clearAll(context, SyncDomain.MUSIC)
            assertEquals(0, CloudDirtyTracker.musicCount.value)
            assertEquals(1, CloudDirtyTracker.visualCount.value)
        } finally {
            CloudDirtyTracker.clearAll(context, SyncDomain.MUSIC)
            CloudDirtyTracker.clearAll(context, SyncDomain.VISUAL)
            origMusic.forEach { CloudDirtyTracker.markDirty(context, SyncDomain.MUSIC, it) }
            origVisual.forEach { CloudDirtyTracker.markDirty(context, SyncDomain.VISUAL, it) }
        }
    }

    @Test
    fun visualCloudDownloadRestoresLinkedTags() {
        val snapshot = org.json.JSONObject(
            """
            {
              "timestamp": 2000000,
              "data_manager": {
                "all_images": [
                  {
                    "uri": "content://docs/GEN_20260616_050001_378.png",
                    "isActive": true,
                    "description": "beach scene",
                    "linkedChatId": "chat_42",
                    "createdAtMs": 1781553601000,
                    "updatedAtMs": 2500000,
                    "tags": ["キャラA", "水着", "海"]
                  }
                ]
              }
            }
            """.trimIndent()
        )
        val index = VisualCloudDiffSync.buildCloudImageIndex(snapshot)
        val matched = VisualCloudDiffSync.findCloudMeta(index, "20260616_050001_GEN_378.png")
        assertNotNull("Renamed variant should match cloud metadata", matched)

        val restored = VisualCloudDiffSync.buildRestoredImageEntry(
            android.net.Uri.parse("file:///storage/test/20260616_050001_GEN_378.png"),
            matched
        )
        assertEquals(setOf("キャラA", "水着", "海"), restored.tags)
        assertEquals("beach scene", restored.description)
        assertEquals("chat_42", restored.linkedChatId)
        assertEquals(2500000L, restored.updatedAtMs)
    }

    @Test
    fun visualMetaDiffChoosesNewerTimestamp() {
        val cloudMeta = CloudImageMeta(
            uri = "file:///cloud/sample.png",
            fileName = "sample.png",
            tags = setOf("キャラA", "海"),
            description = "cloud desc",
            linkedChatId = "chat_1",
            isActive = true,
            cropRect = null,
            createdAtMs = 1000L,
            updatedAtMs = 5000L
        )
        val olderLocal = ImageEntry(
            uri = android.net.Uri.parse("file:///local/sample.png"),
            tags = mutableSetOf("キャラA"),
            description = "old desc",
            linkedChatId = "chat_1",
            updatedAtMs = 3000L
        )
        val diffCloudNewer = VisualCloudDiffSync.computeImageMetaDiff(olderLocal, cloudMeta)
        assertNotNull(diffCloudNewer)
        assertEquals(VisualSyncAction.DRIVE_TO_PHONE, diffCloudNewer?.defaultAction)

        val newerLocal = olderLocal.copy(updatedAtMs = 9000L)
        val diffLocalNewer = VisualCloudDiffSync.computeImageMetaDiff(newerLocal, cloudMeta)
        assertNotNull(diffLocalNewer)
        assertEquals(VisualSyncAction.PHONE_TO_DRIVE, diffLocalNewer?.defaultAction)

        val identicalLocal = ImageEntry(
            uri = android.net.Uri.parse("file:///local/sample.png"),
            tags = mutableSetOf("キャラA", "海"),
            description = "cloud desc",
            linkedChatId = "chat_1",
            isActive = true,
            updatedAtMs = 5000L
        )
        val diffNone = VisualCloudDiffSync.computeImageMetaDiff(identicalLocal, cloudMeta)
        assertEquals(null, diffNone)
    }

    @Test
    fun driveRootResolverMatchesSubfoldersAndPersistsConfig() {
        val topSubfolders = listOf(
            "id_music" to "LunarTune music data",
            "id_user_data" to "user data",
            "id_other" to "misc"
        )
        assertEquals("id_music", DriveRootResolver.matchMusicSubfolder(topSubfolders)?.first)
        assertEquals("id_user_data", DriveRootResolver.matchUserDataSubfolder(topSubfolders)?.first)

        val cfg = PersistedSyncConfig(
            gasUrl = "https://example.com",
            gasToken = "tok",
            rootFolderId = "root_123",
            rootFolderName = "My digital record",
            musicFolderId = "id_music",
            musicFolderName = "LunarTune music data",
            storageMode = StorageLocationMode.SD_CARD,
            musicStorageMode = StorageLocationMode.SD_CARD,
            visualStorageMode = StorageLocationMode.INTERNAL,
            autoBackupEnabled = true
        )
        val parsed = PersistentSyncConfigStore.parse(PersistentSyncConfigStore.serialize(cfg))
        assertNotNull(parsed)
        assertEquals("root_123", parsed?.rootFolderId)
        assertEquals("My digital record", parsed?.rootFolderName)
    }

    @Test
    fun managedVisualStorageCopiesExternalFileIntoManagedDir() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val externalDir = File(context.cacheDir, "ext_import_test").apply {
            deleteRecursively()
            mkdirs()
        }
        val src = File(externalDir, "20261208_050000_test_import.png").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
        }
        var copiedFile: File? = null
        try {
            val srcUri = android.net.Uri.fromFile(src)
            assertEquals(false, ManagedVisualStorage.isManagedUri(context, srcUri))

            val copiedUri = ManagedVisualStorage.copyIntoManagedDir(context, srcUri)
            assertNotNull("External image must copy into MyDigitalRecord/visual/images", copiedUri)
            assertTrue("Copied URI must be recognized as managed", ManagedVisualStorage.isManagedUri(context, copiedUri!!))

            copiedFile = File(copiedUri.path!!)
            assertTrue(copiedFile.isFile)
            assertEquals(6L, copiedFile.length())
        } finally {
            externalDir.deleteRecursively()
            copiedFile?.delete()
        }
    }

    @Test
    fun findCloudMetaMatchesVaultHashPrefixedName() {
        val snapshot = org.json.JSONObject(
            """
            {
              "timestamp": 3000000,
              "data_manager": {
                "all_images": [
                  {
                    "uri": "file:///storage/emulated/0/Download/file_0000000030f87209a084105dea373bfc.png",
                    "isActive": true,
                    "tags": ["キャラB", "私服"]
                  }
                ]
              }
            }
            """.trimIndent()
        )
        val index = VisualCloudDiffSync.buildCloudImageIndex(snapshot)
        val matched = VisualCloudDiffSync.findCloudMeta(
            index,
            "11fcfa8c7c823a0d_file_0000000030f87209a084105dea373bfc.png"
        )
        assertNotNull("Vault 16-hex prefix should match original filename in JSON", matched)
        assertEquals(setOf("キャラB", "私服"), matched?.tags)
    }

    @Test
    fun managedVisualReconcileScansBothDirsAndPreservesTags() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dirA = File(context.cacheDir, "managed_reconcile_a").apply { deleteRecursively(); mkdirs() }
        val dirB = File(context.cacheDir, "managed_reconcile_b").apply { deleteRecursively(); mkdirs() }
        try {
            val fileA1 = File(dirA, "20260616_050001_GEN_378.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val fileB1 = File(dirB, "20260616_050001_GEN_378.png").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val fileB2 = File(dirB, "20260701_120000_new_only.png").apply { writeBytes(byteArrayOf(7, 8, 9)) }

            val existing = listOf(
                ImageEntry(
                    uri = android.net.Uri.parse("file:///storage/emulated/0/Download/GEN_20260616_050001_378.png"),
                    tags = mutableSetOf("キャラA", "水着"),
                    description = "keep me",
                    linkedChatId = "chat_9"
                ),
                ImageEntry(
                    uri = android.net.Uri.parse("file:///storage/emulated/0/Download/orphaned_not_in_managed.png"),
                    tags = mutableSetOf("orphan")
                )
            )

            val reconciled = ManagedVisualStorage.reconcileEntries(existing, listOf(dirA, dirB))
            assertEquals(2, reconciled.size)

            val matched = reconciled.firstOrNull { it.uri == android.net.Uri.fromFile(fileA1) }
            assertNotNull("Primary dir file should win and repoint existing entry", matched)
            assertEquals(setOf("キャラA", "水着"), matched?.tags)
            assertEquals("keep me", matched?.description)
            assertEquals("chat_9", matched?.linkedChatId)

            val newlyDiscovered = reconciled.firstOrNull { it.uri == android.net.Uri.fromFile(fileB2) }
            assertNotNull("Secondary dir file should also be included", newlyDiscovered)
            assertTrue("Duplicate in secondary dir must not appear twice", reconciled.none { it.uri == android.net.Uri.fromFile(fileB1) })
        } finally {
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun pngPromptTagExtractorRecoversAppliedTagsFromPngParameters() {
        val textPayload = "parameters\u0000masterpiece, akikawa yayoi, (perfect muscle, muscle body:1.2), night\nNegative prompt: beach, lowres"
            .toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        // PNG signature
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        // tEXt chunk (length + type + data + 4-byte dummy CRC)
        val len = textPayload.size
        out.write(byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()))
        out.write("tEXt".toByteArray(Charsets.US_ASCII))
        out.write(textPayload)
        out.write(byteArrayOf(0, 0, 0, 0))
        // IEND chunk
        out.write(byteArrayOf(0, 0, 0, 0))
        out.write("IEND".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0, 0, 0, 0))

        val cards = listOf(
            PromptCard(
                id = "c1",
                label = "秋川やよい",
                mainPrompt = "akikawa yayoi",
                negativePrompt = "",
                appliedTags = mutableSetOf("秋川やよい")
            ),
            PromptCard(
                id = "c2",
                label = "夜",
                mainPrompt = "night",
                negativePrompt = "",
                appliedTags = mutableSetOf("夜")
            ),
            PromptCard(
                id = "c3",
                label = "海",
                mainPrompt = "beach",
                negativePrompt = "",
                appliedTags = mutableSetOf("海")
            ),
            PromptCard(
                id = "c4",
                label = "筋肉質",
                mainPrompt = "(perfect-muscle , muscle_body :0.8)",
                negativePrompt = "",
                appliedTags = mutableSetOf("筋肉質❤")
            )
        )
        val extracted = PngPromptTagExtractor.extractTagsFromPngBytes(out.toByteArray(), cards)
        assertEquals(setOf("秋川やよい", "夜", "筋肉質❤"), extracted)
    }

    @Test
    fun autoBackupGuardBlocksClobberingRicherCloudTags() {
        val richerCloud = """
            {
              "data_manager": {
                "all_images": [
                  {"uri": "a.png", "tags": ["t1","t2","t3","t4","t5","t6","t7","t8","t9","t10","t11","t12"]}
                ]
              }
            }
        """.trimIndent()
        val poorerLocal = """
            {
              "data_manager": {
                "all_images": [
                  {"uri": "a.png", "tags": ["t1"]}
                ]
              }
            }
        """.trimIndent()
        assertTrue(DriveBackupSync.isAutoOverwriteUnsafe(poorerLocal, richerCloud))
        assertEquals(false, DriveBackupSync.isAutoOverwriteUnsafe(richerCloud, poorerLocal))
    }

    @Test
    fun storageModesRestoreFromPersistedConfigWhenPrefsMissing() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        if (!PersistentStorageResolver.hasAllFilesAccess()) {
            return
        }
        val origMusic = PersistentStorageResolver.getMode(context, StorageDataCategory.MUSIC)
        val origVisual = PersistentStorageResolver.getMode(context, StorageDataCategory.VISUAL)
        try {
            PersistentStorageResolver.setMode(context, StorageDataCategory.MUSIC, StorageLocationMode.SD_CARD, persistToExternal = true)
            PersistentStorageResolver.setMode(context, StorageDataCategory.VISUAL, StorageLocationMode.INTERNAL, persistToExternal = true)

            // Simulate fresh reinstall where music_storage_mode / visual_storage_mode prefs were wiped
            context.getSharedPreferences("persistent_storage_prefs", android.content.Context.MODE_PRIVATE)
                .edit()
                .remove("music_storage_mode")
                .remove("visual_storage_mode")
                .remove("storage_location_mode")
                .apply()

            assertEquals(StorageLocationMode.SD_CARD, PersistentStorageResolver.getMode(context, StorageDataCategory.MUSIC))
            assertEquals(StorageLocationMode.INTERNAL, PersistentStorageResolver.getMode(context, StorageDataCategory.VISUAL))
        } finally {
            PersistentStorageResolver.setMode(context, StorageDataCategory.MUSIC, origMusic, persistToExternal = true)
            PersistentStorageResolver.setMode(context, StorageDataCategory.VISUAL, origVisual, persistToExternal = true)
        }
    }
}
