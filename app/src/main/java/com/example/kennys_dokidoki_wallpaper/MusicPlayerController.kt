package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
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
    private const val RESTART_THRESHOLD_MS = 3_000L
    private const val MAX_HISTORY_SIZE = 200

    private enum class HistoryMode {
        RECORD,
        SKIP
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(MusicPlaybackState())
    val state: StateFlow<MusicPlaybackState> = _state.asStateFlow()

    private val playHistory = ArrayDeque<Int>()
    private var player: MediaPlayer? = null
    private var tickerJob: Job? = null
    private var appContext: Context? = null
    private var focusRequest: AudioFocusRequest? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pauseInternal()
            AudioManager.AUDIOFOCUS_GAIN -> {
                player?.setVolume(1f, 1f)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                player?.setVolume(0.25f, 0.25f)
            }
        }
    }

    fun playQueue(
        context: Context,
        tracks: List<MusicTrack>,
        startIndex: Int = 0,
        startShuffled: Boolean = false
    ) {
        if (tracks.isEmpty()) {
            return
        }
        appContext = context.applicationContext
        val clamped = startIndex.coerceIn(0, tracks.lastIndex)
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
            shuffleEnabled = startShuffled
        )
        startTrackAt(index, HistoryMode.SKIP)
    }

    fun togglePlayPause(context: Context) {
        appContext = context.applicationContext
        val current = player
        if (current == null) {
            val idx = _state.value.queueIndex
            if (idx in _state.value.queue.indices) {
                startTrackAt(idx, HistoryMode.SKIP)
            }
            return
        }
        if (current.isPlaying) {
            pauseInternal()
        } else {
            if (requestAudioFocus()) {
                current.start()
                _state.value = _state.value.copy(isPlaying = true)
                startTicker()
                appContext?.let { ctx ->
                    MusicAudioVisualizer.start(ctx, current.audioSessionId)
                }
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val mp = player ?: return
        val clamped = positionMs.coerceIn(0L, _state.value.durationMs.coerceAtLeast(0L))
        runCatching { mp.seekTo(clamped.toInt()) }
        _state.value = _state.value.copy(positionMs = clamped)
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
        if (currentState.positionMs > RESTART_THRESHOLD_MS) {
            seekTo(0L)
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

    fun toggleShuffle() {
        _state.value = _state.value.copy(shuffleEnabled = !_state.value.shuffleEnabled)
    }

    fun cycleRepeat() {
        val nextMode = when (_state.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        _state.value = _state.value.copy(repeatMode = nextMode)
    }

    /** ライブラリの更新（お気に入り切替・削除など）を再生中状態へ反映する */
    fun syncLibrary(tracks: List<MusicTrack>) {
        val byId = tracks.associateBy { it.id }
        val current = _state.value
        val updatedQueue = current.queue.mapNotNull { byId[it.id] }
        val updatedTrack = current.currentTrack?.let { byId[it.id] }
        if (updatedTrack == null && current.currentTrack != null) {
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
    }

    fun stop() {
        stopTicker()
        releasePlayer()
        abandonAudioFocus()
        playHistory.clear()
        _state.value = MusicPlaybackState(
            shuffleEnabled = _state.value.shuffleEnabled,
            repeatMode = _state.value.repeatMode
        )
    }

    private fun startTrackAt(index: Int, historyMode: HistoryMode) {
        val queue = _state.value.queue
        if (index !in queue.indices) {
            return
        }
        val previousIndex = _state.value.queueIndex
        if (historyMode == HistoryMode.RECORD &&
            previousIndex in queue.indices &&
            previousIndex != index
        ) {
            playHistory.addLast(previousIndex)
            if (playHistory.size > MAX_HISTORY_SIZE) {
                playHistory.removeFirst()
            }
        }
        val track = queue[index]
        val file = File(track.localPath)
        if (!file.isFile) {
            advance(fromCompletion = false)
            return
        }

        stopTicker()
        releasePlayer()
        if (!requestAudioFocus()) {
            return
        }

        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { advance(fromCompletion = true) }
            mp.setOnErrorListener { _, _, _ ->
                pauseInternal()
                true
            }
            mp.prepare()
            mp.start()

            player = mp
            val duration = mp.duration.toLong().coerceAtLeast(track.durationMs)
            _state.value = _state.value.copy(
                currentTrack = track,
                queueIndex = index,
                isPlaying = true,
                positionMs = 0L,
                durationMs = duration
            )
            appContext?.let {
                MusicLibraryStore.markPlayed(it, track.id)
                MusicAudioVisualizer.start(it, mp.audioSessionId)
            }
            startTicker()
        } catch (_: Exception) {
            runCatching { mp.release() }
            player = null
            _state.value = _state.value.copy(isPlaying = false)
        }
    }

    private fun advance(fromCompletion: Boolean) {
        val currentState = _state.value
        val queue = currentState.queue
        if (queue.isEmpty()) {
            return
        }
        if (fromCompletion && currentState.repeatMode == RepeatMode.ONE) {
            startTrackAt(currentState.queueIndex, HistoryMode.SKIP)
            return
        }
        val nextIndex = when {
            currentState.shuffleEnabled && queue.size > 1 -> {
                val candidates = queue.indices.filter { it != currentState.queueIndex }
                candidates[Random.nextInt(candidates.size)]
            }
            currentState.queueIndex + 1 < queue.size -> currentState.queueIndex + 1
            currentState.repeatMode == RepeatMode.ALL -> 0
            else -> -1
        }
        if (nextIndex >= 0) {
            startTrackAt(nextIndex, HistoryMode.RECORD)
        } else {
            pauseInternal()
            _state.value = _state.value.copy(positionMs = 0L)
            runCatching { player?.seekTo(0) }
        }
    }

    fun refreshVisualizer(context: Context) {
        val mp = player ?: return
        if (runCatching { mp.isPlaying }.getOrDefault(false)) {
            MusicAudioVisualizer.start(context, mp.audioSessionId)
        }
    }

    private fun pauseInternal() {
        stopTicker()
        MusicAudioVisualizer.pause()
        runCatching {
            if (player?.isPlaying == true) {
                player?.pause()
            }
        }
        _state.value = _state.value.copy(isPlaying = false)
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (true) {
                val mp = player ?: break
                val playing = runCatching { mp.isPlaying }.getOrDefault(false)
                if (!playing) {
                    break
                }
                val pos = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
                val dur = runCatching { mp.duration.toLong() }.getOrDefault(_state.value.durationMs)
                _state.value = _state.value.copy(positionMs = pos, durationMs = dur.coerceAtLeast(0L))
                delay(PROGRESS_POLL_MS)
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun releasePlayer() {
        MusicAudioVisualizer.release()
        val mp = player ?: return
        player = null
        runCatching {
            if (mp.isPlaying) {
                mp.stop()
            }
            mp.release()
        }
    }

    private fun requestAudioFocus(): Boolean {
        val ctx = appContext ?: return true
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        focusRequest = req
        return audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        val ctx = appContext ?: return
        val req = focusRequest ?: return
        focusRequest = null
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audioManager.abandonAudioFocusRequest(req)
    }
}
