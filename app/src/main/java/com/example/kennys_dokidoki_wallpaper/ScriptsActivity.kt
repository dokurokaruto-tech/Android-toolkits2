package com.example.kennys_dokidoki_wallpaper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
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
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Terminal — スマホと Google Drive / Gemini を結ぶ「データ受け渡しの飛行場」。
 *
 * Apple Music 調の洗練されたダーク UI の上に、
 * 1) Storage Bridge（ON/OFF 切替・ストレージ索引送信・Gemini からのリクエスト受信＆安全退避）
 * 2) クイック荷物便（大容量ファイルの 9MB 分割アップロード）
 * 3) 安全退避ボックス（.lunarterminal-trash の閲覧・復元・完全削除）
 * 4) 拡張スクリプト（My digital record/scripts の同期＆ワンタップ実行）
 * をひとつに統合する。
 */
class ScriptsActivity : AppCompatActivity(), LunarScriptHost {

    // Apple Music Dark Palette
    private val colorBg = Color.parseColor("#000000")
    private val colorSurface = Color.parseColor("#1C1C1E")
    private val colorSurfaceElevated = Color.parseColor("#2C2C2E")
    private val colorDivider = Color.parseColor("#2F2F33")
    private val colorAccentRed = Color.parseColor("#FA2D48")
    private val colorAccentRedTint = Color.parseColor("#33141B")
    private val colorGreen = Color.parseColor("#30D158")
    private val colorGreenTint = Color.parseColor("#132D1B")
    private val colorBlue = Color.parseColor("#0A84FF")
    private val colorBlueTint = Color.parseColor("#10243C")
    private val colorAmber = Color.parseColor("#FF9F0A")
    private val colorAmberTint = Color.parseColor("#33230C")
    private val colorTextPrimary = Color.parseColor("#FFFFFF")
    private val colorTextSecondary = Color.parseColor("#8E8E93")
    private val colorTextTertiary = Color.parseColor("#636366")

    private lateinit var runner: LunarScriptRunner

    // Header
    private lateinit var driveBadgeView: TextView

    // Live Bridge Hero Card (Drive 自動リアルタイム中継)
    private lateinit var liveStatusDot: View
    private lateinit var liveStatusLabel: TextView
    private lateinit var liveBridgeSwitch: MaterialSwitch
    private lateinit var liveModeReadOnlyBtn: TextView
    private lateinit var liveModeReadWriteBtn: TextView
    private lateinit var liveDevicePillView: TextView
    private lateinit var liveInfoBox: LinearLayout
    private lateinit var liveStateHeadlineView: TextView
    private lateinit var liveStateDetailView: TextView
    private lateinit var liveActionsBox: LinearLayout
    private lateinit var liveOfflineHintView: TextView
    private var suppressLiveSwitchCallback = false
    private var livePollScheduled = false

    // Screen Agent Card (画面閲覧・直接操作＋常時最前面緊急停止)
    private lateinit var screenStatusDot: View
    private lateinit var screenStatusLabel: TextView
    private lateinit var screenAgentSwitch: MaterialSwitch
    private lateinit var screenAccessibilityBtn: TextView
    private lateinit var screenAgentDetailView: TextView
    private var suppressScreenSwitchCallback = false

    // Storage Bridge Hero Card
    private lateinit var bridgeStatusDot: View
    private lateinit var bridgeStatusLabel: TextView
    private lateinit var bridgeSwitch: MaterialSwitch
    private lateinit var storageHeadlineView: TextView
    private lateinit var storageSublineView: TextView
    private lateinit var storageBarFill: View
    private lateinit var storageBarTrack: LinearLayout
    private lateinit var lunarCachePillView: TextView
    private lateinit var lastScanLabelView: TextView
    private lateinit var bridgeActionsContainer: LinearLayout
    private lateinit var bridgeOfflineHintView: TextView
    private lateinit var btnScanAndSend: TextView
    private lateinit var btnCheckInbox: TextView

    // Trash Card
    private lateinit var trashSummaryView: TextView
    private lateinit var btnInspectTrash: TextView
    private lateinit var btnEmptyTrash: TextView

    // Activity / Progress Card
    private lateinit var activityCard: LinearLayout
    private lateinit var activityTitleView: TextView
    private lateinit var activityStatusView: TextView
    private lateinit var activityProgress: ProgressBar
    private lateinit var btnCancelTask: TextView
    private lateinit var btnToggleLog: TextView
    private lateinit var logScrollView: ScrollView
    private lateinit var logTextView: TextView
    private var isLogExpanded = false

    // Scripts Section
    private lateinit var scriptsSyncButton: TextView
    private lateinit var scriptsContainer: LinearLayout

    private val pickedFiles = ConcurrentHashMap<String, PickedFileInfo>()
    private var pendingFilePick: CompletableDeferred<PickedFileInfo?>? = null
    private var scripts: List<LunarScriptItem> = emptyList()
    private val logBuilder = StringBuilder()
    private var activeNativeJob: Job? = null
    private var isSyncingScripts = false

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

        updateDriveBadge()
        refreshLiveBridgeUi()
        refreshScreenAgentUi()
        LunarScreenAgentService.lastStateChangeListener = {
            if (!isFinishing && !isDestroyed) {
                refreshScreenAgentUi()
            }
        }
        applyBridgeUiState(TerminalBridgePrefs.isBridgeEnabled(this))
        refreshStorageOverview()
        refreshLocalScripts()

