package com.example.kennys_dokidoki_wallpaper

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * 楽曲の再生・シーク・キュー進行・シャッフル・リピートを管理する再生エンジン。
 *
 *   [MusicActivity / NowPlayingSheet]
 *                  │
 *                  v
 *       MusicPlayerController ──▶ StateFlow<MusicPlaybackState>
 *                  │
 *                  v
 *       Android MediaPlayer + AudioFocus
 */
object MusicPlayerController {

    private const val PROGRESS_POLL_MS = 400L
    private const val LOOP_POLL_MS = 20L
    private const val LOOP_UI_EMIT_INTERVAL_MS = 200L
    private const val RESTART_THRESHOLD_MS = 3_000L
    private const val MAX_HISTORY_SIZE = 200
    private const val FADE_OUT_STEPS = 6
    private const val FADE_IN_STEPS = 4
    private const val FADE_STEP_MS = 6L
    private const val SILENCE_FLUSH_MS = 16L
    private const val INITIAL_ANALYZE_BUDGET_MS = 180L
    private const val SEEK_START_FALLBACK_MS = 120L

    private enum class HistoryMode {
        RECORD,
        SKIP
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(MusicPlaybackState())
    val state: StateFlow<MusicPlaybackState> = _state.asStateFlow()

    private val playHistory = ArrayDeque<Int>()
    private var originalQueue: List<MusicTrack> = emptyList()
    private var player: MediaPlayer? = null
    private var activeSlot: PreparedTrackSlot? = null
    private var prepareJob: Job? = null
    private var playGeneration: Long = 0L
    private var tickerJob: Job? = null
    private var fadeJob: Job? = null
    private var currentVolume: Float = 1f
    private var appContext: Context? = null
    private var focusRequest: AudioFocusRequest? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hasAudioFocus: Boolean = false
    private var resumeOnFocusGain: Boolean = false
    private var noisyReceiverRegistered: Boolean = false
    private val noisyLock = Any()
    private val restoreLock = Any()
    private var hasRestored: Boolean = false

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                resumeOnFocusGain = false
                val playing = _state.value.isPlaying || runCatching { player?.isPlaying == true }.getOrDefault(false)
                if (playing) {
                    pauseInternal(immediate = true, abandonFocus = true)
                }
            }
        }
    }

    /** 端末再起動・プロセス再生成後に、直前の再生曲・再生リストを停止状態で復元する */
    fun ensureRestored(context: Context, libraryTracks: List<MusicTrack>) {
        val app = context.applicationContext
        synchronized(restoreLock) {
            appContext = app
            if (hasRestored || _state.value.queue.isNotEmpty()) {
                hasRestored = true
                return
            }
            hasRestored = true
            val persisted = MusicPlaybackStateStore.load(app) ?: return
            val restored = MusicPlaybackStateStore.resolve(persisted, libraryTracks) ?: return
            originalQueue = restored.originalQueue
            playHistory.clear()
            _state.value = restored.state
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasAudioFocus = false
                resumeOnFocusGain = false
                pauseInternal(immediate = true, abandonFocus = true)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                val wasPlaying = _state.value.isPlaying || runCatching { player?.isPlaying == true }.getOrDefault(false)
                if (wasPlaying) {
                    resumeOnFocusGain = true
                }
                // 一時中断（OK Google・通話等）ではフォーカスを放棄せず保持し、終了時の AUDIOFOCUS_GAIN で自動再開する
                pauseInternal(immediate = true, abandonFocus = false)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    val mp = player
                    if (mp != null) {
                        resumeInternal(mp, requestFocus = false)
                    } else {
                        val idx = _state.value.queueIndex
                        if (idx in _state.value.queue.indices) {
                            startTrackAt(idx, HistoryMode.SKIP)
                        }
                    }
                } else {
                    currentVolume = 1f
                    runCatching { player?.setVolume(1f, 1f) }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                currentVolume = 0.25f
                runCatching { player?.setVolume(0.25f, 0.25f) }
            }
        }
    }

    fun playQueue(
        context: Context,
        tracks: List<MusicTrack>,
        startIndex: Int = 0,
        startShuffled: Boolean = false,
        queueLabel: String = "Local Songs"
    ) {
        if (tracks.isEmpty()) {
            return
        }
        appContext = context.applicationContext
        val clamped = startIndex.coerceIn(0, tracks.lastIndex)
        originalQueue = tracks.toList()
        val mode = if (startShuffled) PlaybackMode.SHUFFLE else PlaybackMode.REPEAT_ALL
        val queue = if (startShuffled) {
            val head = tracks[clamped]
            val rest = tracks.filterIndexed { i, _ -> i != clamped }.shuffled()
            listOf(head) + rest
        } else {
            tracks.toList()
        }
        val index = if (startShuffled) 0 else clamped
        playHistory.clear()
        _state.value = _state.value.copy(
            queue = queue,
            queueIndex = index,
            queueLabel = queueLabel.ifBlank { "Local Songs" },
            playbackMode = mode,
            shuffleEnabled = startShuffled,
            repeatMode = RepeatMode.ALL
        )
        persistCurrentState()
        startTrackAt(index, HistoryMode.SKIP)
    }

    /** 自動再生せずに表示中の再生リスト（キュー）だけを差し替える */
    fun loadQueueWithoutAutoPlay(tracks: List<MusicTrack>, queueLabel: String) {
        if (tracks.isEmpty()) {
            return
        }
        val current = _state.value
        originalQueue = tracks.toList()
        val nextQueue = if (current.playbackMode == PlaybackMode.SHUFFLE) {
            tracks.shuffled()
        } else {
            tracks.toList()
        }
        val activeId = current.currentTrack?.id
        val matchingIndex = if (activeId != null) {
            nextQueue.indexOfFirst { it.id == activeId }
        } else {
            -1
        }
        playHistory.clear()
        _state.value = current.copy(
            queue = nextQueue,
            queueIndex = matchingIndex,
            queueLabel = queueLabel.ifBlank { "Local Songs" }
        )
        persistCurrentState()
        refreshPreloadWindow()
    }

    /** 現在の再生モード（Shuffle / Repeat One / Repeat All）を保ったままキューを丸ごと切り替える */
    fun switchQueuePreservingMode(
        context: Context,
        tracks: List<MusicTrack>,
        queueLabel: String
    ) {
        if (tracks.isEmpty()) {
            return
        }
        val currentMode = _state.value.playbackMode
        val shuffled = currentMode == PlaybackMode.SHUFFLE
        playQueue(
            context = context,
            tracks = tracks,
            startIndex = 0,
            startShuffled = shuffled,
            queueLabel = queueLabel
        )
        if (currentMode == PlaybackMode.REPEAT_ONE) {
            setPlaybackMode(PlaybackMode.REPEAT_ONE)
        }
    }

    fun togglePlayPause(context: Context) {
        appContext = context.applicationContext
        val current = player
        if (current == null) {
            if (_state.value.isPlaying) {
                resumeOnFocusGain = false
                pauseInternal(immediate = true, abandonFocus = true)
                return
            }
            val idx = _state.value.queueIndex
            if (idx in _state.value.queue.indices) {
                startTrackAt(idx, HistoryMode.SKIP)
            }
            return
        }
        if (_state.value.isPlaying) {
            resumeOnFocusGain = false
            pauseInternal(immediate = false, abandonFocus = true)
        } else {
            resumeOnFocusGain = false
            resumeInternal(current)
        }
    }

    fun seekTo(positionMs: Long) {
        val mp = player ?: return
        val clamped = positionMs.coerceIn(0L, _state.value.durationMs.coerceAtLeast(0L))
        seekPlayerExact(mp, clamped)
        _state.value = _state.value.copy(positionMs = clamped)
    }

    fun setPlaybackMode(mode: PlaybackMode) {
        if (_state.value.playbackMode != mode) {
            applyPlaybackMode(mode)
        }
    }

    fun getLivePositionMs(): Long {
        val mp = player ?: return _state.value.positionMs
        return runCatching { mp.currentPosition.toLong().coerceAtLeast(0L) }
            .getOrDefault(_state.value.positionMs)
    }

    fun next(context: Context) {
        appContext = context.applicationContext
        advance(fromCompletion = false)
    }

    fun previous(context: Context) {
        appContext = context.applicationContext
        val currentState = _state.value
        if (currentState.queue.isEmpty()) {
            return
        }
        val restartPosMs = resolveCurrentStartMs(currentState)
        val prevAction = MusicLeadingSilencePolicy.resolvePrevAction(
            positionMs = currentState.positionMs,
            startMs = restartPosMs,
            restartThresholdMs = RESTART_THRESHOLD_MS
        )
        if (prevAction == PrevAction.RESTART_TRACK) {
            seekTo(restartPosMs)
            return
        }
        while (playHistory.isNotEmpty()) {
            val historyIndex = playHistory.removeLast()
            if (historyIndex in currentState.queue.indices && historyIndex != currentState.queueIndex) {
                startTrackAt(historyIndex, HistoryMode.SKIP)
                return
            }
        }
        val prevIndex = if (currentState.queueIndex > 0) {
            currentState.queueIndex - 1
        } else if (currentState.repeatMode == RepeatMode.ALL) {
            currentState.queue.lastIndex
        } else {
            0
        }
        startTrackAt(prevIndex, HistoryMode.SKIP)
    }

    /**
     * 左側ボタンの統合再生モード切替:
     *   REPEAT_ALL (リスト繰り返し) → REPEAT_ONE (1曲無限リピート) → SHUFFLE (リスト内ランダム) → REPEAT_ALL
     */
    fun cyclePlayMode() {
        val current = _state.value
        val nextMode = when (current.playbackMode) {
            PlaybackMode.REPEAT_ALL -> PlaybackMode.REPEAT_ONE
            PlaybackMode.REPEAT_ONE -> PlaybackMode.SHUFFLE
            PlaybackMode.SHUFFLE -> PlaybackMode.REPEAT_ALL
        }
        applyPlaybackMode(nextMode)
    }

    fun playAtQueueIndex(context: Context, index: Int) {
        appContext = context.applicationContext
        if (index !in _state.value.queue.indices) {
            return
        }
        startTrackAt(index, HistoryMode.RECORD)
    }

    /** 再生リストのドラッグ並び替えをキューと再生中インデックスへ反映する */
    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        val current = _state.value
        val list = current.queue.toMutableList()
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) {
            return
        }
        val moved = list.removeAt(fromIndex)
        list.add(toIndex, moved)

        val oldCur = current.queueIndex
        val newCur = when {
            oldCur == fromIndex -> toIndex
            fromIndex < oldCur && toIndex >= oldCur -> oldCur - 1
            fromIndex > oldCur && toIndex <= oldCur -> oldCur + 1
            else -> oldCur
        }
        if (current.playbackMode != PlaybackMode.SHUFFLE) {
            originalQueue = list.toList()
        }
        playHistory.clear()
        _state.value = current.copy(
            queue = list,
            queueIndex = newCur
        )
        persistCurrentState()
        refreshPreloadWindow()
    }

    private fun applyPlaybackMode(nextMode: PlaybackMode) {
        val current = _state.value
        val activeTrack = current.currentTrack
        val currentQueue = current.queue

        val (nextQueue, nextIndex) = when (nextMode) {
            PlaybackMode.SHUFFLE -> {
                if (currentQueue.size <= 1) {
                    currentQueue to current.queueIndex
                } else {
                    if (originalQueue.isEmpty()) {
                        originalQueue = currentQueue.toList()
                    }
                    val head = activeTrack ?: currentQueue.getOrNull(current.queueIndex) ?: currentQueue.first()
                    val rest = currentQueue.filter { it.id != head.id }.shuffled()
                    (listOf(head) + rest) to 0
                }
            }
            PlaybackMode.REPEAT_ALL -> {
                if (current.playbackMode == PlaybackMode.SHUFFLE && originalQueue.isNotEmpty()) {
                    val existingIds = currentQueue.map { it.id }.toHashSet()
                    val restored = originalQueue.filter { it.id in existingIds }
                    val finalQueue = if (restored.isNotEmpty()) restored else currentQueue
                    val idx = activeTrack?.let { t -> finalQueue.indexOfFirst { it.id == t.id } } ?: current.queueIndex
                    finalQueue to idx.coerceAtLeast(0).coerceAtMost((finalQueue.size - 1).coerceAtLeast(0))
                } else {
                    currentQueue to current.queueIndex
                }
            }
            PlaybackMode.REPEAT_ONE -> currentQueue to current.queueIndex
        }

        if (nextMode == PlaybackMode.SHUFFLE || current.playbackMode == PlaybackMode.SHUFFLE) {
            playHistory.clear()
        }
        _state.value = current.copy(
            queue = nextQueue,
            queueIndex = if (nextQueue.isEmpty()) -1 else nextIndex,
            playbackMode = nextMode,
            shuffleEnabled = nextMode == PlaybackMode.SHUFFLE,
            repeatMode = if (nextMode == PlaybackMode.REPEAT_ONE) RepeatMode.ONE else RepeatMode.ALL
        )
        persistCurrentState()
        refreshPreloadWindow()
    }

    /** ライブラリの更新（お気に入り切替・削除など）を再生中状態へ反映する（一時ストリーム曲は維持） */
    fun syncLibrary(tracks: List<MusicTrack>) {
        val byId = tracks.associateBy { it.id }
        val current = _state.value
        val updatedQueue = current.queue.mapNotNull { t ->
            if (t.isEphemeralStream) t else byId[t.id]
        }
        originalQueue = originalQueue.mapNotNull { t ->
            if (t.isEphemeralStream) t else byId[t.id]
        }
        val curTrack = current.currentTrack
        val updatedTrack = when {
            curTrack == null -> null
            curTrack.isEphemeralStream -> curTrack
            else -> byId[curTrack.id]
        }
        if (updatedTrack == null && curTrack != null) {
            stop()
            return
        }
        val newIndex = if (updatedTrack != null) {
            updatedQueue.indexOfFirst { it.id == updatedTrack.id }
        } else {
            -1
        }
        _state.value = current.copy(
            currentTrack = updatedTrack,
            queue = updatedQueue,
            queueIndex = newIndex
        )
        val queueIdsChanged = updatedQueue.size != current.queue.size ||
            updatedQueue.indices.any { updatedQueue[it].id != current.queue[it].id }
        val currentIdChanged = updatedTrack?.id != current.currentTrack?.id
        if (queueIdsChanged || currentIdChanged || newIndex != current.queueIndex) {
            persistCurrentState()
            refreshPreloadWindow()
        }
    }

    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            MusicTrackMemoryPool.clearStandby()
        }
    }

    fun onLowMemory() {
        MusicTrackMemoryPool.clearStandby()
    }

    fun stop() {
        resumeOnFocusGain = false
        cancelPendingPrepare()
        stopTicker()
        unregisterBecomingNoisyReceiver()
        releasePlayer()
        MusicTrackMemoryPool.clearAll()
        abandonAudioFocus()
        playHistory.clear()
        originalQueue = emptyList()
        _state.value = MusicPlaybackState(
            playbackMode = _state.value.playbackMode,
            shuffleEnabled = _state.value.shuffleEnabled,
            repeatMode = _state.value.repeatMode
        )
        persistCurrentState()
    }

    private fun startTrackAt(index: Int, historyMode: HistoryMode) {
        val queue = _state.value.queue
        if (index !in queue.indices) {
            return
        }
        val previousIndex = _state.value.queueIndex
        var targetIndex = index
        var track = queue[targetIndex]
        var file = File(track.localPath)
        if (!file.isFile) {
            var foundIndex = -1
            for (offset in 1 until queue.size) {
                val candIdx = (index + offset) % queue.size
                if (File(queue[candIdx].localPath).isFile) {
                    foundIndex = candIdx
                    break
                }
            }
            if (foundIndex < 0) {
                stopTicker()
                releasePlayer()
                _state.value = _state.value.copy(isPlaying = false)
                return
            }
            targetIndex = foundIndex
            track = queue[targetIndex]
            file = File(track.localPath)
        }
        if (historyMode == HistoryMode.RECORD &&
            previousIndex in queue.indices &&
            previousIndex != targetIndex
        ) {
            playHistory.addLast(previousIndex)
            if (playHistory.size > MAX_HISTORY_SIZE) {
                playHistory.removeFirst()
            }
        }

        val windowPlan = MusicPreloadWindowPolicy.buildWindowPlan(queue, targetIndex)
        cancelPendingPrepare()
        stopTicker()
        parkOrReleaseActive(windowPlan.keepTrackIds)
        MusicTrackMemoryPool.evictOutside(windowPlan.keepTrackIds)
        if (!requestAudioFocus()) {
            return
        }

        val generation = playGeneration
        val ctx = appContext
        val standbySlot = MusicTrackMemoryPool.takeStandby(track, file)
        if (standbySlot != null) {
            activateReadySlot(
                slot = standbySlot,
                track = track,
                file = file,
                queue = queue,
                targetIndex = targetIndex,
                generation = generation,
                ctx = ctx
            )
            return
        }

        val knownSilenceMs = lookupKnownSilenceMs(track, file)
        val initialTrack = if (knownSilenceMs >= 0L && track.leadingSilenceMs != knownSilenceMs) {
            track.copy(leadingSilenceMs = knownSilenceMs)
        } else {
            track
        }
        val initialStartMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = initialTrack,
            durationMs = initialTrack.durationMs,
            mode = TrackStartMode.NORMAL
        )

        // タップ直後に曲情報と再生中表示を先行反映し、体感レイテンシを極小化する
        _state.value = _state.value.copy(
            currentTrack = initialTrack,
            queueIndex = targetIndex,
            isPlaying = true,
            positionMs = initialStartMs,
            durationMs = initialTrack.durationMs.coerceAtLeast(0L)
        )
        persistCurrentState()

        prepareJob = scope.launch {
            prepareAndStartTrack(
                generation = generation,
                track = initialTrack,
                file = file,
                queue = queue,
                targetIndex = targetIndex,
                ctx = ctx
            )
        }
    }

    /** 待機スロット（次曲／前曲）から即時昇格して 0ms I/O で再生を開始する */
    private fun activateReadySlot(
        slot: PreparedTrackSlot,
        track: MusicTrack,
        file: File,
        queue: List<MusicTrack>,
        targetIndex: Int,
        generation: Long,
        ctx: Context?
    ) {
        val knownSilence = lookupKnownSilenceMs(track, file)
        val effectiveSilence = if (knownSilence >= 0L) knownSilence else slot.leadingSilenceMs
        val finalTrack = if (effectiveSilence >= 0L && track.leadingSilenceMs != effectiveSilence) {
            track.copy(leadingSilenceMs = effectiveSilence)
        } else {
            track
        }
        val duration = slot.durationMs.coerceAtLeast(finalTrack.durationMs)
        val startMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = finalTrack,
            durationMs = duration,
            mode = TrackStartMode.NORMAL
        )

        val mp = slot.mediaPlayer
        mp.setOnCompletionListener { advance(fromCompletion = true) }
        mp.setOnErrorListener { _, _, _ ->
            pauseInternal()
            true
        }
        mp.setVolume(0f, 0f)
        currentVolume = 0f

        activeSlot = slot
        player = mp
        MusicTrackMemoryPool.registerActive(slot)
        registerBecomingNoisyReceiver()

        _state.value = _state.value.copy(
            currentTrack = finalTrack,
            queueIndex = targetIndex,
            isPlaying = true,
            positionMs = startMs,
            durationMs = duration
        )
        persistCurrentState()
        if (ctx != null && !finalTrack.isEphemeralStream) {
            MusicLibraryStore.markPlayed(ctx, finalTrack.id)
        }

        if (slot.isParkedAtStart && slot.preparedStartMs == startMs) {
            startPreparedPlayer(mp, generation)
        } else {
            beginPlaybackAt(mp, startMs, generation)
        }
        MusicTrackMemoryPool.schedulePreload(ctx, queue, targetIndex, finalTrack.id)
    }

    private suspend fun prepareAndStartTrack(
        generation: Long,
        track: MusicTrack,
        file: File,
        queue: List<MusicTrack>,
        targetIndex: Int,
        ctx: Context?
    ) {
        val prepared = runCatching {
            MusicTrackMemoryPool.prepareFreshSlot(
                context = ctx,
                track = track,
                file = file,
                budgetMs = INITIAL_ANALYZE_BUDGET_MS,
                onLateSilence = { lateMs ->
                    handleLateSilence(generation, track.id, lateMs)
                }
            )
        }.getOrNull()

        if (prepared == null) {
            if (generation == playGeneration) {
                activeSlot = null
                player = null
                _state.value = _state.value.copy(isPlaying = false)
            }
            return
        }

        val (slot, resolvedSilence) = prepared
        val mp = slot.mediaPlayer
        if (generation != playGeneration) {
            runCatching { mp.release() }
            return
        }

        val duration = slot.durationMs.coerceAtLeast(track.durationMs)
        val finalTrack = if (resolvedSilence != null && track.leadingSilenceMs != resolvedSilence) {
            track.copy(leadingSilenceMs = resolvedSilence)
        } else {
            track
        }
        val startMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = finalTrack,
            durationMs = duration,
            mode = TrackStartMode.NORMAL
        )

        mp.setOnCompletionListener { advance(fromCompletion = true) }
        mp.setOnErrorListener { _, _, _ ->
            pauseInternal()
            true
        }
        mp.setVolume(0f, 0f)
        currentVolume = 0f

        activeSlot = slot
        player = mp
        MusicTrackMemoryPool.registerActive(slot)
        registerBecomingNoisyReceiver()
        _state.value = _state.value.copy(
            currentTrack = finalTrack,
            queueIndex = targetIndex,
            isPlaying = true,
            positionMs = startMs,
            durationMs = duration
        )
        if (ctx != null && !finalTrack.isEphemeralStream) {
            MusicLibraryStore.markPlayed(ctx, finalTrack.id)
        }

        beginPlaybackAt(mp, startMs, generation)
        // 現在曲の再生開始直後に「次曲 → 前曲」の順でメモリへ先読みする
        MusicTrackMemoryPool.schedulePreload(ctx, queue, targetIndex, finalTrack.id)
    }

    /** 直前まで再生していた曲が保持ウィンドウ内（距離1）なら捨てずに待機スロットへ戻す */
    private fun parkOrReleaseActive(keepIds: Set<String>) {
        fadeJob?.cancel()
        fadeJob = null
        unregisterBecomingNoisyReceiver()
        MusicAudioVisualizer.release()
        currentVolume = 1f

        val prevSlot = activeSlot
        val prevMp = player
        activeSlot = null
        player = null

        if (prevSlot != null) {
            MusicTrackMemoryPool.parkActive(prevSlot, keepIds)
            return
        }
        if (prevMp != null) {
            runCatching {
                prevMp.setVolume(0f, 0f)
                if (prevMp.isPlaying) {
                    prevMp.stop()
                }
                prevMp.release()
            }
        }
    }

    private fun refreshPreloadWindow() {
        val current = _state.value
        if (current.queue.isEmpty() || current.queueIndex !in current.queue.indices) {
            MusicTrackMemoryPool.clearStandby()
            return
        }
        if (player == null && !current.isPlaying) {
            val plan = MusicPreloadWindowPolicy.buildWindowPlan(current.queue, current.queueIndex)
            MusicTrackMemoryPool.evictOutside(plan.keepTrackIds)
            return
        }
        MusicTrackMemoryPool.schedulePreload(
            context = appContext,
            queue = current.queue,
            currentIndex = current.queueIndex,
            activeTrackId = current.currentTrack?.id
        )
    }

    /** 先頭無音がある場合は start() 前に正確シークし、無音を1フレームも流さず鳴らし始める */
    private fun beginPlaybackAt(mp: MediaPlayer, startMs: Long, generation: Long) {
        if (startMs <= 0L) {
            startPreparedPlayer(mp, generation)
            return
        }
        val started = AtomicBoolean(false)
        mp.setOnSeekCompleteListener { soughtMp ->
            soughtMp.setOnSeekCompleteListener(null)
            if (started.compareAndSet(false, true)) {
                startPreparedPlayer(soughtMp, generation)
            }
        }
        seekPlayerExact(mp, startMs)
        // 一部環境で OnSeekCompleteListener が発火しない場合の安全フォールバック
        scope.launch {
            delay(SEEK_START_FALLBACK_MS)
            if (started.compareAndSet(false, true)) {
                runCatching { mp.setOnSeekCompleteListener(null) }
                startPreparedPlayer(mp, generation)
            }
        }
    }

    private fun startPreparedPlayer(mp: MediaPlayer, generation: Long) {
        if (generation != playGeneration || player !== mp) {
            return
        }
        val volumeMode = MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.FRESH_TRACK)
        val startVol = MusicPlaybackFadePolicy.initialVolume(volumeMode)
        fadeJob?.cancel()
        fadeJob = null
        currentVolume = startVol
        runCatching { mp.setVolume(startVol, startVol) }

        val ok = runCatching { mp.start() }.isSuccess
        if (!ok) {
            pauseInternal(immediate = true, abandonFocus = false)
            return
        }
        appContext?.let { ctx ->
            MusicAudioVisualizer.start(ctx, mp.audioSessionId)
        }
        if (volumeMode == StartVolumeMode.FADE_IN) {
            startFadeIn(mp)
        }
        startTicker()
    }

    private fun handleLateSilence(generation: Long, trackId: String, detectedMs: Long) {
        scope.launch {
            if (generation != playGeneration) {
                return@launch
            }
            val current = _state.value
            val active = current.currentTrack ?: return@launch
            if (active.id != trackId) {
                return@launch
            }
            val updated = active.copy(leadingSilenceMs = detectedMs)
            val targetMs = MusicLeadingSilencePolicy.resolveStartMs(
                track = updated,
                durationMs = current.durationMs,
                mode = TrackStartMode.NORMAL
            )
            val mp = player
            if (mp != null && current.isPlaying) {
                val livePos = getLivePositionMs()
                if (MusicLeadingSilencePolicy.shouldLateSkip(livePos, targetMs)) {
                    seekPlayerExact(mp, targetMs)
                    _state.value = current.copy(currentTrack = updated, positionMs = targetMs)
                    return@launch
                }
            }
            _state.value = current.copy(currentTrack = updated)
        }
    }

    private fun lookupKnownSilenceMs(track: MusicTrack, file: File): Long {
        if (track.leadingSilenceMs >= 0L) {
            return track.leadingSilenceMs
        }
        val stored = MusicLibraryStore.leadingSilenceOf(track.id)
        if (stored >= 0L) {
            return stored
        }
        return MusicLeadingSilenceAnalyzer.cachedSilenceMs(file)
            ?: MusicLeadingSilencePolicy.UNANALYZED_MS
    }

    private fun resolveCurrentStartMs(state: MusicPlaybackState): Long {
        val active = state.currentTrack ?: return 0L
        val knownSilence = lookupKnownSilenceMs(active, File(active.localPath))
        val hydrated = if (knownSilence >= 0L) {
            active.copy(leadingSilenceMs = knownSilence)
        } else {
            active
        }
        return MusicLeadingSilencePolicy.resolveStartMs(
            track = hydrated,
            durationMs = state.durationMs,
            mode = TrackStartMode.NORMAL
        )
    }

    private fun cancelPendingPrepare() {
        playGeneration++
        prepareJob?.cancel()
        prepareJob = null
    }

    private fun advance(fromCompletion: Boolean) {
        val currentState = _state.value
        val queue = currentState.queue
        if (queue.isEmpty()) {
            return
        }
        if (fromCompletion && currentState.playbackMode == PlaybackMode.REPEAT_ONE) {
            val activeTrack = currentState.currentTrack
            val mp = player
            if (activeTrack != null && mp != null) {
                val startMode = if (activeTrack.hasValidCustomLoop()) {
                    TrackStartMode.CUSTOM_LOOP
                } else {
                    TrackStartMode.RESTART
                }
                val targetMs = MusicLeadingSilencePolicy.resolveStartMs(
                    track = activeTrack,
                    durationMs = currentState.durationMs,
                    mode = startMode
                )
                fadeJob?.cancel()
                fadeJob = null
                val fullVol = MusicPlaybackFadePolicy.FULL_VOLUME
                currentVolume = fullVol
                runCatching { mp.setVolume(fullVol, fullVol) }
                seekPlayerExact(mp, targetMs)
                runCatching { mp.start() }
                _state.value = currentState.copy(positionMs = targetMs, isPlaying = true)
                startTicker()
                return
            }
            startTrackAt(currentState.queueIndex, HistoryMode.SKIP)
            return
        }
        // SHUFFLE 時はキュー自体がシャッフル済みのため、表示順どおり次へ進み末尾でループする
        val nextIndex = if (currentState.queueIndex + 1 < queue.size) {
            currentState.queueIndex + 1
        } else {
            0
        }
        startTrackAt(nextIndex, HistoryMode.RECORD)
    }

    fun refreshVisualizer(context: Context) {
        val mp = player ?: return
        if (runCatching { mp.isPlaying }.getOrDefault(false)) {
            MusicAudioVisualizer.start(context, mp.audioSessionId)
        }
    }

    /**
     * グリッチ防止のマイクロフェード停止（手動一時停止時）および即時停止（イヤホン切断・他メディア割込時）:
     *   1. UIとビジュアライザー減衰を即時反映（AudioEffectはまだ切らない）
     *   2. immediate=true ならスピーカー音漏れ防止のため即座に pause()、false なら 36ms フェード後に pause()
     *   3. 音声停止完了後に Visualizer ハードウェアを無効化（AudioFlinger の音量跳ね返りを防止）
     */
    private fun pauseInternal(immediate: Boolean = false, abandonFocus: Boolean = false) {
        cancelPendingPrepare()
        stopTicker()
        fadeJob?.cancel()
        fadeJob = null
        unregisterBecomingNoisyReceiver()
        MusicAudioVisualizer.beginVisualDecay()
        _state.value = _state.value.copy(isPlaying = false)

        val mp = player ?: run {
            MusicAudioVisualizer.disableHardware()
            if (abandonFocus) {
                abandonAudioFocus()
            }
            return
        }
        if (immediate) {
            currentVolume = 0f
            runCatching {
                mp.setVolume(0f, 0f)
                if (mp.isPlaying) {
                    mp.pause()
                }
            }
            MusicAudioVisualizer.disableHardware()
            if (abandonFocus) {
                abandonAudioFocus()
            }
            return
        }
        val startVol = currentVolume.coerceIn(0f, 1f)
        fadeJob = scope.launch {
            if (runCatching { mp.isPlaying }.getOrDefault(false)) {
                for (step in 1..FADE_OUT_STEPS) {
                    val remain = 1f - (step.toFloat() / FADE_OUT_STEPS.toFloat())
                    val v = startVol * remain * remain
                    currentVolume = v
                    runCatching { mp.setVolume(v, v) }
                    delay(FADE_STEP_MS)
                }
                currentVolume = 0f
                runCatching { mp.setVolume(0f, 0f) }
                delay(SILENCE_FLUSH_MS)
                runCatching {
                    if (mp.isPlaying) {
                        mp.pause()
                    }
                }
            }
            MusicAudioVisualizer.disableHardware()
            if (abandonFocus) {
                abandonAudioFocus()
            }
        }
    }

    private fun resumeInternal(mp: MediaPlayer, requestFocus: Boolean = true) {
        if (requestFocus && !requestAudioFocus()) {
            return
        }
        val volumeMode = MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.RESUME_PAUSED)
        fadeJob?.cancel()
        fadeJob = null
        val alreadyPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
        if (!alreadyPlaying) {
            val initVol = MusicPlaybackFadePolicy.initialVolume(volumeMode)
            currentVolume = initVol
            runCatching {
                mp.setVolume(initVol, initVol)
                mp.start()
            }
        }
        registerBecomingNoisyReceiver()
        _state.value = _state.value.copy(isPlaying = true)
        startTicker()
        appContext?.let { ctx ->
            MusicAudioVisualizer.start(ctx, mp.audioSessionId)
        }
        if (volumeMode == StartVolumeMode.FADE_IN) {
            startFadeIn(mp)
        }
    }

    private fun startFadeIn(mp: MediaPlayer) {
        fadeJob?.cancel()
        val startVol = currentVolume.coerceIn(0f, 1f)
        fadeJob = scope.launch {
            for (step in 1..FADE_IN_STEPS) {
                val frac = step.toFloat() / FADE_IN_STEPS.toFloat()
                val v = startVol + (1f - startVol) * frac
                currentVolume = v
                runCatching { mp.setVolume(v, v) }
                delay(FADE_STEP_MS)
            }
            currentVolume = 1f
            runCatching { mp.setVolume(1f, 1f) }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            var lastUiEmitMs = 0L
            while (true) {
                val mp = player ?: break
                val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                if (!playing) {
                    break
                }
                val st = _state.value
                val track = st.currentTrack
                val customLoopActive = st.playbackMode == PlaybackMode.REPEAT_ONE &&
                    track != null &&
                    track.hasValidCustomLoop()

                var pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
                if (customLoopActive && track != null && pos >= track.loopEndMs) {
                    seekPlayerExact(mp, track.loopStartMs)
                    pos = track.loopStartMs
                    lastUiEmitMs = 0L
                }

                val now = System.currentTimeMillis()
                val emitInterval = if (customLoopActive) LOOP_UI_EMIT_INTERVAL_MS else PROGRESS_POLL_MS
                if (now - lastUiEmitMs >= emitInterval) {
                    val dur = runCatching { mp.duration.toLong() }.getOrDefault(st.durationMs)
                    _state.value = _state.value.copy(positionMs = pos, durationMs = dur.coerceAtLeast(0L))
                    lastUiEmitMs = now
                }
                delay(if (customLoopActive) LOOP_POLL_MS else PROGRESS_POLL_MS)
            }
        }
    }

    private fun seekPlayerExact(mp: MediaPlayer, targetMs: Long) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mp.seekTo(targetMs, MediaPlayer.SEEK_CLOSEST)
            } else {
                mp.seekTo(targetMs.toInt())
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun releasePlayer() {
        fadeJob?.cancel()
        fadeJob = null
        unregisterBecomingNoisyReceiver()
        activeSlot = null
        val mp = player
        player = null
        if (mp != null) {
            runCatching {
                mp.setVolume(0f, 0f)
                if (mp.isPlaying) {
                    mp.stop()
                }
                mp.release()
            }
        }
        currentVolume = 1f
        MusicAudioVisualizer.release()
    }

    private fun registerBecomingNoisyReceiver() {
        val ctx = appContext ?: return
        synchronized(noisyLock) {
            if (noisyReceiverRegistered) {
                return
            }
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            runCatching {
                ContextCompat.registerReceiver(
                    ctx,
                    becomingNoisyReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                noisyReceiverRegistered = true
            }
        }
    }

    private fun unregisterBecomingNoisyReceiver() {
        val ctx = appContext ?: return
        synchronized(noisyLock) {
            if (!noisyReceiverRegistered) {
                return
            }
            noisyReceiverRegistered = false
            runCatching { ctx.unregisterReceiver(becomingNoisyReceiver) }
        }
    }

    private fun requestAudioFocus(): Boolean {
        val ctx = appContext ?: return true
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        if (hasAudioFocus && focusRequest != null) {
            return true
        }
        focusRequest?.let { oldReq ->
            runCatching { audioManager.abandonAudioFocusRequest(oldReq) }
            focusRequest = null
        }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()
        focusRequest = req
        return when (audioManager.requestAudioFocus(req)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> {
                hasAudioFocus = true
                resumeOnFocusGain = false
                true
            }
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> {
                hasAudioFocus = false
                resumeOnFocusGain = true
                false
            }
            else -> {
                hasAudioFocus = false
                false
            }
        }
    }

    private fun persistCurrentState() {
        val ctx = appContext ?: return
        val current = _state.value
        if (current.currentTrack?.isEphemeralStream == true ||
            current.queue.any { it.isEphemeralStream }
        ) {
            return
        }
        if (current.queue.isEmpty()) {
            MusicPlaybackStateStore.clear(ctx)
            return
        }
        MusicPlaybackStateStore.save(ctx, current, originalQueue)
    }

    private fun abandonAudioFocus() {
        val ctx = appContext ?: return
        val req = focusRequest ?: return
        focusRequest = null
        hasAudioFocus = false
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { audioManager.abandonAudioFocusRequest(req) }
    }
}
