package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 予期しないクラッシュ発生時にスタックトレースを自動保存し、
 * 次回起動時や更新センターからワンタップでコピーして修正依頼できるようにするレポーター。
 */
internal object LunarCrashReporter {

    private const val PREFS_NAME = "lunar_crash_reporter_prefs"
    private const val KEY_UNREAD = "has_unread_crash"
    private const val CRASH_FILE_NAME = "last_crash_log.txt"

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                saveCrash(appContext, thread, throwable)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun saveCrash(appContext: Context, thread: Thread, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val versionInfo = runCatching {
            val pi = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            "v${pi.versionName ?: "?"} (build ${PackageInfoCompat.getLongVersionCode(pi)})"
        }.getOrDefault("unknown")
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val report = buildString {
            appendLine("=== LunarTerminal Crash Report ===")
            appendLine("Time: $time")
            appendLine("App: $versionInfo")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
            appendLine("Thread: ${thread.name}")
            appendLine()
            append(sw.toString().take(12_000))
        }
        File(appContext.filesDir, CRASH_FILE_NAME).writeText(report, Charsets.UTF_8)
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_UNREAD, true)
            .apply()
    }

    fun hasUnreadCrash(context: Context): Boolean {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_UNREAD, false) && File(app.filesDir, CRASH_FILE_NAME).isFile
    }

    fun readLastCrash(context: Context): String? {
        val file = File(context.applicationContext.filesDir, CRASH_FILE_NAME)
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun markCrashRead(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_UNREAD, false)
            .apply()
    }

    fun clearCrash(context: Context) {
        val app = context.applicationContext
        File(app.filesDir, CRASH_FILE_NAME).delete()
        markCrashRead(app)
    }

    fun copyCrashForGemini(context: Context): Boolean {
        val crash = readLastCrash(context) ?: return false
        val promptText = buildString {
            appendLine("LunarTerminal でクラッシュが発生したから原因を調べて直して！")
            appendLine()
            appendLine("```")
            appendLine(crash.trim())
            appendLine("```")
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("LunarCrashLog", promptText))
        Toast.makeText(context, "クラッシュログをコピーしました（そのままチャットに貼れます）", Toast.LENGTH_SHORT).show()
        return true
    }

    fun showUnreadCrashDialogIfNeeded(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!hasUnreadCrash(activity)) return
        val crash = readLastCrash(activity) ?: return
        markCrashRead(activity)

        val dp = activity.resources.displayMetrics.density
        val preview = crash.lineSequence().take(18).joinToString("\n")
        val hScroll = HorizontalScrollView(activity)
        val vScroll = ScrollView(activity).apply {
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
        }
        val tv = TextView(activity).apply {
            text = preview
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        vScroll.addView(tv)
        hScroll.addView(vScroll)

        runCatching {
            MaterialAlertDialogBuilder(activity)
                .setTitle("直前にアプリが強制終了しました")
                .setMessage("クラッシュログを保存しました。コピーしてチャットに貼るだけで原因を修正できます。")
                .setView(hScroll)
                .setPositiveButton("ログをコピー") { _, _ ->
                    copyCrashForGemini(activity)
                }
                .setNegativeButton("閉じる", null)
                .show()
        }
    }
}
