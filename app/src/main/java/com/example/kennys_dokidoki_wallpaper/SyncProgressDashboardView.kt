package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * 音楽同期・ビジュアル同期で共用する、低コントラスト・目に優しいリアルタイム進捗ダッシュボード。
 * 現在のフェーズ・進捗バー・リアルタイム転送速度 (MB/s)・累計転送量・稼働中タスクを表示する。
 */
internal class SyncProgressDashboardView(
    context: Context,
    accentColor: Int
) : LinearLayout(context) {

    companion object {
        private const val COLOR_CARD_BG = 0xFF15161B.toInt()
        private const val COLOR_TILE_BG = 0xFF1E2028.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFEAECEF.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF9AA0A6.toInt()
        private const val COLOR_SPEED_MINT = 0xFF7CE0A8.toInt()
        private const val COLOR_BORDER = 0x1FFFFFFF
    }

    private val tvPhase: TextView
    private val tvCount: TextView
    private val progressBar: ProgressBar
    private val tvSpeed: TextView
    private val tvTransferred: TextView
    private val tvElapsed: TextView
    private val tvActiveHeader: TextView
    private val tvActiveTasks: TextView
    private val tvHint: TextView

    init {
        val dp = context.resources.displayMetrics.density
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding((20 * dp).toInt(), (18 * dp).toInt(), (20 * dp).toInt(), (18 * dp).toInt())

        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding((18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(COLOR_CARD_BG)
                setStroke((1 * dp).toInt(), COLOR_BORDER)
            }
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // フェーズ + 件数行
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvPhase = TextView(context).apply {
            text = "同期を準備中..."
            textSize = 15.5f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 2
        }
        tvCount = TextView(context).apply {
            text = ""
            textSize = 13f
            setTextColor(accentColor)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((8 * dp).toInt(), 0, 0, 0)
        }
        topRow.addView(tvPhase)
        topRow.addView(tvCount)
        card.addView(topRow)

        // なめらかな水平プログレスバー
        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(accentColor)
            indeterminateTintList = ColorStateList.valueOf(accentColor)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (8 * dp).toInt()).apply {
                topMargin = (14 * dp).toInt()
                bottomMargin = (14 * dp).toInt()
            }
        }
        card.addView(progressBar)

        // 3 カラムメトリクス（転送速度 / 転送量 / 経過時間）
        val metricsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val (speedTile, speedVal) = createMetricTile(context, dp, "転送速度", "-- MB/s", COLOR_SPEED_MINT)
        val (bytesTile, bytesVal) = createMetricTile(context, dp, "転送量", "0.0 MB", COLOR_TEXT_PRIMARY)
        val (timeTile, timeVal) = createMetricTile(context, dp, "経過時間", "0秒", COLOR_TEXT_PRIMARY)
        tvSpeed = speedVal
        tvTransferred = bytesVal
        tvElapsed = timeVal

        val tileGap = (8 * dp).toInt()
        metricsRow.addView(speedTile, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = tileGap })
        metricsRow.addView(bytesTile, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = tileGap })
        metricsRow.addView(timeTile, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(metricsRow)

        // 稼働中タスク一覧
        tvActiveHeader = TextView(context).apply {
            text = "現在処理中のタスク"
            textSize = 11.5f
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
        }
        tvActiveTasks = TextView(context).apply {
            text = "接続を確立しています..."
            textSize = 12.5f
            setTextColor(COLOR_TEXT_PRIMARY)
            setLineSpacing(4f * dp, 1f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
        }
        card.addView(tvActiveHeader)
        card.addView(tvActiveTasks)

        tvHint = TextView(context).apply {
            text = "この画面を閉じてもバックグラウンドで同期を継続します"
            textSize = 11.5f
            setTextColor(COLOR_TEXT_MUTED)
            gravity = Gravity.CENTER
            setPadding(0, (12 * dp).toInt(), 0, 0)
        }
        addView(card)
        addView(tvHint)
    }

    fun render(snapshot: SyncProgressSnapshot) {
        tvPhase.text = snapshot.phaseTitle.ifBlank { "同期を実行中..." }
        if (snapshot.totalCount > 0) {
            progressBar.isIndeterminate = false
            progressBar.progress = snapshot.percent
            tvCount.text = "${snapshot.percent}%  (${snapshot.completedCount}/${snapshot.totalCount})"
        } else {
            progressBar.isIndeterminate = true
            tvCount.text = ""
        }
        tvSpeed.text = SyncTransferTracker.formatSpeed(snapshot.speedBytesPerSec)
        tvTransferred.text = SyncTransferTracker.formatBytes(snapshot.bytesTransferred)
        tvElapsed.text = SyncTransferTracker.formatElapsed(snapshot.elapsedMs)

        if (snapshot.activeTasks.isNotEmpty()) {
            tvActiveHeader.visibility = View.VISIBLE
            tvActiveTasks.text = snapshot.activeTasks.joinToString("\n") { "• $it" }
        } else if (snapshot.detailMessage.isNotBlank()) {
            tvActiveHeader.visibility = View.GONE
            tvActiveTasks.text = snapshot.detailMessage
        } else {
            tvActiveHeader.visibility = View.GONE
            tvActiveTasks.text = "通信中..."
        }
    }

    fun renderSimpleMessage(phase: String, detail: String = "") {
        render(
            SyncProgressSnapshot(
                running = true,
                phaseTitle = phase,
                detailMessage = detail
            )
        )
    }

    private fun createMetricTile(
        ctx: Context,
        dp: Float,
        label: String,
        initialValue: String,
        valueColor: Int
    ): Pair<LinearLayout, TextView> {
        val tile = LinearLayout(ctx).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding((8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(COLOR_TILE_BG)
            }
        }
        val tvVal = TextView(ctx).apply {
            text = initialValue
            textSize = 14f
            setTextColor(valueColor)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            maxLines = 1
        }
        val tvLbl = TextView(ctx).apply {
            text = label
            textSize = 10.5f
            setTextColor(COLOR_TEXT_MUTED)
            setPadding(0, (2 * dp).toInt(), 0, 0)
        }
        tile.addView(tvVal)
        tile.addView(tvLbl)
        return tile to tvVal
    }
}
