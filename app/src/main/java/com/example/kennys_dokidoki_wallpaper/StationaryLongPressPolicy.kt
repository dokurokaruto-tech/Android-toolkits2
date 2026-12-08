package com.example.kennys_dokidoki_wallpaper

internal enum class TouchDriftState {
    STATIONARY,
    MOVED
}

/**
 * 静止長押し判定の純粋ポリシー。
 * 指が許容半径を超えて動いた瞬間に長押しを無効化し、スクロールや並び替えを妨げない。
 */
internal object StationaryLongPressPolicy {

    const val HOLD_DURATION_MS = 480L
    const val MAX_MOVE_DP = 6f
    const val HAPTIC_DURATION_MS = 18L
    const val HAPTIC_AMPLITUDE = 48

    fun classifyDrift(
        downX: Float,
        downY: Float,
        currentX: Float,
        currentY: Float,
        maxMovePx: Float
    ): TouchDriftState {
        val clampedRadius = maxMovePx.coerceAtLeast(0f)
        val dx = currentX - downX
        val dy = currentY - downY
        val distSq = dx * dx + dy * dy
        if (distSq <= clampedRadius * clampedRadius) {
            return TouchDriftState.STATIONARY
        }
        return TouchDriftState.MOVED
    }

    fun canOpenTrackEditor(track: MusicTrack?): Boolean {
        if (track == null) {
            return false
        }
        if (track.isEphemeralStream) {
            return false
        }
        return track.id.isNotBlank()
    }
}
