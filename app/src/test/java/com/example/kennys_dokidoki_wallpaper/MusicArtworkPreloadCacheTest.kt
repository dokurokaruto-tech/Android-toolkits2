package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = KennysApplication::class)
class MusicArtworkPreloadCacheTest {

    @After
    fun tearDown() {
        MusicArtworkPreloadCache.clear()
    }

    private fun createDummyArtFile(dir: File, name: String, color: Int): File {
        val file = File(dir, name)
        val bmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        FileOutputStream(file).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        bmp.recycle()
        return file
    }

    private fun trackWithArt(id: String, artFile: File): MusicTrack {
        return MusicTrack(
            id = id,
            driveFileId = "drv_$id",
            title = "Title $id",
            artist = "Artist $id",
            album = "Album $id",
            durationMs = 120_000L,
            localPath = artFile.absolutePath,
            artPath = artFile.absolutePath,
            driveFolderId = null
        )
    }

    @Test
    fun preloadTracks_buildsRoundedBitmapAndColorsInBackground() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_art_preload_${System.nanoTime()}").apply { mkdirs() }
        try {
            val f1 = createDummyArtFile(tmpDir, "a1.png", Color.RED)
            val f2 = createDummyArtFile(tmpDir, "a2.png", Color.BLUE)
            val f3 = createDummyArtFile(tmpDir, "a3.png", Color.GREEN)
            val t1 = trackWithArt("a1", f1)
            val t2 = trackWithArt("a2", f2)
            val t3 = trackWithArt("a3", f3)

            MusicArtworkPreloadCache.updateTargetGeometry(artPx = 256, cornerPx = 24f)
            MusicArtworkPreloadCache.preloadTracks(listOf(t1, t2, t3))

            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline &&
                MusicArtworkPreloadCache.cachedKeysForTest().size < 3
            ) {
                Thread.sleep(20L)
            }

            assertEquals(
                setOf(f1.absolutePath, f2.absolutePath, f3.absolutePath),
                MusicArtworkPreloadCache.cachedKeysForTest()
            )

            // 元ファイルを削除してもメモリキャッシュから即座に取得できること
            assertTrue(f2.delete())
            val cached = MusicArtworkPreloadCache.getOrLoad(t2, f2.absolutePath, 256, 24f)
            assertNotNull(cached)
            assertEquals(256, cached!!.bitmap.width)
            assertEquals(256, cached.bitmap.height)
            assertFalse(cached.bitmap.isRecycled)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun evictStandby_keepsOnlyActiveArtwork() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tmpDir = File(context.cacheDir, "test_art_evict_${System.nanoTime()}").apply { mkdirs() }
        try {
            val f1 = createDummyArtFile(tmpDir, "e1.png", Color.CYAN)
            val f2 = createDummyArtFile(tmpDir, "e2.png", Color.MAGENTA)
            val t1 = trackWithArt("e1", f1)
            val t2 = trackWithArt("e2", f2)

            MusicArtworkPreloadCache.getOrLoad(t1, f1.absolutePath, 200, 16f)
            MusicArtworkPreloadCache.getOrLoad(t2, f2.absolutePath, 200, 16f)
            assertEquals(2, MusicArtworkPreloadCache.cachedKeysForTest().size)

            MusicArtworkPreloadCache.evictStandby(setOf(f1.absolutePath))
            assertEquals(setOf(f1.absolutePath), MusicArtworkPreloadCache.cachedKeysForTest())
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
