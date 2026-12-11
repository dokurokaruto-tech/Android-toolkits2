package com.example.kennys_dokidoki_wallpaper

/**
 * Media3 (ExoPlayer) のクリッピング設定・リピート設定・UIシークバー位置変換を担う純粋ポリシー層。
 *
 *   [MusicTrack + PlaybackMode]
 *              │
 *              v
 *      PlaybackClipSpec (FULL / LEADING_SILENCE_REPEAT / CUSTOM_AB_LOOP)
 *              │
 *              ├── toUiPositionMs(playerPosMs)   ──▶ UI シークバー表示位置 (0..durationMs)
 *              ├── toPlayerSeekMs(targetUiMs)    ──▶ ExoPlayer 内部相対シーク位置
 *              └── resolveResumeUiMs(old, new)   ──▶ 0.01s 編集中・モード切替時の継続位置
 */
internal enum class PlaybackClipKind {
    FULL,
    LEADING_SILENCE_REPEAT,
    CUSTOM_AB_LOOP
}

internal enum class PlayerLoopBehavior {
    NONE,
    REPEAT_ONE
}

internal enum class ClipPassPhase {
    MAIN,
    INTRO_PASS,
    UNCLIPPED_PASS
}

internal enum class ModeTransitionAction {
    NO_OP,
    UPDATE_REPEAT_AND_QUEUE_IN_PLACE,
    REBUILD_SOURCE
}

internal data class PlaybackClipSpec(
    val kind: PlaybackClipKind,
    val clipStartMs: Long,
    val clipEndMs: Long?,
    val initialSeekUiMs: Long,
    val loopBehavior: PlayerLoopBehavior,
    val introStartMs: Long = clipStartMs
) {
    val isClipped: Boolean
        get() = kind != PlaybackClipKind.FULL

    val hasIntroPass: Boolean
        get() = kind == PlaybackClipKind.CUSTOM_AB_LOOP && introStartMs < clipStartMs

    val introStartUs: Long
        get() = introStartMs.coerceAtLeast(0L) * US_PER_MS

    val clipStartUs: Long
        get() = clipStartMs.coerceAtLeast(0L) * US_PER_MS

    val clipEndUs: Long?
        get() = clipEndMs?.let { it.coerceAtLeast(clipStartMs) * US_PER_MS }

    fun activeStartMs(phase: ClipPassPhase): Long {
        return when (phase) {
            ClipPassPhase.UNCLIPPED_PASS -> 0L
            ClipPassPhase.INTRO_PASS -> if (hasIntroPass) introStartMs else clipStartMs
            ClipPassPhase.MAIN -> clipStartMs
        }
    }

    companion object {
        private const val US_PER_MS = 1_000L
    }
}

internal object MusicPlaybackClipPolicy {

    const val MIN_LOOP_SPAN_MS = 200L
    const val LOOP_END_SEEK_MARGIN_MS = 20L
    private const val LOOP_AUDITION_LEAD_MS = 2_500L

    /** 楽曲と再生モードから ExoPlayer の ClippingMediaSource / repeatMode 仕様を決定する */
    fun resolveSpec(
        track: MusicTrack,
        playbackMode: PlaybackMode,
        fullDurationMs: Long
    ): PlaybackClipSpec {
        val safeDur = fullDurationMs.coerceAtLeast(track.durationMs).coerceAtLeast(0L)
        val silenceStartMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = track,
            durationMs = safeDur,
            mode = TrackStartMode.NORMAL
        )
        if (playbackMode == PlaybackMode.REPEAT_ONE && track.hasValidCustomLoop()) {
            val startMs = track.loopStartMs.coerceAtLeast(0L)
            val rawEndMs = track.loopEndMs
            val clampedEndMs = if (safeDur > 0L) {
                rawEndMs.coerceAtMost(safeDur)
            } else {
                rawEndMs
            }
            if (clampedEndMs > startMs + MIN_LOOP_SPAN_MS) {
                // 1周目は曲の先頭（冒頭無音スキップ位置、ただし loopStartMs を超えない）から再生し、2周目以降に [loopStartMs, loopEndMs] をループする
                val introStartMs = silenceStartMs.coerceIn(0L, startMs)
                return PlaybackClipSpec(
                    kind = PlaybackClipKind.CUSTOM_AB_LOOP,
                    clipStartMs = startMs,
                    clipEndMs = clampedEndMs,
                    initialSeekUiMs = introStartMs,
                    loopBehavior = PlayerLoopBehavior.REPEAT_ONE,
                    introStartMs = introStartMs
                )
            }
        }

