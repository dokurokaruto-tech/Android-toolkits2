package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * SD 稼働 PC との接続状態・端末ライブラリ状況・復元進捗・結果を一覧できる専用 GUI ダイアログ。
 */
internal class PcTagRestoreDialog(
    private val context: Context,
    private val onRestored: () -> Unit
) {

    private enum class DialogUiMode {
        IDLE,
        RUNNING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var dialog: AlertDialog? = null

    private lateinit var tvStatus: TextView
    private lateinit var tvUrl: TextView
    private lateinit var tvSummary: TextView
    private lateinit var cbAllTags: CheckBox
    private lateinit var layoutProgress: View
    private lateinit var tvProgressMsg: TextView
    private lateinit var layoutResult: View
    private lateinit var tvResultTitle: TextView
    private lateinit var tvResultBody: TextView
    private lateinit var btnProbe: MaterialButton
    private lateinit var btnRun: MaterialButton

    fun show() {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_pc_tag_restore, null)
        tvStatus = view.findViewById(R.id.tv_pc_restore_status)
        tvUrl = view.findViewById(R.id.tv_pc_restore_url)
        tvSummary = view.findViewById(R.id.tv_pc_restore_summary)
        cbAllTags = view.findViewById(R.id.cb_pc_restore_all_tags)
        layoutProgress = view.findViewById(R.id.layout_pc_restore_progress)
        tvProgressMsg = view.findViewById(R.id.tv_pc_restore_progress_msg)
        layoutResult = view.findViewById(R.id.layout_pc_restore_result)
        tvResultTitle = view.findViewById(R.id.tv_pc_restore_result_title)
        tvResultBody = view.findViewById(R.id.tv_pc_restore_result_body)
        btnProbe = view.findViewById(R.id.btn_pc_restore_probe)
        btnRun = view.findViewById(R.id.btn_pc_restore_run)

        refreshLocalSummary()

        btnProbe.setOnClickListener { runProbe() }
        btnRun.setOnClickListener { runRestore() }

        val dlg = MaterialAlertDialogBuilder(context)
            .setTitle("PC から画像タグ・迷子タグを復元")
            .setView(view)
            .setNegativeButton("閉じる", null)
            .create()
        dlg.setOnDismissListener { scope.cancel() }
        dialog = dlg
        dlg.show()

        runProbe()
    }

    private fun refreshLocalSummary() {
        val total = DataManager.allImages.size
        val untagged = DataManager.allImages.count { it.tags.isEmpty() }
        val masterTags = TagManager.allTags.size
        tvSummary.text = "登録画像: $total 枚（タグなし: $untagged 枚）\n現在のマスタータグ数: $masterTags 個"
    }

    private fun runProbe() {
        tvStatus.text = "● PC 接続を確認中..."
        tvStatus.setTextColor(Color.parseColor("#93C5FD"))
        tvUrl.text = "接続先を確認しています..."
        btnProbe.isEnabled = false

        scope.launch {
            val diag = GenerationAgentClient.probe(context, "タグ復元接続確認")
            btnProbe.isEnabled = true
            val ok = diag.code == AgentConnectionClassifier.OK ||
                diag.code == AgentConnectionClassifier.SD_DOWN
            if (ok) {
                tvStatus.text = "● PC 接続 OK"
                tvStatus.setTextColor(Color.parseColor("#86EFAC"))
                tvUrl.text = "接続先: ${diag.target}"
            } else {
                tvStatus.text = "● PC 未接続 (${diag.code})"
                tvStatus.setTextColor(Color.parseColor("#FCA5A5"))
                tvUrl.text = "${diag.target}\n${diag.reason}"
            }
        }
    }

    private fun runRestore() {
        setUiMode(DialogUiMode.RUNNING, "PC との照合を開始しています...")
        layoutResult.visibility = View.GONE
        val rescueScope = if (cbAllTags.isChecked) {
            PcTagRescueScope.INCLUDE_ALL_PC_TAGS
        } else {
            PcTagRescueScope.MATCHED_IMAGES_ONLY
        }

        scope.launch {
            try {
                val report = PcTagRestoreManager.restoreAllFromPc(
                    context = context,
                    scope = rescueScope,
                    onProgress = { msg ->
                        scope.launch { tvProgressMsg.text = msg }
                    }
                )
                setUiMode(DialogUiMode.IDLE, "")
                refreshLocalSummary()
                onRestored()
                showSuccessReport(report)
            } catch (e: Exception) {
                setUiMode(DialogUiMode.IDLE, "")
                showErrorReport(e.message ?: "不明なエラーが発生しました")
            }
        }
    }

    private fun showSuccessReport(report: PcTagRestoreReport) {
        val modeLabel = if (report.strategy == PcResolveStrategy.BULK_ENDPOINT) {
            "高速一括照合"
        } else {
            "互換モード（日付フォルダ照合）"
        }
        layoutResult.setBackgroundColor(Color.parseColor("#17261E"))
        tvResultTitle.text = "復元が完了しました ($modeLabel)"
        tvResultTitle.setTextColor(Color.parseColor("#86EFAC"))
        tvResultBody.text = buildString {
            appendLine("照合した画像: ${report.checkedImages} 件")
            appendLine("PC 履歴と一致した画像: ${report.matchedImages} 件")
            appendLine("画像へ復元したタグ数: ${report.tagsRestoredToImages} 個")
            append("マスターへ救出した迷子タグ: ${report.rescuedMasterTags} 個")
        }
        layoutResult.visibility = View.VISIBLE
    }

    private fun showErrorReport(detail: String) {
        layoutResult.setBackgroundColor(Color.parseColor("#2B1A1A"))
        tvResultTitle.text = "復元エラー"
        tvResultTitle.setTextColor(Color.parseColor("#FCA5A5"))
        tvResultBody.text = detail
        layoutResult.visibility = View.VISIBLE
    }

    private fun setUiMode(mode: DialogUiMode, message: String) {
        val running = mode == DialogUiMode.RUNNING
        layoutProgress.visibility = if (running) View.VISIBLE else View.GONE
        tvProgressMsg.text = message
        btnRun.isEnabled = !running
        btnProbe.isEnabled = !running
        cbAllTags.isEnabled = !running
        dialog?.setCancelable(!running)
    }
}
