package com.example.kennys_dokidoki_wallpaper

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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

/**
 * LunarTerminal のアプリ内ワンタップ更新（GitHub Releases から最新 APK を取得・インストール）と、
 * GAS Web アプリ経由の Drive → GitHub ビルド送信をまとめて扱うモジュール。
 */
internal object LunarTerminalUpdater {

    private const val GITHUB_OWNER = "dokurokaruto-tech"
    private const val GITHUB_REPO = "LunarTerminal"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val ACTIONS_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/actions"
    private const val RELEASES_WEB_URL = "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"

    private const val PREFS_NAME = "lunar_terminal_updater_prefs"
    private const val KEY_GAS_TRIGGER_URL = "gas_sync_trigger_url"
    private const val APK_CACHE_DIR = "apk_updates"

    private const val COLOR_BG = 0xFF0B0B0D.toInt()
    private const val COLOR_CARD = 0xFF18181B.toInt()
    private const val COLOR_ELEVATED = 0xFF232328.toInt()
    private const val COLOR_BORDER = 0xFF26262A.toInt()
    private const val COLOR_TEXT_PRIMARY = 0xFFF5F5F7.toInt()
    private const val COLOR_TEXT_SECONDARY = 0xFF8E8E93.toInt()
    private const val COLOR_ACCENT = 0xFF5AC8FA.toInt()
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
                throw IllegalStateException("GitHub Releases の取得に失敗しました (HTTP $code)")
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
                    throw IllegalStateException("APK のダウンロードに失敗しました (HTTP $code)")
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
                            if (now - lastReportMs >= 120L) {
                                lastReportMs = now
                                onProgress(received, total)
                            }
                        }
                        output.flush()
                    }
                }
                onProgress(received, if (total > 0L) total else received)
                if (!tmpFile.isFile || tmpFile.length() <= 0L) {
                    throw IllegalStateException("ダウンロードされた APK が空でした")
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
            return@withContext GasBuildTriggerResult(false, "GAS Web アプリ URL が未設定です")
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
                    return@runCatching GasBuildTriggerResult(false, "GAS 実行エラー (HTTP $code)")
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
                    GasBuildTriggerResult(true, "同期リクエストを送信しました（GitHub Actions を確認してください）")
                }
            } finally {
                conn.disconnect()
            }
        }.getOrElse { err ->
            GasBuildTriggerResult(false, "通信エラー: ${err.message ?: "不明なエラー"}")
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

    fun showUpdateCenterDialog(context: Context) {
        val dp = context.resources.displayMetrics.density
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var activeJob: Job? = null
        var latestRelease: LunarReleaseInfo? = null
        var downloadedApkFile: File? = null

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
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (6 * dp).toInt())
        }
        navBar.addView(TextView(context).apply {
            text = "‹ 設定"
            textSize = 16.5f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(navBar)

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), (32 * dp).toInt())
        }

        body.addView(TextView(context).apply {
            text = "LunarTerminal 更新センター"
            textSize = 24f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        body.addView(TextView(context).apply {
            text = "現在インストール中: v$localName (build $localCode)"
            textSize = 13.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, (4 * dp).toInt(), 0, (18 * dp).toInt())
        })

        fun makeCard(): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(COLOR_CARD)
                setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_BORDER)
            }
            setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14 * dp).toInt()
            }
        }

        fun makeButton(label: String, bgColor: Int, textColor: Int = Color.WHITE): TextView =
            TextView(context).apply {
                text = label
                textSize = 14.5f
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(bgColor)
                }
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (10 * dp).toInt()
                }
            }

        // === カード1: GitHub Releases 最新APKチェック & ワンタップ更新 ===
        val updateCard = makeCard()
        updateCard.addView(TextView(context).apply {
            text = "アプリ本体のアップデート"
            textSize = 16f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })

        val tvReleaseStatus = TextView(context).apply {
            text = "GitHub Releases を確認中..."
            textSize = 13.5f
            setTextColor(COLOR_ACCENT)
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }
        updateCard.addView(tvReleaseStatus)

        val tvReleaseDetail = TextView(context).apply {
            text = ""
            textSize = 12.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, (6 * dp).toInt(), 0, 0)
            visibility = View.GONE
        }
        updateCard.addView(tvReleaseDetail)

        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (10 * dp).toInt()
            }
        }
        updateCard.addView(progressBar)

        val btnInstall = makeButton("↓ 最新APKをダウンロードして更新", COLOR_SUCCESS)
        btnInstall.visibility = View.GONE
        updateCard.addView(btnInstall)

        val btnRecheck = makeButton("最新バージョンを再確認", COLOR_ELEVATED, COLOR_TEXT_PRIMARY)
        updateCard.addView(btnRecheck)

        val tvOpenReleases = TextView(context).apply {
            text = "GitHub Releases をブラウザで開く ›"
            textSize = 12.5f
            setTextColor(COLOR_ACCENT)
            gravity = Gravity.END
            setPadding(0, (12 * dp).toInt(), 0, 0)
            setOnClickListener {
                val url = latestRelease?.releasePageUrl ?: RELEASES_WEB_URL
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }
            }
        }
        updateCard.addView(tvOpenReleases)
        body.addView(updateCard)

        // === カード2: Drive → GitHub ビルド送信 (GAS Web アプリ連携) ===
        val gasCard = makeCard()
        gasCard.addView(TextView(context).apply {
            text = "Drive変更をGitHubへ送信（クラウドビルド）"
            textSize = 16f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        })
        gasCard.addView(TextView(context).apply {
            text = "Googleドライブの変更を GitHub へプッシュし、自動で最新APKのビルドを開始します。"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            setPadding(0, (4 * dp).toInt(), 0, 0)
        })

        val tvGasStatus = TextView(context).apply {
            textSize = 12.5f
            setPadding(0, (8 * dp).toInt(), 0, 0)
        }
        fun refreshGasUrlStatus() {
            val saved = getSavedGasTriggerUrl(context)
            if (saved.isBlank()) {
                tvGasStatus.text = "GAS Web アプリ URL 未設定（下のボタンから1回だけ登録）"
                tvGasStatus.setTextColor(COLOR_WARN)
            } else {
                tvGasStatus.text = "連携先設定済み（タップで即プッシュ＆ビルド開始）"
                tvGasStatus.setTextColor(COLOR_TEXT_SECONDARY)
            }
        }
        refreshGasUrlStatus()
        gasCard.addView(tvGasStatus)

        val btnTriggerGas = makeButton("☁️ Drive変更をプッシュしてビルド開始", COLOR_ACCENT, Color.BLACK)
        gasCard.addView(btnTriggerGas)

        val gasBottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (12 * dp).toInt(), 0, 0)
        }
        gasBottomRow.addView(TextView(context).apply {
            text = "GAS URL を設定"
            textSize = 12.5f
            setTextColor(COLOR_TEXT_SECONDARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val input = EditText(context).apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    hint = "https://script.google.com/macros/s/.../exec?key=..."
                    setText(getSavedGasTriggerUrl(context))
                }
                AlertDialog.Builder(context)
                    .setTitle("GAS Web アプリ URL")
                    .setMessage("drive_to_github_sync.gs をデプロイした URL（?key=合言葉 付き）を貼り付けてください。")
                    .setView(input)
                    .setPositiveButton("保存") { _, _ ->
                        saveGasTriggerUrl(context, input.text.toString())
                        refreshGasUrlStatus()
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        })
        gasBottomRow.addView(TextView(context).apply {
            text = "GitHub Actions を見る ›"
            textSize = 12.5f
            setTextColor(COLOR_ACCENT)
            setOnClickListener {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ACTIONS_WEB_URL)))
                }
            }
        })
        gasCard.addView(gasBottomRow)
        body.addView(gasCard)

        fun runReleaseCheck() {
            btnRecheck.isEnabled = false
            btnInstall.visibility = View.GONE
            progressBar.visibility = View.GONE
            tvReleaseStatus.text = "GitHub Releases を確認中..."
            tvReleaseStatus.setTextColor(COLOR_ACCENT)
            tvReleaseDetail.visibility = View.GONE

            activeJob?.cancel()
            activeJob = scope.launch {
                val res = fetchLatestRelease()
                btnRecheck.isEnabled = true
                res.onSuccess { rel ->
                    latestRelease = rel
                    val newer = isRemoteNewer(localCode, rel.remoteBuildCode)
                    val sizeMb = if (rel.apkSizeBytes > 0L) {
                        String.format(Locale.US, "%.1f MB", rel.apkSizeBytes / (1024.0 * 1024.0))
                    } else {
                        ""
                    }
                    if (newer) {
                        tvReleaseStatus.text = "✨ 新しいバージョンがあります: ${rel.title}"
                        tvReleaseStatus.setTextColor(COLOR_SUCCESS)
                        btnInstall.text = "↓ ダウンロードして更新 (${rel.tagName})"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_SUCCESS)
                    } else {
                        tvReleaseStatus.text = "✓ 最新バージョンです（最新リリース: ${rel.title}）"
                        tvReleaseStatus.setTextColor(COLOR_TEXT_PRIMARY)
                        btnInstall.text = "↓ 最新APKを再インストール (${rel.tagName})"
                        (btnInstall.background as? GradientDrawable)?.setColor(COLOR_ELEVATED)
                    }
                    val detailLines = buildList {
                        if (!rel.apkName.isNullOrBlank()) {
                            add("ファイル: ${rel.apkName}${if (sizeMb.isNotEmpty()) " ($sizeMb)" else ""}")
                        }
                        if (rel.releaseNotes.isNotBlank()) {
                            add(rel.releaseNotes.take(240))
                        }
                    }
                    if (detailLines.isNotEmpty()) {
                        tvReleaseDetail.text = detailLines.joinToString("\n")
                        tvReleaseDetail.visibility = View.VISIBLE
                    }
                    if (!rel.apkDownloadUrl.isNullOrBlank()) {
                        btnInstall.visibility = View.VISIBLE
                    }
                }.onFailure { err ->
                    tvReleaseStatus.text = "確認失敗: ${err.message ?: "ネットワークエラー"}"
                    tvReleaseStatus.setTextColor(COLOR_DANGER)
                }
            }
        }

        btnRecheck.setOnClickListener { runReleaseCheck() }

        btnInstall.setOnClickListener {
            val cached = downloadedApkFile
            val rel = latestRelease ?: return@setOnClickListener
            val apkUrl = rel.apkDownloadUrl ?: return@setOnClickListener
            val apkName = rel.apkName ?: "LunarTerminal-${rel.tagName}.apk"

            if (cached != null && cached.isFile && cached.name == apkName) {
                launchApkInstaller(context, cached)
                return@setOnClickListener
            }

            btnInstall.isEnabled = false
            btnRecheck.isEnabled = false
            progressBar.visibility = View.VISIBLE
            progressBar.isIndeterminate = false
            progressBar.progress = 0
            tvReleaseStatus.text = "APK をダウンロード中..."
            tvReleaseStatus.setTextColor(COLOR_ACCENT)

            activeJob?.cancel()
            activeJob = scope.launch {
                val dl = downloadApk(context, apkUrl, apkName, rel.apkSizeBytes) { got, total ->
                    scope.launch {
                        if (total > 0L) {
                            val pct = ((got * 100L) / total).toInt().coerceIn(0, 100)
                            progressBar.progress = pct
                            val gotMb = String.format(Locale.US, "%.1f", got / (1024.0 * 1024.0))
                            val totMb = String.format(Locale.US, "%.1f", total / (1024.0 * 1024.0))
                            tvReleaseStatus.text = "ダウンロード中: $pct% ($gotMb / $totMb MB)"
                        } else {
                            progressBar.isIndeterminate = true
                        }
                    }
                }
                btnInstall.isEnabled = true
                btnRecheck.isEnabled = true
                dl.onSuccess { file ->
                    downloadedApkFile = file
                    progressBar.progress = 100
                    tvReleaseStatus.text = "ダウンロード完了・インストーラーを起動します"
                    tvReleaseStatus.setTextColor(COLOR_SUCCESS)
                    btnInstall.text = "インストーラーをもう一度開く"
                    launchApkInstaller(context, file)
                }.onFailure { err ->
                    progressBar.visibility = View.GONE
                    tvReleaseStatus.text = "ダウンロード失敗: ${err.message ?: "不明なエラー"}"
                    tvReleaseStatus.setTextColor(COLOR_DANGER)
                }
            }
        }

        btnTriggerGas.setOnClickListener {
            val savedUrl = getSavedGasTriggerUrl(context)
            if (savedUrl.isBlank()) {
                Toast.makeText(context, "先に下の「GAS URL を設定」から登録してください", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnTriggerGas.isEnabled = false
            tvGasStatus.text = "Drive の差分を確認して GitHub へ送信中..."
            tvGasStatus.setTextColor(COLOR_ACCENT)
            scope.launch {
                val res = triggerDriveToGitHubSync(savedUrl)
                btnTriggerGas.isEnabled = true
                tvGasStatus.text = if (res.ok) "✓ ${res.message}" else "⚠ ${res.message}"
                tvGasStatus.setTextColor(if (res.ok) COLOR_SUCCESS else COLOR_DANGER)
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
        dialog.setOnDismissListener { activeJob?.cancel() }
        dialog.show()

        runReleaseCheck()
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
