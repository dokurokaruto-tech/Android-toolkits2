package com.example.kennys_dokidoki_wallpaper

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * ロック画面の時計やメール通知を一切隠さず、下部の壁紙音楽コントロール領域だけに
 * 完全透明な TYPE_ACCESSIBILITY_OVERLAY タッチ帯を重ねるユーザー補助サービス。
 */
class MusicLockOverlayService : AccessibilityService() {

    companion object {
        private const val TAP_SLOP_DP = 18f

        fun isEnabled(context: Context): Boolean {
            val expected = ComponentName(context, MusicLockOverlayService::class.java)
                .flattenToString()
            val expectedShort = ComponentName(context, MusicLockOverlayService::class.java)
                .flattenToShortString()
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            return enabled.split(':').any { entry ->
                entry.equals(expected, ignoreCase = true) ||
                    entry.equals(expectedShort, ignoreCase = true)
            }
        }

        fun openAccessibilitySettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var layoutJob: Job? = null
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var downX = 0f
    private var downY = 0f
    private var draggingSeek = false
    private var downButtonHandled = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            runCatching {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> syncOverlayVisibility()
                    Intent.ACTION_SCREEN_OFF -> {
                        MusicWallpaperLayoutStore.setSystemOverlayActive(false)
                        removeOverlay()
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        MusicWallpaperLayoutStore.setSystemOverlayActive(false)
                        removeOverlay()
                        MusicWallpaperLayoutStore.notifyDeviceUnlocked()
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        runCatching {
            windowManager = getSystemService(WindowManager::class.java)
            MusicLibraryStore.ensureLoaded(applicationContext)
            MusicWallpaperLayoutStore.ensureLoaded(applicationContext)
            MusicTapSoundPlayer.preload(applicationContext)

            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )

            layoutJob?.cancel()
            layoutJob = serviceScope.launch {
                MusicWallpaperLayoutStore.activeLockLayout.collect {
                    if (overlayView != null) {
                        updateOverlayPosition()
                    }
                }
            }
            syncOverlayVisibility()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            runCatching {
                updateSystemOverlayFlag(event)
                syncOverlayVisibility()
            }
        }
    }

    private fun updateSystemOverlayFlag(event: AccessibilityEvent) {
        val cls = event.className?.toString().orEmpty().lowercase()
        if (cls.isEmpty()) {
            return
        }
        // 音量パネル・トースト・一時ダイアログ等はホーム操作を妨げないため判定対象から除外する
        if (cls.contains("volume") || cls.contains("toast") || cls.contains("popup")) {
            return
        }
        val isRecents = cls.contains("recents") ||
            cls.contains("overview") ||
            cls.contains("taskstack") ||
            cls.contains("recentapps")
        MusicWallpaperLayoutStore.setSystemOverlayActive(isRecents)
    }

    override fun onInterrupt() {
        removeOverlay()
    }

    override fun onDestroy() {
        removeOverlay()
        layoutJob?.cancel()
        serviceScope.cancel()
        runCatching { unregisterReceiver(screenReceiver) }
        super.onDestroy()
    }

    private fun syncOverlayVisibility() {
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        val interactive = pm?.isInteractive == true
        val locked = km?.isKeyguardLocked == true

        if (interactive && locked && isMusicWallpaperActive()) {
            showOverlay()
        } else {
            removeOverlay()
        }
    }

    private fun isMusicWallpaperActive(): Boolean {
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val activeName = settingsPrefs.getString("active_album_name_homescreen", null)
            ?: settingsPrefs.getString("active_album_name", null)
            ?: return false
        DataManager.loadData(applicationContext)
        val set = DataManager.imageSetList.firstOrNull { it.name == activeName } ?: return false
        return set.sourceKind == WallpaperSourceKind.MUSIC
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showOverlay() {
        if (overlayView != null) {
            updateOverlayPosition()
            return
        }
        val wm = windowManager ?: return
        val view = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event -> runCatching { handleStripTouch(event) }.getOrDefault(false) }
        }
        val params = buildOverlayParams()
        runCatching {
            wm.addView(view, params)
            overlayView = view
        }
    }

