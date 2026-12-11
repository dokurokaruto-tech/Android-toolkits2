package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.graphics.drawable.Drawable
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.bumptech.glide.request.target.DrawableImageViewTarget
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class SyncViewLayout(val spanCount: Int, val label: String) {
    LIST(1, "☰ 1列"),
    GRID_2(2, "⊞ 2列"),
    GRID_3(3, "▦ 3列");

    fun next(): SyncViewLayout = when (this) {
        LIST -> GRID_2
        GRID_2 -> GRID_3
        GRID_3 -> LIST
    }
}

/**
 * 音楽ソフトのクラウド同期画面 (MusicDriveDiffDialog) の構造を踏襲した
 * ビジュアル（全画像・タグ・AIキャラチャット記録）用クラウド同期ダイアログ。
 * ローカル・クラウド双方の画像サムネイル表示と、1列リスト / 2列グリッド / 3列グリッド切替に対応する。
 */
internal object VisualCloudSyncDialog {

    private const val COLOR_BG = 0xFF000000.toInt()
    private const val COLOR_SURFACE = 0xFF1C1C1E.toInt()
    private const val COLOR_ELEVATED = 0xFF2C2C2E.toInt()
    private const val COLOR_HAIRLINE = 0xFF38383A.toInt()
    private const val COLOR_DOCK = 0xFF111113.toInt()
    private const val COLOR_ACCENT = 0xFFFA2D48.toInt()
    private const val COLOR_ACCENT_SOFT = 0x26FA2D48
    private const val COLOR_SECONDARY = 0xFF98989D.toInt()
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_CLOUD = 0xFF30D158.toInt()
    private const val COLOR_UPLOAD = 0xFFFA2D48.toInt()
    private const val COLOR_WARN = 0xFFFF9F0A.toInt()
    private const val COLOR_DANGER = 0xFFFF453A.toInt()
    private const val COLOR_SCRIM = 0xB3000000.toInt()

