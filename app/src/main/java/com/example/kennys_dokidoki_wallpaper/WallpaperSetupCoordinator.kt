package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.app.WallpaperInfo
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** 起動時にライブ壁紙へ誘導する。勝手に切り替える権限は通常ない。 */
object WallpaperSetupCoordinator {
    private const val POSITIVE_BTN_COLOR = 0xFFD0BCFF.toInt()

    @Volatile
    private var askedThisSession = false

    fun offerIfNeeded(activity: Activity, onFinished: () -> Unit = {}) {
        if (activity.isFinishing || activity.isDestroyed) {
            return
        }
        val activeState = if (isOurWallpaperActive(activity)) {
            WallpaperActiveState.ACTIVE
        } else {
            WallpaperActiveState.INACTIVE
        }
        val promptStatus = if (askedThisSession) PromptStatus.SHOWN else PromptStatus.PENDING
        val picker = pickerSupport(activity)
        if (!WallpaperSetupPolicy.shouldOfferSetup(activeState, promptStatus, picker)) {
            onFinished()
            return
        }
        if (tryEnableSilently(activity) && isOurWallpaperActive(activity)) {
            askedThisSession = true
            Toast.makeText(activity, "ライブ壁紙に設定した。", Toast.LENGTH_SHORT).show()
            onFinished()
            return
        }
        askedThisSession = true
        showPrompt(activity, onFinished)
    }

    fun pickerSupport(context: Context): PickerSupport {
        val pm = context.packageManager
        if (!pm.hasSystemFeature(PackageManager.FEATURE_LIVE_WALLPAPER)) {
            return PickerSupport.UNAVAILABLE
        }
        return if (resolvePickerIntent(context) != null) {
            PickerSupport.AVAILABLE
        } else {
            PickerSupport.UNAVAILABLE
        }
    }

    fun isOurWallpaperActive(context: Context): Boolean {
        val info = homeWallpaperInfo(context)
        return WallpaperSetupPolicy.isOurWallpaper(
            info?.packageName,
            info?.serviceName,
            context.packageName,
            MyWallpaperService::class.java.name
        )
    }

    fun openSystemPicker(context: Context) {
        val intent = resolvePickerIntent(context)
        if (intent == null) {
            Toast.makeText(context, WallpaperSetupPolicy.UNSUPPORTED_PICKER_MSG, Toast.LENGTH_SHORT).show()
            return
        }
        val launched = runCatching {
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.isSuccess
        if (!launched) {
            Toast.makeText(context, WallpaperSetupPolicy.UNSUPPORTED_PICKER_MSG, Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolvePickerIntent(context: Context): Intent? {
        val pm = context.packageManager
        val direct = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
            putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                ComponentName(context, MyWallpaperService::class.java)
            )
        }
        if (direct.resolveActivity(pm) != null) {
            return direct
        }
        val chooser = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
        if (chooser.resolveActivity(pm) != null) {
            return chooser
        }
        return null
    }

    private fun homeWallpaperInfo(context: Context): WallpaperInfo? {
        val manager = try {
            WallpaperManager.getInstance(context)
        } catch (_: Exception) {
            return null
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val method = manager.javaClass.getMethod("getWallpaperInfo", Int::class.javaPrimitiveType)
                val flagged = method.invoke(manager, WallpaperManager.FLAG_SYSTEM) as? WallpaperInfo
                if (flagged != null) {
                    return flagged
                }
            } catch (_: Throwable) {
            }
        }
        return try {
            manager.wallpaperInfo
        } catch (_: Throwable) {
            null
        }
    }

    private fun tryEnableSilently(context: Context): Boolean {
        return try {
            val manager = WallpaperManager.getInstance(context)
            val method = manager.javaClass.getMethod("setWallpaperComponent", ComponentName::class.java)
            method.invoke(manager, ComponentName(context, MyWallpaperService::class.java))
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun showPrompt(activity: Activity, onFinished: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) {
            return
        }
        val md3 = Md3PopupDialog.wrap(activity)
        var openedPicker = false
        val dialog = MaterialAlertDialogBuilder(
            md3,
            com.google.android.material.R.style.ThemeOverlay_Material3_MaterialAlertDialog
        )
            .setTitle(WallpaperSetupPolicy.TITLE)
            .setMessage(WallpaperSetupPolicy.MESSAGE)
            .setNegativeButton(WallpaperSetupPolicy.NEGATIVE, null)
            .setPositiveButton(WallpaperSetupPolicy.POSITIVE) { _, _ ->
                openedPicker = true
                openSystemPicker(activity)
            }
            .create()
        dialog.setOnDismissListener {
            // ライブ壁紙ピッカーへ遷移する直前に後続ダイアログ・重い起動スキャンを重ねない
            if (!openedPicker && !activity.isFinishing && !activity.isDestroyed) {
                onFinished()
            }
        }
        val shown = runCatching { dialog.show() }.isSuccess
        if (!shown) {
            return
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            ?.setTextColor(POSITIVE_BTN_COLOR)
    }
}