    private fun updateOverlayPosition() {
        val wm = windowManager ?: return
        val view = overlayView ?: return
        runCatching {
            wm.updateViewLayout(view, buildOverlayParams())
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        overlayView = null
        draggingSeek = false
        runCatching { windowManager?.removeView(view) }
    }

    private fun buildOverlayParams(): WindowManager.LayoutParams {
        val (w, h) = realScreenSize()
        val lockLayout = MusicWallpaperLayoutStore.activeLockLayout.value
        val strip = MusicWallpaperRenderer.controlsStripBounds(w.toFloat(), h.toFloat(), lockLayout)
        return WindowManager.LayoutParams(
            strip.width().toInt().coerceAtLeast(1),
            strip.height().toInt().coerceAtLeast(1),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = strip.left.toInt()
            y = strip.top.toInt()
        }
    }

    private fun handleStripTouch(event: MotionEvent): Boolean {
        val (w, h) = realScreenSize()
        val dp = resources.displayMetrics.density
        val x = event.rawX
        val y = event.rawY

        val lockLayout = MusicWallpaperLayoutStore.activeLockLayout.value
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                downButtonHandled = false
                val hit = MusicWallpaperRenderer.hitTestForBounds(w.toFloat(), h.toFloat(), x, y, lockLayout)
                draggingSeek = hit is MusicWallpaperHit.Seek
                if (hit is MusicWallpaperHit.Seek) {
                    applySeek(hit.fraction)
                } else if (hit == MusicWallpaperHit.PlayPause ||
                    hit == MusicWallpaperHit.Previous ||
                    hit == MusicWallpaperHit.Next
                ) {
                    downButtonHandled = true
                    dispatchHit(hit)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (downButtonHandled) {
                    return true
                }
                if (draggingSeek) {
                    val hit = MusicWallpaperRenderer.hitTestForBounds(w.toFloat(), h.toFloat(), x, y, lockLayout)
                    if (hit is MusicWallpaperHit.Seek) {
                        applySeek(hit.fraction)
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (downButtonHandled) {
                    downButtonHandled = false
                    return true
                }
                if (draggingSeek) {
                    draggingSeek = false
                    return true
                }
                val moved = abs(x - downX) + abs(y - downY)
                if (moved <= TAP_SLOP_DP * dp) {
                    val hit = MusicWallpaperRenderer.hitTestForBounds(w.toFloat(), h.toFloat(), x, y, lockLayout)
                    if (hit != MusicWallpaperHit.PlayPause &&
                        hit != MusicWallpaperHit.Previous &&
                        hit != MusicWallpaperHit.Next
                    ) {
                        dispatchHit(hit)
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                downButtonHandled = false
                draggingSeek = false
                return true
            }
        }
        return false
    }

    private fun dispatchHit(hit: MusicWallpaperHit) {
        val lockLayout = MusicWallpaperLayoutStore.activeLockLayout.value
        when (hit) {
            MusicWallpaperHit.PlayPause -> {
                if (MusicPlayerController.state.value.currentTrack == null) {
                    val tracks = MusicLibraryStore.snapshot.value.tracks
                    if (tracks.isNotEmpty()) {
                        MusicPlayerController.playQueue(applicationContext, tracks, startIndex = 0)
                    }
                } else {
                    MusicPlayerController.togglePlayPause(applicationContext)
                }
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
            }
            MusicWallpaperHit.Previous -> {
                MusicPlayerController.previous(applicationContext)
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
            }
            MusicWallpaperHit.Next -> {
                MusicPlayerController.next(applicationContext)
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
            }
            MusicWallpaperHit.CyclePlayMode -> {
                MusicPlayerController.cyclePlayMode()
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.KEYPRESS), lockLayout.sfxVolume)
            }
            MusicWallpaperHit.OpenQueue -> {
                MusicTapSoundPlayer.play(applicationContext, lockLayout.effectiveSfx(MusicTapSound.NOTES), lockLayout.sfxVolume)
                runCatching {
                    startActivity(MusicQueueSheetActivity.createIntent(applicationContext))
                }
            }
            is MusicWallpaperHit.Seek -> applySeek(hit.fraction)
            MusicWallpaperHit.OpenColorPicker,
            MusicWallpaperHit.None -> Unit
        }
    }

    private fun applySeek(fraction: Float) {
        val dur = MusicPlayerController.state.value.durationMs
        if (dur > 0L) {
            MusicPlayerController.seekTo((dur * fraction).toLong())
        }
    }

    private fun realScreenSize(): Pair<Int, Int> {
        val wm = windowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            return bounds.width() to bounds.height()
        }
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }
}
