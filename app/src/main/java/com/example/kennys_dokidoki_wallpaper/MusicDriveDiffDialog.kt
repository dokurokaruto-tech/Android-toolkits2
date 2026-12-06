package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Google Drive とスマホ内楽曲の差分（新曲・ジャケット/曲名/データ違い・端末のみ）を
 * 1画面で一覧表示し、曲ごとに同期方向（↓Drive→端末 / ↑端末→Drive / ✕ゴミ箱 / スキップ）
 * を自由に選択して並列一括実行できる統合同期ボトムシート。
 */
internal object MusicDriveDiffDialog {

    private const val COLOR_SHEET_BG = 0xFF1C1C1E.toInt()
    private const val COLOR_CARD_BG = 0xFF25262B.toInt()
    private const val COLOR_ART_BG = 0xFF2F3138.toInt()
    private const val COLOR_SECONDARY = 0xFF9EA4B0.toInt()
    private const val COLOR_SUCCESS = 0xFF66D9A3.toInt()
    private const val COLOR_WARN = 0xFFFFB340.toInt()
    private const val COLOR_DANGER = 0xFFFF6961.toInt()
    private const val COLOR_MUTED_PILL = 0xFF33363E.toInt()
    private const val COLOR_HAIRLINE = 0x1FFFFFFF

