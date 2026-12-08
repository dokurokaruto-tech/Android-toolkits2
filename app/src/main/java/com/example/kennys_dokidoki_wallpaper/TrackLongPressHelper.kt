package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import java.util.WeakHashMap

/**
 * 楽曲行の「指を動かさない長押し」検知・微弱バイブ・編集画面遷移をまとめたヘルパー。
 *
 *   ACTION_DOWN ─(480ms 静止)─▶ 微弱バイブ + onLongPress() + 後続クリック抑止
 *        └─(6dp超移動 / CANCEL / DETACH)─▶ タイマー破棄（通常スクロール・ドラッグ継続）
 */
internal object TrackLongPressHelper {

    private val controllers = WeakHashMap<View, StationaryTouchController>()

    @SuppressLint("ClickableViewAccessibility")
    fun bind(view: View, onLongPress: (() -> Unit)?) {
        val existing = controllers[view]
        if (onLongPress == null) {
            existing?.cancel()
            existing?.callback = null
            return
        }
        if (existing != null) {
            existing.cancel()
            existing.callback = onLongPress
            return
        }
        val controller = StationaryTouchController(view, onLongPress)
        controllers[view] = controller
        view.setOnTouchListener(controller)
        view.addOnAttachStateChangeListener(controller)
    }

    fun openTrackEditor(
        context: Context,
        track: MusicTrack,
        onAfterLaunch: (() -> Unit)? = null
    ) {
        if (!StationaryLongPressPolicy.canOpenTrackEditor(track)) {
            return
        }
        val intent = MusicTrackDetailActivity.createIntent(context, track.id)
        if (context !is Activity || context is MusicQueueSheetActivity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        onAfterLaunch?.invoke()
    }

    private fun vibrateSubtly(view: View) {
        val vibrator = resolveVibrator(view.context)
        if (vibrator != null && vibrator.hasVibrator()) {
            val played = runCatching {
                val effect = buildSubtleEffect(vibrator)
                vibrator.vibrate(effect)
            }.isSuccess
            if (played) {
                return
            }
        }
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun resolveVibrator(context: Context): Vibrator? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            return manager?.defaultVibrator
        }
        @Suppress("DEPRECATION")
        return context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private fun buildSubtleEffect(vibrator: Vibrator): VibrationEffect {
        if (vibrator.hasAmplitudeControl()) {
            return VibrationEffect.createOneShot(
                StationaryLongPressPolicy.HAPTIC_DURATION_MS,
                StationaryLongPressPolicy.HAPTIC_AMPLITUDE
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        }
        return VibrationEffect.createOneShot(
            StationaryLongPressPolicy.HAPTIC_DURATION_MS,
            VibrationEffect.DEFAULT_AMPLITUDE
        )
    }

    private class StationaryTouchController(
        private val view: View,
        var callback: (() -> Unit)?
    ) : View.OnTouchListener, View.OnAttachStateChangeListener {

        private val mainHandler = Handler(Looper.getMainLooper())
        private var downRawX: Float = 0f
        private var downRawY: Float = 0f
        private var pending: Boolean = false
        private var triggered: Boolean = false

        private val triggerRunnable = Runnable {
            if (!pending) {
                return@Runnable
            }
            pending = false
            val action = callback ?: return@Runnable
            triggered = true
            view.isPressed = false
            vibrateSubtly(view)
            action()
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (callback == null) {
                return false
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancel()
                    triggered = false
                    downRawX = event.rawX
                    downRawY = event.rawY
                    pending = true
                    mainHandler.postDelayed(triggerRunnable, StationaryLongPressPolicy.HOLD_DURATION_MS)
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!pending) {
                        return false
                    }
                    val maxMovePx = StationaryLongPressPolicy.MAX_MOVE_DP * view.resources.displayMetrics.density
                    val drift = StationaryLongPressPolicy.classifyDrift(
                        downX = downRawX,
                        downY = downRawY,
                        currentX = event.rawX,
                        currentY = event.rawY,
                        maxMovePx = maxMovePx
                    )
                    if (drift == TouchDriftState.MOVED) {
                        cancel()
                    }
                    return false
                }
                MotionEvent.ACTION_UP -> {
                    cancel()
                    if (triggered) {
                        triggered = false
                        view.isPressed = false
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    cancel()
                    triggered = false
                    return false
                }
                else -> return false
            }
        }

        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
            cancel()
            triggered = false
        }

        fun cancel() {
            if (pending) {
                pending = false
                mainHandler.removeCallbacks(triggerRunnable)
            }
        }
    }
}
