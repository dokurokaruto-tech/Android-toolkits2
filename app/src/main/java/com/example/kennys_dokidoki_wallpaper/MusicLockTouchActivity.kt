package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import kotlin.math.abs

/**
 * ロック画面のミュージックライブ壁紙上に重なる「完全透明」タッチ受け皿Activity。
 * 見た目には一切UIを描画せず、背後の壁紙デザインを100%そのまま保ったまま、
 * ホーム画面と同一の座標判定で再生・一時停止・シーク・モード切替・再生リスト(Playing Next)操作を行う。
 */
class MusicLockTouchActivity : AppCompatActivity() {

    companion object {
        private const val UNLOCK_SWIPE_DP = 88f
        private const val TAP_SLOP_DP = 18f
        private const val EXTRA_FROM_SCREEN_OFF = "extra_from_screen_off"

        fun createIntent(context: Context, fromScreenOff: Boolean = false): Intent {
            return Intent(context, MusicLockTouchActivity::class.java).apply {
                putExtra(EXTRA_FROM_SCREEN_OFF, fromScreenOff)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
        }
    }

    private var downX = 0f
    private var downY = 0f
    private var draggingSeek = false
    private var queueOpen = false

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                closeSilently()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // 画面消灯直後以外の起動で既にロック解除済みなら即座に閉じる
        val fromScreenOff = intent.getBooleanExtra(EXTRA_FROM_SCREEN_OFF, false)
        if (!fromScreenOff && !isDeviceLocked()) {
            closeSilently()
            return
        }

        MusicLibraryStore.ensureLoaded(this)
        MusicWallpaperLayoutStore.ensureLoaded(this)

        registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT))

        val touchLayer = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event -> handleTouch(event) }
        }
        setContentView(touchLayer)
    }

    override fun onResume() {
        super.onResume()
        val pm = getSystemService(android.os.PowerManager::class.java)
        val screenOn = pm?.isInteractive == true
        if (screenOn && !isDeviceLocked()) {
            closeSilently()
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(unlockReceiver) }
        super.onDestroy()
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val dp = dm.density
        val x = event.rawX
        val y = event.rawY

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                val hit = MusicWallpaperRenderer.hitTestForBounds(w, h, x, y)
                draggingSeek = hit is MusicWallpaperHit.Seek
                if (hit is MusicWallpaperHit.Seek) {
                    applySeek(hit.fraction)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (draggingSeek) {
                    val hit = MusicWallpaperRenderer.hitTestForBounds(w, h, x, y)
                    if (hit is MusicWallpaperHit.Seek) {
                        applySeek(hit.fraction)
                    }
                    return true
                }
                // ボタン以外の領域を上スワイプしたら通常のロック解除画面へ移行
                val dy = downY - y
                val dx = abs(x - downX)
                if (dy > UNLOCK_SWIPE_DP * dp && dy > dx * 1.4f) {
                    requestUnlockAndClose()
                    return true
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (draggingSeek) {
                    draggingSeek = false
                    return true
                }
                val moved = abs(x - downX) + abs(y - downY)
                if (moved <= TAP_SLOP_DP * dp) {
                    val hit = MusicWallpaperRenderer.hitTestForBounds(w, h, x, y)
                    dispatchWallpaperHit(hit)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                draggingSeek = false
                return true
            }
        }
        return false
    }

    private fun dispatchWallpaperHit(hit: MusicWallpaperHit) {
        when (hit) {
            MusicWallpaperHit.PlayPause -> {
                if (MusicPlayerController.state.value.currentTrack == null) {
                    val tracks = MusicLibraryStore.snapshot.value.tracks
                    if (tracks.isNotEmpty()) {
                        MusicPlayerController.playQueue(this, tracks, startIndex = 0)
                    }
                } else {
                    MusicPlayerController.togglePlayPause(this)
                }
            }
            MusicWallpaperHit.Previous -> MusicPlayerController.previous(this)
            MusicWallpaperHit.Next -> MusicPlayerController.next(this)
            MusicWallpaperHit.CyclePlayMode -> MusicPlayerController.cyclePlayMode()
            MusicWallpaperHit.OpenQueue -> {
                if (!queueOpen) {
                    queueOpen = true
                    if (MusicPlayerController.state.value.queue.isEmpty()) {
                        val tracks = MusicLibraryStore.snapshot.value.tracks
                        if (tracks.isNotEmpty()) {
                            MusicPlayerController.loadQueueWithoutAutoPlay(tracks, "Local Songs")
                        }
                    }
                    MusicQueueSheet.show(this) { queueOpen = false }
                }
            }
            MusicWallpaperHit.OpenColorPicker -> {
                val track = MusicPlayerController.state.value.currentTrack
                    ?: MusicLibraryStore.snapshot.value.tracks.firstOrNull()
                if (track != null) {
                    runCatching {
                        startActivity(MusicBgColorPickerActivity.createIntent(this, track.id))
                    }
                }
            }
            is MusicWallpaperHit.Seek -> applySeek(hit.fraction)
            MusicWallpaperHit.None -> Unit
        }
    }

    private fun applySeek(fraction: Float) {
        val dur = MusicPlayerController.state.value.durationMs
        if (dur > 0L) {
            MusicPlayerController.seekTo((dur * fraction).toLong())
        }
    }

    private fun requestUnlockAndClose() {
        val km = getSystemService(KeyguardManager::class.java)
        if (km != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            km.requestDismissKeyguard(this, null)
        }
        closeSilently()
    }

    private fun isDeviceLocked(): Boolean {
        val km = getSystemService(KeyguardManager::class.java)
        return km?.isKeyguardLocked == true
    }

    private fun closeSilently() {
        finishAndRemoveTask()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
