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

internal data class PlaybackClipSpec(
    val kind: PlaybackClipKind,
    val clipStartMs: Long,
    val clipEndMs: Long?,
    val initialSeekUiMs: Long,
    val loopBehavior: PlayerLoopBehavior
) {
    val isClipped: Boolean
        get() = kind != PlaybackClipKind.FULL

    val clipStartUs: Long
        get() = clipStartMs.coerceAtLeast(0L) * US_PER_MS

    val clipEndUs: Long?
        get() = clipEndMs?.let { it.coerceAtLeast(clipStartMs) * US_PER_MS }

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
        if (playbackMode == PlaybackMode.REPEAT_ONE && track.hasValidCustomLoop()) {
            val startMs = track.loopStartMs.coerceAtLeast(0L)
            val rawEndMs = track.loopEndMs
            val clampedEndMs = if (safeDur > 0L) {
                rawEndMs.coerceAtMost(safeDur)
            } else {
                rawEndMs
            }
            if (clampedEndMs > startMs + MIN_LOOP_SPAN_MS) {
                return PlaybackClipSpec(
                    kind = PlaybackClipKind.CUSTOM_AB_LOOP,
                    clipStartMs = startMs,
                    clipEndMs = clampedEndMs,
                    initialSeekUiMs = startMs,
                    loopBehavior = PlayerLoopBehavior.REPEAT_ONE
                )
            }
        }

        val silenceStartMs = MusicLeadingSilencePolicy.resolveStartMs(
            track = track,
            durationMs = safeDur,
            mode = TrackStartMode.NORMAL
        )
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

    /** ExoPlayer の内部再生位置（クリップ相対 ms）を曲全体の UI 位置（0..fullDurationMs）へ変換する */
    fun toUiPositionMs(
        spec: PlaybackClipSpec,
        playerPositionMs: Long,
        fullDurationMs: Long
    ): Long {
        val safePlayerPos = playerPositionMs.coerceAtLeast(0L)
        val rawUi = spec.clipStartMs + safePlayerPos
        val upperBound = when {
            spec.clipEndMs != null -> spec.clipEndMs
            fullDurationMs > 0L -> fullDurationMs
            else -> Long.MAX_VALUE
        }
        return rawUi.coerceIn(spec.clipStartMs, upperBound.coerceAtLeast(spec.clipStartMs))
    }

    /** UI シークバー上の目標位置（曲全体 ms）を ExoPlayer 内部のシーク位置（ms）へ変換する */
    fun toPlayerSeekMs(
        spec: PlaybackClipSpec,
        targetUiMs: Long,
        fullDurationMs: Long
    ): Long {
        val safeTarget = targetUiMs.coerceAtLeast(0L)
        if (!spec.isClipped) {
            val upper = if (fullDurationMs > 0L) fullDurationMs else safeTarget
            return safeTarget.coerceIn(0L, upper)
        }
        val maxUi = when {
            spec.clipEndMs != null -> (spec.clipEndMs - LOOP_END_SEEK_MARGIN_MS).coerceAtLeast(spec.clipStartMs)
            fullDurationMs > spec.clipStartMs -> fullDurationMs
            else -> Long.MAX_VALUE
        }
        val clampedUi = safeTarget.coerceIn(spec.clipStartMs, maxUi)
        return (clampedUi - spec.clipStartMs).coerceAtLeast(0L)
    }

    /** UI 位置を現在のクリップ仕様で正規化した表示位置へ丸める */
    fun clampUiSeekMs(
        spec: PlaybackClipSpec,
        targetUiMs: Long,
        fullDurationMs: Long
    ): Long {
        return spec.clipStartMs + toPlayerSeekMs(spec, targetUiMs, fullDurationMs)
    }

    /**
     * ループ設定の 0.01s 変更やモード切替時に、新しいクリップ仕様で再生を再開すべき UI 位置を決定する。
     * 現在位置が新ループ範囲内ならそのまま継続し、終了点だけ微調整した場合は終了点手前から即試聴する。
     */
    fun resolveResumeUiMs(
        oldSpec: PlaybackClipSpec,
        newSpec: PlaybackClipSpec,
        currentUiPosMs: Long,
        fullDurationMs: Long
    ): Long {
        if (newSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP && newSpec.clipEndMs != null) {
            val start = newSpec.clipStartMs
            val end = newSpec.clipEndMs
            val endOnlyAdjusted = oldSpec.kind == PlaybackClipKind.CUSTOM_AB_LOOP &&
                oldSpec.clipStartMs == start &&
                oldSpec.clipEndMs != end
            if (endOnlyAdjusted && currentUiPosMs >= end) {
                return (end - LOOP_AUDITION_LEAD_MS).coerceIn(start, (end - LOOP_END_SEEK_MARGIN_MS).coerceAtLeast(start))
            }
            if (currentUiPosMs in start until end) {
                return currentUiPosMs
            }
            return start
        }
        val maxUi = if (fullDurationMs > 0L) fullDurationMs else currentUiPosMs.coerceAtLeast(newSpec.clipStartMs)
        return currentUiPosMs.coerceIn(newSpec.clipStartMs, maxUi.coerceAtLeast(newSpec.clipStartMs))
    }
}
