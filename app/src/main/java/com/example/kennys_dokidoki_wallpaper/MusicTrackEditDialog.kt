package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.BitmapFactory
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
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

/**
 * 楽曲の曲名・アーティスト・アルバム・ジャケット画像を編集し、
 * 端末保存および Google Drive (GAS) 上書きを実行するダイアログ。
 */
internal class MusicTrackEditDialog(
    private val context: Context,
    private val track: MusicTrack,
    private val onPickImage: (onPicked: (ByteArray) -> Unit) -> Unit
) {

    private enum class SaveAction {
        LOCAL_ONLY,
        SAVE_AND_OVERWRITE_DRIVE
    }

    private enum class EditUiState {
        IDLE,
        BUSY
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pendingCoverBytes: ByteArray? = null
    private var dialog: AlertDialog? = null

    private lateinit var ivArt: ImageView
    private lateinit var ivPlaceholder: View
    private lateinit var etTitle: EditText
    private lateinit var etArtist: EditText
    private lateinit var etAlbum: EditText
    private lateinit var etTags: EditText
    private lateinit var tvAutoTags: TextView
    private lateinit var layoutBusy: View
    private lateinit var tvBusyMsg: TextView
    private lateinit var btnPickArt: MaterialButton
    private lateinit var btnSaveLocal: MaterialButton
    private lateinit var btnSaveDrive: MaterialButton
    private lateinit var btnDriveConfig: View

    fun show() {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_music_track_edit, null)
        ivArt = view.findViewById(R.id.iv_edit_track_art)
        ivPlaceholder = view.findViewById(R.id.iv_edit_track_placeholder)
        etTitle = view.findViewById(R.id.et_edit_track_title)
        etArtist = view.findViewById(R.id.et_edit_track_artist)
        etAlbum = view.findViewById(R.id.et_edit_track_album)
        etTags = view.findViewById(R.id.et_edit_track_tags)
        tvAutoTags = view.findViewById(R.id.tv_edit_auto_tags)
        layoutBusy = view.findViewById(R.id.layout_edit_busy)
        tvBusyMsg = view.findViewById(R.id.tv_edit_busy_msg)
        btnPickArt = view.findViewById(R.id.btn_edit_pick_art)
        btnSaveLocal = view.findViewById(R.id.btn_edit_save_local)
        btnSaveDrive = view.findViewById(R.id.btn_edit_save_drive)
        btnDriveConfig = view.findViewById(R.id.btn_edit_drive_config)

        etTitle.setText(track.title)
        etArtist.setText(track.artist)
        etAlbum.setText(track.album)
        etTags.setText(track.tags.joinToString(", "))
        val autoTags = track.autoTags()
        tvAutoTags.text = if (autoTags.isNotEmpty()) {
            "Auto tags: " + autoTags.joinToString(" ") { "#$it" }
        } else {
            "Auto tags: None"
        }
        MusicArtworkBinder.bind(ivArt, ivPlaceholder, track.artPath, track.thumbPath)

        val hasDriveId = !track.driveFileId.isNullOrBlank()
        btnSaveDrive.isEnabled = hasDriveId
        if (!hasDriveId) {
            btnSaveDrive.text = "Not linked to Google Drive"
        }

        btnPickArt.setOnClickListener {
            onPickImage { bytes ->
                pendingCoverBytes = bytes
                showPreviewBytes(bytes)
            }
        }
        btnSaveLocal.setOnClickListener {
            executeSave(SaveAction.LOCAL_ONLY)
        }
        btnSaveDrive.setOnClickListener {
            val (url, token) = MusicLibraryStore.loadDriveSyncConfig(context)
            if (url.isBlank() || token.isBlank()) {
                showDriveConfigDialog(context) {
                    executeSave(SaveAction.SAVE_AND_OVERWRITE_DRIVE)
                }
                return@setOnClickListener
            }
            executeSave(SaveAction.SAVE_AND_OVERWRITE_DRIVE)
        }
        btnDriveConfig.setOnClickListener {
            showDriveConfigDialog(context)
        }

        val dlg = MaterialAlertDialogBuilder(context)
            .setTitle("Edit Song Info & Artwork")
            .setView(view)
            .setNegativeButton("Close", null)
            .create()
        dlg.setOnDismissListener { scope.cancel() }
        dialog = dlg
        dlg.show()
    }

    private fun showPreviewBytes(bytes: ByteArray) {
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        ivPlaceholder.visibility = View.GONE
        ivArt.visibility = View.VISIBLE
        ivArt.setImageBitmap(bitmap)
    }

    private fun executeSave(action: SaveAction) {
        val title = etTitle.text?.toString().orEmpty().trim()
        val artist = etArtist.text?.toString().orEmpty().trim()
        val album = etAlbum.text?.toString().orEmpty().trim()
        val customTags = etTags.text?.toString().orEmpty()
            .split(',', '、', '\n')
            .map { it.trim().removePrefix("#").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (title.isEmpty()) {
            Toast.makeText(context, "Enter a song title", Toast.LENGTH_SHORT).show()
            return
        }

        setUiState(EditUiState.BUSY, "Saving to device...")
        scope.launch {
            try {
                val result = MusicTrackEditor.saveEdits(
                    context = context,
                    track = track,
                    newTitle = title,
                    newArtist = artist,
                    newAlbum = album,
                    newCoverRawBytes = pendingCoverBytes
                )
                MusicLibraryStore.updateTrackTags(context, result.track.id, customTags)
                if (action == SaveAction.LOCAL_ONLY) {
                    val msg = if (result.embeddedInAudio) {
                        "Saved to audio file & library"
                    } else {
                        "Saved to library"
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    dialog?.dismiss()
                    return@launch
                }

                setUiState(EditUiState.BUSY, "Uploading to Google Drive...")
                val remoteName = MusicTrackEditor.overwriteOnDrive(context, result.track)
                Toast.makeText(context, "Updated on Drive: $remoteName", Toast.LENGTH_LONG).show()
                dialog?.dismiss()
            } catch (e: Exception) {
                setUiState(EditUiState.IDLE, "")
                Toast.makeText(context, e.message ?: "Failed to save", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setUiState(state: EditUiState, message: String) {
        val busy = state == EditUiState.BUSY
        layoutBusy.visibility = if (busy) View.VISIBLE else View.GONE
        tvBusyMsg.text = message
        btnPickArt.isEnabled = !busy
        btnSaveLocal.isEnabled = !busy
        btnSaveDrive.isEnabled = !busy && !track.driveFileId.isNullOrBlank()
        btnDriveConfig.isEnabled = !busy
        dialog?.setCancelable(!busy)
    }

    companion object {
        fun showDriveConfigDialog(context: Context, onSaved: () -> Unit = {}) {
            MusicLibraryStore.ensureLoaded(context)
            val (currentUrl, currentToken) = MusicLibraryStore.loadDriveSyncConfig(context)
            val currentFolder = MusicLibraryStore.snapshot.value.driveFolders.firstOrNull()
            val dp = context.resources.displayMetrics.density
            val pad = (18 * dp).toInt()
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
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
            val etFolder = EditText(context).apply {
                hint = "Music Drive Folder URL or Folder ID"
                setSingleLine(true)
                setText(currentFolder?.url.orEmpty())
            }
            val tvFolderStatus = TextView(context).apply {
                textSize = 12f
                setPadding(0, (4 * dp).toInt(), 0, (8 * dp).toInt())
                text = if (currentFolder != null) {
                    "現在の音楽同期フォルダ: ${currentFolder.name} (${currentFolder.folderId})"
                } else {
                    "音楽同期フォルダ未登録: Drive フォルダの共有URLまたはIDを入力してください"
                }
            }
            val btnStorage = MaterialButton(context).apply {
                text = "保存先ストレージ設定 (${PersistentStorageResolver.getMode(context).name})"
                setOnClickListener {
                    PersistentStorageResolver.showSettingsDialog(context) {
                        text = "保存先ストレージ設定 (${PersistentStorageResolver.getMode(context).name})"
                    }
                }
            }
            container.addView(etUrl)
            container.addView(etToken)
            container.addView(etFolder)
            container.addView(tvFolderStatus)
            container.addView(btnStorage)

            MaterialAlertDialogBuilder(context)
                .setTitle("Drive Sync Settings (GAS)")
                .setMessage("GAS Web App URL・トークンと、音楽同期対象の Google Drive フォルダを設定します。")
                .setView(container)
                .setPositiveButton("Save") { _, _ ->
                    val url = etUrl.text?.toString().orEmpty().trim()
                    val token = etToken.text?.toString().orEmpty().trim()
                    val folderRaw = etFolder.text?.toString().orEmpty().trim()
                    MusicLibraryStore.saveDriveSyncConfig(context, url, token)

                    if (folderRaw.isNotEmpty()) {
                        val folderId = MusicDrivePolicy.extractFolderId(folderRaw)
                        if (folderId != null) {
                            val folderName = if (currentFolder?.folderId == folderId) {
                                currentFolder.name
                            } else {
                                "Google Drive"
                            }
                            MusicLibraryStore.saveDriveFolder(
                                context = context,
                                folderId = folderId,
                                url = MusicDrivePolicy.folderShareUrl(folderId),
                                name = folderName
                            )
                        } else {
                            Toast.makeText(
                                context,
                                "Drive フォルダ URL/ID の形式が不正です（URL とトークンのみ保存）",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }

                    if (url.isNotEmpty() && token.isNotEmpty()) {
                        DriveBackupSync.enableAndSyncAfterConfig(context)
                        Toast.makeText(context, "Drive sync saved & auto-backup enabled", Toast.LENGTH_LONG).show()
                        onSaved()
                    } else {
                        Toast.makeText(context, "Drive sync settings saved", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }
}
