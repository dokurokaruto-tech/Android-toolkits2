package com.example.kennys_dokidoki_wallpaper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Google Drive (My digital record/scripts) から同期した軽量 JS スクリプトを
 * スマホ上でワンタップ実行できる開発支援コンソール画面。
 */
class ScriptsActivity : AppCompatActivity(), LunarScriptHost {

    private val bgMain = Color.parseColor("#0B0C10")
    private val bgCard = Color.parseColor("#181A22")
    private val bgConsole = Color.parseColor("#111319")
    private val borderColor = Color.parseColor("#282C3A")
    private val accentCyan = Color.parseColor("#38BDF8")
    private val accentRed = Color.parseColor("#FA2D48")
    private val accentGreen = Color.parseColor("#30D158")
    private val textPrimary = Color.parseColor("#F5F7FA")
    private val textSecondary = Color.parseColor("#9BA3B5")

    private lateinit var runner: LunarScriptRunner
    private lateinit var subtitleView: TextView
    private lateinit var syncButton: TextView
    private lateinit var scriptsContainer: LinearLayout
    private lateinit var consoleCard: LinearLayout
    private lateinit var consoleStatusView: TextView
    private lateinit var consoleProgress: ProgressBar
    private lateinit var consoleLogView: TextView
    private lateinit var consoleScrollView: ScrollView
    private lateinit var stopButton: TextView

    private val pickedFiles = ConcurrentHashMap<String, PickedFileInfo>()
    private var pendingFilePick: CompletableDeferred<PickedFileInfo?>? = null
    private var scripts: List<LunarScriptItem> = emptyList()
    private val logBuilder = StringBuilder()
    private var isSyncing = false

    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val deferred = pendingFilePick
        pendingFilePick = null
        if (deferred == null) return@registerForActivityResult
        if (uri == null) {
            deferred.complete(null)
            return@registerForActivityResult
        }
        val id = UUID.randomUUID().toString()
        val info = LunarDriveScriptHelper.queryPickedFileInfo(this, uri, id)
        pickedFiles[id] = info
        deferred.complete(info)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        runner = LunarScriptRunner(this, this)

