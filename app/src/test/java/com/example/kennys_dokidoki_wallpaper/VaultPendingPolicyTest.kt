package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Test

class VaultPendingPolicyTest {

    @Test
    fun excludesDeletedAndRemoteUrisFromPendingCount() {
        val uris = listOf(
            "content://media/external/images/media/1",
            "content://media/external/images/media/2",
            "content://media/external/images/media/deleted_3",
            "https://example.com/remote_4.png",
            "content://media/external/images/media/new_5"
        )
        val synced = setOf(
            "content://media/external/images/media/1",
            "content://media/external/images/media/2"
        )
        val readable = setOf(
            "content://media/external/images/media/1",
            "content://media/external/images/media/2",
            "content://media/external/images/media/new_5"
        )

        val result = VaultPendingPolicy.classifyMediaUris(
            uris = uris,
            syncedKeys = synced,
            isReadableLocal = { it in readable }
        )

        assertEquals(3, result.uploadableTotal)
        assertEquals(2, result.syncedCount)
        assertEquals(1, result.pendingUploadCount)
        assertEquals(1, result.missingOrUnreadableCount)
    }

    @Test
    fun returnsZeroPendingWhenAllReadableFilesAreAlreadySynced() {
        val uris = listOf(
            "content://media/external/images/media/10",
            "content://media/external/images/media/deleted_11"
        )
        val synced = setOf("content://media/external/images/media/10")

        val result = VaultPendingPolicy.classifyMediaUris(
            uris = uris,
            syncedKeys = synced,
            isReadableLocal = { it == "content://media/external/images/media/10" }
        )

        assertEquals(1, result.uploadableTotal)
        assertEquals(1, result.syncedCount)
        assertEquals(0, result.pendingUploadCount)
        assertEquals(1, result.missingOrUnreadableCount)
    }
}
