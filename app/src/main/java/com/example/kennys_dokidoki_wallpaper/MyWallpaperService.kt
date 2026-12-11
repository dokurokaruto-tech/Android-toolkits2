package com.example.kennys_dokidoki_wallpaper

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.service.wallpaper.WallpaperService
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

private const val TOOL_FINDER_ACTION = "TOOL_FINDER"
private const val DOUBLE_TAP_HOLD_KEY = "action_tap_2_hold"
private const val TRIPLE_TAP_HOLD_KEY = "action_tap_3_hold"
private const val FULL_PAINT_ALPHA = 255

private object ToolFinderSpec {
    const val EXPANSION_DELAY_MS = 600L
    const val OPEN_ANIMATION_MS = 280L
    const val CLOSE_ANIMATION_MS = 190L
    const val HOME_ACTIVITY_REQUEST_CODE = 100
    const val CHAT_ACTIVITY_REQUEST_CODE = 101
    const val SECTION_REQUEST_CODE_BASE = 200
    const val BASE_RADIUS_DP = 112f
    const val CENTER_HOLE_RADIUS_DP = 21f
    const val MENU_RADIUS_DP = 148f
    const val HORIZONTAL_EXTENT_DP = 160f
    const val MAX_EXTENT_DP = 190f
    const val OPTION_WIDTH_DP = 58f
    const val OPTION_HEIGHT_DP = 58f
    const val OPTION_ANGLE_START = -150f
    const val OPTION_ANGLE_STEP = 24f
    const val MAX_OPTION_ANGLE_DELTA = 13f
    const val OPTION_PICK_RADIUS_DP = 136f
    const val FULL_CIRCLE_DEGREES = 360f
    const val REVEAL_START_ANGLE_DEGREES = -90f
}

class MyWallpaperService : WallpaperService() {

    private enum class DrawForceMode {
        VISIBLE_ONLY,
        FORCE
    }

    override fun onCreateEngine(): Engine {
        return MyEngine()
    }

    inner class MyEngine : Engine(), SharedPreferences.OnSharedPreferenceChangeListener {
        private val engineJob = Job()
        private val engineScope = CoroutineScope(Dispatchers.Main + engineJob)
        private var isLoading = false

        // 見えていない間は描かない・抱えない。再表示された時に読み直す。
        private var engineVisible = true
        private var needsReload = false

        private var currentBitmap: Bitmap? = null
        private var previousBitmap: Bitmap? = null
        private var currentEntry: ImageEntry? = null
        private var previousEntry: ImageEntry? = null
        private var activeSourceKind: WallpaperSourceKind = WallpaperSourceKind.IMAGES
        private var threeJsDriver: ThreeJsWallpaperDriver? = null
        private val musicRenderer = MusicWallpaperRenderer()
        private var musicStateJob: Job? = null
        private var lockMorphProgress: Float = 0f
        private var lockMorphAnimator: ValueAnimator? = null
        private val musicVizBands = FloatArray(MusicAudioVisualizer.BAND_COUNT)
        private var musicVizScheduled = false
        private var lastFluidDrawNanos = 0L
        private val fluidOnlyIntervalNanos = 30_000_000L
        private val musicVizFrameCallback = android.view.Choreographer.FrameCallback { frameTimeNanos ->
            musicVizScheduled = false
            if (!engineVisible || activeSourceKind != WallpaperSourceKind.MUSIC) {
                return@FrameCallback
            }
            val vizKeepGoing = if (MusicWallpaperLayoutStore.activeLayout.value.showVisualizer) {
                MusicAudioVisualizer.sampleInto(musicVizBands)
            } else {
                musicVizBands.fill(0f)
                false
            }
            val fluidActive = isCurrentMusicLayoutFluid()
            if (vizKeepGoing) {
                lastFluidDrawNanos = frameTimeNanos
                draw()
            } else if (fluidActive && (frameTimeNanos - lastFluidDrawNanos) >= fluidOnlyIntervalNanos) {
                // ビジュアライザー非動作時の背景アニメーションは 30fps に間引いて省電力化する
                lastFluidDrawNanos = frameTimeNanos
                draw()
            }
            if (vizKeepGoing || fluidActive) {
                scheduleMusicVizFrame()
            }
        }
        private var threeFadePhase: ThreeJsFadePhase = ThreeJsFadePhase.WAITING_FIRST_FRAME
        private var threeFadeAlpha: Float = 0f
        private var threeFadeAnimator: ValueAnimator? = null
        private val powerHandler = Handler(Looper.getMainLooper())
        private var bgPurgeRunnable: Runnable? = null
        private var homeIdleRunnable: Runnable? = null
        private var homeTouchState: HomeTouchState = HomeTouchState.ACTIVE
        private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
        
        private var imageEntries = mutableListOf<ImageEntry>()
        private var currentImageIndex = 0

        private var tapCount: Int = 0
        private val tapTimeout: Long = 350L
        private val tapHandler = Handler(Looper.getMainLooper())
        private val tapRunnable = Runnable {
            executeTapAction(tapCount)
            tapCount = 0
        }

        private var isAnimating = false
        private var animationProgress: Float = 0f
        private var animator: ValueAnimator? = null
        private val prevPaint = Paint().apply {
            isFilterBitmap = true
            isDither = true
        }
        private val currPaint = Paint().apply {
            isFilterBitmap = true
            isDither = true
        }

        private var downX = 0f
        private var downY = 0f
        private var downTime = 0L
        private var musicDownHandled = false
        private val TOUCH_TOLERANCE = 50f
        private var lastTapTime = 0L
        
        private var holdRunnable: Runnable? = null
        private val holdTimeout = 400L
        private var toolFinder: ToolFinderOverlay? = null
        private var toolFinderAnimator: ValueAnimator? = null
        private var toolFinderExpansionRunnable: Runnable? = null

        private var longPressRunnable: Runnable? = null
        private val longPress1sTimeout = 1000L

        private var showTextProgress = 0f
        private var cachedSetLabelText: String = ""
        private var asyncDataLoadJob: Job? = null
        private var textAnimator: ValueAnimator? = null
        private val textHandler = Handler(Looper.getMainLooper())
        private val textHideRunnable = Runnable { startTextFadeOut() }
        
        private val textPaint by lazy {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#8892B0")
                val density = applicationContext.resources.displayMetrics.density
                textSize = 10f * density
                textAlign = Paint.Align.CENTER
            }
        }

