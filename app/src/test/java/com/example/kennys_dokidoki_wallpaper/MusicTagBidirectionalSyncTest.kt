package com.example.kennys_dokidoki_wallpaper

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicTagBidirectionalSyncTest {

    @Test
    fun loopOffBothSides_doesNotDetectDiffEvenWhenStartEndDiffer() {
        val localTrack = MusicTrack(
            id = "t_loop_off",
            driveFileId = "drv_loop_off",
            title = "Quiet Track",
            artist = "Artist",
            album = "Album",
            durationMs = 180_000L,
            localPath = "/local/q.ogg",
            artPath = null,
            driveFolderId = null,
            loopEnabled = false,
            loopStartMs = 0L,
            loopEndMs = 0L,
            leadingSilenceMs = 0L
        )
        val local = MusicLibrarySnapshot(tracks = listOf(localTrack))

        val remoteJson = JSONObject().apply {
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t_loop_off")
                    put("driveFileId", "drv_loop_off")
                    put("title", "Quiet Track")
                    put("artist", "Artist")
                    put("album", "Album")
                    put("tags", JSONArray())
                    put("isFavorite", false)
                    put("loopEnabled", false)
                    put("loopStartMs", 5_000L)
                    put("loopEndMs", 180_000L)
                    put("leadingSilenceMs", 0L)
                })
            })
        }.toString()

        val diff = MusicTagCloudSync.computeDiff(local, remoteJson, remoteModifiedMs = 10_000L)
        assertFalse("Both loopEnabled=false must not produce a diff", diff.hasChanges)
        assertTrue(diff.trackTagChanges.isEmpty())

        // Even when tags differ, loop must NOT show as "OFF -> OFF".
        val remoteWithTagDiff = JSONObject().apply {
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t_loop_off")
                    put("driveFileId", "drv_loop_off")
                    put("title", "Quiet Track")
                    put("artist", "Artist")
                    put("album", "Album")
                    put("tags", JSONArray(listOf("anime")))
                    put("isFavorite", false)
                    put("loopEnabled", false)
                    put("loopStartMs", 1_000L)
                    put("loopEndMs", 120_000L)
                })
            })
        }.toString()

        val tagOnlyDiff = MusicTagCloudSync.computeDiff(local, remoteWithTagDiff, remoteModifiedMs = 10_000L)
        assertTrue(tagOnlyDiff.hasChanges)
        val ch = tagOnlyDiff.trackTagChanges.single()
        assertFalse("loopChanged must be false when both sides are OFF", ch.loopChanged)
        val lines = ch.formatDiffLines()
        assertTrue("Diff lines must clearly label device and cloud", lines.any { it.contains("端末") && it.contains("クラウド") })
        assertFalse("Diff lines must not show loop OFF -> OFF", lines.any { it.contains("ループ") })
        assertFalse("Summary must not show loop OFF -> OFF", tagOnlyDiff.buildSummaryText().contains("ループ"))
    }

    @Test
    fun pushPhoneToCloud_writesNewPhoneTagsAndUpdatesPcUpdatedAtMs() {
        val t1 = MusicTrack(
            id = "t1",
            driveFileId = "drv_1",
            title = "Night Drive",
            artist = "Clean Artist",
            album = "Clean Album",
            durationMs = 200_000L,
            localPath = "/local/t1.ogg",
            artPath = null,
            driveFolderId = null,
            tags = listOf("chill", "anime"),
            isFavorite = true,
            loopEnabled = true,
            loopStartMs = 10_000L,
            loopEndMs = 90_000L,
            leadingSilenceMs = 730L
        )
        val local = MusicLibrarySnapshot(
            tracks = listOf(t1),
            favoriteListTags = listOf("chill", "anime"),
            favoriteTags = listOf("chill"),
            tagPool = listOf("chill", "anime")
        )

        val remoteJson = JSONObject().apply {
            put("pcUpdatedAtMs", 1_000L)
            put("favoriteListTags", JSONArray(listOf("anime")))
            put("tagPool", JSONArray(listOf("anime")))
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t1")
                    put("driveFileId", "drv_1")
                    put("title", "Night Drive")
                    put("artist", "Old Artist")
                    put("album", "Old Album")
                    put("tags", JSONArray(listOf("anime")))
                    put("isFavorite", false)
                })
                put(JSONObject().apply {
                    put("id", "remote_only")
                    put("driveFileId", "drv_remote_only")
                    put("title", "PC Only Song")
                    put("artist", "PC Artist")
                    put("album", "")
                    put("tags", JSONArray(listOf("pc")))
                    put("isFavorite", false)
                })
            })
        }.toString()

        val diff = MusicTagCloudSync.computeDiff(local, remoteJson, remoteModifiedMs = 2_000L)
        val nowMs = 1_750_000_000_000L
        val pushedText = MusicTagCloudSync.buildPushJson(
            local = local,
            diff = diff,
            plan = TagSyncPlan(action = TagSyncAction.PHONE_TO_CLOUD),
            nowMs = nowMs
        )
        val pushed = JSONObject(pushedText)
        assertEquals(nowMs, pushed.getLong("pcUpdatedAtMs"))

        val favLists = (0 until pushed.getJSONArray("favoriteListTags").length())
            .map { pushed.getJSONArray("favoriteListTags").getString(it) }
        assertTrue("New phone tag #chill must be pushed", "chill" in favLists)

        val tracksArr = pushed.getJSONArray("tracks")
        assertEquals("Remote-only track must be preserved", 2, tracksArr.length())
        var t1Obj: JSONObject? = null
        for (i in 0 until tracksArr.length()) {
            val obj = tracksArr.getJSONObject(i)
            if (obj.getString("id") == "t1") {
                t1Obj = obj
            }
        }
        assertTrue(t1Obj != null)
        assertEquals("Clean Artist", t1Obj!!.getString("artist"))
        assertEquals(730L, t1Obj.getLong("leadingSilenceMs"))
        assertTrue(t1Obj.getBoolean("loopEnabled"))
        assertEquals(10_000L, t1Obj.getLong("loopStartMs"))
        assertEquals(90_000L, t1Obj.getLong("loopEndMs"))
        val pushedTags = (0 until t1Obj.getJSONArray("tags").length())
            .map { t1Obj.getJSONArray("tags").getString(it) }
        assertTrue("chill" in pushedTags)
    }

    @Test
    fun excludingSpecificTrackInDetailPlan_skipsOnlyThatTrackInBothDirections() {
        val t1 = MusicTrack(
            id = "t1",
            driveFileId = "drv_1",
            title = "Keep Local Song",
            artist = "Local Artist 1",
            album = "Local Album 1",
            durationMs = 120_000L,
            localPath = "/local/t1.ogg",
            artPath = null,
            driveFolderId = null,
            tags = listOf("local1")
        )
        val t2 = MusicTrack(
            id = "t2",
            driveFileId = "drv_2",
            title = "Update Me Song",
            artist = "Local Artist 2",
            album = "Local Album 2",
            durationMs = 120_000L,
            localPath = "/local/t2.ogg",
            artPath = null,
            driveFolderId = null,
            tags = listOf("local2")
        )
        val local = MusicLibrarySnapshot(
            tracks = listOf(t1, t2),
            tagPool = listOf("local1", "local2")
        )

        val remoteJson = JSONObject().apply {
            put("tagPool", JSONArray(listOf("cloud1", "cloud2")))
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t1")
                    put("driveFileId", "drv_1")
                    put("title", "Keep Local Song")
                    put("artist", "Cloud Artist 1")
                    put("album", "Cloud Album 1")
                    put("tags", JSONArray(listOf("cloud1")))
                    put("isFavorite", true)
                })
                put(JSONObject().apply {
                    put("id", "t2")
                    put("driveFileId", "drv_2")
                    put("title", "Update Me Song")
                    put("artist", "Cloud Artist 2")
                    put("album", "Cloud Album 2")
                    put("tags", JSONArray(listOf("cloud2")))
                    put("isFavorite", true)
                })
            })
        }.toString()

        val diff = MusicTagCloudSync.computeDiff(local, remoteJson, remoteModifiedMs = 5_000L)
        assertEquals(2, diff.trackTagChanges.size)

        // 1. CLOUD_TO_PHONE with t1 unchecked -> t1 stays local, t2 updates to cloud.
        val pullPlan = TagSyncPlan(
            action = TagSyncAction.CLOUD_TO_PHONE,
            excludedTrackIds = setOf("t1")
        )
        val pulled = MusicTagCloudSync.applyDiff(local, diff, pullPlan)
        val pulledT1 = pulled.tracks.first { it.id == "t1" }
        val pulledT2 = pulled.tracks.first { it.id == "t2" }
        assertEquals("Local Artist 1", pulledT1.artist)
        assertEquals(listOf("local1"), pulledT1.tags)
        assertFalse(pulledT1.isFavorite)
        assertEquals("Cloud Artist 2", pulledT2.artist)
        assertEquals(listOf("cloud2"), pulledT2.tags)
        assertTrue(pulledT2.isFavorite)

        // 2. PHONE_TO_CLOUD with t1 unchecked -> t1 keeps cloud data in JSON, t2 pushes local data.
        val pushPlan = TagSyncPlan(
            action = TagSyncAction.PHONE_TO_CLOUD,
            excludedTrackIds = setOf("t1")
        )
        val pushed = JSONObject(MusicTagCloudSync.buildPushJson(local, diff, pushPlan, nowMs = 99_000L))
        val tracksArr = pushed.getJSONArray("tracks")
        val byId = (0 until tracksArr.length())
            .map { tracksArr.getJSONObject(it) }
            .associateBy { it.getString("id") }
        assertEquals("Cloud Artist 1", byId.getValue("t1").getString("artist"))
        assertEquals("Local Artist 2", byId.getValue("t2").getString("artist"))
    }

    @Test
    fun applySelectedAudioMerge_preservesCleansedJsonMetadataAndExistingLocalArtwork() {
        val localTrack = MusicTrack(
            id = "t_meta",
            driveFileId = "drv_meta",
            title = "Song",
            artist = "Cleansed Artist",
            album = "Cleansed Album",
            durationMs = 150_000L,
            localPath = "/local/t.ogg",
            artPath = "/local/old_art.jpg",
            thumbPath = "/local/old_thumb.jpg",
            driveFolderId = "f1",
            isFavorite = true,
            tags = listOf("chill", "favorite"),
            loopEnabled = true,
            loopStartMs = 3_000L,
            loopEndMs = 45_000L,
            leadingSilenceMs = 520L,
            artDriveFileId = "drv_jacket_1",
            artMd5 = "md5_jacket_1"
        )
        val staleExtracted = ExtractedTrackMeta(
            title = "Song",
            artist = "Stale OGG Artist",
            album = "Stale OGG Album",
            durationMs = 152_000L,
            artPath = null,
            thumbPath = null
        )

        val merged = MusicDriveDiffSync.mergeAppliedAudioTrack(
            localTrack = localTrack,
            refreshed = staleExtracted,
            remoteFileTitle = "Song (Remaster)",
            resolvedDurationMs = 152_000L,
            analyzedFallbackSilenceMs = 0L
        )

        assertEquals("Cleansed Artist", merged.artist)
        assertEquals("Cleansed Album", merged.album)
        assertEquals(listOf("chill", "favorite"), merged.tags)
        assertTrue(merged.isFavorite)
        assertTrue(merged.loopEnabled)
        assertEquals(3_000L, merged.loopStartMs)
        assertEquals(45_000L, merged.loopEndMs)
        assertEquals(520L, merged.leadingSilenceMs)
        // Existing local artwork and link metadata must NEVER be erased by a coverless cloud .ogg.
        assertEquals("/local/old_art.jpg", merged.artPath)
        assertEquals("/local/old_thumb.jpg", merged.artThumbOrPath())
        assertEquals("drv_jacket_1", merged.artDriveFileId)
        assertEquals("md5_jacket_1", merged.artMd5)
        // Audio-body-derived title and duration still update.
        assertEquals("Song (Remaster)", merged.title)
        assertEquals(152_000L, merged.durationMs)
    }

    private fun MusicTrack.artThumbOrPath(): String? = thumbPath

    @Test
    fun artDriveFileId_syncsBidirectionallyAndPreservesLocalWhenLegacyJsonOmitsKey() {
        val localTrack = MusicTrack(
            id = "t_art",
            driveFileId = "drv_art_audio",
            title = "Artwork Song",
            artist = "Artist",
            album = "Album",
            durationMs = 180_000L,
            localPath = "/local/art_song.ogg",
            artPath = "/local/art_song.jpg",
            driveFolderId = "f1",
            artDriveFileId = "drv_j_local",
            artMd5 = "md5_local"
        )
        val local = MusicLibrarySnapshot(tracks = listOf(localTrack))

        // 1. Legacy JSON without artDriveFileId key must NOT erase local artDriveFileId or trigger diff.
        val legacyJson = JSONObject().apply {
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t_art")
                    put("driveFileId", "drv_art_audio")
                    put("title", "Artwork Song")
                    put("artist", "Artist")
                    put("album", "Album")
                    put("tags", JSONArray())
                    put("isFavorite", false)
                })
            })
        }.toString()
        val legacyDiff = MusicTagCloudSync.computeDiff(local, legacyJson, remoteModifiedMs = 1_000L)
        assertFalse("Legacy JSON omitting artDriveFileId must not report diff", legacyDiff.hasChanges)

        // 2. Remote JSON with new artDriveFileId detects diff and pulls cleanly (clearing artMd5 for download).
        val updatedRemoteJson = JSONObject().apply {
            put("tracks", JSONArray().apply {
                put(JSONObject().apply {
                    put("id", "t_art")
                    put("driveFileId", "drv_art_audio")
                    put("title", "Artwork Song")
                    put("artist", "Artist")
                    put("album", "Album")
                    put("tags", JSONArray())
                    put("isFavorite", false)
                    put("artDriveFileId", "drv_j_cloud")
                })
            })
        }.toString()
        val diff = MusicTagCloudSync.computeDiff(local, updatedRemoteJson, remoteModifiedMs = 2_000L)
        assertTrue(diff.hasChanges)
        val change = diff.trackTagChanges.single()
        assertTrue(change.artDriveFileIdChanged)
        assertEquals("drv_j_local", change.oldArtDriveFileId)
        assertEquals("drv_j_cloud", change.newArtDriveFileId)
        assertTrue(change.formatDiffLines().any { it.contains("ジャケット紐付け") })

        val pulled = MusicTagCloudSync.applyDiff(
            local = local,
            diff = diff,
            plan = TagSyncPlan(action = TagSyncAction.CLOUD_TO_PHONE)
        )
        val pulledTrack = pulled.tracks.single()
        assertEquals("drv_j_cloud", pulledTrack.artDriveFileId)
        assertEquals(null, pulledTrack.artMd5)

        // 3. Pushing PHONE_TO_CLOUD writes local artDriveFileId into JSON.
        val pushed = JSONObject(
            MusicTagCloudSync.buildPushJson(
                local = local,
                diff = diff,
                plan = TagSyncPlan(action = TagSyncAction.PHONE_TO_CLOUD),
                nowMs = 50_000L
            )
        )
        val pushedTrack = pushed.getJSONArray("tracks").getJSONObject(0)
        assertEquals("drv_j_local", pushedTrack.getString("artDriveFileId"))
    }
}
