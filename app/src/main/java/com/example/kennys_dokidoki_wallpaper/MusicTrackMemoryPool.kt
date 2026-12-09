package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.media.MediaDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * 再生中・次曲・前曲の最大3曲分のファイルメタ情報と解析済み冒頭無音情報を管理する軽量プール。
 *
 * 音声バイト列の RAM 丸コピー（最大 48MB）は廃止し、ExoPlayer のネイティブファイルストリーミング＋
 * プレイリスト先読みに委譲する。ここでは冒頭無音の事前解析とファイル同一性メタ情報のみを保持する。
 */
internal class ByteArrayMediaDataSource(
    private val data: ByteArray
) : MediaDataSource() {

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0L || position >= data.size) {
            return -1
        }
        val available = (data.size.toLong() - position).coerceAtMost(size.toLong()).toInt()
        if (available <= 0) {
            return -1
        }
        System.arraycopy(data, position.toInt(), buffer, offset, available)
        return available
    }

    override fun getSize(): Long = data.size.toLong()

    override fun close() = Unit
}

internal data class PreparedTrackSlot(
    val trackId: String,
    val localPath: String,
    val fileLength: Long,
    val fileLastModified: Long,
    val audioBytes: ByteArray?,
    val durationMs: Long,
    val leadingSilenceMs: Long
) {
    fun matchesFile(file: File): Boolean =
        localPath == file.absolutePath &&
            fileLength == file.length() &&
            fileLastModified == file.lastModified()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as PreparedTrackSlot

        if (trackId != other.trackId) return false
        if (localPath != other.localPath) return false
        if (fileLength != other.fileLength) return false
        if (fileLastModified != other.fileLastModified) return false
        if (audioBytes != null) {
            if (other.audioBytes == null) return false
            if (!audioBytes.contentEquals(other.audioBytes)) return false
        } else if (other.audioBytes != null) return false
        if (durationMs != other.durationMs) return false
        if (leadingSilenceMs != other.leadingSilenceMs) return false

        return true
    }

    override fun hashCode(): Int {
        var result = trackId.hashCode()
        result = 31 * result + localPath.hashCode()
        result = 31 * result + fileLength.hashCode()
        result = 31 * result + fileLastModified.hashCode()
        result = 31 * result + (audioBytes?.contentHashCode() ?: 0)
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + leadingSilenceMs.hashCode()
        return result
    }
}

internal object MusicTrackMemoryPool {

    private const val PRELOAD_THREAD_NAME = "MusicWindowPreload"

    private val lock = Any()
    private val standbySlots = LinkedHashMap<String, PreparedTrackSlot>(MusicPreloadWindowPolicy.MAX_WINDOW_SLOTS)
    private var currentKeepIds: Set<String> = emptySet()
    private var currentActiveId: String? = null
    private var currentActiveBytes: Long = 0L

