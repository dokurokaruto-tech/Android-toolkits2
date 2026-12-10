package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TerminalBridgePolicyTest {

    @Test
    fun normalizeRelativePath_blocksTraversalAndProtectedDirs() {
        assertEquals("Download/video.mp4", TerminalBridgePolicy.normalizeRelativePath("/storage/emulated/0/Download/video.mp4"))
        assertEquals("DCIM/Camera/IMG_001.jpg", TerminalBridgePolicy.normalizeRelativePath("DCIM\\Camera\\IMG_001.jpg"))
        assertNull(TerminalBridgePolicy.normalizeRelativePath("../secret.txt"))
        assertNull(TerminalBridgePolicy.normalizeRelativePath("Download/../../etc/passwd"))
        assertNull(TerminalBridgePolicy.normalizeRelativePath("Android/data/com.example/cache.bin"))
        assertNull(TerminalBridgePolicy.normalizeRelativePath(".lunarterminal-trash/item.bin"))
        assertNull(TerminalBridgePolicy.normalizeRelativePath(""))
    }

    @Test
    fun resolveSafeFile_staysWithinStorageRoot() {
        val root = File(System.getProperty("java.io.tmpdir"), "terminal_root_test")
        val ok = TerminalBridgePolicy.resolveSafeFile(root, "Download/sample.txt")
        assertNotNull(ok)
        assertTrue(ok!!.path.startsWith(root.canonicalFile.path))
        assertNull(TerminalBridgePolicy.resolveSafeFile(root, "../outside.txt"))
    }

    @Test
    fun classifyCategory_mapsCommonExtensions() {
        assertEquals("Images", TerminalBridgePolicy.classifyCategory("photo.HEIC"))
        assertEquals("Video", TerminalBridgePolicy.classifyCategory("clip.mp4"))
        assertEquals("Audio", TerminalBridgePolicy.classifyCategory("track.ogg"))
        assertEquals("Documents", TerminalBridgePolicy.classifyCategory("spec.pdf"))
        assertEquals("Archives", TerminalBridgePolicy.classifyCategory("backup.zip"))
        assertEquals("Apps", TerminalBridgePolicy.classifyCategory("app.apk"))
        assertEquals("Other", TerminalBridgePolicy.classifyCategory("unknown.xyz"))
        assertTrue(TerminalBridgePolicy.isImageFileName("cover.webp"))
        assertFalse(TerminalBridgePolicy.isImageFileName("movie.mp4"))
    }

    @Test
    fun parseCleanupPlan_filtersUnsafePathsAndPreservesValidItems() {
        val json = """
            {
              "planId": "p001",
              "title": "重複整理",
              "items": [
                {"path": "Download/dup.mp4", "reason": "重複", "sizeBytes": 12345678},
                {"path": "../escape.txt", "reason": "危険", "sizeBytes": 100},
                {"path": "Android/data/foo/bar.tmp", "reason": "保護領域", "sizeBytes": 500}
              ]
            }
        """.trimIndent()

        val plan = TerminalBridgePolicy.parseCleanupPlan(json)
        assertEquals("p001", plan.planId)
        assertEquals("重複整理", plan.title)
        assertEquals(1, plan.items.size)
        assertEquals("Download/dup.mp4", plan.items[0].relativePath)
        assertEquals("Video", plan.items[0].category)
    }

    @Test
    fun parseInspectRequest_clampsMaxSideAndFiltersUnsafePaths() {
        val json = """
            {
              "requestId": "req01",
              "items": [
                {"path": "DCIM/a.jpg", "mode": "thumb", "maxSide": 9999},
                {"path": "../../bad.jpg", "mode": "thumb"}
              ]
            }
        """.trimIndent()

        val req = TerminalBridgePolicy.parseInspectRequest(json)
        assertEquals("req01", req.requestId)
        assertEquals(1, req.items.size)
        assertEquals(2048, req.items[0].maxSide)
    }

    @Test
    fun formatBytes_rendersHumanReadableUnits() {
        assertEquals("512 B", TerminalBridgePolicy.formatBytes(512))
        assertEquals("2.0 KB", TerminalBridgePolicy.formatBytes(2048))
        assertEquals("9.0 MB", TerminalBridgePolicy.formatBytes(9L * 1024 * 1024))
        assertEquals("1.50 GB", TerminalBridgePolicy.formatBytes((1.5 * 1024 * 1024 * 1024).toLong()))
    }
}
