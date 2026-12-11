package com.example.kennys_dokidoki_wallpaper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicLockOverlayPolicyTest {

    @Test
    fun pinKeypadAndEnterButtonSuppressOverlayWhenVisible() {
        assertTrue(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/keyguard_pin_view",
                className = "com.android.keyguard.KeyguardPINView",
                isPassword = false,
                isVisibleToUser = true
            )
        )
        assertTrue(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/key0",
                className = "com.android.keyguard.NumPadKey",
                isPassword = false,
                isVisibleToUser = true
            )
        )
        assertTrue(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/key_enter",
                className = "android.widget.ImageButton",
                isPassword = false,
                isVisibleToUser = true
            )
        )
    }

    @Test
    fun samsungOneUiPinAndPasswordInputSuppressOverlay() {
        assertTrue(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/kg_pin_container",
                className = "android.widget.LinearLayout",
                isPassword = false,
                isVisibleToUser = true
            )
        )
        assertTrue(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/pinEntry",
                className = "android.widget.EditText",
                isPassword = true,
                isVisibleToUser = true
            )
        )
    }

    @Test
    fun invisiblePreInflatedBouncerDoesNotSuppressOverlay() {
        assertFalse(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/keyguard_bouncer_container",
                className = "com.android.keyguard.KeyguardPINView",
                isPassword = true,
                isVisibleToUser = false
            )
        )
    }

    @Test
    fun normalLockScreenClockAndNotificationShadeContainerDoNotSuppressOverlay() {
        assertFalse(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/notification_shade_window_view",
                className = "android.widget.FrameLayout",
                isPassword = false,
                isVisibleToUser = true
            )
        )
        assertFalse(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/clock_view",
                className = "android.widget.TextView",
                isPassword = false,
                isVisibleToUser = true
            )
        )
    }

    @Test
    fun quickSettingsPanelSuppressesOverlay() {
        assertTrue(
            MusicLockOverlayPolicy.isBlockingNode(
                packageName = "com.android.systemui",
                viewIdResourceName = "com.android.systemui:id/quick_settings_panel",
                className = "android.widget.LinearLayout",
                isPassword = false,
                isVisibleToUser = true
            )
        )
    }

    @Test
    fun shouldShowLockOverlayRespectsBouncerFlag() {
        assertTrue(
            MusicLockOverlayPolicy.shouldShowLockOverlay(
                isInteractive = true,
                isKeyguardLocked = true,
                isMusicWallpaperActive = true,
                isLockInputOrShadeActive = false
            )
        )
        assertFalse(
            MusicLockOverlayPolicy.shouldShowLockOverlay(
                isInteractive = true,
                isKeyguardLocked = true,
                isMusicWallpaperActive = true,
                isLockInputOrShadeActive = true
            )
        )
    }
}
