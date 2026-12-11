package com.example.kennys_dokidoki_wallpaper

/**
 * Adaptive polling interval policy for [TerminalBridgeService].
 * Keeps responsiveness high during active sessions and Screen Agent control,
 * while backing off during quiet idle periods to save battery and network traffic.
 */
object LiveBridgePollPolicy {
    const val ARMED_INTERVAL_MS = 1_500L
    const val ACTIVE_BURST_INTERVAL_MS = 5_000L
    const val NORMAL_INTERVAL_MS = 10_000L
    const val QUIET_INTERVAL_MS = 30_000L
    const val DEEP_IDLE_INTERVAL_MS = 60_000L

    /**
     * Returns the next delay before polling Drive inbox again.
     *
     * @param isScreenAgentArmed true when Screen Agent remote control is actively armed.
     * @param consecutiveIdlePolls number of consecutive polls with no new command processed.
     *   0 means a command was just processed (or an immediate poll was requested).
     */
    fun nextDelayMs(
        isScreenAgentArmed: Boolean,
        consecutiveIdlePolls: Int
    ): Long {
        if (isScreenAgentArmed) return ARMED_INTERVAL_MS
        val idle = consecutiveIdlePolls.coerceAtLeast(0)
        return when {
            idle == 0 -> ACTIVE_BURST_INTERVAL_MS
            idle <= 5 -> NORMAL_INTERVAL_MS
            idle <= 15 -> QUIET_INTERVAL_MS
            else -> DEEP_IDLE_INTERVAL_MS
        }
    }

    /**
     * Computes the updated consecutive-idle counter after a poll finishes.
     */
    fun nextIdleCount(currentIdlePolls: Int, processedCommand: Boolean): Int {
        return if (processedCommand) {
            0
        } else {
            (currentIdlePolls.coerceAtLeast(0) + 1).coerceAtMost(10_000)
        }
    }
}
