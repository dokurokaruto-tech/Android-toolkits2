package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Google Drive 公開フォルダ（および単体リンク）を読み込み、
 * 個別・複数選択・全曲ダウンロードを行うフルスクリーンダイアログ。
 */
internal class MusicDriveDialog(
    private val context: Context,
    private val initialFolderId: String? = null,
    private val onPlayTrack: (MusicTrack) -> Unit,
    private val onRequestLocalAudio: () -> Unit
) {

    private val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val folderStack = ArrayDeque<Pair<String, String>>()
    private val selectedIds = LinkedHashSet<String>()

    private var currentListing: DriveFolderListing? = null
    private var fetchJob: Job? = null
    private var dialog: Dialog? = null

    private lateinit var etUrl: EditText
    private lateinit var savedSection: View
    private lateinit var breadcrumbBar: View
    private lateinit var btnParent: View
    private lateinit var tvFolderName: TextView
    private lateinit var tvFolderCount: TextView
    private lateinit var actionsBar: View
    private lateinit var cbSelectAll: CheckBox
    private lateinit var cbSyncPlaylist: CheckBox
    private lateinit var btnDlSelected: MaterialButton
    private lateinit var btnDlAll: MaterialButton
    private lateinit var progressPanel: View
    private lateinit var tvProgressMsg: TextView
    private lateinit var progressDl: ProgressBar
    private lateinit var progressLoading: ProgressBar
    private lateinit var tvStatus: TextView

    private lateinit var entryAdapter: MusicDriveEntryAdapter
    private lateinit var savedAdapter: MusicSavedDriveAdapter

    fun show() {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_music_drive_import, null)
        val dlg = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dlg.setContentView(view)
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.setOnDismissListener { dialogScope.cancel() }
        dialog = dlg

        bindViews(view, dlg)
        observeState()
        dlg.show()

        if (!initialFolderId.isNullOrBlank()) {
            etUrl.setText(MusicDrivePolicy.folderShareUrl(initialFolderId))
            loadFolder(initialFolderId, pushHistory = false, saveAsRoot = true)
        }
    }

    private fun bindViews(view: View, dlg: Dialog) {
        val root = view.findViewById<View>(R.id.drive_dialog_root)
        val baseTop = root.paddingTop
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, baseTop + bars.top, v.paddingRight, baseBottom + bars.bottom)
            insets
        }

        etUrl = view.findViewById(R.id.et_drive_url)
        savedSection = view.findViewById(R.id.layout_saved_drive_section)
        breadcrumbBar = view.findViewById(R.id.layout_drive_breadcrumb)
        btnParent = view.findViewById(R.id.btn_drive_parent)
        tvFolderName = view.findViewById(R.id.tv_drive_folder_name)
        tvFolderCount = view.findViewById(R.id.tv_drive_folder_count)
        actionsBar = view.findViewById(R.id.layout_drive_actions)
        cbSelectAll = view.findViewById(R.id.cb_drive_select_all)
        cbSyncPlaylist = view.findViewById(R.id.cb_drive_sync_playlist)
        btnDlSelected = view.findViewById(R.id.btn_drive_dl_selected)
        btnDlAll = view.findViewById(R.id.btn_drive_dl_all)
        progressPanel = view.findViewById(R.id.layout_drive_progress)
        tvProgressMsg = view.findViewById(R.id.tv_drive_progress_msg)
        progressDl = view.findViewById(R.id.progress_drive_dl)
        progressLoading = view.findViewById(R.id.progress_drive_loading)
        tvStatus = view.findViewById(R.id.tv_drive_status)

        val btnClose = view.findViewById<ImageButton>(R.id.btn_drive_close)
        val btnLoad = view.findViewById<MaterialButton>(R.id.btn_drive_load)
        val btnCancelDl = view.findViewById<View>(R.id.btn_drive_cancel_dl)
        val btnLocalAudio = view.findViewById<MaterialButton>(R.id.btn_import_local_audio)
        val rvEntries = view.findViewById<RecyclerView>(R.id.recycler_drive_entries)
        val rvSaved = view.findViewById<RecyclerView>(R.id.recycler_saved_drive_folders)

        entryAdapter = MusicDriveEntryAdapter(
            onFolderOpen = { folder -> openSubfolder(folder) },
            onToggleSelect = { entry -> toggleSelection(entry.id) },
            onDownloadOne = { entry -> downloadItems(listOf(entry)) },
            onPlayLocal = { track ->
                onPlayTrack(track)
                dlg.dismiss()
            }
        )
        rvEntries.layoutManager = LinearLayoutManager(context)
        rvEntries.adapter = entryAdapter

        savedAdapter = MusicSavedDriveAdapter(
            onOpen = { source ->
                etUrl.setText(source.url)
                folderStack.clear()
                loadFolder(source.folderId, pushHistory = false, saveAsRoot = true)
            },
            onDelete = { source ->
                MusicLibraryStore.removeDriveFolder(context, source.folderId)
            }
        )
        rvSaved.layoutManager = LinearLayoutManager(context)
        rvSaved.adapter = savedAdapter

        btnClose.setOnClickListener { dlg.dismiss() }
        btnLoad.setOnClickListener { loadFromInput() }
        etUrl.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                loadFromInput()
                true
            } else {
                false
            }
        }
        btnParent.setOnClickListener { navigateParent() }
        cbSelectAll.setOnClickListener { toggleSelectAll() }
        btnDlSelected.setOnClickListener { downloadSelected() }
        btnDlAll.setOnClickListener { downloadAll() }
        btnCancelDl.setOnClickListener { MusicDownloadManager.cancelDownloads() }
        btnLocalAudio.setOnClickListener {
            dlg.dismiss()
            onRequestLocalAudio()
        }
    }

    private fun observeState() {
        dialogScope.launch {
            combine(MusicLibraryStore.snapshot, MusicDownloadManager.state) { snap, dl ->
                snap to dl
            }.collect { (snap, dl) ->
                savedAdapter.submit(snap.driveFolders)
                savedSection.visibility = if (currentListing == null && snap.driveFolders.isNotEmpty()) {
                    View.VISIBLE
                } else {
                    View.GONE
                }

                progressPanel.visibility = if (dl.active) View.VISIBLE else View.GONE
                if (dl.active) {
                    tvProgressMsg.text = dl.statusMessage
                    val overall = if (dl.totalCount > 0) {
                        ((dl.completedCount * 100) + dl.currentPercent) / dl.totalCount
                    } else {
                        dl.currentPercent
                    }
                    progressDl.progress = overall.coerceIn(0, 100)
                }

                renderEntries(snap, dl)
            }
        }
    }

    private fun loadFromInput() {
        val raw = etUrl.text?.toString().orEmpty().trim()
        if (raw.isEmpty()) {
            Toast.makeText(context, "Google Drive の URL を入力してください", Toast.LENGTH_SHORT).show()
            return
        }

        val folderId = MusicDrivePolicy.extractFolderId(raw)
        if (folderId != null) {
            folderStack.clear()
            loadFolder(folderId, pushHistory = false, saveAsRoot = true)
            return
        }

        val fileId = MusicDrivePolicy.extractFileId(raw)
        if (fileId != null) {
            val singleEntry = DriveRemoteEntry(
                id = fileId,
                name = "drive_$fileId.mp3",
                kind = DriveEntryKind.AUDIO
            )
            currentListing = DriveFolderListing(
                folderId = fileId,
                folderName = "Google Drive 単体ファイル",
                entries = listOf(singleEntry)
            )
            selectedIds.clear()
            selectedIds.add(fileId)
            tvStatus.text = "単体ファイルリンクを検出しました。ダウンロードを押してください。"
            renderEntries(MusicLibraryStore.snapshot.value, MusicDownloadManager.state.value)
            return
        }

        tvStatus.text = "有効な Google Drive フォルダURLではありません。"
    }

    private fun openSubfolder(folder: DriveRemoteEntry) {
        val current = currentListing
        if (current != null) {
            folderStack.addLast(current.folderId to current.folderName)
        }
        loadFolder(folder.id, pushHistory = true, saveAsRoot = false)
    }

    private fun navigateParent() {
        if (folderStack.isEmpty()) {
            return
        }
        val (parentId, _) = folderStack.removeLast()
        loadFolder(parentId, pushHistory = false, saveAsRoot = false)
    }

    private fun loadFolder(folderId: String, pushHistory: Boolean, saveAsRoot: Boolean) {
        fetchJob?.cancel()
        progressLoading.visibility = View.VISIBLE
        tvStatus.text = "Google Drive フォルダを読み込み中..."
        selectedIds.clear()

        fetchJob = dialogScope.launch {
            try {
                val listing = GoogleDriveClient.fetchFolderListing(folderId)
                currentListing = listing
                if (saveAsRoot) {
                    val shareUrl = etUrl.text?.toString().orEmpty().trim()
                        .ifEmpty { MusicDrivePolicy.folderShareUrl(folderId) }
                    MusicLibraryStore.saveDriveFolder(context, folderId, shareUrl, listing.folderName)
                }

                val audioCount = listing.audioEntries().size
                val subCount = listing.folderEntries().size
                tvStatus.text = if (audioCount == 0 && subCount == 0) {
                    "このフォルダには対応する音声ファイルが見つかりませんでした（mp3 / m4a / flac / wav / ogg / opus）。"
                } else {
                    "曲を選択して「選択をダウンロード」、または「すべてダウンロード」で取り込めます。"
                }
            } catch (e: Exception) {
                if (pushHistory && folderStack.isNotEmpty()) {
                    folderStack.removeLast()
                }
                tvStatus.text = e.message ?: "フォルダの読み込みに失敗しました。"
            } finally {
                progressLoading.visibility = View.GONE
                renderEntries(MusicLibraryStore.snapshot.value, MusicDownloadManager.state.value)
            }
        }
    }

    private fun renderEntries(snap: MusicLibrarySnapshot, dl: MusicDownloadState) {
        val listing = currentListing
        if (listing == null) {
            breadcrumbBar.visibility = View.GONE
            actionsBar.visibility = View.GONE
            entryAdapter.submit(emptyList(), emptySet(), emptyMap(), null, 0)
            return
        }

        savedSection.visibility = View.GONE
        breadcrumbBar.visibility = View.VISIBLE
        btnParent.visibility = if (folderStack.isNotEmpty()) View.VISIBLE else View.GONE
        tvFolderName.text = listing.folderName

        val folders = listing.folderEntries()
        val audios = listing.audioEntries()
        val displayItems = folders + audios
        tvFolderCount.text = "${audios.size}曲 / ${folders.size}フォルダ"
        actionsBar.visibility = if (audios.isNotEmpty()) View.VISIBLE else View.GONE

        val downloadedByDrive = snap.tracks
            .filter { !it.driveFileId.isNullOrBlank() }
            .associateBy { it.driveFileId!! }

        val validAudioIds = audios.mapTo(mutableSetOf()) { it.id }
        selectedIds.retainAll(validAudioIds)
        cbSelectAll.isChecked = audios.isNotEmpty() && selectedIds.size == audios.size
        btnDlSelected.text = if (selectedIds.isEmpty()) {
            context.getString(R.string.music_drive_download_selected)
        } else {
            "選択をDL (${selectedIds.size})"
        }
        btnDlSelected.isEnabled = selectedIds.isNotEmpty() && !dl.active
        btnDlAll.isEnabled = audios.isNotEmpty() && !dl.active

        entryAdapter.submit(
            newEntries = displayItems,
            newSelected = selectedIds.toSet(),
            downloaded = downloadedByDrive,
            downloadingId = if (dl.active) dl.currentFileId else null,
            downloadingPercent = dl.currentPercent
        )
    }

    private fun toggleSelection(entryId: String) {
        if (!selectedIds.add(entryId)) {
            selectedIds.remove(entryId)
        }
        renderEntries(MusicLibraryStore.snapshot.value, MusicDownloadManager.state.value)
    }

    private fun toggleSelectAll() {
        val audios = currentListing?.audioEntries().orEmpty()
        if (cbSelectAll.isChecked) {
            audios.forEach { selectedIds.add(it.id) }
        } else {
            selectedIds.clear()
        }
        renderEntries(MusicLibraryStore.snapshot.value, MusicDownloadManager.state.value)
    }

    private fun downloadSelected() {
        val listing = currentListing ?: return
        val targets = listing.audioEntries().filter { it.id in selectedIds }
        downloadItems(targets)
    }

    private fun downloadAll() {
        val listing = currentListing ?: return
        val allAudios = listing.audioEntries()
        val remaining = allAudios.filter { MusicLibraryStore.findTrackByDriveId(it.id) == null }
        val targets = if (remaining.isNotEmpty()) remaining else allAudios
        downloadItems(targets)
    }

    private fun downloadItems(targets: List<DriveRemoteEntry>) {
        val listing = currentListing ?: return
        if (targets.isEmpty()) {
            Toast.makeText(context, "ダウンロード対象の曲がありません", Toast.LENGTH_SHORT).show()
            return
        }
        MusicDownloadManager.downloadEntries(
            context = context,
            folderId = listing.folderId,
            folderName = listing.folderName,
            entries = targets,
            syncPlaylist = cbSyncPlaylist.isChecked,
            coverEntry = listing.coverEntry()
        ) { downloaded, failed ->
            dialogScope.launch {
                val msg = if (failed == 0) {
                    "${downloaded}曲を取り込みました"
                } else {
                    "${downloaded}曲完了 / ${failed}曲失敗"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
