package com.example.kennys_dokidoki_wallpaper

import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal data class SyncProgressSnapshot(
    val running: Boolean = false,
    val phaseTitle: String = "",
    val detailMessage: String = "",
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val bytesTransferred: Long = 0L,
    val speedBytesPerSec: Double = 0.0,
    val activeTasks: List<String> = emptyList(),
    val elapsedMs: Long = 0L,
    val itemProgress: Map<String, Int> = emptyMap(),
    val completedKeys: Set<String> = emptySet(),
    val failedKeys: Set<String> = emptySet(),
    val completedSummary: String? = null
) {
    val percent: Int
        get() = if (totalCount > 0) ((completedCount * 100) / totalCount).coerceIn(0, 100) else 0
}

/**
 * 並列ダウンロード・アップロード中のリアルタイム転送速度（直近 2.5 秒の移動平均）・
 * 総転送量・アイテム単位の進捗 (0..100%) と完了状態をスレッドセーフに集計する。
 */
internal class SyncTransferTracker(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onSnapshot: (SyncProgressSnapshot) -> Unit
) {
    companion object {
        private const val SPEED_WINDOW_MS = 2_500L
        private const val MIN_EMIT_INTERVAL_MS = 140L
        private const val TICK_MIN_GAP_MS = 850L
        private const val MAX_VISIBLE_ACTIVE_TASKS = 3
        private const val BYTES_PER_KB = 1024.0
        private const val BYTES_PER_MB = 1024.0 * 1024.0

        fun formatSpeed(bytesPerSec: Double): String {
            if (bytesPerSec <= 0.0) {
                return "-- MB/s"
            }
            if (bytesPerSec >= BYTES_PER_MB) {
                return String.format(Locale.US, "%.2f MB/s", bytesPerSec / BYTES_PER_MB)
            }
            return String.format(Locale.US, "%.0f KB/s", bytesPerSec / BYTES_PER_KB)
        }

        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) {
                return "0.0 MB"
            }
            if (bytes >= 1024L * 1024L) {
                return String.format(Locale.US, "%.1f MB", bytes / BYTES_PER_MB)
            }
            return String.format(Locale.US, "%.0f KB", bytes / BYTES_PER_KB)
        }

        fun formatElapsed(ms: Long): String {
            val sec = (ms / 1000L).coerceAtLeast(0L)
            val m = sec / 60L
            val s = sec % 60L
            return if (m > 0L) "${m}分${s}秒" else "${s}秒"
        }
    }

    private data class Sample(val timeMs: Long, val bytes: Long)

    private val lock = Any()
    private val startedAtMs = clockMs()
    private val window = ArrayDeque<Sample>()
    private val activeList = ArrayList<String>()
    private val progressByKey = LinkedHashMap<String, Int>()
    private val completedKeySet = LinkedHashSet<String>()
    private val failedKeySet = LinkedHashSet<String>()
    private val totalBytes = AtomicLong(0L)
    private val completed = AtomicInteger(0)
    private var totalCount: Int = 0
    private var phaseTitle: String = "同期を準備中..."
    private var detailMessage: String = ""
    private var lastEmitMs: Long = 0L
    private var stopped: Boolean = false

    fun startPhase(title: String, total: Int, detail: String = "") {
        synchronized(lock) {
            phaseTitle = title
            totalCount = total.coerceAtLeast(0)
            completed.set(0)
            detailMessage = detail
            activeList.clear()
        }
        emitNow(force = true)
    }

    fun updateDetail(detail: String) {
        synchronized(lock) {
            detailMessage = detail
        }
        emitNow(force = false)
    }

    fun taskStarted(label: String, itemKey: String? = null) {
        synchronized(lock) {
            if (label !in activeList) {
                activeList.add(label)
            }
            if (!itemKey.isNullOrBlank()) {
                progressByKey[itemKey] = 0
            }
        }
        emitNow(force = true)
    }

    fun updateItemProgress(itemKey: String, percent: Int) {
        if (itemKey.isBlank()) {
            return
        }
        synchronized(lock) {
            progressByKey[itemKey] = percent.coerceIn(0, 100)
        }
        emitNow(force = false)
    }

    fun taskFinished(label: String, itemKey: String? = null, success: Boolean = true) {
        synchronized(lock) {
            activeList.remove(label)
            if (!itemKey.isNullOrBlank()) {
                progressByKey.remove(itemKey)
                if (success) {
                    completedKeySet.add(itemKey)
                    failedKeySet.remove(itemKey)
                } else {
                    failedKeySet.add(itemKey)
                }
            }
        }
        completed.incrementAndGet()
        emitNow(force = true)
    }

    fun recordBytes(deltaBytes: Long) {
        if (deltaBytes <= 0L) {
            return
        }
        totalBytes.addAndGet(deltaBytes)
        val now = clockMs()
        synchronized(lock) {
            window.addLast(Sample(now, deltaBytes))
            trimWindowLocked(now)
        }
        emitNow(force = false)
    }

    /** バイト転送が無い待機中も経過時間と速度減衰を1秒ごとに UI へ反映する */
    fun tick() {
        val now = clockMs()
        val snap = synchronized(lock) {
            if (stopped || now - lastEmitMs < TICK_MIN_GAP_MS) {
                return
            }
            lastEmitMs = now
            trimWindowLocked(now)
            buildSnapshotLocked(now)
        }
        onSnapshot(snap)
    }

    fun stop() {
        synchronized(lock) {
            stopped = true
        }
    }

    fun currentSnapshot(): SyncProgressSnapshot {
        val now = clockMs()
        synchronized(lock) {
            trimWindowLocked(now)
            return buildSnapshotLocked(now)
        }
    }

    private fun emitNow(force: Boolean) {
        val now = clockMs()
        val snap = synchronized(lock) {
            if (stopped) {
                return
            }
            if (!force && now - lastEmitMs < MIN_EMIT_INTERVAL_MS) {
                return
            }
            lastEmitMs = now
            trimWindowLocked(now)
            buildSnapshotLocked(now)
        }
        onSnapshot(snap)
    }

    private fun buildSnapshotLocked(now: Long): SyncProgressSnapshot = SyncProgressSnapshot(
        running = true,
        phaseTitle = phaseTitle,
        detailMessage = detailMessage,
        completedCount = completed.get(),
        totalCount = totalCount,
        bytesTransferred = totalBytes.get(),
        speedBytesPerSec = computeSpeedLocked(now),
        activeTasks = activeList.take(MAX_VISIBLE_ACTIVE_TASKS),
        elapsedMs = (now - startedAtMs).coerceAtLeast(0L),
        itemProgress = HashMap(progressByKey),
        completedKeys = HashSet(completedKeySet),
        failedKeys = HashSet(failedKeySet)
    )

    private fun trimWindowLocked(now: Long) {
        val cutoff = now - SPEED_WINDOW_MS
        while (window.isNotEmpty() && window.first().timeMs < cutoff) {
            window.removeFirst()
        }
    }

    private fun computeSpeedLocked(now: Long): Double {
        if (window.isEmpty()) {
            return 0.0
        }
        var sum = 0L
        for (s in window) {
            sum += s.bytes
        }
        val spanMs = (now - window.first().timeMs).coerceAtLeast(400L)
        return sum * 1000.0 / spanMs.toDouble()
    }
}
