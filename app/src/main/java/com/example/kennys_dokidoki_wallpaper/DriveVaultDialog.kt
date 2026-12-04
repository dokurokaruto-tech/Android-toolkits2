package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class VaultLaunchMode {
    MANUAL,
    AUTO_START_BACKUP
}

/**
 * マイドライブ / My digital record / user data へのクラウド Vault 同期・完全復元を管理する専用 GUI。
 */
internal class DriveVaultDialog(
    private val context: Context,
    private val launchMode: VaultLaunchMode = VaultLaunchMode.MANUAL,
    private val onRestored: () -> Unit
) {

    private enum class VaultUiMode {
        IDLE,
        RUNNING
    }

    private enum class VaultResultTone {
        SUCCESS,
        ERROR
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var dialog: AlertDialog? = null

    private lateinit var tvLinkStatus: TextView
    private lateinit var tvStats: TextView
    private lateinit var cbAutoSync: CheckBox
    private lateinit var layoutProgress: View
    private lateinit var tvProgressMsg: TextView
    private lateinit var layoutResult: View
    private lateinit var tvResultTitle: TextView
    private lateinit var tvResultBody: TextView
    private lateinit var btnFullBackup: MaterialButton
    private lateinit var btnFullRestore: MaterialButton
    private lateinit var btnConfig: MaterialButton

    fun show() {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_drive_vault, null)
        tvLinkStatus = view.findViewById(R.id.tv_vault_link_status)
        tvStats = view.findViewById(R.id.tv_vault_stats)
        cbAutoSync = view.findViewById(R.id.cb_vault_auto_sync)
        layoutProgress = view.findViewById(R.id.layout_vault_progress)
        tvProgressMsg = view.findViewById(R.id.tv_vault_progress_msg)
        layoutResult = view.findViewById(R.id.layout_vault_result)
        tvResultTitle = view.findViewById(R.id.tv_vault_result_title)
        tvResultBody = view.findViewById(R.id.tv_vault_result_body)
        btnFullBackup = view.findViewById(R.id.btn_vault_full_backup)
        btnFullRestore = view.findViewById(R.id.btn_vault_full_restore)
        btnConfig = view.findViewById(R.id.btn_vault_config)

        refreshStatus()

        cbAutoSync.setOnClickListener {
            val mode = if (cbAutoSync.isChecked) DriveAutoBackupMode.ENABLED else DriveAutoBackupMode.DISABLED
            DriveBackupSync.setAutoBackupMode(context, mode)
            val label = if (mode == DriveAutoBackupMode.ENABLED) "ON" else "OFF"
            Toast.makeText(context, "自動クラウド保存を $label にしました", Toast.LENGTH_SHORT).show()
        }
        btnFullBackup.setOnClickListener { runFullBackup() }
        btnFullRestore.setOnClickListener { confirmFullRestore() }
        btnConfig.setOnClickListener {
            MusicTrackEditDialog.showDriveConfigDialog(context) {
                refreshStatus()
            }
        }

        val dlg = MaterialAlertDialogBuilder(context)
            .setTitle("Google Drive クラウド Vault")
            .setView(view)
            .setNegativeButton("閉じる", null)
            .create()
        dlg.setOnDismissListener { scope.cancel() }
        dialog = dlg
        dlg.show()

        if (launchMode == VaultLaunchMode.AUTO_START_BACKUP) {
            runFullBackup()
        }
    }

    private fun refreshStatus() {
        val summary = DriveBackupSync.getStatusSummary(context)
        if (summary.configured) {
            tvLinkStatus.text = "● Google Drive 連携済み"
            tvLinkStatus.setTextColor(Color.parseColor("#86EFAC"))
        } else {
            tvLinkStatus.text = "● 未設定（下の連携設定から GAS URL とトークンを登録してください）"
            tvLinkStatus.setTextColor(Color.parseColor("#FCA5A5"))
        }
        val lastText = if (summary.lastSyncedAtMs > 0L) {
            SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault()).format(Date(summary.lastSyncedAtMs))
        } else {
            "未実行"
        }
        val bgText = if (summary.backgroundSyncRunning) "（バックグラウンド画像同期中...）" else ""
        val missingImgNote = if (summary.missingImages > 0) "（端末に実体なし: ${summary.missingImages} 枚）" else ""
        val missingThumbNote = if (summary.missingThumbs > 0) "（実体なし: ${summary.missingThumbs} 枚）" else ""
        tvStats.text = buildString {
            appendLine("最終バックアップ: $lastText $bgText".trim())
            appendLine("クラウド退避済みイラスト: ${summary.syncedImages} / ${summary.totalImages} 枚$missingImgNote")
            appendLine("クラウド退避済みサムネ: ${summary.syncedThumbs} / ${summary.totalThumbs} 枚$missingThumbNote")
            append("日記: ${summary.totalDiaryEntries} 日分（写真退避: ${summary.syncedDiaryPhotos} / ${summary.totalDiaryPhotos} 枚）")
        }
        cbAutoSync.isChecked = summary.autoEnabled
    }

    private fun runFullBackup() {
        val summary = DriveBackupSync.getStatusSummary(context)
        if (!summary.configured) {
            MusicTrackEditDialog.showDriveConfigDialog(context) {
                refreshStatus()
                runFullBackup()
            }
            return
        }

        setUiMode(VaultUiMode.RUNNING, "クラウド Vault バックアップを開始しています...")
        layoutResult.visibility = View.GONE

        scope.launch {
            try {
                val report = DriveBackupSync.fullVaultBackupNow(context) { msg ->
                    scope.launch { tvProgressMsg.text = msg }
                }
                setUiMode(VaultUiMode.IDLE, "")
                refreshStatus()
                showResult(
                    title = "バックアップ完了",
                    body = buildString {
                        appendLine("保存スナップショット: ${report.snapshotFileName}")
                        appendLine("新規アップロードしたイラスト: ${report.uploadedImages} 枚")
                        appendLine("新規アップロードしたサムネ: ${report.uploadedThumbs} 枚")
                        appendLine("新規アップロードした日記写真: ${report.uploadedDiaryPhotos} 枚")
                        appendLine("既にクラウド保存済み（スキップ）: ${report.skippedAlreadyInCloud} 件")
                        if (report.failedMediaCount > 0) {
                            append("読み取り/送信スキップ: ${report.failedMediaCount} 件")
                        }
                    }.trim(),
                    tone = VaultResultTone.SUCCESS
                )
            } catch (e: Exception) {
                setUiMode(VaultUiMode.IDLE, "")
                showResult("バックアップ失敗", e.message ?: "不明なエラー", VaultResultTone.ERROR)
            }
        }
    }

    private fun confirmFullRestore() {
        MaterialAlertDialogBuilder(context)
            .setTitle("クラウドから完全復元")
            .setMessage("My digital record/user data の最新データで全タグ・画像・プロンプト・プリセット・チャット・音楽を復元し、端末にない画像本体もクラウドから自動ダウンロードしますか？")
            .setPositiveButton("復元する") { _, _ -> runFullRestore() }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun runFullRestore() {
        setUiMode(VaultUiMode.RUNNING, "クラウドから完全復元を実行中...")
        layoutResult.visibility = View.GONE

        scope.launch {
            try {
                val report = DriveBackupSync.fullVaultRestore(context) { msg ->
                    scope.launch { tvProgressMsg.text = msg }
                }
                setUiMode(VaultUiMode.IDLE, "")
                refreshStatus()
                if (report.metadataRestored) {
                    onRestored()
                    showResult(
                        title = "完全復元が完了しました",
                        body = buildString {
                            appendLine("全メタデータ（タグ・プロンプト・プリセット・チャット・日記・音楽）を復元しました")
                            appendLine("クラウドから復元したイラスト本体: ${report.downloadedImages} 枚")
                            appendLine("クラウドから復元したサムネイル本体: ${report.downloadedThumbs} 枚")
                            appendLine("クラウドから復元した日記写真: ${report.downloadedDiaryPhotos} 枚")
                            if (report.failedMediaCount > 0) {
                                append("取得できなかったメディア: ${report.failedMediaCount} 件")
                            }
                        }.trim(),
                        tone = VaultResultTone.SUCCESS
                    )
                } else {
                    showResult("復元失敗", "バックアップデータの読み込みに失敗しました。", VaultResultTone.ERROR)
                }
            } catch (e: Exception) {
                setUiMode(VaultUiMode.IDLE, "")
                showResult("復元エラー", e.message ?: "不明なエラー", VaultResultTone.ERROR)
            }
        }
    }

    private fun showResult(title: String, body: String, tone: VaultResultTone) {
        val isError = tone == VaultResultTone.ERROR
        layoutResult.setBackgroundColor(
            Color.parseColor(if (isError) "#2B1A1A" else "#17261E")
        )
        tvResultTitle.text = title
        tvResultTitle.setTextColor(
            Color.parseColor(if (isError) "#FCA5A5" else "#86EFAC")
        )
        tvResultBody.text = body
        layoutResult.visibility = View.VISIBLE
    }

    private fun setUiMode(mode: VaultUiMode, message: String) {
        val running = mode == VaultUiMode.RUNNING
        layoutProgress.visibility = if (running) View.VISIBLE else View.GONE
        tvProgressMsg.text = message
        btnFullBackup.isEnabled = !running
        btnFullRestore.isEnabled = !running
        btnConfig.isEnabled = !running
        cbAutoSync.isEnabled = !running
        dialog?.setCancelable(!running)
    }

    companion object {
        fun showStartupPromptIfNeeded(context: Context, onRestored: () -> Unit = {}) {
            if (!DriveBackupSync.consumeStartupPromptTicket()) {
                return
            }
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                val summary = DriveBackupSync.getStatusSummary(context)
                if (!summary.configured || summary.backgroundSyncRunning) {
                    return@launch
                }
                val pendingTotal = DriveBackupSync.pendingUploadCount(summary)
                if (pendingTotal <= 0) {
                    return@launch
                }

                val pendingImages = (summary.totalImages - summary.syncedImages).coerceAtLeast(0)
                val pendingThumbs = (summary.totalThumbs - summary.syncedThumbs).coerceAtLeast(0)
                val pendingDiary = (summary.totalDiaryPhotos - summary.syncedDiaryPhotos).coerceAtLeast(0)

                val msg = buildString {
                    appendLine("Google Drive (My digital record/user data) にまだアップロードされていないデータがあります。")
                    appendLine()
                    if (pendingImages > 0) {
                        appendLine("・未アップロードのイラスト: $pendingImages 枚")
                    }
                    if (pendingThumbs > 0) {
                        appendLine("・未アップロードのサムネイル: $pendingThumbs 枚")
                    }
                    if (pendingDiary > 0) {
                        appendLine("・未アップロードの日記写真: $pendingDiary 枚")
                    }
                    append("\nアップロードを開始しますか？")
                }

                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    val activity = context as? android.app.Activity
                    if (activity != null && (activity.isFinishing || activity.isDestroyed)) {
                        return@withContext
                    }
                    MaterialAlertDialogBuilder(context)
                        .setTitle("☁️ Google Drive 未同期データがあります")
                        .setMessage(msg)
                        .setPositiveButton("画面を見て開始") { _, _ ->
                            DriveVaultDialog(context, VaultLaunchMode.AUTO_START_BACKUP, onRestored).show()
                        }
                        .setNeutralButton("裏で開始") { _, _ ->
                            DriveBackupSync.startBackgroundMediaSyncNow(context)
                            Toast.makeText(
                                context,
                                "バックグラウンドで Google Drive へアップロードを開始しました",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        .setNegativeButton("あとで", null)
                        .show()
                }
            }
        }
    }
}
