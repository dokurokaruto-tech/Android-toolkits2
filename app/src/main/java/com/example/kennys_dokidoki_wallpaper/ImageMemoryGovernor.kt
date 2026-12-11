package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.bumptech.glide.Glide
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * RAM上の画像だけを、見ている枚＋隣に絞る。ディスクは保持する。
 * 心拍はアプリを開いている間だけ回し、静止中・他画面では自動で60秒間隔へ減速する。
 * 背面移行時は通信と心拍を即停止し、短時間のアプリ往復による再デコードロスを防ぐため
 * 20秒の猶予後にRAMキャッシュを全解放する。
 */
object ImageMemoryGovernor {
    private val lock = Any()
    private val handler = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var installed = false
    private var heartbeatActive = false
    private var lastCycleMs = 0L
    private var lastHeartbeatMs = 0L
    private var lastDiskPruneMs = 0L
    private var diskPrunePending = false
    private var hadRecentImageActivity = false
    private var bindsSinceCycle = 0
    private var lastKeep = emptySet<String>()
    private var appContext: Context? = null

    private val heartbeat = object : Runnable {
        override fun run() {
            val context = appContext ?: return
            if (!heartbeatActive) {
                return
            }
            val nextDelay = onHeartbeat(context)
            val stillActive = synchronized(lock) { heartbeatActive }
            if (stillActive) {
                handler.postDelayed(this, nextDelay)
            }
        }
    }

