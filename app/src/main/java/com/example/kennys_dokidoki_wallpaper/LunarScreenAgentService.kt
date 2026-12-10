package com.example.kennys_dokidoki_wallpaper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.abs

/**
 * LunarTerminal Screen Agent — 安全装置付き「画面閲覧・直接操作」ユーザー補助サービス。
 *
 * 安全設計（4重ガード）:
 * 1. どの画面を表示していても最前面に出るドラッグ可能な赤い「■ 停止」オーバーレイ（1タップで即時緊急停止）
 * 2. 画面オフ（電源ボタンによるロック）時の自動緊急停止
 * 3. 銀行・決済・パスワード管理・認証アプリおよびパスワード入力欄（isPassword）の自動ブロック
 * 4. デフォルト OFF（Terminal 画面で明示的に ON にした間だけ稼働）
 */
class LunarScreenAgentService : AccessibilityService() {

    companion object {
        @Volatile
        private var instance: LunarScreenAgentService? = null

        @Volatile
        var isServiceConnected: Boolean = false
            private set

        @Volatile
        var isArmed: Boolean = false
            private set

        @Volatile
        var emergencyStopped: Boolean = false
            private set

        @Volatile
        var lastActionSummary: String = "待機中"
            private set

        @Volatile
        var lastStateChangeListener: (() -> Unit)? = null

        // 銀行・決済・パスワード管理・認証など機密アプリを自動保護するキーワード
        private val SENSITIVE_PACKAGE_KEYWORDS = listOf(
            "bank", "mufg", "smbc", "mizuho", "jpbank", "rakuten.bank", "sbi",
            "paypay", "rakuten.pay", "dpayment", "aupay", "merpay", "wallet",
            "suica", "pasmo", "icoca", "felica", "osaifu", "nanaco", "waon", "edy",
            "1password", "bitwarden", "keepass", "lastpass", "dashlane", "enpass",
            "authenticator", "authy", "totp", "passkey", "keychain", "mynumber"
        )

        fun isAccessibilityEnabledInSettings(context: Context): Boolean {
            val expected = "${context.packageName}/${LunarScreenAgentService::class.java.name}"
            val expectedShort = "${context.packageName}/.${LunarScreenAgentService::class.java.simpleName}"
            val enabled = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull().orEmpty()
            return enabled.split(':').any {
                it.equals(expected, ignoreCase = true) || it.equals(expectedShort, ignoreCase = true)
            }
        }

        fun getActiveInstance(): LunarScreenAgentService? = instance

        fun isEmergencyStopped(): Boolean = emergencyStopped

        fun arm(): Boolean {
            val svc = instance ?: return false
            emergencyStopped = false
            isArmed = true
            lastActionSummary = "稼働中（どの画面からも赤い停止ボタンで即停止可能）"
            svc.showEmergencyStopOverlay()
            notifyStateChanged()
            return true
        }

        fun disarm(reason: String = "手動オフ") {
            isArmed = false
            lastActionSummary = "停止中（$reason）"
            instance?.removeEmergencyStopOverlay()
            notifyStateChanged()
        }

        fun emergencyStop(reason: String = "緊急停止ボタンが押されました") {
            isArmed = false
            emergencyStopped = true
            lastActionSummary = "緊急停止: $reason"
            instance?.let { svc ->
                svc.removeEmergencyStopOverlay()
                svc.vibrateShort()
                svc.postToast("画面操作を緊急停止しました")
            }
            notifyStateChanged()
        }

        private fun notifyStateChanged() {
            Handler(Looper.getMainLooper()).post {
                runCatching { lastStateChangeListener?.invoke() }
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var stopOverlayView: View? = null
    private var stopOverlayParams: WindowManager.LayoutParams? = null
    private var screenOffReceiverRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF && isArmed) {
                emergencyStop("画面オフにより自動停止")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isServiceConnected = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager

        if (!screenOffReceiverRegistered) {
            runCatching {
                ContextCompat.registerReceiver(
                    this,
                    screenOffReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                screenOffReceiverRegistered = true
            }
        }

        if (isArmed) {
            showEmergencyStopOverlay()
        }
        notifyStateChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 画面操作はコマンド駆動で実行するため、通常イベント時の重い処理は行わない
    }

    override fun onInterrupt() {
        if (isArmed) {
            emergencyStop("システム割り込みにより停止")
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupInternal()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupInternal()
        super.onDestroy()
    }

    private fun cleanupInternal() {
        removeEmergencyStopOverlay()
        if (screenOffReceiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            screenOffReceiverRegistered = false
        }
        isArmed = false
        isServiceConnected = false
        if (instance === this) {
            instance = null
        }
        notifyStateChanged()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun postToast(msg: String) {
        mainHandler.post {
            runCatching { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun vibrateShort() {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator != null && vibrator.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(90L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(90L)
                }
            }
        }
    }

    /**
     * どのアプリ・どの画面を表示していても最前面に出るドラッグ可能な緊急停止ボタン。
     * TYPE_ACCESSIBILITY_OVERLAY を使うため SYSTEM_ALERT_WINDOW 権限不要。
     */
    fun showEmergencyStopOverlay() {
        mainHandler.post {
            if (!isArmed || stopOverlayView != null) return@post
            val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: return@post
            windowManager = wm

            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(9), dp(14), dp(9))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(999).toFloat()
                    setColor(Color.parseColor("#E6D70022"))
                    setStroke(dp(2), Color.parseColor("#CCFFFFFF"))
                }
                elevation = dp(10).toFloat()
            }

            val icon = TextView(this).apply {
                text = "■"
                setTextColor(Color.WHITE)
                textSize = 12f
                setPadding(0, 0, dp(6), 0)
            }
            val label = TextView(this).apply {
                text = "停止"
                setTextColor(Color.WHITE)
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            pill.addView(icon)
            pill.addView(label)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(12)
                y = dp(110)
            }

            var downRawX = 0f
            var downRawY = 0f
            var startX = 0
            var startY = 0
            var moved = false
            val touchSlopPx = dp(10)

            pill.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = params.x
                        startY = params.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (downRawX - event.rawX).toInt() // Gravity.END なので左ドラッグで x 増加
                        val dy = (event.rawY - downRawY).toInt()
                        if (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx) {
                            moved = true
                        }
                        if (moved) {
                            params.x = (startX + dx).coerceAtLeast(0)
                            params.y = (startY + dy).coerceAtLeast(dp(24))
                            runCatching { wm.updateViewLayout(pill, params) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            emergencyStop("緊急停止ボタンをタップ")
                        }
                        true
                    }
                    else -> false
                }
            }

            runCatching {
                wm.addView(pill, params)
                stopOverlayView = pill
                stopOverlayParams = params
            }
        }
    }

    fun removeEmergencyStopOverlay() {
        mainHandler.post {
            val view = stopOverlayView ?: return@post
            stopOverlayView = null
            stopOverlayParams = null
            runCatching { windowManager?.removeView(view) }
        }
    }

    /**
     * 現在表示中の画面が機密保護対象（銀行・決済・パスワード入力欄など）かどうかを検査する。
     */
    fun checkScreenSafety(): Pair<Boolean, String?> {
        if (!isServiceConnected) return false to "ユーザー補助サービスが未接続です"
        if (emergencyStopped) return false to "緊急停止中です（Terminal 画面で再度オンにするまで操作できません）"
        if (!isArmed) return false to "画面操作モードがオフです（Terminal 画面でオンにしてください）"

        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()?.lowercase(Locale.US).orEmpty()
        if (pkg.isNotEmpty() && SENSITIVE_PACKAGE_KEYWORDS.any { pkg.contains(it) }) {
            return false to "機密保護対象アプリ（$pkg）のため自動ブロックしました"
        }
        if (root != null && containsPasswordField(root, 0)) {
            return false to "パスワード入力欄を検出したため安全保護により自動ブロックしました"
        }
        return true to null
    }

    private fun containsPasswordField(node: AccessibilityNodeInfo?, depth: Int): Boolean {
        if (node == null || depth > 14) return false
        if (node.isPassword) return true
        val count = node.childCount
        for (i in 0 until count) {
            val child = node.getChild(i) ?: continue
            val found = containsPasswordField(child, depth + 1)
            if (found) return true
        }
        return false
    }

    fun getDisplaySize(): Pair<Int, Int> {
        val dm: DisplayMetrics = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * 画面の UI ツリー情報を JSON で取得する。
     */
    fun dumpUiState(maxNodes: Int = 80): JSONObject {
        val (safe, err) = checkScreenSafety()
        if (!safe) {
            return JSONObject().put("ok", false).put("error", err ?: "安全ブロック")
        }

        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString().orEmpty()
        val (w, h) = getDisplaySize()
        val nodesArr = JSONArray()

        if (root != null) {
            val rect = Rect()
            fun walk(node: AccessibilityNodeInfo?, depth: Int) {
                if (node == null || depth > 18 || nodesArr.length() >= maxNodes) return
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val viewId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
                val clickable = node.isClickable
                val editable = node.isEditable
                val scrollable = node.isScrollable

                val interesting = text.isNotEmpty() || desc.isNotEmpty() || clickable || editable
                if (interesting && node.isVisibleToUser) {
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.width() > 2 && rect.height() > 2) {
                        val obj = JSONObject()
                            .put("idx", nodesArr.length())
                            .put("cx", rect.centerX())
                            .put("cy", rect.centerY())
                            .put("bounds", "${rect.left},${rect.top},${rect.right},${rect.bottom}")
                        if (text.isNotEmpty()) obj.put("text", text.take(120))
                        if (desc.isNotEmpty() && desc != text) obj.put("desc", desc.take(120))
                        if (viewId.isNotEmpty()) obj.put("id", viewId.take(64))
                        val cls = node.className?.toString()?.substringAfterLast('.').orEmpty()
                        if (cls.isNotEmpty()) obj.put("cls", cls)
                        if (clickable) obj.put("clickable", true)
                        if (editable) obj.put("editable", true)
                        if (scrollable) obj.put("scrollable", true)
                        if (node.isCheckable) obj.put("checked", node.isChecked)
                        nodesArr.put(obj)
                    }
                }
                val count = node.childCount
                for (i in 0 until count) {
                    if (nodesArr.length() >= maxNodes) break
                    walk(node.getChild(i), depth + 1)
                }
            }
            walk(root, 0)
        }

        lastActionSummary = "画面情報を取得 (${pkg.ifBlank { "unknown" }})"
        notifyStateChanged()

        return JSONObject()
            .put("ok", true)
            .put("package", pkg)
            .put("width", w)
            .put("height", h)
            .put("nodeCount", nodesArr.length())
            .put("nodes", nodesArr)
    }

    /**
     * Android 11+ 公式 API で現在の画面を JPEG キャプチャする。
     */
    suspend fun captureScreenshotJpeg(maxSide: Int = 960): Pair<ByteArray?, String?> {
        val (safe, err) = checkScreenSafety()
        if (!safe) return null to (err ?: "安全ブロック")

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return null to "ススクリーンショット取得には Android 11 以上が必要です"
        }

        val deferred = CompletableDeferred<Pair<ByteArray?, String?>>()
        mainHandler.post {
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hb = screenshot.hardwareBuffer
                            try {
                                val hwBmp = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                                if (hwBmp == null) {
                                    deferred.complete(null to "スクリーンショットのデコードに失敗しました")
                                    return
                                }
                                val softBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false)
                                hwBmp.recycle()
                                if (softBmp == null) {
                                    deferred.complete(null to "Bitmap 変換に失敗しました")
                                    return
                                }
                                val scale = minOf(1f, maxSide.toFloat() / maxOf(softBmp.width, softBmp.height).toFloat())
                                val finalBmp = if (scale < 1f) {
                                    val w = (softBmp.width * scale).toInt().coerceAtLeast(1)
                                    val h = (softBmp.height * scale).toInt().coerceAtLeast(1)
                                    Bitmap.createScaledBitmap(softBmp, w, h, true).also {
                                        if (it !== softBmp) softBmp.recycle()
                                    }
                                } else {
                                    softBmp
                                }
                                val out = ByteArrayOutputStream()
                                finalBmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
                                finalBmp.recycle()
                                deferred.complete(out.toByteArray() to null)
                            } catch (e: Exception) {
                                deferred.complete(null to (e.message ?: "スクショ変換エラー"))
                            } finally {
                                runCatching { hb.close() }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            val reason = when (errorCode) {
                                ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "撮影間隔が短すぎます（1秒以上空けてください）"
                                ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "スクリーンショット権限がありません"
                                else -> "スクショ取得失敗 (code=$errorCode / 保護画面の可能性)"
                            }
                            deferred.complete(null to reason)
                        }
                    }
                )
            } catch (e: Exception) {
                deferred.complete(null to (e.message ?: "スクショ要求エラー"))
            }
        }

        return withTimeoutOrNull(8_000L) { deferred.await() }
            ?: (null to "スクリーンショット取得がタイムアウトしました")
    }

    /**
     * 指定座標をタップまたは長押しする。
     */
    suspend fun performTap(x: Float, y: Float, durationMs: Long = 60L): Pair<Boolean, String> {
        val (safe, err) = checkScreenSafety()
        if (!safe) return false to (err ?: "安全ブロック")

        val (w, h) = getDisplaySize()
        val cx = x.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val cy = y.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        val dur = durationMs.coerceIn(30L, 2000L)

        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGestureSuspend(gesture)
        if (ok) {
            lastActionSummary = "タップ (${cx.toInt()}, ${cy.toInt()})"
            notifyStateChanged()
        }
        return if (ok) true to "タップ完了 (${cx.toInt()}, ${cy.toInt()})" else false to "ジェスチャー実行がキャンセルまたは拒否されました"
    }

    /**
     * テキストまたは viewId に一致する UI 要素を探してタップする。
     */
    suspend fun performTapByTarget(
        targetText: String?,
        targetId: String?,
        durationMs: Long = 60L,
        exact: Boolean = false,
        clickableOnly: Boolean = false
    ): Pair<Boolean, String> {
        val (safe, err) = checkScreenSafety()
        if (!safe) return false to (err ?: "安全ブロック")

        val root = rootInActiveWindow ?: return false to "アクティブ画面を取得できません"
        val node = findTargetNode(root, targetText, targetId, exact = exact, clickableOnly = clickableOnly)
            ?: return false to "一致する UI 要素が見つかりません (text=${targetText.orEmpty()}, id=${targetId.orEmpty()})"

        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.isEmpty) {
            return performTap(rect.centerX().toFloat(), rect.centerY().toFloat(), durationMs)
        }
        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        return if (clicked) true to "要素クリック完了" else false to "要素クリックに失敗しました"
    }

    /**
     * 指定した text または viewId を持つ要素が現れるまで待機し、見つかった瞬間にタップする。
     * タイムアウト内に見つからない場合は何も押さずに安全終了する。
     */
    suspend fun waitAndTapTarget(
        targetText: String?,
        targetId: String?,
        timeoutMs: Long = 4_000L,
        pollMs: Long = 250L,
        durationMs: Long = 60L,
        exact: Boolean = false,
        clickableOnly: Boolean = false
    ): Pair<Boolean, String> {
        if (targetText.isNullOrBlank() && targetId.isNullOrBlank()) {
            return false to "text または id を指定してください"
        }
        val maxWait = timeoutMs.coerceIn(500L, 10_000L)
        val interval = pollMs.coerceIn(150L, 1_000L)
        val startMs = System.currentTimeMillis()

        while (System.currentTimeMillis() - startMs <= maxWait) {
            val (safe, err) = checkScreenSafety()
            if (!safe) return false to (err ?: "安全ブロック")

            val root = rootInActiveWindow
            if (root != null) {
                val node = findTargetNode(root, targetText, targetId, exact = exact, clickableOnly = clickableOnly)
                if (node != null) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val elapsed = System.currentTimeMillis() - startMs
                    if (!rect.isEmpty) {
                        val (ok, detail) = performTap(rect.centerX().toFloat(), rect.centerY().toFloat(), durationMs)
                        return if (ok) true to "要素検出後に即タップ (${elapsed}ms): $detail" else false to detail
                    }
                    val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return if (clicked) true to "要素検出後にクリック完了 (${elapsed}ms)" else false to "要素クリックに失敗しました"
                }
            }
            kotlinx.coroutines.delay(interval)
        }
        return false to "タイムアウト (${maxWait}ms): 指定要素が見つかりませんでした (text=${targetText.orEmpty()}, id=${targetId.orEmpty()})"
    }

    /**
     * 指定した text または viewId が画面内に見つかるまでスクロールし、見つけ次第タップする。
     */
    suspend fun scrollAndTapTarget(
        targetText: String?,
        targetId: String?,
        direction: String = "down",
        maxSwipes: Int = 5,
        swipeDurationMs: Long = 320L,
        settleMs: Long = 450L,
        durationMs: Long = 60L,
        exact: Boolean = false,
        clickableOnly: Boolean = false
    ): Pair<Boolean, String> {
        if (targetText.isNullOrBlank() && targetId.isNullOrBlank()) {
            return false to "text または id を指定してください"
        }
        val limit = maxSwipes.coerceIn(1, 12)
        val settle = settleMs.coerceIn(150L, 1500L)
        val (w, h) = getDisplaySize()
        val cx = w * 0.5f
        val dir = direction.lowercase(Locale.US)
        val (sy, ey) = if (dir == "up") {
            (h * 0.28f) to (h * 0.78f)
        } else {
            (h * 0.78f) to (h * 0.25f)
        }

        for (attempt in 0..limit) {
            val (safe, err) = checkScreenSafety()
            if (!safe) return false to (err ?: "安全ブロック")

            val root = rootInActiveWindow
            if (root != null) {
                val node = findTargetNode(root, targetText, targetId, exact = exact, clickableOnly = clickableOnly)
                if (node != null) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.centerY() in (h * 0.06f).toInt()..(h * 0.94f).toInt()) {
                        val (ok, detail) = performTap(rect.centerX().toFloat(), rect.centerY().toFloat(), durationMs)
                        return if (ok) {
                            true to "スクロール${attempt}回後に要素検出・タップ完了: $detail"
                        } else {
                            false to detail
                        }
                    }
                }
            }
            if (attempt < limit) {
                val (swOk, swErr) = performSwipe(cx, sy, cx, ey, swipeDurationMs, settleMs = settle)
                if (!swOk) return false to swErr
            }
        }
        return false to "最大${limit}回スクロールしても要素が見つかりませんでした (text=${targetText.orEmpty()}, id=${targetId.orEmpty()})"
    }

    /**
     * 指定座標間をスワイプ／スクロールする。settleMs > 0 で慣性停止を待つ。
     */
    suspend fun performSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long = 320L,
        settleMs: Long = 350L
    ): Pair<Boolean, String> {
        val (safe, err) = checkScreenSafety()
        if (!safe) return false to (err ?: "安全ブロック")

        val (w, h) = getDisplaySize()
        val sx = x1.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val sy = y1.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        val ex = x2.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val ey = y2.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        val dur = durationMs.coerceIn(80L, 2500L)
        val settle = settleMs.coerceIn(0L, 1500L)

        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGestureSuspend(gesture)
        if (ok) {
            if (settle > 0L) {
                kotlinx.coroutines.delay(settle)
            }
            lastActionSummary = "スワイプ (${sx.toInt()},${sy.toInt()})→(${ex.toInt()},${ey.toInt()})"
            notifyStateChanged()
        }
        return if (ok) true to "スワイプ完了" else false to "スワイプがキャンセルまたは拒否されました"
    }

    /**
     * 入力欄へテキストを入力する（パスワード欄は自動拒否）。
     */
    suspend fun performTextInput(
        inputText: String,
        targetText: String? = null,
        targetId: String? = null,
        tapX: Float? = null,
        tapY: Float? = null,
        submit: Boolean = false
    ): Pair<Boolean, String> {
        val (safe, err) = checkScreenSafety()
        if (!safe) return false to (err ?: "安全ブロック")

        if (tapX != null && tapY != null) {
            performTap(tapX, tapY, 60L)
            kotlinx.coroutines.delay(250L)
            val (safeAfter, errAfter) = checkScreenSafety()
            if (!safeAfter) return false to (errAfter ?: "安全ブロック")
        }

        val root = rootInActiveWindow ?: return false to "アクティブ画面を取得できません"
        var target: AccessibilityNodeInfo? = null
        if (!targetText.isNullOrBlank() || !targetId.isNullOrBlank()) {
            target = findTargetNode(root, targetText, targetId)
        }
        if (target == null) {
            target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }
        if (target == null) {
            target = findFirstEditableNode(root, 0)
        }
        if (target == null) {
            return false to "入力欄が見つかりません（先に入力欄をタップしてください）"
        }
        if (target.isPassword) {
            return false to "パスワード入力欄への入力は安全保護によりブロックしました"
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, inputText)
        }
        val ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        var submitted = false
        if (ok && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            kotlinx.coroutines.delay(180L)
            submitted = runCatching {
                target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }.getOrDefault(false)
        }
        if (ok) {
            lastActionSummary = "文字入力 (${inputText.length}文字)" + if (submitted) "・送信済" else ""
            notifyStateChanged()
        }
        return if (ok) {
            true to ("文字入力完了 (${inputText.length}文字)" + if (submitted) " + IME確定" else "")
        } else {
            false to "文字入力に失敗しました"
        }
    }

    /**
     * パッケージ名またはアプリ名から直接アプリを起動する。
     */
    fun launchApp(packageOrName: String): Pair<Boolean, String> {
        val (safe, err) = checkScreenSafety()
        if (!safe) return false to (err ?: "安全ブロック")

        val query = packageOrName.trim()
        if (query.isBlank()) return false to "アプリ名またはパッケージ名を指定してください"
        val lower = query.lowercase(Locale.US)
        if (SENSITIVE_PACKAGE_KEYWORDS.any { lower.contains(it) }) {
            return false to "機密保護対象アプリのため起動をブロックしました: $query"
        }

        val pm = packageManager
        var launchIntent = pm.getLaunchIntentForPackage(query)
        var resolvedPkg = query

        if (launchIntent == null) {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolvedList = pm.queryIntentActivities(mainIntent, 0)
            val matched = resolvedList.firstOrNull { ri ->
                val pkg = ri.activityInfo?.packageName.orEmpty()
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault("")
                pkg.equals(query, ignoreCase = true) ||
                    label.equals(query, ignoreCase = true) ||
                    label.contains(query, ignoreCase = true) ||
                    pkg.contains(query, ignoreCase = true)
            }
            if (matched != null) {
                resolvedPkg = matched.activityInfo.packageName
                if (SENSITIVE_PACKAGE_KEYWORDS.any { resolvedPkg.lowercase(Locale.US).contains(it) }) {
                    return false to "機密保護対象アプリのため起動をブロックしました: $resolvedPkg"
                }
                launchIntent = pm.getLaunchIntentForPackage(resolvedPkg)
            }
        }

        if (launchIntent == null) {
            return false to "起動できるアプリが見つかりません: $query"
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching {
            startActivity(launchIntent)
            lastActionSummary = "アプリ起動: $resolvedPkg"
            notifyStateChanged()
            true to "アプリを起動しました: $resolvedPkg"
        }.getOrElse { e ->
            false to "アプリ起動エラー: ${e.message}"
        }
    }

    /**
     * URL（Webページや YouTube 検索リンクなど）を直接開く。
     */
    fun openUrl(rawUrl: String, targetPackage: String? = null): Pair<Boolean, String> {
        val (safe, err) = checkScreenSafety()
        if (!safe) return false to (err ?: "安全ブロック")

        val url = rawUrl.trim()
        if (url.isBlank() || (!url.startsWith("https://") && !url.startsWith("http://"))) {
            return false to "http:// または https:// の URL を指定してください"
        }
        val pkg = targetPackage?.trim()?.ifBlank { null }
        if (pkg != null && SENSITIVE_PACKAGE_KEYWORDS.any { pkg.lowercase(Locale.US).contains(it) }) {
            return false to "機密保護対象アプリのためブロックしました: $pkg"
        }

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) setPackage(pkg)
        }
        return runCatching {
            startActivity(intent)
            lastActionSummary = "URLを開く"
            notifyStateChanged()
            true to "URLを開きました: $url" + if (pkg != null) " ($pkg)" else ""
        }.getOrElse { e ->
            false to "URL起動エラー: ${e.message}"
        }
    }

    /**
     * 戻る・ホーム・アプリ履歴などのグローバル操作を実行する。
     */
    fun performGlobalKey(key: String): Pair<Boolean, String> {
        val (safe, err) = checkScreenSafety()
        if (!safe) return false to (err ?: "安全ブロック")

        val actionId = when (key.lowercase(Locale.US)) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false to "未対応のキー: $key"
        }
        val ok = performGlobalAction(actionId)
        if (ok) {
            lastActionSummary = "キー操作: $key"
            notifyStateChanged()
        }
        return if (ok) true to "グローバル操作完了: $key" else false to "グローバル操作に失敗しました: $key"
    }

    private suspend fun dispatchGestureSuspend(gesture: GestureDescription): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        mainHandler.post {
            val started = runCatching {
                dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            deferred.complete(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            deferred.complete(false)
                        }
                    },
                    null
                )
            }.getOrDefault(false)
            if (!started) {
                deferred.complete(false)
            }
        }
        return withTimeoutOrNull(5_000L) { deferred.await() } ?: false
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        if (node.isClickable) return true
        var cur = node.parent
        var hops = 0
        while (cur != null && hops < 4) {
            if (cur.isClickable) return true
            cur = cur.parent
            hops++
        }
        return false
    }

    /**
     * スコアリング付き要素探索:
     * クリック可能（または親がクリック可能）＞完全一致＞前方一致＞部分一致 の順で最良候補を返す。
     * ツールバー見出しなど非クリッカブル要素への誤爆を防ぐ。
     */
    private fun findTargetNode(
        root: AccessibilityNodeInfo?,
        targetText: String?,
        targetId: String?,
        exact: Boolean = false,
        clickableOnly: Boolean = false
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 18) return
            if (node.isVisibleToUser) {
                val t = node.text?.toString()?.trim().orEmpty()
                val d = node.contentDescription?.toString()?.trim().orEmpty()
                val id = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()

                val idMatch = !targetId.isNullOrBlank() && id.equals(targetId, ignoreCase = true)
                var textScore = 0
                if (!targetText.isNullOrBlank()) {
                    textScore = when {
                        t.equals(targetText, ignoreCase = true) -> 45
                        d.equals(targetText, ignoreCase = true) -> 35
                        !exact && t.startsWith(targetText, ignoreCase = true) -> 24
                        !exact && d.startsWith(targetText, ignoreCase = true) -> 18
                        !exact && t.contains(targetText, ignoreCase = true) -> 12
                        !exact && d.contains(targetText, ignoreCase = true) -> 6
                        else -> 0
                    }
                }
                val textMatch = textScore > 0
                val matched = when {
                    !targetText.isNullOrBlank() && !targetId.isNullOrBlank() -> textMatch && idMatch
                    !targetText.isNullOrBlank() -> textMatch
                    !targetId.isNullOrBlank() -> idMatch
                    else -> false
                }

                if (matched) {
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty && rect.width() > 2 && rect.height() > 2) {
                        val tappable = hasClickableAncestor(node)
                        if (!clickableOnly || tappable) {
                            var score = textScore
                            if (tappable) score += 100
                            if (idMatch) score += 50
                            val idLower = id.lowercase(Locale.US)
                            if (targetId.isNullOrBlank() && (idLower.contains("toolbar") || idLower.contains("action_bar"))) {
                                score -= 30
                            }
                            if (score > bestScore) {
                                bestScore = score
                                bestNode = node
                            }
                        }
                    }
                }
            }
            val count = node.childCount
            for (i in 0 until count) {
                walk(node.getChild(i), depth + 1)
            }
        }

        walk(root, 0)
        return bestNode
    }

    private fun findFirstEditableNode(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 18) return null
        if (node.isEditable && node.isVisibleToUser && !node.isPassword) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditableNode(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }
}
