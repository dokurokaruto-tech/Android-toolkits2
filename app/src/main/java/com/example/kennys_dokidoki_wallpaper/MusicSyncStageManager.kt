package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

internal enum class StagePurgeScope {
    ALL_UNPROTECTED,
    NON_LATEST_ONLY
}

/**
 * 音楽クラウド同期のセッション別ステージングディレクトリを管理するヘルパー。
 *
 *   scan_* / apply_* / inspect_* ──▶ 参照カウント (protectedCounts) で保護
 *                                         │
 *                                         v
 *                              clearStage() は未保護の旧ディレクトリのみ削除
 */
internal object MusicSyncStageManager {

    private const val DIR_STAGE = "music_diff_stage"

    private val lock = Any()
    private val seq = AtomicInteger(0)
    private val protectedCounts = HashMap<String, Int>()
    private var latestScanPath: String? = null

    fun createDir(app: Context, prefix: String): File {
        val dir = File(rootDir(app), "${prefix}_${System.currentTimeMillis()}_${seq.incrementAndGet()}")
        dir.mkdirs()
        return dir
    }

    fun markLatestScan(dir: File) {
        synchronized(lock) {
            latestScanPath = canonicalPathSafe(dir)
        }
    }

    fun retain(dir: File) {
        synchronized(lock) {
            retainLocked(dir)
        }
    }

    fun retainAll(dirs: Set<File>) {
        if (dirs.isEmpty()) {
            return
        }
        synchronized(lock) {
            for (dir in dirs) {
                retainLocked(dir)
            }
        }
    }

    fun release(dir: File) {
        synchronized(lock) {
            releaseLocked(dir)
        }
    }

    fun releaseAndDelete(dirs: Set<File>) {
        if (dirs.isEmpty()) {
            return
        }
        val toDelete = ArrayList<File>(dirs.size)
        synchronized(lock) {
            for (dir in dirs) {
                val droppedToZero = releaseLocked(dir)
                if (droppedToZero && canonicalPathSafe(dir) != latestScanPath) {
                    toDelete.add(dir)
                }
            }
        }
        for (dir in toDelete) {
            runCatching { dir.deleteRecursively() }
        }
    }

    fun clear(app: Context, scope: StagePurgeScope) {
        runCatching {
            val root = rootDir(app)
            if (!root.exists()) {
                return
            }
            val (protectedPaths, latestScan) = synchronized(lock) {
                HashSet(protectedCounts.keys) to latestScanPath
            }
            val children = root.listFiles().orEmpty()
            for (child in children) {
                val path = canonicalPathSafe(child)
                if (path in protectedPaths) {
                    continue
                }
                if (scope == StagePurgeScope.NON_LATEST_ONLY && path == latestScan) {
                    continue
                }
                child.deleteRecursively()
            }
            if (root.listFiles().isNullOrEmpty() && protectedPaths.isEmpty()) {
                root.delete()
            }
        }
    }

    fun collectDirsForItems(app: Context, items: List<UnifiedSyncItem>): Set<File> {
        val rootPath = canonicalPathSafe(rootDir(app))
        val out = LinkedHashSet<File>()
        for (item in items) {
            val cand = item.diffCandidate ?: continue
            val files = listOfNotNull(cand.stagedAudioFile, cand.stagedArtFile, cand.stagedThumbFile)
            for (f in files) {
                val parent = f.parentFile ?: continue
                val parentPath = canonicalPathSafe(parent)
                if (parentPath != rootPath && parentPath.startsWith("$rootPath${File.separator}")) {
                    out.add(parent)
                }
            }
        }
        return out
    }

    private fun retainLocked(dir: File) {
        val path = canonicalPathSafe(dir)
        protectedCounts[path] = (protectedCounts[path] ?: 0) + 1
    }

    private fun releaseLocked(dir: File): Boolean {
        val path = canonicalPathSafe(dir)
        val next = (protectedCounts[path] ?: 0) - 1
        if (next <= 0) {
            protectedCounts.remove(path)
            return true
        }
        protectedCounts[path] = next
        return false
    }

    private fun canonicalPathSafe(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private fun rootDir(app: Context): File = File(app.cacheDir, DIR_STAGE)
}