        if (isDriveConfigured()) {
            syncScriptsFromDrive(silent = true)
        }
    }

    override fun onResume() {
        super.onResume()
        updateDriveBadge()
        refreshLiveBridgeUi()
        refreshScreenAgentUi()
        refreshStorageOverview()
    }

    override fun onDestroy() {
        pendingFilePick?.complete(null)
        pendingFilePick = null
        activeNativeJob?.cancel()
        LunarScreenAgentService.lastStateChangeListener = null
        runner.cancel()
        super.onDestroy()
    }

    private fun isDriveConfigured(): Boolean {
        val (url, token) = MusicLibraryStore.loadDriveSyncConfig(this)
        return url.isNotBlank() && token.isNotBlank() && DriveRootResolver.getRootFolderId(this) != null
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(fill: Int, radiusDp: Int, strokeColor: Int = Color.TRANSPARENT, strokeDp: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(colorBg)
            isVerticalScrollBarEnabled = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(40))
        }
        scroll.addView(page)

        // --- 1. Apple Music 調ヘッダー ---
        val topNav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val backBtn = TextView(this).apply {
            text = "‹ ホーム"
            setTextColor(colorAccentRed)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(4), dp(14), dp(4))
            setOnClickListener { finish() }
        }
        topNav.addView(backBtn)
        topNav.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        driveBadgeView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(11), dp(5), dp(11), dp(5))
        }
        topNav.addView(driveBadgeView)
        page.addView(topNav)

        val titleView = TextView(this).apply {
            text = "Terminal"
            setTextColor(colorTextPrimary)
            textSize = 34f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = -0.02f
        }
        page.addView(titleView)

        val subtitleView = TextView(this).apply {
            text = "スマホと Drive・Gemini をつなぐデータ受け渡しハブ"
            setTextColor(colorTextSecondary)
            textSize = 14f
            setPadding(0, dp(2), 0, dp(20))
        }
        page.addView(subtitleView)

        // --- 2. Hero Card: Live Bridge (リアルタイム探索サーバー) ---
        page.addView(buildLiveBridgeCard())

        // --- 2.5. Screen Agent Card (画面閲覧・直接操作＋常時最前面STOPボタン) ---
        page.addView(buildScreenAgentCard())

        // --- 3. Drive Storage Bridge Card (索引・一括送信) ---
        page.addView(buildStorageBridgeCard())

        // --- 3. Activity / Progress Card (実行中・結果表示用) ---
        activityCard = buildActivityCard().apply {
            visibility = View.GONE
        }
        page.addView(activityCard)

        // --- 4. Quick Cargo Card (9MB 分割アップローダー統合) ---
        page.addView(buildQuickCargoCard())

        // --- 5. Safe Trash Card (安全退避ボックス) ---
        page.addView(buildTrashCard())

        // --- 6. Automation Scripts Section ---
        page.addView(buildScriptsSection())

        return scroll
    }

    private fun buildLiveBridgeCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorSurface, 20, colorDivider, 1)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        // Badge + Header + Switch
        card.addView(TextView(this).apply {
            text = "LIVE BRIDGE  •  DRIVE AUTO RELAY"
            setTextColor(colorAccentRed)
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
        })

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "リアルタイム探索（自動中継）"
            setTextColor(colorTextPrimary)
            textSize = 19.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
        }
        liveStatusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(6) }
        }
        liveStatusLabel = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        statusRow.addView(liveStatusDot)
        statusRow.addView(liveStatusLabel)
        titleCol.addView(statusRow)
        headerRow.addView(titleCol)

        liveBridgeSwitch = MaterialSwitch(this).apply {
            isChecked = TerminalBridgeService.isRunning
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(colorGreen, colorSurfaceElevated)
            )
            setOnCheckedChangeListener { _, checked ->
                if (suppressLiveSwitchCallback) return@setOnCheckedChangeListener
                onLiveBridgeSwitchToggled(checked)
            }
        }
        headerRow.addView(liveBridgeSwitch)
        card.addView(headerRow)

        // Device identity pill (tap to open per-device settings)
        liveDevicePillView = TextView(this).apply {
            textSize = 12f
            setTextColor(colorBlue)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorBlueTint, 10)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
            }
            setOnClickListener {
                DeviceProfileStore.showDeviceSettingsDialog(this@ScriptsActivity) {
                    refreshLiveBridgeUi()
                }
            }
        }
        card.addView(liveDevicePillView)

        // Mode selector pills (READ-ONLY vs READ-WRITE)
        val modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(Color.parseColor("#141416"), 12)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(14)
                bottomMargin = dp(12)
            }
        }
        liveModeReadOnlyBtn = TextView(this).apply {
            text = "読み取り専用（安全）"
            gravity = Gravity.CENTER
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { updateLiveReadOnlyMode(true) }
        }
        liveModeReadWriteBtn = TextView(this).apply {
            text = "安全退避を許可"
            gravity = Gravity.CENTER
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { updateLiveReadOnlyMode(false) }
        }
        modeBar.addView(liveModeReadOnlyBtn)
        modeBar.addView(liveModeReadWriteBtn)
        card.addView(modeBar)

        // Live status info box (visible when running)
        liveInfoBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#141416"), 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        liveStateHeadlineView = TextView(this).apply {
            setTextColor(colorTextPrimary)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        liveInfoBox.addView(liveStateHeadlineView)

        liveStateDetailView = TextView(this).apply {
            setTextColor(colorTextSecondary)
            textSize = 12f
            setPadding(0, dp(4), 0, 0)
        }
        liveInfoBox.addView(liveStateDetailView)
        card.addView(liveInfoBox)

        // Action buttons (visible when running)
        liveActionsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val secondaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnPollNow = TextView(this).apply {
            text = "今すぐ確認"
            gravity = Gravity.CENTER
            setTextColor(colorBlue)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorBlueTint, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
            setOnClickListener {
                TerminalBridgeService.pollNow(this@ScriptsActivity)
                Toast.makeText(this@ScriptsActivity, "Drive の新着リクエストを即時チェックします", Toast.LENGTH_SHORT).show()
                window.decorView.postDelayed({ refreshLiveBridgeUi() }, 900L)
            }
        }
        val btnLogs = TextView(this).apply {
            text = "実行ログ"
            gravity = Gravity.CENTER
            setTextColor(colorTextPrimary)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorSurfaceElevated, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showLiveAccessLogsDialog() }
        }
        secondaryRow.addView(btnPollNow)
        secondaryRow.addView(btnLogs)
        liveActionsBox.addView(secondaryRow)
        card.addView(liveActionsBox)

        liveOfflineHintView = TextView(this).apply {
            text = "オンにしている間、10秒ごとに Drive を自動監視し、Gemini からの写真・動画サムネ・ギャラリー・テキスト／バイナリ確認リクエストへ自動応答します（PC・追加アプリ不要、エラー遮断なし）。"
            setTextColor(colorTextSecondary)
            textSize = 13f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        card.addView(liveOfflineHintView)

        return card
    }

    private fun onLiveBridgeSwitchToggled(checked: Boolean) {
        if (checked) {
            if (!isDriveConfigured()) {
                Toast.makeText(this, "先に Google Drive 同期設定を完了してください", Toast.LENGTH_LONG).show()
                suppressLiveSwitchCallback = true
                liveBridgeSwitch.isChecked = false
                suppressLiveSwitchCallback = false
                return
            }
            if (!ensureAllFilesPermission()) {
                suppressLiveSwitchCallback = true
                liveBridgeSwitch.isChecked = false
                suppressLiveSwitchCallback = false
                return
            }
            val ro = TerminalBridgePrefs.isLiveReadOnly(this)
            TerminalBridgeService.start(this, readOnly = ro)
            Toast.makeText(this, "Drive 自動リアルタイム中継を開始しました", Toast.LENGTH_SHORT).show()
            scheduleLiveBridgePoll()
        } else {
            TerminalBridgeService.stop(this)
            Toast.makeText(this, "Live Bridge を停止しました", Toast.LENGTH_SHORT).show()
            window.decorView.postDelayed({ refreshLiveBridgeUi() }, 250L)
        }
    }

    private fun scheduleLiveBridgePoll() {
        if (livePollScheduled) return
        livePollScheduled = true
        window.decorView.postDelayed(object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) {
                    livePollScheduled = false
                    return
                }
                refreshLiveBridgeUi()
                if (TerminalBridgeService.isRunning) {
                    window.decorView.postDelayed(this, 2500L)
                } else {
                    livePollScheduled = false
                }
            }
        }, 500L)
    }

    private fun updateLiveReadOnlyMode(readOnly: Boolean) {
        TerminalBridgePrefs.setLiveReadOnly(this, readOnly)
        if (TerminalBridgeService.isRunning) {
            TerminalBridgeService.setReadOnly(readOnly)
            val intent = Intent(this, TerminalBridgeService::class.java).apply {
                action = TerminalBridgeService.ACTION_UPDATE_MODE
                putExtra(TerminalBridgeService.EXTRA_READ_ONLY, readOnly)
            }
            runCatching { startService(intent) }
        }
        refreshLiveBridgeUi()
        Toast.makeText(
            this,
            if (readOnly) "読み取り専用モード（安全）に切り替えました" else "安全退避（.lunarterminal-trash）を許可しました",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun refreshLiveBridgeUi() {
        val running = TerminalBridgeService.isRunning
        val ro = if (running) TerminalBridgeService.isReadOnly else TerminalBridgePrefs.isLiveReadOnly(this)
        val busy = TerminalBridgeService.isBusyProcessing
        val err = TerminalBridgeService.lastError

        suppressLiveSwitchCallback = true
        liveBridgeSwitch.isChecked = running
        suppressLiveSwitchCallback = false

        when {
            !running -> {
                liveStatusDot.background = roundedBg(colorTextTertiary, 99)
                liveStatusLabel.text = "オフライン（タップで監視開始）"
                liveStatusLabel.setTextColor(colorTextSecondary)
            }
            busy -> {
                liveStatusDot.background = roundedBg(colorAmber, 99)
                liveStatusLabel.text = "リクエスト処理中..."
                liveStatusLabel.setTextColor(colorAmber)
                scheduleLiveBridgePoll()
            }
            !err.isNullOrBlank() -> {
                liveStatusDot.background = roundedBg(colorAccentRed, 99)
                liveStatusLabel.text = "通信エラー（10秒後に自動再試行）"
                liveStatusLabel.setTextColor(colorAccentRed)
                scheduleLiveBridgePoll()
            }
            else -> {
                liveStatusDot.background = roundedBg(colorGreen, 99)
                liveStatusLabel.text = "監視中（10秒ごと自動応答）  •  " + if (ro) "読み取り専用" else "安全退避可"
                liveStatusLabel.setTextColor(colorGreen)
                scheduleLiveBridgePoll()
            }
        }

        if (ro) {
            liveModeReadOnlyBtn.background = roundedBg(colorGreenTint, 9)
            liveModeReadOnlyBtn.setTextColor(colorGreen)
            liveModeReadWriteBtn.background = null
            liveModeReadWriteBtn.setTextColor(colorTextSecondary)
        } else {
            liveModeReadOnlyBtn.background = null
            liveModeReadOnlyBtn.setTextColor(colorTextSecondary)
            liveModeReadWriteBtn.background = roundedBg(colorAmberTint, 9)
            liveModeReadWriteBtn.setTextColor(colorAmber)
        }

        liveDevicePillView.text = "この端末: ${DeviceProfileStore.getDeviceNickname(this)} (${DeviceProfileStore.getDeviceId(this)})  •  端末設定 ▸"
        liveInfoBox.visibility = if (running) View.VISIBLE else View.GONE
        liveActionsBox.visibility = if (running) View.VISIBLE else View.GONE
        liveOfflineHintView.visibility = if (running) View.GONE else View.VISIBLE

        if (running) {
            liveStateHeadlineView.text = TerminalBridgeService.lastStatusLine
            val checkMs = TerminalBridgeService.lastCheckTimeMs
            val timeStr = if (checkMs > 0L) {
                SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(checkMs))
            } else {
                "初回チェック中..."
            }
            liveStateDetailView.text = "最終チェック: $timeStr  •  監視先: ${DeviceProfileStore.getDriveTerminalPathLabel(this)}/inbox"
        }
    }

    private fun showLiveAccessLogsDialog() {
        val logs = TerminalBridgeService.getRecentLogs()
        val msg = if (logs.isEmpty()) {
            "まだ実行ログはありません。"
        } else {
            logs.joinToString("\n")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Live Bridge 実行ログ（最新${logs.size}件）")
            .setMessage(msg)
            .setPositiveButton("閉じる", null)
            .show()
    }

    private fun buildScreenAgentCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorSurface, 20, colorDivider, 1)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        card.addView(TextView(this).apply {
            text = "SCREEN AGENT  •  SAFE REMOTE CONTROL"
            setTextColor(colorBlue)
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
        })

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "画面閲覧・直接操作"
            setTextColor(colorTextPrimary)
            textSize = 19.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
        }
        screenStatusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(6) }
        }
        screenStatusLabel = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        statusRow.addView(screenStatusDot)
        statusRow.addView(screenStatusLabel)
        titleCol.addView(statusRow)
        headerRow.addView(titleCol)

        screenAgentSwitch = MaterialSwitch(this).apply {
            isChecked = LunarScreenAgentService.isArmed
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(colorAccentRed, colorSurfaceElevated)
            )
            setOnCheckedChangeListener { _, checked ->
                if (suppressScreenSwitchCallback) return@setOnCheckedChangeListener
                onScreenAgentSwitchToggled(checked)
            }
        }
        headerRow.addView(screenAgentSwitch)
        card.addView(headerRow)

        screenAgentDetailView = TextView(this).apply {
            setTextColor(colorTextSecondary)
            textSize = 12.5f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(10), 0, dp(10))
        }
        card.addView(screenAgentDetailView)

        screenAccessibilityBtn = TextView(this).apply {
            text = "ユーザー補助の設定を開く"
            gravity = Gravity.CENTER
            setTextColor(colorBlue)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorBlueTint, 12)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            setOnClickListener {
                runCatching {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }.onFailure {
                    Toast.makeText(this@ScriptsActivity, "設定画面を開けませんでした", Toast.LENGTH_SHORT).show()
                }
            }
        }
        card.addView(screenAccessibilityBtn)

        return card
    }

    private fun onScreenAgentSwitchToggled(checked: Boolean) {
        if (checked) {
            if (!LunarScreenAgentService.isServiceConnected) {
                suppressScreenSwitchCallback = true
                screenAgentSwitch.isChecked = false
                suppressScreenSwitchCallback = false
                Toast.makeText(
                    this,
                    "先に「ユーザー補助の設定」で LunarTerminal 画面操作エージェントをオンにしてください",
                    Toast.LENGTH_LONG
                ).show()
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                return
            }
            if (!TerminalBridgeService.isRunning) {
                if (isDriveConfigured() && TerminalBridgeEngine.hasAllFilesAccess()) {
                    val ro = TerminalBridgePrefs.isLiveReadOnly(this)
                    TerminalBridgeService.start(this, readOnly = ro)
                }
            }
            val ok = LunarScreenAgentService.arm()
            if (ok) {
                Toast.makeText(
                    this,
                    "画面操作を許可しました。右上の赤い「■ 停止」ボタンでいつでも即停止できます",
                    Toast.LENGTH_LONG
                ).show()
            }
            refreshScreenAgentUi()
            refreshLiveBridgeUi()
        } else {
            LunarScreenAgentService.disarm("手動オフ")
            Toast.makeText(this, "画面操作をオフにしました", Toast.LENGTH_SHORT).show()
            refreshScreenAgentUi()
            refreshLiveBridgeUi()
        }
    }

    private fun refreshScreenAgentUi() {
        val connected = LunarScreenAgentService.isServiceConnected
        val armed = LunarScreenAgentService.isArmed
        val stopped = LunarScreenAgentService.isEmergencyStopped()

        suppressScreenSwitchCallback = true
        screenAgentSwitch.isChecked = armed
        suppressScreenSwitchCallback = false

        when {
            !connected -> {
                screenStatusDot.background = roundedBg(colorTextTertiary, 99)
                screenStatusLabel.text = "ユーザー補助が未許可"
                screenStatusLabel.setTextColor(colorTextSecondary)
                screenAgentDetailView.text =
                    "オンにすると、どのアプリを開いていても画面右上にドラッグ可能な赤い「■ 停止」ボタンが出現し、1タップまたは画面オフでいつでも即停止できます。銀行・決済・パスワード入力欄は自動ブロックされます。"
                screenAccessibilityBtn.visibility = View.VISIBLE
            }
            armed -> {
                screenStatusDot.background = roundedBg(colorAccentRed, 99)
                screenStatusLabel.text = "稼働中（■ 停止ボタン表示中・1.5秒高速監視）"
                screenStatusLabel.setTextColor(colorAccentRed)
                screenAgentDetailView.text =
                    "現在: ${LunarScreenAgentService.lastActionSummary}\nどの画面でも赤い「■ 停止」ボタンを1タップ、または電源ボタンで画面オフにすると即座に停止します。"
                screenAccessibilityBtn.visibility = View.GONE
            }
            stopped -> {
                screenStatusDot.background = roundedBg(colorAmber, 99)
                screenStatusLabel.text = "緊急停止済み"
                screenStatusLabel.setTextColor(colorAmber)
                screenAgentDetailView.text =
                    "${LunarScreenAgentService.lastActionSummary}（再開するには上のスイッチをオンにしてください）"
                screenAccessibilityBtn.visibility = View.GONE
            }
            else -> {
                screenStatusDot.background = roundedBg(colorGreen, 99)
                screenStatusLabel.text = "待機中（オフ・安全）"
                screenStatusLabel.setTextColor(colorGreen)
                screenAgentDetailView.text =
                    "ユーザー補助は準備完了です。使うときだけスイッチをオンにしてください（オンの間だけ赤い「■ 停止」ボタンが表示されます）。"
                screenAccessibilityBtn.visibility = View.GONE
            }
        }
    }

    private fun buildStorageBridgeCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorSurface, 20, colorDivider, 1)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        // Top row: Title + Status + Switch
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "Storage Bridge"
            setTextColor(colorTextPrimary)
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, 0)
        }
        bridgeStatusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(6) }
        }
        bridgeStatusLabel = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        statusRow.addView(bridgeStatusDot)
        statusRow.addView(bridgeStatusLabel)
        titleCol.addView(statusRow)
        headerRow.addView(titleCol)

        bridgeSwitch = MaterialSwitch(this).apply {
            isChecked = TerminalBridgePrefs.isBridgeEnabled(this@ScriptsActivity)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(colorGreen, colorSurfaceElevated)
            )
            setOnCheckedChangeListener { _, checked ->
                TerminalBridgePrefs.setBridgeEnabled(this@ScriptsActivity, checked)
                applyBridgeUiState(checked)
                Toast.makeText(
                    this@ScriptsActivity,
                    if (checked) "Storage Bridge をオンにしました" else "Storage Bridge をオフにしました",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        headerRow.addView(bridgeSwitch)
        card.addView(headerRow)

        // Storage Meter Box
        val meterBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.parseColor("#141416"), 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            }
        }

        storageHeadlineView = TextView(this).apply {
            text = "ストレージ容量を読み込み中..."
            setTextColor(colorTextPrimary)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        meterBox.addView(storageHeadlineView)

        storageSublineView = TextView(this).apply {
            text = ""
            setTextColor(colorTextSecondary)
            textSize = 12.5f
            setPadding(0, dp(2), 0, dp(10))
        }
        meterBox.addView(storageSublineView)

        storageBarTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBg(colorSurfaceElevated, 6)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8))
        }
        storageBarFill = View(this).apply {
            background = roundedBg(colorAccentRed, 6)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f)
        }
        storageBarTrack.addView(storageBarFill)
        storageBarTrack.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        })
        meterBox.addView(storageBarTrack)

        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        lunarCachePillView = TextView(this).apply {
            text = "LunarTerminal 内部: 計算中..."
            setTextColor(colorTextSecondary)
            textSize = 11.5f
            background = roundedBg(colorSurfaceElevated, 99)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        metaRow.addView(lunarCachePillView)
        meterBox.addView(metaRow)

        lastScanLabelView = TextView(this).apply {
            text = ""
            setTextColor(colorTextTertiary)
            textSize = 11.5f
            setPadding(0, dp(6), 0, 0)
        }
        meterBox.addView(lastScanLabelView)
        card.addView(meterBox)

        // Bridge Actions (visible when ON)
        bridgeActionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        btnScanAndSend = TextView(this).apply {
            text = "ストレージ索引を Drive へ送信"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorAccentRed, 14)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setOnClickListener { startScanAndUploadIndex() }
        }
        bridgeActionsContainer.addView(btnScanAndSend)

        btnCheckInbox = TextView(this).apply {
            text = "Gemini からの提案・確認依頼を受信"
            gravity = Gravity.CENTER
            setTextColor(colorTextPrimary)
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorSurfaceElevated, 14)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { checkInboxRequests() }
        }
        bridgeActionsContainer.addView(btnCheckInbox)
        card.addView(bridgeActionsContainer)

        bridgeOfflineHintView = TextView(this).apply {
            text = "ブリッジはオフラインです。上のスイッチをオンにすると、ファイル本体を上げずに容量索引だけを Drive 経由で Gemini とやり取りできます。"
            setTextColor(colorTextSecondary)
            textSize = 13f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(2), dp(4), dp(2), dp(2))
        }
        card.addView(bridgeOfflineHintView)

        return card
    }

    private fun buildQuickCargoCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorSurface, 20, colorDivider, 1)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        val badge = TextView(this).apply {
            text = "QUICK CARGO"
            setTextColor(colorBlue)
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
        }
        card.addView(badge)

        card.addView(TextView(this).apply {
            text = "大容量ファイルを送る（9MB分割）"
            setTextColor(colorTextPrimary)
            textSize = 17.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        })

        card.addView(TextView(this).apply {
            text = "動画や10MB超のファイルも約9MBずつ自動分割し、My digital record/splits へ送信して報告文をコピーします。"
            setTextColor(colorTextSecondary)
            textSize = 13f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, 0, 0, dp(14))
        })

        val sendBtn = TextView(this).apply {
            text = "ファイルを選んで分割アップロード"
            gravity = Gravity.CENTER
            setTextColor(colorBlue)
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorBlueTint, 14)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { startQuickSplitUpload() }
        }
        card.addView(sendBtn)

        return card
    }

    private fun buildTrashCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorSurface, 20, colorDivider, 1)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(20) }
        }

        card.addView(TextView(this).apply {
            text = "SAFE TRASH"
            setTextColor(colorAmber)
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
        })

        card.addView(TextView(this).apply {
            text = "安全退避ボックス"
            setTextColor(colorTextPrimary)
            textSize = 17.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        })

        trashSummaryView = TextView(this).apply {
            text = "退避中のファイルはありません"
            setTextColor(colorTextSecondary)
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        }
        card.addView(trashSummaryView)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        btnInspectTrash = TextView(this).apply {
            text = "一覧・復元"
            gravity = Gravity.CENTER
            setTextColor(colorTextPrimary)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorSurfaceElevated, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
            setOnClickListener { showTrashDialog() }
        }
        row.addView(btnInspectTrash)

        btnEmptyTrash = TextView(this).apply {
            text = "空にする"
            gravity = Gravity.CENTER
            setTextColor(colorAmber)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorAmberTint, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { confirmEmptyTrash() }
        }
        row.addView(btnEmptyTrash)
        card.addView(row)

        return card
    }

    private fun buildActivityCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorSurface, 18, colorDivider, 1)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        activityTitleView = TextView(this).apply {
            text = "進行状況"
            setTextColor(colorTextPrimary)
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(activityTitleView)

        btnCancelTask = TextView(this).apply {
            text = "中止"
            setTextColor(colorAccentRed)
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorAccentRedTint, 99)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            visibility = View.GONE
            setOnClickListener {
                activeNativeJob?.cancel()
                runner.cancel()
                appendLog("ユーザー操作により中止しました。")
                finishActivityBanner(false, "中止しました")
            }
        }
        topRow.addView(btnCancelTask)
        card.addView(topRow)

        activityStatusView = TextView(this).apply {
            text = ""
            setTextColor(colorTextSecondary)
            textSize = 12.5f
            setPadding(0, dp(4), 0, dp(8))
        }
        card.addView(activityStatusView)

        activityProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(colorAccentRed)
            progressBackgroundTintList = ColorStateList.valueOf(colorSurfaceElevated)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6))
        }
        card.addView(activityProgress)

        btnToggleLog = TextView(this).apply {
            text = "詳細ログを表示 ▾"
            setTextColor(colorTextSecondary)
            textSize = 12f
            setPadding(0, dp(10), 0, dp(2))
            setOnClickListener {
                isLogExpanded = !isLogExpanded
                logScrollView.visibility = if (isLogExpanded) View.VISIBLE else View.GONE
                text = if (isLogExpanded) "詳細ログを隠す ▴" else "詳細ログを表示 ▾"
            }
        }
        card.addView(btnToggleLog)

        logScrollView = ScrollView(this).apply {
            visibility = View.GONE
            background = roundedBg(Color.parseColor("#111113"), 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(140)).apply {
                topMargin = dp(6)
            }
        }
        logTextView = TextView(this).apply {
            setTextColor(Color.parseColor("#D1D1D6"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        logScrollView.addView(logTextView)
        card.addView(logScrollView)

        return card
    }

    private fun buildScriptsSection(): View {
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "拡張スクリプト"
            setTextColor(colorTextPrimary)
            textSize = 20f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = "My digital record/scripts のカスタム処理"
            setTextColor(colorTextSecondary)
            textSize = 12.5f
        })
        header.addView(titleCol)

        scriptsSyncButton = TextView(this).apply {
            text = "同期"
            setTextColor(colorAccentRed)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = roundedBg(colorAccentRedTint, 99)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { syncScriptsFromDrive(silent = false) }
        }
        header.addView(scriptsSyncButton)
        wrapper.addView(header)

        scriptsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        wrapper.addView(scriptsContainer)

        return wrapper
    }

    private fun updateDriveBadge() {
        if (isDriveConfigured()) {
            driveBadgeView.text = "● Drive 接続済"
            driveBadgeView.setTextColor(colorGreen)
            driveBadgeView.background = roundedBg(colorGreenTint, 99)
        } else {
            driveBadgeView.text = "● Drive 未設定"
            driveBadgeView.setTextColor(colorAmber)
            driveBadgeView.background = roundedBg(colorAmberTint, 99)
        }
    }

    private fun applyBridgeUiState(enabled: Boolean) {
        if (enabled) {
            bridgeStatusDot.background = roundedBg(colorGreen, 99)
            bridgeStatusLabel.text = "待機中（Drive 中継オン）"
            bridgeStatusLabel.setTextColor(colorGreen)
            bridgeActionsContainer.visibility = View.VISIBLE
            bridgeOfflineHintView.visibility = View.GONE
        } else {
            bridgeStatusDot.background = roundedBg(colorTextTertiary, 99)
            bridgeStatusLabel.text = "オフライン"
            bridgeStatusLabel.setTextColor(colorTextSecondary)
            bridgeActionsContainer.visibility = View.GONE
            bridgeOfflineHintView.visibility = View.VISIBLE
        }
    }

    private fun refreshStorageOverview() {
        lifecycleScope.launch {
            val overview = TerminalBridgeEngine.loadStorageOverview(this@ScriptsActivity)
            val usedText = TerminalBridgePolicy.formatBytes(overview.usedBytes)
            val freeText = TerminalBridgePolicy.formatBytes(overview.freeBytes)
            val totalText = TerminalBridgePolicy.formatBytes(overview.totalBytes)
            storageHeadlineView.text = "空き $freeText（使用率 ${overview.usedPercent}%）"
            storageSublineView.text = "使用中 $usedText / 全体 $totalText"

            val ratio = (overview.usedPercent / 100f).coerceIn(0.02f, 1f)
            val barColor = when {
                overview.usedPercent >= 90 -> colorAccentRed
                overview.usedPercent >= 75 -> colorAmber
                else -> colorGreen
            }
            storageBarFill.background = roundedBg(barColor, 6)
            storageBarFill.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, ratio)
            if (storageBarTrack.childCount > 1) {
                storageBarTrack.getChildAt(1).layoutParams =
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (1f - ratio).coerceAtLeast(0f))
            }

            lunarCachePillView.text =
                "LunarTerminal 内部: ${TerminalBridgePolicy.formatBytes(overview.lunarTotalBytes)}"

            val lastMs = TerminalBridgePrefs.getLastScanTimeMs(this@ScriptsActivity)
            val lastSummary = TerminalBridgePrefs.getLastScanSummary(this@ScriptsActivity)
            if (lastMs > 0L) {
                val fmt = SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN).format(Date(lastMs))
                lastScanLabelView.text = "最終索引送信: $fmt（$lastSummary）"
                lastScanLabelView.visibility = View.VISIBLE
            } else {
                lastScanLabelView.visibility = View.GONE
            }

            if (overview.trashCount > 0) {
                trashSummaryView.text =
                    "退避中: ${overview.trashCount} 件（${TerminalBridgePolicy.formatBytes(overview.trashBytes)}）— 問題なければ空にして容量を解放できます"
                btnInspectTrash.alpha = 1f
                btnEmptyTrash.alpha = 1f
            } else {
                trashSummaryView.text = "退避中のファイルはありません（削除はまずここに入ります）"
                btnInspectTrash.alpha = 0.55f
                btnEmptyTrash.alpha = 0.55f
            }
        }
    }

    private fun ensureAllFilesPermission(): Boolean {
        if (TerminalBridgeEngine.hasAllFilesAccess()) return true
        MaterialAlertDialogBuilder(this)
            .setTitle("ストレージ権限が必要です")
            .setMessage("スマホ全体の容量スキャンと安全なファイル整理を行うため、「すべてのファイルへのアクセス」を許可してください。")
            .setPositiveButton("設定を開く") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    runCatching { startActivity(intent) }.onFailure {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
        return false
    }

    private fun isBusy(): Boolean = (activeNativeJob?.isActive == true) || runner.isRunning()

    private fun startActivityBanner(title: String, initialStatus: String) {
        logBuilder.clear()
        logTextView.text = ""
        activityCard.visibility = View.VISIBLE
        activityTitleView.text = title
        activityStatusView.text = initialStatus
        activityProgress.isIndeterminate = false
        activityProgress.progress = 2
        activityProgress.progressTintList = ColorStateList.valueOf(colorAccentRed)
        btnCancelTask.visibility = View.VISIBLE
    }

    private fun finishActivityBanner(success: Boolean, status: String) {
        activityStatusView.text = status
        activityProgress.isIndeterminate = false
        if (success) {
            activityProgress.progress = 100
            activityProgress.progressTintList = ColorStateList.valueOf(colorGreen)
        } else {
            activityProgress.progressTintList = ColorStateList.valueOf(colorAccentRed)
        }
        btnCancelTask.visibility = View.GONE
    }

    private fun appendLog(line: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        if (logBuilder.isNotEmpty()) logBuilder.append('\n')
        logBuilder.append("[$ts] ").append(line)
        logTextView.text = logBuilder.toString()
        logScrollView.post { logScrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    // --- Bridge Action 1: Scan & Upload Index ---
    private fun startScanAndUploadIndex() {
        if (isBusy()) {
            Toast.makeText(this, "別の処理を実行中です", Toast.LENGTH_SHORT).show()
            return
        }
        if (!ensureAllFilesPermission()) return
        if (!isDriveConfigured()) {
            Toast.makeText(this, "先に設定画面で Google Drive を接続してください", Toast.LENGTH_LONG).show()
            return
        }

        startActivityBanner("ストレージ索引を送信", "スマホ内をスキャンしています...")
        activeNativeJob = lifecycleScope.launch {
            try {
                val res = TerminalBridgeEngine.scanAndUploadIndex(
                    context = this@ScriptsActivity,
                    onProgress = { pct, msg ->
                        runOnUiThread {
                            activityProgress.progress = pct
                            activityStatusView.text = "$msg ($pct%)"
                        }
                    },
                    onLog = { line -> runOnUiThread { appendLog(line) } }
                )
                copyToClipboard("Terminal Index", res.copyMessage)
                finishActivityBanner(
                    true,
                    "✓ 送信完了（${res.scannedFiles}件 / 重複候補 ${res.duplicateGroupCount}組）— 報告文をコピーしました"
                )
                refreshStorageOverview()
                Toast.makeText(this@ScriptsActivity, "索引を送信し、Gemini 向けメッセージをコピーしました", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
                finishActivityBanner(false, "✕ 送信失敗: ${e.message ?: "エラー"}")
            }
        }
    }

    // --- Bridge Action 2: Check Inbox Requests ---
    private fun checkInboxRequests() {
        if (isBusy()) {
            Toast.makeText(this, "別の処理を実行中です", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isDriveConfigured()) {
            Toast.makeText(this, "先に設定画面で Google Drive を接続してください", Toast.LENGTH_LONG).show()
            return
        }

        startActivityBanner("Gemini からの受信を確認", "${DeviceProfileStore.getDriveTerminalPathLabel(this)}/inbox を確認中...")
        activityProgress.isIndeterminate = true
        activeNativeJob = lifecycleScope.launch {
            try {
                val inbox = TerminalBridgeEngine.checkInboxRequests(this@ScriptsActivity)
                val hasPlan = inbox.cleanupPlan != null && inbox.cleanupPlan.items.isNotEmpty()
                val hasInspect = inbox.inspectRequest != null && inbox.inspectRequest.items.isNotEmpty()

                if (!hasPlan && !hasInspect) {
                    finishActivityBanner(true, "新しいリクエストはありません（inbox は空です）")
                    Toast.makeText(this@ScriptsActivity, "新しい提案や確認依頼はありません", Toast.LENGTH_SHORT).show()
                    return@launch
                }

                finishActivityBanner(true, "✓ 受信データが見つかりました")
                if (hasInspect && inbox.inspectRequest != null) {
                    showInspectRequestDialog(inbox.inspectRequest) {
                        if (hasPlan && inbox.cleanupPlan != null) {
                            showCleanupPlanDialog(inbox.cleanupPlan)
                        }
                    }
                } else if (hasPlan && inbox.cleanupPlan != null) {
                    showCleanupPlanDialog(inbox.cleanupPlan)
                }
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
                finishActivityBanner(false, "✕ 受信確認失敗: ${e.message ?: "エラー"}")
            }
        }
    }

    private fun showInspectRequestDialog(request: TerminalInspectRequest, onAfter: () -> Unit) {
        val preview = request.items.take(8).joinToString("\n") { "• ${it.relativePath} (${it.mode})" } +
            if (request.items.size > 8) "\n…ほか ${request.items.size - 8} 件" else ""
        MaterialAlertDialogBuilder(this)
            .setTitle("中身確認リクエスト (${request.items.size}件)")
            .setMessage("Gemini が以下のファイルを確認したいとリクエストしています。軽量サムネイルや抜粋（大容量は9MB分割）を Drive の outbox へ送信しますか？\n\n$preview")
            .setPositiveButton("送信する") { _, _ ->
                if (!ensureAllFilesPermission()) return@setPositiveButton
                startActivityBanner("確認用データを送信", "準備中...")
                activeNativeJob = lifecycleScope.launch {
                    try {
                        val res = TerminalBridgeEngine.fulfillInspectRequest(
                            context = this@ScriptsActivity,
                            request = request,
                            onProgress = { pct, msg ->
                                runOnUiThread {
                                    activityProgress.progress = pct
                                    activityStatusView.text = "$msg ($pct%)"
                                }
                            },
                            onLog = { line -> runOnUiThread { appendLog(line) } }
                        )
                        copyToClipboard("Terminal Inspect", res.copyMessage)
                        finishActivityBanner(true, "✓ 確認データ ${res.uploadedCount}件を送信しました（報告文をコピー済）")
                        Toast.makeText(this@ScriptsActivity, "確認データを送信し、報告文をコピーしました", Toast.LENGTH_LONG).show()
                        onAfter()
                    } catch (e: Exception) {
                        appendLog("ERROR: ${e.message}")
                        finishActivityBanner(false, "✕ 送信失敗: ${e.message ?: "エラー"}")
                    }
                }
            }
            .setNegativeButton("あとで") { _, _ -> onAfter() }
            .show()
    }

    private fun showCleanupPlanDialog(plan: TerminalCleanupPlan) {
        val labels = plan.items.map { item ->
            val sizeLabel = if (item.sizeBytes > 0) " (${TerminalBridgePolicy.formatBytes(item.sizeBytes)})" else ""
            "${item.relativePath}$sizeLabel\n理由: ${item.reason}"
        }.toTypedArray()
        val checked = BooleanArray(plan.items.size) { true }
        val totalBytes = plan.items.sumOf { it.sizeBytes }

        MaterialAlertDialogBuilder(this)
            .setTitle("${plan.title}（合計 ${TerminalBridgePolicy.formatBytes(totalBytes)}）")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("選択項目を安全退避") { _, _ ->
                if (!ensureAllFilesPermission()) return@setPositiveButton
                val selected = plan.items.filterIndexed { idx, _ -> checked[idx] }
                if (selected.isEmpty()) {
                    Toast.makeText(this, "対象が選択されていません", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                startActivityBanner("安全退避を実行中", "${selected.size} 件を .lunarterminal-trash へ移動中...")
                activeNativeJob = lifecycleScope.launch {
                    try {
                        val res = TerminalBridgeEngine.applyCleanupPlan(
                            context = this@ScriptsActivity,
                            plan = plan,
                            selectedItems = selected,
                            onProgress = { pct, msg ->
                                runOnUiThread {
                                    activityProgress.progress = pct
                                    activityStatusView.text = "$msg ($pct%)"
                                }
                            },
                            onLog = { line -> runOnUiThread { appendLog(line) } }
                        )
                        finishActivityBanner(
                            true,
                            "✓ ${res.movedCount}件を安全退避しました（${TerminalBridgePolicy.formatBytes(res.reclaimedBytes)}）"
                        )
                        refreshStorageOverview()
                        Toast.makeText(this@ScriptsActivity, "${res.movedCount}件を安全退避ボックスへ移動しました", Toast.LENGTH_LONG).show()
                    } catch (e: Exception) {
                        appendLog("ERROR: ${e.message}")
                        finishActivityBanner(false, "✕ 退避失敗: ${e.message ?: "エラー"}")
                    }
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // --- Quick Cargo: 9MB Split Upload ---
    private fun startQuickSplitUpload() {
        if (isBusy()) {
            Toast.makeText(this, "別の処理を実行中です", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isDriveConfigured()) {
            Toast.makeText(this, "先に設定画面で Google Drive を接続してください", Toast.LENGTH_LONG).show()
            return
        }

        activeNativeJob = lifecycleScope.launch {
            val file = onPickFile("*/*") ?: return@launch
            val sizeText = TerminalBridgePolicy.formatBytes(file.size)
            val chunkMb = TerminalBridgePolicy.DEFAULT_CHUNK_MB
            val estParts = maxOf(1, ((file.size + (chunkMb * 1024 * 1024).toLong() - 1) / (chunkMb * 1024 * 1024).toLong()).toInt())

            val ok = onConfirm(
                "9MB 分割アップロード",
                "「${file.name}」（$sizeText）を約 9MB ずつ $estParts パートに分割して、Google Drive（My digital record/splits）へ送信しますか？"
            )
            if (!ok) return@launch

            startActivityBanner("9MB 分割アップロード", "${file.name} を送信中...")
            try {
                val res = LunarDriveScriptHelper.splitAndUploadToDrive(
                    context = this@ScriptsActivity,
                    fileInfo = file,
                    chunkSizeMb = chunkMb,
                    customFolderName = "",
                    onProgress = { pct, status ->
                        runOnUiThread {
                            activityProgress.progress = pct
                            activityStatusView.text = "$status ($pct%)"
                        }
                    },
                    onLog = { line -> runOnUiThread { appendLog(line) } }
                )
                val folderName = res.optString("folderName", "")
                val partsCount = res.optInt("partsCount", estParts)
                val summary = "Driveの「My digital record/splits/$folderName」に「${file.name}」を${partsCount}分割してアップロードしたよ！結合して確認して！"
                copyToClipboard("Split Upload", summary)
                finishActivityBanner(true, "✓ $partsCount パートの送信完了（報告文をコピーしました）")
                Toast.makeText(this@ScriptsActivity, "分割アップロード完了！報告文をコピーしました", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                appendLog("ERROR: ${e.message}")
                finishActivityBanner(false, "✕ 送信失敗: ${e.message ?: "エラー"}")
            }
        }
    }

    // --- Safe Trash Dialogs ---
    private fun showTrashDialog() {
        val items = TerminalBridgeEngine.listTrashItems(this)
        if (items.isEmpty()) {
            Toast.makeText(this, "退避中のファイルはありません", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = items.map {
            "${it.originalRelativePath} (${TerminalBridgePolicy.formatBytes(it.sizeBytes)})"
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle("安全退避ボックス（タップで元に戻す）")
            .setItems(labels) { _, which ->
                val target = items[which]
                lifecycleScope.launch {
                    val ok = TerminalBridgeEngine.restoreTrashItem(this@ScriptsActivity, target)
                    refreshStorageOverview()
                    Toast.makeText(
                        this@ScriptsActivity,
                        if (ok) "元に戻しました: ${target.originalRelativePath}" else "復元に失敗しました",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun confirmEmptyTrash() {
        val items = TerminalBridgeEngine.listTrashItems(this)
        if (items.isEmpty()) {
            Toast.makeText(this, "退避中のファイルはありません", Toast.LENGTH_SHORT).show()
            return
        }
        val total = TerminalBridgePolicy.formatBytes(items.sumOf { it.sizeBytes })
        MaterialAlertDialogBuilder(this)
            .setTitle("安全退避ボックスを空にしますか？")
            .setMessage("${items.size} 件（合計 $total）を完全に削除してスマホの空き容量を解放します。この操作は元に戻せません。")
            .setPositiveButton("完全に削除する") { _, _ ->
                lifecycleScope.launch {
                    val (count, freed) = TerminalBridgeEngine.emptyTrash(this@ScriptsActivity)
                    refreshStorageOverview()
                    Toast.makeText(
                        this@ScriptsActivity,
                        "${count}件を削除し、${TerminalBridgePolicy.formatBytes(freed)} を解放しました",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    // --- Scripts Sync & Render (Backward Compatible) ---
    private fun refreshLocalScripts() {
        scripts = LunarScriptRepository.loadLocalScripts(this)
        renderScriptList()
    }

    private fun syncScriptsFromDrive(silent: Boolean) {
        if (isSyncingScripts) return
        isSyncingScripts = true
        scriptsSyncButton.text = "同期中..."
        scriptsSyncButton.alpha = 0.6f

        lifecycleScope.launch {
            try {
                val res = LunarScriptRepository.syncFromDrive(this@ScriptsActivity)
                refreshLocalScripts()
                if (!silent) {
                    Toast.makeText(
                        this@ScriptsActivity,
                        res.message.ifBlank { "スクリプト同期完了（${res.syncedCount} 件）" },
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                if (!silent) {
                    Toast.makeText(this@ScriptsActivity, "同期失敗: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                isSyncingScripts = false
                scriptsSyncButton.text = "同期"
                scriptsSyncButton.alpha = 1f
            }
        }
    }

    private fun renderScriptList() {
        scriptsContainer.removeAllViews()
        if (scripts.isEmpty()) {
            scriptsContainer.addView(TextView(this).apply {
                text = "スクリプトはありません。My digital record/scripts に .js を置くと自動で同期されます。"
                setTextColor(colorTextSecondary)
                textSize = 13f
                setPadding(dp(4), dp(8), dp(4), dp(8))
            })
            return
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(colorSurface, 18, colorDivider, 1)
            setPadding(dp(16), dp(6), dp(16), dp(6))
        }

        scripts.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(12), 0, dp(12))
            }

            row.addView(TextView(this).apply {
                text = item.icon
                textSize = 22f
                gravity = Gravity.CENTER
                background = roundedBg(colorSurfaceElevated, 12)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) }
            })

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = item.name
                setTextColor(colorTextPrimary)
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(this).apply {
                text = item.description.ifBlank { item.fileName }
                setTextColor(colorTextSecondary)
                textSize = 12.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(textCol)

            row.addView(TextView(this).apply {
                text = "実行"
                setTextColor(colorAccentRed)
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                background = roundedBg(colorAccentRedTint, 99)
                setPadding(dp(14), dp(7), dp(14), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(8) }
                setOnClickListener { runScriptItem(item) }
            })

            card.addView(row)
            if (index < scripts.lastIndex) {
                card.addView(View(this).apply {
                    setBackgroundColor(colorDivider)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                })
            }
        }
        scriptsContainer.addView(card)
    }

    private fun runScriptItem(item: LunarScriptItem) {
        if (isBusy()) {
            Toast.makeText(this, "別の処理を実行中です", Toast.LENGTH_SHORT).show()
            return
        }
        startActivityBanner(item.name, "スクリプトを実行中...")
        activityProgress.isIndeterminate = true
        appendLog("=== ${item.name} (${item.fileName}) 開始 ===")
        runner.runScript(item)
    }

    // --- LunarScriptHost implementation ---
    override suspend fun onPickFile(mimeType: String): PickedFileInfo? = withContext(Dispatchers.Main) {
        pendingFilePick?.complete(null)
        val deferred = CompletableDeferred<PickedFileInfo?>()
        pendingFilePick = deferred
        val normalized = mimeType.trim().ifBlank { "*/*" }
        pickFileLauncher.launch(arrayOf(normalized))
        deferred.await()
    }

    override fun getPickedFile(fileId: String): PickedFileInfo? = pickedFiles[fileId]

    override suspend fun onPrompt(title: String, defaultValue: String, hint: String): String? =
        withContext(Dispatchers.Main) {
            val deferred = CompletableDeferred<String?>()
            val container = LinearLayout(this@ScriptsActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(22), dp(10), dp(22), dp(4))
            }
            if (hint.isNotBlank()) {
                container.addView(TextView(this@ScriptsActivity).apply {
                    text = hint
                    textSize = 13f
                    setTextColor(colorTextSecondary)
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
            activityCard.visibility = View.VISIBLE
            appendLog(message)
        }
    }

    override fun onProgress(percent: Int, status: String) {
        runOnUiThread {
            activityCard.visibility = View.VISIBLE
            activityProgress.isIndeterminate = false
            activityProgress.progress = percent
            if (status.isNotBlank()) {
                activityStatusView.text = "$status ($percent%)"
            }
        }
    }

    override fun onFinished(success: Boolean, errorMessage: String?) {
        runOnUiThread {
            if (success) {
                finishActivityBanner(true, "✓ 完了しました")
                appendLog("=== 正常終了 ===")
            } else {
                finishActivityBanner(false, "✕ エラーで終了")
                appendLog("ERROR: ${errorMessage ?: "不明なエラー"}")
            }
        }
    }
}
