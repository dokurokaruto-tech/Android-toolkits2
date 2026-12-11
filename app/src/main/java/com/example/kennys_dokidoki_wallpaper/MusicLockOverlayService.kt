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
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * ロック画面オーバーレイの表示抑止判定を行う純粋ポリシー。
 * PIN・パターン・パスワード入力画面（キーガードバウンサー）やクイック設定展開中に
 * 透明タッチ帯がシステム UI のタップを奪わないよう判定する。
 */
internal object MusicLockOverlayPolicy {

    private val BLOCKING_PACKAGES = setOf(
        "com.android.phone",
        "com.android.emergency",
        "com.google.android.dialer"
    )

    // SystemUI の PIN / パターン / パスワード入力（AOSP・Xperia・Samsung One UI）およびクイック設定の代表 ID
    private val BLOCKING_VIEW_ID_TOKENS = listOf(
        "keyguard_bouncer",
        "bouncer_container",
        "keyguard_security_container",
        "keyguard_host_view",
        "keyguard_pin_view",
        "keyguard_password_view",
        "keyguard_pattern_view",
        "keyguard_sim_pin",
        "keyguard_sim_puk",
        "keyguard_sec_pin",
        "keyguard_sec_password",
        "keyguard_sec_pattern",
        "sec_keyguard_bouncer",
        "kg_pin_",
        "kg_password_",
        "kg_pattern_",
        "kg_bouncer",
        "pinentry",
        "passwordentry",
        "simpinentry",
        "lockpatternview",
        "pin_pad",
        "num_pad",
        "key_enter",
        "delete_button",
        "emergency_call_button",
        "auth_credential",
        "biometric_icon",
        "quick_settings_panel",
        "qs_detail",
        "qs_footer",
        "qs_customize",
        "brightness_slider",
        "brightness_mirror"
    )

    // SystemUI テンキーの完全一致 ID（他画面との誤一致を防ぐため短い ID は完全一致で判定）
    private val BLOCKING_EXACT_SYSTEMUI_IDS = setOf(
        "key0", "key1", "key2", "key3", "key4",
        "key5", "key6", "key7", "key8", "key9",
        "key_enter", "delete_button", "cancel_button",
        "digit_text", "klondike_text"
    )

    private val BLOCKING_CLASS_TOKENS = listOf(
        "lockpatternview",
        "passwordtextview",
        "numpadkey",
        "keyguardpinview",
        "keyguardpasswordview",
        "keyguardpatternview",
        "keyguardsecuritycontainer",
        "keyguardbouncer",
        "keyguardsecpinview",
        "keyguardsecpasswordview",
        "keyguardsecpatternview",
        "biometricprompt"
    )

    fun isSystemUiPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        return pkg == "com.android.systemui" || pkg.startsWith("com.android.systemui.")
    }

    fun isBlockingPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return false
        return pkg in BLOCKING_PACKAGES || pkg.contains("emergency") || pkg.contains("biometric")
    }

    /**
     * 画面上の 1 ノードが PIN / パターン / パスワード入力またはクイック設定の要素かどうかを判定する。
     * 非表示ノード（プリロード済みの隠しバウンサー等）は誤検知防止のため必ず除外する。
     */
    fun isBlockingNode(
        packageName: String?,
        viewIdResourceName: String?,
        className: String?,
        isPassword: Boolean,
        isVisibleToUser: Boolean
    ): Boolean {
        if (!isVisibleToUser) {
            return false
        }
        if (isPassword) {
            return true
        }
        if (isBlockingPackage(packageName)) {
            return true
        }
        val cls = className?.trim()?.lowercase().orEmpty()
        if (cls.isNotEmpty() && BLOCKING_CLASS_TOKENS.any { cls.contains(it) }) {
            return true
        }
        val rawId = viewIdResourceName?.trim()?.lowercase().orEmpty()
        if (rawId.isEmpty()) {
            return false
        }
        val shortId = rawId.substringAfterLast('/')
        if (BLOCKING_VIEW_ID_TOKENS.any { shortId.contains(it) }) {
            return true
        }
        if (isSystemUiPackage(packageName) && shortId in BLOCKING_EXACT_SYSTEMUI_IDS) {
            return true
        }
        return false
    }

    fun shouldShowLockOverlay(
        isInteractive: Boolean,
        isKeyguardLocked: Boolean,
        isMusicWallpaperActive: Boolean,
        isLockInputOrShadeActive: Boolean
    ): Boolean {
        return isInteractive &&
            isKeyguardLocked &&
            isMusicWallpaperActive &&
            !isLockInputOrShadeActive
    }
}

/**
 * ロック画面の時計やメール通知を一切隠さず、下部の壁紙音楽コントロール領域だけに
 * 完全透明な TYPE_ACCESSIBILITY_OVERLAY タッチ帯を重ねるユーザー補助サービス。
 *
 * PIN・パターン・パスワード入力画面やクイック設定展開中は自動で透明タッチ帯を退避し、
 * ロック解除操作やシステム UI のタップを妨げない。
 */
class MusicLockOverlayService : AccessibilityService() {

