package com.example.kennys_dokidoki_wallpaper

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.Dialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal data class LunarReleaseInfo(
    val tagName: String,
    val title: String,
    val releaseNotes: String,
    val publishedAt: String,
    val releasePageUrl: String,
    val apkName: String?,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long,
    val remoteBuildCode: Long?
)

internal data class GasBuildTriggerResult(
    val ok: Boolean,
    val message: String,
    val changedCount: Int = 0
)

internal data class CloudBuildRunInfo(
    val status: String,      // queued, in_progress, completed
    val conclusion: String,  // success, failure, cancelled, ""
    val htmlUrl: String
) {
    val isActive: Boolean
        get() = status.equals("in_progress", ignoreCase = true) || status.equals("queued", ignoreCase = true)
}

/**
 * LunarTerminal のアプリ内ワンタップ更新センター。
 * 確認ボタンを押すとバックグラウンドで「ドライブ変更の反映 → クラウドビルド監視（時間制限付き自動ポーリング）→ 最新APK通知」まで実行します。
 */
internal object LunarTerminalUpdater {

    const val EXTRA_OPEN_UPDATE_CENTER = "extra_open_lunar_update_center"

    private const val GITHUB_OWNER = "dokurokaruto-tech"
    private const val GITHUB_REPO = "LunarTerminal"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val BUILD_ERROR_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/tags/build-error-latest"
    private const val LATEST_RUNS_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/actions/runs?per_page=1"
    private const val ACTIONS_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/actions"
    private const val RELEASES_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

    private const val PREFS_NAME = "lunar_terminal_updater_prefs"
    private const val KEY_GAS_TRIGGER_URL = "gas_sync_trigger_url"
    private const val APK_CACHE_DIR = "apk_updates"

    private const val NOTIF_CHANNEL_ID = "lunar_terminal_updates"
    private const val NOTIF_ID_READY = 9041

    private const val POLL_INTERVAL_MS = 25_000L
    private const val RELEASES_LATEST_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"

    @Volatile private var cachedReleaseEtag: String? = null
    @Volatile private var cachedReleaseInfo: LunarReleaseInfo? = null
    @Volatile private var cachedRunsEtag: String? = null
    @Volatile private var cachedRunsInfo: CloudBuildRunInfo? = null
    private const val MAX_POLL_DURATION_MS = 6 * 60 * 1000L // 最大6分間バックグラウンドで完成を自動監視

    // Apple Music 風の温かみのあるダークパレット
    private const val COLOR_BG = 0xFF0A0A0D.toInt()
    private const val COLOR_CARD = 0xFF17171B.toInt()
    private const val COLOR_CARD_HERO_TOP = 0xFF2B141C.toInt()
    private const val COLOR_CARD_HERO_MID = 0xFF19141A.toInt()
    private const val COLOR_ELEVATED = 0xFF26262C.toInt()
    private const val COLOR_BORDER = 0x22FFFFFF
    private const val COLOR_TRACK = 0xFF2C2C32.toInt()
    private const val COLOR_TEXT_PRIMARY = 0xFFFAFAFC.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFFA1A1AA.toInt()
    private const val COLOR_TEXT_MUTED = 0xFF71717A.toInt()
    private const val COLOR_ACCENT = 0xFFFA2D48.toInt()      // Apple Music Rose Red
    private const val COLOR_ACCENT_SOFT = 0xFFFF6482.toInt()
    private const val COLOR_ACCENT_TINT = 0x2AFA2D48
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_DANGER = 0xFFFF453A.toInt()

    private val BUILD_CODE_REGEX = Regex("""-b(\d+)""", RegexOption.IGNORE_CASE)

    private enum class StepState {
        WAITING,
        RUNNING,
        BUILDING,
        DONE,
        ERROR
    }

    private data class UpdaterUiState(
        val heroTitle: String = "アップデートの準備をしています",
        val heroSubtitle: String = "ボタンを押すと、ドライブの確認から最新版の完成待ちまでバックグラウンドで行います。",
        val progress: Int = 0,
        val progressIndeterminate: Boolean = false,
        val progressLabel: String = "待機中",
        val primaryLabel: String = "アップデートを確認",
        val primaryAccent: Boolean = true,
        val busy: Boolean = false,
        val polling: Boolean = false,
        val downloading: Boolean = false,
        val step1State: StepState = StepState.WAITING,
        val step1Detail: String = "Googleドライブの新しい更新を探します",
        val step2State: StepState = StepState.WAITING,
        val step2Detail: String = "新しいアプリが作成中か確認します",
        val step3State: StepState = StepState.WAITING,
        val step3Detail: String = "ダウンロードできる最新アプリを確認します",
        val latestRelease: LunarReleaseInfo? = null,
        val downloadedApkFile: File? = null,
        val buildErrorLog: String? = null
    )

    // 画面を閉じても継続するアプリ共有スコープ＆状態
    private val updaterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var backgroundJob: Job? = null
    private var uiState = UpdaterUiState()
    private var stateListener: ((UpdaterUiState) -> Unit)? = null

    private fun updateState(transform: (UpdaterUiState) -> UpdaterUiState) {
        uiState = transform(uiState)
        stateListener?.invoke(uiState)
    }

