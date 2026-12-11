package com.example.kennys_dokidoki_wallpaper

import android.content.ComponentCallbacks2
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.MediaSource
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
 *   [MusicActivity / NowPlayingSheet / MusicPlaybackService (MediaSession)]
 *                  │
 *                  v
 *       MusicPlayerController ──▶ StateFlow<MusicPlaybackState>
 *                  │
 *                  ├── MusicPlaybackClipPolicy (ClippingMediaSource / SeekParameters.EXACT)
 *                  ├── MusicExoSourceBuilder   (ファイル直接ストリーム + 次曲ネイティブ先読み)
 *                  ├── MusicAudioFocusHelper   (AudioFocus / イヤホン切断検知)
 *                  └── MusicTrackMemoryPool    (冒頭無音の事前解析キャッシュ)
 */
@OptIn(UnstableApi::class)
object MusicPlayerController {

    private const val PROGRESS_POLL_MS = 400L
    private const val STANDBY_IDLE_RELEASE_MS = 45_000L
    private const val LOOP_UI_POLL_MS = 200L
    private const val RESTART_THRESHOLD_MS = 3_000L
    private const val MAX_HISTORY_SIZE = 200
    private const val FADE_OUT_STEPS = 6
    private const val FADE_IN_STEPS = 4
    private const val FADE_STEP_MS = 6L
    private const val SILENCE_FLUSH_MS = 16L
    private const val INITIAL_ANALYZE_BUDGET_MS = 180L
    private const val LOCAL_MIN_BUFFER_MS = 6_000
    private const val LOCAL_MAX_BUFFER_MS = 12_000
    private const val LOCAL_BUFFER_FOR_PLAYBACK_MS = 100
    private const val LOCAL_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 250
    private const val DUCK_VOLUME = 0.25f
    private const val LOOP_PREROLL_SOURCE_COUNT = 2
    private const val INITIAL_MEDIA_ITEM_INDEX = 0
    private const val LOOP_FIRST_PREROLL_INDEX = 1
    private const val MEDIA_ID_INTRO = MusicExoSourceBuilder.MEDIA_ID_INTRO
    private const val MEDIA_ID_LOOP_A = MusicExoSourceBuilder.MEDIA_ID_LOOP_A
    private const val MEDIA_ID_LOOP_B = MusicExoSourceBuilder.MEDIA_ID_LOOP_B
    private const val MEDIA_ID_SINGLE = MusicExoSourceBuilder.MEDIA_ID_SINGLE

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
    private var sharedAudioSessionId: Int = C.AUDIO_SESSION_ID_UNSET
    private var standbyExoPlayer: ExoPlayer? = null
    private var standbyTrackId: String? = null
    private var standbyClipStartMs: Long = 0L
    private var standbyFileLength: Long = -1L
    private var standbyFileModified: Long = -1L
    private var prevStandbyExoPlayer: ExoPlayer? = null
    private var prevStandbyTrackId: String? = null
    private var prevStandbyClipStartMs: Long = 0L
    private var prevStandbyFileLength: Long = -1L
    private var prevStandbyFileModified: Long = -1L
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
    private var queuedNextTrackId: String? = null
    private var queuedNextClipStartMs: Long = 0L
    private var activeFullDurationMs: Long = 0L
    private var prepareJob: Job? = null
    private var playGeneration: Long = 0L
    private var tickerJob: Job? = null
    private var fadeJob: Job? = null
    private var currentVolume: Float = MusicPlaybackFadePolicy.FULL_VOLUME
    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val idleStandbyReleaseRunnable = Runnable {
        if (!_state.value.isPlaying && !isExoPlayingSafe()) {
            if (standbyExoPlayer != null || prevStandbyExoPlayer != null) {
                releaseStandbyPlayer()
            }
        }
    }
    private var resumeOnFocusGain: Boolean = false
    private val restoreLock = Any()
    private var hasRestored: Boolean = false

    private val focusHelper = MusicAudioFocusHelper(
        mainHandler = mainHandler,
        callbacks = object : AudioFocusCallbacks {
            override fun onFocusLoss() {
                resumeOnFocusGain = false
                pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.ABANDON_FOCUS)
            }

            override fun onFocusLossTransient() {
                val wasPlaying = _state.value.isPlaying || isExoPlayingSafe()
                if (wasPlaying) {
                    resumeOnFocusGain = true
                }
                // 一時中断（OK Google・通話等）ではフォーカスを放棄せず保持し、終了時の AUDIOFOCUS_GAIN で自動再開する
                pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.KEEP_FOCUS)
            }

