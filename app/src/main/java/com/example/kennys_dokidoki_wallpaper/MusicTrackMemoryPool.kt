package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Build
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
 * 再生中・次曲・前曲の最大3曲分の音声データ（RAM）と準備済み MediaPlayer を管理するプール。
 *
 *   [MusicPlayerController]
 *            │
 *            ├── takeStandby(track) ──▶ 即時再生 (0ms I/O・0ms prepare)
 *            ├── parkActive(slot)   ──▶ 直前曲を破棄せず待機スロットへ戻し頭出し
 *            └── schedulePreload()  ──▶ 距離2以上を即解放 → 次曲ロード → 完了後に前曲ロード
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

internal class PreparedTrackSlot(
    val trackId: String,
    val localPath: String,
    val fileLength: Long,
    val fileLastModified: Long,
    val audioBytes: ByteArray?,
    val mediaPlayer: MediaPlayer,
    val durationMs: Long,
    val leadingSilenceMs: Long,
    val preparedStartMs: Long,
    @Volatile var isParkedAtStart: Boolean
) {
    fun matchesFile(file: File): Boolean =
        localPath == file.absolutePath &&
            fileLength == file.length() &&
            fileLastModified == file.lastModified()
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

    /** 待機スロットに有効な準備済みトラックがあれば取り出して即座に返す */
    fun takeStandby(track: MusicTrack, file: File): PreparedTrackSlot? {
        val slot = synchronized(lock) {
            standbySlots.remove(track.id)
        } ?: return null

        if (!file.isFile || !slot.matchesFile(file)) {
            releasePlayerSafe(slot.mediaPlayer)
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
            // 同IDが待機スロットに残っていたら重複解放する
            standbySlots.remove(slot.trackId)?.let { duplicate ->
                if (duplicate.mediaPlayer !== slot.mediaPlayer) {
                    releasePlayerSafe(duplicate.mediaPlayer)
                }
            }
        }
    }

    /**
     * 直前まで再生していた曲を、ウィンドウ内（距離1）なら破棄せず待機スロットへ戻し、
     * ウィンドウ外（距離2以上）なら即座に解放する。
     */
    fun parkActive(slot: PreparedTrackSlot, keepIds: Set<String>) {
        val mp = slot.mediaPlayer
        runCatching {
            mp.setOnCompletionListener(null)
            mp.setOnErrorListener(null)
            mp.setOnSeekCompleteListener(null)
            mp.setVolume(0f, 0f)
            if (mp.isPlaying) {
                mp.pause()
            }
        }

        val shouldKeep = slot.trackId in keepIds
        if (!shouldKeep) {
            synchronized(lock) {
                if (currentActiveId == slot.trackId) {
                    currentActiveId = null
                    currentActiveBytes = 0L
                }
            }
            releasePlayerSafe(mp)
            return
        }

        slot.isParkedAtStart = false
        val displaced = synchronized(lock) {
            if (currentActiveId == slot.trackId) {
                currentActiveId = null
                currentActiveBytes = 0L
            }
            standbySlots.put(slot.trackId, slot)
        }
        if (displaced != null && displaced.mediaPlayer !== mp) {
            releasePlayerSafe(displaced.mediaPlayer)
        }

        // 前曲へ戻った瞬間に即再生できるよう、裏で先頭スキップ位置へ巻き戻して待機させる
        scope.launch {
            val rewound = runCatching {
                seekExact(mp, slot.preparedStartMs)
                true
            }.getOrDefault(false)
            if (rewound) {
                slot.isParkedAtStart = true
            } else {
                removeAndReleaseIfSame(slot.trackId, mp)
            }
        }
    }

    /** 保持ウィンドウ外（現在曲から距離2以上）の待機スロットをすべて即時解放する */
    fun evictOutside(keepIds: Set<String>) {
        val toRelease = synchronized(lock) {
            currentKeepIds = keepIds
            val evictIds = MusicPreloadWindowPolicy.evictableIds(standbySlots.keys.toSet(), keepIds)
            val removed = ArrayList<MediaPlayer>(evictIds.size)
            for (id in evictIds) {
                standbySlots.remove(id)?.let { removed.add(it.mediaPlayer) }
            }
            removed
        }
        for (mp in toRelease) {
            releasePlayerSafe(mp)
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

                val accepted = synchronized(lock) {
                    val stillInWindow = target.id in currentKeepIds && target.id != currentActiveId
                    if (!stillInWindow) {
                        false
                    } else {
                        val old = standbySlots.put(target.id, prepared)
                        if (old != null && old.mediaPlayer !== prepared.mediaPlayer) {
                            releasePlayerSafe(old.mediaPlayer)
                        }
                        true
                    }
                }
                if (!accepted) {
                    releasePlayerSafe(prepared.mediaPlayer)
                }
            }
        }
    }

    /** キャッシュミス時（初回再生や2曲以上ジャンプ時）に音声をRAMへ読み込み準備済みスロットを作る */
    suspend fun prepareFreshSlot(
        context: Context?,
        track: MusicTrack,
        file: File,
        budgetMs: Long,
        onLateSilence: (Long) -> Unit
    ): Pair<PreparedTrackSlot, Long?> = withContext(Dispatchers.IO) {
        val bytes = readBytesWithinCap(file)
        coroutineScope {
            val silenceDeferred = async {
                MusicLeadingSilenceAnalyzer.resolveWithBudget(
                    context = context,
                    track = track,
                    file = file,
                    durationMs = track.durationMs,
                    budgetMs = budgetMs,
                    onLateResolved = onLateSilence
                )
            }
            val mp = createPreparedPlayer(file, bytes)
            val resolvedSilence = try {
                silenceDeferred.await()
            } catch (e: Exception) {
                releasePlayerSafe(mp)
                throw e
            }
            val duration = runCatching { mp.duration.toLong() }
                .getOrDefault(track.durationMs)
                .coerceAtLeast(track.durationMs)
            val effectiveSilence = resolvedSilence ?: track.leadingSilenceMs
            val hydrated = if (effectiveSilence >= 0L) {
                track.copy(leadingSilenceMs = effectiveSilence)
            } else {
                track
            }
            val startMs = MusicLeadingSilencePolicy.resolveStartMs(
                track = hydrated,
                durationMs = duration,
                mode = TrackStartMode.NORMAL
            )
            val slot = PreparedTrackSlot(
                trackId = track.id,
                localPath = file.absolutePath,
                fileLength = file.length(),
                fileLastModified = file.lastModified(),
                audioBytes = bytes,
                mediaPlayer = mp,
                durationMs = duration,
                leadingSilenceMs = effectiveSilence,
                preparedStartMs = startMs,
                isParkedAtStart = startMs == 0L
            )
            slot to resolvedSilence
        }
    }

    /** OSメモリ逼迫時に再生中トラックは維持しつつ待機スロット（前曲・次曲）のみ解放する */
    fun clearStandby() {
        preloadJob?.cancel()
        preloadJob = null
        val toRelease = synchronized(lock) {
            val list = standbySlots.values.map { it.mediaPlayer }
            standbySlots.clear()
            list
        }
        for (mp in toRelease) {
            releasePlayerSafe(mp)
        }
    }

    /** 再生完全停止時に全待機スロットと追跡状態をクリアする */
    fun clearAll() {
        preloadJob?.cancel()
        preloadJob = null
        val toRelease = synchronized(lock) {
            currentKeepIds = emptySet()
            currentActiveId = null
            currentActiveBytes = 0L
            val list = standbySlots.values.map { it.mediaPlayer }
            standbySlots.clear()
            list
        }
        for (mp in toRelease) {
            releasePlayerSafe(mp)
        }
    }

    private fun prepareStandbySlot(
        app: Context?,
        track: MusicTrack,
        file: File
    ): PreparedTrackSlot {
        val bytes = readBytesWithinCap(file)
        val silenceMs = resolveSilenceSync(app, track, file)
        val mp = createPreparedPlayer(file, bytes)
        val duration = runCatching { mp.duration.toLong() }
            .getOrDefault(track.durationMs)
            .coerceAtLeast(track.durationMs)
        val hydrated = track.copy(leadingSilenceMs = silenceMs)
        val startMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = hydrated,
            durationMs = duration,
            mode = TrackStartMode.NORMAL
        )
        runCatching {
            mp.setVolume(0f, 0f)
            if (startMs > 0L) {
                seekExact(mp, startMs)
            }
        }
        return PreparedTrackSlot(
            trackId = track.id,
            localPath = file.absolutePath,
            fileLength = file.length(),
            fileLastModified = file.lastModified(),
            audioBytes = bytes,
            mediaPlayer = mp,
            durationMs = duration,
            leadingSilenceMs = silenceMs,
            preparedStartMs = startMs,
            isParkedAtStart = true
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

    private fun createPreparedPlayer(file: File, ramBytes: ByteArray?): MediaPlayer {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        if (ramBytes != null && ramBytes.isNotEmpty()) {
            val ramMp = MediaPlayer()
            val preparedFromRam = runCatching {
                ramMp.setAudioAttributes(attrs)
                ramMp.setDataSource(ByteArrayMediaDataSource(ramBytes))
                ramMp.prepare()
                true
            }.getOrDefault(false)
            if (preparedFromRam) {
                return ramMp
            }
            releasePlayerSafe(ramMp)
        }

        val fileMp = MediaPlayer()
        try {
            fileMp.setAudioAttributes(attrs)
            fileMp.setDataSource(file.absolutePath)
            fileMp.prepare()
            return fileMp
        } catch (e: Exception) {
            releasePlayerSafe(fileMp)
            throw e
        }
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

    private fun removeAndReleaseIfSame(trackId: String, mp: MediaPlayer) {
        val shouldRelease = synchronized(lock) {
            val existing = standbySlots[trackId]
            if (existing != null && existing.mediaPlayer === mp) {
                standbySlots.remove(trackId)
                true
            } else {
                false
            }
        }
        if (shouldRelease) {
            releasePlayerSafe(mp)
        }
    }

    private fun seekExact(mp: MediaPlayer, targetMs: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mp.seekTo(targetMs, MediaPlayer.SEEK_CLOSEST)
        } else {
            mp.seekTo(targetMs.toInt())
        }
    }

    private fun releasePlayerSafe(mp: MediaPlayer) {
        runCatching {
            mp.setOnCompletionListener(null)
            mp.setOnErrorListener(null)
            mp.setOnSeekCompleteListener(null)
            mp.setVolume(0f, 0f)
            if (mp.isPlaying) {
                mp.stop()
            }
            mp.release()
        }
    }
}