    fun show(
        context: Context,
        onOpenFolderBrowser: (() -> Unit)? = null
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        val dialog = BottomSheetDialog(
            context,
            com.google.android.material.R.style.Theme_Material3_Dark_BottomSheetDialog
        )

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_SHEET_BG)
                cornerRadii = floatArrayOf(24 * dp, 24 * dp, 24 * dp, 24 * dp, 0f, 0f, 0f, 0f)
            }
            setPadding(0, (12 * dp).toInt(), 0, (16 * dp).toInt())
        }

        // ヘッダー
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        header.addView(TextView(context).apply {
            text = "Sync Google Drive"
            textSize = 20.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (onOpenFolderBrowser != null) {
            header.addView(TextView(context).apply {
                text = "Folders"
                textSize = 14f
                setTextColor(COLOR_SECONDARY)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                setOnClickListener {
                    dialog.dismiss()
                    onOpenFolderBrowser()
                }
            })
        }
        header.addView(TextView(context).apply {
            text = "Close"
            textSize = 15f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((8 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        val tvStatus = TextView(context).apply {
            text = "Google Drive との差分を高速照合しています..."
            textSize = 13f
            setTextColor(COLOR_SECONDARY)
            setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), (8 * dp).toInt())
        }
        root.addView(tvStatus)

        // 一括プリセットバー
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), (8 * dp).toInt())
            clipToPadding = false
        }
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetScroll.addView(presetRow)
        root.addView(presetScroll)

        val progressBar = ProgressBar(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (24 * dp).toInt()
                bottomMargin = (32 * dp).toInt()
            }
        }
        root.addView(progressBar)

        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.56f).toInt()
        val recycler = object : RecyclerView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxListHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthSpec, capped)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            layoutManager = LinearLayoutManager(context)
            visibility = View.GONE
            setPadding((14 * dp).toInt(), (2 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            clipToPadding = false
        }
        root.addView(recycler)

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt())
            visibility = View.GONE
        }
        val btnExecute = TextView(context).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(accent)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        footer.addView(btnExecute)
        root.addView(footer)

        var currentScan: DiffScanResult? = null
        var currentItems: List<UnifiedSyncItem> = emptyList()
        var busy = false

        fun updateExecuteButton() {
            val downCount = currentItems.count { it.action == SyncAction.DRIVE_TO_PHONE }
            val upCount = currentItems.count { it.action == SyncAction.PHONE_TO_DRIVE }
            val trashCount = currentItems.count { it.action == SyncAction.TRASH_DRIVE }
            val total = downCount + upCount + trashCount
            val enabled = !busy && total > 0

            val parts = buildList {
                if (downCount > 0) add("↓$downCount")
                if (upCount > 0) add("↑$upCount")
                if (trashCount > 0) add("✕$trashCount")
            }.joinToString(" / ")
            btnExecute.text = when {
                busy -> "並列同期を実行中..."
                total == 0 -> "同期する曲を選択してください"
                else -> "選択した同期を実行 ($parts)"
            }
            btnExecute.isEnabled = enabled
            btnExecute.alpha = if (enabled) 1f else 0.45f
        }

        val adapter = UnifiedSyncAdapter(accentColor = accent) {
            updateExecuteButton()
        }
        recycler.adapter = adapter

        fun makePresetChip(label: String, onClick: () -> Unit): TextView {
            return TextView(context).apply {
                text = label
                textSize = 12f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 16 * dp
                    setColor(COLOR_CARD_BG)
                    setStroke((1 * dp).toInt(), 0x33FFFFFF)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * dp).toInt()
                }
                setOnClickListener {
                    if (!busy) {
                        onClick()
                    }
                }
            }
        }

        presetRow.addView(makePresetChip("すべて ↓Drive→端末") {
            for (item in currentItems) {
                item.action = when (item.kind) {
                    SyncItemKind.DRIVE_ONLY -> SyncAction.DRIVE_TO_PHONE
                    SyncItemKind.MODIFIED -> if (item.diffCandidate?.contentChanged == true) {
                        SyncAction.DRIVE_TO_PHONE
                    } else {
                        SyncAction.SKIP
                    }
                    SyncItemKind.PHONE_ONLY -> SyncAction.SKIP
                }
            }
            adapter.notifyDataSetChanged()
            updateExecuteButton()
        })
        presetRow.addView(makePresetChip("すべて ↑端末→Drive") {
            for (item in currentItems) {
                item.action = when (item.kind) {
                    SyncItemKind.DRIVE_ONLY -> SyncAction.SKIP
                    SyncItemKind.MODIFIED -> SyncAction.PHONE_TO_DRIVE
                    SyncItemKind.PHONE_ONLY -> SyncAction.PHONE_TO_DRIVE
                }
            }
            adapter.notifyDataSetChanged()
            updateExecuteButton()
        })
        presetRow.addView(makePresetChip("端末で Drive を完全上書き") {
            for (item in currentItems) {
                item.action = when (item.kind) {
                    SyncItemKind.DRIVE_ONLY -> SyncAction.TRASH_DRIVE
                    SyncItemKind.MODIFIED -> SyncAction.PHONE_TO_DRIVE
                    SyncItemKind.PHONE_ONLY -> SyncAction.PHONE_TO_DRIVE
                }
            }
            adapter.notifyDataSetChanged()
            updateExecuteButton()
        })
        presetRow.addView(makePresetChip("すべてスキップ") {
            for (item in currentItems) {
                item.action = SyncAction.SKIP
            }
            adapter.notifyDataSetChanged()
            updateExecuteButton()
        })

        btnExecute.setOnClickListener {
            val scan = currentScan ?: return@setOnClickListener
            val active = currentItems.filter { it.action != SyncAction.SKIP }
            if (active.isEmpty() || busy) {
                return@setOnClickListener
            }
            val downNew = active.count { it.kind == SyncItemKind.DRIVE_ONLY && it.action == SyncAction.DRIVE_TO_PHONE }
            val downMod = active.count { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.DRIVE_TO_PHONE }
            val upMod = active.count { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.PHONE_TO_DRIVE }
            val upNew = active.count { it.kind == SyncItemKind.PHONE_ONLY && it.action == SyncAction.PHONE_TO_DRIVE }
            val trash = active.count { it.action == SyncAction.TRASH_DRIVE }

            val lines = buildList {
                if (downNew > 0) add("• ↓ Drive の新曲を端末へ追加: ${downNew} 曲")
                if (downMod > 0) add("• ↓ Drive の変更を端末へ反映: ${downMod} 曲")
                if (upMod > 0) add("• ↑ 端末のデータ/曲名で Drive を更新: ${upMod} 曲")
                if (upNew > 0) add("• ↑ 端末のみの曲を Drive へ追加: ${upNew} 曲")
                if (trash > 0) add("• ✕ Drive の余分なファイルをゴミ箱へ: ${trash} 件")
            }.joinToString("\n")

            MaterialAlertDialogBuilder(context)
                .setTitle("同期を実行")
                .setMessage(lines)
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("実行する") { _, _ ->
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
                            if (res.downloadedNew > 0) add("新曲追加:${res.downloadedNew}")
                            if (res.updatedLocal > 0) add("端末更新:${res.updatedLocal}")
                            if (res.overwrittenDrive > 0) add("Drive上書き:${res.overwrittenDrive}")
                            if (res.renamedDrive > 0) add("リネーム:${res.renamedDrive}")
                            if (res.uploadedDrive > 0) add("Drive追加:${res.uploadedDrive}")
                            if (res.trashedDrive > 0) add("ゴミ箱:${res.trashedDrive}")
                            if (res.failed > 0) add("失敗:${res.failed}")
                        }.joinToString(" / ").ifEmpty { "変更なし" }
                        Toast.makeText(context, "同期完了 ($summary)", Toast.LENGTH_LONG).show()
                        dialog.dismiss()
                    }
                }
                .show()
        }

        dialog.setContentView(root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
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
                tvStatus.setTextColor(0xFFFF9AA8.toInt())
                tvStatus.text = result.errorMessage
                if (onOpenFolderBrowser != null) {
                    footer.visibility = View.VISIBLE
                    btnExecute.text = "Google Drive フォルダを開く"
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
                tvStatus.text = "全 ${result.checkedTrackCount} 曲を確認済み: Google Drive と完全に一致しています ✓"
                return@launch
            }

            currentScan = result
            currentItems = MusicDriveDiffSync.buildUnifiedItems(result)
            val summary = buildList {
                if (result.driveOnlyFiles.isNotEmpty()) add("Drive 新曲: ${result.driveOnlyFiles.size}")
                if (result.candidates.isNotEmpty()) add("差分あり: ${result.candidates.size}")
                if (result.phoneOnlyTracks.isNotEmpty()) add("端末のみ: ${result.phoneOnlyTracks.size}")
            }.joinToString("  ·  ")
            tvStatus.setTextColor(COLOR_SECONDARY)
            tvStatus.text = "$summary\n各曲の方向ボタンをタップして同期方向を個別に切り替えられます。"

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
                    setColor(COLOR_CARD_BG)
                    setStroke((0.8f * dp).toInt().coerceAtLeast(1), COLOR_HAIRLINE)
                }
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (11 * dp).toInt())
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (9 * dp).toInt()
                }
            }

            // 上段: バッジ + タイトル/サブタイトル + 方向切替ピル
            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvBadge = TextView(ctx).apply {
                textSize = 10.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 14.5f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvSubtitle = TextView(ctx).apply {
                textSize = 12f
                setTextColor(COLOR_SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            titleCol.addView(tvBadge)
            titleCol.addView(tvTitle)
            titleCol.addView(tvSubtitle)

            val btnAction = TextView(ctx).apply {
                textSize = 12f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((11 * dp).toInt(), (6 * dp).toInt(), (11 * dp).toInt(), (6 * dp).toInt())
            }
            topRow.addView(titleCol)
            topRow.addView(btnAction)
            card.addView(topRow)

            // 中段: Before → After ジャケット比較（MODIFIED のみ表示）
            val compareRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt())
                visibility = View.GONE
            }
            val beforeBox = buildArtPreviewBox(ctx, dp)
            val tvArrow = TextView(ctx).apply {
                text = "↔"
                textSize = 18f
                setTextColor(accentColor)
                setTypeface(typeface, Typeface.BOLD)
                setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), (14 * dp).toInt())
            }
            val afterBox = buildArtPreviewBox(ctx, dp)
            compareRow.addView(beforeBox.container)
            compareRow.addView(tvArrow)
            compareRow.addView(afterBox.container)
            card.addView(compareRow)

            // 下段: 変更点/補足
            val tvReasons = TextView(ctx).apply {
                textSize = 12f
                setTextColor(0xFFD5DAE5.toInt())
                setLineSpacing(2 * dp, 1f)
                setPadding((2 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt(), 0)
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
                    holder.tvBadge.text = "DRIVE 新曲"
                    holder.tvBadge.setTextColor(COLOR_SUCCESS)
                    holder.tvTitle.text = remote.name.substringBeforeLast('.')
                    holder.tvSubtitle.text = remote.name
                    holder.compareRow.visibility = View.GONE
                    holder.tvReasons.text = "• サイズ: ${formatMb(remote.sizeBytes)}"
                    holder.tvReasons.visibility = View.VISIBLE
                }
                SyncItemKind.MODIFIED -> {
                    val cand = item.diffCandidate!!
                    holder.tvBadge.text = if (cand.contentChanged) "データ/ジャケット差分" else "ファイル名差分"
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
                        holder.beforeArt.tvCaption.text = "端末: $beforeRes"
                        holder.beforeArt.tvCaption.setTextColor(COLOR_SECONDARY)

                        MusicArtworkBinder.bind(
                            holder.afterArt.ivArt,
                            holder.afterArt.ivPlaceholder,
                            cand.stagedThumbFile?.absolutePath,
                            cand.stagedArtFile?.absolutePath
                        )
                        val afterRes = if (cand.remoteArtWidth > 0) "${cand.remoteArtWidth}×${cand.remoteArtHeight}" else "未取得"
                        holder.afterArt.tvCaption.text = "Drive: $afterRes"
                        holder.afterArt.tvCaption.setTextColor(if (cand.coverChanged) COLOR_SUCCESS else COLOR_SECONDARY)
                    }
                    holder.tvReasons.text = cand.changeReasons.joinToString("\n") { "• $it" }
                    holder.tvReasons.visibility = View.VISIBLE
                }
                SyncItemKind.PHONE_ONLY -> {
                    val track = item.phoneTrack!!
                    holder.tvBadge.text = "端末のみ"
                    holder.tvBadge.setTextColor(accentColor)
                    holder.tvTitle.text = track.title
                    holder.tvSubtitle.text = track.artist
                    holder.compareRow.visibility = View.GONE
                    holder.tvReasons.text = "• Drive 保存名: ${MusicDriveDiffSync.expectedDriveFileName(track)}"
                    holder.tvReasons.visibility = View.VISIBLE
                }
            }

            bindActionPill(holder.btnAction, item.action, dp)
            val toggle = View.OnClickListener {
                item.cycleAction()
                bindActionPill(holder.btnAction, item.action, dp)
                onActionChanged()
            }
            holder.btnAction.setOnClickListener(toggle)
            holder.itemView.setOnClickListener(toggle)
        }

        private fun bindActionPill(view: TextView, action: SyncAction, dp: Float) {
            val (label, bgColor, textColor) = when (action) {
                SyncAction.DRIVE_TO_PHONE -> Triple("↓ Drive→端末", 0xFF1F4D3A.toInt(), COLOR_SUCCESS)
                SyncAction.PHONE_TO_DRIVE -> Triple("↑ 端末→Drive", 0xFF4D1F2A.toInt(), Color.WHITE)
                SyncAction.TRASH_DRIVE -> Triple("✕ Driveゴミ箱", 0xFF4F2424.toInt(), COLOR_DANGER)
                SyncAction.SKIP -> Triple("— スキップ", COLOR_MUTED_PILL, COLOR_SECONDARY)
            }
            view.text = label
            view.setTextColor(textColor)
            view.background = GradientDrawable().apply {
                cornerRadius = 14 * dp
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
                val s = (66 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                background = GradientDrawable().apply {
                    cornerRadius = 10 * dp
                    setColor(COLOR_ART_BG)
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
                textSize = 11f
                setPadding(0, (3 * dp).toInt(), 0, 0)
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
