package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicFileHashCacheTest {

    @Test
    fun roundTripsHashEntriesThroughJson() {
        val input = mapOf(
            "/music/a.ogg" to CachedFileHash(3_800_000L, 1_700_000_000L, "0123456789abcdef0123456789abcdef"),
            "/music/b.ogg" to CachedFileHash(4_200_000L, 1_700_000_123L, "fedcba9876543210fedcba9876543210")
        )
        val decoded = MusicFileHashCache.decode(MusicFileHashCache.encode(input))
        assertEquals(input, decoded)
    }

    @Test
    fun returnsEmptyMapOnMalformedJson() {
        assertTrue(MusicFileHashCache.decode("{invalid").isEmpty())
    }
}
