package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Test

class MusicQueueUpdatePolicyTest {

    private fun track(id: String, title: String = "Song $id"): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = null,
            title = title,
            artist = "Artist",
            album = "Album",
            durationMs = 180_000L,
            localPath = "/tmp/$id.mp3",
            artPath = null,
            driveFolderId = null
        )
    }

    @Test
    fun returnsNoneWhenQueueAndActiveIndexUnchanged() {
        val list = listOf(track("1"), track("2"))
        val plan = MusicQueueUpdatePolicy.planUpdate(list, 0, list.toList(), 0)
        assertEquals(QueueUpdateKind.NONE, plan.kind)
    }

    @Test
    fun returnsActiveOnlyWhenOnlyActiveIndexChanges() {
        val list = listOf(track("1"), track("2"), track("3"))
        val plan = MusicQueueUpdatePolicy.planUpdate(list, 0, list.toList(), 2)
        assertEquals(QueueUpdateKind.ACTIVE_ONLY, plan.kind)
        assertEquals(0, plan.oldActiveIndex)
        assertEquals(2, plan.newActiveIndex)
    }

    @Test
    fun returnsFullWhenOrderOrContentChanges() {
        val a = track("1")
        val b = track("2")
        val reordered = MusicQueueUpdatePolicy.planUpdate(listOf(a, b), 0, listOf(b, a), 0)
        assertEquals(QueueUpdateKind.FULL, reordered.kind)

        val edited = MusicQueueUpdatePolicy.planUpdate(
            listOf(a),
            0,
            listOf(a.copy(title = "Updated")),
            0
        )
        assertEquals(QueueUpdateKind.FULL, edited.kind)
    }
}
