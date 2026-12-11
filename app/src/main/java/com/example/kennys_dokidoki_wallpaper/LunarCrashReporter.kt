package com.example.kennys_dokidoki_wallpaper

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.pm.PackageInfoCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 予期しないクラッシュやフリーズ（ANR・メモリ不足強制終了）のログを自動保存し、
 * 次回起動時に Google Drive (`My digital record/crash_logs`) へ自動アップロードするレポーター。
 */
internal object LunarCrashReporter {

    private const val TAG = "LunarCrashReporter"
    private const val PREFS_NAME = "lunar_crash_reporter_prefs"
    private const val KEY_UNREAD = "has_unread_crash"
    private const val KEY_LAST_EXIT_TS = "last_harvested_exit_ts"
    private const val KEY_CRASH_FOLDER_ID = "drive_crash_logs_folder_id"
    private const val KEY_CRASH_FOLDER_ROOT_ID = "drive_crash_logs_root_id"
    private const val CRASH_FILE_NAME = "last_crash_log.txt"
    private const val PENDING_DIR_NAME = "pending_crash_uploads"
    private const val DRIVE_CRASH_FOLDER_NAME = "crash_logs"
    private const val DRIVE_LATEST_FILE_NAME = "latest_crash.txt"
    private const val MAX_STACK_CHARS = 32_000
    private const val MAX_EXIT_TRACE_BYTES = 64 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploadMutex = Mutex()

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
        // 次回起動時に ANR / ネイティブクラッシュ / メモリ不足終了を回収し、未送信ログを Drive へ自動送信
        scope.launch {
            delay(1_500L)
            runCatching { harvestSystemExitLogs(appContext) }
            runCatching { uploadPendingCrashes(appContext) }
        }
    }

    private fun pendingDir(appContext: Context): File =
        File(appContext.filesDir, PENDING_DIR_NAME).apply { mkdirs() }

    private fun sanitizedModel(): String =
        Build.MODEL.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "device" }

    private fun formatVersionInfo(appContext: Context): String = runCatching {
        val pi = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        "v${pi.versionName ?: "?"} (build ${PackageInfoCompat.getLongVersionCode(pi)})"
    }.getOrDefault("unknown")

    private fun formatMemoryInfo(): String {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        return "JavaHeap=${usedMb}MB / ${maxMb}MB"
    }

    private fun saveCrash(appContext: Context, thread: Thread, throwable: Throwable) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val nowMs = System.currentTimeMillis()
        val versionInfo = formatVersionInfo(appContext)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))
        val fileStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val report = buildString {
            appendLine("=== LunarTerminal Crash Report ===")
            appendLine("Type: UNCAUGHT_EXCEPTION")
            appendLine("Time: $time")
            appendLine("App: $versionInfo")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
            appendLine("Memory: ${formatMemoryInfo()}")
            appendLine("Thread: ${thread.name}")
            appendLine()
            append(sw.toString().take(MAX_STACK_CHARS))
        }
        File(appContext.filesDir, CRASH_FILE_NAME).writeText(report, Charsets.UTF_8)
        val pendingFile = File(pendingDir(appContext), "crash_${fileStamp}_${sanitizedModel()}.txt")
        pendingFile.writeText(report, Charsets.UTF_8)
        // プロセス終了直前なので同期的に永続化する
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_UNREAD, true)
            .commit()
    }

    /**
     * Android 11 (API 30) 以降で、前回プロセスの ANR（フリーズ）・ネイティブクラッシュ・
     * メモリ不足強制終了などを OS 履歴から回収して未送信キューへ積む。
     */
    private fun harvestSystemExitLogs(appContext: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val exits = runCatching {
            am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
        }.getOrNull().orEmpty()
        if (exits.isEmpty()) return

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastHarvestedTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
        var maxSeenTs = lastHarvestedTs
        var newestReport: String? = null

        for (info in exits.sortedBy { it.timestamp }) {
            if (info.timestamp <= lastHarvestedTs) continue
            if (info.timestamp > maxSeenTs) maxSeenTs = info.timestamp

            val reasonName = when (info.reason) {
                ApplicationExitInfo.REASON_ANR -> "ANR_FREEZE"
                ApplicationExitInfo.REASON_CRASH -> "CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY_OOM"
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
                else -> null
            } ?: continue

            val traceText = runCatching {
                info.traceInputStream?.use { input ->
                    val buf = ByteArray(MAX_EXIT_TRACE_BYTES)
                    var total = 0
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    String(buf, 0, total, Charsets.UTF_8)
                }.orEmpty()
            }.getOrDefault("")

            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(info.timestamp))
            val fileStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(info.timestamp))
            val pssMb = info.pss / 1024L
            val rssMb = info.rss / 1024L
            val report = buildString {
                appendLine("=== LunarTerminal Process Exit Report ===")
                appendLine("Type: $reasonName (reasonCode=${info.reason}, status=${info.status})")
                appendLine("Time: $time")
                appendLine("App: ${formatVersionInfo(appContext)}")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
                appendLine("Process: ${info.processName} (PSS=${pssMb}MB, RSS=${rssMb}MB)")
                appendLine("Description: ${info.description ?: "(none)"}")
                if (traceText.isNotBlank()) {
                    appendLine()
                    appendLine("--- System Trace ---")
                    append(traceText.take(MAX_STACK_CHARS))
                }
            }
            val fileName = "${reasonName.lowercase(Locale.US)}_${fileStamp}_${sanitizedModel()}.txt"
            File(pendingDir(appContext), fileName).writeText(report, Charsets.UTF_8)
            newestReport = report
        }

        if (maxSeenTs > lastHarvestedTs) {
            prefs.edit().putLong(KEY_LAST_EXIT_TS, maxSeenTs).apply()
        }
        if (newestReport != null && !hasUnreadCrash(appContext)) {
            File(appContext.filesDir, CRASH_FILE_NAME).writeText(newestReport, Charsets.UTF_8)
            prefs.edit().putBoolean(KEY_UNREAD, true).apply()
        }
    }

    /** 未送信のクラッシュ・ANRログを Google Drive (`My digital record/crash_logs`) へ送信する */
    fun uploadPendingCrashesInBackground(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { uploadPendingCrashes(appContext) }
        }
    }

    private suspend fun uploadPendingCrashes(appContext: Context) {
        uploadMutex.withLock {
            val dir = pendingDir(appContext)
            val pendingFiles = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") && f.length() > 0L }
                ?.sortedBy { it.lastModified() }
                .orEmpty()
            if (pendingFiles.isEmpty()) return

            val (webAppUrl, token) = MusicLibraryStore.loadDriveSyncConfig(appContext)
            if (webAppUrl.isBlank() || token.isBlank()) return
            val rootFolder = DriveRootResolver.getRootFolder(appContext) ?: return

            runCatching {
                DriveSessionCache.withValidSession(appContext, webAppUrl, token) { session ->
                    val crashFolderId = resolveOrEnsureCrashLogsFolderId(
                        appContext = appContext,
                        accessToken = session.accessToken,
                        rootFolderId = rootFolder.first
                    ) ?: return@withValidSession

                    var latestBytes: ByteArray? = null
                    for (file in pendingFiles) {
                        val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
                        if (bytes.isEmpty()) {
                            file.delete()
                            continue
                        }
                        val uploaded = runCatching {
                            TerminalBridgeEngine.uploadOrOverwrite(
                                accessToken = session.accessToken,
                                folderId = crashFolderId,
                                fileName = file.name,
                                mimeType = "text/plain",
                                bytes = bytes
                            )
                        }.isSuccess
                        if (uploaded) {
                            latestBytes = bytes
                            file.delete()
                        }
                    }
                    if (latestBytes != null) {
                        runCatching {
                            TerminalBridgeEngine.uploadOrOverwrite(
                                accessToken = session.accessToken,
                                folderId = crashFolderId,
                                fileName = DRIVE_LATEST_FILE_NAME,
                                mimeType = "text/plain",
                                bytes = latestBytes
                            )
                        }
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed to upload crash logs to Drive: ${err.message}")
            }
        }
    }

    private suspend fun resolveOrEnsureCrashLogsFolderId(
        appContext: Context,
        accessToken: String,
        rootFolderId: String
    ): String? {
        val cleanRootId = rootFolderId.trim()
        if (cleanRootId.isEmpty()) return null
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cachedRoot = prefs.getString(KEY_CRASH_FOLDER_ROOT_ID, "").orEmpty()
        val cachedId = prefs.getString(KEY_CRASH_FOLDER_ID, "").orEmpty()
        if (cachedRoot == cleanRootId && cachedId.isNotBlank()) {
            return cachedId
        }
        val resolved = GoogleDriveClient.ensureSubfolderDirect(
            accessToken = accessToken,
            parentFolderId = cleanRootId,
            defaultName = DRIVE_CRASH_FOLDER_NAME,
            aliasNames = listOf("crash_logs", "crash logs", "CrashLogs", "クラッシュログ")
        )
        if (resolved.isNotBlank()) {
            prefs.edit()
                .putString(KEY_CRASH_FOLDER_ROOT_ID, cleanRootId)
                .putString(KEY_CRASH_FOLDER_ID, resolved)
                .apply()
        }
        return resolved.takeIf { it.isNotBlank() }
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
            appendLine("LunarTerminal crashed. Please investigate the cause and fix it.")
            appendLine()
            appendLine("```")
            appendLine(crash.trim())
            appendLine("```")
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("LunarCrashLog", promptText))
        Toast.makeText(context, "Crash log copied (ready to paste in chat)", Toast.LENGTH_SHORT).show()
        return true
    }

    fun showUnreadCrashDialogIfNeeded(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!hasUnreadCrash(activity)) return
        val crash = readLastCrash(activity) ?: return
        markCrashRead(activity)
        uploadPendingCrashesInBackground(activity)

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
                .setTitle("App Closed Unexpectedly")
                .setMessage("The crash log has been saved and is being uploaded to the crash_logs folder on Google Drive.")
                .setView(hScroll)
                .setPositiveButton("Copy Log") { _, _ ->
                    copyCrashForGemini(activity)
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }
}
