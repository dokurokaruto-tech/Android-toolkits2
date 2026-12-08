package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicPlaybackAndLongPressTest {

    @Test
    fun fadePolicyStartsFreshTracksAtFullVolumeWithoutFadeIn() {
        val mode = MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.FRESH_TRACK)
        assertEquals(StartVolumeMode.FULL_IMMEDIATE, mode)
        assertEquals(1f, MusicPlaybackFadePolicy.initialVolume(mode), 0.0001f)
    }

    @Test
    fun fadePolicyAppliesFadeInWhenResumingPausedTrack() {
        val mode = MusicPlaybackFadePolicy.resolveStartMode(PlaybackStartKind.RESUME_PAUSED)
        assertEquals(StartVolumeMode.FADE_IN, mode)
        assertEquals(0f, MusicPlaybackFadePolicy.initialVolume(mode), 0.0001f)
    }

    @Test
    fun driftPolicyDistinguishesStationaryFromMovedFinger() {
        assertEquals(
            TouchDriftState.STATIONARY,
            StationaryLongPressPolicy.classifyDrift(100f, 100f, 103f, 104f, 6f)
        )
        assertEquals(
            TouchDriftState.STATIONARY,
            StationaryLongPressPolicy.classifyDrift(100f, 100f, 106f, 100f, 6f)
        )
        assertEquals(
            TouchDriftState.MOVED,
            StationaryLongPressPolicy.classifyDrift(100f, 100f, 107f, 100f, 6f)
        )
    }

    @Test
    fun editorEligibilityRejectsEphemeralAndBlankTrackIds() {
        val saved = MusicTrack(
            id = "track-1",
            driveFileId = null,
            title = "Song",
            artist = "Artist",
            album = "Album",
            durationMs = 180_000L,
            localPath = "/tmp/song.mp3",
            artPath = null,
            driveFolderId = null,
            isEphemeralStream = false
        )
        val ephemeral = saved.copy(isEphemeralStream = true)
        val blankId = saved.copy(id = "   ")

        assertTrue(StationaryLongPressPolicy.canOpenTrackEditor(saved))
        assertFalse(StationaryLongPressPolicy.canOpenTrackEditor(ephemeral))
        assertFalse(StationaryLongPressPolicy.canOpenTrackEditor(blankId))
        assertFalse(StationaryLongPressPolicy.canOpenTrackEditor(null))
    }

    private fun createAttachedView(): View {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java)
            .setup()
            .get()
        return View(activity).also { v ->
            activity.setContentView(v)
            v.layout(0, 0, 200, 100)
        }
    }

    @Test
    fun stationaryLongPressFiresAndSuppressesClick() {
        val view = createAttachedView()
        var clickCount = 0
        var longPressCount = 0

        view.setOnClickListener { clickCount++ }
        TrackLongPressHelper.bind(view) { longPressCount++ }

        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
        view.dispatchTouchEvent(down)

        shadowOf(Looper.getMainLooper()).idleFor(
            StationaryLongPressPolicy.HOLD_DURATION_MS + 20L,
            TimeUnit.MILLISECONDS
        )

        val up = MotionEvent.obtain(downTime, downTime + 520L, MotionEvent.ACTION_UP, 50f, 50f, 0)
        view.dispatchTouchEvent(up)
        shadowOf(Looper.getMainLooper()).idle()

        down.recycle()
        up.recycle()

        assertEquals(1, longPressCount)
        assertEquals(0, clickCount)
    }

    @Test
    fun movingFingerCancelsStationaryLongPress() {
        val view = createAttachedView()
        var longPressCount = 0

        view.setOnClickListener {}
        TrackLongPressHelper.bind(view) { longPressCount++ }

        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
        val move = MotionEvent.obtain(downTime, downTime + 100L, MotionEvent.ACTION_MOVE, 120f, 50f, 0)
        view.dispatchTouchEvent(down)
        view.dispatchTouchEvent(move)

        shadowOf(Looper.getMainLooper()).idleFor(
            StationaryLongPressPolicy.HOLD_DURATION_MS + 100L,
            TimeUnit.MILLISECONDS
        )

        val up = MotionEvent.obtain(downTime, downTime + 600L, MotionEvent.ACTION_UP, 120f, 50f, 0)
        view.dispatchTouchEvent(up)

        down.recycle()
        move.recycle()
        up.recycle()

        assertEquals(0, longPressCount)
    }

    @Test
    fun shortTapTriggersClickWithoutLongPress() {
        val view = createAttachedView()
        var clickCount = 0
        var longPressCount = 0

        view.setOnClickListener { clickCount++ }
        TrackLongPressHelper.bind(view) { longPressCount++ }

        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
        val up = MotionEvent.obtain(downTime, downTime + 80L, MotionEvent.ACTION_UP, 50f, 50f, 0)
        view.dispatchTouchEvent(down)
        view.dispatchTouchEvent(up)

        shadowOf(Looper.getMainLooper()).idleFor(
            StationaryLongPressPolicy.HOLD_DURATION_MS + 100L,
            TimeUnit.MILLISECONDS
        )

        down.recycle()
        up.recycle()

        assertEquals(0, longPressCount)
        assertEquals(1, clickCount)
    }
}