        if (playbackMode == PlaybackMode.REPEAT_ONE) {
            if (silenceStartMs > 0L) {
                return PlaybackClipSpec(
                    kind = PlaybackClipKind.LEADING_SILENCE_REPEAT,
                    clipStartMs = silenceStartMs,
                    clipEndMs = null,
                    initialSeekUiMs = silenceStartMs,
                    loopBehavior = PlayerLoopBehavior.REPEAT_ONE
                )
            }
            return PlaybackClipSpec(
                kind = PlaybackClipKind.FULL,
                clipStartMs = 0L,
                clipEndMs = null,
                initialSeekUiMs = 0L,
                loopBehavior = PlayerLoopBehavior.REPEAT_ONE
            )
        }

        return PlaybackClipSpec(
            kind = PlaybackClipKind.FULL,
            clipStartMs = 0L,
            clipEndMs = null,
            initialSeekUiMs = silenceStartMs,
            loopBehavior = PlayerLoopBehavior.NONE
        )
    }

    /**
     * 再生モード切替時に、現在再生中の MediaSource を再 prepare() せず動的キュー操作だけで
     * 無停止反映できるか、ソース再構築が必要かを判定する。
     */
    fun resolveModeTransitionAction(
        currentSpec: PlaybackClipSpec,
        nextSpec: PlaybackClipSpec,
        currentUiPosMs: Long
    ): ModeTransitionAction {
        if (currentSpec == nextSpec) {
            return ModeTransitionAction.NO_OP
        }
        if (currentSpec.loopBehavior == PlayerLoopBehavior.NONE &&
            nextSpec.loopBehavior == PlayerLoopBehavior.NONE
        ) {
            return ModeTransitionAction.NO_OP
        }
        if (currentSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
            nextSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
            (currentSpec.clipStartMs != nextSpec.clipStartMs ||
                currentSpec.clipEndMs != nextSpec.clipEndMs)
        ) {
            return ModeTransitionAction.REBUILD_SOURCE
        }
        return ModeTransitionAction.UPDATE_REPEAT_AND_QUEUE_IN_PLACE
    }

    /**
     * ライブラリ同期（syncLibrary）時に、現在再生中の activeSpec に対して
     * MediaSource の再構築（reconfigureActiveSource）が必要かを判定する。
     *
     * 通常再生（loopBehavior == NONE）では、ギャップレス遷移や待機プレイヤー昇格で
     * 先頭無音のみクリップされた LEADING_SILENCE_REPEAT のまま再生中でも、
     * ループ構造が変わっていない限り再 prepare() せず無停止継続する。
     */
    fun shouldReconfigureOnLibrarySync(
        activeSpec: PlaybackClipSpec,
        newSpec: PlaybackClipSpec
    ): Boolean {
        if (activeSpec == newSpec) {
            return false
        }
        if (activeSpec.loopBehavior == PlayerLoopBehavior.NONE &&
            newSpec.loopBehavior == PlayerLoopBehavior.NONE
        ) {
            return false
        }
        return activeSpec.kind != newSpec.kind ||
            activeSpec.clipStartMs != newSpec.clipStartMs ||
            activeSpec.clipEndMs != newSpec.clipEndMs ||
            activeSpec.introStartMs != newSpec.introStartMs ||
            activeSpec.loopBehavior != newSpec.loopBehavior
    }

    /** 目標 UI 位置に対してイントロ付き1周目（INTRO_PASS）で開始すべきか判定する */
    fun resolvePhase(spec: PlaybackClipSpec, targetUiMs: Long): ClipPassPhase {
        if (spec.hasIntroPass && targetUiMs < spec.clipStartMs) {
            return ClipPassPhase.INTRO_PASS
        }
        return ClipPassPhase.MAIN
    }

    /** ExoPlayer の内部再生位置（クリップ相対 ms）を曲全体の UI 位置（0..fullDurationMs）へ変換する */
    fun toUiPositionMs(
        spec: PlaybackClipSpec,
        playerPositionMs: Long,
        fullDurationMs: Long,
        phase: ClipPassPhase = ClipPassPhase.MAIN
    ): Long {
        val baseStartMs = spec.activeStartMs(phase)
        val safePlayerPos = playerPositionMs.coerceAtLeast(0L)
        val rawUi = baseStartMs + safePlayerPos
        val upperBound = when {
            phase == ClipPassPhase.UNCLIPPED_PASS -> if (fullDurationMs > 0L) fullDurationMs else Long.MAX_VALUE
            spec.clipEndMs != null -> spec.clipEndMs
            fullDurationMs > 0L -> fullDurationMs
            else -> Long.MAX_VALUE
        }
        return rawUi.coerceIn(baseStartMs, upperBound.coerceAtLeast(baseStartMs))
    }

    /** UI シークバー上の目標位置（曲全体 ms）を ExoPlayer 内部のシーク位置（ms）へ変換する */
    fun toPlayerSeekMs(
        spec: PlaybackClipSpec,
        targetUiMs: Long,
        fullDurationMs: Long,
        phase: ClipPassPhase = ClipPassPhase.MAIN
    ): Long {
        val safeTarget = targetUiMs.coerceAtLeast(0L)
        if (!spec.isClipped || phase == ClipPassPhase.UNCLIPPED_PASS) {
            val upper = if (fullDurationMs > 0L) fullDurationMs else safeTarget
            return safeTarget.coerceIn(0L, upper)
        }
        val baseStartMs = spec.activeStartMs(phase)
        val maxUi = when {
            spec.clipEndMs != null -> (spec.clipEndMs - LOOP_END_SEEK_MARGIN_MS).coerceAtLeast(baseStartMs)
            fullDurationMs > baseStartMs -> fullDurationMs
            else -> Long.MAX_VALUE
        }
        val clampedUi = safeTarget.coerceIn(baseStartMs, maxUi)
        return (clampedUi - baseStartMs).coerceAtLeast(0L)
    }

    /** UI 位置を現在のクリップ仕様で正規化した表示位置へ丸める */
    fun clampUiSeekMs(
        spec: PlaybackClipSpec,
        targetUiMs: Long,
        fullDurationMs: Long,
        phase: ClipPassPhase = ClipPassPhase.MAIN
    ): Long {
        return spec.activeStartMs(phase) + toPlayerSeekMs(spec, targetUiMs, fullDurationMs, phase)
    }

    /**
     * ループ設定の 0.01s 変更やモード切替時に、新しいクリップ仕様で再生を再開すべき UI 位置を決定する。
     * 現在位置が新ループ範囲（イントロ含む）内ならそのまま継続し、終了点だけ微調整した場合は終了点手前から即試聴する。
     */
    fun resolveResumeUiMs(
        oldSpec: PlaybackClipSpec,
        newSpec: PlaybackClipSpec,
        currentUiPosMs: Long,
        fullDurationMs: Long
    ): Long {
        if (newSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP && newSpec.clipEndMs != null) {
            val intro = newSpec.introStartMs
            val start = newSpec.clipStartMs
            val end = newSpec.clipEndMs
            val endOnlyAdjusted = oldSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
                oldSpec.clipStartMs == start &&
                oldSpec.clipEndMs != end
            if (endOnlyAdjusted && currentUiPosMs >= end) {
                return (end - LOOP_AUDITION_LEAD_MS).coerceIn(start, (end - LOOP_END_SEEK_MARGIN_MS).coerceAtLeast(start))
            }
            if (currentUiPosMs in intro until end) {
                return currentUiPosMs
            }
            if (currentUiPosMs < intro) {
                return intro
            }
            return start
        }
        val maxUi = if (fullDurationMs > 0L) fullDurationMs else currentUiPosMs.coerceAtLeast(newSpec.clipStartMs)
        return currentUiPosMs.coerceIn(newSpec.clipStartMs, maxUi.coerceAtLeast(newSpec.clipStartMs))
    }
}
