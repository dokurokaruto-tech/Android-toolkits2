package com.example.kennys_dokidoki_wallpaper

import android.animation.ObjectAnimator
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
 * 1つのボタンで「ドライブ変更の反映 → クラウドビルド確認 → 最新アプリ確認・更新」を
 * やさしいステップ表示とプログレスバーで案内します。
 */
internal object LunarTerminalUpdater {

    private const val GITHUB_OWNER = "dokurokaruto-tech"
    private const val GITHUB_REPO = "LunarTerminal"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val LATEST_RUNS_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/actions/runs?per_page=1"
    private const val ACTIONS_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/actions"
    private const val RELEASES_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

    private const val PREFS_NAME = "lunar_terminal_updater_prefs"
    private const val KEY_GAS_TRIGGER_URL = "gas_sync_trigger_url"
    private const val APK_CACHE_DIR = "apk_updates"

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
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_WARN = 0xFFFF9F0A.toInt()
    private const val COLOR_DANGER = 0xFFFF453A.toInt()

    private val BUILD_CODE_REGEX = Regex("""-b(\d+)""", RegexOption.IGNORE_CASE)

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
            val conn = openHttp(LATEST_RELEASE_API, acceptHeader = "application/vnd.github+json")
            val code = conn.responseCode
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
            LunarReleaseInfo(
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
        }
    }

    suspend fun fetchLatestCloudBuildRun(): Result<CloudBuildRunInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = openHttp(LATEST_RUNS_API, acceptHeader = "application/vnd.github+json")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299) {
                throw IllegalStateException("ビルド状況の取得に失敗しました (HTTP $code)")
            }
            val runs = JSONObject(body).optJSONArray("workflow_runs")
            if (runs == null || runs.length() == 0) {
                null
            } else {
                val latest = runs.optJSONObject(0) ?: return@runCatching null
                CloudBuildRunInfo(
                    status = latest.optString("status", ""),
                    conclusion = latest.optString("conclusion", ""),
                    htmlUrl = latest.optString("html_url", ACTIONS_WEB_URL).ifBlank { ACTIONS_WEB_URL }
                )
            }
        }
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

    private enum class StepState {
        WAITING,
        RUNNING,
        DONE,
        INFO,
        ERROR
    }

    fun showUpdateCenterDialog(context: Context) {
        val dp = context.resources.displayMetrics.density
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var activeJob: Job? = null
        var latestRelease: LunarReleaseInfo? = null
        var downloadedApkFile: File? = null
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
            text = "‹ 設定"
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
                    (8 * dp).toInt()
                ).apply {
                    topMargin = (14 * dp).toInt()
                }
            }
        }

        fun animateProgress(bar: ProgressBar, target: Int, durationMs: Long = 380L) {
            progressAnim?.cancel()
            val clamped = target.coerceIn(0, 100)
            progressAnim = ObjectAnimator.ofInt(bar, "progress", bar.progress, clamped).apply {
                duration = durationMs
                interpolator = DecelerateInterpolator()
                start()
            }
        }

        fun makePillButton(label: String, bgColor: Int, textColor: Int = Color.WHITE): TextView =
            TextView(context).apply {
                text = label
                textSize = 15.5f
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                background = GradientDrawable().apply {
                    cornerRadius = 999f * dp
                    setColor(bgColor)
                }
                setPadding((20 * dp).toInt(), (14 * dp).toInt(), (20 * dp).toInt(), (14 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (16 * dp).toInt()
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

        // アプリアイコン風エンブレム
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

        // 現在のバージョンピル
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
            text = "アップデートの準備をしています"
            textSize = 17.5f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding(0, (18 * dp).toInt(), 0, 0)
        }
        heroCard.addView(tvHeroTitle)

        val tvHeroSubtitle = TextView(context).apply {
            text = "ボタンを押すと、ドライブの変更確認から最新版のチェックまでまとめて行います。"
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
            text = "待機中"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }
        heroCard.addView(tvProgressLabel)

        // メイン統合ボタン（これ1つで全部確認）
        val btnPrimary = makePillButton("アップデートを確認", COLOR_ACCENT, Color.WHITE)
        heroCard.addView(btnPrimary)

        // 新バージョンがあるときだけ出現するダウンロード＆更新ボタン
        val btnInstall = makePillButton("↓ 今すぐアップデート", COLOR_SUCCESS, Color.BLACK).apply {
            visibility = View.GONE
        }
        heroCard.addView(btnInstall)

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
            val badge: TextView,
            val title: TextView,
            val detail: TextView
        )

        fun addStepRow(stepNumber: String, titleText: String, initialDetail: String, isLast: Boolean): StepRowHolder {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, if (isLast) 0 else (12 * dp).toInt())
            }
            val badge = TextView(context).apply {
                text = stepNumber
                textSize = 12.5f
                gravity = Gravity.CENTER
                setTextColor(COLOR_TEXT_SECONDARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(COLOR_ELEVATED)
                }
                layoutParams = LinearLayout.LayoutParams((28 * dp).toInt(), (28 * dp).toInt()).apply {
                    marginEnd = (12 * dp).toInt()
                }
            }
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
                text = initialDetail
                textSize = 12.5f
                setLineSpacing(2f * dp, 1f)
                setTextColor(COLOR_TEXT_MUTED)
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
            textCol.addView(tvTitle)
            textCol.addView(tvDetail)
            row.addView(badge)
            row.addView(textCol)
            stepsCard.addView(row)
            return StepRowHolder(badge, tvTitle, tvDetail)
        }

        val step1 = addStepRow("1", "ドライブの変更をチェック", "Googleドライブの新しい更新を探します", false)
        val step2 = addStepRow("2", "クラウドのビルド状況", "新しいアプリが作成中か確認します", false)
        val step3 = addStepRow("3", "最新バージョンの確認", "ダウンロードできる最新アプリを確認します", true)

        fun setStepState(holder: StepRowHolder, indexLabel: String, state: StepState, detailText: String) {
            holder.detail.text = detailText
            val bg = holder.badge.background as? GradientDrawable
            when (state) {
                StepState.WAITING -> {
                    holder.badge.text = indexLabel
                    holder.badge.setTextColor(COLOR_TEXT_MUTED)
                    bg?.setColor(COLOR_ELEVATED)
                    holder.detail.setTextColor(COLOR_TEXT_MUTED)
                }
                StepState.RUNNING -> {
                    holder.badge.text = "●"
                    holder.badge.setTextColor(Color.WHITE)
                    bg?.setColor(COLOR_ACCENT)
                    holder.detail.setTextColor(COLOR_ACCENT_SOFT)
                }
                StepState.DONE -> {
                    holder.badge.text = "✓"
                    holder.badge.setTextColor(Color.BLACK)
                    bg?.setColor(COLOR_SUCCESS)
                    holder.detail.setTextColor(COLOR_TEXT_SECONDARY)
                }
                StepState.INFO -> {
                    holder.badge.text = "⏳"
                    holder.badge.setTextColor(Color.BLACK)
                    bg?.setColor(COLOR_WARN)
                    holder.detail.setTextColor(COLOR_WARN)
                }
                StepState.ERROR -> {
                    holder.badge.text = "!"
                    holder.badge.setTextColor(Color.WHITE)
                    bg?.setColor(COLOR_DANGER)
                    holder.detail.setTextColor(COLOR_DANGER)
                }
            }
        }

        body.addView(stepsCard)

        // === 3. リリース詳細メモ（最新リリースがあるときだけ優しく表示） ===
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
            text = "最新リリースの詳細"
            textSize = 13f
            setTextColor(COLOR_TEXT_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        }
        val tvReleaseNoteBody = TextView(context).apply {
            text = ""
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
            val url = latestRelease?.releasePageUrl ?: RELEASES_WEB_URL
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        }
        body.addView(footerRow)

        fun setButtonsBusy(busy: Boolean, primaryLabel: String? = null) {
            btnPrimary.isEnabled = !busy
            btnPrimary.alpha = if (busy) 0.55f else 1f
            if (primaryLabel != null) {
                btnPrimary.text = primaryLabel
            }
            btnInstall.isEnabled = !busy
            btnInstall.alpha = if (busy) 0.55f else 1f
            tvGasSetting.isEnabled = !busy
        }

        fun updateReleaseCardUi(rel: LunarReleaseInfo, buildActive: Boolean, pushedCount: Int) {
            latestRelease = rel
            val newer = isRemoteNewer(localCode, rel.remoteBuildCode)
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

            when {
                newer && !rel.apkDownloadUrl.isNullOrBlank() -> {
                    tvHeroTitle.text = "新しいアップデートがあります"
                    tvHeroSubtitle.text = "${rel.title} が届いています。下のボタンからそのまま更新できます。"
                    tvProgressLabel.text = "アップデート準備完了"
                    btnInstall.text = "↓ 今すぐアップデート (${rel.tagName})"
                    (btnInstall.background as? GradientDrawable)?.setColor(COLOR_SUCCESS)
                    btnInstall.setTextColor(Color.BLACK)
                    btnInstall.visibility = View.VISIBLE
                    btnPrimary.text = "もう一度確認する"
                    (btnPrimary.background as? GradientDrawable)?.setColor(COLOR_ELEVATED)
                }
                buildActive || pushedCount > 0 -> {
                    tvHeroTitle.text = "新しいアプリを作成中です"
                    tvHeroSubtitle.text = "クラウドで最新バージョンを組み立てています。1〜2分ほど待ってからもう一度確認してください。"
                    tvProgressLabel.text = "クラウドビルド実行中…"
                    btnPrimary.text = "もう一度確認する"
                    (btnPrimary.background as? GradientDrawable)?.setColor(COLOR_ACCENT)
                    if (!rel.apkDownloadUrl.isNullOrBlank()) {
                        btnInstall.text = "現在の最新版 (${rel.tagName}) を再インストール"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_ELEVATED)
                        btnInstall.setTextColor(COLOR_TEXT_SECONDARY)
                        btnInstall.visibility = View.VISIBLE
                    }
                }
                else -> {
                    tvHeroTitle.text = "LunarTerminal は最新です"
                    tvHeroSubtitle.text = "最新バージョン（${rel.title}）をお使いです。"
                    tvProgressLabel.text = "すべての確認が完了しました"
                    btnPrimary.text = "アップデートを確認"
                    (btnPrimary.background as? GradientDrawable)?.setColor(COLOR_ACCENT)
                    if (!rel.apkDownloadUrl.isNullOrBlank()) {
                        btnInstall.text = "同じバージョン (${rel.tagName}) を再インストール"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_ELEVATED)
                        btnInstall.setTextColor(COLOR_TEXT_SECONDARY)
                        btnInstall.visibility = View.VISIBLE
                    }
                }
            }
        }

        /**
         * 1ボタンですべて実行する統合チェック（ドライブ同期 → ビルド状況確認 → 最新リリース確認）
         * @param includeDriveSync true のときドライブ変更のプッシュも同時に行う
         */
        fun runUnifiedCheck(includeDriveSync: Boolean) {
            activeJob?.cancel()
            activeJob = scope.launch {
                setButtonsBusy(true, if (includeDriveSync) "確認しています…" else "最新情報を読み込み中…")
                btnInstall.visibility = View.GONE
                progressBar.isIndeterminate = false
                animateProgress(progressBar, 8, 220L)

                var pushedCount = 0

                // --- Step 1: Googleドライブの変更チェック＆送信 ---
                if (includeDriveSync) {
                    val savedUrl = getSavedGasTriggerUrl(context)
                    if (savedUrl.isBlank()) {
                        setStepState(step1, "1", StepState.INFO, "クラウド連携 URL が未設定のためスキップしました")
                        animateProgress(progressBar, 35)
                    } else {
                        tvHeroTitle.text = "ドライブの変更を確認しています"
                        tvHeroSubtitle.text = "新しいコードがあれば自動でクラウドへ送信します。"
                        tvProgressLabel.text = "ステップ 1 / 3  •  Googleドライブを確認中…"
                        setStepState(step1, "1", StepState.RUNNING, "ドライブの更新ファイルを探しています…")
                        setStepState(step2, "2", StepState.WAITING, "順番に確認します")
                        setStepState(step3, "3", StepState.WAITING, "順番に確認します")
                        animateProgress(progressBar, 22, 600L)

                        val gasRes = triggerDriveToGitHubSync(savedUrl)
                        if (gasRes.ok) {
                            pushedCount = gasRes.changedCount
                            val summary = if (pushedCount > 0) {
                                "${pushedCount}件の変更を送信しました（自動ビルドを開始）"
                            } else {
                                "ドライブに未送信の変更はありませんでした"
                            }
                            setStepState(step1, "1", StepState.DONE, summary)
                        } else {
                            setStepState(step1, "1", StepState.ERROR, gasRes.message)
                        }
                        animateProgress(progressBar, 40)
                        if (pushedCount > 0) {
                            tvProgressLabel.text = "ビルドの開始を待っています…"
                            delay(2500L)
                        }
                    }
                } else {
                    val hasGas = getSavedGasTriggerUrl(context).isNotBlank()
                    setStepState(
                        step1,
                        "1",
                        StepState.WAITING,
                        if (hasGas) "「アップデートを確認」を押すとドライブ同期も実行します" else "下の「クラウド連携設定」で自動同期を有効にできます"
                    )
                    animateProgress(progressBar, 30)
                }

                // --- Step 2: クラウドビルド状況確認 ---
                tvHeroTitle.text = "ビルド状況を確認しています"
                tvHeroSubtitle.text = "クラウドで新しいアプリを作成中かどうかチェックしています。"
                tvProgressLabel.text = "ステップ 2 / 3  •  クラウドビルドを確認中…"
                setStepState(step2, "2", StepState.RUNNING, "クラウドのビルド状況を取得しています…")
                animateProgress(progressBar, 62, 450L)

                var buildActive = false
                val runRes = fetchLatestCloudBuildRun()
                runRes.onSuccess { runInfo ->
                    when {
                        runInfo == null -> {
                            setStepState(step2, "2", StepState.DONE, "ビルド履歴なし")
                        }
                        runInfo.isActive -> {
                            buildActive = true
                            val statusJa = if (runInfo.status.equals("queued", ignoreCase = true)) "開始待ち" else "作成中"
                            setStepState(step2, "2", StepState.INFO, "いま新しいアプリをクラウドで${statusJa}です（通常1〜2分）")
                        }
                        runInfo.conclusion.equals("success", ignoreCase = true) -> {
                            setStepState(step2, "2", StepState.DONE, "最新のビルドは正常に完了しています")
                        }
                        else -> {
                            setStepState(step2, "2", StepState.ERROR, "直前のビルド結果: ${runInfo.conclusion.ifBlank { runInfo.status }}")
                        }
                    }
                }.onFailure {
                    setStepState(step2, "2", StepState.INFO, "ビルド状況を取得できませんでした")
                }

                // --- Step 3: 最新リリース確認 ---
                tvHeroTitle.text = "最新バージョンを確認しています"
                tvHeroSubtitle.text = "インストールできるアプリがあるか確認しています。"
                tvProgressLabel.text = "ステップ 3 / 3  •  最新バージョンを確認中…"
                setStepState(step3, "3", StepState.RUNNING, "配布中の最新アプリを確認しています…")
                animateProgress(progressBar, 86, 400L)

                val relRes = fetchLatestRelease()
                relRes.onSuccess { rel ->
                    val newer = isRemoteNewer(localCode, rel.remoteBuildCode)
                    if (newer) {
                        setStepState(step3, "3", StepState.DONE, "新しいバージョン（${rel.title}）が見つかりました")
                    } else {
                        setStepState(step3, "3", StepState.DONE, "配布中の最新版は ${rel.title} です")
                    }
                    animateProgress(progressBar, 100, 350L)
                    updateReleaseCardUi(rel, buildActive, pushedCount)
                }.onFailure { err ->
                    setStepState(step3, "3", StepState.ERROR, err.message ?: "ネットワークエラー")
                    tvHeroTitle.text = "確認できませんでした"
                    tvHeroSubtitle.text = "通信環境をご確認のうえ、もう一度お試しください。"
                    tvProgressLabel.text = "エラーが発生しました"
                    animateProgress(progressBar, 0, 250L)
                }

                setButtonsBusy(false)
            }
        }

        btnPrimary.setOnClickListener { runUnifiedCheck(includeDriveSync = true) }

        btnInstall.setOnClickListener {
            val cached = downloadedApkFile
            val rel = latestRelease ?: return@setOnClickListener
            val apkUrl = rel.apkDownloadUrl ?: return@setOnClickListener
            val apkName = rel.apkName ?: "LunarTerminal-${rel.tagName}.apk"

            if (cached != null && cached.isFile && cached.name == apkName) {
                launchApkInstaller(context, cached)
                return@setOnClickListener
            }

            activeJob?.cancel()
            activeJob = scope.launch {
                setButtonsBusy(true, "ダウンロード中…")
                progressBar.isIndeterminate = false
                progressBar.progress = 0
                tvHeroTitle.text = "アップデートをダウンロード中"
                tvHeroSubtitle.text = "画面を閉じずにそのままお待ちください。"
                tvProgressLabel.text = "0%  •  接続中…"
                setStepState(step3, "3", StepState.RUNNING, "最新アプリをダウンロードしています…")

                val dl = downloadApk(context, apkUrl, apkName, rel.apkSizeBytes) { got, total ->
                    scope.launch {
                        if (total > 0L) {
                            val pct = ((got * 100L) / total).toInt().coerceIn(0, 100)
                            progressBar.progress = pct
                            val gotMb = String.format(Locale.US, "%.1f", got / (1024.0 * 1024.0))
                            val totMb = String.format(Locale.US, "%.1f", total / (1024.0 * 1024.0))
                            tvProgressLabel.text = "$pct%  •  $gotMb / $totMb MB"
                        } else {
                            progressBar.isIndeterminate = true
                            tvProgressLabel.text = "ダウンロード中…"
                        }
                    }
                }

                setButtonsBusy(false)
                dl.onSuccess { file ->
                    downloadedApkFile = file
                    progressBar.isIndeterminate = false
                    animateProgress(progressBar, 100, 250L)
                    tvHeroTitle.text = "ダウンロード完了"
                    tvHeroSubtitle.text = "インストーラーが開きます。画面の案内にそって更新してください。"
                    tvProgressLabel.text = "100%  •  インストール準備完了"
                    setStepState(step3, "3", StepState.DONE, "ダウンロードが完了しました")
                    btnInstall.text = "インストーラーをもう一度開く"
                    launchApkInstaller(context, file)
                }.onFailure { err ->
                    progressBar.isIndeterminate = false
                    animateProgress(progressBar, 0, 250L)
                    tvHeroTitle.text = "ダウンロードに失敗しました"
                    tvHeroSubtitle.text = err.message ?: "もう一度お試しください。"
                    tvProgressLabel.text = "ダウンロード中断"
                    setStepState(step3, "3", StepState.ERROR, "ダウンロードに失敗しました")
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

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            progressAnim?.cancel()
            activeJob?.cancel()
        }
        dialog.show()

        // 開いた直後は最新リリース＆ビルド状況を軽快にチェック（ボタンを押せばドライブ同期もまとめて実行）
        runUnifiedCheck(includeDriveSync = false)
    }

    private fun openHttp(
        urlStr: String,
        acceptHeader: String,
        readTimeoutMs: Int = 20_000
    ): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = readTimeoutMs
            setRequestProperty("Accept", acceptHeader)
            setRequestProperty("User-Agent", "LunarTerminal-Android")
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
