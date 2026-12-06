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
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Apple Music のデザイン言語（黒ベース + #1C1C1E サーフェス + #FA2D48 アクセント）で統一した
 * フルスクリーン独立型の「クラウド同期」画面。
 */
internal object MusicDriveDiffDialog {

    private const val COLOR_BG = 0xFF000000.toInt()
    private const val COLOR_SURFACE = 0xFF1C1C1E.toInt()
    private const val COLOR_ELEVATED = 0xFF2C2C2E.toInt()
    private const val COLOR_SECONDARY = 0xFF98989D.toInt()
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_WARN = 0xFFFF9F0A.toInt()
    private const val COLOR_DANGER = 0xFFFF453A.toInt()
    private const val COLOR_HAIRLINE = 0x1FFFFFFF

    fun show(
        context: Context,
        onOpenFolderBrowser: (() -> Unit)? = null
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_SURFACE
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Apple Music 風ナビゲーションバー（戻る + フォルダ）
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (6 * dp).toInt())
        }
        val btnBack = TextView(context).apply {
            text = "‹ ライブラリ"
            textSize = 16.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        navBar.addView(btnBack)
        navBar.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        val btnTagSync = TextView(context).apply {
            text = "タグ・Favorite同期"
            textSize = 14.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
        }
        navBar.addView(btnTagSync)
        if (onOpenFolderBrowser != null) {
            val btnFolders = TextView(context).apply {
                text = "フォルダ選択"
                textSize = 15.5f
                setTextColor(accent)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                setPadding((10 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
                setOnClickListener {
                    dialog.dismiss()
                    onOpenFolderBrowser()
                }
            }
            navBar.addView(btnFolders)
        }
        root.addView(navBar)

        btnTagSync.setOnClickListener {
            btnTagSync.isEnabled = false
            Toast.makeText(context, "Drive のタグ・Favorite List を照合中...", Toast.LENGTH_SHORT).show()
            scope.launch {
                val (diff, err) = MusicTagCloudSync.fetchTagDiff(context)
                btnTagSync.isEnabled = true
                if (err != null) {
                    Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (diff == null || !diff.hasChanges) {
                    Toast.makeText(context, "タグ・Favorite List は最新状態です", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                MaterialAlertDialogBuilder(context)
                    .setTitle("タグ・Favorite List の変更を反映")
                    .setMessage(diff.buildSummaryText())
                    .setNegativeButton("キャンセル", null)
                    .setPositiveButton("スマホへ反映 (Go)") { _, _ ->
                        scope.launch {
                            val count = MusicTagCloudSync.applyTagDiff(context, diff)
                            Toast.makeText(
                                context,
                                "タグ・Favorite List を反映しました ($count 件更新)",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    .show()
            }
        }

        // Apple Music 大見出しタイトル + サブタイトル
        val titleBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (2 * dp).toInt(), (20 * dp).toInt(), (12 * dp).toInt())
        }
        titleBlock.addView(TextView(context).apply {
            text = "クラウド同期"
            textSize = 29f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        val tvStatus = TextView(context).apply {
            text = "Google Drive とライブラリを照合しています..."
            textSize = 13.5f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (4 * dp).toInt(), 0, 0)
        }
        titleBlock.addView(tvStatus)
        root.addView(titleBlock)

        // 一括プリセットバー
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setPadding((18 * dp).toInt(), 0, (18 * dp).toInt(), (12 * dp).toInt())
            clipToPadding = false
        }
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetScroll.addView(presetRow)
        root.addView(presetScroll)

        // 中央領域（ロード表示 / リスト）
        val centerBox = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val progressBar = ProgressBar(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        val recycler = RecyclerView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            layoutManager = LinearLayoutManager(context)
            visibility = View.GONE
            setPadding((16 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt())
            clipToPadding = false
        }
        centerBox.addView(progressBar)
        centerBox.addView(recycler)
        root.addView(centerBox)

        // 下部フローティングアクションバー
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_SURFACE)
            visibility = View.GONE
        }
        footer.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (0.8f * dp).toInt().coerceAtLeast(1)
            )
            setBackgroundColor(COLOR_HAIRLINE)
        })
        val footerInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (14 * dp).toInt())
        }
        val btnExecute = TextView(context).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((16 * dp).toInt(), (13 * dp).toInt(), (16 * dp).toInt(), (13 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(accent)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        footerInner.addView(btnExecute)
        footer.addView(footerInner)
        root.addView(footer)

        // システムバー余白を安全に適用
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            navBar.setPadding(
                (14 * dp).toInt(),
                bars.top + (8 * dp).toInt(),
                (16 * dp).toInt(),
                (6 * dp).toInt()
            )
            footerInner.setPadding(
                (18 * dp).toInt(),
                (12 * dp).toInt(),
                (18 * dp).toInt(),
                bars.bottom + (12 * dp).toInt()
            )
            insets
        }

        var currentScan: DiffScanResult? = null
        var currentItems: List<UnifiedSyncItem> = emptyList()
        var activePreset: SyncPreset? = null
        var busy = false

        val presetButtons = LinkedHashMap<SyncPreset, TextView>()

        fun renderPresetStyles() {
            for ((preset, tv) in presetButtons) {
                val selected = preset == activePreset
                tv.setTextColor(if (selected) Color.WHITE else COLOR_SECONDARY)
                tv.background = GradientDrawable().apply {
                    cornerRadius = 18 * dp
                    setColor(if (selected) accent else COLOR_SURFACE)
                    if (!selected) {
                        setStroke((1 * dp).toInt(), COLOR_HAIRLINE)
                    }
                }
            }
        }

        fun updateExecuteButton() {
            val cloudToPhone = currentItems.count { it.action == SyncAction.DRIVE_TO_PHONE }
            val phoneToCloud = currentItems.count { it.action == SyncAction.PHONE_TO_DRIVE }
            val cloudDelete = currentItems.count { it.action == SyncAction.TRASH_DRIVE }
            val total = cloudToPhone + phoneToCloud + cloudDelete
            val enabled = !busy && total > 0

            btnExecute.text = when {
                busy -> "同期を実行しています..."
                total == 0 -> "同期する曲を選択してください"
                else -> "同期を開始（${total} 曲）"
            }
            btnExecute.isEnabled = enabled
            btnExecute.alpha = if (enabled) 1f else 0.4f
        }

        val adapter = UnifiedSyncAdapter(accentColor = accent) {
            activePreset = null
            renderPresetStyles()
            updateExecuteButton()
        }
        recycler.adapter = adapter

        fun addPresetChip(preset: SyncPreset, label: String) {
            val chip = TextView(context).apply {
                text = label
                textSize = 13f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * dp).toInt()
                }
                setOnClickListener {
                    if (busy) {
                        return@setOnClickListener
                    }
                    activePreset = preset
                    MusicDriveDiffSync.applyPreset(currentItems, preset)
                    renderPresetStyles()
                    adapter.notifyDataSetChanged()
                    updateExecuteButton()
                }
            }
            presetButtons[preset] = chip
            presetRow.addView(chip)
        }

        addPresetChip(SyncPreset.PREFER_CLOUD, "クラウドを優先")
        addPresetChip(SyncPreset.PREFER_DEVICE, "この端末を優先")
        addPresetChip(SyncPreset.MIRROR_DEVICE, "この端末と完全に一致")
        addPresetChip(SyncPreset.CLEAR_ALL, "すべて解除")
        renderPresetStyles()

        btnExecute.setOnClickListener {
            val scan = currentScan ?: return@setOnClickListener
            val active = currentItems.filter { it.action != SyncAction.SKIP }
            if (active.isEmpty() || busy) {
                return@setOnClickListener
            }
            val dlNew = active.count { it.kind == SyncItemKind.DRIVE_ONLY && it.action == SyncAction.DRIVE_TO_PHONE }
            val applyCloud = active.count { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.DRIVE_TO_PHONE }
            val pushMod = active.count { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.PHONE_TO_DRIVE }
            val pushNew = active.count { it.kind == SyncItemKind.PHONE_ONLY && it.action == SyncAction.PHONE_TO_DRIVE }
            val trash = active.count { it.action == SyncAction.TRASH_DRIVE }

            val lines = buildList {
                if (dlNew > 0) add("• クラウドの新曲をダウンロード: ${dlNew} 曲")
                if (applyCloud > 0) add("• クラウド版をこの端末へ適用: ${applyCloud} 曲")
                if (pushMod > 0) add("• この端末の変更をクラウドへ反映: ${pushMod} 曲")
                if (pushNew > 0) add("• 未アップロードの曲を送信: ${pushNew} 曲")
                if (trash > 0) add("• クラウドの余分な曲をゴミ箱へ移動: ${trash} 件")
            }.joinToString("\n")

            MaterialAlertDialogBuilder(context)
                .setTitle("クラウド同期を開始")
                .setMessage(lines)
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("同期する") { _, _ ->
                    busy = true
                    updateExecuteButton()
                    scope.launch {
                        val res = MusicDriveDiffSync.executeSyncPlan(
                            context = context,
                            items = currentItems,
                            targetFolderId = scan.targetDriveFolderId
                        ) { msg ->
                            scope.launch { tvStatus.text = msg }
                        }
                        val summary = buildList {
                            if (res.downloadedNew > 0) add("ダウンロード:${res.downloadedNew}")
                            if (res.updatedLocal > 0) add("端末へ適用:${res.updatedLocal}")
                            if (res.overwrittenDrive > 0) add("クラウド更新:${res.overwrittenDrive}")
                            if (res.renamedDrive > 0) add("タイトル統一:${res.renamedDrive}")
                            if (res.uploadedDrive > 0) add("アップロード:${res.uploadedDrive}")
                            if (res.trashedDrive > 0) add("ゴミ箱:${res.trashedDrive}")
                            if (res.failed > 0) add("失敗:${res.failed}")
                        }.joinToString(" / ").ifEmpty { "変更なし" }
                        Toast.makeText(context, "同期完了（$summary）", Toast.LENGTH_LONG).show()
                        dialog.dismiss()
                    }
                }
                .show()
        }

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            scope.cancel()
            MusicDriveDiffSync.clearStage(context)
        }
        dialog.show()

        scope.launch {
            val result = MusicDriveDiffSync.scanDiffs(context) { msg ->
                scope.launch { tvStatus.text = msg }
            }
            progressBar.visibility = View.GONE

            if (!result.errorMessage.isNullOrBlank()) {
                tvStatus.setTextColor(COLOR_DANGER)
                tvStatus.text = result.errorMessage
                if (onOpenFolderBrowser != null) {
                    footer.visibility = View.VISIBLE
                    btnExecute.text = "同期フォルダを選択"
                    btnExecute.isEnabled = true
                    btnExecute.alpha = 1f
                    btnExecute.setOnClickListener {
                        dialog.dismiss()
                        onOpenFolderBrowser()
                    }
                }
                return@launch
            }
            if (!result.hasAnyDiff) {
                tvStatus.setTextColor(COLOR_SUCCESS)
                tvStatus.text = "全 ${result.checkedTrackCount} 曲を確認済み — クラウドと最新状態です"
                return@launch
            }

            currentScan = result
            currentItems = MusicDriveDiffSync.buildUnifiedItems(result)
            val summary = buildList {
                if (result.driveOnlyFiles.isNotEmpty()) add("新曲 ${result.driveOnlyFiles.size}")
                if (result.candidates.isNotEmpty()) add("変更あり ${result.candidates.size}")
                if (result.phoneOnlyTracks.isNotEmpty()) add("未アップロード ${result.phoneOnlyTracks.size}")
            }.joinToString("  ·  ")
            tvStatus.setTextColor(COLOR_SECONDARY)
            tvStatus.text = "$summary\n各曲をタップして同期方法を個別に切り替えられます。"

            presetScroll.visibility = View.VISIBLE
            adapter.submit(currentItems)
            recycler.visibility = View.VISIBLE
            footer.visibility = View.VISIBLE
            updateExecuteButton()
        }
    }

    private class UnifiedSyncAdapter(
        private val accentColor: Int,
        private val onActionChanged: () -> Unit
    ) : RecyclerView.Adapter<UnifiedSyncAdapter.Holder>() {

        private val items = mutableListOf<UnifiedSyncItem>()

        fun submit(list: List<UnifiedSyncItem>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = 14 * dp
                    setColor(COLOR_SURFACE)
                }
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * dp).toInt()
                }
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * dp).toInt()
                }
            }
            val tvBadge = TextView(ctx).apply {
                textSize = 11f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 15.5f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvSubtitle = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(COLOR_SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            titleCol.addView(tvBadge)
            titleCol.addView(tvTitle)
            titleCol.addView(tvSubtitle)

            val btnAction = TextView(ctx).apply {
                textSize = 12.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((12 * dp).toInt(), (7 * dp).toInt(), (12 * dp).toInt(), (7 * dp).toInt())
            }
            topRow.addView(titleCol)
            topRow.addView(btnAction)
            card.addView(topRow)

            val compareRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((2 * dp).toInt(), (10 * dp).toInt(), (2 * dp).toInt(), (4 * dp).toInt())
                visibility = View.GONE
            }
            val beforeBox = buildArtPreviewBox(ctx, dp)
            val tvArrow = TextView(ctx).apply {
                text = "↔"
                textSize = 18f
                setTextColor(accentColor)
                setTypeface(typeface, Typeface.BOLD)
                setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), (14 * dp).toInt())
            }
            val afterBox = buildArtPreviewBox(ctx, dp)
            compareRow.addView(beforeBox.container)
            compareRow.addView(tvArrow)
            compareRow.addView(afterBox.container)
            card.addView(compareRow)

            val tvReasons = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(0xFFC7C7CC.toInt())
                setLineSpacing(2 * dp, 1f)
                setPadding(0, (6 * dp).toInt(), 0, 0)
            }
            card.addView(tvReasons)

            return Holder(
                itemView = card,
                tvBadge = tvBadge,
                tvTitle = tvTitle,
                tvSubtitle = tvSubtitle,
                btnAction = btnAction,
                compareRow = compareRow,
                beforeArt = beforeBox,
                afterArt = afterBox,
                tvReasons = tvReasons
            )
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val dp = holder.itemView.resources.displayMetrics.density

            when (item.kind) {
                SyncItemKind.DRIVE_ONLY -> {
                    val remote = item.remoteMeta!!
                    holder.tvBadge.text = "クラウドの新曲"
                    holder.tvBadge.setTextColor(COLOR_SUCCESS)
                    holder.tvTitle.text = remote.name.substringBeforeLast('.')
                    holder.tvSubtitle.text = remote.name
                    holder.compareRow.visibility = View.GONE
                    holder.tvReasons.text = "ファイルサイズ: ${formatMb(remote.sizeBytes)}"
                }
                SyncItemKind.MODIFIED -> {
                    val cand = item.diffCandidate!!
                    holder.tvBadge.text = if (cand.contentChanged) "変更あり" else "タイトル変更"
                    holder.tvBadge.setTextColor(COLOR_WARN)
                    holder.tvTitle.text = cand.track.title
                    holder.tvSubtitle.text = cand.track.artist
                    holder.compareRow.visibility = if (cand.contentChanged) View.VISIBLE else View.GONE
                    if (cand.contentChanged) {
                        MusicArtworkBinder.bind(
                            holder.beforeArt.ivArt,
                            holder.beforeArt.ivPlaceholder,
                            cand.track.thumbPath,
                            cand.track.artPath
                        )
                        val beforeRes = if (cand.localArtWidth > 0) "${cand.localArtWidth}×${cand.localArtHeight}" else "なし"
                        holder.beforeArt.tvCaption.text = "この端末: $beforeRes"
                        holder.beforeArt.tvCaption.setTextColor(COLOR_SECONDARY)

                        MusicArtworkBinder.bind(
                            holder.afterArt.ivArt,
                            holder.afterArt.ivPlaceholder,
                            cand.stagedThumbFile?.absolutePath,
                            cand.stagedArtFile?.absolutePath
                        )
                        val afterRes = if (cand.remoteArtWidth > 0) "${cand.remoteArtWidth}×${cand.remoteArtHeight}" else "未取得"
                        holder.afterArt.tvCaption.text = "クラウド: $afterRes"
                        holder.afterArt.tvCaption.setTextColor(if (cand.coverChanged) COLOR_SUCCESS else COLOR_SECONDARY)
                    }
                    holder.tvReasons.text = cand.changeReasons.joinToString("\n") { "• $it" }
                }
                SyncItemKind.PHONE_ONLY -> {
                    val track = item.phoneTrack!!
                    holder.tvBadge.text = "未アップロード"
                    holder.tvBadge.setTextColor(accentColor)
                    holder.tvTitle.text = track.title
                    holder.tvSubtitle.text = track.artist
                    holder.compareRow.visibility = View.GONE
                    holder.tvReasons.text = "保存名: ${MusicDriveDiffSync.expectedDriveFileName(track)}"
                }
            }

            bindActionPill(holder.btnAction, item, dp)
            val toggle = View.OnClickListener {
                item.cycleAction()
                bindActionPill(holder.btnAction, item, dp)
                onActionChanged()
            }
            holder.btnAction.setOnClickListener(toggle)
            holder.itemView.setOnClickListener(toggle)
        }

        private fun bindActionPill(view: TextView, item: UnifiedSyncItem, dp: Float) {
            val (label, bgColor, textColor) = when (item.action) {
                SyncAction.DRIVE_TO_PHONE -> {
                    val txt = if (item.kind == SyncItemKind.DRIVE_ONLY) "ダウンロード" else "クラウド版を適用"
                    Triple(txt, 0xFF173D25.toInt(), COLOR_SUCCESS)
                }
                SyncAction.PHONE_TO_DRIVE -> {
                    val txt = if (item.kind == SyncItemKind.PHONE_ONLY) "アップロード" else "この端末を反映"
                    Triple(txt, 0xFF4A1824.toInt(), Color.WHITE)
                }
                SyncAction.TRASH_DRIVE -> Triple("クラウドから削除", 0xFF4A1E1E.toInt(), COLOR_DANGER)
                SyncAction.SKIP -> Triple("変更しない", COLOR_ELEVATED, COLOR_SECONDARY)
            }
            view.text = label
            view.setTextColor(textColor)
            view.background = GradientDrawable().apply {
                cornerRadius = 15 * dp
                setColor(bgColor)
            }
        }

        override fun getItemCount(): Int = items.size

        private fun formatMb(bytes: Long): String {
            val mb = bytes / (1024.0 * 1024.0)
            return String.format(Locale.US, "%.2f MB", mb)
        }

        private fun buildArtPreviewBox(ctx: Context, dp: Float): ArtPreviewBox {
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val frame = FrameLayout(ctx).apply {
                val s = (68 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                background = GradientDrawable().apply {
                    cornerRadius = 10 * dp
                    setColor(COLOR_ELEVATED)
                    setStroke((0.8f * dp).toInt().coerceAtLeast(1), COLOR_HAIRLINE)
                }
                clipToOutline = true
            }
            val ivPlaceholder = ImageView(ctx).apply {
                val s = (24 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(s, s, Gravity.CENTER)
                setImageResource(R.drawable.ic_home_music)
                setColorFilter(COLOR_SECONDARY)
            }
            val ivArt = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            frame.addView(ivPlaceholder)
            frame.addView(ivArt)

            val tvCaption = TextView(ctx).apply {
                textSize = 11.5f
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            container.addView(frame)
            container.addView(tvCaption)
            return ArtPreviewBox(container, ivArt, ivPlaceholder, tvCaption)
        }

        class ArtPreviewBox(
            val container: View,
            val ivArt: ImageView,
            val ivPlaceholder: View,
            val tvCaption: TextView
        )

        class Holder(
            itemView: View,
            val tvBadge: TextView,
            val tvTitle: TextView,
            val tvSubtitle: TextView,
            val btnAction: TextView,
            val compareRow: View,
            val beforeArt: ArtPreviewBox,
            val afterArt: ArtPreviewBox,
            val tvReasons: TextView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
