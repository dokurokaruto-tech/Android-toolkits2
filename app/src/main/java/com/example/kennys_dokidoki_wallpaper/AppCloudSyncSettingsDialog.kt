package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * アプリ全体（音楽・壁紙/全画像・タグ・チャット・日記）の Google Drive 連携と
 * 共通保存先ストレージを一元設定する総合設定ダイアログ。
 * 同期対象フォルダは手入力せず、専用エクスプローラー (DriveFolderPickerDialog) から選択する。
 */
internal object AppCloudSyncSettingsDialog {

    fun show(context: Context, onSaved: () -> Unit = {}) {
        PersistentSyncConfigStore.restoreIfNeeded(context)
        MusicLibraryStore.ensureLoaded(context)
        val (currentUrl, currentToken) = MusicLibraryStore.loadDriveSyncConfig(context)
        val initialFolder = MusicLibraryStore.snapshot.value.driveFolders.firstOrNull()
        var selectedFolderId: String? = initialFolder?.folderId
        var selectedFolderName: String? = initialFolder?.name

        val dp = context.resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * dp).toInt(), pad, 0)
        }

        val etUrl = EditText(context).apply {
            hint = "GAS Web App URL (https://script.google.com/...)"
            setSingleLine(true)
            setText(currentUrl)
        }
        val etToken = EditText(context).apply {
            hint = "Secret Token"
            setSingleLine(true)
            setText(currentToken)
        }

        val tvFolderLabel = TextView(context).apply {
            textSize = 12.5f
            setPadding(0, (12 * dp).toInt(), 0, (4 * dp).toInt())
        }
        fun refreshFolderLabel() {
            if (!selectedFolderId.isNullOrBlank()) {
                val name = selectedFolderName.orEmpty().ifBlank { "Google Drive" }
                tvFolderLabel.text = "● 音楽同期フォルダ: $name\n   ID: $selectedFolderId"
                tvFolderLabel.setTextColor(Color.parseColor("#86EFAC"))
            } else {
                tvFolderLabel.text = "● 音楽同期フォルダ: 未選択（下のボタンから Drive エクスプローラーで選択）"
                tvFolderLabel.setTextColor(Color.parseColor("#FCA5A5"))
            }
        }
        refreshFolderLabel()

        val btnPickFolder = MaterialButton(context).apply {
            text = "📁 Google Drive フォルダを選択（エクスプローラー）"
            setOnClickListener {
                val urlNow = etUrl.text?.toString().orEmpty().trim()
                val tokenNow = etToken.text?.toString().orEmpty().trim()
                DriveFolderPickerDialog.show(
                    context = context,
                    gasUrl = urlNow,
                    gasToken = tokenNow,
                    title = "音楽同期フォルダを選択"
                ) { folderId, folderName ->
                    selectedFolderId = folderId
                    selectedFolderName = folderName
                    refreshFolderLabel()
                    Toast.makeText(context, "フォルダを選択: $folderName", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val cbAutoBackup = CheckBox(context).apply {
            text = "自動クラウドバックアップを有効にする（音楽・壁紙・タグ・チャット・日記）"
            isChecked = DriveBackupSync.isAutoBackupEnabled(context)
            setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
        }

        val cbPersistConfig = CheckBox(context).apply {
            text = "Drive接続情報（URL・トークン・フォルダ・保存先）を共有ストレージにも保存する（再インストール後も自動復元）"
            isChecked = PersistentSyncConfigStore.isPersistEnabled(context)
            setPadding(0, (4 * dp).toInt(), 0, (8 * dp).toInt())
        }

        val btnStorage = MaterialButton(context).apply {
            fun updateStorageLabel() {
                val summary = PersistentStorageResolver.getStatusSummary(context)
                val modeName = when (summary.mode) {
                    StorageLocationMode.AUTO -> "自動検出"
                    StorageLocationMode.INTERNAL -> "内部ストレージ"
                    StorageLocationMode.SD_CARD -> "SDカード"
                }
                text = "💾 共通保存先ストレージ: $modeName"
            }
            updateStorageLabel()
            setOnClickListener {
                PersistentStorageResolver.showSettingsDialog(context) {
                    updateStorageLabel()
                    onSaved()
                }
            }
        }

        container.addView(etUrl)
        container.addView(etToken)
        container.addView(tvFolderLabel)
        container.addView(btnPickFolder)
        container.addView(cbAutoBackup)
        container.addView(cbPersistConfig)
        container.addView(btnStorage)

        MaterialAlertDialogBuilder(context)
            .setTitle("Google Drive & ストレージ総合設定")
            .setMessage("アプリ全体（音楽・壁紙・チャット・日記）の Google Drive 連携と共通保存先を設定します。")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val url = etUrl.text?.toString().orEmpty().trim()
                val token = etToken.text?.toString().orEmpty().trim()
                MusicLibraryStore.saveDriveSyncConfig(context, url, token)

                val fid = selectedFolderId
                if (!fid.isNullOrBlank()) {
                    MusicLibraryStore.saveDriveFolder(
                        context = context,
                        folderId = fid,
                        url = MusicDrivePolicy.folderShareUrl(fid),
                        name = selectedFolderName.orEmpty().ifBlank { "Google Drive" }
                    )
                }

                val autoMode = if (cbAutoBackup.isChecked) {
                    DriveAutoBackupMode.ENABLED
                } else {
                    DriveAutoBackupMode.DISABLED
                }
                DriveBackupSync.setAutoBackupMode(context, autoMode)
                PersistentSyncConfigStore.setPersistEnabled(context, cbPersistConfig.isChecked)

                if (url.isNotEmpty() && token.isNotEmpty() && cbAutoBackup.isChecked) {
                    DriveBackupSync.enableAndSyncAfterConfig(context)
                    Toast.makeText(context, "総合クラウド設定を保存しました", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(context, "設定を保存しました", Toast.LENGTH_SHORT).show()
                }
                onSaved()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }
}
