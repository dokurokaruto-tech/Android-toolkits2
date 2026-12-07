package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 音楽ソフトのクラウド同期画面 (MusicDriveDiffDialog) の構造を踏襲した
 * ビジュアル（全画像・タグ・AIキャラチャット記録）用クラウド同期ダイアログ。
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
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        val btnStorage = createNavPill(context, dp, "保存先")
        val btnConfig = createNavPill(context, dp, "Drive設定")
        val btnRescan = createNavPill(context, dp, "再確認")

        navBar.addView(btnBack)
        navBar.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        navBar.addView(btnStorage)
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
            textSize = 28f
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

        // ローディング表示
        val loadingBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        loadingBox.addView(ProgressBar(context))
        val tvLoadingMsg = TextView(context).apply {
            text = "クラウドのバックアップを検査中..."
            textSize = 13.5f
            setTextColor(COLOR_SECONDARY)
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), 0)
            gravity = Gravity.CENTER
        }
        loadingBox.addView(tvLoadingMsg)
        root.addView(loadingBox)

        // 差分リスト
        val syncItems = ArrayList<VisualSyncItem>()
        var onActionUpdated: () -> Unit = {}
        val adapter = SyncItemAdapter(syncItems, dp) { onActionUpdated() }
        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            visibility = View.GONE
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), (12 * dp).toInt())
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(recycler)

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

        // 下部実行ドック
        val dock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_DOCK)
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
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
        dock.addView(tvDockHint)
        dock.addView(btnExecute)
        root.addView(dock)

        fun updateDock() {
            val downCount = syncItems.count { it.action == VisualSyncAction.DRIVE_TO_PHONE }
            val upCount = syncItems.count { it.action == VisualSyncAction.PHONE_TO_DRIVE }
            val activeTotal = downCount + upCount
            tvDockHint.text = "端末へ取得: ${downCount}件  /  クラウドへ保存: ${upCount}件"
            btnExecute.isEnabled = activeTotal > 0
            btnExecute.alpha = if (activeTotal > 0) 1f else 0.4f
            btnExecute.text = if (activeTotal > 0) "${activeTotal}件の同期を実行" else "実行対象なし"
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
            loadingBox.visibility = View.GONE
            if (!scan.errorMessage.isNullOrBlank()) {
                recycler.visibility = View.GONE
                presetScroll.visibility = View.GONE
                tvStats.visibility = View.GONE
                tvEmpty.visibility = View.VISIBLE
                tvEmpty.setTextColor(COLOR_DANGER)
                tvEmpty.text = scan.errorMessage
                tvSubtitle.text = "接続設定を確認してください"
                syncItems.clear()
                updateDock()
                return
            }

            tvStats.visibility = View.VISIBLE
            tvStats.text = "端末画像 ${scan.localImageCount} / クラウド画像 ${scan.cloudImageCount} / タグ ${scan.localTagCount}↔${scan.cloudTagCount} / チャット ${scan.localChatCount}↔${scan.cloudChatCount}"
            syncItems.clear()
            syncItems.addAll(scan.items)
            adapter.notifyDataSetChanged()

            if (syncItems.isEmpty()) {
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
                tvSubtitle.text = "${syncItems.size}件の差分が見つかりました（各カードをタップして方向を切替）"
            }
            updateDock()
        }

        fun runScan() {
            loadingBox.visibility = View.VISIBLE
            recycler.visibility = View.GONE
            tvEmpty.visibility = View.GONE
            presetScroll.visibility = View.GONE
            tvLoadingMsg.text = "Google Drive と照合中..."
            btnExecute.isEnabled = false
            btnExecute.alpha = 0.4f

            scope.launch {
                val scan = VisualCloudDiffSync.scanDiffs(context) { msg ->
                    scope.launch { tvLoadingMsg.text = msg }
                }
                bindScanResult(scan)
            }
        }

        btnRescan.setOnClickListener { runScan() }
        btnStorage.setOnClickListener {
            PersistentStorageResolver.showSettingsDialog(context)
        }
        btnConfig.setOnClickListener {
            MusicTrackEditDialog.showDriveConfigDialog(context) {
                runScan()
            }
        }
        btnExecute.setOnClickListener {
            val active = syncItems.filter { it.action != VisualSyncAction.SKIP }
            if (active.isEmpty()) {
                return@setOnClickListener
            }
            loadingBox.visibility = View.VISIBLE
            recycler.visibility = View.GONE
            presetScroll.visibility = View.GONE
            tvEmpty.visibility = View.GONE
            btnExecute.isEnabled = false
            btnExecute.alpha = 0.4f
            btnRescan.isEnabled = false

            scope.launch {
                val res = VisualCloudDiffSync.executePlan(context, syncItems) { msg ->
                    scope.launch { tvLoadingMsg.text = msg }
                }
                btnRescan.isEnabled = true
                val summaryMsg = buildString {
                    append("同期完了: ")
                    append("取得 ${res.downloadedImages}枚 / ")
                    append("保存 ${res.uploadedImages}枚")
                    if (res.metadataRestored) {
                        append(" / メタデータ復元")
                    }
                    if (res.metadataUploaded) {
                        append(" / メタデータ保存")
                    }
                    if (res.failed > 0) {
                        append(" (失敗 ${res.failed}件)")
                    }
                }
                Toast.makeText(context, summaryMsg, Toast.LENGTH_LONG).show()
                onSyncCompleted()
                dialog.dismiss()
            }
        }

        dialog.setContentView(root)
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()

        if (preloadedScan != null) {
            bindScanResult(preloadedScan)
        } else {
            runScan()
        }
    }

    private fun createNavPill(context: Context, dp: Float, label: String): TextView {
        return TextView(context).apply {
            text = label
            textSize = 13f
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
        private val onChanged: () -> Unit
    ) : RecyclerView.Adapter<SyncItemAdapter.Holder>() {

        class Holder(
            val card: LinearLayout,
            val tvTitle: TextView,
            val tvSub: TextView,
            val tvBadge: TextView
        ) : RecyclerView.ViewHolder(card)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_SURFACE)
                }
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * dp).toInt()
                }
            }
            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * dp).toInt()
                }
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 14f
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
            textCol.addView(tvTitle)
            textCol.addView(tvSub)

            val tvBadge = TextView(ctx).apply {
                textSize = 11.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            }
            card.addView(textCol)
            card.addView(tvBadge)
            return Holder(card, tvTitle, tvSub, tvBadge)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.title
            holder.tvSub.text = item.subtitle

            val (badgeLabel, badgeColor) = when (item.action) {
                VisualSyncAction.DRIVE_TO_PHONE -> "↓ 端末へ取得" to COLOR_CLOUD
                VisualSyncAction.PHONE_TO_DRIVE -> "↑ クラウドへ保存" to COLOR_UPLOAD
                VisualSyncAction.SKIP -> "スキップ" to COLOR_SECONDARY
            }
            holder.tvBadge.text = badgeLabel
            holder.tvBadge.setTextColor(badgeColor)
            holder.tvBadge.background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor((badgeColor and 0x00FFFFFF) or 0x26000000)
            }
            holder.card.alpha = if (item.action == VisualSyncAction.SKIP) 0.55f else 1f
            holder.card.setOnClickListener {
                item.cycleAction()
                notifyItemChanged(position)
                onChanged()
            }
        }
    }
}