    private val deferredSleepClear = Runnable {
        val context = synchronized(lock) {
            if (heartbeatActive) return@Runnable
            appContext
        } ?: return@Runnable
        clearAllRamCaches(context)
    }

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            appContext = app
            if (installed) return
            installed = true
        }
    }

    /** アプリが前面へ戻った。背面解放の猶予予約をキャンセルし、心拍だけ再開する。 */
    fun onAppWaking(context: Context) {
        start(context)
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            lastHeartbeatMs = now
            lastCycleMs = now
            heartbeatActive = true
        }
        handler.removeCallbacks(deferredSleepClear)
        handler.removeCallbacks(heartbeat)
        handler.postDelayed(heartbeat, ImageMemoryPressurePolicy.HEARTBEAT_MS)
    }

    /**
     * アプリが背面へ行った。心拍と進行中ダウンロードを即止め、
     * 20秒以内に戻らなければ RAM 上の画像を全解放する。
     */
    fun onAppSleeping(context: Context) {
        start(context)
        synchronized(lock) {
            heartbeatActive = false
            hadRecentImageActivity = false
        }
        handler.removeCallbacks(heartbeat)
        OriginalImageMemoryCache.cancelTransfers()
        handler.removeCallbacks(deferredSleepClear)
        handler.postDelayed(deferredSleepClear, ImageMemoryPressurePolicy.SLEEP_RAM_GRACE_MS)
    }

    fun noteWorkingSet(keys: Set<String>) {
        synchronized(lock) {
            lastKeep = keys
            hadRecentImageActivity = true
        }
    }

    fun onViewerWorkingSet(context: Context, keys: Set<String>) {
        noteWorkingSet(keys)
        apply(context, heapBand(), keys, allowDiskPrune = false)
    }

    /**
     * グリッド表示中はスクロール I/O と競合するディスク掃除を即時実行せず、
     * RAM 側のトリムと次回アイドル時の掃除フラグ立てのみ行う。
     */
    fun onGridBind(context: Context) {
        start(context)
        val now = SystemClock.uptimeMillis()
        val run = synchronized(lock) {
            hadRecentImageActivity = true
            diskPrunePending = true
            bindsSinceCycle += 1
            val due = ImageMemoryPressurePolicy.shouldRunPeriodicCycle(
                bindsSinceCycle,
                now - lastCycleMs
            )
            if (due) {
                bindsSinceCycle = 0
                lastCycleMs = now
            }
            due
        }
        if (run) {
            apply(context, heapBand(), currentKeep(), allowDiskPrune = false)
        }
    }

    fun onHeartbeat(context: Context): Long {
        val now = SystemClock.uptimeMillis()
        val (shouldRun, recentActivity) = synchronized(lock) {
            if (!ImageMemoryPressurePolicy.shouldRunHeartbeat(now - lastHeartbeatMs)) {
                return ImageMemoryPressurePolicy.HEARTBEAT_MS
            }
            lastHeartbeatMs = now
            val activity = hadRecentImageActivity
            hadRecentImageActivity = false
            true to activity
        }
        val band = heapBand()
        if (shouldRun && (recentActivity || band != ImageMemoryPressurePolicy.Band.CALM || isDiskPruneDue(band, now))) {
            apply(context, band, currentKeep(), allowDiskPrune = true)
        }
        return ImageMemoryPressurePolicy.nextHeartbeatDelayMs(band, recentActivity)
    }

    fun onTrimMemory(context: Context, level: Int) {
        val band = ImageMemoryPressurePolicy.worse(
            heapBand(),
            ImageMemoryPressurePolicy.bandFromTrimLevel(level)
        )
        if (band == ImageMemoryPressurePolicy.Band.CRITICAL) {
            handler.removeCallbacks(deferredSleepClear)
        }
        apply(context, band, currentKeep(), allowDiskPrune = ImageMemoryPressurePolicy.shouldSweepDisk(band))
    }

    fun onLowMemory(context: Context) {
        handler.removeCallbacks(deferredSleepClear)
        apply(context, ImageMemoryPressurePolicy.Band.CRITICAL, currentKeep(), allowDiskPrune = true)
    }

    private fun clearAllRamCaches(context: Context) {
        OriginalImageMemoryCache.clear()
        try {
            Glide.get(context.applicationContext).clearMemory()
        } catch (_: Exception) {
            // Glide がまだ起きていない起動直後は無視する。
        }
    }

    private fun currentKeep(): Set<String> = synchronized(lock) { lastKeep }

    private fun isDiskPruneDue(band: ImageMemoryPressurePolicy.Band, nowMs: Long): Boolean {
        return synchronized(lock) {
            val elapsed = if (lastDiskPruneMs == 0L) {
                ImageMemoryPressurePolicy.DISK_PRUNE_MIN_INTERVAL_MS
            } else {
                nowMs - lastDiskPruneMs
            }
            ImageMemoryPressurePolicy.shouldRunDiskPrune(band, elapsed, diskPrunePending)
        }
    }

    private fun heapBand(): ImageMemoryPressurePolicy.Band {
        val runtime = Runtime.getRuntime()
        val used = runtime.totalMemory() - runtime.freeMemory()
        return ImageMemoryPressurePolicy.bandFromHeap(used, runtime.maxMemory())
    }

    private fun apply(
        context: Context,
        band: ImageMemoryPressurePolicy.Band,
        keep: Set<String>,
        allowDiskPrune: Boolean
    ) {
        val budget = ImageMemoryPressurePolicy.originalBudgetBytes(Runtime.getRuntime().maxMemory())
        OriginalImageMemoryCache.retainThenTrim(
            keep = keep,
            maxKept = ImageMemoryPressurePolicy.originalLimit(band),
            budgetBytes = budget
        )
        if (ImageMemoryPressurePolicy.shouldClearGlideMemory(band)) {
            OriginalImageMemoryCache.clear()
        }
        val app = context.applicationContext
        try {
            if (ImageMemoryPressurePolicy.shouldClearGlideMemory(band)) {
                Glide.get(app).clearMemory()
            } else if (ImageMemoryPressurePolicy.shouldTrimGlide(band)) {
                Glide.get(app).trimMemory(ImageMemoryPressurePolicy.glideTrimLevel(band))
            }
        } catch (_: Exception) {
            // Glide がまだ起きていない起動直後は無視する。
        }
        if (allowDiskPrune) {
            val nowMs = SystemClock.uptimeMillis()
            val runPrune = synchronized(lock) {
                val elapsed = if (lastDiskPruneMs == 0L) {
                    ImageMemoryPressurePolicy.DISK_PRUNE_MIN_INTERVAL_MS
                } else {
                    nowMs - lastDiskPruneMs
                }
                val due = ImageMemoryPressurePolicy.shouldRunDiskPrune(band, elapsed, diskPrunePending)
                if (due) {
                    lastDiskPruneMs = nowMs
                    diskPrunePending = false
                }
                due
            }
            if (runPrune) {
                io.launch {
                    ThumbnailLocalCache.prune(app)
                }
            }
        }
    }
}
