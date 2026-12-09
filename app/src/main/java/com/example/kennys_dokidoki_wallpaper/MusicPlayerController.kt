package com.example.kennys_dokidoki_wallpaper

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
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

/**
 * 楽曲の再生・シーク・キュー進行・シャッフル・リピートを管理する再生エンジン。
 *
 *   [MusicActivity / NowPlayingSheet / MusicTrackDetailActivity]
 *                  │
 *                  v
 *       MusicPlayerController ──▶ StateFlow<MusicPlaybackState>
 *                  │
 *                  ├── MusicPlaybackClipPolicy (ClippingMediaSource / SeekParameters.EXACT)
 *                  ├── MusicTrackMemoryPool    (現在曲 + 次曲 + 前曲 RAM バッファ)
 *                  v
 *       Media3 ExoPlayer + AudioFocus
 */
@OptIn(UnstableApi::class)
object MusicPlayerController {

    private const val PROGRESS_POLL_MS = 400L
    private const val LOOP_UI_POLL_MS = 200L
    private const val RESTART_THRESHOLD_MS = 3_000L
    private const val MAX_HISTORY_SIZE = 200
    private const val FADE_OUT_STEPS = 6
    private const val FADE_IN_STEPS = 4
    private const val FADE_STEP_MS = 6L
    private const val SILENCE_FLUSH_MS = 16L
    private const val INITIAL_ANALYZE_BUDGET_MS = 180L
    private const val DUCK_VOLUME = 0.25f
    private const val LOOP_PREROLL_SOURCE_COUNT = 2
    private const val INITIAL_MEDIA_ITEM_INDEX = 0
    private const val LOOP_FIRST_PREROLL_INDEX = 1
    private const val MEDIA_ID_INTRO = "clip_intro"
    private const val MEDIA_ID_LOOP_A = "clip_loop_a"
    private const val MEDIA_ID_LOOP_B = "clip_loop_b"
    private const val MEDIA_ID_SINGLE = "clip_single"

    private enum class HistoryMode {
        RECORD,
        SKIP
    }

    private enum class PauseMode {
        FADE_OUT,
        IMMEDIATE
    }

    private enum class FocusReleaseMode {
        KEEP_FOCUS,
        ABANDON_FOCUS
    }

    private enum class FocusAcquireMode {
        REQUEST,
        ALREADY_HELD
    }

    private enum class AdvanceTrigger {
        USER_SKIP,
        TRACK_ENDED
    }

    private enum class ConfigureVolumeMode {
        FRESH_START,
        KEEP_CURRENT
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(MusicPlaybackState())
    val state: StateFlow<MusicPlaybackState> = _state.asStateFlow()

    private val playHistory = ArrayDeque<Int>()
    private var originalQueue: List<MusicTrack> = emptyList()
    private var exoPlayer: ExoPlayer? = null
    private var activeSlot: PreparedTrackSlot? = null
    private var activeClipSpec: PlaybackClipSpec = PlaybackClipSpec(
        kind = PlaybackClipKind.FULL,
        clipStartMs = 0L,
        clipEndMs = null,
        initialSeekUiMs = 0L,
        loopBehavior = PlayerLoopBehavior.NONE
    )
    private var activeClipPhase: ClipPassPhase = ClipPassPhase.MAIN
    private var pendingLoopEndMsg: PlayerMessage? = null
    private var activeFullDurationMs: Long = 0L
    private var prepareJob: Job? = null
    private var playGeneration: Long = 0L
    private var tickerJob: Job? = null
    private var fadeJob: Job? = null
    private var currentVolume: Float = MusicPlaybackFadePolicy.FULL_VOLUME
    private var appContext: Context? = null
    private var focusRequest: AudioFocusRequest? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var hasAudioFocus: Boolean = false
    private var resumeOnFocusGain: Boolean = false
    private var noisyReceiverRegistered: Boolean = false
    private val noisyLock = Any()
    private val restoreLock = Any()
    private var hasRestored: Boolean = false

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val exo = exoPlayer ?: return
            when (playbackState) {
                Player.STATE_READY -> {
                    if (!activeClipSpec.isClipped || activeClipPhase == ClipPassPhase.UNCLIPPED_PASS) {
                        val reported = exo.duration
                        if (reported != C.TIME_UNSET && reported > 0L) {
                            activeFullDurationMs = reported
                            if (_state.value.durationMs != reported) {
                                _state.value = _state.value.copy(durationMs = reported)
                            }
                        }
                    }
                }
                Player.STATE_ENDED -> {
                    if (_state.value.isPlaying) {
                        advance(AdvanceTrigger.TRACK_ENDED)
                    }
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val exo = exoPlayer ?: return
            if (isPlaying) {
                val sid = exo.audioSessionId
                if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
                    appContext?.let { ctx -> MusicAudioVisualizer.start(ctx, sid) }
                }
            }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            val exo = exoPlayer ?: return
            if (exo.isPlaying && audioSessionId != C.AUDIO_SESSION_ID_UNSET && audioSessionId > 0) {
                appContext?.let { ctx -> MusicAudioVisualizer.start(ctx, audioSessionId) }
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val exo = exoPlayer ?: return
            val isPassOne = activeClipPhase == ClipPassPhase.INTRO_PASS ||
                activeClipPhase == ClipPassPhase.UNCLIPPED_PASS
            val enteredLoopItem = mediaItem?.mediaId == MEDIA_ID_LOOP_A ||
                mediaItem?.mediaId == MEDIA_ID_LOOP_B
            // 1周目（イントロ付き／無停止移行中のフル再生）から2周目（ループ用ソース）へ遷移した瞬間に index 0 を外し、以降は2つのループ用ソースで無限ループする
            if (isPassOne &&
                enteredLoopItem &&
                exo.mediaItemCount > LOOP_PREROLL_SOURCE_COUNT
            ) {
                val firstId = exo.getMediaItemAt(INITIAL_MEDIA_ITEM_INDEX).mediaId
                if (firstId == MEDIA_ID_INTRO || firstId == MEDIA_ID_SINGLE) {
                    cancelLoopEndMsg()
                    activeClipPhase = ClipPassPhase.MAIN
                    exo.removeMediaItem(INITIAL_MEDIA_ITEM_INDEX)
                    _state.value = _state.value.copy(positionMs = activeClipSpec.clipStartMs)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (activeSlot == null) {
                return
            }
            pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.KEEP_FOCUS)
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                resumeOnFocusGain = false
                val playing = _state.value.isPlaying || isExoPlayingSafe()
                if (playing) {
                    pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.ABANDON_FOCUS)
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
                pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.ABANDON_FOCUS)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                hasAudioFocus = false
                val wasPlaying = _state.value.isPlaying || isExoPlayingSafe()
                if (wasPlaying) {
                    resumeOnFocusGain = true
                }
                // 一時中断（OK Google・通話等）ではフォーカスを放棄せず保持し、終了時の AUDIOFOCUS_GAIN で自動再開する
                pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.KEEP_FOCUS)
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false
                    val exo = exoPlayer
                    if (exo != null && activeSlot != null) {
                        resumeInternal(exo, FocusAcquireMode.ALREADY_HELD)
                    } else {
                        val idx = _state.value.queueIndex
                        if (idx in _state.value.queue.indices) {
                            startTrackAt(idx, HistoryMode.SKIP)
                        }
                    }
                } else {
                    currentVolume = MusicPlaybackFadePolicy.FULL_VOLUME
                    applyExoVolume(MusicPlaybackFadePolicy.FULL_VOLUME)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                currentVolume = DUCK_VOLUME
                applyExoVolume(DUCK_VOLUME)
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
        val app = context.applicationContext
        runOnMain {
            appContext = app
            val clamped = startIndex.coerceIn(0, tracks.lastIndex)
            originalQueue = tracks.toList()
            val mode = if (startShuffled) {
                PlaybackMode.SHUFFLE
            } else {
                _state.value.playbackMode
            }
            val isShuffled = mode == PlaybackMode.SHUFFLE
            val queue = if (isShuffled) {
                val head = tracks[clamped]
                val rest = tracks.filterIndexed { i, _ -> i != clamped }.shuffled()
                listOf(head) + rest
            } else {
                tracks.toList()
            }
            val index = if (isShuffled) 0 else clamped
            playHistory.clear()
            _state.value = _state.value.copy(
                queue = queue,
                queueIndex = index,
                queueLabel = queueLabel.ifBlank { "Local Songs" },
                playbackMode = mode,
                shuffleEnabled = isShuffled,
                repeatMode = if (mode == PlaybackMode.REPEAT_ONE) RepeatMode.ONE else RepeatMode.ALL
            )
            persistCurrentState()
            startTrackAt(index, HistoryMode.SKIP)
        }
    }