        private val systemLockReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        powerHandler.post {
                            onScreenTurnedOff()
                            if (activeSourceKind == WallpaperSourceKind.MUSIC) {
                                prepareLockFrameForNextWake()
                            }
                        }
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        powerHandler.post {
                            if (activeSourceKind == WallpaperSourceKind.MUSIC) {
                                val km = getSystemService(android.app.KeyguardManager::class.java)
                                if (km?.isKeyguardLocked == true && lockMorphProgress < 0.999f) {
                                    prepareLockFrameForNextWake()
                                }
                            }
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        powerHandler.post {
                            if (activeSourceKind == WallpaperSourceKind.MUSIC) {
                                startLockToHomeMorph()
                            }
                        }
                    }
                }
            }
        }

        private val tapReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    "com.example.kennys_dokidoki_wallpaper.ACTION_SIMULATE_TAP" -> {
                        val count = intent.getIntExtra("tap_count", 0)
                        if (count > 0) executeTapAction(count)
                    }
                    "com.example.kennys_dokidoki_wallpaper.ACTION_EXECUTE_ACTION" -> {
                        val actionStr = intent.getStringExtra("action_string")
                        if (actionStr != null) {
                            executeActionString(actionStr)
                        }
                    }
                    "com.example.kennys_dokidoki_wallpaper.ACTION_SHOW_SET_NAME" -> {
                        showSetNameText()
                    }
                    "com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED" -> {
                        Handler(Looper.getMainLooper()).post {
                            if (!engineVisible) {
                                needsReload = true
                                return@post
                            }
                            syncActiveWallpaper(SyncTransition.IMMEDIATE)
                            showSetNameText()
                        }
                    }
                    ThreeJsPowerStore.ACTION_POWER_CHANGED,
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                        powerHandler.post { onPowerEnvironmentChanged() }
                    }
                    ThreeJsPowerStore.ACTION_PURGE_NOW -> {
                        powerHandler.post { onManualThreePurge() }
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        powerHandler.post {
                            onScreenTurnedOff()
                            if (activeSourceKind == WallpaperSourceKind.MUSIC) {
                                lockMorphAnimator?.cancel()
                                lockMorphAnimator = null
                                lockMorphProgress = 1f
                            }
                        }
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        powerHandler.post {
                            if (activeSourceKind == WallpaperSourceKind.MUSIC) {
                                startLockToHomeMorph()
                            }
                        }
                    }
                    else -> {}
                }
            }
        }

        init {
            setTouchEventsEnabled(true)
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            settingsPrefs.registerOnSharedPreferenceChangeListener(this)
            
            val wallpaperPrefs = getSharedPreferences("wallpaper_prefs", Context.MODE_PRIVATE)
            wallpaperPrefs.registerOnSharedPreferenceChangeListener(this)

            val filter = IntentFilter().apply {
                addAction("com.example.kennys_dokidoki_wallpaper.ACTION_SIMULATE_TAP")
                addAction("com.example.kennys_dokidoki_wallpaper.ACTION_EXECUTE_ACTION")
                addAction("com.example.kennys_dokidoki_wallpaper.ACTION_SHOW_SET_NAME")
                addAction("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED")
                addAction(ThreeJsPowerStore.ACTION_POWER_CHANGED)
                addAction(ThreeJsPowerStore.ACTION_PURGE_NOW)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            }
            ContextCompat.registerReceiver(applicationContext, tapReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            val lockFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(applicationContext, systemLockReceiver, lockFilter, ContextCompat.RECEIVER_EXPORTED)
            registerThermalWatcher()
        }

        override fun onDestroy() {
            super.onDestroy()
            goQuiet()
            cancelBackgroundPurge()
            teardownThreeJsDriver()
            unregisterThermalWatcher()
            engineJob.cancel()
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            settingsPrefs.unregisterOnSharedPreferenceChangeListener(this)
            
            val wallpaperPrefs = getSharedPreferences("wallpaper_prefs", Context.MODE_PRIVATE)
            wallpaperPrefs.unregisterOnSharedPreferenceChangeListener(this)
            
            applicationContext.unregisterReceiver(tapReceiver)
            runCatching { applicationContext.unregisterReceiver(systemLockReceiver) }
        }

        override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
            if (key != null && key in ThreeJsPowerStore.ALL_PREF_KEYS) {
                powerHandler.post { onPowerEnvironmentChanged() }
                return
            }
            if (key == "active_album_name" || key == "active_album_name_homescreen" || key == "active_album_name_chat" || key == "is_chat_active" || key == "active_image_index" || key == "all_images" || key == "image_sets" || key == DataManager.KEY_REVISION) {
                Handler(Looper.getMainLooper()).post {
                    // 見えていない時の設定変更は次に表示される時まで寝かせる。
                    if (!engineVisible) {
                        needsReload = true
                        return@post
                    }
                    val transition = if (key == "is_chat_active") {
                        SyncTransition.CROSSFADE
                    } else {
                        SyncTransition.IMMEDIATE
                    }
                    syncActiveWallpaper(transition)
                    showSetNameText()
                }
            }
        }

        private fun isRecentsObstructingMusicTap(): Boolean {
            return MusicWallpaperLayoutStore.isSystemOverlayActive()
        }

        override fun onTouchEvent(event: MotionEvent?) {
            super.onTouchEvent(event)
            event?.let {
                when (it.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        onHomeSurfaceTouched()
                        showSetNameText()
                        
                        // 指が触れた瞬間にタップ判定タイマーを停止する（これによって長押し中に前のタップのアクションが暴発するのを防ぐ）
                        tapHandler.removeCallbacks(tapRunnable)
                        
                        downX = it.x
                        downY = it.y
                        downTime = System.currentTimeMillis()
                        musicDownHandled = false
                        if ((downTime - lastTapTime) > tapTimeout) {
                            tapCount = 0
                        }

                        // 再生/停止・前へ・次へ・シークバーは指が触れた瞬間（ACTION_DOWN）に即時発火する（ドラッグ追従なし）
                        if (activeSourceKind == WallpaperSourceKind.MUSIC &&
                            tapCount == 0 &&
                            !isRecentsObstructingMusicTap()
                        ) {
                            val hit = musicRenderer.hitTest(downX, downY)
                            if (isInstantDownMusicHit(hit)) {
                                musicDownHandled = true
                                executeMusicHit(hit)
                                return
                            }
                        }

                        if (tapCount == 1 && (downTime - lastTapTime) <= tapTimeout) {
                            holdRunnable = Runnable {
                                holdRunnable = null
                                executeHoldAction(DOUBLE_TAP_HOLD_KEY)
                            }
                            tapHandler.postDelayed(holdRunnable!!, holdTimeout)
                        } else if (tapCount == 2 && (downTime - lastTapTime) <= tapTimeout) {
                            holdRunnable = Runnable {
                                holdRunnable = null
                                executeHoldAction(TRIPLE_TAP_HOLD_KEY)
                            }
                            tapHandler.postDelayed(holdRunnable!!, holdTimeout)
                        } else {
                            if ((downTime - lastTapTime) > tapTimeout) {
                                tapCount = 0
                            }
                            if (tapCount == 0) {
                                longPressRunnable = Runnable {
                                    val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                                    val action = prefs.getString("action_hold_2s", "NONE") ?: "NONE"
                                    executeActionString(action)
                                    tapCount = 0
                                }
                                tapHandler.postDelayed(longPressRunnable!!, longPress1sTimeout)
                            }
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (musicDownHandled) {
                            return
                        }
                        if (toolFinder != null) {
                            updateToolFinder(it.x, it.y)
                        } else {
                            val dx = it.x - downX
                            val dy = it.y - downY
                            val distance = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                            if (distance > TOUCH_TOLERANCE) {
                                holdRunnable?.let { r -> tapHandler.removeCallbacks(r); holdRunnable = null }
                                longPressRunnable?.let { r -> tapHandler.removeCallbacks(r); longPressRunnable = null }
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        holdRunnable?.let { r -> tapHandler.removeCallbacks(r); holdRunnable = null }
                        longPressRunnable?.let { r -> tapHandler.removeCallbacks(r); longPressRunnable = null }
                        if (musicDownHandled) {
                            musicDownHandled = false
                            tapCount = 0
                            return
                        }
                        if (toolFinder != null) {
                            // Release the last visible highlight, not a possibly jittered up-event coordinate.
                            closeToolFinder(it.action == MotionEvent.ACTION_UP)
                            return
                        }

                        if (it.action == MotionEvent.ACTION_UP) {
                            val upX = it.x
                            val upY = it.y
                            val upTime = System.currentTimeMillis()
                            val dx = upX - downX
                            val dy = upY - downY
                            val distance = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                            
                            if (distance <= TOUCH_TOLERANCE && (upTime - downTime) < 300L) {
                                if (activeSourceKind == WallpaperSourceKind.MUSIC &&
                                    tapCount == 0 &&
                                    !isRecentsObstructingMusicTap() &&
                                    handleMusicTap(upX, upY)
                                ) {
                                    tapCount = 0
                                    return
                                }
                                lastTapTime = upTime
                                handleTap()
                            }
                        }
                    }
                    else -> {}
                }
            }
        }

        private fun executeHoldAction(prefKey: String) {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val action = prefs.getString(prefKey, "NONE") ?: "NONE"
            tapCount = 0
            if (action == TOOL_FINDER_ACTION) {
                showToolFinder()
                return
            }
            executeActionString(action)
        }

        private fun showToolFinder() {
            clearToolFinder()
            val frame = surfaceHolder.surfaceFrame
            val width = resources.displayMetrics.widthPixels.takeIf { it > 0 } ?: frame.width()
            val finder = ToolFinderOverlay(applicationContext, downX, downY, width)
            toolFinder = finder
            toolFinderAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ToolFinderSpec.OPEN_ANIMATION_MS
                interpolator = LinearInterpolator()
                addUpdateListener {
                    if (toolFinder === finder) {
                        finder.revealProgress = it.animatedValue as Float
                        draw()
                    }
                }
                start()
            }
        }

        private fun updateToolFinder(x: Float, y: Float) {
            val finder = toolFinder ?: return
            if (finder.isClosing) {
                return
            }
            val wasAppSelected = finder.isAppSelected()
            finder.update(x, y)
            val isAppSelected = finder.isAppSelected()
            if (!finder.isExpanded && isAppSelected && !wasAppSelected) {
                scheduleToolFinderExpansion(finder)
            } else if (!isAppSelected) {
                cancelToolFinderExpansion()
            }
            draw()
        }

        private fun scheduleToolFinderExpansion(finder: ToolFinderOverlay) {
            cancelToolFinderExpansion()
            val runnable = Runnable {
                toolFinderExpansionRunnable = null
                if (toolFinder !== finder || finder.isClosing || !finder.expand()) {
                    return@Runnable
                }
                draw()
            }
            toolFinderExpansionRunnable = runnable
            tapHandler.postDelayed(runnable, ToolFinderSpec.EXPANSION_DELAY_MS)
        }

        private fun cancelToolFinderExpansion() {
            toolFinderExpansionRunnable?.let(tapHandler::removeCallbacks)
            toolFinderExpansionRunnable = null
        }

        private fun closeToolFinder(commitSelection: Boolean) {
            val finder = toolFinder ?: return
            if (finder.isClosing) {
                return
            }
            cancelToolFinderExpansion()
            finder.beginClosing()
            val previousAnimator = toolFinderAnimator
            toolFinderAnimator = null
            previousAnimator?.cancel()
            val exitAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ToolFinderSpec.CLOSE_ANIMATION_MS
                interpolator = LinearInterpolator()
                addUpdateListener {
                    if (toolFinder === finder) {
                        finder.exitProgress = it.animatedValue as Float
                        draw()
                    }
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (toolFinder !== finder || toolFinderAnimator !== animation) {
                            return
                        }
                        toolFinderAnimator = null
                        toolFinder = null
                        draw()
                        launchToolFinderSelection(finder, commitSelection)
                    }
                })
            }
            toolFinderAnimator = exitAnimator
            exitAnimator.start()
        }

        private fun launchToolFinderSelection(finder: ToolFinderOverlay, commitSelection: Boolean) {
            if (!commitSelection) {
                return
            }
            when {
                finder.isAppSelected() -> openApp()
                finder.isChatSelected() -> toggleAiChatOverlay()
                else -> finder.selectedSection()?.let(::openToolFinderSection)
            }
        }

        private fun launchActivityFromWallpaper(intent: Intent, requestCode: Int) {
            val options = ActivityOptions.makeBasic()

            // Enable background activity launch on Android 14+
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                options.setPendingIntentCreatorBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                options.setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
            }

            // Create explicit immutable pending intent for wallpaper context
            val pendingIntent = PendingIntent.getActivity(
                applicationContext,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                options.toBundle()
            )

            // Try sending pending intent with version-appropriate parameters
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    pendingIntent.send(options.toBundle())
                } else {
                    pendingIntent.send(
                        applicationContext,
                        0,
                        null,
                        null,
                        null,
                        null,
                        options.toBundle()
                    )
                }
            } catch (t: Throwable) {
                android.util.Log.e(
                    "MyWallpaperService",
                    "Unable to launch pending intent for ${intent.component?.className}",
                    t
                )

                // Fallback directly to startActivity if pending intent fails
                try {
                    applicationContext.startActivity(intent, options.toBundle())
                } catch (t2: Throwable) {
                    android.util.Log.e(
                        "MyWallpaperService",
                        "Unable to fallback startActivity for ${intent.component?.className}",
                        t2
                    )
                }
            }
        }

        private fun openToolFinderSection(section: ToolFinderSection) {
            val intent = if (section == ToolFinderSection.DIARY) {
                Intent(applicationContext, DiaryCalendarActivity::class.java)
            } else {
                Intent(applicationContext, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_SECTION_ID, section.navId)
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            launchActivityFromWallpaper(
                intent,
                ToolFinderSpec.SECTION_REQUEST_CODE_BASE + section.ordinal
            )
        }

        private fun clearToolFinder() {
            cancelToolFinderExpansion()
            val animation = toolFinderAnimator
            toolFinderAnimator = null
            animation?.cancel()
            toolFinder = null
        }

        private fun computeBottomSetLabelText(): String {
            if (!DataManager.isLoaded) return ""
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val isChatActive = settingsPrefs.getBoolean("is_chat_active", false)
            val activeSetName = if (isChatActive) "" else (getActiveSetName(settingsPrefs) ?: "")
            if (activeSetName.isEmpty()) return ""
            val activeSets = getFilteredActiveSets(isChatActive)
            val totalSets = activeSets.size
            val setIndex = activeSets.indexOfFirst { it.name == activeSetName } + 1
            val currentSet = activeSets.find { it.name == activeSetName }
            val totalItemsInSet = if (currentSet != null) {
                when (currentSet.sourceKind) {
                    WallpaperSourceKind.THREE_JS -> ThreeJsWorkStore.workCount(applicationContext)
                    WallpaperSourceKind.MUSIC -> MusicLibraryStore.snapshot.value.tracks.size
                    WallpaperSourceKind.IMAGES -> currentSet.filterImages(DataManager.allImages).count { it.isActive }
                }
            } else {
                0
            }
            return String.format(
                Locale.US,
                "IMAGE SET [ %02d / %02d ] : %s ( %d )",
                setIndex, totalSets, activeSetName.uppercase(Locale.US), totalItemsInSet
            )
        }

        private fun showSetNameText() {
            if (!engineVisible) return
            cachedSetLabelText = computeBottomSetLabelText()
            textHandler.removeCallbacks(textHideRunnable)
            textAnimator?.cancel()
            if (showTextProgress < 1f) {
                textAnimator = ValueAnimator.ofFloat(showTextProgress, 1f).apply {
                    duration = 150L
                    addUpdateListener { showTextProgress = it.animatedValue as Float; draw() }
                    start()
                }
            } else {
                showTextProgress = 1f
                draw()
            }
            textHandler.postDelayed(textHideRunnable, 3000L)
        }

        private fun startTextFadeOut() {
            textAnimator?.cancel()
            textAnimator = ValueAnimator.ofFloat(showTextProgress, 0f).apply {
                duration = 300L
                addUpdateListener { showTextProgress = it.animatedValue as Float; draw() }
                start()
            }
        }

        private fun handleTap() {
            tapCount++
            tapHandler.removeCallbacks(tapRunnable)
            tapHandler.postDelayed(tapRunnable, tapTimeout)
        }

        private fun executeTapAction(count: Int) {
            if (count < 2) return
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val defaultAction = if (count == 2) "NEXT_IMAGE" else if (count == 3) "NEXT_SET" else "NONE"
            val action = prefs.getString("action_tap_$count", defaultAction) ?: "NONE"
            executeActionString(action)
        }

        private fun executeActionString(action: String) {
            when {
                action == "NEXT_IMAGE" -> startCrossfadeToNextImage()
                action == "NEXT_SET" -> startCrossfadeToNextAlbum()
                action == "TOGGLE_AI_CHAT" -> toggleAiChatOverlay()
                action == "OPEN_APP" -> openApp()
                action == "CROP_IMAGE" -> startCropImage()
                action == "EDIT_TAGS" -> startEditTags()
                action == "EDIT_ACTIVE_SET" -> startEditActiveSet()
                action.startsWith("SPECIFIC_SET:") -> {
                    val setName = action.substringAfter("SPECIFIC_SET:")
                    startCrossfadeToSpecificAlbum(setName)
                }
                else -> {}
            }
        }

        private fun toggleAiChatOverlay() {
            val intent = Intent(applicationContext, ChatOverlayActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            launchActivityFromWallpaper(intent, ToolFinderSpec.CHAT_ACTIVITY_REQUEST_CODE)
        }

        private fun openApp() {
            val intent = Intent(applicationContext, HomeCarouselActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                )
            }
            launchActivityFromWallpaper(intent, ToolFinderSpec.HOME_ACTIVITY_REQUEST_CODE)
        }

        private fun startCropImage() {
            if (activeSourceKind != WallpaperSourceKind.IMAGES) {
                return
            }
            if (imageEntries.isEmpty() || currentImageIndex !in imageEntries.indices) return
            val entry = imageEntries[currentImageIndex]
            val intent = Intent(applicationContext, CropHandlerActivity::class.java).apply {
                putExtra("SOURCE_URI", entry.uri.toString())
                putExtra("IMAGE_URI", entry.uri.toString()) 
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            applicationContext.startActivity(intent)
        }

        private fun startEditTags() {
            if (activeSourceKind != WallpaperSourceKind.IMAGES) {
                return
            }
            if (imageEntries.isEmpty() || currentImageIndex !in imageEntries.indices) return
            val entry = imageEntries[currentImageIndex]
            val intent = Intent(applicationContext, ImageTagEditorActivity::class.java).apply {
                putExtra("IMAGE_URI", entry.uri.toString())
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            applicationContext.startActivity(intent)
        }

        private fun getActiveSetName(settingsPrefs: SharedPreferences): String? {
            val isChatActive = settingsPrefs.getBoolean("is_chat_active", false)
            return DataManager.resolveActiveSetName(this@MyWallpaperService, isChatActive)
        }

        private fun getFilteredActiveSets(isChatActive: Boolean): List<ImageSet> {
            return DataManager.imageSetList.filter { set ->
                if (!set.isActive) return@filter false
                if (isChatActive) {
                    set.usage == ImageSetUsage.CHAT || set.usage == ImageSetUsage.BOTH
                } else {
                    set.usage == ImageSetUsage.HOMESCREEN || set.usage == ImageSetUsage.BOTH
                }
            }
        }

        private fun startEditActiveSet() {
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val currentSetName = getActiveSetName(settingsPrefs) ?: return
            val intent = Intent(applicationContext, ImageTagEditorActivity::class.java).apply {
                putExtra("SET_NAME", currentSetName)
                putExtra("CREATE_NEW_SET", false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            applicationContext.startActivity(intent)
        }

        private fun loadActiveAlbumAndIndex(): Boolean {
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            DataManager.loadData(this@MyWallpaperService)
            val activeSetName = getActiveSetName(settingsPrefs) ?: return false
            val set = DataManager.imageSetList.find { it.name == activeSetName } ?: return false
            val filteredEntries = set.filterImages(DataManager.allImages)
            val activeEntries = filteredEntries.filter { it.isActive }
            if (activeEntries.isEmpty()) return false
            imageEntries = activeEntries.toMutableList()
            val savedIndex = settingsPrefs.getInt("last_index_for_album_$activeSetName", 0)
            currentImageIndex = savedIndex.coerceIn(0, imageEntries.size - 1)
            return true
        }

        private fun saveCurrentIndex() {
            // 非表示時のアニメキャンセルで来た保存はしない。非表示中の循環通知を止める。
            if (!engineVisible) return
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val activeSetName = getActiveSetName(settingsPrefs) ?: return
            val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED")
            intent.setPackage(applicationContext.packageName)
            settingsPrefs.edit()
                .putInt("active_image_index", currentImageIndex) 
                .putInt("last_index_for_album_$activeSetName", currentImageIndex) 
                .apply()
            applicationContext.sendBroadcast(intent)
        }

        private fun startAnimator() {
            if (animator?.isRunning == true) animator?.cancel()
            isAnimating = true
            animationProgress = 0f
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 200L
                interpolator = LinearInterpolator()
                addUpdateListener { anim -> animationProgress = anim.animatedValue as Float; draw() }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        isAnimating = false
                        previousBitmap = null; previousEntry = null
                        animationProgress = 1f; saveCurrentIndex(); draw()
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        isAnimating = false
                        previousBitmap = null; previousEntry = null
                        animationProgress = 1f; saveCurrentIndex(); draw()
                    }
                })
                start()
            }
        }

        private fun decodeBitmap(uri: Uri): Bitmap? {
            return try {
                val wm = getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager
                val displayMetrics = android.util.DisplayMetrics()
                
                // より確実に物理サイズを取得するわよ！っ！
                @Suppress("DEPRECATION")
                val display = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    try { this@MyWallpaperService.display } catch (e: Exception) { wm.defaultDisplay }
                } else {
                    wm.defaultDisplay
                }
                
                display?.getRealMetrics(displayMetrics)
                
                var reqWidth = displayMetrics.widthPixels
                var reqHeight = displayMetrics.heightPixels
                
                // 万が一0だったら、フォールバックするわ（これ大事！）
                if (reqWidth <= 0 || reqHeight <= 0) {
                    val fallback = applicationContext.resources.displayMetrics
                    reqWidth = fallback.widthPixels
                    reqHeight = fallback.heightPixels
                }
                
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                
                if (options.outWidth <= 0 || options.outHeight <= 0) return null

                options.inSampleSize = calculateInSampleSize(options, reqWidth, reqHeight)
                options.inJustDecodeBounds = false
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            } catch (e: Exception) { 
                android.util.Log.e("MyWallpaperService", "decodeBitmap failed", e)
                null 
            }
        }

        private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
            val (height: Int, width: Int) = options.outHeight to options.outWidth
            var inSampleSize = 1
            if (height > reqHeight || width > reqWidth) {
                val halfHeight: Int = height / 2; val halfWidth: Int = width / 2
                while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) inSampleSize *= 2
            }
            return inSampleSize
        }

        private fun loadAndSetCurrentBitmap(entry: ImageEntry, onReady: (() -> Unit)? = null) {
            isLoading = true
            engineScope.launch(Dispatchers.IO) {
                val bmp = decodeBitmap(entry.displayUri)
                withContext(Dispatchers.Main) {
                    isLoading = false
                    // 読み込み中に隠れていたら捨てて、再表示に読み直す。
                    if (!engineVisible) {
                        needsReload = true
                        return@withContext
                    }
                    if (bmp != null) { currentBitmap = bmp; currentEntry = entry; onReady?.invoke() }
                }
            }
        }

        private fun prepareCrossfade(nextEntry: ImageEntry, onReady: (Bitmap) -> Unit) {
            isLoading = true
            engineScope.launch(Dispatchers.IO) {
                val nextBitmap = decodeBitmap(nextEntry.displayUri)
                withContext(Dispatchers.Main) {
                    isLoading = false
                    if (!engineVisible) {
                        needsReload = true
                        return@withContext
                    }
                    if (nextBitmap != null) onReady(nextBitmap)
                }
            }
        }

        private fun startCrossfadeToNextImage() {
            val activeSet = resolveActiveSet()
            if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.THREE_JS) {
                advanceRandomThreeJsWork(activeSet)
                return
            }
            if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.MUSIC) {
                MusicPlayerController.next(applicationContext)
                return
            }

            if (isAnimating || isLoading) return
            if (!loadActiveAlbumAndIndex() || imageEntries.isEmpty()) return
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val isShuffle = settingsPrefs.getBoolean("shuffle_images", false)
            val nextIndex = if (isShuffle && imageEntries.size > 1) {
                var randomIndex = (0 until imageEntries.size).random()
                while (randomIndex == currentImageIndex) randomIndex = (0 until imageEntries.size).random()
                randomIndex
            } else (currentImageIndex + 1) % imageEntries.size
            val nextEntry = imageEntries[nextIndex]
            prepareCrossfade(nextEntry) { nextBitmap ->
                previousBitmap = currentBitmap; previousEntry = currentEntry
                currentBitmap = nextBitmap; currentEntry = nextEntry; currentImageIndex = nextIndex
                startAnimator()
            }
        }

        private fun startCrossfadeToNextAlbum() {
            if (isAnimating || isLoading) return
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val currentSetName = getActiveSetName(settingsPrefs) ?: return
            DataManager.loadData(this@MyWallpaperService)
            val isChatActive = settingsPrefs.getBoolean("is_chat_active", false)
            val activeSets = getFilteredActiveSets(isChatActive)
            if (activeSets.isEmpty()) return
            val currentIndex = activeSets.indexOfFirst { it.name == currentSetName }
            val nextSet = if (currentIndex == -1 || currentIndex == activeSets.size - 1) activeSets[0] else activeSets[currentIndex + 1]
            switchToTargetSet(nextSet)
        }

        private fun startCrossfadeToSpecificAlbum(setName: String) {
            if (isAnimating || isLoading) return
            DataManager.loadData(this@MyWallpaperService)
            val set = DataManager.imageSetList.find { it.name == setName } ?: return
            switchToTargetSet(set)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            engineVisible = visible
            if (visible) {
                cancelBackgroundPurge()
                homeTouchState = HomeTouchState.ACTIVE
                val missingFrame = when (activeSourceKind) {
                    WallpaperSourceKind.THREE_JS -> threeJsDriver?.currentFrame() == null
                    WallpaperSourceKind.MUSIC -> musicStateJob?.isActive != true
                    WallpaperSourceKind.IMAGES -> currentBitmap == null
                }
                if (activeSourceKind == WallpaperSourceKind.MUSIC) {
                    val km = getSystemService(android.app.KeyguardManager::class.java)
                    if (km?.isKeyguardLocked == true) {
                        lockMorphAnimator?.cancel()
                        lockMorphAnimator = null
                        lockMorphProgress = 1f
                    } else if (lockMorphProgress > 0.001f) {
                        startLockToHomeMorph()
                    }
                }
                if (needsReload || missingFrame) {
                    reloadCurrent()
                } else {
                    if (activeSourceKind == WallpaperSourceKind.THREE_JS) {
                        resetHomeIdleTimer()
                    }
                    if (needsMusicAnimationLoop()) {
                        scheduleMusicVizFrame()
                    }
                    draw()
                }
            } else {
                goQuiet()
            }
        }

        /** 非表示になった。アニメーションとコールバックを止め、ビットマップも手放す。 */
        private fun goQuiet() {
            animator?.cancel()
            animator = null
            textAnimator?.cancel()
            textAnimator = null
            resetThreeFadeToWaiting()
            cancelHomeIdleTimer()
            clearToolFinder()
            threeJsDriver?.pause()
            stopMusicObserver()
            musicRenderer.release()
            applyBackgroundPower()
            tapHandler.removeCallbacksAndMessages(null)
            textHandler.removeCallbacksAndMessages(null)
            holdRunnable = null
            longPressRunnable = null
            isAnimating = false
            showTextProgress = 0f
            tapCount = 0
            lastTapTime = 0L
            downX = 0f
            downY = 0f
            downTime = 0L
            previousBitmap = null
            previousEntry = null
            currentBitmap = null
            needsReload = true
        }

        private fun ensureDataLoadedAsync(onLoaded: () -> Unit) {
            if (DataManager.isLoaded) {
                onLoaded()
                return
            }
            if (asyncDataLoadJob?.isActive == true) {
                return
            }
            asyncDataLoadJob = engineScope.launch(Dispatchers.IO) {
                DataManager.loadData(applicationContext)
                withContext(Dispatchers.Main) {
                    onLoaded()
                }
            }
        }

        private fun reloadCurrent() {
            needsReload = false
            if (!engineVisible) {
                needsReload = true
                return
            }
            if (!DataManager.isLoaded) {
                draw(DrawForceMode.ALWAYS)
                ensureDataLoadedAsync {
                    if (engineVisible) {
                        reloadCurrent()
                    } else {
                        needsReload = true
                    }
                }
                return
            }
            val activeSet = resolveActiveSet()
            if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.THREE_JS) {
                stopMusicObserver()
                activateThreeJsSet(activeSet)
                return
            }
            if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.MUSIC) {
                activateMusicSet()
                return
            }
            stopMusicObserver()
            teardownThreeJsDriver()
            activeSourceKind = WallpaperSourceKind.IMAGES
            if (loadActiveAlbumAndIndex() && imageEntries.isNotEmpty()) {
                currentImageIndex = currentImageIndex.coerceIn(0, imageEntries.size - 1)
                val entry = imageEntries[currentImageIndex]
                currentEntry = entry
                loadAndSetCurrentBitmap(entry) { draw() }
            }
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            if (!DataManager.isLoaded) {
                // ライブ壁紙プレビューのぐるぐる待機を防ぐため、先に1フレーム描画してデータ読込はIOへ逃がす
                draw(DrawForceMode.ALWAYS)
                ensureDataLoadedAsync {
                    if (engineVisible) {
                        reloadCurrent()
                    } else {
                        needsReload = true
                    }
                }
                return
            }
            val activeSet = resolveActiveSet()
            if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.THREE_JS) {
                activeSourceKind = WallpaperSourceKind.THREE_JS
                if (engineVisible) {
                    activateThreeJsSet(activeSet)
                    showSetNameText()
                } else {
                    needsReload = true
                }
                return
            }
            if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.MUSIC) {
                activeSourceKind = WallpaperSourceKind.MUSIC
                if (engineVisible) {
                    activateMusicSet()
                    showSetNameText()
                } else {
                    needsReload = true
                }
                return
            }
            if (loadActiveAlbumAndIndex() && imageEntries.isNotEmpty()) {
                val entry = imageEntries[currentImageIndex]
                currentEntry = entry
                loadAndSetCurrentBitmap(entry) { showSetNameText(); draw() }
            } else draw()
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            if (engineVisible && activeSourceKind == WallpaperSourceKind.THREE_JS) {
                threeJsDriver?.onSurfaceResize(width, height)
            }
        }

        private fun draw(forceMode: DrawForceMode = DrawForceMode.VISIBLE_ONLY) {
            if (!engineVisible && forceMode == DrawForceMode.VISIBLE_ONLY) {
                return
            }
            val canvas: Canvas = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) surfaceHolder.lockHardwareCanvas() else surfaceHolder.lockCanvas()
            } catch (e: Exception) { null } ?: return
            try {
                canvas.drawColor(Color.BLACK)
                if (activeSourceKind == WallpaperSourceKind.THREE_JS) {
                    drawThreeJsFrame(canvas)
                } else if (activeSourceKind == WallpaperSourceKind.MUSIC) {
                    val homeLayout = MusicWallpaperLayoutStore.activeLayout.value
                    val lockLayout = MusicWallpaperLayoutStore.activeLockLayout.value
                    val effectiveLayout = MusicWallpaperLayout.lerp(homeLayout, lockLayout, lockMorphProgress)
                    val isMorphing = lockMorphProgress > 0.001f && lockMorphProgress < 0.999f
                    musicRenderer.draw(
                        canvas = canvas,
                        state = MusicPlayerController.state.value,
                        library = MusicLibraryStore.snapshot.value,
                        layout = effectiveLayout,
                        visualizerBands = musicVizBands,
                        renderMode = if (isMorphing) RenderCacheMode.DIRECT else RenderCacheMode.CACHED
                    )
                } else if (isAnimating && previousBitmap != null && currentBitmap != null) {
                    val progress = animationProgress.coerceIn(0f, 1f)
                    val prevBitmap = previousBitmap!!; val currBitmap = currentBitmap!!
                    val prevSrc = calculateSrcRect(prevBitmap, previousEntry, canvas.width, canvas.height); val prevDest = Rect(0, 0, canvas.width, canvas.height)
                    calculateDestRect(prevSrc, canvas, prevDest)
                    val currSrc = calculateSrcRect(currBitmap, currentEntry, canvas.width, canvas.height); val currDest = Rect(0, 0, canvas.width, canvas.height)
                    calculateDestRect(currSrc, canvas, currDest)
                    prevPaint.alpha = 255; canvas.drawBitmap(prevBitmap, prevSrc, prevDest, prevPaint)
                    val currAlpha = (progress * 255).toInt().coerceIn(0, 255)
                    currPaint.alpha = currAlpha; canvas.drawBitmap(currBitmap, currSrc, currDest, currPaint)
                } else {
                    currentBitmap?.let {
                        val src = calculateSrcRect(it, currentEntry, canvas.width, canvas.height); val dest = Rect(0, 0, canvas.width, canvas.height)
                        calculateDestRect(src, canvas, dest); currPaint.alpha = 255; canvas.drawBitmap(it, src, dest, currPaint)
                    }
                }
                if (showTextProgress > 0f && cachedSetLabelText.isNotEmpty()) {
                    textPaint.alpha = (showTextProgress * 255).toInt().coerceIn(0, 255)
                    val x = canvas.width / 2f
                    val density = applicationContext.resources.displayMetrics.density
                    val y = canvas.height - (18f * density)
                    canvas.drawText(cachedSetLabelText, x, y, textPaint)
                }
                toolFinder?.draw(canvas)
            } finally { surfaceHolder.unlockCanvasAndPost(canvas) }
        }

        private fun calculateSrcRect(bitmap: Bitmap, entry: ImageEntry?, canvasWidth: Int = 0, canvasHeight: Int = 0): Rect {
            val bmpW = bitmap.width
            val bmpH = bitmap.height
            val crop = entry?.cropRect ?: return Rect(0, 0, bmpW, bmpH)
            if (bmpW <= 0 || bmpH <= 0) return Rect(0, 0, bmpW, bmpH)

            var left = (crop.left * bmpW).roundToInt().coerceIn(0, bmpW)
            var top = (crop.top * bmpH).roundToInt().coerceIn(0, bmpH)
            var right = (crop.right * bmpW).roundToInt().coerceIn(left, bmpW)
            var bottom = (crop.bottom * bmpH).roundToInt().coerceIn(top, bmpH)
            val cropW = right - left
            val cropH = bottom - top
            if (cropW <= 0 || cropH <= 0) return Rect(0, 0, bmpW, bmpH)

            // 別アスペクト比端末（例: 縦長スマホで作った cropRect をタブレットで表示）での過剰ズームを防ぐため、
            // 中心を維持したまま現在キャンバス比まで元画像の範囲内で切り出し領域を広げる
            if (canvasWidth > 0 && canvasHeight > 0) {
                val srcRatio = cropW.toFloat() / cropH.toFloat()
                val canvasRatio = canvasWidth.toFloat() / canvasHeight.toFloat()
                if (srcRatio < canvasRatio * 0.98f) {
                    val targetW = (cropH * canvasRatio).roundToInt().coerceAtMost(bmpW)
                    val centerX = (left + right) / 2f
                    var newLeft = (centerX - targetW / 2f).roundToInt()
                    var newRight = newLeft + targetW
                    if (newLeft < 0) {
                        newLeft = 0
                        newRight = targetW.coerceAtMost(bmpW)
                    } else if (newRight > bmpW) {
                        newRight = bmpW
                        newLeft = (bmpW - targetW).coerceAtLeast(0)
                    }
                    left = newLeft
                    right = newRight
                } else if (srcRatio > canvasRatio * 1.02f) {
                    val targetH = (cropW / canvasRatio).roundToInt().coerceAtMost(bmpH)
                    val centerY = (top + bottom) / 2f
                    var newTop = (centerY - targetH / 2f).roundToInt()
                    var newBottom = newTop + targetH
                    if (newTop < 0) {
                        newTop = 0
                        newBottom = targetH.coerceAtMost(bmpH)
                    } else if (newBottom > bmpH) {
                        newBottom = bmpH
                        newTop = (bmpH - targetH).coerceAtLeast(0)
                    }
                    top = newTop
                    bottom = newBottom
                }
            }
            return Rect(left, top, right, bottom)
        }

        private fun calculateDestRect(srcRect: Rect, canvas: Canvas, outRect: Rect) {
            val srcWidth = srcRect.width().toFloat(); val srcHeight = srcRect.height().toFloat()
            if (srcWidth <= 0 || srcHeight <= 0) return
            val srcRatio = srcWidth / srcHeight; val canvasRatio = canvas.width.toFloat() / canvas.height.toFloat()
            if (srcRatio > canvasRatio) { val width = (canvas.height * srcRatio).toInt(); val left = (canvas.width - width) / 2; outRect.set(left, 0, left + width, canvas.height) }
            else { val height = (canvas.width / srcRatio).toInt(); val top = (canvas.height - height) / 2; outRect.set(0, top, canvas.width, top + height) }
        }

        private fun ensureThreeJsDriver(): ThreeJsWallpaperDriver {
            val existing = threeJsDriver
            if (existing != null) {
                return existing
            }
            val created = ThreeJsWallpaperDriver(this@MyWallpaperService) { onThreeFrameReady() }
            threeJsDriver = created
            return created
        }

        private fun teardownThreeJsDriver() {
            cancelBackgroundPurge()
            cancelHomeIdleTimer()
            resetThreeFadeToWaiting()
            threeJsDriver?.stop()
            threeJsDriver = null
        }

        private fun resolveActiveSet(): ImageSet? {
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val activeSetName = getActiveSetName(settingsPrefs) ?: return null
            DataManager.loadData(this@MyWallpaperService)
            return DataManager.imageSetList.find { it.name == activeSetName }
        }

        private fun surfaceDimensions(): Pair<Int, Int> {
            val frame = surfaceHolder.surfaceFrame
            val metrics = applicationContext.resources.displayMetrics
            val width = frame.width().takeIf { it > 0 } ?: metrics.widthPixels
            val height = frame.height().takeIf { it > 0 } ?: metrics.heightPixels
            return width to height
        }

        private fun activateThreeJsSet(set: ImageSet) {
            val loadTransition = ThreeJsPolicy.resolveLoadTransition(currentThreeDisplayState())
            if (loadTransition == ThreeJsLoadTransition.FADE_FROM_BLACK) {
                prepareThreeFadeFromBlack()
            } else {
                completeThreeFadeOpaque()
            }

            cancelBackgroundPurge()
            homeTouchState = HomeTouchState.ACTIVE
            animator?.cancel()
            isAnimating = false
            previousBitmap = null
            previousEntry = null
            currentBitmap = null
            currentEntry = null
            activeSourceKind = WallpaperSourceKind.THREE_JS

            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val prefKey = ThreeJsPolicy.prefKeyForAlbum(set.name)
            val storedId = settingsPrefs.getString(prefKey, null)
            val registeredWorks = ThreeJsWorkStore.loadWorks(applicationContext)
            val work = ThreeJsWorkStore.findWork(applicationContext, storedId)
                ?: ThreeJsPolicy.pickNextRandomWork(registeredWorks, null)
                ?: return

            if (storedId != work.id) {
                settingsPrefs.edit().putString(prefKey, work.id).apply()
            }

            val (width, height) = surfaceDimensions()
            val plan = currentThreePlan()
            ensureThreeJsDriver().showWork(work.id, width, height, plan)
            resetHomeIdleTimer()
            draw()
        }

        private fun advanceRandomThreeJsWork(set: ImageSet) {
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val prefKey = ThreeJsPolicy.prefKeyForAlbum(set.name)
            val currentId = threeJsDriver?.currentWorkId()
                ?: settingsPrefs.getString(prefKey, null)
            val registeredWorks = ThreeJsWorkStore.loadWorks(applicationContext)
            val nextWork = ThreeJsPolicy.pickNextRandomWork(
                registeredWorks,
                currentId
            ) ?: return

            completeThreeFadeOpaque()
            cancelBackgroundPurge()
            homeTouchState = HomeTouchState.ACTIVE
            activeSourceKind = WallpaperSourceKind.THREE_JS
            settingsPrefs.edit().putString(prefKey, nextWork.id).apply()
            val (width, height) = surfaceDimensions()
            val plan = currentThreePlan()
            ensureThreeJsDriver().showWork(nextWork.id, width, height, plan)
            resetHomeIdleTimer()
            showSetNameText()
        }

        private fun syncActiveWallpaper(transition: SyncTransition) {
            val activeSet = resolveActiveSet()
            if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.THREE_JS) {
                stopMusicObserver()
                activateThreeJsSet(activeSet)
                return
            }
            if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.MUSIC) {
                activateMusicSet()
                return
            }

            stopMusicObserver()
            val outgoingThreeFrame = if (activeSourceKind == WallpaperSourceKind.THREE_JS) {
                snapshotFrameForCrossfade(threeJsDriver?.currentFrame())
            } else {
                null
            }
            teardownThreeJsDriver()
            activeSourceKind = WallpaperSourceKind.IMAGES

            if (!loadActiveAlbumAndIndex() || imageEntries.isEmpty()) {
                draw()
                return
            }

            currentImageIndex = currentImageIndex.coerceIn(0, imageEntries.size - 1)
            val entry = imageEntries[currentImageIndex]
            val baseline = outgoingThreeFrame ?: currentBitmap

            if (entry.uri != currentEntry?.uri || currentBitmap == null) {
                if (transition == SyncTransition.CROSSFADE && baseline != null) {
                    prepareCrossfade(entry) { nextBitmap ->
                        previousBitmap = baseline
                        previousEntry = if (outgoingThreeFrame != null) {
                            null
                        } else {
                            currentEntry
                        }
                        currentBitmap = nextBitmap
                        currentEntry = entry
                        startAnimator()
                    }
                } else {
                    loadAndSetCurrentBitmap(entry) { draw() }
                }
            } else {
                currentEntry = entry
                draw()
            }
        }

        private fun switchToTargetSet(targetSet: ImageSet) {
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val isChatActive = settingsPrefs.getBoolean("is_chat_active", false)
            val keyToSave = if (isChatActive) {
                "active_album_name_chat"
            } else {
                "active_album_name_homescreen"
            }

            if (targetSet.sourceKind == WallpaperSourceKind.THREE_JS) {
                val prefKey = ThreeJsPolicy.prefKeyForAlbum(targetSet.name)
                val prevId = settingsPrefs.getString(prefKey, null)
                val registeredWorks = ThreeJsWorkStore.loadWorks(applicationContext)
                val chosen = ThreeJsWorkStore.findWork(applicationContext, prevId)
                    ?: ThreeJsPolicy.pickNextRandomWork(registeredWorks, null)
                    ?: return

                settingsPrefs.edit()
                    .putString(keyToSave, targetSet.name)
                    .putString(prefKey, chosen.id)
                    .apply()

                val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                    setPackage(applicationContext.packageName)
                }
                applicationContext.sendBroadcast(intent)
                stopMusicObserver()
                activateThreeJsSet(targetSet)
                showSetNameText()
                return
            }

            if (targetSet.sourceKind == WallpaperSourceKind.MUSIC) {
                settingsPrefs.edit()
                    .putString(keyToSave, targetSet.name)
                    .apply()
                val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                    setPackage(applicationContext.packageName)
                }
                applicationContext.sendBroadcast(intent)
                activateMusicSet()
                showSetNameText()
                return
            }

            val newEntries = targetSet.filterImages(DataManager.allImages).filter { it.isActive }
            if (newEntries.isEmpty()) {
                return
            }

            val lastIndex = settingsPrefs.getInt("last_index_for_album_${targetSet.name}", 0)
            val nextImageIndex = lastIndex.coerceIn(0, newEntries.size - 1)
            val nextEntry = newEntries[nextImageIndex]
            val outgoingThreeFrame = if (activeSourceKind == WallpaperSourceKind.THREE_JS) {
                snapshotFrameForCrossfade(threeJsDriver?.currentFrame())
            } else {
                null
            }

            prepareCrossfade(nextEntry) { nextBitmap ->
                stopMusicObserver()
                teardownThreeJsDriver()
                activeSourceKind = WallpaperSourceKind.IMAGES

                val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                    setPackage(applicationContext.packageName)
                }
                settingsPrefs.edit()
                    .putString(keyToSave, targetSet.name)
                    .putInt("active_image_index", nextImageIndex)
                    .putInt("last_index_for_album_${targetSet.name}", nextImageIndex)
                    .apply()
                applicationContext.sendBroadcast(intent)

                previousBitmap = outgoingThreeFrame ?: currentBitmap
                previousEntry = if (outgoingThreeFrame != null) {
                    null
                } else {
                    currentEntry
                }
                imageEntries = newEntries.toMutableList()
                currentImageIndex = nextImageIndex
                currentEntry = nextEntry
                currentBitmap = nextBitmap
                startAnimator()
            }
        }

        private fun snapshotFrameForCrossfade(frame: Bitmap?): Bitmap? {
            if (frame == null || frame.isRecycled) {
                return null
            }
            return try {
                frame.copy(frame.config ?: Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            }
        }

        private fun drawThreeJsFrame(canvas: Canvas) {
            val frame = threeJsDriver?.currentFrame() ?: return
            if (frame.isRecycled) {
                return
            }

            val alpha = if (threeFadePhase == ThreeJsFadePhase.OPAQUE) {
                FULL_PAINT_ALPHA
            } else {
                (threeFadeAlpha * FULL_PAINT_ALPHA).roundToInt().coerceIn(0, FULL_PAINT_ALPHA)
            }
            if (alpha <= 0) {
                return
            }

            val drawableFrame = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                frame.config == Bitmap.Config.HARDWARE &&
                !canvas.isHardwareAccelerated
            ) {
                try {
                    frame.copy(Bitmap.Config.ARGB_8888, false)
                } catch (_: Throwable) {
                    null
                }
            } else {
                frame
            } ?: return

            val src = Rect(0, 0, drawableFrame.width, drawableFrame.height)
            val dest = Rect(0, 0, canvas.width, canvas.height)
            calculateDestRect(src, canvas, dest)
            currPaint.alpha = alpha
            canvas.drawBitmap(drawableFrame, src, dest, currPaint)
        }

        private fun currentThreeDisplayState(): ThreeJsDisplayState {
            val frame = threeJsDriver?.currentFrame()
            if (
                activeSourceKind == WallpaperSourceKind.THREE_JS &&
                frame != null &&
                !frame.isRecycled
            ) {
                return ThreeJsDisplayState.SHOWING_FRAME
            }
            return ThreeJsDisplayState.NOT_SHOWING
        }

        private fun currentThreePlan(): EffectiveThreeJsPowerPlan {
            return ThreeJsPowerStore.resolvePlan(applicationContext, homeTouchState)
        }

        private fun prepareThreeFadeFromBlack() {
            if (threeFadePhase == ThreeJsFadePhase.FADING_IN) {
                return
            }
            threeFadeAnimator?.cancel()
            threeFadeAnimator = null
            threeFadePhase = ThreeJsFadePhase.WAITING_FIRST_FRAME
            threeFadeAlpha = 0f
        }

        private fun completeThreeFadeOpaque() {
            threeFadeAnimator?.cancel()
            threeFadeAnimator = null
            threeFadePhase = ThreeJsFadePhase.OPAQUE
            threeFadeAlpha = 1f
        }

        private fun resetThreeFadeToWaiting() {
            threeFadeAnimator?.cancel()
            threeFadeAnimator = null
            threeFadePhase = ThreeJsFadePhase.WAITING_FIRST_FRAME
            threeFadeAlpha = 0f
        }

        private fun onThreeFrameReady() {
            if (!engineVisible) {
                return
            }
            if (
                threeFadePhase == ThreeJsFadePhase.WAITING_FIRST_FRAME &&
                threeJsDriver?.currentFrame() != null
            ) {
                startThreeFadeIn()
                return
            }
            draw()
        }

        private fun startThreeFadeIn() {
            threeFadeAnimator?.cancel()
            threeFadePhase = ThreeJsFadePhase.FADING_IN
            threeFadeAlpha = 0f
            draw()
            threeFadeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ThreeJsPolicy.INITIAL_FADE_MS
                interpolator = DecelerateInterpolator()
                addUpdateListener { anim ->
                    threeFadeAlpha = anim.animatedValue as Float
                    draw()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (threeFadePhase == ThreeJsFadePhase.FADING_IN) {
                            threeFadePhase = ThreeJsFadePhase.OPAQUE
                            threeFadeAlpha = 1f
                            draw()
                        }
                    }
                })
                start()
            }
        }

        private fun applyBackgroundPower() {
            if (threeJsDriver == null) {
                return
            }
            cancelBackgroundPurge()
            val plan = ThreeJsPowerStore.resolvePlan(applicationContext, HomeTouchState.ACTIVE)
            when (plan.backgroundMode) {
                ThreeJsBackgroundMode.PAUSE_KEEP_WARM -> {
                    threeJsDriver?.pause()
                    if (plan.idlePurgeDelayMs > 0L) {
                        scheduleBackgroundPurge(plan.idlePurgeDelayMs)
                    }
                }
                ThreeJsBackgroundMode.PAUSE_PURGE_SCENE -> {
                    threeJsDriver?.pauseAndPurgeScene()
                    if (plan.idlePurgeDelayMs > 0L) {
                        scheduleBackgroundPurge(plan.idlePurgeDelayMs)
                    }
                }
                ThreeJsBackgroundMode.DEEP_STOP_PURGE_ALL -> {
                    threeJsDriver?.pause()
                    scheduleBackgroundPurge(ThreeJsPowerPolicy.DEEP_STOP_SETTLE_MS)
                }
            }
        }

        private fun scheduleBackgroundPurge(delayMs: Long) {
            cancelBackgroundPurge()
            val task = Runnable {
                bgPurgeRunnable = null
                if (engineVisible) {
                    return@Runnable
                }
                purgeThreeJsFully()
            }
            bgPurgeRunnable = task
            powerHandler.postDelayed(task, delayMs)
        }

        private fun cancelBackgroundPurge() {
            bgPurgeRunnable?.let { powerHandler.removeCallbacks(it) }
            bgPurgeRunnable = null
        }

        private fun purgeThreeJsFully() {
            cancelBackgroundPurge()
            cancelHomeIdleTimer()
            resetThreeFadeToWaiting()
            threeJsDriver?.stopAndPurgeCaches()
            threeJsDriver = null
        }

        private fun onHomeSurfaceTouched() {
            if (activeSourceKind != WallpaperSourceKind.THREE_JS) {
                return
            }
            if (homeTouchState == HomeTouchState.IDLE_TIMEOUT) {
                homeTouchState = HomeTouchState.ACTIVE
                val plan = currentThreePlan()
                threeJsDriver?.resumeFromHomeIdle(plan)
            }
            resetHomeIdleTimer()
        }

        private fun resetHomeIdleTimer() {
            cancelHomeIdleTimer()
            if (!engineVisible || activeSourceKind != WallpaperSourceKind.THREE_JS) {
                return
            }
            val plan = currentThreePlan()
            val timeoutMs = plan.homeIdleMode.timeoutMs
            if (timeoutMs <= 0L) {
                return
            }
            val task = Runnable {
                homeIdleRunnable = null
                onHomeIdleTimeout()
            }
            homeIdleRunnable = task
            powerHandler.postDelayed(task, timeoutMs)
        }

        private fun cancelHomeIdleTimer() {
            homeIdleRunnable?.let { powerHandler.removeCallbacks(it) }
            homeIdleRunnable = null
        }

        private fun onHomeIdleTimeout() {
            if (!engineVisible || activeSourceKind != WallpaperSourceKind.THREE_JS) {
                return
            }
            homeTouchState = HomeTouchState.IDLE_TIMEOUT
            val plan = currentThreePlan()
            if (plan.loopMode == LoopExecutionMode.SINGLE_FRAME_FREEZE) {
                threeJsDriver?.freezeOnHome()
                return
            }
            val (width, height) = surfaceDimensions()
            threeJsDriver?.applyPowerPlan(plan, width, height)
        }

        private fun onPowerEnvironmentChanged() {
            if (!engineVisible) {
                needsReload = true
                if (threeJsDriver != null) {
                    applyBackgroundPower()
                }
                return
            }
            if (activeSourceKind != WallpaperSourceKind.THREE_JS) {
                return
            }
            homeTouchState = HomeTouchState.ACTIVE
            val plan = currentThreePlan()
            val (width, height) = surfaceDimensions()
            threeJsDriver?.applyPowerPlan(plan, width, height)
            resetHomeIdleTimer()
        }

        private fun onManualThreePurge() {
            purgeThreeJsFully()
            if (!engineVisible) {
                needsReload = true
                return
            }
            if (activeSourceKind == WallpaperSourceKind.THREE_JS) {
                val activeSet = resolveActiveSet()
                if (activeSet != null && activeSet.sourceKind == WallpaperSourceKind.THREE_JS) {
                    activateThreeJsSet(activeSet)
                }
            }
        }

        private fun onScreenTurnedOff() {
            val plan = ThreeJsPowerStore.resolvePlan(applicationContext, HomeTouchState.ACTIVE)
            val shouldPurge =
                plan.screenOffPolicy == ThreeJsScreenOffPolicy.IMMEDIATE_DEEP_STOP ||
                    plan.backgroundMode == ThreeJsBackgroundMode.DEEP_STOP_PURGE_ALL
            if (shouldPurge && threeJsDriver != null) {
                purgeThreeJsFully()
                needsReload = true
            }
        }

        private fun registerThermalWatcher() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return
            }
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val listener = PowerManager.OnThermalStatusChangedListener {
                powerHandler.post { onPowerEnvironmentChanged() }
            }
            runCatching {
                pm.addThermalStatusListener(listener)
                thermalListener = listener
            }
        }

        private fun activateMusicSet() {
            teardownThreeJsDriver()
            activeSourceKind = WallpaperSourceKind.MUSIC
            MusicLibraryStore.ensureLoaded(applicationContext)
            MusicWallpaperLayoutStore.ensureLoaded(applicationContext)
            MusicTapSoundPlayer.preload(applicationContext)
            if (musicStateJob?.isActive != true) {
                musicStateJob = engineScope.launch {
                    launch {
                        MusicPlayerController.state.collect {
                            if (engineVisible && activeSourceKind == WallpaperSourceKind.MUSIC) {
                                draw()
                            }
                        }
                    }
                    launch {
                        MusicLibraryStore.snapshot.collect {
                            if (engineVisible && activeSourceKind == WallpaperSourceKind.MUSIC) {
                                draw()
                            }
                        }
                    }
                    launch {
                        MusicWallpaperLayoutStore.activeLayout.collect {
                            if (engineVisible && activeSourceKind == WallpaperSourceKind.MUSIC) {
                                draw()
                                if (needsMusicAnimationLoop()) {
                                    scheduleMusicVizFrame()
                                }
                            }
                        }
                    }
                    launch {
                        MusicWallpaperLayoutStore.activeLockLayout.collect {
                            if (engineVisible && activeSourceKind == WallpaperSourceKind.MUSIC) {
                                draw()
                                if (needsMusicAnimationLoop()) {
                                    scheduleMusicVizFrame()
                                }
                            }
                        }
                    }
                    launch {
                        MusicWallpaperLayoutStore.unlockEvents.collect {
                            if (activeSourceKind == WallpaperSourceKind.MUSIC) {
                                startLockToHomeMorph()
                            }
                        }
                    }
                    launch {
                        MusicAudioVisualizer.active.collect { isActive ->
                            if (isActive &&
                                engineVisible &&
                                activeSourceKind == WallpaperSourceKind.MUSIC &&
                                MusicWallpaperLayoutStore.activeLayout.value.showVisualizer
                            ) {
                                scheduleMusicVizFrame()
                            }
                        }
                    }
                }
            }
            if (needsMusicAnimationLoop()) {
                scheduleMusicVizFrame()
            }
            draw()
        }

        private fun isCurrentMusicLayoutFluid(): Boolean {
            val homeFluid = MusicWallpaperLayoutStore.activeLayout.value.backgroundStyle == MusicBackgroundStyle.FLUID_GRADIENT
            val lockFluid = MusicWallpaperLayoutStore.activeLockLayout.value.backgroundStyle == MusicBackgroundStyle.FLUID_GRADIENT
            return if (lockMorphProgress >= 0.5f) lockFluid else homeFluid
        }

        private fun needsMusicAnimationLoop(): Boolean {
            if (!engineVisible || activeSourceKind != WallpaperSourceKind.MUSIC) {
                return false
            }
            val vizActive = MusicWallpaperLayoutStore.activeLayout.value.showVisualizer &&
                MusicAudioVisualizer.isAnimating()
            return vizActive || isCurrentMusicLayoutFluid()
        }

        private fun scheduleMusicVizFrame() {
            if (musicVizScheduled) {
                return
            }
            musicVizScheduled = true
            android.view.Choreographer.getInstance().postFrameCallback(musicVizFrameCallback)
        }

        /**
         * 画面消灯時・点灯直前に Surface のフロントバッファ自体をロック画面レイアウトへ
         * 先行描画しておく。これにより次回の電源ON時にホーム画面レイアウトが一瞬映るのを防ぐ。
         */
        private fun prepareLockFrameForNextWake() {
            lockMorphAnimator?.cancel()
            lockMorphAnimator = null
            lockMorphProgress = 1f
            musicVizBands.fill(0f)
            if (surfaceHolder.surface?.isValid == true) {
                draw(DrawForceMode.FORCE)
            }
        }

        /** ロック解除時にロック画面レイアウト(1f)からホーム画面レイアウト(0f)へ滑らかにモーフィングする */
        private fun startLockToHomeMorph() {
            lockMorphAnimator?.cancel()
            val startVal = lockMorphProgress.coerceIn(0f, 1f)
            if (startVal <= 0.001f) {
                lockMorphProgress = 0f
                if (engineVisible) {
                    draw()
                }
                return
            }
            lockMorphAnimator = ValueAnimator.ofFloat(startVal, 0f).apply {
                duration = 500L
                interpolator = android.view.animation.PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
                addUpdateListener { anim ->
                    lockMorphProgress = anim.animatedValue as Float
                    if (engineVisible && activeSourceKind == WallpaperSourceKind.MUSIC) {
                        draw()
                        if (needsMusicAnimationLoop()) {
                            scheduleMusicVizFrame()
                        }
                    }
                }
                start()
            }
        }

        private fun stopMusicObserver() {
            lockMorphAnimator?.cancel()
            lockMorphAnimator = null
            musicStateJob?.cancel()
            musicStateJob = null
            if (musicVizScheduled) {
                musicVizScheduled = false
                android.view.Choreographer.getInstance().removeFrameCallback(musicVizFrameCallback)
            }
        }

        private fun isInstantDownMusicHit(hit: MusicWallpaperHit): Boolean {
            return hit == MusicWallpaperHit.PlayPause ||
                hit == MusicWallpaperHit.Previous ||
                hit == MusicWallpaperHit.Next ||
                hit is MusicWallpaperHit.Seek
        }

        private fun handleMusicTap(x: Float, y: Float): Boolean {
            val hit = musicRenderer.hitTest(x, y)
            if (isInstantDownMusicHit(hit)) {
                return false
            }
            return executeMusicHit(hit)
        }

        private fun executeMusicHit(hit: MusicWallpaperHit): Boolean {
            val layout = MusicWallpaperLayoutStore.activeLayout.value
            return when (hit) {
                MusicWallpaperHit.PlayPause -> {
                    MusicLibraryStore.ensureLoaded(applicationContext)
                    if (MusicPlayerController.state.value.currentTrack == null) {
                        val tracks = MusicLibraryStore.snapshot.value.tracks
                        if (tracks.isNotEmpty()) {
                            MusicPlayerController.playQueue(applicationContext, tracks, startIndex = 0)
                        }
                    } else {
                        MusicPlayerController.togglePlayPause(applicationContext)
                    }
                    MusicTapSoundPlayer.play(applicationContext, layout.effectiveSfx(MusicTapSound.KEYPRESS), layout.sfxVolume)
                    true
                }
                MusicWallpaperHit.Previous -> {
                    MusicPlayerController.previous(applicationContext)
                    MusicTapSoundPlayer.play(applicationContext, layout.effectiveSfx(MusicTapSound.KEYPRESS), layout.sfxVolume)
                    true
                }
                MusicWallpaperHit.Next -> {
                    MusicPlayerController.next(applicationContext)
                    MusicTapSoundPlayer.play(applicationContext, layout.effectiveSfx(MusicTapSound.KEYPRESS), layout.sfxVolume)
                    true
                }
                MusicWallpaperHit.CyclePlayMode -> {
                    MusicPlayerController.cyclePlayMode()
                    MusicTapSoundPlayer.play(applicationContext, layout.effectiveSfx(MusicTapSound.KEYPRESS), layout.sfxVolume)
                    true
                }
                MusicWallpaperHit.OpenQueue -> {
                    MusicTapSoundPlayer.play(applicationContext, layout.effectiveSfx(MusicTapSound.NOTES), layout.sfxVolume)
                    runCatching {
                        startActivity(MusicQueueSheetActivity.createIntent(applicationContext))
                    }
                    true
                }
                is MusicWallpaperHit.Seek -> {
                    val dur = MusicPlayerController.state.value.durationMs
                    if (dur > 0L) {
                        MusicPlayerController.seekTo((dur * hit.fraction).toLong())
                    }
                    true
                }
                MusicWallpaperHit.OpenColorPicker -> {
                    MusicTapSoundPlayer.play(applicationContext, layout.effectiveSfx(MusicTapSound.KEYPRESS), layout.sfxVolume)
                    MusicLibraryStore.ensureLoaded(applicationContext)
                    val track = MusicPlayerController.state.value.currentTrack
                        ?: MusicLibraryStore.snapshot.value.tracks.firstOrNull()
                    if (track != null) {
                        val intent = MusicBgColorPickerActivity.createIntent(applicationContext, track.id)
                        launchActivityFromWallpaper(intent, 140)
                    }
                    true
                }
                MusicWallpaperHit.None -> false
            }
        }

        private fun unregisterThermalWatcher() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return
            }
            val listener = thermalListener ?: return
            thermalListener = null
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            runCatching {
                pm.removeThermalStatusListener(listener)
            }
        }
    }
}

