package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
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

/**
 * スマホ内楽曲と Google Drive の差分（ジャケット・タグ・ファイルデータ）を
 * Before/After 画像と変更明細で視覚的に確認し、安心した曲だけ反映できるボトムシート。
 */
internal object MusicDriveDiffDialog {

    private const val COLOR_SHEET_BG = 0xFF1C1C1E.toInt()
    private const val COLOR_CARD_BG = 0xFF25262B.toInt()
    private const val COLOR_ART_BG = 0xFF2F3138.toInt()
    private const val COLOR_SECONDARY = 0xFF9EA4B0.toInt()
    private const val COLOR_SUCCESS = 0xFF66D9A3.toInt()
    private const val COLOR_HAIRLINE = 0x1FFFFFFF

    fun show(context: Context) {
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
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
        }
        header.addView(TextView(context).apply {
            text = "Drive Updates"
            textSize = 21f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(context).apply {
            text = "Close"
            textSize = 15.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        val tvStatus = TextView(context).apply {
            text = "Google Drive との差分を確認しています..."
            textSize = 13.5f
            setTextColor(COLOR_SECONDARY)
            setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), (10 * dp).toInt())
        }
        root.addView(tvStatus)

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
            setPadding((14 * dp).toInt(), (4 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            clipToPadding = false
        }
        root.addView(recycler)

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (4 * dp).toInt())
            visibility = View.GONE
        }
        val btnApply = TextView(context).apply {
            textSize = 14.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(accent)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * dp).toInt()
            }
        }
        val btnUploadDrive = TextView(context).apply {
            textSize = 14.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(COLOR_CARD_BG)
                setStroke((1 * dp).toInt(), 0x33FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * dp).toInt()
            }
        }
        val btnMirrorDrive = TextView(context).apply {
            textSize = 14.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((14 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(0xFF3A1D24.toInt())
                setStroke((1 * dp).toInt(), accent)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            visibility = View.GONE
        }
        footer.addView(btnApply)
        footer.addView(btnUploadDrive)
        footer.addView(btnMirrorDrive)
        root.addView(footer)

        var currentScan: DiffScanResult? = null
        var currentCandidates: List<TrackDiffCandidate> = emptyList()
        var busy = false

        fun updateActionButtons() {
            val scan = currentScan
            val hasCandidates = currentCandidates.isNotEmpty()
            val count = currentCandidates.count { it.selected }
            val contentCount = currentCandidates.count { it.selected && it.contentChanged }

            btnApply.visibility = if (hasCandidates && contentCount > 0) View.VISIBLE else View.GONE
            btnApply.text = if (busy) "処理中..." else "Drive → スマホへ反映 (${contentCount}曲)"
            btnApply.isEnabled = !busy && contentCount > 0
            btnApply.alpha = if (btnApply.isEnabled) 1f else 0.45f

            btnUploadDrive.visibility = if (hasCandidates) View.VISIBLE else View.GONE
            btnUploadDrive.text = if (busy) "処理中..." else "選択曲を スマホ → Drive へ上書き (${count}曲)"
            btnUploadDrive.isEnabled = !busy && count > 0
            btnUploadDrive.alpha = if (btnUploadDrive.isEnabled) 1f else 0.45f

            val showMirror = scan != null && scan.hasAnyDiff
            btnMirrorDrive.visibility = if (showMirror) View.VISIBLE else View.GONE
            btnMirrorDrive.text = if (busy) "同期処理中..." else "スマホのデータで Drive 全体を上書き同期"
            btnMirrorDrive.isEnabled = !busy && showMirror
            btnMirrorDrive.alpha = if (btnMirrorDrive.isEnabled) 1f else 0.45f
        }

        val adapter = DiffCandidateAdapter(accentColor = accent) {
            updateActionButtons()
        }
        recycler.adapter = adapter

        btnApply.setOnClickListener {
            val chosen = currentCandidates.filter { it.selected }
            if (chosen.isEmpty() || busy) {
                return@setOnClickListener
            }
            busy = true
            updateActionButtons()
            scope.launch {
                val applied = MusicDriveDiffSync.applySelected(context, chosen)
                Toast.makeText(
                    context,
                    "${applied} 曲を Drive の最新データへ反映しました",
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
        }

        btnUploadDrive.setOnClickListener {
            val chosen = currentCandidates.filter { it.selected }
            if (chosen.isEmpty() || busy) {
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(context)
                .setTitle("Google Drive を上書き")
                .setMessage("選択した ${chosen.size} 曲について、Google Drive 上のファイルをスマホ側の編集済みデータで上書きしますか？")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("上書きする") { _, _ ->
                    busy = true
                    updateActionButtons()
                    scope.launch {
                        val (uploaded, failed) = MusicDriveDiffSync.uploadSelectedToDrive(context, chosen) { msg ->
                            scope.launch { tvStatus.text = msg }
                        }
                        val msg = if (failed == 0) {
                            "${uploaded} 曲を Google Drive へ上書きしました"
                        } else {
                            "${uploaded} 曲を上書き完了（${failed} 曲失敗）"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    }
                }
                .show()
        }

        btnMirrorDrive.setOnClickListener {
            val scan = currentScan ?: return@setOnClickListener
            if (busy || !scan.hasAnyDiff) {
                return@setOnClickListener
            }
            val overwriteCount = scan.candidates.count { it.contentChanged }
            val renameCount = scan.candidates.count { !it.contentChanged && it.nameChanged }
            val uploadCount = scan.phoneOnlyTracks.size
            val extraCount = scan.driveOnlyFiles.size

            val bodyLayout = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
            }
            val lines = buildList {
                if (overwriteCount > 0) add("• 内容差分をスマホ側で上書き: ${overwriteCount} 曲")
                if (renameCount > 0) add("• Drive のファイル名を曲名のみに修正: ${renameCount} 曲")
                if (uploadCount > 0) add("• スマホのみの曲を Drive へアップロード: ${uploadCount} 曲")
                if (extraCount > 0) add("• Drive のみに存在する余分なファイル: ${extraCount} 件")
            }
            bodyLayout.addView(TextView(context).apply {
                text = lines.joinToString("\n")
                textSize = 13.5f
                setTextColor(Color.WHITE)
            })
            val cbTrashExtras = CheckBox(context).apply {
                text = "Drive のみの余分なファイル (${extraCount}件) をゴミ箱へ移動する"
                isChecked = extraCount > 0
                visibility = if (extraCount > 0) View.VISIBLE else View.GONE
                setPadding(0, (10 * dp).toInt(), 0, 0)
            }
            bodyLayout.addView(cbTrashExtras)

            MaterialAlertDialogBuilder(context)
                .setTitle("スマホのデータで Drive を上書き同期")
                .setView(bodyLayout)
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("実行する") { _, _ ->
                    val extraPolicy = if (cbTrashExtras.isChecked) {
                        DriveExtraPolicy.TRASH_EXTRAS
                    } else {
                        DriveExtraPolicy.KEEP_EXTRAS
                    }
                    busy = true
                    updateActionButtons()
                    scope.launch {
                        val res = MusicDriveDiffSync.mirrorPhoneToDrive(
                            context = context,
                            scan = scan,
                            extraPolicy = extraPolicy
                        ) { msg ->
                            scope.launch { tvStatus.text = msg }
                        }
                        val summary = "上書き:${res.overwritten} / リネーム:${res.renamed} / 追加:${res.uploaded} / ゴミ箱:${res.trashed}" +
                            if (res.failed > 0) " / 失敗:${res.failed}" else ""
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
                return@launch
            }
            if (!result.hasAnyDiff) {
                tvStatus.setTextColor(COLOR_SUCCESS)
                tvStatus.text = "全 ${result.checkedTrackCount} 曲を確認済み: Google Drive と完全に一致しています ✓"
                return@launch
            }

            currentScan = result
            currentCandidates = result.candidates
            tvStatus.setTextColor(COLOR_SECONDARY)
            val summaryParts = buildList {
                if (result.candidates.isNotEmpty()) add("差分あり: ${result.candidates.size}曲")
                if (result.phoneOnlyTracks.isNotEmpty()) add("スマホのみ: ${result.phoneOnlyTracks.size}曲")
                if (result.driveOnlyFiles.isNotEmpty()) add("Drive のみ: ${result.driveOnlyFiles.size}件")
            }.joinToString("  ·  ")
            tvStatus.text = "$summaryParts\n下のボタンからスマホ側の正しいデータ・曲名で Google Drive を上書き同期できます。"
            if (result.candidates.isNotEmpty()) {
                adapter.submit(result.candidates)
                recycler.visibility = View.VISIBLE
            }
            footer.visibility = View.VISIBLE
            updateActionButtons()
        }
    }

    private class DiffCandidateAdapter(
        private val accentColor: Int,
        private val onSelectionChanged: () -> Unit
    ) : RecyclerView.Adapter<DiffCandidateAdapter.Holder>() {

        private val items = mutableListOf<TrackDiffCandidate>()

        fun submit(list: List<TrackDiffCandidate>) {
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
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * dp).toInt()
                }
            }

            // 上段: チェックボックス + 曲名・アーティスト
            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val checkBox = CheckBox(ctx)
            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (4 * dp).toInt()
                }
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvArtist = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(COLOR_SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            titleCol.addView(tvTitle)
            titleCol.addView(tvArtist)
            topRow.addView(checkBox)
            topRow.addView(titleCol)
            card.addView(topRow)

            // 中段: Before → After ジャケット比較
            val compareRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt())
            }
            val beforeBox = buildArtPreviewBox(ctx, dp)
            val tvArrow = TextView(ctx).apply {
                text = "→"
                textSize = 20f
                setTextColor(accentColor)
                setTypeface(typeface, Typeface.BOLD)
                setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), (16 * dp).toInt())
            }
            val afterBox = buildArtPreviewBox(ctx, dp)
            compareRow.addView(beforeBox.container)
            compareRow.addView(tvArrow)
            compareRow.addView(afterBox.container)
            card.addView(compareRow)

            // 下段: 変更点の箇条書き
            val tvReasons = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(0xFFD5DAE5.toInt())
                setLineSpacing(2 * dp, 1f)
                setPadding((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), 0)
            }
            card.addView(tvReasons)

            return Holder(
                itemView = card,
                checkBox = checkBox,
                tvTitle = tvTitle,
                tvArtist = tvArtist,
                beforeArt = beforeBox,
                afterArt = afterBox,
                tvReasons = tvReasons
            )
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.track.title
            holder.tvArtist.text = item.track.artist

            holder.checkBox.setOnCheckedChangeListener(null)
            holder.checkBox.isChecked = item.selected
            holder.checkBox.setOnCheckedChangeListener { _, checked ->
                item.selected = checked
                onSelectionChanged()
            }
            holder.itemView.setOnClickListener {
                holder.checkBox.isChecked = !holder.checkBox.isChecked
            }

            MusicArtworkBinder.bind(
                holder.beforeArt.ivArt,
                holder.beforeArt.ivPlaceholder,
                item.track.thumbPath,
                item.track.artPath
            )
            val beforeRes = if (item.localArtWidth > 0) "${item.localArtWidth}×${item.localArtHeight}" else "なし"
            holder.beforeArt.tvCaption.text = "現在: $beforeRes"
            holder.beforeArt.tvCaption.setTextColor(COLOR_SECONDARY)

            MusicArtworkBinder.bind(
                holder.afterArt.ivArt,
                holder.afterArt.ivPlaceholder,
                item.stagedThumbFile?.absolutePath,
                item.stagedArtFile?.absolutePath
            )
            val afterRes = if (item.remoteArtWidth > 0) "${item.remoteArtWidth}×${item.remoteArtHeight}" else "なし"
            holder.afterArt.tvCaption.text = "Drive: $afterRes"
            holder.afterArt.tvCaption.setTextColor(if (item.coverChanged) COLOR_SUCCESS else COLOR_SECONDARY)

            holder.tvReasons.text = item.changeReasons.joinToString("\n") { "• $it" }
        }

        override fun getItemCount(): Int = items.size

        private fun buildArtPreviewBox(ctx: Context, dp: Float): ArtPreviewBox {
            val container = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val frame = FrameLayout(ctx).apply {
                val s = (74 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                background = GradientDrawable().apply {
                    cornerRadius = 10 * dp
                    setColor(COLOR_ART_BG)
                    setStroke((0.8f * dp).toInt().coerceAtLeast(1), COLOR_HAIRLINE)
                }
                clipToOutline = true
            }
            val ivPlaceholder = ImageView(ctx).apply {
                val s = (26 * dp).toInt()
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
            val checkBox: CheckBox,
            val tvTitle: TextView,
            val tvArtist: TextView,
            val beforeArt: ArtPreviewBox,
            val afterArt: ArtPreviewBox,
            val tvReasons: TextView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
