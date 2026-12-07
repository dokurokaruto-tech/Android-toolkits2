package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.content.res.ColorStateList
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
 * 同期開始時に画面下部へひょこっと現れる、目に優しいコンパクトな転送ステータスバー。
 * 現在のフェーズ・全体進捗バー・リアルタイム速度 (MB/s)・累計転送量・経過時間を省スペースで表示する。
 */
internal class SyncProgressDashboardView(
    context: Context,
    accentColor: Int
) : LinearLayout(context) {

    companion object {
        private const val COLOR_CARD_BG = 0xFF17181E.toInt()
        private const val COLOR_TEXT_PRIMARY = 0xFFEAECEF.toInt()
        private const val COLOR_TEXT_MUTED = 0xFF9AA0A6.toInt()
        private const val COLOR_SPEED_MINT = 0xFF7CE0A8.toInt()
        private const val COLOR_BORDER = 0x26FFFFFF
        private const val SLIDE_ANIM_MS = 220L
    }

    private val tvPhase: TextView
    private val tvCount: TextView
    private val progressBar: ProgressBar
    private val tvSpeed: TextView
    private val tvMeta: TextView
    private var shownAnimated = false

    init {
        val dp = context.resources.displayMetrics.density
        orientation = VERTICAL
        setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 16f * dp
            setColor(COLOR_CARD_BG)
            setStroke((1 * dp).toInt(), COLOR_BORDER)
        }

        // 1行目: フェーズ名 + 件数 / %
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvPhase = TextView(context).apply {
            text = "同期を準備中..."
            textSize = 13f
            setTextColor(COLOR_TEXT_PRIMARY)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvCount = TextView(context).apply {
            text = ""
            textSize = 12f
            setTextColor(accentColor)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((8 * dp).toInt(), 0, 0, 0)
        }
        topRow.addView(tvPhase)
        topRow.addView(tvCount)
        addView(topRow)

        // 2行目: スリムな進捗バー
        progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            isIndeterminate = true
            progressTintList = ColorStateList.valueOf(accentColor)
            indeterminateTintList = ColorStateList.valueOf(accentColor)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (5 * dp).toInt()).apply {
                topMargin = (7 * dp).toInt()
                bottomMargin = (7 * dp).toInt()
            }
        }
        addView(progressBar)

        // 3行目: リアルタイム速度 + 転送量 + 経過時間
        val bottomRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvSpeed = TextView(context).apply {
            text = "-- MB/s"
            textSize = 12.5f
            setTextColor(COLOR_SPEED_MINT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
        }
        tvMeta = TextView(context).apply {
            text = "0.0 MB · 0秒"
            textSize = 11.5f
            setTextColor(COLOR_TEXT_MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding((10 * dp).toInt(), 0, 0, 0)
            layoutParams = LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bottomRow.addView(tvSpeed)
        bottomRow.addView(tvMeta)
        addView(bottomRow)
    }

    /** 下からひょこっとスライドイン表示する */
    fun showPopUpIfHidden() {
        if (visibility == View.VISIBLE && shownAnimated) {
            return
        }
        visibility = View.VISIBLE
        shownAnimated = true
        val dp = resources.displayMetrics.density
        translationY = 40f * dp
        alpha = 0f
        animate()
            .translationY(0f)
            .alpha(1f)
            .setDuration(SLIDE_ANIM_MS)
            .start()
    }

    fun hideBar() {
        shownAnimated = false
        visibility = View.GONE
    }

    fun render(snapshot: SyncProgressSnapshot) {
        tvPhase.text = snapshot.phaseTitle.ifBlank { "同期を実行中..." }
        if (snapshot.totalCount > 0) {
            progressBar.isIndeterminate = false
            progressBar.progress = snapshot.percent
            tvCount.text = "${snapshot.percent}% (${snapshot.completedCount}/${snapshot.totalCount})"
        } else {
            progressBar.isIndeterminate = true
            tvCount.text = ""
        }
        tvSpeed.text = SyncTransferTracker.formatSpeed(snapshot.speedBytesPerSec)
        val bytesTxt = SyncTransferTracker.formatBytes(snapshot.bytesTransferred)
        val timeTxt = SyncTransferTracker.formatElapsed(snapshot.elapsedMs)
        val activeHint = snapshot.activeTasks.firstOrNull()?.let { " · $it" }.orEmpty()
        tvMeta.text = "$bytesTxt · $timeTxt$activeHint"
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
}