            override fun onFocusGain() {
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

            override fun onFocusDuck() {
                currentVolume = DUCK_VOLUME
                applyExoVolume(DUCK_VOLUME)
            }

            override fun onBecomingNoisy() {
                resumeOnFocusGain = false
                val playing = _state.value.isPlaying || isExoPlayingSafe()
                if (playing) {
                    pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.ABANDON_FOCUS)
                }
            }
        }
    )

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
                val sid = resolveAudioSessionId(exo)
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
                return
            }

            // 通常再生で ExoPlayer 内の予約次曲（index 1）へシームレス遷移した瞬間、再 prepare なしで状態を次曲へ昇格する
            val promotedTrackId = MusicExoSourceBuilder.parseNextTrackId(mediaItem?.mediaId)
            if (promotedTrackId != null) {
                handleGaplessNextTrack(exo, promotedTrackId)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (activeSlot == null) {
                return
            }
            pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.KEEP_FOCUS)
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

    /** MediaSessionService 起動時に共有 ExoPlayer インスタンスを取得する */
    internal fun ensurePlayerForService(context: Context): ExoPlayer? {
        appContext = context.applicationContext
        return ensureExoPlayer()
    }

    /** MediaSession からの再生要求を MusicPlayerController 経由で処理する */
    internal fun playFromSession(context: Context) {
        val app = context.applicationContext
        runOnMain {
            appContext = app
            if (_state.value.isPlaying) {
                return@runOnMain
            }
            val currentExo = exoPlayer
            if (currentExo != null && activeSlot != null) {
                resumeOnFocusGain = false
                resumeInternal(currentExo, FocusAcquireMode.REQUEST)
                return@runOnMain
            }
            val idx = _state.value.queueIndex
            if (idx in _state.value.queue.indices) {
                startTrackAt(idx, HistoryMode.SKIP)
            }
        }
    }

    /** MediaSession からの一時停止要求をフェード付きで処理する */
    internal fun pauseFromSession() {
        runOnMain {
            if (!_state.value.isPlaying) {
                return@runOnMain
            }
            resumeOnFocusGain = false
            pauseInternal(PauseMode.FADE_OUT, FocusReleaseMode.ABANDON_FOCUS)
        }
    }

    /** 即時キュー試聴（低遅延 PCM）と音が重ならないよう ExoPlayer を即座に無音一時停止する */
    internal fun pauseImmediately() {
        runOnMain {
            if (_state.value.isPlaying || isExoPlayingSafe()) {
                pauseInternal(PauseMode.IMMEDIATE, FocusReleaseMode.KEEP_FOCUS)
            }
        }
    }

    internal fun currentFullDurationMs(): Long {
        return activeFullDurationMs.coerceAtLeast(_state.value.durationMs)
    }

    fun playQueue(
        context: Context,
        tracks: List<MusicTrack>,
        startIndex: Int = 0,
        startShuffled: Boolean = false,
        queueLabel: String = "All Songs"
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
                queueLabel = queueLabel.ifBlank { "All Songs" },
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
                val needsReconfigure = activeClipSpec.kind != fullSpec.kind ||
                    activeClipSpec.clipStartMs != fullSpec.clipStartMs ||
                    activeClipSpec.clipEndMs != fullSpec.clipEndMs ||
                    activeClipSpec.loopBehavior != fullSpec.loopBehavior
                if (needsReconfigure) {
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
                    activeClipSpec = fullSpec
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
                queueLabel = queueLabel.ifBlank { "All Songs" }
            )
            persistCurrentState()
            refreshPreloadWindow()
            exoPlayer?.let { syncUpcomingQueueItem(it) }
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
                    if (!trySwapToPrevStandby(historyIndex)) {
                        startTrackAt(historyIndex, HistoryMode.SKIP)
                    }
                    return@runOnMain
                }
            }
            val prevIndex = if (currentState.queueIndex > 0) {
                currentState.queueIndex - 1
            } else if (currentState.repeatMode == RepeatMode.ALL || currentState.playbackMode == PlaybackMode.REPEAT_ONE) {
                currentState.queue.lastIndex
            } else {
                0
            }
            if (!trySwapToPrevStandby(prevIndex)) {
                startTrackAt(prevIndex, HistoryMode.SKIP)
            }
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
            playHistory.clear()
            startTrackAt(index, HistoryMode.SKIP)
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
            exoPlayer?.let { syncUpcomingQueueItem(it) }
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
                ModeTransitionAction.NO_OP -> {
                    syncUpcomingQueueItem(exo)
                }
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

        val activeTrack = _state.value.currentTrack
        if (nextSpec.loopBehavior == PlayerLoopBehavior.NONE) {
            exo.repeatMode = Player.REPEAT_MODE_OFF
            trimToCurrentItem(exo)
            queuedNextTrackId = null
            queuedNextClipStartMs = 0L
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
            syncUpcomingQueueItem(exo)
            return
        }

        // REPEAT_ONE へ無停止移行：現在再生中アイテムを index 0 に残したまま後続ループ用ソースを追加する
        trimToCurrentItem(exo)
        queuedNextTrackId = null
        queuedNextClipStartMs = 0L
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
                    buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, activeTrack)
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
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, activeTrack)
                    )
                    exo.repeatMode = Player.REPEAT_MODE_ALL
                    activeClipSpec = nextSpec
                    activeClipPhase = ClipPassPhase.MAIN
                } else {
                    // 1周目（無カット再生中）はそのまま鳴らし切り、後ろに無音スキップ済み2ソースを連結する
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A, activeTrack)
                    )
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, activeTrack)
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
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, activeTrack)
                    )
                    exo.repeatMode = Player.REPEAT_MODE_ALL
                    activeClipSpec = nextSpec
                    activeClipPhase = ClipPassPhase.MAIN
                } else {
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A, activeTrack)
                    )
                    exo.addMediaSource(
                        buildTaggedSource(ctx, file, slot.audioBytes, nextSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, activeTrack)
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
        prepareStandbyNextPlayer()
        preparePrevStandbyPlayer()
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
            (activeClipPhase != ClipPassPhase.UNCLIPPED_PASS && activeClipPhase != ClipPassPhase.INTRO_PASS)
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
        val firstId = exo.getMediaItemAt(INITIAL_MEDIA_ITEM_INDEX).mediaId
        if (exo.mediaItemCount > LOOP_PREROLL_SOURCE_COUNT &&
            firstId != MEDIA_ID_LOOP_A &&
            firstId != MEDIA_ID_LOOP_B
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
            val queueClipOrSilenceChanged = !queueIdsChanged &&
                updatedQueue.indices.any { idx ->
                    val oldT = current.queue[idx]
                    val newT = updatedQueue[idx]
                    oldT.leadingSilenceMs != newT.leadingSilenceMs ||
                        oldT.loopEnabled != newT.loopEnabled ||
                        oldT.loopStartMs != newT.loopStartMs ||
                        oldT.loopEndMs != newT.loopEndMs
                }
            val currentIdChanged = updatedTrack?.id != current.currentTrack?.id
            if (queueIdsChanged || currentIdChanged || newIndex != current.queueIndex) {
                persistCurrentState()
                refreshPreloadWindow()
                exoPlayer?.let { syncUpcomingQueueItem(it) }
                prepareStandbyNextPlayer()
                preparePrevStandbyPlayer()
            } else if (queueClipOrSilenceChanged) {
                exoPlayer?.let { syncUpcomingQueueItem(it) }
                prepareStandbyNextPlayer()
                preparePrevStandbyPlayer()
            }

            // 再生中曲のループ範囲や冒頭無音設定が変更されたら反映する。
            // ただし MediaSource 構成自体が変わらない場合（通常再生での冒頭無音秒数変更など）は
            // 再 prepare() で再生を一瞬止めず、spec と slot のみ無停止更新する。
            val exo = exoPlayer
            val slot = activeSlot
            if (curTrack != null &&
                updatedTrack != null &&
                curTrack.id == updatedTrack.id &&
                exo != null &&
                slot != null &&
                slot.trackId == updatedTrack.id
            ) {
                val updatedSlot = if (slot.leadingSilenceMs != updatedTrack.leadingSilenceMs) {
                    slot.copy(leadingSilenceMs = updatedTrack.leadingSilenceMs).also {
                        activeSlot = it
                        MusicTrackMemoryPool.registerActive(it)
                    }
                } else {
                    slot
                }
                val fullDur = activeFullDurationMs.coerceAtLeast(updatedTrack.durationMs)
                val newSpec = MusicPlaybackClipPolicy.resolveSpec(
                    track = updatedTrack,
                    playbackMode = _state.value.playbackMode,
                    fullDurationMs = fullDur
                )
                val clipParamsChanged = curTrack.loopEnabled != updatedTrack.loopEnabled ||
                    curTrack.loopStartMs != updatedTrack.loopStartMs ||
                    curTrack.loopEndMs != updatedTrack.loopEndMs ||
                    curTrack.leadingSilenceMs != updatedTrack.leadingSilenceMs ||
                    slot.leadingSilenceMs != updatedTrack.leadingSilenceMs ||
                    newSpec != activeClipSpec
                if (clipParamsChanged && newSpec != activeClipSpec) {
                    val sourceStructureChanged = MusicPlaybackClipPolicy.shouldReconfigureOnLibrarySync(
                        activeSpec = activeClipSpec,
                        newSpec = newSpec
                    )
                    if (!sourceStructureChanged) {
                        // 待機昇格・ギャップレス遷移で先頭無音クリップ中の通常再生は clipStartMs を維持し、シーク位置のズレを防ぐ
                        if (activeClipSpec.kind == newSpec.kind &&
                            activeClipSpec.clipStartMs == newSpec.clipStartMs
                        ) {
                            activeClipSpec = newSpec
                        }
                    } else {
                        val liveUiPos = getLivePositionMs()
                        val resumeUiMs = MusicPlaybackClipPolicy.resolveResumeUiMs(
                            oldSpec = activeClipSpec,
                            newSpec = newSpec,
                            currentUiPosMs = liveUiPos,
                            fullDurationMs = fullDur
                        )
                        reconfigureActiveSource(
                            exo = exo,
                            slot = updatedSlot,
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
            val cur = _state.value.currentTrack
            val keepKeys = setOfNotNull(cur?.artPath, cur?.thumbPath)
            MusicArtworkPreloadCache.evictStandby(keepKeys)
            runOnMain { releaseStandbyPlayer() }
        }
    }

    fun onLowMemory() {
        MusicTrackMemoryPool.clearStandby()
        val cur = _state.value.currentTrack
        val keepKeys = setOfNotNull(cur?.artPath, cur?.thumbPath)
        MusicArtworkPreloadCache.evictStandby(keepKeys)
        runOnMain { releaseStandbyPlayer() }
    }

    fun stop() {
        runOnMain {
            resumeOnFocusGain = false
            cancelIdleStandbyRelease()
            cancelPendingPrepare()
            stopTicker()
            unregisterBecomingNoisyReceiver()
            releasePlayer()
            MusicTrackMemoryPool.clearAll()
            MusicArtworkPreloadCache.clear()
            abandonAudioFocus()
            appContext?.let { MusicPlaybackService.stopIfRunning(it) }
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
        cancelIdleStandbyRelease()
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
        startWithExoPlayer(
            slot = slot,
            spec = spec,
            startUiMs = startUiMs,
            generation = generation
        )
        persistCurrentState()
        if (ctx != null && !finalTrack.isEphemeralStream) {
            MusicLibraryStore.markPlayed(ctx, finalTrack.id)
        }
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
        if (shouldPlay) {
            cancelIdleStandbyRelease()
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

        val activeTrack = _state.value.currentTrack
        // ループ時は独立した複数ソースを REPEAT_MODE_ALL で連結し、通常再生時は次曲を ExoPlayer 予約リストへ積む
        if (effectiveSpec.loopBehavior == PlayerLoopBehavior.REPEAT_ONE) {
            queuedNextTrackId = null
            queuedNextClipStartMs = 0L
            val sources = if (phase == ClipPassPhase.INTRO_PASS && effectiveSpec.hasIntroPass) {
                listOf(
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.INTRO_PASS, MEDIA_ID_INTRO, activeTrack),
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A, activeTrack),
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, activeTrack)
                )
            } else {
                listOf(
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A, activeTrack),
                    buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, activeTrack)
                )
            }
            exo.repeatMode = Player.REPEAT_MODE_ALL
            // 先頭1ソースだけで即座に prepare() を開始し、後続ループソースは直後に追加して初期ロードを軽量化する
            exo.setMediaSource(sources.first(), relativeStartMs)
            exo.prepare()
            exo.playWhenReady = shouldPlay
            for (i in 1 until sources.size) {
                exo.addMediaSource(sources[i])
            }
        } else {
            val currentSource = buildTaggedSource(ctx, file, slot.audioBytes, effectiveSpec, ClipPassPhase.MAIN, MEDIA_ID_SINGLE, activeTrack)
            val nextTriple = buildNextSourceForState(ctx, _state.value)
            exo.repeatMode = Player.REPEAT_MODE_OFF
            if (nextTriple != null) {
                queuedNextTrackId = nextTriple.second
                queuedNextClipStartMs = nextTriple.third
                exo.setMediaSources(listOf(currentSource, nextTriple.first), INITIAL_MEDIA_ITEM_INDEX, relativeStartMs)
            } else {
                queuedNextTrackId = null
                queuedNextClipStartMs = 0L
                exo.setMediaSource(currentSource, relativeStartMs)
            }
            exo.prepare()
            exo.playWhenReady = shouldPlay
        }

        if (shouldPlay) {
            registerBecomingNoisyReceiver()
            MusicPlaybackService.ensureStarted(ctx)
            _state.value = _state.value.copy(isPlaying = true, positionMs = clampedUiMs)
            val sid = resolveAudioSessionId(exo)
            if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
                MusicAudioVisualizer.start(ctx, sid)
            }
            if (volumeMode == ConfigureVolumeMode.FRESH_START &&
                MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.FRESH_TRACK) == StartVolumeMode.FADE_IN
            ) {
                startFadeIn(exo)
            }
            startTicker()
            prepareStandbyNextPlayer()
            preparePrevStandbyPlayer()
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
        mediaId: String,
        track: MusicTrack? = null
    ): MediaSource {
        return MusicExoSourceBuilder.buildTaggedSource(app, file, ramBytes, spec, phase, mediaId, track)
    }

    private fun resolveNextPlayable(state: MusicPlaybackState): Pair<Int, MusicTrack>? {
        if (state.playbackMode == PlaybackMode.REPEAT_ONE) {
            return null
        }
        val queue = state.queue
        if (queue.size <= 1 || state.queueIndex !in queue.indices) {
            return null
        }
        for (offset in 1 until queue.size) {
            val candIdx = (state.queueIndex + offset) % queue.size
            if (candIdx == state.queueIndex) {
                continue
            }
            val cand = queue[candIdx]
            if (File(cand.localPath).isFile) {
                return candIdx to cand
            }
        }
        return null
    }

    private fun buildNextSourceForState(
        ctx: Context,
        state: MusicPlaybackState
    ): Triple<MediaSource, String, Long>? {
        val (_, nextTrack) = resolveNextPlayable(state) ?: return null
        val file = File(nextTrack.localPath)
        val knownSilence = lookupKnownSilenceMs(nextTrack, file)
        val hydrated = if (knownSilence >= 0L) {
            nextTrack.copy(leadingSilenceMs = knownSilence)
        } else {
            nextTrack
        }
        val clipStartMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = hydrated,
            durationMs = hydrated.durationMs,
            mode = TrackStartMode.NORMAL
        )
        val source = MusicExoSourceBuilder.buildNextQueueSource(ctx, nextTrack, file, knownSilence)
        return Triple(source, nextTrack.id, clipStartMs)
    }

    /** 通常再生中、index 0 の再生を止めずに ExoPlayer の次曲（index 1）だけを最新キューへ同期する */
    private fun syncUpcomingQueueItem(exo: ExoPlayer) {
        val ctx = appContext ?: return
        if (activeSlot == null || activeClipSpec.loopBehavior != PlayerLoopBehavior.NONE) {
            return
        }
        if (exo.mediaItemCount == 0 || exo.currentMediaItemIndex != INITIAL_MEDIA_ITEM_INDEX) {
            return
        }
        val desired = buildNextSourceForState(ctx, _state.value)
        val existingNextId = if (exo.mediaItemCount > 1) {
            MusicExoSourceBuilder.parseNextTrackId(exo.getMediaItemAt(1).mediaId)
        } else {
            null
        }
        if (desired == null) {
            if (exo.mediaItemCount > 1) {
                trimToCurrentItem(exo)
            }
            queuedNextTrackId = null
            queuedNextClipStartMs = 0L
            clearStandbyMedia()
            return
        }
        if (existingNextId == desired.second &&
            queuedNextTrackId == desired.second &&
            queuedNextClipStartMs == desired.third &&
            exo.mediaItemCount == 2
        ) {
            prepareStandbyNextPlayer()
            preparePrevStandbyPlayer()
            return
        }
        trimToCurrentItem(exo)
        exo.addMediaSource(desired.first)
        queuedNextTrackId = desired.second
        queuedNextClipStartMs = desired.third
        prepareStandbyNextPlayer()
        preparePrevStandbyPlayer()
    }

    /** ExoPlayer が index 1 の予約次曲へ遷移した際（曲末自動遷移・手動高速スキップ共通）、再 prepare なしでアクティブ曲を切り替える */
    private fun handleGaplessNextTrack(exo: ExoPlayer, promotedTrackId: String) {
        if (activeSlot?.trackId == promotedTrackId && _state.value.currentTrack?.id == promotedTrackId) {
            return
        }
        val current = _state.value
        val queue = current.queue
        if (queue.isEmpty()) {
            return
        }
        val expectedNextIdx = if (current.queueIndex in queue.indices) {
            (current.queueIndex + 1) % queue.size
        } else {
            0
        }
        val nextIdx = if (queue.getOrNull(expectedNextIdx)?.id == promotedTrackId) {
            expectedNextIdx
        } else {
            queue.indexOfFirst { it.id == promotedTrackId }
        }
        if (nextIdx !in queue.indices) {
            return
        }
        if (current.queueIndex in queue.indices && current.queueIndex != nextIdx) {
            playHistory.addLast(current.queueIndex)
            if (playHistory.size > MAX_HISTORY_SIZE) {
                playHistory.removeFirst()
            }
        }

        val rawTrack = queue[nextIdx]
        val file = File(rawTrack.localPath)
        val knownSilence = lookupKnownSilenceMs(rawTrack, file)
        val effectiveSilence = if (knownSilence >= 0L) knownSilence else rawTrack.leadingSilenceMs
        val promotedTrack = if (effectiveSilence >= 0L && rawTrack.leadingSilenceMs != effectiveSilence) {
            rawTrack.copy(leadingSilenceMs = effectiveSilence)
        } else {
            rawTrack
        }
        val appliedClipStart = queuedNextClipStartMs.coerceAtLeast(0L)
        queuedNextTrackId = null
        queuedNextClipStartMs = 0L

        val windowPlan = MusicPreloadWindowPolicy.buildWindowPlan(queue, nextIdx)
        activeSlot?.let { prev -> MusicTrackMemoryPool.parkActive(prev, windowPlan.keepTrackIds) }
        MusicTrackMemoryPool.evictOutside(windowPlan.keepTrackIds)

        val newSlot = PreparedTrackSlot(
            trackId = promotedTrack.id,
            localPath = file.absolutePath,
            fileLength = file.length(),
            fileLastModified = file.lastModified(),
            audioBytes = null,
            durationMs = promotedTrack.durationMs.coerceAtLeast(0L),
            leadingSilenceMs = effectiveSilence
        )
        activeSlot = newSlot
        activeFullDurationMs = promotedTrack.durationMs.coerceAtLeast(0L)
        MusicTrackMemoryPool.registerActive(newSlot)
        cancelLoopEndMsg()
        activeClipSpec = if (appliedClipStart > 0L) {
            PlaybackClipSpec(
                kind = PlaybackClipKind.LEADING_SILENCE_REPEAT,
                clipStartMs = appliedClipStart,
                clipEndMs = null,
                initialSeekUiMs = appliedClipStart,
                loopBehavior = PlayerLoopBehavior.NONE
            )
        } else {
            PlaybackClipSpec(
                kind = PlaybackClipKind.FULL,
                clipStartMs = 0L,
                clipEndMs = null,
                initialSeekUiMs = 0L,
                loopBehavior = PlayerLoopBehavior.NONE
            )
        }
        activeClipPhase = ClipPassPhase.MAIN

        // 再生終了した旧 index 0 を外して、再生中トラックを index 0 に揃える
        if (exo.mediaItemCount > 1 &&
            MusicExoSourceBuilder.parseNextTrackId(exo.getMediaItemAt(INITIAL_MEDIA_ITEM_INDEX).mediaId) != promotedTrackId
        ) {
            exo.removeMediaItem(INITIAL_MEDIA_ITEM_INDEX)
        }

        _state.value = current.copy(
            currentTrack = promotedTrack,
            queueIndex = nextIdx,
            isPlaying = true,
            positionMs = appliedClipStart,
            durationMs = promotedTrack.durationMs.coerceAtLeast(0L)
        )
        val ctx = appContext
        syncUpcomingQueueItem(exo)
        persistCurrentState()
        if (ctx != null && !promotedTrack.isEphemeralStream) {
            MusicLibraryStore.markPlayed(ctx, promotedTrack.id)
        }
        MusicTrackMemoryPool.schedulePreload(ctx, queue, nextIdx, promotedTrack.id)
    }

    private fun ensureSharedAudioSessionId(ctx: Context): Int {
        if (sharedAudioSessionId != C.AUDIO_SESSION_ID_UNSET && sharedAudioSessionId > 0) {
            return sharedAudioSessionId
        }
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val generated = runCatching {
            audioManager?.generateAudioSessionId() ?: C.AUDIO_SESSION_ID_UNSET
        }.getOrDefault(C.AUDIO_SESSION_ID_UNSET)
        if (generated != AudioManager.ERROR && generated > 0) {
            sharedAudioSessionId = generated
        }
        return sharedAudioSessionId
    }

    private fun resolveAudioSessionId(exo: ExoPlayer): Int {
        val sid = runCatching { exo.audioSessionId }.getOrDefault(C.AUDIO_SESSION_ID_UNSET)
        if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
            return sid
        }
        return sharedAudioSessionId
    }

    private fun createConfiguredExoPlayer(ctx: Context): ExoPlayer {
        val sharedSid = ensureSharedAudioSessionId(ctx)
        val media3AudioAttrs = androidx.media3.common.AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                LOCAL_MIN_BUFFER_MS,
                LOCAL_MAX_BUFFER_MS,
                LOCAL_BUFFER_FOR_PLAYBACK_MS,
                LOCAL_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        return ExoPlayer.Builder(ctx)
            .setLooper(Looper.getMainLooper())
            .setLoadControl(loadControl)
            .setAudioAttributes(media3AudioAttrs, false)
            .build()
            .apply {
                if (sharedSid != C.AUDIO_SESSION_ID_UNSET && sharedSid > 0) {
                    runCatching { setAudioSessionId(sharedSid) }
                }
                setSeekParameters(SeekParameters.EXACT)
            }
    }

    private fun ensureExoPlayer(): ExoPlayer? {
        exoPlayer?.let { return it }
        val ctx = appContext ?: return null
        val created = createConfiguredExoPlayer(ctx)
        created.addListener(playerListener)
        exoPlayer = created
        return created
    }

    /**
     * 次曲専用の待機 ExoPlayer に次の曲を裏で prepare()＆頭出し完了（一時停止状態）まで準備する。
     * 準備完了後はデコードも音声出力も止まるため、待機中のバッテリー消費はほぼゼロに抑えられる。
     */
    private fun preloadAdjacentArtwork(state: MusicPlaybackState) {
        val nextTrack = resolveNextPlayable(state)?.second
        val prevTrack = resolvePrevPlayable(state)?.second
        val targets = listOfNotNull(state.currentTrack, nextTrack, prevTrack)
        if (targets.isNotEmpty()) {
            MusicArtworkPreloadCache.preloadTracks(targets)
        }
    }

    private fun prepareStandbyNextPlayer() {
        val ctx = appContext ?: return
        val currentState = _state.value
        preloadAdjacentArtwork(currentState)
        val (_, nextTrack) = resolveNextPlayable(currentState) ?: run {
            clearStandbyMedia()
            return
        }
        val file = File(nextTrack.localPath)
        if (!file.isFile) {
            clearStandbyMedia()
            return
        }
        val knownSilence = lookupKnownSilenceMs(nextTrack, file)
        val hydrated = if (knownSilence >= 0L && nextTrack.leadingSilenceMs != knownSilence) {
            nextTrack.copy(leadingSilenceMs = knownSilence)
        } else {
            nextTrack
        }
        val clipStartMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = hydrated,
            durationMs = hydrated.durationMs,
            mode = TrackStartMode.NORMAL
        )
        val fileLen = file.length()
        val fileMod = file.lastModified()
        val existingStandby = standbyExoPlayer
        if (existingStandby != null &&
            standbyTrackId == nextTrack.id &&
            standbyClipStartMs == clipStartMs &&
            standbyFileLength == fileLen &&
            standbyFileModified == fileMod &&
            existingStandby.playbackState != Player.STATE_IDLE &&
            existingStandby.playbackState != Player.STATE_ENDED
        ) {
            return
        }

        val standby = existingStandby ?: createConfiguredExoPlayer(ctx).also {
            standbyExoPlayer = it
        }
        val source = MusicExoSourceBuilder.buildNextQueueSource(ctx, nextTrack, file, knownSilence)
        standbyTrackId = nextTrack.id
        standbyClipStartMs = clipStartMs
        standbyFileLength = fileLen
        standbyFileModified = fileMod
        runCatching {
            standby.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
            standby.playWhenReady = false
            standby.repeatMode = Player.REPEAT_MODE_OFF
            standby.setMediaSource(source, 0L)
            standby.prepare()
        }.onFailure {
            clearStandbyMedia()
        }
    }

    private fun clearStandbyMedia() {
        standbyTrackId = null
        standbyClipStartMs = 0L
        standbyFileLength = -1L
        standbyFileModified = -1L
        standbyExoPlayer?.let { standby ->
            runCatching {
                standby.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                standby.playWhenReady = false
                standby.stop()
                standby.clearMediaItems()
            }
        }
        clearPrevStandbyMedia()
    }

    private fun resolvePrevPlayable(state: MusicPlaybackState): Pair<Int, MusicTrack>? {
        val queue = state.queue
        if (queue.size <= 1 || state.queueIndex !in queue.indices) {
            return null
        }
        for (i in playHistory.lastIndex downTo 0) {
            val histIdx = playHistory[i]
            if (histIdx in queue.indices && histIdx != state.queueIndex) {
                val cand = queue[histIdx]
                if (File(cand.localPath).isFile) {
                    return histIdx to cand
                }
            }
        }
        val prevIdx = if (state.queueIndex > 0) {
            state.queueIndex - 1
        } else if (state.repeatMode == RepeatMode.ALL || state.playbackMode == PlaybackMode.REPEAT_ONE) {
            queue.lastIndex
        } else {
            return null
        }
        if (prevIdx == state.queueIndex) {
            return null
        }
        val cand = queue[prevIdx]
        return if (File(cand.localPath).isFile) prevIdx to cand else null
    }

    /**
     * 前曲専用の待機 ExoPlayer（3 台目）に前の曲を裏で prepare()＆頭出し完了（一時停止状態）まで準備する。
     */
    private fun preparePrevStandbyPlayer() {
        val ctx = appContext ?: return
        val currentState = _state.value
        val (_, prevTrack) = resolvePrevPlayable(currentState) ?: run {
            clearPrevStandbyMedia()
            return
        }
        val file = File(prevTrack.localPath)
        if (!file.isFile) {
            clearPrevStandbyMedia()
            return
        }
        val knownSilence = lookupKnownSilenceMs(prevTrack, file)
        val hydrated = if (knownSilence >= 0L && prevTrack.leadingSilenceMs != knownSilence) {
            prevTrack.copy(leadingSilenceMs = knownSilence)
        } else {
            prevTrack
        }
        val clipStartMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = hydrated,
            durationMs = hydrated.durationMs,
            mode = TrackStartMode.NORMAL
        )
        val fileLen = file.length()
        val fileMod = file.lastModified()
        val existingPrev = prevStandbyExoPlayer
        if (existingPrev != null &&
            prevStandbyTrackId == prevTrack.id &&
            prevStandbyClipStartMs == clipStartMs &&
            prevStandbyFileLength == fileLen &&
            prevStandbyFileModified == fileMod &&
            existingPrev.playbackState != Player.STATE_IDLE &&
            existingPrev.playbackState != Player.STATE_ENDED
        ) {
            return
        }

        val prevStandby = existingPrev ?: createConfiguredExoPlayer(ctx).also {
            prevStandbyExoPlayer = it
        }
        val source = MusicExoSourceBuilder.buildNextQueueSource(ctx, prevTrack, file, knownSilence)
        prevStandbyTrackId = prevTrack.id
        prevStandbyClipStartMs = clipStartMs
        prevStandbyFileLength = fileLen
        prevStandbyFileModified = fileMod
        runCatching {
            prevStandby.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
            prevStandby.playWhenReady = false
            prevStandby.repeatMode = Player.REPEAT_MODE_OFF
            prevStandby.setMediaSource(source, 0L)
            prevStandby.prepare()
        }.onFailure {
            clearPrevStandbyMedia()
        }
    }

    private fun clearPrevStandbyMedia() {
        prevStandbyTrackId = null
        prevStandbyClipStartMs = 0L
        prevStandbyFileLength = -1L
        prevStandbyFileModified = -1L
        prevStandbyExoPlayer?.let { prev ->
            runCatching {
                prev.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                prev.playWhenReady = false
                prev.stop()
                prev.clearMediaItems()
            }
        }
    }

    private fun releaseStandbyPlayer() {
        standbyTrackId = null
        standbyClipStartMs = 0L
        standbyFileLength = -1L
        standbyFileModified = -1L
        val standby = standbyExoPlayer
        standbyExoPlayer = null
        if (standby != null) {
            runCatching {
                standby.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                standby.playWhenReady = false
                standby.stop()
                standby.release()
            }
        }
        prevStandbyTrackId = null
        prevStandbyClipStartMs = 0L
        prevStandbyFileLength = -1L
        prevStandbyFileModified = -1L
        val prevStandby = prevStandbyExoPlayer
        prevStandbyExoPlayer = null
        if (prevStandby != null) {
            runCatching {
                prevStandby.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                prevStandby.playWhenReady = false
                prevStandby.stop()
                prevStandby.release()
            }
        }
    }

    /** 直前まで再生していた曲の RAM スロットが保持ウィンドウ内（距離1）なら待機へ戻す */
    private fun parkOrStopActive(keepIds: Set<String>) {
        cancelLoopEndMsg()
        fadeJob?.cancel()
        fadeJob = null
        unregisterBecomingNoisyReceiver()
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
        if (trigger == AdvanceTrigger.USER_SKIP && trySwapToStandbyNext(nextIndex)) {
            return
        }
        if (trigger == AdvanceTrigger.USER_SKIP && tryFastSkipToQueuedNext(nextIndex)) {
            return
        }
        startTrackAt(nextIndex, HistoryMode.RECORD)
    }

    /**
     * 待機プレーヤー昇格直後に、再 prepare() なしで再生モード（特に REPEAT_ONE）に合う
     * クリップ状態と後続ループ用ソースを無停止で連結する。
     */
    private fun applyPostSwapClipAndLoop(
        exo: ExoPlayer,
        ctx: Context,
        file: File,
        slot: PreparedTrackSlot,
        promotedTrack: MusicTrack,
        playbackMode: PlaybackMode,
        appliedClipStart: Long
    ): Long {
        if (playbackMode != PlaybackMode.REPEAT_ONE) {
            exo.repeatMode = Player.REPEAT_MODE_OFF
            activeClipSpec = if (appliedClipStart > 0L) {
                PlaybackClipSpec(
                    kind = PlaybackClipKind.LEADING_SILENCE_REPEAT,
                    clipStartMs = appliedClipStart,
                    clipEndMs = null,
                    initialSeekUiMs = appliedClipStart,
                    loopBehavior = PlayerLoopBehavior.NONE
                )
            } else {
                PlaybackClipSpec(
                    kind = PlaybackClipKind.FULL,
                    clipStartMs = 0L,
                    clipEndMs = null,
                    initialSeekUiMs = 0L,
                    loopBehavior = PlayerLoopBehavior.NONE
                )
            }
            activeClipPhase = ClipPassPhase.MAIN
            return appliedClipStart
        }

        val fullDur = promotedTrack.durationMs.coerceAtLeast(0L)
        val repeatSpec = MusicPlaybackClipPolicy.resolveSpec(promotedTrack, PlaybackMode.REPEAT_ONE, fullDur)
        when (repeatSpec.kind) {
            PlaybackClipKind.FULL -> {
                exo.addMediaSource(
                    buildTaggedSource(ctx, file, slot.audioBytes, repeatSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, promotedTrack)
                )
                exo.repeatMode = Player.REPEAT_MODE_ALL
                activeClipSpec = repeatSpec
                activeClipPhase = ClipPassPhase.MAIN
                return appliedClipStart
            }
            PlaybackClipKind.LEADING_SILENCE_REPEAT -> {
                exo.addMediaSource(
                    buildTaggedSource(ctx, file, slot.audioBytes, repeatSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, promotedTrack)
                )
                exo.repeatMode = Player.REPEAT_MODE_ALL
                activeClipSpec = repeatSpec
                activeClipPhase = ClipPassPhase.MAIN
                return appliedClipStart
            }
            PlaybackClipKind.CUSTOM_AB_LOOP -> {
                if (appliedClipStart > repeatSpec.clipStartMs) {
                    reconfigureActiveSource(
                        exo = exo,
                        slot = slot,
                        newSpec = repeatSpec,
                        targetUiMs = repeatSpec.introStartMs,
                        shouldPlay = true,
                        volumeMode = ConfigureVolumeMode.KEEP_CURRENT
                    )
                    return repeatSpec.introStartMs
                }
                exo.addMediaSource(
                    buildTaggedSource(ctx, file, slot.audioBytes, repeatSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_A, promotedTrack)
                )
                exo.addMediaSource(
                    buildTaggedSource(ctx, file, slot.audioBytes, repeatSpec, ClipPassPhase.MAIN, MEDIA_ID_LOOP_B, promotedTrack)
                )
                exo.repeatMode = Player.REPEAT_MODE_ALL
                activeClipSpec = repeatSpec.copy(introStartMs = appliedClipStart)
                activeClipPhase = ClipPassPhase.INTRO_PASS
                val endMs = repeatSpec.clipEndMs
                if (endMs != null && appliedClipStart < endMs) {
                    scheduleLoopEndMsg(exo, (endMs - appliedClipStart).coerceAtLeast(1L))
                }
                return appliedClipStart
            }
        }
    }

    /**
     * 案 B: 次曲専用の待機 ExoPlayer が STATE_READY で頭出し完了している場合、
     * 旧主役を即停止し、待機プレーヤーを新主役へ昇格して playWhenReady=true を叩くだけで即時発音する。
     */
    private fun trySwapToStandbyNext(nextIndex: Int): Boolean {
        val standby = standbyExoPlayer ?: return false
        val oldExo = exoPlayer ?: return false
        val ctx = appContext ?: return false
        val currentState = _state.value
        val queue = currentState.queue
        if (standby.playbackState != Player.STATE_READY) {
            return false
        }
        val targetTrack = queue.getOrNull(nextIndex) ?: return false
        if (standbyTrackId != targetTrack.id) {
            return false
        }
        val file = File(targetTrack.localPath)
        if (!file.isFile ||
            file.length() != standbyFileLength ||
            file.lastModified() != standbyFileModified
        ) {
            return false
        }
        val knownSilence = lookupKnownSilenceMs(targetTrack, file)
        val effectiveSilence = if (knownSilence >= 0L) knownSilence else targetTrack.leadingSilenceMs
        val promotedTrack = if (effectiveSilence >= 0L && targetTrack.leadingSilenceMs != effectiveSilence) {
            targetTrack.copy(leadingSilenceMs = effectiveSilence)
        } else {
            targetTrack
        }
        val expectedClipStart = MusicLeadingSilencePolicy.resolveStartMs(
            track = promotedTrack,
            durationMs = promotedTrack.durationMs,
            mode = TrackStartMode.NORMAL
        )
        if (expectedClipStart != standbyClipStartMs) {
            return false
        }

        cancelPendingPrepare()
        cancelLoopEndMsg()
        fadeJob?.cancel()
        fadeJob = null
        if (!requestAudioFocus()) {
            return true
        }

        if (currentState.queueIndex in queue.indices && currentState.queueIndex != nextIndex) {
            playHistory.addLast(currentState.queueIndex)
            if (playHistory.size > MAX_HISTORY_SIZE) {
                playHistory.removeFirst()
            }
        }

        val appliedClipStart = standbyClipStartMs.coerceAtLeast(0L)
        standbyTrackId = null
        standbyClipStartMs = 0L
        standbyFileLength = -1L
        standbyFileModified = -1L
        queuedNextTrackId = null
        queuedNextClipStartMs = 0L

        // 1. 旧主役のリスナーを先に外して無音一時停止（stop() は MediaSession 切替後に行い STATE_IDLE 露出を防ぐ）
        runCatching {
            oldExo.removeListener(playerListener)
            oldExo.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
            oldExo.playWhenReady = false
        }

        // 2. 3 台ローテーション: 次曲待機 → 新主役 / 旧主役 → 前曲待機枠 / 旧前曲待機 → 次曲待機枠
        val recycledForNext = prevStandbyExoPlayer
        if (recycledForNext != null) {
            runCatching {
                recycledForNext.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                recycledForNext.playWhenReady = false
                recycledForNext.stop()
                recycledForNext.clearMediaItems()
            }
        }
        prevStandbyTrackId = null
        prevStandbyClipStartMs = 0L
        prevStandbyFileLength = -1L
        prevStandbyFileModified = -1L

        exoPlayer = standby
        prevStandbyExoPlayer = oldExo
        standbyExoPlayer = recycledForNext
        standby.addListener(playerListener)
        val initVol = MusicPlaybackFadePolicy.initialVolume(
            MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.FRESH_TRACK)
        )
        currentVolume = initVol
        standby.volume = initVol
        standby.playWhenReady = true

        // 3. MediaSession の接続先を新主役へ先に差し替えてから旧主役を stop/clear する
        MusicPlaybackService.onActivePlayerSwapped(standby)
        runCatching {
            oldExo.stop()
            oldExo.clearMediaItems()
        }
        registerBecomingNoisyReceiver()
        MusicPlaybackService.ensureStarted(ctx)
        val sid = resolveAudioSessionId(standby)
        if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
            MusicAudioVisualizer.start(ctx, sid)
        }

        val windowPlan = MusicPreloadWindowPolicy.buildWindowPlan(queue, nextIndex)
        activeSlot?.let { prev -> MusicTrackMemoryPool.parkActive(prev, windowPlan.keepTrackIds) }
        MusicTrackMemoryPool.evictOutside(windowPlan.keepTrackIds)

        val newSlot = PreparedTrackSlot(
            trackId = promotedTrack.id,
            localPath = file.absolutePath,
            fileLength = file.length(),
            fileLastModified = file.lastModified(),
            audioBytes = null,
            durationMs = promotedTrack.durationMs.coerceAtLeast(0L),
            leadingSilenceMs = effectiveSilence
        )
        activeSlot = newSlot
        activeFullDurationMs = promotedTrack.durationMs.coerceAtLeast(0L)
        MusicTrackMemoryPool.registerActive(newSlot)
        val initialUiPos = applyPostSwapClipAndLoop(
            exo = standby,
            ctx = ctx,
            file = file,
            slot = newSlot,
            promotedTrack = promotedTrack,
            playbackMode = currentState.playbackMode,
            appliedClipStart = appliedClipStart
        )

        _state.value = currentState.copy(
            currentTrack = promotedTrack,
            queueIndex = nextIndex,
            isPlaying = true,
            positionMs = initialUiPos,
            durationMs = promotedTrack.durationMs.coerceAtLeast(0L)
        )
        startTicker()
        // 新主役に次々曲を連結（REPEAT_ONE 時はループ維持）し、待機2台を裏で補充する
        if (currentState.playbackMode == PlaybackMode.REPEAT_ONE) {
            prepareStandbyNextPlayer()
            preparePrevStandbyPlayer()
        } else {
            syncUpcomingQueueItem(standby)
        }
        persistCurrentState()
        if (!promotedTrack.isEphemeralStream) {
            MusicLibraryStore.markPlayed(ctx, promotedTrack.id)
        }
        MusicTrackMemoryPool.schedulePreload(ctx, queue, nextIndex, promotedTrack.id)
        return true
    }

    /**
     * 案 B（3 台体制）: 前曲専用の待機 ExoPlayer が STATE_READY で頭出し完了している場合、
     * 旧主役を即停止し、前曲待機プレーヤーを新主役へ昇格して即時発音する。
     */
    private fun trySwapToPrevStandby(prevIndex: Int): Boolean {
        val prevStandby = prevStandbyExoPlayer ?: return false
        val oldExo = exoPlayer ?: return false
        val ctx = appContext ?: return false
        val currentState = _state.value
        val queue = currentState.queue
        if (prevStandby.playbackState != Player.STATE_READY) {
            return false
        }
        val targetTrack = queue.getOrNull(prevIndex) ?: return false
        if (prevStandbyTrackId != targetTrack.id) {
            return false
        }
        val file = File(targetTrack.localPath)
        if (!file.isFile ||
            file.length() != prevStandbyFileLength ||
            file.lastModified() != prevStandbyFileModified
        ) {
            return false
        }
        val knownSilence = lookupKnownSilenceMs(targetTrack, file)
        val effectiveSilence = if (knownSilence >= 0L) knownSilence else targetTrack.leadingSilenceMs
        val promotedTrack = if (effectiveSilence >= 0L && targetTrack.leadingSilenceMs != effectiveSilence) {
            targetTrack.copy(leadingSilenceMs = effectiveSilence)
        } else {
            targetTrack
        }
        val expectedClipStart = MusicLeadingSilencePolicy.resolveStartMs(
            track = promotedTrack,
            durationMs = promotedTrack.durationMs,
            mode = TrackStartMode.NORMAL
        )
        if (expectedClipStart != prevStandbyClipStartMs) {
            return false
        }

        cancelPendingPrepare()
        cancelLoopEndMsg()
        fadeJob?.cancel()
        fadeJob = null
        if (!requestAudioFocus()) {
            return true
        }

        val appliedClipStart = prevStandbyClipStartMs.coerceAtLeast(0L)
        prevStandbyTrackId = null
        prevStandbyClipStartMs = 0L
        prevStandbyFileLength = -1L
        prevStandbyFileModified = -1L
        standbyTrackId = null
        standbyClipStartMs = 0L
        standbyFileLength = -1L
        standbyFileModified = -1L
        queuedNextTrackId = null
        queuedNextClipStartMs = 0L

        // 1. 旧主役のリスナーを先に外して無音一時停止（stop() は MediaSession 切替後に実行）
        runCatching {
            oldExo.removeListener(playerListener)
            oldExo.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
            oldExo.playWhenReady = false
        }
        val recycledForPrev = standbyExoPlayer
        if (recycledForPrev != null) {
            runCatching {
                recycledForPrev.volume = MusicPlaybackFadePolicy.SILENT_VOLUME
                recycledForPrev.playWhenReady = false
                recycledForPrev.stop()
                recycledForPrev.clearMediaItems()
            }
        }

        // 2. 3 台ローテーション: 前曲待機 → 新主役 / 旧主役 → 次曲待機枠 / 旧次曲待機 → 前曲待機枠
        exoPlayer = prevStandby
        standbyExoPlayer = oldExo
        prevStandbyExoPlayer = recycledForPrev
        prevStandby.addListener(playerListener)
        val initVol = MusicPlaybackFadePolicy.initialVolume(
            MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.FRESH_TRACK)
        )
        currentVolume = initVol
        prevStandby.volume = initVol
        prevStandby.playWhenReady = true

        // 3. MediaSession の接続先を新主役へ先に差し替えてから旧主役を stop/clear する
        MusicPlaybackService.onActivePlayerSwapped(prevStandby)
        runCatching {
            oldExo.stop()
            oldExo.clearMediaItems()
        }
        registerBecomingNoisyReceiver()
        MusicPlaybackService.ensureStarted(ctx)
        val sid = resolveAudioSessionId(prevStandby)
        if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
            MusicAudioVisualizer.start(ctx, sid)
        }

        val windowPlan = MusicPreloadWindowPolicy.buildWindowPlan(queue, prevIndex)
        activeSlot?.let { prev -> MusicTrackMemoryPool.parkActive(prev, windowPlan.keepTrackIds) }
        MusicTrackMemoryPool.evictOutside(windowPlan.keepTrackIds)

        val newSlot = PreparedTrackSlot(
            trackId = promotedTrack.id,
            localPath = file.absolutePath,
            fileLength = file.length(),
            fileLastModified = file.lastModified(),
            audioBytes = null,
            durationMs = promotedTrack.durationMs.coerceAtLeast(0L),
            leadingSilenceMs = effectiveSilence
        )
        activeSlot = newSlot
        activeFullDurationMs = promotedTrack.durationMs.coerceAtLeast(0L)
        MusicTrackMemoryPool.registerActive(newSlot)
        val initialUiPos = applyPostSwapClipAndLoop(
            exo = prevStandby,
            ctx = ctx,
            file = file,
            slot = newSlot,
            promotedTrack = promotedTrack,
            playbackMode = currentState.playbackMode,
            appliedClipStart = appliedClipStart
        )

        _state.value = currentState.copy(
            currentTrack = promotedTrack,
            queueIndex = prevIndex,
            isPlaying = true,
            positionMs = initialUiPos,
            durationMs = promotedTrack.durationMs.coerceAtLeast(0L)
        )
        startTicker()
        if (currentState.playbackMode == PlaybackMode.REPEAT_ONE) {
            prepareStandbyNextPlayer()
            preparePrevStandbyPlayer()
        } else {
            syncUpcomingQueueItem(prevStandby)
        }
        persistCurrentState()
        if (!promotedTrack.isEphemeralStream) {
            MusicLibraryStore.markPlayed(ctx, promotedTrack.id)
        }
        MusicTrackMemoryPool.schedulePreload(ctx, queue, prevIndex, promotedTrack.id)
        return true
    }

    /**
     * 通常再生時に ExoPlayer の index 1 へ予約済みの次曲がある場合は、
     * exo.stop() / setMediaSources() / prepare() をやり直さず直接シークして即時発音する。
     */
    private fun tryFastSkipToQueuedNext(nextIndex: Int): Boolean {
        val exo = exoPlayer ?: return false
        val ctx = appContext ?: return false
        val currentState = _state.value
        if (currentState.playbackMode == PlaybackMode.REPEAT_ONE ||
            activeClipSpec.loopBehavior != PlayerLoopBehavior.NONE
        ) {
            return false
        }
        if (exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_ENDED) {
            return false
        }
        if (exo.mediaItemCount < 2 || exo.currentMediaItemIndex != INITIAL_MEDIA_ITEM_INDEX) {
            return false
        }
        val targetTrack = currentState.queue.getOrNull(nextIndex) ?: return false
        val nextMediaItem = exo.getMediaItemAt(1)
        val queuedId = MusicExoSourceBuilder.parseNextTrackId(nextMediaItem.mediaId) ?: return false
        if (queuedId != targetTrack.id || queuedNextTrackId != targetTrack.id) {
            return false
        }
        val file = File(targetTrack.localPath)
        if (!file.isFile) {
            return false
        }
        val knownSilence = lookupKnownSilenceMs(targetTrack, file)
        val hydrated = if (knownSilence >= 0L && targetTrack.leadingSilenceMs != knownSilence) {
            targetTrack.copy(leadingSilenceMs = knownSilence)
        } else {
            targetTrack
        }
        val expectedClipStart = MusicLeadingSilencePolicy.resolveStartMs(
            track = hydrated,
            durationMs = hydrated.durationMs,
            mode = TrackStartMode.NORMAL
        )
        if (expectedClipStart != queuedNextClipStartMs) {
            return false
        }

        cancelPendingPrepare()
        cancelLoopEndMsg()
        fadeJob?.cancel()
        fadeJob = null
        if (!requestAudioFocus()) {
            return true
        }

        val initVol = MusicPlaybackFadePolicy.initialVolume(
            MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.FRESH_TRACK)
        )
        currentVolume = initVol
        applyExoVolume(initVol)

        exo.seekTo(1, 0L)
        exo.playWhenReady = true

        if (activeSlot?.trackId != targetTrack.id) {
            handleGaplessNextTrack(exo, targetTrack.id)
        }

        registerBecomingNoisyReceiver()
        MusicPlaybackService.ensureStarted(ctx)
        val sid = resolveAudioSessionId(exo)
        if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
            MusicAudioVisualizer.start(ctx, sid)
        }
        startTicker()
        return true
    }

    fun refreshVisualizer(context: Context) {
        runOnMain {
            val exo = exoPlayer ?: return@runOnMain
            if (isExoPlayingSafe()) {
                val sid = resolveAudioSessionId(exo)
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
    private fun scheduleIdleStandbyRelease() {
        mainHandler.removeCallbacks(idleStandbyReleaseRunnable)
        if (standbyExoPlayer != null || prevStandbyExoPlayer != null) {
            mainHandler.postDelayed(idleStandbyReleaseRunnable, STANDBY_IDLE_RELEASE_MS)
        }
    }

    private fun cancelIdleStandbyRelease() {
        mainHandler.removeCallbacks(idleStandbyReleaseRunnable)
    }

    private fun pauseInternal(pauseMode: PauseMode, focusRelease: FocusReleaseMode) {
        cancelPendingPrepare()
        stopTicker()
        scheduleIdleStandbyRelease()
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
        cancelIdleStandbyRelease()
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
        appContext?.let { MusicPlaybackService.ensureStarted(it) }
        _state.value = _state.value.copy(isPlaying = true)
        startTicker()
        val sid = resolveAudioSessionId(exo)
        if (sid != C.AUDIO_SESSION_ID_UNSET && sid > 0) {
            appContext?.let { ctx -> MusicAudioVisualizer.start(ctx, sid) }
        }
        if (volumeMode == StartVolumeMode.FADE_IN) {
            startFadeIn(exo)
        }
        if (standbyExoPlayer == null && prevStandbyExoPlayer == null) {
            prepareStandbyNextPlayer()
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
        queuedNextTrackId = null
        queuedNextClipStartMs = 0L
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
        releaseStandbyPlayer()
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
        focusHelper.registerNoisy(appContext)
    }

    private fun unregisterBecomingNoisyReceiver() {
        focusHelper.unregisterNoisy(appContext)
    }

    private fun requestAudioFocus(): Boolean {
        return when (focusHelper.requestFocus(appContext)) {
            AudioFocusResult.GRANTED -> {
                resumeOnFocusGain = false
                true
            }
            AudioFocusResult.DELAYED -> {
                resumeOnFocusGain = true
                false
            }
            AudioFocusResult.DENIED -> false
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
        focusHelper.abandonFocus(appContext)
    }
}
