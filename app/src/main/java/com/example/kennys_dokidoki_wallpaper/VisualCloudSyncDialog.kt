package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    private const val COLOR_DOCK = 0xFF111113.toInt()
    private const val COLOR_ACCENT = 0xFFD0BCFF.toInt()
    private const val COLOR_ACCENT_SOFT = 0x26D0BCFF
    private const val COLOR_SECONDARY = 0xFF98989D.toInt()
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_CLOUD = 0xFF64D2FF.toInt()
    private const val COLOR_UPLOAD = 0xFFFF9F0A.toInt()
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
        var currentLayout = SyncViewLayout.GRID_2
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

        val tvStats = TextView(context).apply {
            textSize = 12f
            setTextColor(COLOR_ACCENT)
            setPadding(0, (8 * dp).toInt(), 0, 0)
            visibility = View.GONE
        }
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
        var onActionUpdated: () -> Unit = {}
        val adapter = SyncItemAdapter(displayedItems, dp, currentLayout) { onActionUpdated() }
        val gridLm = GridLayoutManager(context, currentLayout.spanCount).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int {
                    val item = displayedItems.getOrNull(position)
                    if (item?.kind == VisualSyncKind.METADATA_BUNDLE) {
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
            val downCount = addable.count { it.action == VisualSyncAction.DRIVE_TO_PHONE }
            val upCount = addable.count { it.action == VisualSyncAction.PHONE_TO_DRIVE }
            val activeTotal = downCount + upCount

            if (running) {
                executeBox.visibility = if (activeTotal > 0) View.VISIBLE else View.GONE
                tvDockHint.text = "同期中に追加可能: 取得 ${downCount}件 / 保存 ${upCount}件"
                btnExecute.isEnabled = activeTotal > 0
                btnExecute.alpha = 1f
                btnExecute.text = "＋ キューへ追加 (${activeTotal}件)"
            } else {
                executeBox.visibility = View.VISIBLE
                tvDockHint.text = "端末へ取得: ${downCount}件  /  クラウドへ保存: ${upCount}件"
                btnExecute.isEnabled = activeTotal > 0
                btnExecute.alpha = if (activeTotal > 0) 1f else 0.4f
                btnExecute.text = if (activeTotal > 0) "${activeTotal}件の同期を実行" else "実行対象なし"
            }
        }
        onActionUpdated = { updateDock() }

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
                    adapter.notifyDataSetChanged()
                    updateDock()
                }
            }
            presetRow.addView(pill)
        }
        addPresetPill("双方向同期", VisualSyncPreset.BIDIRECTIONAL)
        addPresetPill("クラウド優先", VisualSyncPreset.PREFER_CLOUD)
        addPresetPill("端末優先", VisualSyncPreset.PREFER_DEVICE)
        addPresetPill("すべてスキップ", VisualSyncPreset.CLEAR_ALL)

        fun bindScanResult(scan: VisualDiffScanResult) {
            scanLoadingBox.visibility = View.GONE
            bottomSpeedBar.hideBar()
            executeBox.visibility = View.VISIBLE
            adapter.queuedKeys = emptySet()
            adapter.itemProgress = emptyMap()
            adapter.failedKeys = emptySet()
            if (!scan.errorMessage.isNullOrBlank()) {
                recycler.visibility = View.GONE
                presetScroll.visibility = View.GONE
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

            tvStats.visibility = View.VISIBLE
            tvStats.text = "端末画像 ${scan.localImageCount} / クラウド画像 ${scan.cloudImageCount} / タグ ${scan.localTagCount}↔${scan.cloudTagCount} / チャット ${scan.localChatCount}↔${scan.cloudChatCount}"
            adapter.accessToken = scan.accessToken
            syncItems.clear()
            syncItems.addAll(scan.items)
            displayedItems.clear()
            displayedItems.addAll(syncItems)
            adapter.notifyDataSetChanged()

            if (displayedItems.isEmpty()) {
                recycler.visibility = View.GONE
                presetScroll.visibility = View.GONE
                tvEmpty.visibility = View.VISIBLE
                tvEmpty.setTextColor(COLOR_SUCCESS)
                tvEmpty.text = "✓ クラウドと端末は最新で一致しています"
                tvSubtitle.text = "差分は見つかりませんでした"
            } else {
                tvEmpty.visibility = View.GONE
                presetScroll.visibility = View.VISIBLE
                recycler.visibility = View.VISIBLE
                tvSubtitle.text = "${displayedItems.size}件の差分が見つかりました（タップして方向を切替）"
            }
            updateDock()
        }

        fun renderActiveSyncUi(st: SyncProgressSnapshot) {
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

        fun runScan() {
            scanLoadingBox.visibility = View.VISIBLE
            recycler.visibility = View.GONE
            tvEmpty.visibility = View.GONE
            presetScroll.visibility = View.GONE
            bottomSpeedBar.hideBar()
            executeBox.visibility = View.VISIBLE
            tvScanLoadingMsg.text = "Google Drive と照合中..."
            btnExecute.isEnabled = false
            btnExecute.alpha = 0.4f

            scope.launch {
                val scan = VisualCloudDiffSync.scanDiffs(context) { msg ->
                    scope.launch { tvScanLoadingMsg.text = msg }
                }
                bindScanResult(scan)
            }
        }

        btnRescan.setOnClickListener { runScan() }
        btnConfig.setOnClickListener {
            AppCloudSyncSettingsDialog.show(context) {
                runScan()
            }
        }
        btnExecute.setOnClickListener {
            val queued = VisualCloudDiffSync.queuedKeys()
            val toQueue = syncItems.filter { it.action != VisualSyncAction.SKIP && it.id !in queued }
            if (toQueue.isEmpty()) {
                return@setOnClickListener
            }
            val wasRunning = VisualCloudDiffSync.isSyncRunning()
            val added = VisualCloudDiffSync.startBackgroundSync(context, toQueue)
            if (added && wasRunning) {
                Toast.makeText(context, "${toQueue.size}件を同期キューへ追加しました", Toast.LENGTH_SHORT).show()
                renderActiveSyncUi(VisualCloudDiffSync.sessionState.value)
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
                        tvEmpty.text = "✓ 同期が完了しました"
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
            runScan()
        }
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

    private class SyncItemAdapter(
        private val items: List<VisualSyncItem>,
        private val dp: Float,
        var layoutMode: SyncViewLayout,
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
            val tvTitle: TextView,
            val tvSub: TextView,
            val tvBadge: TextView,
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
            if (layoutMode == SyncViewLayout.LIST || item.kind == VisualSyncKind.METADATA_BUNDLE) {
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
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((10 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_SURFACE)
                }
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = (4 * dp).toInt()
                    setMargins(m, 0, m, (8 * dp).toInt())
                }
            }

            val thumbSize = (54 * dp).toInt()
            val thumbBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(thumbSize, thumbSize).apply {
                    marginEnd = (12 * dp).toInt()
                }
                background = GradientDrawable().apply {
                    cornerRadius = 10f * dp
                    setColor(COLOR_ELEVATED)
                }
                clipToOutline = true
            }
            val tvThumbIcon = TextView(ctx).apply {
                text = "🖼"
                textSize = 20f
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
            thumbBox.addView(tvThumbIcon)
            thumbBox.addView(ivThumb)

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * dp).toInt()
                }
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 13.5f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val tvSub = TextView(ctx).apply {
                textSize = 11.5f
                setTextColor(COLOR_SECONDARY)
                maxLines = 2
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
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
                    topMargin = (5 * dp).toInt()
                }
            }
            textCol.addView(tvTitle)
            textCol.addView(tvSub)
            textCol.addView(progressBar)

            val tvBadge = TextView(ctx).apply {
                textSize = 11.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            }
            card.addView(thumbBox)
            card.addView(textCol)
            card.addView(tvBadge)
            return ListHolder(card, ivThumb, tvThumbIcon, tvTitle, tvSub, tvBadge, progressBar)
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
                item.action == VisualSyncAction.DRIVE_TO_PHONE -> Triple("↓ 端末へ取得", "↓ 取得", COLOR_CLOUD)
                item.action == VisualSyncAction.PHONE_TO_DRIVE -> Triple("↑ クラウドへ保存", "↑ 保存", COLOR_UPLOAD)
                else -> Triple("スキップ", "SKIP", COLOR_SECONDARY)
            }

            when (holder) {
                is ListHolder -> {
                    holder.tvTitle.text = item.title
                    holder.tvSub.text = item.subtitle
                    holder.tvBadge.text = badgeLabel
                    holder.tvBadge.setTextColor(badgeColor)
                    holder.tvBadge.background = GradientDrawable().apply {
                        cornerRadius = 12f * dp
                        setColor((badgeColor and 0x00FFFFFF) or 0x26000000)
                    }
                    if (activePct != null) {
                        holder.progressBar.visibility = View.VISIBLE
                        holder.progressBar.isIndeterminate = activePct <= 0
                        holder.progressBar.progress = activePct
                    } else {
                        holder.progressBar.visibility = View.GONE
                    }
                    bindThumbnail(holder.ivThumb, holder.tvThumbIcon, item)
                    holder.card.alpha = if (item.action == VisualSyncAction.SKIP) 0.5f else 1f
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
                    holder.card.alpha = if (item.action == VisualSyncAction.SKIP) 0.45f else 1f
                    holder.card.setOnClickListener {
                        if (isQueued) {
                            return@setOnClickListener
                        }
                        item.cycleAction()
                        notifyItemChanged(position)
                        onChanged()
                    }
                }
            }
        }

        private fun bindThumbnail(iv: ImageView, icon: TextView, item: VisualSyncItem) {
            if (item.kind == VisualSyncKind.METADATA_BUNDLE) {
                Glide.with(iv).clear(iv)
                iv.setImageDrawable(null)
                icon.text = "🗂"
                icon.visibility = View.VISIBLE
                return
            }
            icon.text = "🖼"
            if (!item.localUri.isNullOrBlank()) {
                icon.visibility = View.GONE
                Glide.with(iv)
                    .load(Uri.parse(item.localUri))
                    .centerCrop()
                    .into(iv)
                return
            }
            val thumbUrl = item.thumbnailUrl
            if (!thumbUrl.isNullOrBlank()) {
                icon.visibility = View.GONE
                val token = accessToken
                val model: Any = if (!token.isNullOrBlank()) {
                    GlideUrl(
                        thumbUrl,
                        LazyHeaders.Builder().addHeader("Authorization", "Bearer $token").build()
                    )
                } else {
                    thumbUrl
                }
                Glide.with(iv)
                    .load(model)
                    .centerCrop()
                    .into(iv)
                return
            }
            Glide.with(iv).clear(iv)
            iv.setImageDrawable(null)
            icon.visibility = View.VISIBLE
        }
    }
}