    /** 編集画面からの冒頭無音 0.01s 試聴：クリップを解除して SeekParameters.EXACT で正確に頭出し再生する */
    fun auditionFromExactMs(context: Context, track: MusicTrack, targetMs: Long) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            val safeTarget = targetMs.coerceAtLeast(0L)
            val current = _state.value
            val isSameTrack = current.currentTrack?.id == track.id
            val exo = exoPlayer
            val slot = activeSlot

            if (isSameTrack && exo != null && slot != null && slot.trackId == track.id) {
                if (current.playbackMode == PlaybackMode.REPEAT_ONE && activeClipSpec.isClipped) {
                    applyPlaybackMode(PlaybackMode.REPEAT_ALL)
                }
                val updated = track.copy(leadingSilenceMs = safeTarget)
                replaceCurrentTrackMeta(updated)
                val fullSpec = PlaybackClipSpec(
                    kind = PlaybackClipKind.FULL,
                    clipStartMs = 0L,
                    clipEndMs = null,
                    initialSeekUiMs = safeTarget,
                    loopBehavior = if (_state.value.playbackMode == PlaybackMode.REPEAT_ONE) {
                        PlayerLoopBehavior.REPEAT_ONE
                    } else {
                        PlayerLoopBehavior.NONE
                    }
                )
                if (activeClipSpec != fullSpec) {
                    reconfigureActiveSource(
                        exo = exo,
                        slot = slot,
                        newSpec = fullSpec,
                        targetUiMs = safeTarget,
                        shouldPlay = true,
                        volumeMode = ConfigureVolumeMode.FRESH_START
                    )
                } else {
                    if (!requestAudioFocus()) {
                        return@runOnMain
                    }
                    fadeJob?.cancel()
                    fadeJob = null
                    currentVolume = MusicPlaybackFadePolicy.FULL_VOLUME
                    applyExoVolume(MusicPlaybackFadePolicy.FULL_VOLUME)
                    exo.seekTo(exo.currentMediaItemIndex, safeTarget)
                    exo.playWhenReady = true
                    registerBecomingNoisyReceiver()
                    _state.value = _state.value.copy(isPlaying = true, positionMs = safeTarget)
                    startTicker()
                }
                return@runOnMain
            }