        val root = buildUi()
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        refreshLocalList()
        // Drive 設定済みなら起動時にバックグラウンド同期
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(this)
        if (url.isNotBlank() && token.isNotBlank() && DriveRootResolver.getRootFolderId(this) != null) {
            syncScriptsFromDrive(silent = true)
        }
    }

    override fun onDestroy() {
        pendingFilePick?.complete(null)
        pendingFilePick = null
        runner.cancel()
        super.onDestroy()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(fillColor: Int, radiusDp: Int, strokeWidthDp: Int = 0, strokeColor: Int = Color.TRANSPARENT): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            if (strokeWidthDp > 0) {
                setStroke(dp(strokeWidthDp), strokeColor)
            }
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgMain)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top Navigation Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(8))
        }

        val backBtn = TextView(this).apply {
            text = "‹ 戻る"
            setTextColor(accentCyan)
            textSize = 16f
            setPadding(dp(4), dp(6), dp(12), dp(6))
            setOnClickListener { finish() }
        }
        topBar.addView(backBtn)

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        topBar.addView(spacer)

        syncButton = TextView(this).apply {
            text = "↻ Drive同期"
            setTextColor(Color.parseColor("#07131A"))
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            background = roundedBg(accentCyan, 20)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { syncScriptsFromDrive(silent = false) }
        }
        topBar.addView(syncButton)
        root.addView(topBar)

        // Header Title & Subtitle
        val headerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(2), dp(20), dp(12))
        }
        headerBox.addView(TextView(this).apply {
            text = "Scripts"
            setTextColor(textPrimary)
            textSize = 30f
            setTypeface(typeface, Typeface.BOLD)
        })
        subtitleView = TextView(this).apply {
            text = "My digital record/scripts から同期して実行"
            setTextColor(textSecondary)
            textSize = 13f
            setPadding(0, dp(3), 0, 0)
        }
        headerBox.addView(subtitleView)
        root.addView(headerBox)

        // Main Scrollable Scripts List
        val mainScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isVerticalScrollBarEnabled = false
        }
        scriptsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(16))
        }
        mainScroll.addView(scriptsContainer)
        root.addView(mainScroll)

        // Bottom Console Card
        consoleCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(bgConsole, 18, 1, borderColor)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(dp(14), dp(4), dp(14), dp(14))
            layoutParams = lp
            setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = View.GONE
        }

        val consoleHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        consoleStatusView = TextView(this).apply {
            text = "待機中"
            setTextColor(textPrimary)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        consoleHeader.addView(consoleStatusView)

        stopButton = TextView(this).apply {
            text = "停止"
            setTextColor(Color.WHITE)
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            background = roundedBg(accentRed, 14)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            visibility = View.GONE
            setOnClickListener {
                runner.cancel()
                appendLog("ユーザーにより停止されました。")
                updateConsoleRunningState(false, "停止しました")
            }
        }
        consoleHeader.addView(stopButton)

        val copyLogBtn = TextView(this).apply {
            text = "コピー"
            setTextColor(accentCyan)
            textSize = 12f
            setPadding(dp(10), dp(5), dp(4), dp(5))
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("LunarScriptsLog", logBuilder.toString()))
                Toast.makeText(this@ScriptsActivity, "ログをコピーしました", Toast.LENGTH_SHORT).show()
            }
        }
        consoleHeader.addView(copyLogBtn)
        consoleCard.addView(consoleHeader)

        consoleProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(accentCyan)
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#2A2F3D"))
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6))
            lp.topMargin = dp(8)
            lp.bottomMargin = dp(8)
            layoutParams = lp
        }
        consoleCard.addView(consoleProgress)

        consoleScrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(130))
        }
        consoleLogView = TextView(this).apply {
            setTextColor(Color.parseColor("#C8D3E6"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        consoleScrollView.addView(consoleLogView)
        consoleCard.addView(consoleScrollView)

        root.addView(consoleCard)
        return root
    }

    private fun refreshLocalList() {
        scripts = LunarScriptRepository.loadLocalScripts(this)
        subtitleView.text = "My digital record/scripts • ${scripts.size}件のスクリプト"
        scriptsContainer.removeAllViews()

        if (scripts.isEmpty()) {
            scriptsContainer.addView(TextView(this).apply {
                text = "スクリプトが見つかりません。「Drive同期」をタップして取得してください。"
                setTextColor(textSecondary)
                textSize = 14f
                setPadding(dp(8), dp(24), dp(8), dp(24))
            })
            return
        }

        scripts.forEach { item ->
            scriptsContainer.addView(buildScriptCard(item))
        }
    }

    private fun buildScriptCard(item: LunarScriptItem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(bgCard, 18, 1, borderColor)
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.bottomMargin = dp(12)
            layoutParams = lp
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val iconBadge = TextView(this).apply {
            text = item.icon
            textSize = 22f
            gravity = Gravity.CENTER
            background = roundedBg(Color.parseColor("#222B38"), 14)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                marginEnd = dp(12)
            }
        }
        topRow.addView(iconBadge)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = item.name
            setTextColor(textPrimary)
            textSize = 16.5f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        titleCol.addView(TextView(this).apply {
            text = "${item.fileName}  •  v${item.version}"
            setTextColor(textSecondary)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, 0)
        })
        topRow.addView(titleCol)
        card.addView(topRow)

        card.addView(TextView(this).apply {
            text = item.description
            setTextColor(Color.parseColor("#C2C9D6"))
            textSize = 13.5f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(10), 0, dp(12))
        })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }

        val codeBtn = TextView(this).apply {
            text = "コードを見る"
            setTextColor(textSecondary)
            textSize = 13f
            background = roundedBg(Color.parseColor("#242834"), 16)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.marginEnd = dp(8)
            layoutParams = lp
            setOnClickListener { showCodeDialog(item) }
        }
        btnRow.addView(codeBtn)

        val runBtn = TextView(this).apply {
            text = "▶ 実行"
            setTextColor(Color.parseColor("#07131A"))
            textSize = 13.5f
            setTypeface(typeface, Typeface.BOLD)
            background = roundedBg(accentCyan, 16)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnClickListener { startScript(item) }
        }
        btnRow.addView(runBtn)
        card.addView(btnRow)

        return card
    }

    private fun showCodeDialog(item: LunarScriptItem) {
        val hScroll = HorizontalScrollView(this)
        val vScroll = ScrollView(this).apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val tv = TextView(this).apply {
            text = item.code
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(textPrimary)
            setTextIsSelectable(true)
        }
        vScroll.addView(tv)
        hScroll.addView(vScroll)

        MaterialAlertDialogBuilder(this)
            .setTitle("${item.name} (${item.fileName})")
            .setView(hScroll)
            .setPositiveButton("実行") { _, _ -> startScript(item) }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun syncScriptsFromDrive(silent: Boolean) {
        if (isSyncing) return
        isSyncing = true
        syncButton.text = "同期中..."
        syncButton.alpha = 0.65f

        lifecycleScope.launch {
            try {
                val res = LunarScriptRepository.syncFromDrive(this@ScriptsActivity) { status ->
                    runOnUiThread {
                        subtitleView.text = status
                    }
                }
                refreshLocalList()
                subtitleView.text = "My digital record/scripts • ${scripts.size}件（同期完了）"
                if (!silent) {
                    Toast.makeText(this@ScriptsActivity, res.message, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                refreshLocalList()
                val msg = e.message ?: "同期に失敗しました"
                if (!silent) {
                    Toast.makeText(this@ScriptsActivity, msg, Toast.LENGTH_LONG).show()
                }
            } finally {
                isSyncing = false
                syncButton.text = "↻ Drive同期"
                syncButton.alpha = 1f
            }
        }
    }

    private fun startScript(item: LunarScriptItem) {
        if (runner.isRunning()) {
            Toast.makeText(this, "現在ほかのスクリプトを実行中です", Toast.LENGTH_SHORT).show()
            return
        }
        logBuilder.clear()
        consoleLogView.text = ""
        consoleCard.visibility = View.VISIBLE
        consoleProgress.progress = 0
        consoleProgress.progressTintList = ColorStateList.valueOf(accentCyan)
        consoleProgress.isIndeterminate = true
        updateConsoleRunningState(true, "実行中: ${item.name}")
        appendLog("=== ${item.name} (${item.fileName}) 開始 ===")
        runner.runScript(item)
    }

    private fun updateConsoleRunningState(running: Boolean, statusText: String) {
        consoleStatusView.text = statusText
        stopButton.visibility = if (running) View.VISIBLE else View.GONE
        if (!running) {
            consoleProgress.isIndeterminate = false
        }
    }

    private fun appendLog(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        if (logBuilder.isNotEmpty()) logBuilder.append('\n')
        logBuilder.append("[$time] ").append(message)
        consoleLogView.text = logBuilder.toString()
        consoleScrollView.post {
            consoleScrollView.fullScroll(View.FOCUS_DOWN)
        }
    }

    // --- LunarScriptHost callbacks ---

    override suspend fun onPickFile(mimeType: String): PickedFileInfo? = withContext(Dispatchers.Main) {
        val deferred = CompletableDeferred<PickedFileInfo?>()
        pendingFilePick?.complete(null)
        pendingFilePick = deferred
        pickFileLauncher.launch(arrayOf(mimeType))
        deferred.await()
    }

    override fun getPickedFile(fileId: String): PickedFileInfo? = pickedFiles[fileId]

    override suspend fun onPrompt(title: String, defaultValue: String, hint: String): String? =
        withContext(Dispatchers.Main) {
            val deferred = CompletableDeferred<String?>()
            val container = LinearLayout(this@ScriptsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(12), dp(22), dp(4))
            }
            if (hint.isNotBlank()) {
                container.addView(TextView(this@ScriptsActivity).apply {
                    text = hint
                    textSize = 13f
                    setTextColor(textSecondary)
                    setPadding(0, 0, 0, dp(10))
                })
            }
            val edit = EditText(this@ScriptsActivity).apply {
                setText(defaultValue)
                setSelection(defaultValue.length)
                inputType = InputType.TYPE_CLASS_TEXT
            }
            container.addView(edit)

            MaterialAlertDialogBuilder(this@ScriptsActivity)
                .setTitle(title)
                .setView(container)
                .setCancelable(false)
                .setPositiveButton("OK") { _, _ -> deferred.complete(edit.text?.toString() ?: "") }
                .setNegativeButton("キャンセル") { _, _ -> deferred.complete(null) }
                .show()
            deferred.await()
        }

    override suspend fun onConfirm(title: String, message: String): Boolean =
        withContext(Dispatchers.Main) {
            val deferred = CompletableDeferred<Boolean>()
            MaterialAlertDialogBuilder(this@ScriptsActivity)
                .setTitle(title)
                .setMessage(message)
                .setCancelable(false)
                .setPositiveButton("実行する") { _, _ -> deferred.complete(true) }
                .setNegativeButton("キャンセル") { _, _ -> deferred.complete(false) }
                .show()
            deferred.await()
        }

    override fun onLog(message: String) {
        runOnUiThread {
            consoleCard.visibility = View.VISIBLE
            appendLog(message)
        }
    }

    override fun onProgress(percent: Int, status: String) {
        runOnUiThread {
            consoleCard.visibility = View.VISIBLE
            consoleProgress.isIndeterminate = false
            consoleProgress.progress = percent
            if (status.isNotBlank()) {
                consoleStatusView.text = "$status ($percent%)"
            }
        }
    }

    override fun onFinished(success: Boolean, errorMessage: String?) {
        runOnUiThread {
            if (success) {
                consoleProgress.progress = 100
                consoleProgress.progressTintList = ColorStateList.valueOf(accentGreen)
                updateConsoleRunningState(false, "✓ 完了しました")
                appendLog("=== 正常終了 ===")
            } else {
                consoleProgress.progressTintList = ColorStateList.valueOf(accentRed)
                updateConsoleRunningState(false, "✕ エラーで終了")
                appendLog("ERROR: ${errorMessage ?: "不明なエラー"}")
            }
        }
    }
}
