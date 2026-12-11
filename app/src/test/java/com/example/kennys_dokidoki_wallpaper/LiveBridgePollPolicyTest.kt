package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveBridgePollPolicyTest {

    @Test
    fun armedScreenAgentAlwaysPollsFast() {
        assertEquals(
            LiveBridgePollPolicy.ARMED_INTERVAL_MS,
            LiveBridgePollPolicy.nextDelayMs(isScreenAgentArmed = true, consecutiveIdlePolls = 0)
        )
        assertEquals(
            LiveBridgePollPolicy.ARMED_INTERVAL_MS,
            LiveBridgePollPolicy.nextDelayMs(isScreenAgentArmed = true, consecutiveIdlePolls = 100)
        )
    }

    @Test
    fun backsOffProgressivelyWhenIdle() {
        assertEquals(
            LiveBridgePollPolicy.ACTIVE_BURST_INTERVAL_MS,
            LiveBridgePollPolicy.nextDelayMs(isScreenAgentArmed = false, consecutiveIdlePolls = 0)
        )
        assertEquals(
            LiveBridgePollPolicy.NORMAL_INTERVAL_MS,
            LiveBridgePollPolicy.nextDelayMs(isScreenAgentArmed = false, consecutiveIdlePolls = 1)
        )
        assertEquals(
            LiveBridgePollPolicy.NORMAL_INTERVAL_MS,
            LiveBridgePollPolicy.nextDelayMs(isScreenAgentArmed = false, consecutiveIdlePolls = 5)
        )
        assertEquals(
            LiveBridgePollPolicy.QUIET_INTERVAL_MS,
            LiveBridgePollPolicy.nextDelayMs(isScreenAgentArmed = false, consecutiveIdlePolls = 6)
        )
        assertEquals(
            LiveBridgePollPolicy.QUIET_INTERVAL_MS,
            LiveBridgePollPolicy.nextDelayMs(isScreenAgentArmed = false, consecutiveIdlePolls = 15)
        )
        assertEquals(
            LiveBridgePollPolicy.DEEP_IDLE_INTERVAL_MS,
            LiveBridgePollPolicy.nextDelayMs(isScreenAgentArmed = false, consecutiveIdlePolls = 16)
        )
    }

    @Test
    fun idleCountResetsOnProcessedCommandAndIncrementsOnIdle() {
        assertEquals(0, LiveBridgePollPolicy.nextIdleCount(currentIdlePolls = 12, processedCommand = true))
        assertEquals(1, LiveBridgePollPolicy.nextIdleCount(currentIdlePolls = 0, processedCommand = false))
        assertEquals(6, LiveBridgePollPolicy.nextIdleCount(currentIdlePolls = 5, processedCommand = false))
    }
}