    // 単一スレッドで直列実行し、「次曲のロード完了後に前曲をロードする」順序を厳密に保証する
    private val preloadDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, PRELOAD_THREAD_NAME).apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }.asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + preloadDispatcher)
    private var preloadJob: Job? = null

    /** 待機スロットに有効な読み込み済みトラックがあれば取り出して即座に返す */
    fun takeStandby(track: MusicTrack, file: File): PreparedTrackSlot? {
        val slot = synchronized(lock) {
            standbySlots.remove(track.id)
        } ?: return null

        if (!file.isFile || !slot.matchesFile(file)) {
            return null
        }
        synchronized(lock) {
            currentActiveId = slot.trackId
            currentActiveBytes = slot.audioBytes?.size?.toLong() ?: 0L
        }
        return slot
    }

    /** アクティブ曲の識別情報を更新する（合計RAM計算および先読み除外に使用） */
    fun registerActive(slot: PreparedTrackSlot) {
        synchronized(lock) {
            currentActiveId = slot.trackId
            currentActiveBytes = slot.audioBytes?.size?.toLong() ?: 0L
            standbySlots.remove(slot.trackId)
        }
    }

    /**
     * 直前まで再生していた曲を、ウィンドウ内（距離1）なら破棄せず待機スロットへ戻し、
     * ウィンドウ外（距離2以上）なら即座に解放する。
     */
    fun parkActive(slot: PreparedTrackSlot, keepIds: Set<String>) {
        val shouldKeep = slot.trackId in keepIds
        synchronized(lock) {
            if (currentActiveId == slot.trackId) {
                currentActiveId = null
                currentActiveBytes = 0L
            }
            if (shouldKeep) {
                standbySlots[slot.trackId] = slot
            }
        }
    }

    /** 保持ウィンドウ外（現在曲から距離2以上）の待機スロットをすべて即時解放する */
    fun evictOutside(keepIds: Set<String>) {
        synchronized(lock) {
            currentKeepIds = keepIds
            val evictIds = MusicPreloadWindowPolicy.evictableIds(standbySlots.keys.toSet(), keepIds)
            for (id in evictIds) {
                standbySlots.remove(id)
            }
        }
    }

    /**
     * ウィンドウ外を即座に解放したうえで、
     * 「1. 次の曲 → 2. 前の曲」の順に直列プリロードを実行する。
     */
    fun schedulePreload(
        context: Context?,
        queue: List<MusicTrack>,
        currentIndex: Int,
        activeTrackId: String?
    ) {
        val plan = MusicPreloadWindowPolicy.buildWindowPlan(queue, currentIndex)
        evictOutside(plan.keepTrackIds)

        preloadJob?.cancel()
        if (plan.orderedPreloadTargets.isEmpty()) {
            preloadJob = null
            return
        }

        val app = context?.applicationContext
        val keepSnapshot = plan.keepTrackIds
        preloadJob = scope.launch {
            for (target in plan.orderedPreloadTargets) {
                if (!isActive) {
                    return@launch
                }
                if (target.id == activeTrackId) {
                    continue
                }
                val file = File(target.localPath)
                if (!file.isFile || file.length() <= 0L) {
                    continue
                }
                if (hasValidStandby(target.id, file)) {
                    continue
                }
                if (!isStillWanted(target.id, keepSnapshot)) {
                    continue
                }

                val prepared = runCatching {
                    prepareStandbySlot(app, target, file)
                }.getOrNull() ?: continue

                synchronized(lock) {
                    val stillInWindow = target.id in currentKeepIds && target.id != currentActiveId
                    if (stillInWindow) {
                        standbySlots[target.id] = prepared
                    }
                }
            }
        }
    }

    /** キャッシュミス時（初回再生や2曲以上ジャンプ時）に冒頭無音のみを解析して軽量スロットを作る */
    suspend fun prepareFreshSlot(
        context: Context?,
        track: MusicTrack,
        file: File,
        budgetMs: Long,
        onLateSilence: (Long) -> Unit
    ): Pair<PreparedTrackSlot, Long?> = withContext(Dispatchers.IO) {
        val resolvedSilence = MusicLeadingSilenceAnalyzer.resolveWithBudget(
            context = context,
            track = track,
            file = file,
            durationMs = track.durationMs,
            budgetMs = budgetMs,
            onLateResolved = onLateSilence
        )
        val effectiveSilence = resolvedSilence ?: track.leadingSilenceMs
        val slot = PreparedTrackSlot(
            trackId = track.id,
            localPath = file.absolutePath,
            fileLength = file.length(),
            fileLastModified = file.lastModified(),
            audioBytes = null,
            durationMs = track.durationMs.coerceAtLeast(0L),
            leadingSilenceMs = effectiveSilence
        )
        slot to resolvedSilence
    }

    /** OSメモリ逼迫時に再生中トラックは維持しつつ待機スロット（前曲・次曲）のみ解放する */
    fun clearStandby() {
        preloadJob?.cancel()
        preloadJob = null
        synchronized(lock) {
            standbySlots.clear()
        }
    }

    /** 再生完全停止時に全待機スロットと追跡状態をクリアする */
    fun clearAll() {
        preloadJob?.cancel()
        preloadJob = null
        synchronized(lock) {
            currentKeepIds = emptySet()
            currentActiveId = null
            currentActiveBytes = 0L
            standbySlots.clear()
        }
    }

    private fun prepareStandbySlot(
        app: Context?,
        track: MusicTrack,
        file: File
    ): PreparedTrackSlot {
        val silenceMs = resolveSilenceSync(app, track, file)
        return PreparedTrackSlot(
            trackId = track.id,
            localPath = file.absolutePath,
            fileLength = file.length(),
            fileLastModified = file.lastModified(),
            audioBytes = null,
            durationMs = track.durationMs.coerceAtLeast(0L),
            leadingSilenceMs = silenceMs
        )
    }

    private fun resolveSilenceSync(app: Context?, track: MusicTrack, file: File): Long {
        if (track.leadingSilenceMs >= 0L) {
            return track.leadingSilenceMs
        }
        val stored = MusicLibraryStore.leadingSilenceOf(track.id)
        if (stored >= 0L) {
            return stored
        }
        val detected = MusicLeadingSilenceAnalyzer.analyzeFile(file, track.durationMs)
        if (app != null && !track.isEphemeralStream) {
            MusicLibraryStore.updateLeadingSilence(app, track.id, detected)
        }
        return detected
    }

    private fun readBytesWithinCap(file: File): ByteArray? {
        val fileLen = file.length()
        val currentBytes = synchronized(lock) { totalBufferedBytesLocked() }
        if (!MusicPreloadWindowPolicy.shouldBufferBytesInRam(fileLen, currentBytes)) {
            return null
        }
        return runCatching { file.readBytes() }.getOrNull()
    }

    private fun totalBufferedBytesLocked(): Long {
        var total = currentActiveBytes
        for (slot in standbySlots.values) {
            total += slot.audioBytes?.size?.toLong() ?: 0L
        }
        return total
    }

    private fun hasValidStandby(trackId: String, file: File): Boolean {
        synchronized(lock) {
            val existing = standbySlots[trackId] ?: return false
            return existing.matchesFile(file)
        }
    }

    private fun isStillWanted(trackId: String, keepSnapshot: Set<String>): Boolean {
        synchronized(lock) {
            return trackId in currentKeepIds && trackId in keepSnapshot && trackId != currentActiveId
        }
    }
}