            originalQueue = listOf(track)
            playHistory.clear()
            _state.value = _state.value.copy(
                queue = listOf(track),
                queueIndex = 0,
                queueLabel = "Preview",
                playbackMode = PlaybackMode.REPEAT_ALL,
                shuffleEnabled = false,
                repeatMode = RepeatMode.ALL
            )
            persistCurrentState()
            startTrackAt(0, HistoryMode.SKIP, startUiOverrideMs = safeTarget)
        }
    }

    /** 編集画面からのカスタムループ 0.01s 試聴：REPEAT_ONE + ClippingMediaSource で指定開始位置から即再生する */
    fun auditionCustomLoop(context: Context, track: MusicTrack, previewStartMs: Long) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            val clampedPreview = if (track.hasValidCustomLoop()) {
                previewStartMs.coerceIn(
                    track.loopStartMs,
                    (track.loopEndMs - MusicPlaybackClipPolicy.LOOP_END_SEEK_MARGIN_MS)
                        .coerceAtLeast(track.loopStartMs)
                )
            } else {
                previewStartMs.coerceAtLeast(0L)
            }
            val current = _state.value
            val isSameTrack = current.currentTrack?.id == track.id
            val exo = exoPlayer
            val slot = activeSlot

            if (isSameTrack && exo != null && slot != null && slot.trackId == track.id) {
                replaceCurrentTrackMeta(track)
                _state.value = _state.value.copy(
                    playbackMode = PlaybackMode.REPEAT_ONE,
                    shuffleEnabled = false,
                    repeatMode = RepeatMode.ONE
                )
                val newSpec = MusicPlaybackClipPolicy.resolveSpec(
                    track = track,
                    playbackMode = PlaybackMode.REPEAT_ONE,
                    fullDurationMs = activeFullDurationMs.coerceAtLeast(track.durationMs)
                )
                reconfigureActiveSource(
                    exo = exo,
                    slot = slot,
                    newSpec = newSpec,
                    targetUiMs = clampedPreview,
                    shouldPlay = true,
                    volumeMode = ConfigureVolumeMode.FRESH_START
                )
                persistCurrentState()
                return@runOnMain
            }

            originalQueue = listOf(track)
            playHistory.clear()
            _state.value = _state.value.copy(
                queue = listOf(track),
                queueIndex = 0,
                queueLabel = "Loop Preview",
                playbackMode = PlaybackMode.REPEAT_ONE,
                shuffleEnabled = false,
                repeatMode = RepeatMode.ONE
            )
            persistCurrentState()
            startTrackAt(0, HistoryMode.SKIP, startUiOverrideMs = clampedPreview)
        }
    }

    /** 自動再生せずに表示中の再生リスト（キュー）だけを差し替える */
    fun loadQueueWithoutAutoPlay(tracks: List<MusicTrack>, queueLabel: String) {
        if (tracks.isEmpty()) {
            return
        }
        runOnMain {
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
        playQueue(
            context = context,
            tracks = tracks,
            startIndex = 0,
            startShuffled = false,
            queueLabel = queueLabel
        )
    }

    fun togglePlayPause(context: Context) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            val currentExo = exoPlayer
            if (currentExo == null || activeSlot == null) {
                if (_state.value.isPlaying) {
                    resumeOnFocusGain = false
                    pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.ABANDON_FOCUS)
                    return@runOnMain
                }
                val idx = _state.value.queueIndex
                if (idx in _state.value.queue.indices) {
                    startTrackAt(idx, HistoryMode.SKIP)
                }
                return@runOnMain
            }
            if (_state.value.isPlaying) {
                resumeOnFocusGain = false
                pauseInternal(PauseMode.FADE_OUT, FocusReleaseMode.ABANDON_FOCUS)
            } else {
                resumeOnFocusGain = false
                resumeInternal(currentExo, FocusAcquireMode.REQUEST)
            }
        }
    }

    fun seekTo(positionMs: Long) {
        runOnMain {
            val exo = exoPlayer ?: return@runOnMain
            val fullDur = activeFullDurationMs.coerceAtLeast(_state.value.durationMs)
            val safeTarget = positionMs.coerceIn(0L, fullDur.coerceAtLeast(positionMs.coerceAtLeast(0L)))

            // 冒頭無音スキップ付きクリップ再生中に冒頭（0:00付近）へ手動シークされた場合はフル音源へ切り替える
            if (activeClipSpec.kind == PlaybackClipKind.LEADING_SILENCE_REPEAT &&
                activeClipPhase == ClipPassPhase.MAIN &&
                safeTarget < activeClipSpec.clipStartMs
            ) {
                val slot = activeSlot
                if (slot != null) {
                    val unclippedRepeat = PlaybackClipSpec(
                        kind = PlaybackClipKind.FULL,
                        clipStartMs = 0L,
                        clipEndMs = null,
                        initialSeekUiMs = safeTarget,
                        loopBehavior = activeClipSpec.loopBehavior
                    )
                    reconfigureActiveSource(
                        exo = exo,
                        slot = slot,
                        newSpec = unclippedRepeat,
                        targetUiMs = safeTarget,
                        shouldPlay = _state.value.isPlaying,
                        volumeMode = ConfigureVolumeMode.KEEP_CURRENT
                    )
                    return@runOnMain
                }
            }

            // カスタムループ解除後にクリップ範囲外へシークされた場合はフル音源へ切り替える
            if (activeClipSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
                activeClipSpec.loopBehavior == PlayerLoopBehavior.NONE &&
                activeClipPhase != ClipPassPhase.UNCLIPPED_PASS
            ) {
                val baseStart = activeClipSpec.activeStartMs(activeClipPhase)
                val endMs = activeClipSpec.clipEndMs
                val outsideActiveClip = safeTarget < baseStart || (endMs != null && safeTarget >= endMs)
                val slot = activeSlot
                if (slot != null && outsideActiveClip) {
                    val fullNone = PlaybackClipSpec(
                        kind = PlaybackClipKind.FULL,
                        clipStartMs = 0L,
                        clipEndMs = null,
                        initialSeekUiMs = safeTarget,
                        loopBehavior = PlayerLoopBehavior.NONE
                    )
                    reconfigureActiveSource(
                        exo = exo,
                        slot = slot,
                        newSpec = fullNone,
                        targetUiMs = safeTarget,
                        shouldPlay = _state.value.isPlaying,
                        volumeMode = ConfigureVolumeMode.KEEP_CURRENT
                    )
                    return@runOnMain
                }
            }

            // カスタムループ中にイントロ区間へ手動シークされた場合、イントロ用ソースが削除済みまたは範囲外なら3アイテム構成を再セットする
            if (activeClipSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
                activeClipSpec.loopBehavior == PlayerLoopBehavior.REPEAT_ONE &&
                activeClipPhase != ClipPassPhase.UNCLIPPED_PASS &&
                safeTarget < activeClipSpec.clipStartMs
            ) {
                val slot = activeSlot
                val needRebuild = activeClipPhase != ClipPassPhase.INTRO_PASS ||
                    safeTarget < activeClipSpec.introStartMs
                if (slot != null && needRebuild) {
                    val rewindSpec = if (safeTarget < activeClipSpec.introStartMs) {
                        activeClipSpec.copy(introStartMs = 0L)
                    } else {
                        activeClipSpec
                    }
                    reconfigureActiveSource(
                        exo = exo,
                        slot = slot,
                        newSpec = rewindSpec,
                        targetUiMs = safeTarget,
                        shouldPlay = _state.value.isPlaying,
                        volumeMode = ConfigureVolumeMode.KEEP_CURRENT
                    )
                    return@runOnMain
                }
            }

            val isUnclippedAbLoop = activeClipSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
                activeClipSpec.loopBehavior == PlayerLoopBehavior.REPEAT_ONE &&
                activeClipPhase == ClipPassPhase.UNCLIPPED_PASS
            if (isUnclippedAbLoop) {
                cancelLoopEndMsg()
            }

            val playerPosMs = MusicPlaybackClipPolicy.toPlayerSeekMs(activeClipSpec, safeTarget, fullDur, activeClipPhase)
            val displayPosMs = MusicPlaybackClipPolicy.clampUiSeekMs(activeClipSpec, safeTarget, fullDur, activeClipPhase)
            runCatching { exo.seekTo(exo.currentMediaItemIndex, playerPosMs) }
            _state.value = _state.value.copy(positionMs = displayPosMs)

            if (isUnclippedAbLoop) {
                val endMs = activeClipSpec.clipEndMs
                if (endMs != null && safeTarget < endMs) {
                    scheduleLoopEndMsg(exo, endMs)
                }
            }
        }
    }

    fun setPlaybackMode(mode: PlaybackMode) {
        runOnMain {
            if (_state.value.playbackMode != mode) {
                applyPlaybackMode(mode)
            }
        }
    }

    fun getLivePositionMs(): Long {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return _state.value.positionMs
        }
        val exo = exoPlayer ?: return _state.value.positionMs
        val rawPos = runCatching { exo.currentPosition.coerceAtLeast(0L) }
            .getOrDefault(-1L)
        if (rawPos < 0L) {
            return _state.value.positionMs
        }
        val fullDur = activeFullDurationMs.coerceAtLeast(_state.value.durationMs)
        return MusicPlaybackClipPolicy.toUiPositionMs(activeClipSpec, rawPos, fullDur, activeClipPhase)
    }

    fun next(context: Context) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            advance(AdvanceTrigger.USER_SKIP)
        }
    }

    fun previous(context: Context) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            val currentState = _state.value
            if (currentState.queue.isEmpty()) {
                return@runOnMain
            }
            val restartPosMs = resolveCurrentStartMs(currentState)
            val prevAction = MusicLeadingSilencePolicy.resolvePrevAction(
                positionMs = getLivePositionMs(),
                startMs = restartPosMs,
                restartThresholdMs = RESTART_THRESHOLD_MS
            )
            if (prevAction == PrevAction.RESTART_TRACK) {
                seekTo(restartPosMs)
                return@runOnMain
            }
            while (playHistory.isNotEmpty()) {
                val historyIndex = playHistory.removeLast()
                if (historyIndex in currentState.queue.indices && historyIndex != currentState.queueIndex) {
                    startTrackAt(historyIndex, HistoryMode.SKIP)
                    return@runOnMain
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
    }

    /**
     * 左側ボタンの統合再生モード切替:
     *   REPEAT_ALL (リスト繰り返し) → REPEAT_ONE (1曲無限リピート) → SHUFFLE (リスト内ランダム) → REPEAT_ALL
     */
    fun cyclePlayMode() {
        runOnMain {
            val current = _state.value
            val nextMode = when (current.playbackMode) {
                PlaybackMode.REPEAT_ALL -> PlaybackMode.REPEAT_ONE
                PlaybackMode.REPEAT_ONE -> PlaybackMode.SHUFFLE
                PlaybackMode.SHUFFLE -> PlaybackMode.REPEAT_ALL
            }
            applyPlaybackMode(nextMode)
        }
    }

    fun playAtQueueIndex(context: Context, index: Int) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            if (index !in _state.value.queue.indices) {
                return@runOnMain
            }
            startTrackAt(index, HistoryMode.RECORD)
        }
    }

    /** 再生リストのドラッグ並び替えをキューと再生中インデックスへ反映する */
    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        runOnMain {
            val current = _state.value
            val list = current.queue.toMutableList()
            if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) {
                return@runOnMain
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

        val exo = exoPlayer
        val slot = activeSlot
        if (exo != null && slot != null && activeTrack != null && slot.trackId == activeTrack.id) {
            val fullDur = activeFullDurationMs.coerceAtLeast(activeTrack.durationMs)
            val newSpec = MusicPlaybackClipPolicy.resolveSpec(activeTrack, nextMode, fullDur)
            val liveUiPos = getLivePositionMs()
            when (MusicPlaybackClipPolicy.resolveModeTransitionAction(activeClipSpec, newSpec, liveUiPos)) {
                ModeTransitionAction.NO_OP -> Unit
                ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE -> {
                    updateQueueInPlace(exo, slot, newSpec, liveUiPos)
                }
                ModeTransitionAction.REBUILD_SOURCE -> {
                    val resumeUiMs = MusicPlaybackClipPolicy.resolveResumeUiMs(
                        oldSpec = activeClipSpec,
                        newSpec = newSpec,
                        currentUiPosMs = liveUiPos,
                        fullDurationMs = fullDur
                    )
                    reconfigureActiveSource(
                        exo = exo,
                        slot = slot,
                        newSpec = newSpec,
                        targetUiMs = resumeUiMs,
                        shouldPlay = _state.value.isPlaying,
                        volumeMode = ConfigureVolumeMode.KEEP_CURRENT
                    )
                }
            }
        }
    }

    /** 再生中アイテムを止めず・再 prepare() せずに repeatMode と後続アイテムだけを動的に差し替える */
    private fun updateQueueInPlace(
        exo: ExoPlayer,
        slot: PreparedTrackSlot,
        nextSpec: PlaybackClipSpec,
        liveUiPosMs: Long
    ) {
        cancelLoopEndMsg()
        val ctx = appContext ?: return
        val file = File(slot.localPath)
        val hasAudio = file.isFile || (slot.audioBytes != null && slot.audioBytes.isNotEmpty())
        if (!hasAudio) {
            return
        }

        if (nextSpec.loopBehavior == PlayerLoopBehavior.NONE) {
            exo.repeatMode = Player.REPEAT_MODE_OFF
            trimToCurrentItem(exo)
            val currentId = if (exo.mediaItemCount > 0) {
                exo.getMediaItemAt(INITIAL_MEDIA_ITEM_INDEX).mediaId
            } else {
                ""
            }
            if (currentId == MEDIA_ID_SINGLE || activeClipPhase == ClipPassPhase.UNCLIPPED_PASS) {
                activeClipSpec = nextSpec
                activeClipPhase = ClipPassPhase.MAIN
            } else {
                // クリップ済みアイテム（LEADING_SILENCE_REPEAT 等）を鳴らし続けるため開始オフセットを維持する
                activeClipSpec = activeClipSpec.copy(loopBehavior = PlayerLoopBehavior.NONE)
            }
            return
        }

        // REPEAT_ONE へ無停止移行：現在再生中アイテムを index 0 に残したまま後続ループ用ソースを追加する
        trimToCurrentItem(exo)
        val currentId = if (exo.mediaItemCount > 0) {
            exo.getMediaItemAt(INITIAL_MEDIA_ITEM_INDEX).mediaId
        } else {
            ""
        }
        val currentIsUnclipped = currentId == MEDIA_ID_SINGLE ||
            activeClipPhase == ClipPassPhase.UNCLIPPED_PASS

        when (nextSpec.kind) {
            PlaybackClipKind.FULL -> {
                exo.addMediaSource(
                    buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B)
                )
                exo.repeatMode = Player.REPEAT_MODE_ALL
                activeClipSpec = nextSpec
                activeClipPhase = ClipPassPhase.MAIN
            }
            PlaybackClipKind.LEADING_SILENCE_REPEAT -> {
                val alreadyOnClippedSilence = !currentIsUnclipped &&
                    activeClipSpec.kind == PlaybackClipKind.LEADING_SILENCE_REPEAT &&
                    activeClipPhase == ClipPassPhase.MAIN &&
                    activeClipSpec.clipStartMs == nextSpec.clipStartMs
                if (alreadyOnClippedSilence) {
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B)
                    )
                    exo.repeatMode = Player.REPEAT_MODE_ALL
                    activeClipSpec = nextSpec
                    activeClipPhase = ClipPassPhase.MAIN
                } else {
                    // 1周目（無カット再生中）はそのまま鳴らし切り、後ろに無音スキップ済み2ソースを連結する
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A)
                    )
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B)
                    )
                    exo.repeatMode = Player.REPEAT_MODE_ALL
                    activeClipSpec = nextSpec
                    activeClipPhase = ClipPassPhase.UNCLIPPED_PASS
                }
            }
            PlaybackClipKind.CUSTOM_AB_LOOP -> {
                val alreadyOnMainLoop = !currentIsUnclipped &&
                    activeClipSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
                    activeClipPhase == ClipPassPhase.MAIN &&
                    activeClipSpec.clipStartMs == nextSpec.clipStartMs &&
                    activeClipSpec.clipEndMs == nextSpec.clipEndMs
                if (alreadyOnMainLoop) {
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B)
                    )
                    exo.repeatMode = Player.REPEAT_MODE_ALL
                    activeClipSpec = nextSpec
                    activeClipPhase = ClipPassPhase.MAIN
                } else {
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A)
                    )
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B)
                    )
                    exo.repeatMode = Player.REPEAT_MODE_ALL
                    activeClipSpec = nextSpec
                    activeClipPhase = if (currentIsUnclipped) {
                        ClipPassPhase.UNCLIPPED_PASS
                    } else {
                        ClipPassPhase.INTRO_PASS
                    }
                    // 通常再生から無停止で A-B ループへ入った場合、B 地点到達時にプリロール済み index 1 へ即座に切り替える
                    val endMs = nextSpec.clipEndMs
                    if (currentIsUnclipped && endMs != null && liveUiPosMs < endMs) {
                        scheduleLoopEndMsg(exo, endMs)
                    }
                }
            }
        }
    }

    /** 現在再生中アイテム以外のプレイリスト要素だけを削除し、再生を止めずに単一アイテム状態へ戻す */
    private fun trimToCurrentItem(exo: ExoPlayer) {
        val count = exo.mediaItemCount
        if (count <= 1) {
            return
        }
        val currentIdx = exo.currentMediaItemIndex.coerceIn(0, count - 1)
        for (i in count - 1 downTo currentIdx + 1) {
            exo.removeMediaItem(i)
        }
        for (i in currentIdx - 1 downTo 0) {
            exo.removeMediaItem(i)
        }
    }

    /** 通常再生中の index 0 が loopEndMs に到達した瞬間、プリロール済みの index 1 へ遷移させるメッセージを登録する */
    private fun scheduleLoopEndMsg(exo: ExoPlayer, loopEndMs: Long) {
        cancelLoopEndMsg()
        val msg = exo.createMessage { _, _ ->
            onLoopEndReached(exo)
        }
            .setLooper(Looper.getMainLooper())
            .setPosition(INITIAL_MEDIA_ITEM_INDEX, loopEndMs)
            .setDeleteAfterDelivery(true)
            .send()
        pendingLoopEndMsg = msg
    }

    /** B 地点到達時にプリロール済みのループ用ソース（index 1）へ即座に移行し、index 0 を外す */
    private fun onLoopEndReached(exo: ExoPlayer) {
        pendingLoopEndMsg = null
        if (exoPlayer !== exo) {
            return
        }
        if (_state.value.playbackMode != PlaybackMode.REPEAT_ONE ||
            activeClipSpec.kind != PlaybackClipKind.CUSTOM_AB_LOOP ||
            activeClipPhase != ClipPassPhase.UNCLIPPED_PASS
        ) {
            return
        }
        if (exo.mediaItemCount <= LOOP_PREROLL_SOURCE_COUNT ||
            exo.currentMediaItemIndex != INITIAL_MEDIA_ITEM_INDEX
        ) {
            return
        }
        activeClipPhase = ClipPassPhase.MAIN
        exo.seekTo(LOOP_FIRST_PREROLL_INDEX, 0L)
        if (exo.mediaItemCount > LOOP_PREROLL_SOURCE_COUNT &&
            exo.getMediaItemAt(INITIAL_MEDIA_ITEM_INDEX).mediaId == MEDIA_ID_SINGLE
        ) {
            exo.removeMediaItem(INITIAL_MEDIA_ITEM_INDEX)
        }
        _state.value = _state.value.copy(positionMs = activeClipSpec.clipStartMs)
    }

    private fun cancelLoopEndMsg() {
        val msg = pendingLoopEndMsg ?: return
        pendingLoopEndMsg = null
        runCatching { msg.cancel() }
    }

    /** ライブラリの更新（ループ・冒頭無音・お気に入り・削除など）を再生中状態と ClippingMediaSource へ即座に反映する */
    fun syncLibrary(tracks: List<MusicTrack>) {
        runOnMain {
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
                return@runOnMain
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

            // 再生中曲のループ範囲や冒頭無音設定が 0.01s 変更されたら ClippingMediaSource を即再構築する
            val exo = exoPlayer
            val slot = activeSlot
            if (curTrack != null &&
                updatedTrack != null &&
                curTrack.id == updatedTrack.id &&
                exo != null &&
                slot != null &&
                slot.trackId == updatedTrack.id
            ) {
                val clipParamsChanged = curTrack.loopEnabled != updatedTrack.loopEnabled ||
                    curTrack.loopStartMs != updatedTrack.loopStartMs ||
                    curTrack.loopEndMs != updatedTrack.loopEndMs ||
                    curTrack.leadingSilenceMs != updatedTrack.leadingSilenceMs
                if (clipParamsChanged) {
                    val fullDur = activeFullDurationMs.coerceAtLeast(updatedTrack.durationMs)
                    val newSpec = MusicPlaybackClipPolicy.resolveSpec(
                        track = updatedTrack,
                        playbackMode = _state.value.playbackMode,
                        fullDurationMs = fullDur
                    )
                    if (newSpec != activeClipSpec) {
                        val liveUiPos = getLivePositionMs()
                        val resumeUiMs = MusicPlaybackClipPolicy.resolveResumeUiMs(
                            oldSpec = activeClipSpec,
                            newSpec = newSpec,
                            currentUiPosMs = liveUiPos,
                            fullDurationMs = fullDur
                        )
                        reconfigureActiveSource(
                            exo = exo,
                            slot = slot,
                            newSpec = newSpec,
                            targetUiMs = resumeUiMs,
                            shouldPlay = _state.value.isPlaying,
                            volumeMode = ConfigureVolumeMode.KEEP_CURRENT
                        )
                    }
                }
            }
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
        runOnMain {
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
    }

    private fun startTrackAt(
        index: Int,
        historyMode: HistoryMode,
        startUiOverrideMs: Long? = null
    ) {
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
        parkOrStopActive(windowPlan.keepTrackIds)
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
                ctx = ctx,
                startUiOverrideMs = startUiOverrideMs
            )
            return
        }

        val knownSilenceMs = lookupKnownSilenceMs(track, file)
        val initialTrack = if (knownSilenceMs >= 0L && track.leadingSilenceMs != knownSilenceMs) {
            track.copy(leadingSilenceMs = knownSilenceMs)
        } else {
            track
        }
        val initialSpec = MusicPlaybackClipPolicy.resolveSpec(
            track = initialTrack,
            playbackMode = _state.value.playbackMode,
            fullDurationMs = initialTrack.durationMs
        )
        val initialStartMs = startUiOverrideMs ?: initialSpec.initialSeekUiMs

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
                ctx = ctx,
                startUiOverrideMs = startUiOverrideMs
            )
        }
    }

    /** 待機スロット（次曲／前曲 RAM バッファ）から即時昇格して 0ms I/O で再生を開始する */
    private fun activateReadySlot(
        slot: PreparedTrackSlot,
        track: MusicTrack,
        file: File,
        queue: List<MusicTrack>,
        targetIndex: Int,
        generation: Long,
        ctx: Context?,
        startUiOverrideMs: Long?
    ) {
        val knownSilence = lookupKnownSilenceMs(track, file)
        val effectiveSilence = if (knownSilence >= 0L) knownSilence else slot.leadingSilenceMs
        val finalTrack = if (effectiveSilence >= 0L && track.leadingSilenceMs != effectiveSilence) {
            track.copy(leadingSilenceMs = effectiveSilence)
        } else {
            track
        }
        val duration = slot.durationMs.coerceAtLeast(finalTrack.durationMs)
        val spec = MusicPlaybackClipPolicy.resolveSpec(
            track = finalTrack,
            playbackMode = _state.value.playbackMode,
            fullDurationMs = duration
        )
        val startUiMs = startUiOverrideMs ?: spec.initialSeekUiMs

        activeSlot = slot
        activeFullDurationMs = duration
        MusicTrackMemoryPool.registerActive(slot)

        val initialPhase = MusicPlaybackClipPolicy.resolvePhase(spec, startUiMs)
        _state.value = _state.value.copy(
            currentTrack = finalTrack,
            queueIndex = targetIndex,
            isPlaying = true,
            positionMs = MusicPlaybackClipPolicy.clampUiSeekMs(spec, startUiMs, duration, initialPhase),
            durationMs = duration
        )
        persistCurrentState()
        if (ctx != null && !finalTrack.isEphemeralStream) {
            MusicLibraryStore.markPlayed(ctx, finalTrack.id)
        }

        startWithExoPlayer(
            slot = slot,
            spec = spec,
            startUiMs = startUiMs,
            generation = generation
        )
        MusicTrackMemoryPool.schedulePreload(ctx, queue, targetIndex, finalTrack.id)
    }

    private suspend fun prepareAndStartTrack(
        generation: Long,
        track: MusicTrack,
        file: File,
        queue: List<MusicTrack>,
        targetIndex: Int,
        ctx: Context?,
        startUiOverrideMs: Long?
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
                _state.value = _state.value.copy(isPlaying = false)
            }
            return
        }

        val (slot, resolvedSilence) = prepared
        if (generation != playGeneration) {
            return
        }

        val latestTrack = _state.value.currentTrack?.takeIf { it.id == track.id } ?: track
        val duration = slot.durationMs.coerceAtLeast(latestTrack.durationMs)
        val finalTrack = if (resolvedSilence != null && latestTrack.leadingSilenceMs != resolvedSilence) {
            latestTrack.copy(leadingSilenceMs = resolvedSilence)
        } else {
            latestTrack
        }
        val spec = MusicPlaybackClipPolicy.resolveSpec(
            track = finalTrack,
            playbackMode = _state.value.playbackMode,
            fullDurationMs = duration
        )
        val startUiMs = startUiOverrideMs ?: spec.initialSeekUiMs

        activeSlot = slot
        activeFullDurationMs = duration
        MusicTrackMemoryPool.registerActive(slot)
        val initialPhase = MusicPlaybackClipPolicy.resolvePhase(spec, startUiMs)
        _state.value = _state.value.copy(
            currentTrack = finalTrack,
            queueIndex = targetIndex,
            isPlaying = true,
            positionMs = MusicPlaybackClipPolicy.clampUiSeekMs(spec, startUiMs, duration, initialPhase),
            durationMs = duration
        )
        if (ctx != null && !finalTrack.isEphemeralStream) {
            MusicLibraryStore.markPlayed(ctx, finalTrack.id)
        }

        startWithExoPlayer(
            slot = slot,
            spec = spec,
            startUiMs = startUiMs,
            generation = generation
        )
        // 現在曲の再生開始直後に「次曲 → 前曲」の順でメモリへ先読みする
        MusicTrackMemoryPool.schedulePreload(ctx, queue, targetIndex, finalTrack.id)
    }

    private fun startWithExoPlayer(
        slot: PreparedTrackSlot,
        spec: PlaybackClipSpec,
        startUiMs: Long,
        generation: Long
    ) {
        if (generation != playGeneration) {
            return
        }
        val exo = ensureExoPlayer() ?: run {
            pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.KEEP_FOCUS)
            return
        }
        reconfigureActiveSource(
            exo = exo,
            slot = slot,
            newSpec = spec,
            targetUiMs = startUiMs,
            shouldPlay = true,
            volumeMode = ConfigureVolumeMode.FRESH_START
        )
    }

    private fun reconfigureActiveSource(
        exo: ExoPlayer,
        slot: PreparedTrackSlot,
        newSpec: PlaybackClipSpec,
        targetUiMs: Long,
        shouldPlay: Boolean,
        volumeMode: ConfigureVolumeMode
    ) {
        val ctx = appContext ?: return
        val file = File(slot.localPath)
        if (!file.isFile && (slot.audioBytes == null || slot.audioBytes.isEmpty())) {
            pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.KEEP_FOCUS)
            return
        }
        if (shouldPlay && !requestAudioFocus()) {
            return
        }

        val fullDur = activeFullDurationMs.coerceAtLeast(slot.durationMs)
        val effectiveSpec = if (newSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
            targetUiMs < newSpec.introStartMs
        ) {
            newSpec.copy(introStartMs = 0L)
        } else {
            newSpec
        }
        val phase = MusicPlaybackClipPolicy.resolvePhase(effectiveSpec, targetUiMs)
        val relativeStartMs = MusicPlaybackClipPolicy.toPlayerSeekMs(effectiveSpec, targetUiMs, fullDur, phase)
        val clampedUiMs = MusicPlaybackClipPolicy.clampUiSeekMs(effectiveSpec, targetUiMs, fullDur, phase)

        cancelLoopEndMsg()
        activeClipSpec = effectiveSpec
        activeClipPhase = phase
        exo.setSeekParameters(SeekParameters.EXACT)

        if (volumeMode == ConfigureVolumeMode.FRESH_START) {
            val startMode = MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.FRESH_TRACK)
            val initVol = MusicPlaybackFadePolicy.initialVolume(startMode)
            fadeJob?.cancel()
            fadeJob = null
            currentVolume = initVol
            applyExoVolume(initVol)
        }

        // ループ時は独立した複数ソースを REPEAT_MODE_ALL で連結し、イントロがある1周目は [intro, loopA, loopB] で先頭から開始する
        if (effectiveSpec.loopBehavior == PlayerLoopBehavior.REPEAT_ONE) {
            val sources = if (phase == ClipPassPhase.INTRO_PASS && effectiveSpec.hasIntroPass) {
                listOf(
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.INTRO_PASS, MEDIA_ID_INTRO),
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A),
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B)
                )
            } else {
                listOf(
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A),
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B)
                )
            }
            exo.repeatMode = Player.REPEAT_MODE_ALL
            exo.setMediaSources(sources, INITIAL_MEDIA_ITEM_INDEX, relativeStartMs)
        } else {
            val mediaSource = buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_SINGLE)
            exo.repeatMode = Player.REPEAT_MODE_OFF
            exo.setMediaSource(mediaSource, relativeStartMs)
        }

        exo.prepare()
        exo.playWhenReady = shouldPlay

        if (shouldPlay) {
            registerBecomingNoisyReceiver()
            _state.value = _state.value.copy(isPlaying = true, positionMs = clampedUiMs)
            val sid = exo.audioSessionId
            if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
                MusicAudioVisualizer.start(ctx, sid)
            }
            if (volumeMode == ConfigureVolumeMode.FRESH_START &&
                MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.FRESH_TRACK) == StartVolumeMode.FADE_IN
            ) {
                startFadeIn(exo)
            }
            startTicker()
        } else {
            _state.value = _state.value.copy(isPlaying = false, positionMs = clampedUiMs)
        }
    }

    private fun buildMediaSource(
        app: Context,
        file: File,
        ramBytes: ByteArray?,
        spec: PlaybackClipSpec
    ): MediaSource {
        return buildTaggedSource(app, file, ramBytes, spec, ClipPassPhase.MAIN, MEDIA_ID_SINGLE)
    }

    private fun buildTaggedSource(
        app: Context,
        file: File,
        ramBytes: ByteArray?,
        spec: PlaybackClipSpec,
        phase: ClipPassPhase,
        mediaId: String
    ): MediaSource {
        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
        val dataSourceFactory: DataSource.Factory = if (ramBytes != null && ramBytes.isNotEmpty()) {
            DataSource.Factory { ByteArrayDataSource(ramBytes) }
        } else {
            DefaultDataSource.Factory(app)
        }
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setMediaId(mediaId)
            .build()
        val baseSource: MediaSource = ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory)
            .createMediaSource(mediaItem)

        // ループ折り返し時の AudioSink 不連続フラッシュによる無音を防ぐため enableInitialDiscontinuity=false を指定する
        return when (spec.kind) {
            PlaybackClipKind.CUSTOM_AB_LOOP -> {
                val startUs = if (phase == ClipPassPhase.INTRO_PASS && spec.hasIntroPass) {
                    spec.introStartUs
                } else {
                    spec.clipStartUs
                }
                val endUs = spec.clipEndUs ?: C.TIME_END_OF_SOURCE
                ClippingMediaSource(
                    baseSource,
                    startUs,
                    endUs,
                    /* enableInitialDiscontinuity = */ false,
                    /* allowDynamicClippingUpdates = */ false,
                    /* relativeToDefaultPosition = */ false
                )
            }
            PlaybackClipKind.LEADING_SILENCE_REPEAT -> {
                ClippingMediaSource(
                    baseSource,
                    spec.clipStartUs,
                    C.TIME_END_OF_SOURCE,
                    /* enableInitialDiscontinuity = */ false,
                    /* allowDynamicClippingUpdates = */ false,
                    /* relativeToDefaultPosition = */ false
                )
            }
            PlaybackClipKind.FULL -> baseSource
        }
    }

    private fun ensureExoPlayer(): ExoPlayer? {
        exoPlayer?.let { return it }
        val ctx = appContext ?: return null
        val media3AudioAttrs = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val created = ExoPlayer.Builder(ctx)
            .setLooper(Looper.getMainLooper())
            .setAudioAttributes(media3AudioAttrs, false)
            .build()
        created.setSeekParameters(SeekParameters.EXACT)
        created.addListener(playerListener)
        exoPlayer = created
        return created
    }

    /** 直前まで再生していた曲の RAM スロットが保持ウィンドウ内（距離1）なら待機へ戻す */
    private fun parkOrStopActive(keepIds: Set<String>) {
        cancelLoopEndMsg()
        fadeJob?.cancel()
        fadeJob = null
        unregisterBecomingNoisyReceiver()
        MusicAudioVisualizer.release()
        currentVolume = MusicPlaybackFadePolicy.FULL_VOLUME

        val prevSlot = activeSlot
        activeSlot = null
        if (prevSlot != null) {
            MusicTrackMemoryPool.parkActive(prevSlot, keepIds)
        }
        exoPlayer?.let { exo ->
            runCatching {
                exo.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                exo.playWhenReady = false
                exo.stop()
            }
        }
    }

    private fun refreshPreloadWindow() {
        val current = _state.value
        if (current.queue.isEmpty() || current.queueIndex !in current.queue.indices) {
            MusicTrackMemoryPool.clearStandby()
            return
        }
        if (activeSlot == null && !current.isPlaying) {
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
            val fullDur = activeFullDurationMs.coerceAtLeast(current.durationMs)
            val targetMs = MusicLeadingSilencePolicy.resolveStartMs(
                track = updated,
                durationMs = fullDur,
                mode = TrackStartMode.NORMAL
            )
            val exo = exoPlayer
            val slot = activeSlot
            if (exo != null &&
                current.isPlaying &&
                activeClipSpec.kind != PlaybackClipKind.CUSTOM_AB_LOOP
            ) {
                val livePos = getLivePositionMs()
                if (MusicLeadingSilencePolicy.shouldLateSkip(livePos, targetMs)) {
                    val newSpec = MusicPlaybackClipPolicy.resolveSpec(updated, current.playbackMode, fullDur)
                    if (newSpec != activeClipSpec && slot != null && slot.trackId == trackId) {
                        reconfigureActiveSource(
                            exo = exo,
                            slot = slot,
                            newSpec = newSpec,
                            targetUiMs = targetMs,
                            shouldPlay = true,
                            volumeMode = ConfigureVolumeMode.KEEP_CURRENT
                        )
                    } else {
                        exo.seekTo(targetMs)
                    }
                    _state.value = _state.value.copy(currentTrack = updated, positionMs = targetMs)
                    return@launch
                }
            }
            _state.value = current.copy(currentTrack = updated)
        }
    }

    private fun replaceCurrentTrackMeta(updated: MusicTrack) {
        val current = _state.value
        val updatedQueue = current.queue.map { if (it.id == updated.id) updated else it }
        originalQueue = originalQueue.map { if (it.id == updated.id) updated else it }
        _state.value = current.copy(
            currentTrack = updated,
            queue = updatedQueue
        )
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
        val silenceStart = MusicLeadingSilencePolicy.resolveStartMs(
            track = hydrated,
            durationMs = activeFullDurationMs.coerceAtLeast(state.durationMs),
            mode = TrackStartMode.NORMAL
        )
        if (state.playbackMode == PlaybackMode.REPEAT_ONE && active.hasValidCustomLoop()) {
            return silenceStart.coerceIn(0L, active.loopStartMs.coerceAtLeast(0L))
        }
        return silenceStart
    }

    private fun cancelPendingPrepare() {
        playGeneration++
        prepareJob?.cancel()
        prepareJob = null
    }

    private fun advance(trigger: AdvanceTrigger) {
        val currentState = _state.value
        val queue = currentState.queue
        if (queue.isEmpty()) {
            return
        }
        if (trigger == AdvanceTrigger.TRACK_ENDED && currentState.playbackMode == PlaybackMode.REPEAT_ONE) {
            // ExoPlayer の2アイテム REPEAT_MODE_ALL で通常はシームレス折り返しされるが、万一 STATE_ENDED 到達時の安全フォールバック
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
        runOnMain {
            val exo = exoPlayer ?: return@runOnMain
            if (isExoPlayingSafe()) {
                val sid = exo.audioSessionId
                if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
                    MusicAudioVisualizer.start(context, sid)
                }
            }
        }
    }

    /**
     * グリッチ防止のマイクロフェード停止（手動一時停止時）および即時停止（イヤホン切断・他メディア割込時）:
     *   1. UIとビジュアライザー減衰を即時反映（AudioEffectはまだ切らない）
     *   2. IMMEDIATE なら即座に pause()、FADE_OUT なら 36ms フェード後に pause()
     *   3. 音声停止完了後に Visualizer ハードウェアを無効化（AudioFlinger の音量跳ね返りを防止）
     */
    private fun pauseInternal(pauseMode: PauseMode, focusRelease: FocusReleaseMode) {
        cancelPendingPrepare()
        stopTicker()
        fadeJob?.cancel()
        fadeJob = null
        unregisterBecomingNoisyReceiver()
        MusicAudioVisualizer.beginVisualDecay()
        _state.value = _state.value.copy(isPlaying = false)

        val exo = exoPlayer ?: run {
            MusicAudioVisualizer.disableHardware()
            if (focusRelease == FocusReleaseMode.ABANDON_FOCUS) {
                abandonAudioFocus()
            }
            return
        }
        if (pauseMode == PauseMode.IMMEDIATE) {
            currentVolume = MusicPlaybackFadePolicy.SILENT_VOLUME
            runCatching {
                exo.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                exo.playWhenReady = false
            }
            MusicAudioVisualizer.disableHardware()
            if (focusRelease == FocusReleaseMode.ABANDON_FOCUS) {
                abandonAudioFocus()
            }
            return
        }
        val startVol = currentVolume.coerceIn(0f, 1f)
        fadeJob = scope.launch {
            if (isExoPlayingSafe() || exo.playWhenReady) {
                for (step in 1..FADE_OUT_STEPS) {
                    val remain = 1f - (step.toFloat() / FADE_OUT_STEPS.toFloat())
                    val v = startVol * remain * remain
                    currentVolume = v
                    applyExoVolume(v)
                    delay(FADE_STEP_MS)
                }
                currentVolume = MusicPlaybackFadePolicy.SILENT_VOLUME
                applyExoVolume(MusicPlaybackFadePolicy.SILENT_VOLUME)
                delay(SILENCE_FLUSH_MS)
                runCatching {
                    exo.playWhenReady = false
                }
            }
            MusicAudioVisualizer.disableHardware()
            if (focusRelease == FocusReleaseMode.ABANDON_FOCUS) {
                abandonAudioFocus()
            }
        }
    }

    private fun resumeInternal(exo: ExoPlayer, focusMode: FocusAcquireMode) {
        if (focusMode == FocusAcquireMode.REQUEST && !requestAudioFocus()) {
            return
        }
        val volumeMode = MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.RESUME_PAUSED)
        fadeJob?.cancel()
        fadeJob = null
        val alreadyPlaying = isExoPlayingSafe()
        if (!alreadyPlaying) {
            val initVol = MusicPlaybackFadePolicy.initialVolume(volumeMode)
            currentVolume = initVol
            applyExoVolume(initVol)
            runCatching {
                if (exo.playbackState == Player.STATE_ENDED) {
                    exo.seekTo(0L)
                }
                exo.playWhenReady = true
            }
        }
        registerBecomingNoisyReceiver()
        _state.value = _state.value.copy(isPlaying = true)
        startTicker()
        val sid = exo.audioSessionId
        if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
            appContext?.let { ctx -> MusicAudioVisualizer.start(ctx, sid) }
        }
        if (volumeMode == StartVolumeMode.FADE_IN) {
            startFadeIn(exo)
        }
    }

    private fun startFadeIn(exo: ExoPlayer) {
        fadeJob?.cancel()
        val startVol = currentVolume.coerceIn(0f, 1f)
        fadeJob = scope.launch {
            for (step in 1..FADE_IN_STEPS) {
                val frac = step.toFloat() / FADE_IN_STEPS.toFloat()
                val v = startVol + (MusicPlaybackFadePolicy.FULL_VOLUME - startVol) * frac
                currentVolume = v
                runCatching { exo.volume = v }
                delay(FADE_STEP_MS)
            }
            currentVolume = MusicPlaybackFadePolicy.FULL_VOLUME
            runCatching { exo.volume = MusicPlaybackFadePolicy.FULL_VOLUME }
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (true) {
                val exo = exoPlayer ?: break
                if (!_state.value.isPlaying && !exo.playWhenReady) {
                    break
                }
                val st = _state.value
                val fullDur = activeFullDurationMs.coerceAtLeast(st.durationMs)
                val rawPos = runCatching { exo.currentPosition.coerceAtLeast(0L) }.getOrDefault(0L)
                val uiPos = MusicPlaybackClipPolicy.toUiPositionMs(activeClipSpec, rawPos, fullDur, activeClipPhase)
                val reportedDur = if (!activeClipSpec.isClipped || activeClipPhase == ClipPassPhase.UNCLIPPED_PASS) {
                    val d = runCatching { exo.duration }.getOrDefault(C.TIME_UNSET)
                    if (d != C.TIME_UNSET && d > 0L) {
                        activeFullDurationMs = d
                        d
                    } else {
                        fullDur
                    }
                } else {
                    fullDur
                }
                _state.value = _state.value.copy(
                    positionMs = uiPos,
                    durationMs = reportedDur.coerceAtLeast(0L)
                )
                val interval = if (activeClipSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP) {
                    LOOP_UI_POLL_MS
                } else {
                    PROGRESS_POLL_MS
                }
                delay(interval)
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun releasePlayer() {
        cancelLoopEndMsg()
        fadeJob?.cancel()
        fadeJob = null
        unregisterBecomingNoisyReceiver()
        activeSlot = null
        activeFullDurationMs = 0L
        activeClipSpec = PlaybackClipSpec(
            kind = PlaybackClipKind.FULL,
            clipStartMs = 0L,
            clipEndMs = null,
            initialSeekUiMs = 0L,
            loopBehavior = PlayerLoopBehavior.NONE
        )
        activeClipPhase = ClipPassPhase.MAIN
        val exo = exoPlayer
        exoPlayer = null
        if (exo != null) {
            runCatching {
                exo.removeListener(playerListener)
                exo.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                exo.stop()
                exo.release()
            }
        }
        currentVolume = MusicPlaybackFadePolicy.FULL_VOLUME
        MusicAudioVisualizer.release()
    }

    private fun isExoPlayingSafe(): Boolean {
        val exo = exoPlayer ?: return false
        return runCatching { exo.isPlaying }.getOrDefault(false)
    }

    private fun applyExoVolume(volume: Float) {
        val exo = exoPlayer ?: return
        runCatching { exo.volume = volume.coerceIn(0f, 1f) }
    }

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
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