private enum class SyncTransition {
    IMMEDIATE,
    CROSSFADE
}

private enum class ToolFinderTarget {
    NONE,
    APP,
    CHAT,
    SECTION
}

private enum class ToolFinderSection(
    val iconRes: Int,
    val iconColorRes: Int,
    val navId: Int?
) {
    ALL_IMAGES(R.drawable.ic_home_all_images, R.color.home_all_images_icon, R.id.nav_all_images),
    IMAGE_SETS(R.drawable.ic_home_image_sets, R.color.home_image_sets_icon, R.id.nav_sets),
    TAGS(R.drawable.ic_home_tags, R.color.home_tags_icon, R.id.nav_tag_prompts),
    BUILDER(R.drawable.ic_home_builder, R.color.home_builder_icon, R.id.nav_builder),
    DIARY(R.drawable.ic_home_diary, R.color.home_diary_icon, null),
    SETTINGS(R.drawable.ic_home_settings, R.color.home_settings_icon, R.id.nav_settings)
}

private data class ToolFinderOption(
    val section: ToolFinderSection,
    val label: String,
    val angle: Float
)

private class ToolFinderOverlay(
    context: Context,
    touchX: Float,
    touchY: Float,
    surfaceWidth: Int
) {
    private val density = context.resources.displayMetrics.density
    private val scaledDensity = context.resources.displayMetrics.scaledDensity
    private fun dp(value: Float) = value * density

    private val baseRadius = dp(ToolFinderSpec.BASE_RADIUS_DP)
    private val centerHoleRadius = dp(ToolFinderSpec.CENTER_HOLE_RADIUS_DP)
    private val menuRadius = dp(ToolFinderSpec.MENU_RADIUS_DP)
    private val optionWidth = dp(ToolFinderSpec.OPTION_WIDTH_DP)
    private val optionHeight = dp(ToolFinderSpec.OPTION_HEIGHT_DP)
    private val optionPickRadius = dp(ToolFinderSpec.OPTION_PICK_RADIUS_DP)
    private val maxExtent = dp(ToolFinderSpec.MAX_EXTENT_DP)
    private val maxPickRadius = maxExtent
    private val appColor = Color.parseColor("#D0BCFF")
    private val chatColor = Color.parseColor("#A6F0E4")
    private val appPanelSelected = Color.parseColor("#704F378B")
    private val appPanelIdle = Color.parseColor("#263D2860")
    private val chatPanelSelected = Color.parseColor("#704A766D")
    private val chatPanelIdle = Color.parseColor("#26305A53")
    private val selectedAppArc = Color.parseColor("#FFD0BCFF")
    private val selectedChatArc = Color.parseColor("#FFA6F0E4")
    private val selectedLabel = Color.WHITE
    private val idleOptionLabel = Color.parseColor("#C4CCD7")

    val centerX = clampCenter(touchX, surfaceWidth.toFloat(), dp(ToolFinderSpec.HORIZONTAL_EXTENT_DP))
    val centerY = touchY

    var revealProgress = 0f
    var exitProgress = 0f
    var isClosing = false
        private set
    val isExpanded: Boolean
        get() = expanded

    private var expanded = false
    private var closingSweepFraction = 1f
    private var lastX = centerX
    private var lastY = centerY
    private var selectedTarget = ToolFinderTarget.NONE
    private var selectedSection: ToolFinderSection? = null

    // Fixed angles keep each tool in a predictable position.
    private val options = listOf(
        ToolFinderOption(ToolFinderSection.ALL_IMAGES, "全画像", ToolFinderSpec.OPTION_ANGLE_START),
        ToolFinderOption(ToolFinderSection.IMAGE_SETS, "セット", ToolFinderSpec.OPTION_ANGLE_START + ToolFinderSpec.OPTION_ANGLE_STEP),
        ToolFinderOption(ToolFinderSection.TAGS, "タグ", ToolFinderSpec.OPTION_ANGLE_START + ToolFinderSpec.OPTION_ANGLE_STEP * 2f),
        ToolFinderOption(ToolFinderSection.BUILDER, "生成", ToolFinderSpec.OPTION_ANGLE_START + ToolFinderSpec.OPTION_ANGLE_STEP * 3f),
        ToolFinderOption(ToolFinderSection.DIARY, "日記", ToolFinderSpec.OPTION_ANGLE_START + ToolFinderSpec.OPTION_ANGLE_STEP * 4f),
        ToolFinderOption(ToolFinderSection.SETTINGS, "設定", ToolFinderSpec.OPTION_ANGLE_START + ToolFinderSpec.OPTION_ANGLE_STEP * 5f)
    )

    private val optionIcons = options.associate { option ->
        option.section to ContextCompat.getDrawable(context, option.section.iconRes)
            ?.mutate()
            ?.apply { setTint(ContextCompat.getColor(context, option.section.iconColorRes)) }
    }
    private val appIcon = ContextCompat.getDrawable(context, HomeSection.VISUAL.iconRes)
        ?.mutate()
        ?.apply { setTint(appColor) }
    private val chatIcon = ContextCompat.getDrawable(context, R.drawable.ic_md3_smart_toy)
        ?.mutate()
        ?.apply { setTint(chatColor) }

    private val bounds = RectF()
    private val optionBounds = RectF()
    private val baseFill = paint(Paint.Style.FILL, Color.parseColor("#E51B202B"))
    private val baseOutline = paint(Paint.Style.STROKE, Color.parseColor("#80D0BCFF"), dp(1.2f))
    private val dividerPaint = paint(Paint.Style.STROKE, Color.parseColor("#55D0BCFF"), dp(1f))
    private val topFill = paint(Paint.Style.FILL, Color.parseColor("#263D2860"))
    private val bottomFill = paint(Paint.Style.FILL, Color.parseColor("#26305A53"))
    private val activeArc = paint(Paint.Style.STROKE, Color.WHITE, dp(3f))
    private val appText = textPaint(appColor, 13f)
    private val chatText = textPaint(chatColor, 13f)
    private val optionText = textPaint(Color.parseColor("#C4CCD7"), 9f)
    private val deadzoneFill = paint(Paint.Style.FILL, Color.parseColor("#F01A202B"))
    private val deadzoneOutline = paint(Paint.Style.STROKE, Color.parseColor("#75D0BCFF"), dp(1f))
    private val deadzoneDot = paint(Paint.Style.FILL, Color.parseColor("#FFD0BCFF"))
    private val archPaint = paint(Paint.Style.STROKE, Color.parseColor("#80A6F0E4"), dp(1f))
    private val guidePaint = paint(Paint.Style.STROKE, Color.parseColor("#5565C9C0"), dp(1f))
    private val optionFill = paint(Paint.Style.FILL, Color.parseColor("#E5232935"))
    private val optionOutline = paint(Paint.Style.STROKE, Color.parseColor("#667D8796"), dp(1f))
    private val selectedOptionFill = paint(Paint.Style.FILL, Color.parseColor("#F038485B"))
    private val selectedOptionOutline = paint(Paint.Style.STROKE, Color.parseColor("#E0A6F0E4"), dp(1.5f))
    private val optionGlow = paint(Paint.Style.FILL, Color.parseColor("#355CE1D8"))
    private val scannerColor = Color.parseColor("#E0A6F0E4")
    private val scannerPaint = paint(Paint.Style.STROKE, scannerColor, dp(2f))

    init {
        bounds.set(centerX - baseRadius, centerY - baseRadius, centerX + baseRadius, centerY + baseRadius)
        optionText.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        appText.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        chatText.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun update(x: Float, y: Float) {
        lastX = x
        lastY = y
        selectedSection = null

        val dx = x - centerX
        val dy = y - centerY
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (distance <= centerHoleRadius || distance > maxPickRadius) {
            selectedTarget = ToolFinderTarget.NONE
            return
        }

        if (!expanded) {
            selectedTarget = when {
                distance > baseRadius -> ToolFinderTarget.NONE
                dy < -centerHoleRadius -> ToolFinderTarget.APP
                dy > centerHoleRadius -> ToolFinderTarget.CHAT
                else -> ToolFinderTarget.NONE
            }
            return
        }

        if (distance <= baseRadius) {
            selectedTarget = when {
                dy < -centerHoleRadius -> ToolFinderTarget.APP
                dy > centerHoleRadius -> ToolFinderTarget.CHAT
                else -> ToolFinderTarget.NONE
            }
            return
        }
        if (dy < -centerHoleRadius && distance < optionPickRadius) {
            selectedTarget = ToolFinderTarget.APP
            return
        }
        if (dy >= -centerHoleRadius || distance < optionPickRadius) {
            selectedTarget = ToolFinderTarget.NONE
            return
        }

        val angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        val option = options.minByOrNull { abs(it.angle - angle) }
        if (option == null || abs(option.angle - angle) > ToolFinderSpec.MAX_OPTION_ANGLE_DELTA) {
            selectedTarget = ToolFinderTarget.NONE
            return
        }

        selectedTarget = ToolFinderTarget.SECTION
        selectedSection = option.section
    }

    fun isAppSelected(): Boolean = selectedTarget == ToolFinderTarget.APP

    fun expand(): Boolean {
        if (expanded || !isAppSelected() || isClosing) {
            return false
        }
        expanded = true
        update(lastX, lastY)
        return true
    }

    fun isChatSelected(): Boolean = selectedTarget == ToolFinderTarget.CHAT

    fun selectedSection(): ToolFinderSection? =
        selectedSection.takeIf { selectedTarget == ToolFinderTarget.SECTION }

    fun beginClosing() {
        closingSweepFraction = easeInOut(revealProgress)
        isClosing = true
    }

    fun draw(canvas: Canvas) {
        val sweepProgress = easeInOut(if (isClosing) exitProgress else revealProgress)
        val clipSave = canvas.save()
        if (isClosing || sweepProgress < 1f) {
            canvas.clipPath(revealPath(sweepProgress))
        }

        drawWheel(canvas)
        if (expanded) {
            drawExpandedTools(canvas)
        }
        drawCenterHole(canvas)
        drawScanner(canvas, sweepProgress)

        canvas.restoreToCount(clipSave)
    }

    private fun easeInOut(progress: Float): Float {
        val value = progress.coerceIn(0f, 1f)
        return value * value * (3f - 2f * value)
    }

    private fun drawWheel(canvas: Canvas) {
        val appSelected = selectedTarget == ToolFinderTarget.APP || selectedTarget == ToolFinderTarget.SECTION
        val chatSelected = selectedTarget == ToolFinderTarget.CHAT
        canvas.drawCircle(centerX, centerY, baseRadius, baseFill)

        topFill.color = if (appSelected) {
            appPanelSelected
        } else {
            appPanelIdle
        }
        bottomFill.color = if (chatSelected) {
            chatPanelSelected
        } else {
            chatPanelIdle
        }
        canvas.drawArc(bounds, 180f, 180f, true, topFill)
        canvas.drawArc(bounds, 0f, 180f, true, bottomFill)
        canvas.drawCircle(centerX, centerY, baseRadius, baseOutline)
        canvas.drawLine(centerX - baseRadius + dp(12f), centerY, centerX + baseRadius - dp(12f), centerY, dividerPaint)

        if (appSelected) {
            activeArc.color = selectedAppArc
            canvas.drawArc(bounds, 184f, 172f, false, activeArc)
        }
        if (chatSelected) {
            activeArc.color = selectedChatArc
            canvas.drawArc(bounds, 4f, 172f, false, activeArc)
        }

        drawIcon(canvas, appIcon, centerX, centerY - dp(61f), dp(if (appSelected) 30f else 26f))
        appText.color = if (appSelected) selectedLabel else appColor
        appText.textSize = scaledDensity * if (appSelected) 15f else 13f
        canvas.drawText("アプリ", centerX, centerY - dp(29f), appText)

        drawIcon(canvas, chatIcon, centerX, centerY + dp(51f), dp(if (chatSelected) 30f else 26f))
        chatText.color = if (chatSelected) selectedLabel else chatColor
        chatText.textSize = scaledDensity * if (chatSelected) 15f else 13f
        canvas.drawText("AIチャット", centerX, centerY + dp(88f), chatText)
    }

    private fun drawExpandedTools(canvas: Canvas) {
        val menuBounds = RectF(
            centerX - menuRadius,
            centerY - menuRadius,
            centerX + menuRadius,
            centerY + menuRadius
        )
        canvas.drawArc(
            menuBounds,
            ToolFinderSpec.OPTION_ANGLE_START,
            ToolFinderSpec.OPTION_ANGLE_STEP * (options.size - 1),
            false,
            archPaint
        )

        options.forEach { option ->
            val radians = Math.toRadians(option.angle.toDouble())
            val directionX = cos(radians).toFloat()
            val directionY = sin(radians).toFloat()
            val innerGuideRadius = baseRadius + dp(2f)
            val outerGuideRadius = menuRadius - optionHeight / 2f - dp(4f)
            canvas.drawLine(
                centerX + directionX * innerGuideRadius,
                centerY + directionY * innerGuideRadius,
                centerX + directionX * outerGuideRadius,
                centerY + directionY * outerGuideRadius,
                guidePaint
            )
            drawOption(canvas, option, centerX + directionX * menuRadius, centerY + directionY * menuRadius)
        }
    }

    private fun drawOption(canvas: Canvas, option: ToolFinderOption, x: Float, y: Float) {
        val selected = selectedTarget == ToolFinderTarget.SECTION && selectedSection == option.section
        val scale = if (selected) 1.1f else 1f
        canvas.save()
        canvas.scale(scale, scale, x, y)
        optionBounds.set(
            x - optionWidth / 2f,
            y - optionHeight / 2f,
            x + optionWidth / 2f,
            y + optionHeight / 2f
        )
        val radius = dp(16f)

        if (selected) {
            canvas.drawCircle(x, y, dp(35f), optionGlow)
            canvas.drawRoundRect(optionBounds, radius, radius, selectedOptionFill)
            canvas.drawRoundRect(optionBounds, radius, radius, selectedOptionOutline)
        } else {
            canvas.drawRoundRect(optionBounds, radius, radius, optionFill)
            canvas.drawRoundRect(optionBounds, radius, radius, optionOutline)
        }

        drawIcon(canvas, optionIcons[option.section], x, y - dp(7f), dp(21f))
        optionText.color = if (selected) selectedLabel else idleOptionLabel
        optionText.textSize = scaledDensity * if (selected) 9.5f else 9f
        canvas.drawText(option.label, x, y + dp(21f), optionText)
        canvas.restore()
    }

    private fun drawCenterHole(canvas: Canvas) {
        canvas.drawCircle(centerX, centerY, centerHoleRadius, deadzoneFill)
        canvas.drawCircle(centerX, centerY, centerHoleRadius, deadzoneOutline)
        canvas.drawCircle(centerX, centerY, dp(2f), deadzoneDot)
    }

    private fun drawScanner(canvas: Canvas, progress: Float) {
        val sweepFraction = if (isClosing) closingSweepFraction * (1f - progress) else progress
        scannerPaint.alpha = (Color.alpha(scannerColor) * sweepFraction).toInt().coerceIn(0, 255)
        val startAngle = if (isClosing) {
            ToolFinderSpec.REVEAL_START_ANGLE_DEGREES +
                ToolFinderSpec.FULL_CIRCLE_DEGREES * closingSweepFraction * progress
        } else {
            ToolFinderSpec.REVEAL_START_ANGLE_DEGREES
        }
        val sweepAngle = ToolFinderSpec.FULL_CIRCLE_DEGREES * sweepFraction
        val radius = if (expanded) menuRadius + dp(8f) else baseRadius + dp(8f)
        val scanBounds = RectF(centerX - radius, centerY - radius, centerX + radius, centerY + radius)
        canvas.drawArc(scanBounds, startAngle, sweepAngle, false, scannerPaint)
    }

    private fun revealPath(progress: Float): Path {
        val path = Path()
        val revealBounds = RectF(
            centerX - maxExtent,
            centerY - maxExtent,
            centerX + maxExtent,
            centerY + maxExtent
        )
        val startAngle = if (isClosing) {
            ToolFinderSpec.REVEAL_START_ANGLE_DEGREES +
                ToolFinderSpec.FULL_CIRCLE_DEGREES * closingSweepFraction * progress
        } else {
            ToolFinderSpec.REVEAL_START_ANGLE_DEGREES
        }
        val sweepFraction = if (isClosing) closingSweepFraction * (1f - progress) else progress
        val sweepAngle = ToolFinderSpec.FULL_CIRCLE_DEGREES * sweepFraction
        path.moveTo(centerX, centerY)
        path.arcTo(revealBounds, startAngle, sweepAngle, false)
        path.close()
        return path
    }

    private fun drawIcon(canvas: Canvas, drawable: Drawable?, x: Float, y: Float, size: Float) {
        if (drawable == null) {
            return
        }
        val halfSize = size / 2f
        drawable.setBounds(
            (x - halfSize).toInt(),
            (y - halfSize).toInt(),
            (x + halfSize).toInt(),
            (y + halfSize).toInt()
        )
        drawable.draw(canvas)
    }

    private fun clampCenter(position: Float, length: Float, extent: Float): Float {
        if (length <= extent * 2f) {
            return length / 2f
        }
        return position.coerceIn(extent, length - extent)
    }

    private fun paint(style: Paint.Style, color: Int, strokeWidth: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.style = style
            this.color = color
            this.strokeWidth = strokeWidth
        }

    private fun textPaint(color: Int, sizeSp: Float) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            textSize = scaledDensity * sizeSp
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        }
}
