package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MusicPlaybackStateStoreTest {

    private fun track(id: String, durationMs: Long = 180_000L): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = null,
            title = "Song $id",
            artist = "Artist",
            album = "Album",
            durationMs = durationMs,
            localPath = "/tmp/$id.mp3",
            artPath = null,
            driveFolderId = null
        )
    }

    @Test
    fun roundTripsPersistedPlaybackStateThroughJson() {
        val original = PersistedPlaybackState(
            queueTrackIds = listOf("b", "a", "c"),
            originalQueueTrackIds = listOf("a", "b", "c"),
            currentTrackId = "a",
            queueIndex = 1,
            queueLabel = "#Favorite",
            playbackMode = PlaybackMode.SHUFFLE
        )

        val encoded = MusicPlaybackStateStore.encode(original)
        val decoded = MusicPlaybackStateStore.decode(encoded)

        assertEquals(original, decoded)
    }

    @Test
    fun returnsNullOnMalformedJson() {
        assertNull(MusicPlaybackStateStore.decode("{broken json"))
    }

    @Test
    fun resolvesSavedTrackQueueAndLabelInPausedState() {
        val tracks = listOf(track("a", 120_000L), track("b", 240_000L), track("c", 150_000L))
        val persisted = PersistedPlaybackState(
            queueTrackIds = listOf("c", "a"),
            originalQueueTrackIds = listOf("a", "c"),
            currentTrackId = "a",
            queueIndex = 1,
            queueLabel = "#Night",
            playbackMode = PlaybackMode.REPEAT_ONE
        )

        val restored = MusicPlaybackStateStore.resolve(persisted, tracks)
        assertNotNull(restored)
        assertEquals("a", restored!!.state.currentTrack?.id)
        assertEquals(1, restored.state.queueIndex)
        assertEquals(listOf("c", "a"), restored.state.queue.map { it.id })
        assertEquals(listOf("a", "c"), restored.originalQueue.map { it.id })
        assertEquals("#Night", restored.state.queueLabel)
        assertEquals(PlaybackMode.REPEAT_ONE, restored.state.playbackMode)
        assertEquals(RepeatMode.ONE, restored.state.repeatMode)
        assertFalse(restored.state.isPlaying)
        assertEquals(120_000L, restored.state.durationMs)
    }

    @Test
    fun dropsDeletedTracksAndFallsBackWhenCurrentTrackMissing() {
        val tracks = listOf(track("a"), track("c"))
        val persisted = PersistedPlaybackState(
            queueTrackIds = listOf("a", "deleted", "c"),
            originalQueueTrackIds = listOf("a", "deleted", "c"),
            currentTrackId = "deleted",
            queueIndex = 1,
            queueLabel = "#Mix",
            playbackMode = PlaybackMode.REPEAT_ALL
        )

        val restored = MusicPlaybackStateStore.resolve(persisted, tracks)
        assertNotNull(restored)
        assertEquals(listOf("a", "c"), restored!!.state.queue.map { it.id })
        assertEquals("c", restored.state.currentTrack?.id)
        assertEquals(1, restored.state.queueIndex)
    }

    @Test
    fun returnsNullWhenAllSavedTracksWereRemoved() {
        val persisted = PersistedPlaybackState(
            queueTrackIds = listOf("gone"),
            originalQueueTrackIds = listOf("gone"),
            currentTrackId = "gone",
            queueIndex = 0,
            queueLabel = "#Mix",
            playbackMode = PlaybackMode.REPEAT_ALL
        )

        assertNull(MusicPlaybackStateStore.resolve(persisted, listOf(track("other"))))
    }
}