    fun show(
        context: Context,
        preloadedScan: VisualDiffScanResult? = null,
        onSyncCompleted: () -> Unit = {}
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_DOCK
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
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
        val btnBack = TextView(context).apply {
            text = "‹ 全画像"
            textSize = 16.5f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        var currentLayout = SyncViewLayout.LIST
        val btnLayout = createNavPill(context, dp, currentLayout.label)
        val btnConfig = createNavPill(context, dp, "総合設定")
        val btnRescan = createNavPill(context, dp, "再確認")

        navBar.addView(btnBack)
        navBar.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        navBar.addView(btnLayout)
        navBar.addView(btnConfig)
        navBar.addView(btnRescan)
        root.addView(navBar)

        // ヘッダー
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (20 * dp).toInt(), (12 * dp).toInt())
        }
        header.addView(TextView(context).apply {
            text = "ビジュアル クラウド同期"
            textSize = 26f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        val tvSubtitle = TextView(context).apply {
            text = "My digital record / user data を検査中..."
            textSize = 13f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (4 * dp).toInt(), 0, 0)
        }
        header.addView(tvSubtitle)

        val statsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, 0)
            visibility = View.GONE
        }
        val tvStats = TextView(context).apply {
            textSize = 12f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (6 * dp).toInt(), 0, 0)
            visibility = View.GONE
        }
        header.addView(statsRow)
        header.addView(tvStats)
        root.addView(header)

        // プリセットバー
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), (10 * dp).toInt())
            clipToPadding = false
        }
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetScroll.addView(presetRow)
        root.addView(presetScroll)

        // スキャン中のみ中央に表示するシンプルローディング
        val scanLoadingBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        scanLoadingBox.addView(ProgressBar(context))
        val tvScanLoadingMsg = TextView(context).apply {
            text = "クラウドを検査中..."
            textSize = 13.5f
            setTextColor(COLOR_SECONDARY)
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), 0)
            gravity = Gravity.CENTER
        }
        scanLoadingBox.addView(tvScanLoadingMsg)
        root.addView(scanLoadingBox)

        // 差分リスト / グリッド
        val syncItems = ArrayList<VisualSyncItem>()
        val displayedItems = ArrayList<VisualSyncItem>()
        val userSelectedActions = HashMap<String, VisualSyncAction>()
        var isScanning = false
        var onActionUpdated: () -> Unit = {}
        var openPreview: (VisualSyncItem, Int) -> Unit = { _, _ -> }
        val adapter = SyncItemAdapter(
            items = displayedItems,
            dp = dp,
            layoutMode = currentLayout,
            onThumbClick = { item, pos -> openPreview(item, pos) },
            onChanged = {
                for (it in syncItems) {
                    if (it.action != it.defaultAction) {
                        userSelectedActions[it.id] = it.action
                    } else {
                        userSelectedActions.remove(it.id)
                    }
                }
                onActionUpdated()
            }
        )
        openPreview = { item, pos ->
            val isImageKind = item.kind == VisualSyncKind.CLOUD_ONLY_IMAGE ||
                item.kind == VisualSyncKind.PHONE_ONLY_IMAGE ||
                item.kind == VisualSyncKind.MODIFIED_IMAGE ||
                item.kind == VisualSyncKind.PHONE_ONLY_THUMB
            if (isImageKind) {
                showImagePreviewDialog(
                    context = context,
                    dp = dp,
                    item = item,
                    accessToken = adapter.accessToken,
                    isQueued = item.id in VisualCloudDiffSync.queuedKeys(),
                    onUpdated = {
                        if (item.action != item.defaultAction) {
                            userSelectedActions[item.id] = item.action
                        } else {
                            userSelectedActions.remove(item.id)
                        }
                        if (pos in displayedItems.indices) {
                            adapter.notifyItemChanged(pos)
                        } else {
                            adapter.notifyDataSetChanged()
                        }
                        onActionUpdated()
                    }
                )
            }
        }
        val gridLm = GridLayoutManager(context, currentLayout.spanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    val item = displayedItems.getOrNull(position)
                    if (
                        item?.kind == VisualSyncKind.METADATA_BUNDLE ||
                        item?.kind == VisualSyncKind.TAGS_PROMPTS ||
                        item?.kind == VisualSyncKind.CHAT_SESSIONS
                    ) {
                        return spanCount
                    }
                    return 1
                }
            }
        }
        val recycler = RecyclerView(context).apply {
            layoutManager = gridLm
            this.adapter = adapter
            visibility = View.GONE
            setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), (12 * dp).toInt())
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(recycler)

        btnLayout.setOnClickListener {
            currentLayout = currentLayout.next()
            btnLayout.text = currentLayout.label
            gridLm.spanCount = currentLayout.spanCount
            adapter.layoutMode = currentLayout
            adapter.notifyDataSetChanged()
        }

        // 空/完了メッセージ
        val tvEmpty = TextView(context).apply {
            textSize = 15f
            setTextColor(COLOR_SUCCESS)
            gravity = Gravity.CENTER
            setPadding((24 * dp).toInt(), (32 * dp).toInt(), (24 * dp).toInt(), (32 * dp).toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(tvEmpty)

        // 下部実行ドック（Goサインボタン & 同期中にひょこっと出る転送速度バー）
        val dock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_DOCK)
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
        }
        val executeBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val tvDockHint = TextView(context).apply {
            textSize = 12f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, 0, 0, (8 * dp).toInt())
        }
        val btnExecute = TextView(context).apply {
            text = "同期を実行"
            textSize = 15.5f
            setTextColor(Color.BLACK)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            setPadding(0, (13 * dp).toInt(), 0, (13 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(COLOR_ACCENT)
            }
        }
        executeBox.addView(tvDockHint)
        executeBox.addView(btnExecute)

        val bottomSpeedBar = SyncProgressDashboardView(context, COLOR_ACCENT).apply {
            visibility = View.GONE
        }
        dock.addView(executeBox)
        dock.addView(bottomSpeedBar)
        root.addView(dock)

        fun updateDock() {
            val queued = VisualCloudDiffSync.queuedKeys()
            val running = VisualCloudDiffSync.isSyncRunning()
            val addable = syncItems.filter { it.action != VisualSyncAction.SKIP && it.id !in queued }
            val mergeCount = addable.count { it.action == VisualSyncAction.MERGE }
            val downCount = addable.count { it.action == VisualSyncAction.DRIVE_TO_PHONE }
            val upCount = addable.count { it.action == VisualSyncAction.PHONE_TO_DRIVE }
            val trashCount = addable.count { it.action == VisualSyncAction.TRASH_DRIVE }
            val activeTotal = mergeCount + downCount + upCount + trashCount
            val mergePrefix = if (mergeCount > 0) "両方統合: ${mergeCount}件  /  " else ""
            val trashSuffix = if (trashCount > 0) "  /  クラウド削除: ${trashCount}件" else ""

            if (running) {
                executeBox.visibility = if (activeTotal > 0) View.VISIBLE else View.GONE
                tvDockHint.text = "同期中に追加可能: " +
                    (if (mergeCount > 0) "統合 ${mergeCount}件 / " else "") +
                    "取得 ${downCount}件 / 保存 ${upCount}件" +
                    (if (trashCount > 0) " / 削除 ${trashCount}件" else "")
                btnExecute.isEnabled = activeTotal > 0
                btnExecute.alpha = 1f
                btnExecute.text = "＋ キューへ追加 (${activeTotal}件)"
            } else if (isScanning) {
                executeBox.visibility = View.VISIBLE
                tvDockHint.text = "スキャン中でも検出済みを即実行可能 · ${mergePrefix}取得: ${downCount}件  /  保存: ${upCount}件$trashSuffix"
                btnExecute.isEnabled = activeTotal > 0
                btnExecute.alpha = if (activeTotal > 0) 1f else 0.45f
                btnExecute.text = if (activeTotal > 0) "検出済みの${activeTotal}件を今すぐ同期" else "スキャン中..."
            } else {
                executeBox.visibility = View.VISIBLE
                tvDockHint.text = "${mergePrefix}端末へ取得: ${downCount}件  /  クラウドへ保存: ${upCount}件$trashSuffix"
                btnExecute.isEnabled = activeTotal > 0
                btnExecute.alpha = if (activeTotal > 0) 1f else 0.4f
                btnExecute.text = if (activeTotal > 0) "${activeTotal}件の同期を実行" else "実行対象なし"
            }
        }
        onActionUpdated = { updateDock() }

        val presetPills = ArrayList<Pair<VisualSyncPreset, TextView>>()
        fun highlightPresetPill(selected: VisualSyncPreset?) {
            for ((p, tv) in presetPills) {
                val active = p == selected
                val bgColor = when {
                    !active -> COLOR_ELEVATED
                    p == VisualSyncPreset.MIRROR_DEVICE -> COLOR_DANGER
                    else -> COLOR_ACCENT
                }
                tv.background = GradientDrawable().apply {
                    cornerRadius = 18f * dp
                    setColor(bgColor)
                }
                tv.setTypeface(Typeface.create("sans-serif-medium", if (active) Typeface.BOLD else Typeface.NORMAL))
            }
        }

        fun addPresetPill(label: String, preset: VisualSyncPreset) {
            val pill = TextView(context).apply {
                text = label
                textSize = 12.5f
                setTextColor(Color.WHITE)
                setPadding((14 * dp).toInt(), (7 * dp).toInt(), (14 * dp).toInt(), (7 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 18f * dp
                    setColor(COLOR_ELEVATED)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * dp).toInt()
                }
                setOnClickListener {
                    VisualCloudDiffSync.applyPreset(syncItems, preset)
                    userSelectedActions.clear()
                    for (it in syncItems) {
                        userSelectedActions[it.id] = it.action
                    }
                    // displayedItems の参照を syncItems と完全一致させて確実に全カードを再描画する
                    val syncById = syncItems.associateBy { it.id }
                    for (i in displayedItems.indices) {
                        val updated = syncById[displayedItems[i].id]
                        if (updated != null) {
                            displayedItems[i] = updated
                        }
                    }
                    highlightPresetPill(preset)
                    adapter.notifyDataSetChanged()
                    updateDock()
                }
            }
            presetPills.add(preset to pill)
            presetRow.addView(pill)
        }
        addPresetPill("自動判定（新しい方）", VisualSyncPreset.BIDIRECTIONAL)
        addPresetPill("クラウドを優先", VisualSyncPreset.PREFER_CLOUD)
        addPresetPill("この端末を優先", VisualSyncPreset.PREFER_DEVICE)
        addPresetPill("端末に揃える（クラウド削除）", VisualSyncPreset.MIRROR_DEVICE)
        addPresetPill("すべてスキップ", VisualSyncPreset.CLEAR_ALL)

        fun makeStatChip(label: String, color: Int): TextView = TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(color)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor((color and 0x00FFFFFF) or 0x22000000)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (8 * dp).toInt()
            }
        }

        var latestScanSnapshot: VisualDiffScanResult? = null
        var revealJob: Job? = null

        fun startIncrementalReveal() {
            if (revealJob?.isActive == true) return
            revealJob = scope.launch {
                while (displayedItems.size < syncItems.size) {
                    if (VisualCloudDiffSync.isSyncRunning()) break
                    val start = displayedItems.size
                    val remaining = syncItems.size - start
                    val step = when {
                        start < 12 -> 1
                        remaining > 40 -> 3
                        remaining > 18 -> 2
                        else -> 1
                    }
                    val end = minOf(syncItems.size, start + step)
                    for (i in start until end) {
                        displayedItems.add(syncItems[i])
                    }
                    adapter.notifyItemRangeInserted(start, end - start)
                    if (recycler.visibility != View.VISIBLE) {
                        tvEmpty.visibility = View.GONE
                        presetScroll.visibility = View.VISIBLE
                        recycler.visibility = View.VISIBLE
                    }
                    val snap = latestScanSnapshot
                    tvSubtitle.text = if (snap?.isPartial == true) {
                        val tail = snap.scanProgressText ?: "2ハッシュ照合中..."
                        "順次検出中（現在 ${displayedItems.size}件）· $tail"
                    } else {
                        "差分を表示中（${displayedItems.size} / ${syncItems.size}件）..."
                    }
                    updateDock()
                    delay(if (start < 12) 22L else 14L)
                }
                val snap = latestScanSnapshot
                if (!VisualCloudDiffSync.isSyncRunning() && snap != null) {
                    isScanning = snap.isPartial
                    btnRescan.isEnabled = !snap.isPartial
                    if (displayedItems.isEmpty() && !snap.isPartial) {
                        CloudDirtyTracker.clearAll(context, SyncDomain.VISUAL)
                        recycler.visibility = View.GONE
                        presetScroll.visibility = View.GONE
                        tvEmpty.visibility = View.VISIBLE
                        tvEmpty.setTextColor(COLOR_SUCCESS)
                        tvEmpty.text = "✓ クラウドと端末は2ハッシュで完全一致しています"
                        tvSubtitle.text = "差分は見つかりませんでした"
                    } else if (displayedItems.isNotEmpty()) {
                        tvSubtitle.text = if (snap.isPartial) {
                            val tail = snap.scanProgressText ?: "残りを検査中..."
                            "順次検出中（現在 ${displayedItems.size}件）· $tail"
                        } else {
                            "${displayedItems.size}件の差分が見つかりました（タップして方向を切替）"
                        }
                    }
                    updateDock()
                }
            }
        }

        fun bindScanResult(scan: VisualDiffScanResult) {
            latestScanSnapshot = scan
            isScanning = scan.isPartial
            btnRescan.isEnabled = !scan.isPartial
            bottomSpeedBar.hideBar()
            executeBox.visibility = View.VISIBLE
            adapter.queuedKeys = emptySet()
            adapter.itemProgress = emptyMap()
            adapter.failedKeys = emptySet()
            if (!scan.errorMessage.isNullOrBlank()) {
                revealJob?.cancel()
                scanLoadingBox.visibility = View.GONE
                recycler.visibility = View.GONE
                presetScroll.visibility = View.GONE
                statsRow.visibility = View.GONE
                tvStats.visibility = View.GONE
                tvEmpty.visibility = View.VISIBLE
                tvEmpty.setTextColor(COLOR_DANGER)
                tvEmpty.text = scan.errorMessage
                tvSubtitle.text = "接続設定を確認してください"
                syncItems.clear()
                displayedItems.clear()
                adapter.notifyDataSetChanged()
                updateDock()
                return
            }

            // ユーザーがスキャン中に切り替えたアクションとインライン編集タグを維持する
            val existingById = displayedItems.associateBy { it.id }
            val mergedItems = scan.items.map { item ->
                val prev = existingById[item.id]
                val override = userSelectedActions[item.id]
                val nextAction = if (override != null && override in item.availableActions()) {
                    override
                } else {
                    item.action
                }
                val copied = item.copy(action = nextAction)
                if (prev?.editedTags != null) {
                    copied.editedTags = prev.editedTags
                    copied.subtitle = prev.subtitle
                    copied.changeReasons = prev.changeReasons
                }
                copied
            }

            // スキャン途中(isPartial=true)でまだ0件の間は絶対に「完全一致」を表示しない
            if (scan.isPartial && mergedItems.isEmpty()) {
                tvEmpty.visibility = View.GONE
                if (displayedItems.isEmpty()) {
                    scanLoadingBox.visibility = View.VISIBLE
                    tvScanLoadingMsg.text = scan.scanProgressText ?: "2ハッシュで照合中..."
                    tvSubtitle.text = scan.scanProgressText ?: "My digital record / user data を検査中..."
                } else {
                    scanLoadingBox.visibility = View.GONE
                    val tail = scan.scanProgressText ?: "最新状態を確認中..."
                    tvSubtitle.text = "最新状態を確認中... · $tail"
                }
                updateDock()
                return
            }

            scanLoadingBox.visibility = View.GONE
            statsRow.removeAllViews()
            val modCnt = mergedItems.count {
                it.kind == VisualSyncKind.MODIFIED_IMAGE ||
                    it.kind == VisualSyncKind.METADATA_BUNDLE ||
                    it.kind == VisualSyncKind.TAGS_PROMPTS ||
                    it.kind == VisualSyncKind.CHAT_SESSIONS
            }
            val cloudOnlyCnt = mergedItems.count { it.kind == VisualSyncKind.CLOUD_ONLY_IMAGE || it.kind == VisualSyncKind.CLOUD_ONLY_THREEJS }
            val phoneOnlyCnt = mergedItems.count {
                it.kind == VisualSyncKind.PHONE_ONLY_IMAGE ||
                    it.kind == VisualSyncKind.PHONE_ONLY_THUMB ||
                    it.kind == VisualSyncKind.PHONE_ONLY_THREEJS
            }
            if (modCnt > 0) statsRow.addView(makeStatChip("変更あり ${modCnt}件", COLOR_WARN))
            if (cloudOnlyCnt > 0) statsRow.addView(makeStatChip("クラウド新規 ${cloudOnlyCnt}件", COLOR_SUCCESS))
            if (phoneOnlyCnt > 0) statsRow.addView(makeStatChip("未送信 ${phoneOnlyCnt}件", COLOR_ACCENT))
            val logChip = makeStatChip("⏱ 計測ログ", COLOR_SECONDARY).apply {
                setOnClickListener { showTimingLogDialog(context, dp) }
            }
            statsRow.addView(logChip)
            statsRow.visibility = View.VISIBLE

            tvStats.visibility = View.VISIBLE
            val threeJsStats = if (scan.localThreeJsCount > 0 || scan.cloudThreeJsCount > 0) {
                " / 3D ${scan.localThreeJsCount}↔${scan.cloudThreeJsCount}"
            } else {
                ""
            }
            tvStats.text = "2ハッシュ整合 ${scan.syncedImageCount} / クラウド画像 ${scan.cloudImageCount} / タグ ${scan.localTagCount}↔${scan.cloudTagCount} / チャット ${scan.localChatCount}↔${scan.cloudChatCount}$threeJsStats"
            if (!scan.accessToken.isNullOrBlank()) {
                adapter.accessToken = scan.accessToken
            }

            val prevDisplayed = displayedItems.size
            val canStreamAppend = mergedItems.isNotEmpty() &&
                mergedItems.size >= prevDisplayed &&
                (0 until prevDisplayed).all { idx -> displayedItems[idx].id == mergedItems[idx].id }

            syncItems.clear()
            syncItems.addAll(mergedItems)

            if (mergedItems.isEmpty()) {
                if (!scan.isPartial) {
                    CloudDirtyTracker.clearAll(context, SyncDomain.VISUAL)
                }
                revealJob?.cancel()
                displayedItems.clear()
                adapter.notifyDataSetChanged()
                recycler.visibility = View.GONE
                presetScroll.visibility = View.GONE
                tvEmpty.visibility = View.VISIBLE
                tvEmpty.setTextColor(COLOR_SUCCESS)
                tvEmpty.text = "✓ クラウドと端末は2ハッシュで完全一致しています"
                tvSubtitle.text = "差分は見つかりませんでした"
                updateDock()
                return
            }

            if (canStreamAppend) {
                // 既存表示分のインスタンス参照を syncItems と統一（プリセット・個別変更のズレを防止）
                for (idx in 0 until prevDisplayed) {
                    displayedItems[idx] = syncItems[idx]
                }
                // 1件ずつポロポロと軽快に順次差し込む
                if (displayedItems.size < syncItems.size) {
                    startIncrementalReveal()
                } else {
                    tvEmpty.visibility = View.GONE
                    presetScroll.visibility = View.VISIBLE
                    recycler.visibility = View.VISIBLE
                    tvSubtitle.text = if (scan.isPartial) {
                        val tail = scan.scanProgressText ?: "残りを検査中..."
                        "順次検出中（現在 ${displayedItems.size}件）· $tail"
                    } else {
                        "${displayedItems.size}件の差分が見つかりました（タップして方向を切替）"
                    }
                    updateDock()
                }
            } else {
                revealJob?.cancel()
                displayedItems.clear()
                displayedItems.addAll(syncItems)
                adapter.notifyDataSetChanged()
                tvEmpty.visibility = View.GONE
                presetScroll.visibility = View.VISIBLE
                recycler.visibility = View.VISIBLE
                tvSubtitle.text = if (scan.isPartial) {
                    val tail = scan.scanProgressText ?: "残りを検査中..."
                    "順次検出中（現在 ${displayedItems.size}件）· $tail"
                } else {
                    "${displayedItems.size}件の差分が見つかりました（タップして方向を切替）"
                }
                updateDock()
            }
        }

        fun renderActiveSyncUi(st: SyncProgressSnapshot) {
            revealJob?.cancel()
            scanLoadingBox.visibility = View.GONE
            presetScroll.visibility = View.GONE
            btnRescan.isEnabled = false
            bottomSpeedBar.showPopUpIfHidden()
            bottomSpeedBar.render(st)

            val queued = VisualCloudDiffSync.queuedKeys()
            if (syncItems.isEmpty()) {
                syncItems.addAll(VisualCloudDiffSync.activeSessionItems())
            }
            val remaining = syncItems.filter { it.id !in st.completedKeys }
            displayedItems.clear()
            displayedItems.addAll(remaining)
            adapter.queuedKeys = queued
            adapter.itemProgress = st.itemProgress
            adapter.failedKeys = st.failedKeys
            adapter.notifyDataSetChanged()

            if (displayedItems.isEmpty()) {
                recycler.visibility = View.GONE
                tvEmpty.visibility = View.VISIBLE
                tvEmpty.setTextColor(COLOR_ACCENT)
                tvEmpty.text = "最終処理中..."
            } else {
                tvEmpty.visibility = View.GONE
                recycler.visibility = View.VISIBLE
            }
            tvSubtitle.text = "同期を実行中（残り ${displayedItems.size} 件・未投入アイテムはタップで追加可能）"
            updateDock()
        }

        fun runScan(keepVisibleWhileScanning: Boolean = false, forceFullRefresh: Boolean = false) {
            revealJob?.cancel()
            isScanning = true
            btnRescan.isEnabled = false
            bottomSpeedBar.hideBar()
            executeBox.visibility = View.VISIBLE
            if (!keepVisibleWhileScanning) {
                userSelectedActions.clear()
                syncItems.clear()
                displayedItems.clear()
                adapter.notifyDataSetChanged()
                scanLoadingBox.visibility = View.VISIBLE
                recycler.visibility = View.GONE
                tvEmpty.visibility = View.GONE
                presetScroll.visibility = View.GONE
                tvScanLoadingMsg.text = "Google Drive と照合中..."
                tvSubtitle.text = "My digital record / user data を検査中..."
            } else {
                tvEmpty.visibility = View.GONE
                tvSubtitle.text = "最新状態を確認中..."
            }
            updateDock()

            scope.launch {
                val scan = try {
                    VisualCloudDiffSync.scanDiffs(
                        context = context,
                        forceFullRefresh = forceFullRefresh,
                        onPartialResult = { partial ->
                            scope.launch {
                                if (!VisualCloudDiffSync.isSyncRunning()) {
                                    bindScanResult(partial)
                                } else {
                                    val existingIds = syncItems.mapTo(HashSet()) { it.id }
                                    val completedIds = VisualCloudDiffSync.sessionState.value.completedKeys
                                    val newlyFound = partial.items.filter { it.id !in existingIds && it.id !in completedIds }
                                    if (newlyFound.isNotEmpty()) {
                                        syncItems.addAll(newlyFound)
                                        displayedItems.addAll(newlyFound)
                                        adapter.notifyDataSetChanged()
                                        updateDock()
                                    }
                                }
                            }
                        },
                        onProgress = { msg ->
                            scope.launch {
                                if (scanLoadingBox.visibility == View.VISIBLE) {
                                    tvScanLoadingMsg.text = msg
                                } else if (isScanning) {
                                    tvSubtitle.text = if (displayedItems.isNotEmpty()) {
                                        "順次検出中（現在 ${displayedItems.size}件）· $msg"
                                    } else {
                                        msg
                                    }
                                }
                            }
                        }
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    VisualDiffScanResult(
                        items = emptyList(),
                        localImageCount = 0,
                        cloudImageCount = 0,
                        syncedImageCount = 0,
                        localTagCount = 0,
                        cloudTagCount = 0,
                        localChatCount = 0,
                        cloudChatCount = 0,
                        errorMessage = "スキャン中にエラーが発生しました: ${e.message ?: e.javaClass.simpleName}"
                    )
                }
                if (!VisualCloudDiffSync.isSyncRunning()) {
                    bindScanResult(scan)
                } else {
                    isScanning = false
                    btnRescan.isEnabled = true
                    val existingIds = syncItems.mapTo(HashSet()) { it.id }
                    val completedIds = VisualCloudDiffSync.sessionState.value.completedKeys
                    val newlyFound = scan.items.filter { it.id !in existingIds && it.id !in completedIds }
                    if (newlyFound.isNotEmpty()) {
                        syncItems.addAll(newlyFound)
                        displayedItems.addAll(newlyFound)
                        adapter.notifyDataSetChanged()
                    }
                    updateDock()
                }
            }
        }

        btnRescan.setOnClickListener { runScan(keepVisibleWhileScanning = false, forceFullRefresh = true) }
        btnConfig.setOnClickListener {
            AppCloudSyncSettingsDialog.show(context) {
                runScan()
            }
        }
        fun launchSyncQueue(toQueue: List<VisualSyncItem>) {
            val wasRunning = VisualCloudDiffSync.isSyncRunning()
            val added = VisualCloudDiffSync.startBackgroundSync(context, toQueue)
            if (added && wasRunning) {
                Toast.makeText(context, "${toQueue.size}件を同期キューへ追加しました", Toast.LENGTH_SHORT).show()
                renderActiveSyncUi(VisualCloudDiffSync.sessionState.value)
            }
        }

        btnExecute.setOnClickListener {
            val queued = VisualCloudDiffSync.queuedKeys()
            val toQueue = syncItems.filter { it.action != VisualSyncAction.SKIP && it.id !in queued }
            if (toQueue.isEmpty()) {
                return@setOnClickListener
            }
            val trashCount = toQueue.count { it.action == VisualSyncAction.TRASH_DRIVE }
            if (trashCount > 0) {
                android.app.AlertDialog.Builder(context)
                    .setTitle("クラウド上のファイルを削除")
                    .setMessage("選択したクラウド側の ${trashCount} 件を Google Drive のゴミ箱へ移動します。よろしいですか？")
                    .setPositiveButton("実行する") { _, _ ->
                        launchSyncQueue(toQueue)
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            } else {
                launchSyncQueue(toQueue)
            }
        }

        // バックグラウンド同期の進捗・速度をリアルタイム監視（完了しても画面を閉じず次の Go サイン準備）
        var sawRunningInDialog = false
        scope.launch {
            VisualCloudDiffSync.sessionState.collect { st ->
                if (st.running) {
                    sawRunningInDialog = true
                    renderActiveSyncUi(st)
                } else if (sawRunningInDialog) {
                    sawRunningInDialog = false
                    btnRescan.isEnabled = true
                    bottomSpeedBar.hideBar()
                    adapter.queuedKeys = emptySet()
                    adapter.itemProgress = emptyMap()
                    adapter.failedKeys = st.failedKeys
                    syncItems.removeAll { it.id in st.completedKeys }
                    displayedItems.clear()
                    displayedItems.addAll(syncItems)
                    adapter.notifyDataSetChanged()

                    val summary = VisualCloudDiffSync.consumeCompletedSummary()
                    if (!summary.isNullOrBlank()) {
                        Toast.makeText(context, summary, Toast.LENGTH_LONG).show()
                    }
                    onSyncCompleted()

                    if (displayedItems.isEmpty()) {
                        recycler.visibility = View.GONE
                        presetScroll.visibility = View.GONE
                        tvEmpty.visibility = View.VISIBLE
                        tvEmpty.setTextColor(COLOR_SUCCESS)
                        val timingShort = VisualCloudDiffSync.getLatestExecShortSummary()
                        tvEmpty.text = if (timingShort.isNotBlank()) {
                            "✓ 同期が完了しました\n\n$timingShort\n\n📋 タップして全タスクの計測ログを表示・コピー"
                        } else {
                            "✓ 同期が完了しました\n\n📋 タップして計測ログを表示・コピー"
                        }
                        tvEmpty.setOnClickListener { showTimingLogDialog(context, dp) }
                        statsRow.removeAllViews()
                        statsRow.addView(makeStatChip("⏱ 計測ログを見る・コピー", COLOR_ACCENT).apply {
                            setOnClickListener { showTimingLogDialog(context, dp) }
                        })
                        statsRow.visibility = View.VISIBLE
                        tvSubtitle.text = "残りの差分はありません"
                    } else {
                        tvEmpty.visibility = View.GONE
                        presetScroll.visibility = View.VISIBLE
                        recycler.visibility = View.VISIBLE
                        tvSubtitle.text = "同期完了 · 残り ${displayedItems.size}件（次の Go サインを出せます）"
                    }
                    updateDock()
                }
            }
        }

        dialog.setContentView(root)
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()

        if (VisualCloudDiffSync.isSyncRunning()) {
            renderActiveSyncUi(VisualCloudDiffSync.sessionState.value)
        } else if (preloadedScan != null) {
            bindScanResult(preloadedScan)
        } else {
            val cached = VisualCloudDiffSync.peekLastScanResult()
            if (cached != null) {
                bindScanResult(cached.copy(isPartial = true, scanProgressText = "最新状態を確認中..."))
                runScan(keepVisibleWhileScanning = true)
            } else {
                runScan(keepVisibleWhileScanning = false)
            }
        }
    }

    private fun showTimingLogDialog(context: Context, dp: Float) {
        val logText = VisualCloudDiffSync.getLatestTimingLog(context)
        val scroll = ScrollView(context).apply {
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
        }
        val tv = TextView(context).apply {
            text = logText
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E5E5EA"))
            setTextIsSelectable(true)
        }
        scroll.addView(tv)
        android.app.AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("同期・スキャン処理時間ログ")
            .setView(scroll)
            .setPositiveButton("クリップボードにコピー") { _, _ ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("visual_sync_timing_log", logText))
                Toast.makeText(context, "計測ログをコピーしました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun createNavPill(context: Context, dp: Float, label: String): TextView {
        return TextView(context).apply {
            text = label
            textSize = 12.5f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(COLOR_ACCENT_SOFT)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (6 * dp).toInt()
            }
        }
    }

    /**
     * サムネイルタップ時に画像を全画面表示し、その場で3つの同期アクション選択と
     * タグの追加・削除を行えるプレビューダイアログ。
     */
    private fun showImagePreviewDialog(
        context: Context,
        dp: Float,
        item: VisualSyncItem,
        accessToken: String?,
        isQueued: Boolean,
        onUpdated: () -> Unit
    ) {
        val previewDialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        previewDialog.window?.apply {
            statusBarColor = Color.BLACK
            navigationBarColor = Color.BLACK
        }

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
        }

        val fullImage = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val loadingSpinner = ProgressBar(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                (44 * dp).toInt(),
                (44 * dp).toInt(),
                Gravity.CENTER
            )
        }
        root.addView(fullImage)
        root.addView(loadingSpinner)

        // フル解像度読み込み（Glide バージョン非依存の DrawableImageViewTarget を使用）
        val imageTarget = object : DrawableImageViewTarget(fullImage) {
            override fun setResource(resource: Drawable?) {
                super.setResource(resource)
                if (resource != null) {
                    loadingSpinner.visibility = View.GONE
                }
            }

            override fun onLoadFailed(errorDrawable: Drawable?) {
                super.onLoadFailed(errorDrawable)
                loadingSpinner.visibility = View.GONE
            }
        }
        if (!item.localUri.isNullOrBlank()) {
            Glide.with(context)
                .load(Uri.parse(item.localUri))
                .fitCenter()
                .into(imageTarget)
        } else {
            val effectiveUrl = item.driveFileId?.takeIf { it.isNotBlank() && !accessToken.isNullOrBlank() }?.let { fid ->
                "https://www.googleapis.com/drive/v3/files/$fid?alt=media"
            } ?: item.thumbnailUrl
            if (!effectiveUrl.isNullOrBlank()) {
                val model: Any = if (!accessToken.isNullOrBlank() && effectiveUrl.contains("googleapis.com")) {
                    GlideUrl(
                        effectiveUrl,
                        LazyHeaders.Builder().addHeader("Authorization", "Bearer $accessToken").build()
                    )
                } else {
                    effectiveUrl
                }
                Glide.with(context)
                    .load(model)
                    .fitCenter()
                    .into(imageTarget)
            } else {
                loadingSpinner.visibility = View.GONE
            }
        }

        // 上部バー（閉じる ＋ ファイル名）
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xB8000000.toInt())
            setPadding((14 * dp).toInt(), (14 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        val btnClose = TextView(context).apply {
            text = "✕ 閉じる"
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((12 * dp).toInt(), (7 * dp).toInt(), (12 * dp).toInt(), (7 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(0x663A3A3C)
            }
            setOnClickListener { previewDialog.dismiss() }
        }
        val tvHeaderTitle = TextView(context).apply {
            text = item.title
            textSize = 14f
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (12 * dp).toInt()
            }
        }
        topBar.addView(btnClose)
        topBar.addView(tvHeaderTitle)
        root.addView(topBar)

        // 下部コントロールパネル（タグ編集 ＋ 3つのアクションボタン）
        val bottomPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xE6141416.toInt())
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        // タグヘッダー行
        val tagHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val tvTagHeader = TextView(context).apply {
            textSize = 13f
            setTextColor(COLOR_SECONDARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnAddTag = TextView(context).apply {
            text = "＋ タグを追加"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(COLOR_ACCENT)
            }
        }
        tagHeaderRow.addView(tvTagHeader)
        tagHeaderRow.addView(btnAddTag)
        bottomPanel.addView(tagHeaderRow)

        // タグチップの横スクロール行
        val tagScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        }
        val tagChipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tagScroll.addView(tagChipRow)
        bottomPanel.addView(tagScroll)

        val currentTags = LinkedHashSet(VisualCloudDiffSync.getCurrentTagsForItem(context, item))

        fun refreshTagChips() {
            tvTagHeader.text = "タグ（${currentTags.size}件・タップで削除）"
            tagChipRow.removeAllViews()
            if (currentTags.isEmpty()) {
                val emptyHint = TextView(context).apply {
                    text = "タグ未設定（右上の「＋ タグを追加」から追加できます）"
                    textSize = 12f
                    setTextColor(COLOR_SECONDARY)
                    setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
                }
                tagChipRow.addView(emptyHint)
            } else {
                for (tag in currentTags) {
                    val chip = TextView(context).apply {
                        text = "#$tag  ✕"
                        textSize = 12.5f
                        setTextColor(Color.WHITE)
                        setPadding((11 * dp).toInt(), (6 * dp).toInt(), (11 * dp).toInt(), (6 * dp).toInt())
                        background = GradientDrawable().apply {
                            cornerRadius = 14f * dp
                            setColor(COLOR_ELEVATED)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginEnd = (6 * dp).toInt()
                        }
                        setOnClickListener {
                            currentTags.remove(tag)
                            VisualCloudDiffSync.applyInlineTagEdit(context, item, currentTags)
                            refreshTagChips()
                            onUpdated()
                        }
                    }
                    tagChipRow.addView(chip)
                }
            }
        }
        refreshTagChips()

        btnAddTag.setOnClickListener {
            showTagPickerDialog(context, dp, currentTags) { updatedSet ->
                currentTags.clear()
                currentTags.addAll(updatedSet)
                VisualCloudDiffSync.applyInlineTagEdit(context, item, currentTags)
                refreshTagChips()
                onUpdated()
            }
        }

        // アクションボタン行（前のUIと同じ3ボタン）
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (14 * dp).toInt()
            }
        }
        fun makeActionBtn(label: String): TextView = TextView(context).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((10 * dp).toInt(), (11 * dp).toInt(), (10 * dp).toInt(), (11 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * dp).toInt()
            }
        }
        fun styleActionBtn(tv: TextView, selected: Boolean, activeColor: Int) {
            tv.setTextColor(if (selected) Color.WHITE else COLOR_SECONDARY)
            tv.background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(if (selected) activeColor else COLOR_ELEVATED)
            }
        }

        val btnMerge = makeActionBtn("両方統合")
        val btnPrimary = makeActionBtn("")
        val btnSecondary = makeActionBtn("")
        val btnSkip = makeActionBtn("スキップ").apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }

        val isMergeable = item.kind == VisualSyncKind.TAGS_PROMPTS ||
            item.kind == VisualSyncKind.CHAT_SESSIONS
        val isBidirectional = item.kind == VisualSyncKind.MODIFIED_IMAGE ||
            item.kind == VisualSyncKind.METADATA_BUNDLE ||
            isMergeable
        val isCloudOnly = item.kind == VisualSyncKind.CLOUD_ONLY_IMAGE ||
            item.kind == VisualSyncKind.CLOUD_ONLY_THREEJS

        fun refreshActionButtons() {
            btnMerge.visibility = if (isMergeable) View.VISIBLE else View.GONE
            if (isMergeable) {
                styleActionBtn(btnMerge, item.action == VisualSyncAction.MERGE, COLOR_SUCCESS)
            }
            if (isBidirectional) {
                btnPrimary.text = "クラウドを採用"
                btnSecondary.text = "端末を採用"
                btnSecondary.visibility = View.VISIBLE
                styleActionBtn(btnPrimary, item.action == VisualSyncAction.DRIVE_TO_PHONE, COLOR_CLOUD)
                styleActionBtn(btnSecondary, item.action == VisualSyncAction.PHONE_TO_DRIVE, COLOR_ACCENT)
                styleActionBtn(btnSkip, item.action == VisualSyncAction.SKIP, COLOR_HAIRLINE)
            } else if (isCloudOnly) {
                btnPrimary.text = "↓ 端末へ取得"
                btnSecondary.text = "× クラウド削除"
                btnSecondary.visibility = View.VISIBLE
                styleActionBtn(btnPrimary, item.action == VisualSyncAction.DRIVE_TO_PHONE, COLOR_SUCCESS)
                styleActionBtn(btnSecondary, item.action == VisualSyncAction.TRASH_DRIVE, COLOR_DANGER)
                styleActionBtn(btnSkip, item.action == VisualSyncAction.SKIP, COLOR_HAIRLINE)
            } else {
                btnPrimary.text = "↑ クラウドへ保存"
                btnSecondary.visibility = View.GONE
                styleActionBtn(btnPrimary, item.action == VisualSyncAction.PHONE_TO_DRIVE, COLOR_UPLOAD)
                styleActionBtn(btnSkip, item.action == VisualSyncAction.SKIP, COLOR_HAIRLINE)
            }
        }

        if (!isQueued) {
            btnMerge.setOnClickListener {
                item.action = VisualSyncAction.MERGE
                refreshActionButtons()
                onUpdated()
            }
            btnPrimary.setOnClickListener {
                item.action = if (isBidirectional || isCloudOnly) {
                    VisualSyncAction.DRIVE_TO_PHONE
                } else {
                    VisualSyncAction.PHONE_TO_DRIVE
                }
                refreshActionButtons()
                onUpdated()
            }
            btnSecondary.setOnClickListener {
                item.action = if (isBidirectional) {
                    VisualSyncAction.PHONE_TO_DRIVE
                } else {
                    VisualSyncAction.TRASH_DRIVE
                }
                refreshActionButtons()
                onUpdated()
            }
            btnSkip.setOnClickListener {
                item.action = VisualSyncAction.SKIP
                refreshActionButtons()
                onUpdated()
            }
        } else {
            btnMerge.alpha = 0.45f
            btnPrimary.alpha = 0.45f
            btnSecondary.alpha = 0.45f
            btnSkip.alpha = 0.45f
        }
        refreshActionButtons()

        actionRow.addView(btnMerge)
        actionRow.addView(btnPrimary)
        actionRow.addView(btnSecondary)
        actionRow.addView(btnSkip)
        bottomPanel.addView(actionRow)
        root.addView(bottomPanel)

        // 画像タップで上下オーバーレイの表示/非表示を切り替え
        var chromeVisible = true
        fullImage.setOnClickListener {
            chromeVisible = !chromeVisible
            val v = if (chromeVisible) View.VISIBLE else View.GONE
            topBar.visibility = v
            bottomPanel.visibility = v
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(
                (14 * dp).toInt(),
                bars.top + (12 * dp).toInt(),
                (14 * dp).toInt(),
                (12 * dp).toInt()
            )
            bottomPanel.setPadding(
                (16 * dp).toInt(),
                (14 * dp).toInt(),
                (16 * dp).toInt(),
                bars.bottom + (16 * dp).toInt()
            )
            insets
        }

        previewDialog.setContentView(root)
        previewDialog.show()
    }

    /** タグチップを横幅に合わせて自動折り返し配置する軽量レイアウト */
    private class TagFlowLayout(context: Context, private val hGap: Int, private val vGap: Int) : ViewGroup(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxW = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            var x = 0
            var y = 0
            var rowH = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                measureChild(
                    child,
                    MeasureSpec.makeMeasureSpec(maxW.coerceAtLeast(0), MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                )
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > 0 && x + cw > maxW) {
                    x = 0
                    y += rowH + vGap
                    rowH = 0
                }
                x += cw + hGap
                if (ch > rowH) rowH = ch
            }
            val totalH = paddingTop + paddingBottom + y + rowH
            setMeasuredDimension(
                MeasureSpec.getSize(widthMeasureSpec),
                resolveSize(totalH, heightMeasureSpec)
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = (r - l) - paddingLeft - paddingRight
            var x = paddingLeft
            var y = paddingTop
            var rowH = 0
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == View.GONE) continue
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                if (x > paddingLeft && (x - paddingLeft) + cw > maxW) {
                    x = paddingLeft
                    y += rowH + vGap
                    rowH = 0
                }
                child.layout(x, y, x + cw, y + ch)
                x += cw + hGap
                if (ch > rowH) rowH = ch
            }
        }
    }

    /**
     * キャラチャット等のタグ選択思想を受け継いだ、画面下部から現れる
     * 要素別ジャンル分け（キャラクター・衣装・場所・ストーリー・その他等）タグピッカー。
     */
    private fun showTagPickerDialog(
        context: Context,
        dp: Float,
        initialTags: Set<String>,
        onApply: (Set<String>) -> Unit
    ) {
        val app = context.applicationContext
        if (TagManager.categories.isEmpty()) {
            TagManager.loadTags(app)
        }
        val working = LinkedHashSet(initialTags)
        var activeCategoryFilter: String? = null // null = すべて
        var searchQuery = ""

        val sheetDialog = Dialog(context, android.R.style.Theme_Translucent_NoTitleBar)
        sheetDialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            statusBarColor = Color.TRANSPARENT
            navigationBarColor = 0xFF141418.toInt()
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val backdrop = FrameLayout(context).apply {
            setBackgroundColor(0x99000000.toInt())
            setOnClickListener { sheetDialog.dismiss() }
        }

        val screenHeight = context.resources.displayMetrics.heightPixels
        val sheetHeight = (screenHeight * 0.78f).toInt().coerceAtLeast((420 * dp).toInt())

        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable().apply {
                setColor(0xFF141418.toInt())
                cornerRadii = floatArrayOf(
                    24f * dp, 24f * dp,
                    24f * dp, 24f * dp,
                    0f, 0f,
                    0f, 0f
                )
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                sheetHeight,
                Gravity.BOTTOM
            )
        }

        // 上部ドラッグハンドル風バー
        val handle = View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = 3f * dp
                setColor(0xFF48484A.toInt())
            }
            layoutParams = LinearLayout.LayoutParams((42 * dp).toInt(), (4.5f * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (10 * dp).toInt()
                bottomMargin = (8 * dp).toInt()
            }
        }
        sheet.addView(handle)

        // ヘッダー行（タイトル ＋ 完了ボタン）
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((18 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
        }
        val tvSheetTitle = TextView(context).apply {
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnCancel = TextView(context).apply {
            text = "閉じる"
            textSize = 13f
            setTextColor(COLOR_SECONDARY)
            setPadding((10 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
            setOnClickListener { sheetDialog.dismiss() }
        }
        val btnDone = TextView(context).apply {
            text = "反映する"
            textSize = 13.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((14 * dp).toInt(), (7 * dp).toInt(), (14 * dp).toInt(), (7 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(COLOR_ACCENT)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (6 * dp).toInt()
            }
        }
        headerRow.addView(tvSheetTitle)
        headerRow.addView(btnCancel)
        headerRow.addView(btnDone)
        sheet.addView(headerRow)

        // 検索・新規作成バー
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), (10 * dp).toInt())
        }
        val etSearchOrNew = EditText(context).apply {
            hint = "タグを検索 または 新規追加..."
            setHintTextColor(0xFF8E8E93.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            setSingleLine(true)
            setPadding((14 * dp).toInt(), (9 * dp).toInt(), (14 * dp).toInt(), (9 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(COLOR_ELEVATED)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnQuickAdd = TextView(context).apply {
            text = "＋ 追加"
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((13 * dp).toInt(), (9 * dp).toInt(), (13 * dp).toInt(), (9 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(COLOR_SUCCESS)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (8 * dp).toInt()
            }
        }
        searchRow.addView(etSearchOrNew)
        searchRow.addView(btnQuickAdd)
        sheet.addView(searchRow)

        // ジャンル別クイックフィルタタブ（横スクロール）
        val catTabScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), (10 * dp).toInt())
            clipToPadding = false
        }
        val catTabRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        catTabScroll.addView(catTabRow)
        sheet.addView(catTabScroll)

        // メイン：ジャンル別タグセクション一覧
        val sectionsScroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val sectionsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (24 * dp).toInt())
        }
        sectionsScroll.addView(sectionsContainer)
        sheet.addView(sectionsScroll)

        val customAddedTags = LinkedHashSet<String>()

        fun categoryAccentColor(catName: String): Int = when (catName) {
            "キャラクター" -> 0xFFFF375F.toInt()
            "衣装" -> 0xFFBF5AF2.toInt()
            "場所" -> 0xFF32ADE6.toInt()
            "ストーリー" -> 0xFFFF9F0A.toInt()
            "その他" -> 0xFF30D158.toInt()
            else -> COLOR_ACCENT
        }

        fun buildCategorizedSections(): List<Pair<String, List<String>>> {
            val result = ArrayList<Pair<String, List<String>>>()
            val seen = HashSet<String>()
            for (cat in TagManager.categories) {
                val list = ArrayList<String>()
                for (t in cat.tags) {
                    val clean = t.trim()
                    if (clean.isNotEmpty() && seen.add(clean)) {
                        list.add(clean)
                    }
                }
                if (list.isNotEmpty()) {
                    result.add(cat.name to list)
                }
            }
            val uncategorized = ArrayList<String>()
            for (t in working + customAddedTags) {
                val clean = t.trim()
                if (clean.isNotEmpty() && seen.add(clean)) {
                    uncategorized.add(clean)
                }
            }
            if (uncategorized.isNotEmpty()) {
                result.add("未分類・新規" to uncategorized)
            }
            return result
        }

        fun updateHeaderTitle() {
            tvSheetTitle.text = "タグを選択（${working.size}件選択中）"
        }

        lateinit var renderAll: () -> Unit

        fun renderCategoryTabs(sections: List<Pair<String, List<String>>>) {
            catTabRow.removeAllViews()
            val tabItems = listOf<Pair<String, String?>>("すべて" to null) +
                sections.map { (name, _) -> name to name }
            for ((label, filterValue) in tabItems) {
                val selected = activeCategoryFilter == filterValue
                val accent = if (filterValue == null) COLOR_ACCENT else categoryAccentColor(filterValue)
                val pill = TextView(context).apply {
                    text = label
                    textSize = 12.5f
                    setTextColor(if (selected) Color.WHITE else COLOR_SECONDARY)
                    setTypeface(Typeface.create("sans-serif-medium", if (selected) Typeface.BOLD else Typeface.NORMAL))
                    setPadding((13 * dp).toInt(), (6 * dp).toInt(), (13 * dp).toInt(), (6 * dp).toInt())
                    background = GradientDrawable().apply {
                        cornerRadius = 16f * dp
                        setColor(if (selected) accent else COLOR_ELEVATED)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginEnd = (7 * dp).toInt()
                    }
                    setOnClickListener {
                        activeCategoryFilter = filterValue
                        renderAll()
                    }
                }
                catTabRow.addView(pill)
            }
        }

        renderAll = {
            updateHeaderTitle()
            val sections = buildCategorizedSections()
            renderCategoryTabs(sections)
            sectionsContainer.removeAllViews()

            val q = searchQuery.trim().lowercase()
            var shownCount = 0
            for ((catName, tags) in sections) {
                if (activeCategoryFilter != null && activeCategoryFilter != catName) continue
                val filtered = if (q.isEmpty()) tags else tags.filter { it.lowercase().contains(q) }
                if (filtered.isEmpty()) continue
                shownCount += filtered.size

                val accent = categoryAccentColor(catName)
                val selectedInCat = filtered.count { it in working }

                val sectionHeader = TextView(context).apply {
                    text = if (selectedInCat > 0) {
                        "● $catName（選択 $selectedInCat / ${filtered.size}）"
                    } else {
                        "● $catName（${filtered.size}）"
                    }
                    textSize = 13f
                    setTextColor(accent)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    setPadding((2 * dp).toInt(), (10 * dp).toInt(), 0, (8 * dp).toInt())
                }
                sectionsContainer.addView(sectionHeader)

                val flow = TagFlowLayout(context, hGap = (7 * dp).toInt(), vGap = (8 * dp).toInt()).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = (8 * dp).toInt()
                    }
                }
                for (tag in filtered) {
                    val isSelected = tag in working
                    val chip = TextView(context).apply {
                        text = if (isSelected) "✓ $tag" else tag
                        textSize = 13f
                        setTextColor(if (isSelected) Color.WHITE else 0xFFE5E5EA.toInt())
                        setTypeface(Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL))
                        setPadding((12 * dp).toInt(), (7 * dp).toInt(), (12 * dp).toInt(), (7 * dp).toInt())
                        background = GradientDrawable().apply {
                            cornerRadius = 16f * dp
                            setColor(if (isSelected) accent else COLOR_ELEVATED)
                            if (!isSelected) {
                                setStroke((1 * dp).toInt().coerceAtLeast(1), 0xFF3A3A3C.toInt())
                            }
                        }
                        setOnClickListener {
                            if (tag in working) {
                                working.remove(tag)
                            } else {
                                working.add(tag)
                            }
                            renderAll()
                        }
                    }
                    flow.addView(chip)
                }
                sectionsContainer.addView(flow)
            }

            if (shownCount == 0) {
                val emptyView = TextView(context).apply {
                    text = if (q.isNotEmpty()) {
                        "「$searchQuery」に一致するタグはありません。右上の「＋ 追加」で新規作成できます。"
                    } else {
                        "表示できるタグがありません。"
                    }
                    textSize = 13f
                    setTextColor(COLOR_SECONDARY)
                    setPadding((4 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt())
                }
                sectionsContainer.addView(emptyView)
            }
        }

        etSearchOrNew.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                renderAll()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        btnQuickAdd.setOnClickListener {
            val raw = etSearchOrNew.text?.toString()?.trim().orEmpty()
            if (raw.isNotEmpty()) {
                working.add(raw)
                customAddedTags.add(raw)
                etSearchOrNew.setText("")
                searchQuery = ""
                renderAll()
            }
        }

        btnDone.setOnClickListener {
            val pending = etSearchOrNew.text?.toString()?.trim().orEmpty()
            if (pending.isNotEmpty() && pending !in TagManager.allTags) {
                // 入力途中で「反映する」を押しても検索語を誤登録しないよう、既存完全一致のみ補完
            }
            onApply(working)
            sheetDialog.dismiss()
        }

        ViewCompat.setOnApplyWindowInsetsListener(sheet) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            sheet.setPadding(0, 0, 0, bars.bottom)
            insets
        }

        renderAll()
        backdrop.addView(sheet)
        sheetDialog.setContentView(backdrop)
        sheet.translationY = sheetHeight.toFloat()
        sheetDialog.show()
        sheet.animate()
            .translationY(0f)
            .setDuration(220L)
            .start()
    }

    private class SyncItemAdapter(
        private val items: List<VisualSyncItem>,
        private val dp: Float,
        var layoutMode: SyncViewLayout,
        private val onThumbClick: (VisualSyncItem, Int) -> Unit,
        private val onChanged: () -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            private const val TYPE_LIST = 0
            private const val TYPE_GRID = 1
        }

        var accessToken: String? = null
        var queuedKeys: Set<String> = emptySet()
        var itemProgress: Map<String, Int> = emptyMap()
        var failedKeys: Set<String> = emptySet()

        class ListHolder(
            val card: LinearLayout,
            val ivThumb: ImageView,
            val tvThumbIcon: TextView,
            val tvStatusDot: TextView,
            val tvTitle: TextView,
            val tvSub: TextView,
            val tvBadge: TextView,
            val tvReasons: TextView,
            val choiceRow: LinearLayout,
            val btnUseMerge: TextView,
            val btnUseCloud: TextView,
            val btnUsePhone: TextView,
            val btnUseSkip: TextView,
            val progressBar: ProgressBar
        ) : RecyclerView.ViewHolder(card)

        class GridHolder(
            val card: FrameLayout,
            val ivThumb: ImageView,
            val tvThumbIcon: TextView,
            val tvTitle: TextView,
            val tvBadge: TextView,
            val progressBar: ProgressBar
        ) : RecyclerView.ViewHolder(card)

        override fun getItemViewType(position: Int): Int {
            val item = items[position]
            if (
                layoutMode == SyncViewLayout.LIST ||
                item.kind == VisualSyncKind.METADATA_BUNDLE ||
                item.kind == VisualSyncKind.TAGS_PROMPTS ||
                item.kind == VisualSyncKind.CHAT_SESSIONS
            ) {
                return TYPE_LIST
            }
            return TYPE_GRID
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            if (viewType == TYPE_GRID) {
                return createGridHolder(ctx, parent)
            }
            return createListHolder(ctx)
        }

        private fun createListHolder(ctx: Context): ListHolder {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 16f * dp
                    setColor(COLOR_SURFACE)
                    setStroke((1 * dp).toInt().coerceAtLeast(1), COLOR_HAIRLINE)
                }
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = (4 * dp).toInt()
                    setMargins(m, 0, m, (10 * dp).toInt())
                }
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
            }

            val thumbSize = (54 * dp).toInt()
            val thumbBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                    marginEnd = (12 * dp).toInt()
                    topMargin = (2 * dp).toInt()
                }
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(COLOR_ELEVATED)
                }
                clipToOutline = true
            }
            val tvThumbIcon = TextView(ctx).apply {
                text = ""
                textSize = 20f
                gravity = Gravity.CENTER
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val ivThumb = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            thumbBox.addView(tvThumbIcon)
            thumbBox.addView(ivThumb)

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val statusBadgeRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val tvStatusDot = TextView(ctx).apply {
                textSize = 11f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvBadge = TextView(ctx).apply {
                textSize = 11f
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                setPadding((9 * dp).toInt(), (4 * dp).toInt(), (9 * dp).toInt(), (4 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            statusBadgeRow.addView(tvStatusDot)
            statusBadgeRow.addView(tvBadge)

            val tvTitle = TextView(ctx).apply {
                textSize = 14.5f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(2f * dp, 1f)
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            val tvSub = TextView(ctx).apply {
                textSize = 12f
                setTextColor(COLOR_SECONDARY)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(1.5f * dp, 1f)
                setPadding(0, (3 * dp).toInt(), 0, 0)
            }
            textCol.addView(statusBadgeRow)
            textCol.addView(tvTitle)
            textCol.addView(tvSub)

            topRow.addView(thumbBox)
            topRow.addView(textCol)
            card.addView(topRow)

            val tvReasons = TextView(ctx).apply {
                textSize = 12f
                setTextColor(0xFFC7C7CC.toInt())
                setLineSpacing(3f * dp, 1f)
                setPadding(0, (8 * dp).toInt(), 0, 0)
                visibility = View.GONE
            }
            card.addView(tvReasons)

            fun makeChoiceChip(label: String): TextView = TextView(ctx).apply {
                text = label
                textSize = 11.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                gravity = Gravity.CENTER
                setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (6 * dp).toInt()
                }
            }
            val btnUseMerge = makeChoiceChip("両方統合").apply {
                visibility = View.GONE
            }
            val btnUseCloud = makeChoiceChip("クラウドを採用")
            val btnUsePhone = makeChoiceChip("端末を採用")
            val btnUseSkip = makeChoiceChip("スキップ").apply {
                (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
            }
            val choiceRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (10 * dp).toInt(), 0, 0)
                visibility = View.GONE
                addView(btnUseMerge)
                addView(btnUseCloud)
                addView(btnUsePhone)
                addView(btnUseSkip)
            }
            card.addView(choiceRow)

            val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                progressTintList = android.content.res.ColorStateList.valueOf(COLOR_ACCENT)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x33FFFFFF)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (4 * dp).toInt()
                ).apply {
                    topMargin = (8 * dp).toInt()
                }
            }
            card.addView(progressBar)
            return ListHolder(
                card, ivThumb, tvThumbIcon, tvStatusDot, tvTitle, tvSub, tvBadge,
                tvReasons, choiceRow, btnUseMerge, btnUseCloud, btnUsePhone, btnUseSkip, progressBar
            )
        }

        private fun createGridHolder(ctx: Context, parent: ViewGroup): GridHolder {
            val cellSize = computeGridCellHeight(parent)
            val card = FrameLayout(ctx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_SURFACE)
                }
                clipToOutline = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    cellSize
                ).apply {
                    val m = (4 * dp).toInt()
                    setMargins(m, m, m, m)
                }
            }
            val tvThumbIcon = TextView(ctx).apply {
                text = "🖼"
                textSize = 28f
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val ivThumb = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val tvBadge = TextView(ctx).apply {
                textSize = 10.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply {
                    val m = (6 * dp).toInt()
                    setMargins(m, m, m, m)
                }
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 11f
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setBackgroundColor(COLOR_SCRIM)
                setPadding((8 * dp).toInt(), (5 * dp).toInt(), (8 * dp).toInt(), (5 * dp).toInt())
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            }
            val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                progressTintList = android.content.res.ColorStateList.valueOf(COLOR_ACCENT)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x44FFFFFF)
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    (5 * dp).toInt(),
                    Gravity.BOTTOM
                )
            }
            card.addView(tvThumbIcon)
            card.addView(ivThumb)
            card.addView(tvBadge)
            card.addView(tvTitle)
            card.addView(progressBar)
            return GridHolder(card, ivThumb, tvThumbIcon, tvTitle, tvBadge, progressBar)
        }

        private fun computeGridCellHeight(parent: ViewGroup): Int {
            val width = parent.measuredWidth.takeIf { it > 0 }
                ?: parent.resources.displayMetrics.widthPixels
            val pad = (24 * dp).toInt()
            return ((width - pad) / layoutMode.spanCount.coerceAtLeast(1)).coerceAtLeast((108 * dp).toInt())
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = items[position]
            val isQueued = item.id in queuedKeys
            val activePct = itemProgress[item.id]
            val isFailed = item.id in failedKeys
            val (badgeLabel, shortBadge, badgeColor) = when {
                isFailed -> Triple("失敗", "失敗", COLOR_DANGER)
                activePct != null -> Triple("同期中 ${activePct}%", "${activePct}%", COLOR_SUCCESS)
                isQueued -> Triple("待機中", "待機", COLOR_ACCENT)
                item.kind == VisualSyncKind.MODIFIED_IMAGE && item.action == VisualSyncAction.DRIVE_TO_PHONE ->
                    Triple("↓ クラウド反映", "↓ 反映", COLOR_CLOUD)
                item.kind == VisualSyncKind.MODIFIED_IMAGE && item.action == VisualSyncAction.PHONE_TO_DRIVE ->
                    Triple("↑ 端末で上書き", "↑ 上書き", COLOR_UPLOAD)
                item.action == VisualSyncAction.MERGE -> Triple("⇄ 両方を統合", "⇄ 統合", COLOR_SUCCESS)
                item.action == VisualSyncAction.DRIVE_TO_PHONE -> Triple("↓ 端末へ取得", "↓ 取得", COLOR_CLOUD)
                item.action == VisualSyncAction.PHONE_TO_DRIVE -> Triple("↑ クラウドへ保存", "↑ 保存", COLOR_UPLOAD)
                item.action == VisualSyncAction.TRASH_DRIVE -> Triple("× クラウド削除", "× 削除", COLOR_DANGER)
                else -> Triple("スキップ", "SKIP", COLOR_SECONDARY)
            }

            when (holder) {
                is ListHolder -> {
                    val (dotLabel, dotColor) = when (item.kind) {
                        VisualSyncKind.TAGS_PROMPTS -> "● タグ・指示書差分" to COLOR_WARN
                        VisualSyncKind.CHAT_SESSIONS -> "● チャット履歴差分" to COLOR_WARN
                        VisualSyncKind.MODIFIED_IMAGE -> "● 変更あり" to COLOR_WARN
                        VisualSyncKind.METADATA_BUNDLE -> "● 画像インデックス差分" to COLOR_WARN
                        VisualSyncKind.CLOUD_ONLY_IMAGE -> "● クラウドの新規画像" to COLOR_SUCCESS
                        VisualSyncKind.CLOUD_ONLY_THREEJS -> "● クラウドの新規3D作品" to COLOR_SUCCESS
                        VisualSyncKind.PHONE_ONLY_IMAGE,
                        VisualSyncKind.PHONE_ONLY_THUMB -> "● 未アップロード" to COLOR_ACCENT
                        VisualSyncKind.PHONE_ONLY_THREEJS -> "● 未アップロードの3D作品" to COLOR_ACCENT
                    }
                    holder.tvStatusDot.text = dotLabel
                    holder.tvStatusDot.setTextColor(dotColor)
                    holder.tvTitle.ellipsize = if (
                        item.kind == VisualSyncKind.TAGS_PROMPTS ||
                        item.kind == VisualSyncKind.CHAT_SESSIONS ||
                        item.kind == VisualSyncKind.METADATA_BUNDLE ||
                        item.kind == VisualSyncKind.CLOUD_ONLY_THREEJS ||
                        item.kind == VisualSyncKind.PHONE_ONLY_THREEJS
                    ) {
                        TextUtils.TruncateAt.END
                    } else {
                        TextUtils.TruncateAt.MIDDLE
                    }
                    holder.tvTitle.text = item.title
                    holder.tvSub.text = item.subtitle
                    holder.tvBadge.text = badgeLabel
                    holder.tvBadge.setTextColor(badgeColor)
                    holder.tvBadge.background = GradientDrawable().apply {
                        cornerRadius = 12f * dp
                        setColor((badgeColor and 0x00FFFFFF) or 0x26000000)
                    }
                    if (item.changeReasons.isNotEmpty()) {
                        holder.tvReasons.visibility = View.VISIBLE
                        holder.tvReasons.text = item.changeReasons.joinToString("\n") { "• $it" }
                    } else {
                        holder.tvReasons.visibility = View.GONE
                    }

                    val isMergeable = item.kind == VisualSyncKind.TAGS_PROMPTS ||
                        item.kind == VisualSyncKind.CHAT_SESSIONS
                    val isBidirectional = item.kind == VisualSyncKind.MODIFIED_IMAGE ||
                        item.kind == VisualSyncKind.METADATA_BUNDLE ||
                        isMergeable
                    val isCloudOnlyDeletable = item.kind == VisualSyncKind.CLOUD_ONLY_IMAGE ||
                        item.kind == VisualSyncKind.CLOUD_ONLY_THREEJS
                    if ((isBidirectional || isCloudOnlyDeletable) && !isQueued) {
                        holder.choiceRow.visibility = View.VISIBLE
                        fun styleChip(tv: TextView, selected: Boolean, activeColor: Int) {
                            tv.setTextColor(if (selected) Color.WHITE else COLOR_SECONDARY)
                            tv.background = GradientDrawable().apply {
                                cornerRadius = 10f * dp
                                setColor(if (selected) activeColor else COLOR_ELEVATED)
                            }
                        }
                        holder.btnUseMerge.visibility = if (isMergeable) View.VISIBLE else View.GONE
                        if (isMergeable) {
                            holder.btnUseMerge.text = "両方統合"
                            styleChip(holder.btnUseMerge, item.action == VisualSyncAction.MERGE, COLOR_SUCCESS)
                            holder.btnUseMerge.setOnClickListener {
                                item.action = VisualSyncAction.MERGE
                                notifyItemChanged(position)
                                onChanged()
                            }
                        }
                        if (isBidirectional) {
                            holder.btnUseCloud.text = if (isMergeable) "クラウド" else "クラウドを採用"
                            holder.btnUsePhone.text = if (isMergeable) "端末" else "端末を採用"
                            holder.btnUseSkip.text = "スキップ"
                            styleChip(holder.btnUseCloud, item.action == VisualSyncAction.DRIVE_TO_PHONE, if (isMergeable) COLOR_CLOUD else COLOR_SUCCESS)
                            styleChip(holder.btnUsePhone, item.action == VisualSyncAction.PHONE_TO_DRIVE, COLOR_ACCENT)
                            styleChip(holder.btnUseSkip, item.action == VisualSyncAction.SKIP, COLOR_HAIRLINE)
                            holder.btnUseCloud.setOnClickListener {
                                item.action = VisualSyncAction.DRIVE_TO_PHONE
                                notifyItemChanged(position)
                                onChanged()
                            }
                            holder.btnUsePhone.setOnClickListener {
                                item.action = VisualSyncAction.PHONE_TO_DRIVE
                                notifyItemChanged(position)
                                onChanged()
                            }
                        } else {
                            holder.btnUseCloud.text = "↓ 端末へ取得"
                            holder.btnUsePhone.text = "× クラウド削除"
                            holder.btnUseSkip.text = "スキップ"
                            styleChip(holder.btnUseCloud, item.action == VisualSyncAction.DRIVE_TO_PHONE, COLOR_SUCCESS)
                            styleChip(holder.btnUsePhone, item.action == VisualSyncAction.TRASH_DRIVE, COLOR_DANGER)
                            styleChip(holder.btnUseSkip, item.action == VisualSyncAction.SKIP, COLOR_HAIRLINE)
                            holder.btnUseCloud.setOnClickListener {
                                item.action = VisualSyncAction.DRIVE_TO_PHONE
                                notifyItemChanged(position)
                                onChanged()
                            }
                            holder.btnUsePhone.setOnClickListener {
                                item.action = VisualSyncAction.TRASH_DRIVE
                                notifyItemChanged(position)
                                onChanged()
                            }
                        }
                        holder.btnUseSkip.setOnClickListener {
                            item.action = VisualSyncAction.SKIP
                            notifyItemChanged(position)
                            onChanged()
                        }
                    } else {
                        holder.choiceRow.visibility = View.GONE
                    }

                    if (activePct != null) {
                        holder.progressBar.visibility = View.VISIBLE
                        holder.progressBar.isIndeterminate = activePct <= 0
                        holder.progressBar.progress = activePct
                    } else {
                        holder.progressBar.visibility = View.GONE
                    }
                    bindThumbnail(holder.ivThumb, holder.tvThumbIcon, item)
                    holder.ivThumb.setOnClickListener {
                        onThumbClick(item, position)
                    }
                    holder.card.alpha = if (item.action == VisualSyncAction.SKIP) 0.55f else 1f
                    holder.card.setOnClickListener {
                        if (isQueued) {
                            return@setOnClickListener
                        }
                        item.cycleAction()
                        notifyItemChanged(position)
                        onChanged()
                    }
                }
                is GridHolder -> {
                    val lp = holder.card.layoutParams
                    val targetHeight = computeGridCellHeight(holder.card.parent as? ViewGroup ?: holder.card)
                    if (lp.height != targetHeight) {
                        lp.height = targetHeight
                        holder.card.layoutParams = lp
                    }
                    holder.tvTitle.text = item.title
                    holder.tvBadge.text = shortBadge
                    holder.tvBadge.setTextColor(Color.WHITE)
                    holder.tvBadge.background = GradientDrawable().apply {
                        cornerRadius = 10f * dp
                        setColor(if (item.action == VisualSyncAction.SKIP && activePct == null && !isFailed) 0xCC3A3A3C.toInt() else (badgeColor and 0x00FFFFFF) or 0xE6000000.toInt())
                    }
                    if (activePct != null) {
                        holder.progressBar.visibility = View.VISIBLE
                        holder.progressBar.isIndeterminate = activePct <= 0
                        holder.progressBar.progress = activePct
                    } else {
                        holder.progressBar.visibility = View.GONE
                    }
                    bindThumbnail(holder.ivThumb, holder.tvThumbIcon, item)
                    holder.ivThumb.setOnClickListener {
                        onThumbClick(item, position)
                    }
                    val toggleGridAction = View.OnClickListener {
                        if (isQueued) {
                            return@OnClickListener
                        }
                        item.cycleAction()
                        notifyItemChanged(position)
                        onChanged()
                    }
                    holder.tvBadge.setOnClickListener(toggleGridAction)
                    holder.tvTitle.setOnClickListener(toggleGridAction)
                    holder.card.setOnClickListener(toggleGridAction)
                    holder.card.alpha = if (item.action == VisualSyncAction.SKIP) 0.45f else 1f
                }
            }
        }

        private fun createStylishVectorIcon(kind: VisualSyncKind): Drawable = object : Drawable() {
            private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1f * dp
            }
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            private val rect = RectF()

            override fun draw(canvas: Canvas) {
                val w = bounds.width().toFloat()
                val h = bounds.height().toFloat()
                if (w <= 0f || h <= 0f) return
                val r = 12f * dp
                rect.set(0f, 0f, w, h)

                val (bgStart, bgEnd, borderColor, accentColor) = when (kind) {
                    VisualSyncKind.TAGS_PROMPTS -> intArrayOf(
                        0xFF281B36.toInt(), 0xFF161520.toInt(), 0x55BF5AF2, 0xFFDA8FFF.toInt()
                    )
                    VisualSyncKind.CHAT_SESSIONS -> intArrayOf(
                        0xFF152E24.toInt(), 0xFF121819.toInt(), 0x5530D158, 0xFF30D158.toInt()
                    )
                    VisualSyncKind.METADATA_BUNDLE -> intArrayOf(
                        0xFF2D2218.toInt(), 0xFF17161C.toInt(), 0x55FF9F0A, 0xFFFFB340.toInt()
                    )
                    VisualSyncKind.CLOUD_ONLY_THREEJS,
                    VisualSyncKind.PHONE_ONLY_THREEJS -> intArrayOf(
                        0xFF142632.toInt(), 0xFF12161E.toInt(), 0x5564D2FF, 0xFF64D2FF.toInt()
                    )
                    else -> intArrayOf(
                        0xFF24242A.toInt(), 0xFF17171C.toInt(), 0x33FFFFFF, 0xFF8E8E93.toInt()
                    )
                }

                bgPaint.shader = LinearGradient(0f, 0f, w, h, bgStart, bgEnd, Shader.TileMode.CLAMP)
                canvas.drawRoundRect(rect, r, r, bgPaint)
                borderPaint.color = borderColor
                rect.inset(0.5f * dp, 0.5f * dp)
                canvas.drawRoundRect(rect, r, r, borderPaint)

                // 24x24 SVG座標系をアイコン中央へスケーリング
                val iconSize = minOf(w, h) * 0.54f
                val scale = iconSize / 24f
                val dx = (w - iconSize) * 0.5f
                val dy = (h - iconSize) * 0.5f

                canvas.save()
                canvas.translate(dx, dy)
                canvas.scale(scale, scale)
                strokePaint.color = accentColor
                strokePaint.strokeWidth = 1.85f

                when (kind) {
                    VisualSyncKind.TAGS_PROMPTS -> {
                        val tagPath = Path().apply {
                            moveTo(12f, 3f)
                            lineTo(20f, 3f)
                            lineTo(20f, 11f)
                            lineTo(11f, 20f)
                            lineTo(3f, 12f)
                            close()
                        }
                        fillPaint.color = (accentColor and 0x00FFFFFF) or 0x33000000
                        canvas.drawPath(tagPath, fillPaint)
                        canvas.drawPath(tagPath, strokePaint)
                        canvas.drawCircle(16.2f, 6.8f, 1.4f, strokePaint)
                    }
                    VisualSyncKind.CHAT_SESSIONS -> {
                        val bubble = Path().apply {
                            moveTo(4f, 5.5f)
                            lineTo(20f, 5.5f)
                            lineTo(20f, 16.5f)
                            lineTo(9.5f, 16.5f)
                            lineTo(5f, 20.5f)
                            lineTo(5f, 16.5f)
                            lineTo(4f, 16.5f)
                            close()
                        }
                        fillPaint.color = (accentColor and 0x00FFFFFF) or 0x33000000
                        canvas.drawPath(bubble, fillPaint)
                        canvas.drawPath(bubble, strokePaint)
                        canvas.drawLine(8f, 9.5f, 16f, 9.5f, strokePaint)
                        canvas.drawLine(8f, 13f, 13.5f, 13f, strokePaint)
                    }
                    VisualSyncKind.METADATA_BUNDLE -> {
                        // Lucide "layers" スタイルの3層メタデータベクターアイコン
                        val topDiamond = Path().apply {
                            moveTo(12f, 2.5f)
                            lineTo(21.5f, 7.25f)
                            lineTo(12f, 12f)
                            lineTo(2.5f, 7.25f)
                            close()
                        }
                        fillPaint.color = (accentColor and 0x00FFFFFF) or 0x33000000
                        canvas.drawPath(topDiamond, fillPaint)
                        canvas.drawPath(topDiamond, strokePaint)

                        val midLayer = Path().apply {
                            moveTo(2.5f, 12.25f)
                            lineTo(12f, 17f)
                            lineTo(21.5f, 12.25f)
                        }
                        canvas.drawPath(midLayer, strokePaint)

                        val botLayer = Path().apply {
                            moveTo(2.5f, 16.75f)
                            lineTo(12f, 21.5f)
                            lineTo(21.5f, 16.75f)
                        }
                        strokePaint.alpha = 185
                        canvas.drawPath(botLayer, strokePaint)
                        strokePaint.alpha = 255
                    }
                    VisualSyncKind.CLOUD_ONLY_THREEJS,
                    VisualSyncKind.PHONE_ONLY_THREEJS -> {
                        // 等角投影3Dキューブのワイヤーフレームベクターアイコン
                        val hex = Path().apply {
                            moveTo(12f, 2.5f)
                            lineTo(20.5f, 7.3f)
                            lineTo(20.5f, 16.7f)
                            lineTo(12f, 21.5f)
                            lineTo(3.5f, 16.7f)
                            lineTo(3.5f, 7.3f)
                            close()
                        }
                        fillPaint.color = (accentColor and 0x00FFFFFF) or 0x26000000
                        canvas.drawPath(hex, fillPaint)
                        canvas.drawPath(hex, strokePaint)

                        val inner = Path().apply {
                            moveTo(3.5f, 7.3f)
                            lineTo(12f, 12f)
                            lineTo(20.5f, 7.3f)
                            moveTo(12f, 12f)
                            lineTo(12f, 21.5f)
                        }
                        canvas.drawPath(inner, strokePaint)
                    }
                    else -> {
                        // ミニマルなフレーム付きギャラリーベクターアイコン
                        val frame = RectF(3f, 4f, 21f, 20f)
                        canvas.drawRoundRect(frame, 2.5f, 2.5f, strokePaint)
                        fillPaint.color = accentColor
                        canvas.drawCircle(8.5f, 9f, 1.5f, fillPaint)
                        val mtn = Path().apply {
                            moveTo(4f, 18.5f)
                            lineTo(10f, 12.5f)
                            lineTo(14f, 16.5f)
                            lineTo(16.5f, 14f)
                            lineTo(20f, 17.5f)
                        }
                        canvas.drawPath(mtn, strokePaint)
                    }
                }
                canvas.restore()
            }

            override fun setAlpha(alpha: Int) {
                bgPaint.alpha = alpha
                strokePaint.alpha = alpha
                fillPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: ColorFilter?) {
                bgPaint.colorFilter = colorFilter
                strokePaint.colorFilter = colorFilter
                fillPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }

        private fun bindThumbnail(iv: ImageView, icon: TextView, item: VisualSyncItem) {
            icon.visibility = View.GONE
            if (
                item.kind == VisualSyncKind.METADATA_BUNDLE ||
                item.kind == VisualSyncKind.TAGS_PROMPTS ||
                item.kind == VisualSyncKind.CHAT_SESSIONS
            ) {
                Glide.with(iv).clear(iv)
                iv.scaleType = ImageView.ScaleType.FIT_XY
                iv.setImageDrawable(createStylishVectorIcon(item.kind))
                return
            }
            if (item.kind == VisualSyncKind.CLOUD_ONLY_THREEJS || item.kind == VisualSyncKind.PHONE_ONLY_THREEJS) {
                val localWorkId = item.localUri.orEmpty()
                val thumbFile = if (item.kind == VisualSyncKind.PHONE_ONLY_THREEJS && localWorkId.isNotBlank()) {
                    ThreeJsWorkStore.thumbnailFile(iv.context, localWorkId).takeIf { it.isFile && it.length() > 0L }
                } else {
                    null
                }
                if (thumbFile != null) {
                    iv.scaleType = ImageView.ScaleType.CENTER_CROP
                    Glide.with(iv)
                        .load(thumbFile)
                        .centerCrop()
                        .into(iv)
                } else {
                    Glide.with(iv).clear(iv)
                    iv.scaleType = ImageView.ScaleType.FIT_XY
                    iv.setImageDrawable(createStylishVectorIcon(item.kind))
                }
                return
            }
            if (!item.localUri.isNullOrBlank()) {
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                Glide.with(iv)
                    .load(Uri.parse(item.localUri))
                    .centerCrop()
                    .into(iv)
                return
            }
            val token = accessToken
            val effectiveUrl = item.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: item.driveFileId?.takeIf { it.isNotBlank() && !token.isNullOrBlank() }?.let { fid ->
                    "https://www.googleapis.com/drive/v3/files/$fid?alt=media"
                }
            if (!effectiveUrl.isNullOrBlank()) {
                iv.scaleType = ImageView.ScaleType.CENTER_CROP
                val model: Any = if (!token.isNullOrBlank()) {
                    GlideUrl(
                        effectiveUrl,
                        LazyHeaders.Builder().addHeader("Authorization", "Bearer $token").build()
                    )
                } else {
                    effectiveUrl
                }
                Glide.with(iv)
                    .load(model)
                    .placeholder(createStylishVectorIcon(item.kind))
                    .override(480)
                    .centerCrop()
                    .into(iv)
                return
            }
            Glide.with(iv).clear(iv)
            iv.scaleType = ImageView.ScaleType.FIT_XY
            iv.setImageDrawable(createStylishVectorIcon(item.kind))
        }
    }
}
