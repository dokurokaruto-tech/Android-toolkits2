package com.example.kennys_dokidoki_wallpaper

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 再生中・次曲・前曲のジャケット画像（センタークロップ＋角丸加工済み Bitmap）と
 * 抽出カラー（単色テーマ＆流体グラデーションパレット）を裏スレッドで先読みするキャッシュ。
 *
 *   [MusicPlayerController] ──(次曲/前曲)──▶ MusicArtworkPreloadCache (専用スレッド)
 *                                                ├─ 画像デコード
 *                                                ├─ MusicColorExtractor (単色 / Fluid 色抽出)
 *                                                └─ 角丸 Bitmap 事前生成 ──▶ 0ms 描画
 */
internal object MusicArtworkPreloadCache {

    private const val PRELOAD_THREAD_NAME = "MusicArtPreload"
    private const val MAX_CACHED_ENTRIES = 4
    private const val MAX_ART_DECODE_PX = 960
    private const val DEFAULT_ART_PX = 720
    private const val DEFAULT_CORNER_PX = 36f

    internal data class CachedArtwork(
        val artKey: String,
        val bitmap: Bitmap,
        val artPx: Int,
        val cornerPx: Float
    )

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, CachedArtwork>(MAX_CACHED_ENTRIES + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedArtwork>?): Boolean {
            return size > MAX_CACHED_ENTRIES
        }
    }

    @Volatile
    private var targetArtPx: Int = DEFAULT_ART_PX

    @Volatile
    private var targetCornerPx: Float = DEFAULT_CORNER_PX

    @Volatile
    private var preloadGeneration: Long = 0L

    private val preloadExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, PRELOAD_THREAD_NAME).apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    fun updateTargetGeometry(artPx: Int, cornerPx: Float) {
        val clampedPx = artPx.coerceIn(64, MAX_ART_DECODE_PX)
        val clampedCorner = cornerPx.coerceAtLeast(0f)
        targetArtPx = clampedPx
        targetCornerPx = clampedCorner
    }

    /**
     * 現在曲・次曲・前曲のジャケットデコード、色抽出、角丸切り抜きをバックグラウンドで先読みする。
     */
    fun preloadTracks(tracks: List<MusicTrack>) {
        if (tracks.isEmpty()) {
            return
        }
        val snapshotTracks = tracks.distinctBy { it.artPath ?: it.thumbPath ?: it.id }
        val gen = synchronized(lock) { ++preloadGeneration }
        preloadExecutor.execute {
            val artPx = targetArtPx.coerceIn(64, MAX_ART_DECODE_PX)
            val cornerPx = targetCornerPx.coerceAtLeast(0f)
            for (track in snapshotTracks) {
                if (preloadGeneration != gen) {
                    return@execute
                }
                val artKey = track.artPath?.takeIf { it.isNotBlank() }
                    ?: track.thumbPath?.takeIf { it.isNotBlank() }
                    ?: continue
                val alreadyReady = synchronized(lock) {
                    val existing = entries[artKey]
                    existing != null &&
                        !existing.bitmap.isRecycled &&
                        existing.artPx == artPx &&
                        kotlin.math.abs(existing.cornerPx - cornerPx) < 0.5f
                }
                if (alreadyReady) {
                    continue
                }
                buildAndStore(track, artKey, artPx, cornerPx)
            }
        }
    }

    /**
     * 先読み済み（角丸加工済み）ジャケット Bitmap を即座に返す。
     * キャッシュミス時は同期生成してキャッシュに格納する。
     */
    fun getOrLoad(
        track: MusicTrack?,
        artKey: String?,
        artPx: Int,
        cornerPx: Float
    ): CachedArtwork? {
        if (artKey.isNullOrBlank()) {
            return null
        }
        val clampedPx = artPx.coerceIn(64, MAX_ART_DECODE_PX)
        val clampedCorner = cornerPx.coerceAtLeast(0f)
        synchronized(lock) {
            val existing = entries[artKey]
            if (existing != null &&
                !existing.bitmap.isRecycled &&
                existing.artPx == clampedPx &&
                kotlin.math.abs(existing.cornerPx - clampedCorner) < 0.5f
            ) {
                return existing
            }
        }
        return buildAndStore(track, artKey, clampedPx, clampedCorner)
    }

    /** メモリ逼迫時: 再生中曲以外の待機ジャケットキャッシュを解放する（RenderThread 安全性のため recycle() はしない） */
    fun evictStandby(keepArtKeys: Set<String>) {
        synchronized(lock) {
            preloadGeneration++
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key !in keepArtKeys) {
                    it.remove()
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            preloadGeneration++
            entries.clear()
        }
    }

    internal fun cachedKeysForTest(): Set<String> = synchronized(lock) {
        entries.keys.toSet()
    }

    private fun buildAndStore(
        track: MusicTrack?,
        artKey: String,
        artPx: Int,
        cornerPx: Float
    ): CachedArtwork? {
        val file = File(artKey)
        if (!file.isFile) {
            return null
        }
        val decoded = decodeSampled(file, artPx) ?: return null

        // 色抽出は角丸切り抜き前（全ピクセル有効状態）に計算して MusicColorExtractor へキャッシュする
        MusicColorExtractor.resolve(track, decoded)
        MusicColorExtractor.extractFluidPalette(artKey, decoded)

        val rounded = renderRoundedSquare(decoded, artPx, cornerPx) ?: decoded
        val result = CachedArtwork(
            artKey = artKey,
            bitmap = rounded,
            artPx = artPx,
            cornerPx = cornerPx
        )
        synchronized(lock) {
            entries[artKey] = result
        }
        return result
    }

    private fun decodeSampled(file: File, targetPx: Int): Bitmap? {
        val limitPx = targetPx.coerceIn(256, MAX_ART_DECODE_PX)
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxDim <= 0) {
                return null
            }
            var sample = 1
            while (maxDim / (sample * 2) >= limitPx) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()
    }

    private fun renderRoundedSquare(src: Bitmap, sizePx: Int, cornerPx: Float): Bitmap? {
        if (src.isRecycled || sizePx <= 0) {
            return null
        }
        return runCatching {
            val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val edge = min(src.width, src.height)
            val left = (src.width - edge) / 2
            val top = (src.height - edge) / 2
            val srcRect = Rect(left, top, left + edge, top + edge)
            val dstRect = RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat())
            val radius = cornerPx.coerceIn(0f, sizePx / 2f)
            if (radius > 0.5f) {
                val clip = Path().apply { addRoundRect(dstRect, radius, radius, Path.Direction.CW) }
                canvas.clipPath(clip)
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(src, srcRect, dstRect, paint)
            out
        }.getOrNull()
    }
}