    companion object {
        private const val TAP_SLOP_DP = 18f
        private const val CONTENT_SYNC_DEBOUNCE_MS = 45L
        private const val MAX_INSPECT_NODES = 180
        private const val MAX_INSPECT_DEPTH = 14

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
    private val mainHandler = Handler(Looper.getMainLooper())
    private var layoutJob: Job? = null
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var downX = 0f
    private var downY = 0f
    private var downButtonHandled = false
    private var lastContentCheckMs = 0L

    private val deferredSyncRunnable = Runnable {
        runCatching { syncOverlayVisibility() }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            runCatching {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        syncOverlayVisibility()
                        mainHandler.removeCallbacks(deferredSyncRunnable)
                        mainHandler.postDelayed(deferredSyncRunnable, 220L)
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        mainHandler.removeCallbacks(deferredSyncRunnable)
                        MusicWallpaperLayoutStore.setSystemOverlayActive(false)
                        removeOverlay()
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        mainHandler.removeCallbacks(deferredSyncRunnable)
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
        val type = event?.eventType ?: return
        runCatching {
            when (type) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    updateSystemOverlayFlag(event)
                    syncOverlayVisibility()
                }
                AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                    syncOverlayVisibility()
                }
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                    val km = getSystemService(KeyguardManager::class.java)
                    if (km?.isKeyguardLocked != true) {
                        if (overlayView != null) {
                            removeOverlay()
                        }
                        return
                    }
                    val now = SystemClock.uptimeMillis()
                    if (now - lastContentCheckMs >= CONTENT_SYNC_DEBOUNCE_MS) {
                        lastContentCheckMs = now
                        syncOverlayVisibility()
                    } else {
                        mainHandler.removeCallbacks(deferredSyncRunnable)
                        mainHandler.postDelayed(deferredSyncRunnable, CONTENT_SYNC_DEBOUNCE_MS)
                    }
                }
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
        mainHandler.removeCallbacks(deferredSyncRunnable)
        removeOverlay()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(deferredSyncRunnable)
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

        if (!interactive || !locked) {
            removeOverlay()
            return
        }

        val musicActive = isMusicWallpaperActive()
        val blockedByPinOrShade = if (musicActive) isLockInputOrSystemUiBlocking() else false

        if (MusicLockOverlayPolicy.shouldShowLockOverlay(
                isInteractive = interactive,
                isKeyguardLocked = locked,
                isMusicWallpaperActive = musicActive,
                isLockInputOrShadeActive = blockedByPinOrShade
            )
        ) {
            showOverlay()
        } else {
            removeOverlay()
        }
    }

    /**
     * ロック画面上に PIN・パターン・パスワード入力（キーガードバウンサー）や
     * クイック設定パネル・緊急通報画面が表示されているかを UI ツリーから検知する。
     */
    private fun isLockInputOrSystemUiBlocking(): Boolean {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        try {
            val windowList = runCatching { windows }.getOrNull()
            if (!windowList.isNullOrEmpty()) {
                for (w in windowList) {
                    val root = runCatching { w.root }.getOrNull() ?: continue
                    val pkg = root.packageName?.toString().orEmpty()
                    if (pkg == packageName) {
                        continue
                    }
                    roots.add(root)
                }
            }
            if (roots.isEmpty()) {
                val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
                if (activeRoot != null && activeRoot.packageName?.toString() != packageName) {
                    roots.add(activeRoot)
                }
            }

            var inspected = 0
            val bounds = Rect()
            for (root in roots) {
                val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
                queue.add(root to 0)
                while (queue.isNotEmpty() && inspected < MAX_INSPECT_NODES) {
                    val (node, depth) = queue.removeFirst()
                    inspected++
                    val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
                    if (!visible) {
                        continue
                    }
                    runCatching { node.getBoundsInScreen(bounds) }
                    val hasArea = bounds.width() > 0 && bounds.height() > 0
                    if (hasArea && MusicLockOverlayPolicy.isBlockingNode(
                            packageName = node.packageName?.toString(),
                            viewIdResourceName = node.viewIdResourceName,
                            className = node.className?.toString(),
                            isPassword = node.isPassword,
                            isVisibleToUser = true
                        )
                    ) {
                        return true
                    }
                    if (depth < MAX_INSPECT_DEPTH) {
                        val childCount = runCatching { node.childCount }.getOrDefault(0)
                        for (i in 0 until childCount) {
                            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                            queue.add(child to (depth + 1))
                        }
                    }
                }
            }
        } catch (_: Exception) {
            return false
        }
        return false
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
                // PIN 入力画面の出現直後にイベント到着が僅かに遅れた場合の安全ガード
                if (isLockInputOrSystemUiBlocking()) {
                    removeOverlay()
                    return false
                }
                downX = x
                downY = y
                downButtonHandled = false
                val hit = MusicWallpaperRenderer.hitTestForBounds(w.toFloat(), h.toFloat(), x, y, lockLayout)
                if (hit is MusicWallpaperHit.Seek) {
                    downButtonHandled = true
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
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (downButtonHandled) {
                    downButtonHandled = false
                    return true
                }
                val moved = abs(x - downX) + abs(y - downY)
                if (moved <= TAP_SLOP_DP * dp) {
                    val hit = MusicWallpaperRenderer.hitTestForBounds(w.toFloat(), h.toFloat(), x, y, lockLayout)
                    if (hit != MusicWallpaperHit.PlayPause &&
                        hit != MusicWallpaperHit.Previous &&
                        hit != MusicWallpaperHit.Next &&
                        hit !is MusicWallpaperHit.Seek
                    ) {
                        dispatchHit(hit)
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                downButtonHandled = false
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