    fun getCurrentVersionInfo(context: Context): Pair<String, Long> {
        return runCatching {
            val pm = context.packageManager
            val pkg = context.packageName
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            }
            val name = info.versionName.orEmpty().ifBlank { "1.0" }
            val code = PackageInfoCompat.getLongVersionCode(info)
            name to code
        }.getOrDefault("1.0" to 1L)
    }

    fun getSavedGasTriggerUrl(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GAS_TRIGGER_URL, "")
            .orEmpty()
            .trim()
    }

    fun saveGasTriggerUrl(context: Context, url: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GAS_TRIGGER_URL, url.trim())
            .apply()
    }

    internal fun parseBuildCode(tagName: String?, apkName: String?): Long? {
        val fromTag = tagName?.let { BUILD_CODE_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull() }
        if (fromTag != null) {
            return fromTag
        }
        return apkName?.let { BUILD_CODE_REGEX.find(it)?.groupValues?.getOrNull(1)?.toLongOrNull() }
    }

    internal fun isRemoteNewer(localBuildCode: Long, remoteBuildCode: Long?): Boolean {
        return remoteBuildCode != null && remoteBuildCode > localBuildCode
    }

    suspend fun fetchLatestRelease(): Result<LunarReleaseInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = openHttp(
                LATEST_RELEASE_API,
                acceptHeader = "application/vnd.github+json",
                ifNoneMatch = cachedReleaseEtag
            )
            val code = conn.responseCode
            if (code == 304) {
                conn.disconnect()
                cachedReleaseInfo?.let { return@runCatching it }
            }
            if (code == 403) {
                conn.disconnect()
                // GitHub API の未認証レート制限(60回/時)に当たった場合は通常Webリダイレクトで取得
                return@runCatching fetchLatestReleaseViaWebRedirect()
            }
            val newEtag = conn.getHeaderField("ETag")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                throw IllegalStateException("最新情報の取得に失敗しました (HTTP $code)")
            }
            val obj = JSONObject(body)
            val tagName = obj.optString("tag_name", "").trim()
            val title = obj.optString("name", "").trim().ifEmpty { tagName }
            val notes = obj.optString("body", "").trim()
            val publishedAt = obj.optString("published_at", "").trim()
            val pageUrl = obj.optString("html_url", RELEASES_WEB_URL).trim().ifEmpty { RELEASES_WEB_URL }

            var apkName: String? = null
            var apkUrl: String? = null
            var apkSize = 0L
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (name.lowercase(Locale.US).endsWith(".apk")) {
                        apkName = name
                        apkUrl = asset.optString("browser_download_url", "").takeIf { it.isNotBlank() }
                        apkSize = asset.optLong("size", 0L)
                        break
                    }
                }
            }
            val info = LunarReleaseInfo(
                tagName = tagName,
                title = title,
                releaseNotes = notes,
                publishedAt = publishedAt,
                releasePageUrl = pageUrl,
                apkName = apkName,
                apkDownloadUrl = apkUrl,
                apkSizeBytes = apkSize,
                remoteBuildCode = parseBuildCode(tagName, apkName)
            )
            if (!newEtag.isNullOrBlank()) {
                cachedReleaseEtag = newEtag
            }
            cachedReleaseInfo = info
            info
        }
    }

    private fun fetchLatestReleaseViaWebRedirect(): LunarReleaseInfo {
        val conn = (URL(RELEASES_LATEST_WEB_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "LunarTerminal-Android")
        }
        val code = conn.responseCode
        val location = conn.getHeaderField("Location").orEmpty()
        conn.disconnect()
        if (code !in 300..399 || !location.contains("/releases/tag/")) {
            throw IllegalStateException("GitHub API 制限中のフォールバック取得に失敗しました (HTTP $code)")
        }
        val tagName = location.substringAfter("/releases/tag/").substringBefore("?").trim()
        val buildCode = parseBuildCode(tagName, null)
        val apkName = "LunarTerminal-$tagName.apk"
        val apkUrl = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases/download/$tagName/$apkName"
        val info = LunarReleaseInfo(
            tagName = tagName,
            title = if (buildCode != null) "LunarTerminal ${tagName.substringBefore("-b")} (build $buildCode)" else "LunarTerminal $tagName",
            releaseNotes = "GitHub リリースページから最新タグを検出しました（API制限回避モード）",
            publishedAt = "",
            releasePageUrl = location,
            apkName = apkName,
            apkDownloadUrl = apkUrl,
            apkSizeBytes = 0L,
            remoteBuildCode = buildCode
        )
        cachedReleaseInfo = info
        return info
    }

    suspend fun fetchLatestCloudBuildRun(): Result<CloudBuildRunInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = openHttp(
                LATEST_RUNS_API,
                acceptHeader = "application/vnd.github+json",
                ifNoneMatch = cachedRunsEtag
            )
            val code = conn.responseCode
            if (code == 304) {
                conn.disconnect()
                return@runCatching cachedRunsInfo
            }
            val newEtag = conn.getHeaderField("ETag")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                throw IllegalStateException("ビルド状況の取得に失敗しました (HTTP $code)")
            }
            val runs = JSONObject(body).optJSONArray("workflow_runs")
            val info = if (runs == null || runs.length() == 0) {
                null
            } else {
                val latest = runs.optJSONObject(0) ?: return@runCatching null
                CloudBuildRunInfo(
                    status = latest.optString("status", ""),
                    conclusion = latest.optString("conclusion", ""),
                    htmlUrl = latest.optString("html_url", ACTIONS_WEB_URL).ifBlank { ACTIONS_WEB_URL }
                )
            }
            if (!newEtag.isNullOrBlank()) {
                cachedRunsEtag = newEtag
            }
            cachedRunsInfo = info
            info
        }
    }

    suspend fun fetchLatestBuildErrorLog(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = openHttp(BUILD_ERROR_RELEASE_API, acceptHeader = "application/vnd.github+json")
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(body).optString("body", "").trim().takeIf { it.isNotBlank() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private const val COPY_WARN_CHAR_THRESHOLD = 20_000
    private const val COPY_SHORT_HEAD_CHARS = 4_000
    private const val COPY_SHORT_TAIL_CHARS = 4_000

    private fun buildShortenedLog(raw: String): String {
        val maxKeep = COPY_SHORT_HEAD_CHARS + COPY_SHORT_TAIL_CHARS
        if (raw.length <= maxKeep) {
            return raw
        }
        val omitted = raw.length - maxKeep
        return buildString {
            append(raw.take(COPY_SHORT_HEAD_CHARS))
            appendLine()
            appendLine("... (中略: ${omitted}文字を省略) ...")
            append(raw.takeLast(COPY_SHORT_TAIL_CHARS))
        }
    }

    private fun formatBuildErrorForGemini(body: String): String = buildString {
        appendLine("Fix this issue")
        appendLine()
        appendLine("```")
        appendLine(body)
        appendLine("```")
    }

    private fun copyTextForGemini(context: Context, label: String, text: String, toastMessage: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val ok = runCatching {
            cm?.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
        if (ok) {
            Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "テキストが大きすぎるためコピーできませんでした（短縮コピーをお試しください）", Toast.LENGTH_LONG).show()
        }
    }

    private fun copyBuildErrorWithLengthGuard(context: Context, raw: String) {
        val fullFormatted = formatBuildErrorForGemini(raw)
        if (fullFormatted.length <= COPY_WARN_CHAR_THRESHOLD) {
            copyTextForGemini(
                context = context,
                label = "LunarBuildError",
                text = fullFormatted,
                toastMessage = "ビルドエラー全文をコピーしました（${fullFormatted.length}文字）"
            )
            return
        }
        val shortFormatted = formatBuildErrorForGemini(buildShortenedLog(raw))
        AlertDialog.Builder(context)
            .setTitle("コピーする文章が長すぎます")
            .setMessage(
                "このエラーログは合計 ${fullFormatted.length} 文字あります。\n" +
                    "長すぎるとチャット欄への貼り付けが重くなったり途切れたりする場合があります。\n\n" +
                    "どちらの方法でコピーしますか？"
            )
            .setPositiveButton("すべてコピー (${fullFormatted.length}文字)") { _, _ ->
                copyTextForGemini(
                    context = context,
                    label = "LunarBuildError",
                    text = fullFormatted,
                    toastMessage = "ビルドエラー全文をコピーしました（${fullFormatted.length}文字）"
                )
            }
            .setNeutralButton("短くしてコピー (${shortFormatted.length}文字)") { _, _ ->
                copyTextForGemini(
                    context = context,
                    label = "LunarBuildError",
                    text = shortFormatted,
                    toastMessage = "ビルドエラー短縮版（先頭＋末尾）をコピーしました（${shortFormatted.length}文字）"
                )
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        apkFileName: String,
        expectedSize: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val cacheDir = File(context.applicationContext.cacheDir, APK_CACHE_DIR)
            cacheDir.mkdirs()
            cacheDir.listFiles()?.forEach { old ->
                if (old.isFile && old.name != apkFileName) {
                    old.delete()
                }
            }
            val safeName = apkFileName.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").ifBlank { "LunarTerminal-update.apk" }
            val destFile = File(cacheDir, safeName)
            val tmpFile = File(cacheDir, "$safeName.part")

            val conn = openHttpFollowingRedirects(downloadUrl, acceptHeader = "application/octet-stream")
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("ダウンロードに失敗しました (HTTP $code)")
                }
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
                var received = 0L
                var lastReportMs = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) {
                                break
                            }
                            output.write(buf, 0, read)
                            received += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 100L) {
                                lastReportMs = now
                                onProgress(received, total)
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(received, if (total > 0L) total else received)
                if (!tmpFile.isFile || tmpFile.length() <= 0L) {
                    throw IllegalStateException("ダウンロードされたファイルが空でした")
                }
                if (destFile.exists()) {
                    destFile.delete()
                }
                if (!tmpFile.renameTo(destFile)) {
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                }
                destFile
            } finally {
                conn.disconnect()
            }
        }
    }

    suspend fun triggerDriveToGitHubSync(rawUrl: String): GasBuildTriggerResult = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        if (clean.isEmpty()) {
            return@withContext GasBuildTriggerResult(false, "クラウド連携 URL が未設定です")
        }
        val targetUrl = when {
            clean.contains("format=json", ignoreCase = true) -> clean
            clean.contains("?") -> "$clean&format=json"
            else -> "$clean?format=json"
        }
        runCatching {
            val conn = openHttpFollowingRedirects(targetUrl, acceptHeader = "application/json", readTimeoutMs = 90_000)
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    return@runCatching GasBuildTriggerResult(false, "クラウド同期エラー (HTTP $code)")
                }
                val parsed = runCatching { JSONObject(body) }.getOrNull()
                if (parsed != null) {
                    val ok = parsed.optBoolean("ok", true)
                    val msg = parsed.optString("message", "").ifBlank {
                        parsed.optString("error", "完了しました")
                    }
                    val count = parsed.optJSONArray("changedFiles")?.length() ?: 0
                    GasBuildTriggerResult(ok = ok, message = msg, changedCount = count)
                } else {
                    GasBuildTriggerResult(true, "変更の確認を送信しました")
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            GasBuildTriggerResult(false, "通信エラー: ${err.message ?: "ネットワークを確認してください"}")
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(
                context,
                "「この提供元のアプリを許可」をオンにして戻ってください",
                Toast.LENGTH_LONG
            ).show()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(settingsIntent) }
            return false
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.updater.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return true
    }

    private fun postUpdateNotification(appContext: Context, title: String, message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    "LunarTerminal アップデート通知",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "新しいバージョンの APK が完成したときに通知します"
                }
                nm.createNotificationChannel(ch)
            }
            val openIntent = Intent(appContext, HomeCarouselActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_UPDATE_CENTER, true)
            }
            val pi = PendingIntent.getActivity(
                appContext,
                NOTIF_ID_READY,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(appContext, NOTIF_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(NOTIF_ID_READY, notif)
        }
    }

    /**
     * バックグラウンドで統合チェック＋時間制限付きAPK完成監視を実行する。
     * ダイアログを閉じてもホーム画面へ戻っても継続し、新しいAPKができたら通知する。
     */
    private fun startUnifiedCheckInBackground(appContext: Context, includeDriveSync: Boolean) {
        backgroundJob?.cancel()
        val (_, localCode) = getCurrentVersionInfo(appContext)

        backgroundJob = updaterScope.launch {
            updateState {
                it.copy(
                    busy = true,
                    polling = false,
                    downloading = false,
                    progressIndeterminate = false,
                    progress = 10,
                    primaryLabel = if (includeDriveSync) "バックグラウンドで確認中…" else "最新情報を読み込み中…",
                    buildErrorLog = null
                )
            }

            var pushedCount = 0

            // --- Step 1: Googleドライブの変更チェック＆送信 ---
            if (includeDriveSync) {
                val savedUrl = getSavedGasTriggerUrl(appContext)
                if (savedUrl.isBlank()) {
                    updateState {
                        it.copy(
                            progress = 35,
                            step1State = StepState.WAITING,
                            step1Detail = "クラウド連携 URL が未設定のためスキップしました"
                        )
                    }
                } else {
                    updateState {
                        it.copy(
                            heroTitle = "ドライブの変更を確認しています",
                            heroSubtitle = "このままホーム画面に戻ってもバックグラウンドで確認を続けます。",
                            progress = 24,
                            progressLabel = "ステップ 1 / 3  •  Googleドライブを確認中…",
                            step1State = StepState.RUNNING,
                            step1Detail = "ドライブの更新ファイルを探しています…",
                            step2State = StepState.WAITING,
                            step2Detail = "順番に確認します",
                            step3State = StepState.WAITING,
                            step3Detail = "順番に確認します"
                        )
                    }
                    val gasRes = triggerDriveToGitHubSync(savedUrl)
                    if (gasRes.ok) {
                        pushedCount = gasRes.changedCount
                        val summary = if (pushedCount > 0) {
                            "${pushedCount}件の変更を送信しました（自動ビルド開始）"
                        } else {
                            "ドライブに未送信の変更はありませんでした"
                        }
                        updateState {
                            it.copy(
                                progress = 42,
                                step1State = StepState.DONE,
                                step1Detail = summary
                            )
                        }
                    } else {
                        updateState {
                            it.copy(
                                progress = 42,
                                step1State = StepState.ERROR,
                                step1Detail = gasRes.message
                            )
                        }
                    }
                    if (pushedCount > 0) {
                        updateState { it.copy(progressLabel = "ビルドの開始を待っています…") }
                        delay(2500L)
                    }
                }
            } else {
                val hasGas = getSavedGasTriggerUrl(appContext).isNotBlank()
                updateState {
                    it.copy(
                        progress = 30,
                        step1State = StepState.WAITING,
                        step1Detail = if (hasGas) {
                            "「アップデートを確認」を押すとドライブ同期もまとめて実行します"
                        } else {
                            "下の「クラウド連携設定」で自動同期を有効にできます"
                        }
                    )
                }
            }

            // --- Step 2: クラウドビルド状況確認 ---
            updateState {
                it.copy(
                    heroTitle = "ビルド状況を確認しています",
                    heroSubtitle = "クラウドで新しいアプリを作成中かどうかチェックしています。",
                    progress = 62,
                    progressLabel = "ステップ 2 / 3  •  クラウドビルドを確認中…",
                    step2State = StepState.RUNNING,
                    step2Detail = "クラウドのビルド状況を取得しています…"
                )
            }

            var buildActive = false
            val runRes = fetchLatestCloudBuildRun()
            runRes.onSuccess { runInfo ->
                when {
                    runInfo == null -> {
                        updateState { it.copy(step2State = StepState.DONE, step2Detail = "ビルド履歴なし") }
                    }
                    runInfo.isActive -> {
                        buildActive = true
                        val statusJa = if (runInfo.status.equals("queued", ignoreCase = true)) "開始待ち" else "作成中"
                        updateState {
                            it.copy(
                                step2State = StepState.BUILDING,
                                step2Detail = "いま新しいアプリをクラウドで${statusJa}です（通常1〜2分）"
                            )
                        }
                    }
                    runInfo.conclusion.equals("success", ignoreCase = true) -> {
                        updateState { it.copy(step2State = StepState.DONE, step2Detail = "最新のビルドは正常に完了しています") }
                    }
                    else -> {
                        val errLog = if (runInfo.conclusion.equals("failure", ignoreCase = true)) {
                            fetchLatestBuildErrorLog()
                        } else null
                        updateState {
                            it.copy(
                                step2State = StepState.ERROR,
                                step2Detail = "直前のビルド結果: ${runInfo.conclusion.ifBlank { runInfo.status }}",
                                buildErrorLog = errLog
                            )
                        }
                    }
                }
            }.onFailure {
                updateState { it.copy(step2State = StepState.WAITING, step2Detail = "ビルド状況を取得できませんでした") }
            }

            // --- Step 3: 最新リリース確認 ---
            updateState {
                it.copy(
                    heroTitle = "最新バージョンを確認しています",
                    heroSubtitle = "インストールできるアプリがあるか確認しています。",
                    progress = 85,
                    progressLabel = "ステップ 3 / 3  •  最新バージョンを確認中…",
                    step3State = StepState.RUNNING,
                    step3Detail = "配布中の最新アプリを確認しています…"
                )
            }

            val relRes = fetchLatestRelease()
            val initialRel = relRes.getOrNull()
            if (initialRel == null) {
                val errMsg = relRes.exceptionOrNull()?.message ?: "ネットワークエラー"
                updateState {
                    it.copy(
                        busy = false,
                        polling = false,
                        progress = 0,
                        heroTitle = "確認できませんでした",
                        heroSubtitle = "通信環境をご確認のうえ、もう一度お試しください。",
                        progressLabel = "エラーが発生しました",
                        primaryLabel = "アップデートを確認",
                        primaryAccent = true,
                        step3State = StepState.ERROR,
                        step3Detail = errMsg
                    )
                }
                return@launch
            }

            val alreadyNewer = isRemoteNewer(localCode, initialRel.remoteBuildCode)
            if (alreadyNewer) {
                applyReadyReleaseState(initialRel)
                if (includeDriveSync) {
                    postUpdateNotification(
                        appContext,
                        "LunarTerminal のアップデートが届きました",
                        "${initialRel.title} をインストールできます。タップして更新センターを開きます。"
                    )
                }
                return@launch
            }

            // ビルド実行中 or いま変更をプッシュした場合は、時間制限付きでバックグラウンド自動監視へ
            val shouldAutoPoll = includeDriveSync && (buildActive || pushedCount > 0)
            if (!shouldAutoPoll) {
                if (buildActive) {
                    updateState {
                        it.copy(
                            busy = false,
                            polling = false,
                            latestRelease = initialRel,
                            progress = 72,
                            heroTitle = "新しいアプリを作成中です",
                            heroSubtitle = "「アップデートを確認」を押すと、完成するまでバックグラウンドで見守って通知します。",
                            progressLabel = "クラウドビルド実行中…",
                            primaryLabel = "完成をバックグラウンドで待つ",
                            primaryAccent = true,
                            step3State = StepState.DONE,
                            step3Detail = "現在の配布版は ${initialRel.title} です"
                        )
                    }
                } else {
                    updateState {
                        it.copy(
                            busy = false,
                            polling = false,
                            latestRelease = initialRel,
                            progress = 100,
                            heroTitle = "LunarTerminal は最新です",
                            heroSubtitle = "最新バージョン（${initialRel.title}）をお使いです。",
                            progressLabel = "すべての確認が完了しました",
                            primaryLabel = "アップデートを確認",
                            primaryAccent = true,
                            step3State = StepState.DONE,
                            step3Detail = "配布中の最新版は ${initialRel.title} です"
                        )
                    }
                }
                return@launch
            }

            // --- 自動ポーリング（最大6分間・15秒おきに新しいAPKの完成を確認） ---
            val pollStartedMs = System.currentTimeMillis()
            val deadlineMs = pollStartedMs + MAX_POLL_DURATION_MS
            updateState {
                it.copy(
                    busy = false,
                    polling = true,
                    latestRelease = initialRel,
                    progress = 72,
                    heroTitle = "新しいアプリを作成中です",
                    heroSubtitle = "このままホーム画面に戻っても大丈夫です。完成したら通知でお知らせします。",
                    progressLabel = "バックグラウンドで自動確認中…（残り 6:00）",
                    primaryLabel = "今すぐ再チェック",
                    primaryAccent = true,
                    step2State = StepState.BUILDING,
                    step2Detail = "クラウドでビルド中… 完成を自動で待っています",
                    step3State = StepState.RUNNING,
                    step3Detail = "新しい APK の公開を待機しています…"
                )
            }

            while (System.currentTimeMillis() < deadlineMs) {
                // 1秒ごとに残り時間をなめらかに更新しつつ、15秒ごとにAPIへ問い合わせ
                val stepDeadline = (System.currentTimeMillis() + POLL_INTERVAL_MS).coerceAtMost(deadlineMs)
                while (System.currentTimeMillis() < stepDeadline) {
                    val remSec = ((deadlineMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                    val elapsedRatio = ((System.currentTimeMillis() - pollStartedMs).toFloat() / MAX_POLL_DURATION_MS.toFloat())
                        .coerceIn(0f, 1f)
                    val barPct = (72 + (elapsedRatio * 24f).toInt()).coerceIn(72, 96)
                    val mm = remSec / 60L
                    val ss = remSec % 60L
                    updateState {
                        it.copy(
                            progress = barPct,
                            progressLabel = String.format(Locale.US, "バックグラウンドで自動確認中…（残り %d:%02d）", mm, ss)
                        )
                    }
                    delay(1000L)
                }

                val latestRel = fetchLatestRelease().getOrNull()
                if (latestRel != null && isRemoteNewer(localCode, latestRel.remoteBuildCode)) {
                    applyReadyReleaseState(latestRel)
                    postUpdateNotification(
                        appContext,
                        "LunarTerminal の新しいバージョンが完成しました",
                        "${latestRel.title} をインストールできます。タップして更新センターを開きます。"
                    )
                    return@launch
                }

                val runCheck = fetchLatestCloudBuildRun().getOrNull()
                if (runCheck != null && !runCheck.isActive &&
                    (runCheck.conclusion.equals("failure", ignoreCase = true) ||
                        runCheck.conclusion.equals("cancelled", ignoreCase = true))
                ) {
                    if (runCheck.conclusion.equals("failure", ignoreCase = true)) {
                        delay(3_000L)
                    }
                    val errLog = if (runCheck.conclusion.equals("failure", ignoreCase = true)) {
                        fetchLatestBuildErrorLog()
                    } else null
                    updateState {
                        it.copy(
                            busy = false,
                            polling = false,
                            progress = 0,
                            heroTitle = "ビルドが完了できませんでした",
                            heroSubtitle = if (!errLog.isNullOrBlank()) {
                                "下の赤いカードからエラーログをワンタップでコピーしてチャットに送れます。"
                            } else {
                                "GitHub Actions でエラーが発生しました。下の「ビルド状況を見る」から確認できます。"
                            },
                            progressLabel = "ビルド停止（${runCheck.conclusion}）",
                            primaryLabel = "アップデートを確認",
                            primaryAccent = true,
                            step2State = StepState.ERROR,
                            step2Detail = "クラウドビルドが ${runCheck.conclusion} で終了しました",
                            step3State = StepState.WAITING,
                            step3Detail = "新しい APK は作成されませんでした",
                            buildErrorLog = errLog
                        )
                    }
                    postUpdateNotification(
                        appContext,
                        "LunarTerminal のビルドに失敗しました",
                        "タップしてエラーログを確認・コピーできます。"
                    )
                    return@launch
                }
            }

            // 6分の制限時間に到達
            updateState {
                it.copy(
                    busy = false,
                    polling = false,
                    progress = 95,
                    heroTitle = "確認の待機時間を過ぎました",
                    heroSubtitle = "まだビルドが続いている可能性があります。少し置いてからもう一度お試しください。",
                    progressLabel = "自動待機が時間上限（6分）に達しました",
                    primaryLabel = "アップデートを確認",
                    primaryAccent = true,
                    step2State = StepState.WAITING,
                    step2Detail = "自動監視を終了しました（再確認できます）",
                    step3State = StepState.WAITING,
                    step3Detail = "新しい APK はまだ公開されていませんでした"
                )
            }
        }
    }

    private fun applyReadyReleaseState(rel: LunarReleaseInfo) {
        updateState {
            it.copy(
                busy = false,
                polling = false,
                latestRelease = rel,
                progress = 100,
                heroTitle = "新しいアップデートがあります",
                heroSubtitle = "${rel.title} が届いています。下のボタンからそのまま更新できます。",
                progressLabel = "アップデート準備完了",
                primaryLabel = "もう一度確認する",
                primaryAccent = false,
                step2State = StepState.DONE,
                step2Detail = "最新のビルドが完了しました",
                step3State = StepState.DONE,
                step3Detail = "新しいバージョン（${rel.title}）が見つかりました"
            )
        }
    }

    private fun cancelBackgroundWait() {
        backgroundJob?.cancel()
        backgroundJob = null
        updateState {
            it.copy(
                busy = false,
                polling = false,
                downloading = false,
                progressIndeterminate = false,
                progressLabel = "バックグラウンド待機を中止しました",
                primaryLabel = "アップデートを確認",
                primaryAccent = true,
                step2State = if (it.step2State == StepState.BUILDING || it.step2State == StepState.RUNNING) StepState.WAITING else it.step2State,
                step3State = if (it.step3State == StepState.RUNNING) StepState.WAITING else it.step3State
            )
        }
    }

    /**
     * Apple Music 風の繊細で滑らかな回転スピナー View（絵文字を使わず Canvas で描画）
     */
    private class AppleSpinnerView(context: Context, private val strokeColor: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = strokeColor
        }
        private val arcRect = RectF()
        private var spinAnim: ObjectAnimator? = null

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val stroke = (width * 0.13f).coerceAtLeast(3f)
            paint.strokeWidth = stroke
            val inset = stroke * 0.8f
            arcRect.set(inset, inset, width - inset, height - inset)
            canvas.drawArc(arcRect, -90f, 265f, false, paint)
        }

        fun setSpinning(active: Boolean) {
            if (active) {
                visibility = VISIBLE
                if (spinAnim == null) {
                    spinAnim = ObjectAnimator.ofFloat(this, "rotation", 0f, 360f).apply {
                        duration = 850L
                        repeatCount = ValueAnimator.INFINITE
                        interpolator = LinearInterpolator()
                        start()
                    }
                } else if (spinAnim?.isRunning != true) {
                    spinAnim?.start()
                }
            } else {
                spinAnim?.cancel()
                visibility = GONE
            }
        }

        override fun onDetachedFromWindow() {
            spinAnim?.cancel()
            spinAnim = null
            super.onDetachedFromWindow()
        }
    }

    fun showUpdateCenterDialog(context: Context) {
        val appContext = context.applicationContext
        val dp = context.resources.displayMetrics.density
        var progressAnim: ObjectAnimator? = null

        val (localName, localCode) = getCurrentVersionInfo(context)

        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_BG
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // ナビゲーションバー
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
        }
        navBar.addView(TextView(context).apply {
            text = "‹ 戻る"
            textSize = 16.5f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((6 * dp).toInt(), (6 * dp).toInt(), (14 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(navBar)

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (36 * dp).toInt())
        }

        fun makeStyledProgressBar(fillColor: Int = COLOR_ACCENT): ProgressBar {
            val track = GradientDrawable().apply {
                cornerRadius = 999f * dp
                setColor(COLOR_TRACK)
            }
            val fillShape = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(fillColor, COLOR_ACCENT_SOFT)
            ).apply {
                cornerRadius = 999f * dp
            }
            val progressClip = ClipDrawable(fillShape, Gravity.START, ClipDrawable.HORIZONTAL)
            val layer = LayerDrawable(arrayOf(track, progressClip)).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            return ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                progressDrawable = layer
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (7 * dp).toInt()
                ).apply {
                    topMargin = (14 * dp).toInt()
                }
            }
        }

        fun animateProgress(bar: ProgressBar, target: Int, durationMs: Long = 320L) {
            progressAnim?.cancel()
            val clamped = target.coerceIn(0, 100)
            if (bar.progress == clamped) {
                return
            }
            progressAnim = ObjectAnimator.ofInt(bar, "progress", bar.progress, clamped).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator()
                start()
            }
        }

        fun makePillButton(label: String, bgColor: Int, textColor: Int = Color.WHITE): TextView =
            TextView(context).apply {
                text = label
                textSize = 15f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                background = GradientDrawable().apply {
                    cornerRadius = 999f * dp
                    setColor(bgColor)
                }
                setPadding((18 * dp).toInt(), (14 * dp).toInt(), (18 * dp).toInt(), (14 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (14 * dp).toInt()
                }
            }

        // === 1. Apple Music 風 ヒーローカード ===
        val heroCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(COLOR_CARD_HERO_TOP, COLOR_CARD_HERO_MID, COLOR_CARD)
            ).apply {
                cornerRadius = 26f * dp
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding((22 * dp).toInt(), (26 * dp).toInt(), (22 * dp).toInt(), (22 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (16 * dp).toInt()
            }
        }

        val emblem = TextView(context).apply {
            text = "✦"
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(COLOR_ACCENT, COLOR_ACCENT_SOFT)
            ).apply {
                cornerRadius = 20f * dp
            }
            layoutParams = LinearLayout.LayoutParams((68 * dp).toInt(), (68 * dp).toInt())
        }
        heroCard.addView(emblem)

        heroCard.addView(TextView(context).apply {
            text = "LunarTerminal"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding(0, (14 * dp).toInt(), 0, 0)
        })

        heroCard.addView(TextView(context).apply {
            text = "現在 v$localName  •  build $localCode"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_SECONDARY)
            background = GradientDrawable().apply {
                cornerRadius = 999f * dp
                setColor(0x18FFFFFF)
            }
            setPadding((12 * dp).toInt(), (5 * dp).toInt(), (12 * dp).toInt(), (5 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        })

        val tvHeroTitle = TextView(context).apply {
            textSize = 17.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(0, (18 * dp).toInt(), 0, 0)
        }
        heroCard.addView(tvHeroTitle)

        val tvHeroSubtitle = TextView(context).apply {
            textSize = 13.5f
            gravity = Gravity.CENTER
            setLineSpacing(4f * dp, 1f)
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt(), 0)
        }
        heroCard.addView(tvHeroSubtitle)

        val progressBar = makeStyledProgressBar(COLOR_ACCENT)
        heroCard.addView(progressBar)

        val tvProgressLabel = TextView(context).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }
        heroCard.addView(tvProgressLabel)

        val btnPrimary = makePillButton("アップデートを確認", COLOR_ACCENT, Color.WHITE)
        heroCard.addView(btnPrimary)

        val btnInstall = makePillButton("↓ 今すぐアップデート", COLOR_SUCCESS, Color.BLACK).apply {
            visibility = View.GONE
        }
        heroCard.addView(btnInstall)

        val tvCancelWait = TextView(context).apply {
            text = "バックグラウンド待機を中止"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_MUTED)
            setPadding((10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt(), (2 * dp).toInt())
            visibility = View.GONE
            setOnClickListener { cancelBackgroundWait() }
        }
        heroCard.addView(tvCancelWait)

        body.addView(heroCard)

        // === 2. 今なにをしているかが見えるステップカード ===
        val stepsCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 22f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding((18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (16 * dp).toInt()
            }
        }

        stepsCard.addView(TextView(context).apply {
            text = "確認のステップ"
            textSize = 14f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(0, 0, 0, (12 * dp).toInt())
        })

        data class StepRowHolder(
            val badgeContainer: FrameLayout,
            val badgeLabel: TextView,
            val spinner: AppleSpinnerView,
            val detail: TextView
        )

        fun addStepRow(stepNumber: String, titleText: String, isLast: Boolean): StepRowHolder {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, if (isLast) 0 else (12 * dp).toInt())
            }
            val badgeSize = (30 * dp).toInt()
            val badgeContainer = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(COLOR_ELEVATED)
                }
                layoutParams = LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
                    marginEnd = (12 * dp).toInt()
                }
            }
            val badgeLabel = TextView(context).apply {
                text = stepNumber
                textSize = 12.5f
                gravity = Gravity.CENTER
                setTextColor(COLOR_TEXT_MUTED)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            val spinner = AppleSpinnerView(context, COLOR_ACCENT).apply {
                val pad = (6 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(
                    badgeSize - pad * 2,
                    badgeSize - pad * 2,
                    Gravity.CENTER
                )
                visibility = View.GONE
            }
            badgeContainer.addView(badgeLabel)
            badgeContainer.addView(spinner)

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvTitle = TextView(context).apply {
                text = titleText
                textSize = 14.5f
                setTextColor(COLOR_TEXT_PRIMARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            }
            val tvDetail = TextView(context).apply {
                textSize = 12.5f
                setLineSpacing(2f * dp, 1f)
                setTextColor(COLOR_TEXT_MUTED)
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
            textCol.addView(tvTitle)
            textCol.addView(tvDetail)
            row.addView(badgeContainer)
            row.addView(textCol)
            stepsCard.addView(row)
            return StepRowHolder(badgeContainer, badgeLabel, spinner, tvDetail)
        }

        val step1 = addStepRow("1", "ドライブの変更をチェック", false)
        val step2 = addStepRow("2", "クラウドのビルド状況", false)
        val step3 = addStepRow("3", "最新バージョンの確認", true)

        fun renderStep(holder: StepRowHolder, indexLabel: String, state: StepState, detailText: String) {
            holder.detail.text = detailText
            val bg = holder.badgeContainer.background as? GradientDrawable
            when (state) {
                StepState.WAITING -> {
                    holder.spinner.setSpinning(false)
                    holder.badgeLabel.visibility = View.VISIBLE
                    holder.badgeLabel.text = indexLabel
                    holder.badgeLabel.setTextColor(COLOR_TEXT_MUTED)
                    bg?.setColor(COLOR_ELEVATED)
                    holder.detail.setTextColor(COLOR_TEXT_MUTED)
                }
                StepState.RUNNING, StepState.BUILDING -> {
                    holder.badgeLabel.visibility = View.GONE
                    holder.spinner.setSpinning(true)
                    bg?.setColor(COLOR_ACCENT_TINT)
                    holder.detail.setTextColor(COLOR_ACCENT_SOFT)
                }
                StepState.DONE -> {
                    holder.spinner.setSpinning(false)
                    holder.badgeLabel.visibility = View.VISIBLE
                    holder.badgeLabel.text = "✓"
                    holder.badgeLabel.setTextColor(Color.BLACK)
                    bg?.setColor(COLOR_SUCCESS)
                    holder.detail.setTextColor(COLOR_TEXT_SECONDARY)
                }
                StepState.ERROR -> {
                    holder.spinner.setSpinning(false)
                    holder.badgeLabel.visibility = View.VISIBLE
                    holder.badgeLabel.text = "!"
                    holder.badgeLabel.setTextColor(Color.WHITE)
                    bg?.setColor(COLOR_DANGER)
                    holder.detail.setTextColor(COLOR_DANGER)
                }
            }
        }

        body.addView(stepsCard)

        // === 2.5 ビルドエラー回収カード（失敗時のみ表示） ===
        val buildErrorCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(0xFF231216.toInt())
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x66FF453A)
            }
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }
        buildErrorCard.addView(TextView(context).apply {
            text = "ビルドエラー詳細（自動回収）"
            textSize = 13.5f
            setTextColor(COLOR_DANGER)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        val tvBuildErrorExcerpt = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(0xFFFFD6D6.toInt())
            setLineSpacing(2f * dp, 1f)
            maxLines = 10
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, (8 * dp).toInt(), 0, (12 * dp).toInt())
        }
        buildErrorCard.addView(tvBuildErrorExcerpt)
        val btnCopyBuildError = makePillButton("エラーログをコピーしてGeminiへ送る", COLOR_DANGER, Color.WHITE).apply {
            setOnClickListener {
                val raw = uiState.buildErrorLog.orEmpty()
                copyBuildErrorWithLengthGuard(context, raw)
            }
        }
        buildErrorCard.addView(btnCopyBuildError)
        body.addView(buildErrorCard)

        // === 2.6 直前のクラッシュログカード（保存がある場合のみ表示） ===
        val crashCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), 0x55FF9F0A)
            }
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }
        crashCard.addView(TextView(context).apply {
            text = "保存済みのクラッシュログ"
            textSize = 13.5f
            setTextColor(0xFFFF9F0A.toInt())
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        val tvCrashPreview = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(COLOR_TEXT_SECONDARY)
            maxLines = 5
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, (6 * dp).toInt(), 0, (10 * dp).toInt())
        }
        crashCard.addView(tvCrashPreview)
        val crashBtnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCopyCrash = makePillButton("クラッシュログをコピー", COLOR_ELEVATED, COLOR_TEXT_PRIMARY).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * dp).toInt()
            }
            setOnClickListener {
                LunarCrashReporter.copyCrashForGemini(context)
            }
        }
        val btnClearCrash = makePillButton("消去", COLOR_BG, COLOR_TEXT_MUTED).apply {
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            setOnClickListener {
                LunarCrashReporter.clearCrash(context)
                crashCard.visibility = View.GONE
                Toast.makeText(context, "クラッシュログを消去しました", Toast.LENGTH_SHORT).show()
            }
        }
        crashBtnRow.addView(btnCopyCrash)
        crashBtnRow.addView(btnClearCrash)
        crashCard.addView(crashBtnRow)
        body.addView(crashCard)

        // === 3. リリース詳細メモ ===
        val releaseNoteCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }
        val tvReleaseNoteTitle = TextView(context).apply {
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        }
        val tvReleaseNoteBody = TextView(context).apply {
            textSize = 12.5f
            setLineSpacing(3f * dp, 1f)
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        releaseNoteCard.addView(tvReleaseNoteTitle)
        releaseNoteCard.addView(tvReleaseNoteBody)
        body.addView(releaseNoteCard)

        // === 4. ひかえめな管理リンク ===
        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        fun addFooterLink(label: String, onClick: () -> Unit): TextView {
            val tv = TextView(context).apply {
                text = label
                textSize = 12.5f
                setTextColor(COLOR_TEXT_MUTED)
                setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
                setOnClickListener { onClick() }
            }
            footerRow.addView(tv)
            return tv
        }

        val tvGasSetting = addFooterLink("クラウド連携設定") {
            val input = EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                hint = "https://script.google.com/macros/s/.../exec?key=..."
                setText(getSavedGasTriggerUrl(context))
            }
            AlertDialog.Builder(context)
                .setTitle("クラウド連携 URL")
                .setMessage("ドライブの変更を自動で送るための Apps Script URL を貼り付けてください。")
                .setView(input)
                .setPositiveButton("保存") { _, _ ->
                    saveGasTriggerUrl(context, input.text.toString())
                    Toast.makeText(context, "連携 URL を保存しました", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
        footerRow.addView(TextView(context).apply {
            text = "・"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_MUTED)
        })
        addFooterLink("ビルド状況を見る") {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ACTIONS_WEB_URL))) }
        }
        footerRow.addView(TextView(context).apply {
            text = "・"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_MUTED)
        })
        addFooterLink("配布ページ") {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_WEB_URL))) }
        }
        body.addView(footerRow)

        fun render(state: UpdaterUiState) {
            tvHeroTitle.text = state.heroTitle
            tvHeroSubtitle.text = state.heroSubtitle
            tvProgressLabel.text = state.progressLabel
            progressBar.isIndeterminate = state.progressIndeterminate
            if (!state.progressIndeterminate) {
                animateProgress(progressBar, state.progress)
            }

            btnPrimary.text = state.primaryLabel
            btnPrimary.isEnabled = !state.busy && !state.downloading
            btnPrimary.alpha = if (btnPrimary.isEnabled) 1f else 0.55f
            (btnPrimary.background as? GradientDrawable)?.setColor(
                if (state.primaryAccent) COLOR_ACCENT else COLOR_ELEVATED
            )

            tvCancelWait.visibility = if (state.polling) View.VISIBLE else View.GONE
            tvGasSetting.isEnabled = !state.busy && !state.downloading

            renderStep(step1, "1", state.step1State, state.step1Detail)
            renderStep(step2, "2", state.step2State, state.step2Detail)
            renderStep(step3, "3", state.step3State, state.step3Detail)

            val errText = state.buildErrorLog
            if (!errText.isNullOrBlank()) {
                buildErrorCard.visibility = View.VISIBLE
                tvBuildErrorExcerpt.text = errText
            } else {
                buildErrorCard.visibility = View.GONE
            }

            val savedCrash = LunarCrashReporter.readLastCrash(context)
            if (!savedCrash.isNullOrBlank()) {
                crashCard.visibility = View.VISIBLE
                tvCrashPreview.text = savedCrash.lineSequence().take(6).joinToString("\n")
            } else {
                crashCard.visibility = View.GONE
            }

            val rel = state.latestRelease
            if (rel != null) {
                val sizeMb = if (rel.apkSizeBytes > 0L) {
                    String.format(Locale.US, "%.1f MB", rel.apkSizeBytes / (1024.0 * 1024.0))
                } else {
                    ""
                }
                val detailLines = buildList {
                    if (!rel.apkName.isNullOrBlank()) {
                        add("${rel.apkName}${if (sizeMb.isNotEmpty()) " ($sizeMb)" else ""}")
                    }
                    if (rel.releaseNotes.isNotBlank()) {
                        add(rel.releaseNotes.take(220))
                    }
                }
                if (detailLines.isNotEmpty()) {
                    tvReleaseNoteTitle.text = "最新リリース: ${rel.title}"
                    tvReleaseNoteBody.text = detailLines.joinToString("\n")
                    releaseNoteCard.visibility = View.VISIBLE
                }

                val newer = isRemoteNewer(localCode, rel.remoteBuildCode)
                if (!rel.apkDownloadUrl.isNullOrBlank() && !state.busy) {
                    btnInstall.visibility = View.VISIBLE
                    btnInstall.isEnabled = !state.downloading
                    btnInstall.alpha = if (state.downloading) 0.55f else 1f
                    if (state.downloadedApkFile != null && state.downloadedApkFile.isFile &&
                        state.downloadedApkFile.name == (rel.apkName ?: "LunarTerminal-${rel.tagName}.apk")
                    ) {
                        btnInstall.text = "インストーラーを開く (${rel.tagName})"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_SUCCESS)
                        btnInstall.setTextColor(Color.BLACK)
                    } else if (newer) {
                        btnInstall.text = "↓ 今すぐアップデート (${rel.tagName})"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_SUCCESS)
                        btnInstall.setTextColor(Color.BLACK)
                    } else {
                        btnInstall.text = "最新版を再インストール (${rel.tagName})"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_ELEVATED)
                        btnInstall.setTextColor(COLOR_TEXT_SECONDARY)
                    }
                } else {
                    btnInstall.visibility = View.GONE
                }
            } else {
                releaseNoteCard.visibility = View.GONE
                btnInstall.visibility = View.GONE
            }
        }

        btnPrimary.setOnClickListener {
            startUnifiedCheckInBackground(appContext, includeDriveSync = true)
        }

        btnInstall.setOnClickListener {
            val rel = uiState.latestRelease ?: return@setOnClickListener
            val apkUrl = rel.apkDownloadUrl ?: return@setOnClickListener
            val apkName = rel.apkName ?: "LunarTerminal-${rel.tagName}.apk"
            val cached = uiState.downloadedApkFile
            if (cached != null && cached.isFile && cached.name == apkName) {
                launchApkInstaller(context, cached)
                return@setOnClickListener
            }

            backgroundJob?.cancel()
            backgroundJob = updaterScope.launch {
                updateState {
                    it.copy(
                        busy = false,
                        polling = false,
                        downloading = true,
                        progressIndeterminate = false,
                        progress = 0,
                        heroTitle = "アップデートをダウンロード中",
                        heroSubtitle = "完了するとインストーラーが開きます。",
                        progressLabel = "0%  •  接続中…",
                        primaryLabel = "ダウンロード中…",
                        step3State = StepState.RUNNING,
                        step3Detail = "最新アプリをダウンロードしています…"
                    )
                }

                val dl = downloadApk(appContext, apkUrl, apkName, rel.apkSizeBytes) { got, total ->
                    updaterScope.launch {
                        if (total > 0L) {
                            val pct = ((got * 100L) / total).toInt().coerceIn(0, 100)
                            val gotMb = String.format(Locale.US, "%.1f", got / (1024.0 * 1024.0))
                            val totMb = String.format(Locale.US, "%.1f", total / (1024.0 * 1024.0))
                            updateState {
                                it.copy(
                                    progressIndeterminate = false,
                                    progress = pct,
                                    progressLabel = "$pct%  •  $gotMb / $totMb MB"
                                )
                            }
                        } else {
                            updateState {
                                it.copy(
                                    progressIndeterminate = true,
                                    progressLabel = "ダウンロード中…"
                                )
                            }
                        }
                    }
                }

                dl.onSuccess { file ->
                    updateState {
                        it.copy(
                            downloading = false,
                            downloadedApkFile = file,
                            progressIndeterminate = false,
                            progress = 100,
                            heroTitle = "ダウンロード完了",
                            heroSubtitle = "インストーラーが開きます。画面の案内にそって更新してください。",
                            progressLabel = "100%  •  インストール準備完了",
                            primaryLabel = "もう一度確認する",
                            step3State = StepState.DONE,
                            step3Detail = "ダウンロードが完了しました"
                        )
                    }
                    launchApkInstaller(appContext, file)
                }.onFailure { err ->
                    updateState {
                        it.copy(
                            downloading = false,
                            progressIndeterminate = false,
                            progress = 0,
                            heroTitle = "ダウンロードに失敗しました",
                            heroSubtitle = err.message ?: "もう一度お試しください。",
                            progressLabel = "ダウンロード中断",
                            primaryLabel = "アップデートを確認",
                            primaryAccent = true,
                            step3State = StepState.ERROR,
                            step3Detail = "ダウンロードに失敗しました"
                        )
                    }
                }
            }
        }

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(body)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(scroll)

        stateListener = { s -> render(s) }
        render(uiState)

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            progressAnim?.cancel()
            // バックグラウンド処理は止めず、UIリスナーだけ外す
            stateListener = null
        }
        dialog.show()

        // すでにバックグラウンドで実行/監視中でなければ、現在状況だけ軽く読み込む
        if (backgroundJob?.isActive != true) {
            startUnifiedCheckInBackground(appContext, includeDriveSync = false)
        }
    }

    private fun openHttp(
        urlStr: String,
        acceptHeader: String,
        readTimeoutMs: Int = 20_000,
        ifNoneMatch: String? = null
    ): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", acceptHeader)
            setRequestProperty("User-Agent", "LunarTerminal-Android")
            if (!ifNoneMatch.isNullOrBlank()) {
                setRequestProperty("If-None-Match", ifNoneMatch)
            }
        }
    }

    private fun openHttpFollowingRedirects(
        startUrl: String,
        acceptHeader: String,
        readTimeoutMs: Int = 60_000
    ): HttpURLConnection {
        var current = startUrl
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                setRequestProperty("Accept", acceptHeader)
                setRequestProperty("User-Agent", "LunarTerminal-Android")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) {
                    throw IllegalStateException("リダイレクト先が空でした (HTTP $code)")
                }
                current = URL(URL(current), loc).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("リダイレクト回数が上限を超えました")
    }
}
