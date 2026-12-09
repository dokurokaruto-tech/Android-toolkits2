package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class CachedFileHash(
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val md5: String
)

/**
 * 音声ファイルの MD5 ハッシュを (ファイルサイズ, 最終更新日時) と紐づけて永続キャッシュするストア。
 *
 *   [MusicDriveDiffSync / MusicTrackEditor / MusicDownloadManager]
 *                           │
 *                           v
 *                 MusicFileHashCache ──▶ AtomicFiles (filesDir/music/md5_cache.json)
 *
 * サイズと更新日時が一致するファイルは再読み込みゼロで MD5 を即返却する。
 */
internal object MusicFileHashCache {

    private const val DIR_MUSIC = "music"
    private const val FILE_CACHE = "md5_cache.json"
    private const val KEY_SIZE = "s"
    private const val KEY_MODIFIED = "m"
    private const val KEY_MD5 = "h"
    private const val HASH_BUFFER_BYTES = 64 * 1024

    private val loadLock = Any()
    private var loaded = false
    private val entries = ConcurrentHashMap<String, CachedFileHash>()
    private val dirty = AtomicBoolean(false)

    fun ensureLoaded(context: Context) {
        synchronized(loadLock) {
            if (loaded) {
                return
            }
            val raw = runCatching { AtomicFiles.readUtf8(cacheFile(context)) }.getOrNull()
            if (!raw.isNullOrBlank()) {
                val decoded = decode(raw)
                var pruned = false
                for ((path, hash) in decoded) {
                    if (File(path).isFile) {
                        entries[path] = hash
                    } else {
                        pruned = true
                    }
                }
                if (pruned) {
                    dirty.set(true)
                }
            }
            loaded = true
        }
    }

    /** キャッシュが有効なら即返却し、未計算または変更時のみ MD5 を計算してメモリへ記録する */
    fun getOrComputeMd5(context: Context, file: File): String {
        ensureLoaded(context)
        if (!file.isFile) {
            return ""
        }
        val path = file.absolutePath
        val size = file.length()
        val modified = file.lastModified()
        val cached = entries[path]
        if (cached != null && cached.sizeBytes == size && cached.lastModifiedMs == modified) {
            return cached.md5
        }
        val computed = computeFileMd5(file)
        if (computed.isNotEmpty()) {
            entries[path] = CachedFileHash(sizeBytes = size, lastModifiedMs = modified, md5 = computed)
            dirty.set(true)
        }
        return computed
    }

    /** ストリーム上で既に計算済みの MD5 をメモリへ記録する（再読み込み I/O なし、後で flushIfDirty） */
    fun recordKnownHashDeferred(context: Context, file: File, md5Hex: String) {
        ensureLoaded(context)
        if (!file.isFile || md5Hex.isBlank()) {
            return
        }
        entries[file.absolutePath] = CachedFileHash(
            sizeBytes = file.length(),
            lastModifiedMs = file.lastModified(),
            md5 = md5Hex
        )
        dirty.set(true)
    }

    /** 編集・ダウンロード直後に 1 ファイルの MD5 を即時計算して永続化する */
    fun recordFileHash(context: Context, file: File) {
        ensureLoaded(context)
        if (!file.isFile) {
            return
        }
        val computed = computeFileMd5(file)
        if (computed.isEmpty()) {
            return
        }
        entries[file.absolutePath] = CachedFileHash(
            sizeBytes = file.length(),
            lastModifiedMs = file.lastModified(),
            md5 = computed
        )
        dirty.set(true)
        flushIfDirty(context)
    }

    /** 削除済みトラック等のパスをキャッシュから即時除外する */
    fun removePath(path: String) {
        if (path.isBlank()) {
            return
        }
        if (entries.remove(path) != null) {
            dirty.set(true)
        }
    }

    /** 既にディスク上に存在しないファイルのキャッシュ項目を掃除する */
    fun pruneMissing(context: Context): Int {
        ensureLoaded(context)
        return pruneMissingInMemory()
    }

    /** メモリ上のキャッシュ更新があれば存在しないファイルを掃除した上でディスクへ原子的に書き出す */
    fun flushIfDirty(context: Context) {
        pruneMissingInMemory()
        if (!dirty.compareAndSet(true, false)) {
            return
        }
        val snapshot = HashMap<String, CachedFileHash>(entries)
        runCatching {
            AtomicFiles.writeUtf8(cacheFile(context), encode(snapshot))
        }
    }

    private fun pruneMissingInMemory(): Int {
        var removed = 0
        val iter = entries.keys.iterator()
        while (iter.hasNext()) {
            val path = iter.next()
            if (!File(path).isFile) {
                iter.remove()
                removed++
            }
        }
        if (removed > 0) {
            dirty.set(true)
        }
        return removed
    }

    fun encode(map: Map<String, CachedFileHash>): String {
        val root = JSONObject()
        for ((path, item) in map) {
            val obj = JSONObject()
            obj.put(KEY_SIZE, item.sizeBytes)
            obj.put(KEY_MODIFIED, item.lastModifiedMs)
            obj.put(KEY_MD5, item.md5)
            root.put(path, obj)
        }
        return root.toString()
    }

    fun decode(raw: String): Map<String, CachedFileHash> {
        return runCatching {
            val root = JSONObject(raw)
            val out = HashMap<String, CachedFileHash>(root.length())
            val keys = root.keys()
            while (keys.hasNext()) {
                val path = keys.next()
                val obj = root.optJSONObject(path) ?: continue
                val md5 = obj.optString(KEY_MD5, "").lowercase()
                if (md5.isBlank()) {
                    continue
                }
                out[path] = CachedFileHash(
                    sizeBytes = obj.optLong(KEY_SIZE, -1L),
                    lastModifiedMs = obj.optLong(KEY_MODIFIED, -1L),
                    md5 = md5
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    fun computeFileMd5(file: File): String {
        return runCatching {
            val md = MessageDigest.getInstance("MD5")
            val buf = ByteArray(HASH_BUFFER_BYTES)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) {
                        break
                    }
                    md.update(buf, 0, read)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    private fun cacheFile(context: Context): File {
        val dir = PersistentStorageResolver.musicDir(context.applicationContext)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FILE_CACHE)
    }
}
