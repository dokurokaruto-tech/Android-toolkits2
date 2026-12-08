package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicPreloadWindowPolicyTest {

    private fun track(id: String): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = null,
            title = "Song $id",
            artist = "Artist",
            album = "Album",
            durationMs = 180_000L,
            localPath = "/tmp/$id.ogg",
            artPath = null,
            driveFolderId = null
        )
    }

    @Test
    fun preloadsNextFirstThenPreviousAndKeepsThreeTracks() {
        val queue = listOf(track("A"), track("B"), track("C"), track("D"), track("E"))

        val planAtC = MusicPreloadWindowPolicy.buildWindowPlan(queue, currentIndex = 2)

        // 次曲 D を最初に、その完了後に前曲 B をロードする順序を保証する
        assertEquals(listOf("D", "B"), planAtC.orderedPreloadTargets.map { it.id })
        assertEquals(setOf("B", "C", "D"), planAtC.keepTrackIds)
        assertEquals(3, planAtC.keepTrackIds.size)
    }

    @Test
    fun retainsPreviousTrackOnAdvanceAndEvictsAtDistanceTwo() {
        val queue = listOf(track("A"), track("B"), track("C"), track("D"), track("E"))

        // B 再生中は {A, B, C} をメモリ保持
        val cachedDuringB = setOf("A", "B", "C")

        // 次の曲 C へ進むと、B は残したまま距離 2 の A のみ解放対象になる
        val planAtC = MusicPreloadWindowPolicy.buildWindowPlan(queue, currentIndex = 2)
        val evictedAtC = MusicPreloadWindowPolicy.evictableIds(cachedDuringB, planAtC.keepTrackIds)
        assertEquals(setOf("A"), evictedAtC)
        assertTrue("B should remain in memory", "B" in planAtC.keepTrackIds)

        // さらに D へ進むと、距離 2 になった B が解放対象になり C は残る
        val cachedDuringC = setOf("B", "C", "D")
        val planAtD = MusicPreloadWindowPolicy.buildWindowPlan(queue, currentIndex = 3)
        val evictedAtD = MusicPreloadWindowPolicy.evictableIds(cachedDuringC, planAtD.keepTrackIds)
        assertEquals(setOf("B"), evictedAtD)
        assertTrue("C should remain in memory", "C" in planAtD.keepTrackIds)
    }

    @Test
    fun wrapsAroundAtQueueEdgesAndDeduplicatesSmallQueues() {
        val five = listOf(track("A"), track("B"), track("C"), track("D"), track("E"))
        val planAtStart = MusicPreloadWindowPolicy.buildWindowPlan(five, currentIndex = 0)
        assertEquals(listOf("B", "E"), planAtStart.orderedPreloadTargets.map { it.id })
        assertEquals(setOf("E", "A", "B"), planAtStart.keepTrackIds)

        val two = listOf(track("A"), track("B"))
        val planTwo = MusicPreloadWindowPolicy.buildWindowPlan(two, currentIndex = 0)
        assertEquals(listOf("B"), planTwo.orderedPreloadTargets.map { it.id })
        assertEquals(setOf("A", "B"), planTwo.keepTrackIds)

        val one = listOf(track("A"))
        val planOne = MusicPreloadWindowPolicy.buildWindowPlan(one, currentIndex = 0)
        assertTrue(planOne.orderedPreloadTargets.isEmpty())
        assertEquals(setOf("A"), planOne.keepTrackIds)
    }

    @Test
    fun enforcesPerFileAndTotalRamBudgetCaps() {
        val tenMb = 10L * 1024L * 1024L
        val thirtyMb = 30L * 1024L * 1024L

        assertTrue(MusicPreloadWindowPolicy.shouldBufferBytesInRam(tenMb, currentPoolBytes = 0L))
        assertTrue(MusicPreloadWindowPolicy.shouldBufferBytesInRam(tenMb, currentPoolBytes = 20L * 1024L * 1024L))
        assertFalse(MusicPreloadWindowPolicy.shouldBufferBytesInRam(thirtyMb, currentPoolBytes = 0L))
        assertFalse(MusicPreloadWindowPolicy.shouldBufferBytesInRam(tenMb, currentPoolBytes = 40L * 1024L * 1024L))
        assertFalse(MusicPreloadWindowPolicy.shouldBufferBytesInRam(0L, currentPoolBytes = 0L))
    }

    @Test
    fun byteArrayMediaDataSourceReadsSlicesAndReturnsEof() {
        val payload = byteArrayOf(10, 20, 30, 40, 50)
        val source = ByteArrayMediaDataSource(payload)
        assertEquals(5L, source.size)

        val out = ByteArray(4)
        val read = source.readAt(position = 2L, buffer = out, offset = 1, size = 3)
        assertEquals(3, read)
        assertArrayEquals(byteArrayOf(0, 30, 40, 50), out)

        assertEquals(-1, source.readAt(position = 5L, buffer = out, offset = 0, size = 2))
        assertEquals(-1, source.readAt(position = -1L, buffer = out, offset = 0, size = 2))
    }
}
