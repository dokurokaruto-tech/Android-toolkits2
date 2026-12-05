package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Apple製品風のミニマルな自動同期インポート画面。
 *
 * 開いた瞬間に登録済み Google Drive フォルダを自動スキャンし、
 * 端末にまだ入っていない楽曲だけをジャケット付き2列カードで提示、
 * ワンタップですべて自動取り込みする。
 */
internal class MusicSmartImportDialog(
    private val context: Context,
    private val initialFolderId: String? = null,
    private val onRequestLocalAudio: () -> Unit
) {

    private companion object {
        const val GRID_COLUMNS = 2
    }

    private enum class SmartUiState {
        SCANNING,
        EMPTY_OR_UP_TO_DATE,
        MISSING_FOUND
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var scanJob: Job? = null
    private var thumbFetchJob: Job? = null
    private var dialog: Dialog? = null
    private var missingTracks: List<MissingRemoteTrack> = emptyList()
    private var totalRemoteAudioCount: Int = 0
    private val remoteThumbMap = HashMap<String, String>()

    private lateinit var stateScanning: View
    private lateinit var tvScanMsg: TextView
    private lateinit var stateEmpty: View
    private lateinit var tvEmptyIcon: TextView
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptySub: TextView
    private lateinit var btnRescan: MaterialButton
    private lateinit var stateFound: View
    private lateinit var tvFoundTitle: TextView
    private lateinit var tvFoundSub: TextView
    private lateinit var layoutDlProgress: View
    private lateinit var tvDlMsg: TextView
    private lateinit var progressDl: ProgressBar
    private lateinit var btnAddAll: MaterialButton
    private lateinit var adapter: MusicSmartImportAdapter

    fun show() {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_music_smart_import, null)
        val dlg = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dlg.setContentView(view)
        dlg.setOnDismissListener {
            scanJob?.cancel()
            thumbFetchJob?.cancel()
            scope.cancel()
        }
        dialog = dlg

        bindViews(view, dlg)
        observeDownloads()
        dlg.show()
        startAutoScan()
    }

    private fun bindViews(view: View, dlg: Dialog) {
        val root = view.findViewById<View>(R.id.smart_import_root)
        val baseTop = root.paddingTop
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, baseTop + bars.top, v.paddingRight, baseBottom + bars.bottom)
            insets
        }

        stateScanning = view.findViewById(R.id.state_smart_scanning)
        tvScanMsg = view.findViewById(R.id.tv_smart_scan_msg)
        stateEmpty = view.findViewById(R.id.state_smart_empty)
        tvEmptyIcon = view.findViewById(R.id.tv_smart_empty_icon)
        tvEmptyTitle = view.findViewById(R.id.tv_smart_empty_title)
        tvEmptySub = view.findViewById(R.id.tv_smart_empty_sub)
        btnRescan = view.findViewById(R.id.btn_smart_rescan)
        stateFound = view.findViewById(R.id.state_smart_found)
        tvFoundTitle = view.findViewById(R.id.tv_smart_found_title)
        tvFoundSub = view.findViewById(R.id.tv_smart_found_sub)
        layoutDlProgress = view.findViewById(R.id.layout_smart_dl_progress)
        tvDlMsg = view.findViewById(R.id.tv_smart_dl_msg)
        progressDl = view.findViewById(R.id.progress_smart_dl)
        btnAddAll = view.findViewById(R.id.btn_smart_add_all)

        adapter = MusicSmartImportAdapter { item -> downloadGroup(listOf(item)) }
        view.findViewById<RecyclerView>(R.id.recycler_smart_missing).apply {
            layoutManager = GridLayoutManager(context, GRID_COLUMNS)
            adapter = this@MusicSmartImportDialog.adapter
        }

        view.findViewById<View>(R.id.btn_smart_import_close).setOnClickListener { dlg.dismiss() }
        btnRescan.setOnClickListener { startAutoScan() }
        btnAddAll.setOnClickListener { downloadAllMissing() }
        view.findViewById<View>(R.id.btn_smart_cancel_dl).setOnClickListener {
            MusicDownloadManager.cancelDownloads()
        }
        view.findViewById<View>(R.id.btn_smart_add_folder).setOnClickListener {
            showAddDriveFolderDialog()
        }
        view.findViewById<View>(R.id.btn_smart_local_files).setOnClickListener {
            dlg.dismiss()
            onRequestLocalAudio()
        }
    }

    private fun observeDownloads() {
        scope.launch {
            combine(MusicLibraryStore.snapshot, MusicDownloadManager.state) { snap, dl ->
                snap to dl
            }.collect { (snap, dl) ->
                val byDriveId = snap.tracks
                    .filter { !it.driveFileId.isNullOrBlank() && File(it.localPath).isFile }
                    .associateBy { it.driveFileId!! }

                layoutDlProgress.visibility = if (dl.active) View.VISIBLE else View.GONE
                if (dl.active) {
                    tvDlMsg.text = dl.statusMessage
                    val overall = if (dl.totalCount > 0) {
                        ((dl.completedCount * 100) + dl.currentPercent) / dl.totalCount
                    } else {
                        dl.currentPercent
                    }
                    progressDl.progress = overall.coerceIn(0, 100)
                }

                if (missingTracks.isNotEmpty()) {
                    val remaining = missingTracks.count { it.entry.id !in byDriveId }
                    adapter.submit(missingTracks, if (dl.active) dl.activeFileIds else emptySet(), byDriveId)
                    btnAddAll.isEnabled = !dl.active && remaining > 0
                    btnAddAll.text = when {
                        dl.active -> "Adding..."
                        remaining == 0 -> "✓ All Added"
                        else -> "Add All ($remaining)"
                    }
                }
            }
        }
    }

    private fun startAutoScan() {
        scanJob?.cancel()
        MusicLibraryStore.ensureLoaded(context)
        val savedFolders = MusicLibraryStore.snapshot.value.driveFolders
        val targetIds = buildList {
            if (!initialFolderId.isNullOrBlank()) {
                add(initialFolderId)
            } else {
                savedFolders.forEach { add(it.folderId) }
            }
        }.distinct()

        if (targetIds.isEmpty()) {
            showNoFolderState()
            return
        }

        setUiState(SmartUiState.SCANNING)
        tvScanMsg.text = "Checking cloud library..."
        missingTracks = emptyList()
        totalRemoteAudioCount = 0

        scanJob = scope.launch {
            try {
                val (foundMissing, totalRemote) = withContext(Dispatchers.IO) {
                    scanFoldersForMissing(targetIds)
                }
                missingTracks = foundMissing
                totalRemoteAudioCount = totalRemote

                if (foundMissing.isEmpty()) {
                    showUpToDateState(totalRemote)
                } else {
                    showMissingState(foundMissing)
                }
            } catch (_: CancellationException) {
                Unit
            } catch (e: Exception) {
                showErrorState(e.message ?: "Failed to check cloud library")
            }
        }
    }

    private suspend fun scanFoldersForMissing(
        rootFolderIds: List<String>
    ): Pair<List<MissingRemoteTrack>, Int> {
        val snap = MusicLibraryStore.snapshot.value
        val existingIds = snap.tracks
            .filter { File(it.localPath).isFile }
            .mapNotNull { it.driveFileId }
            .toHashSet()
        val existingTitles = snap.tracks
            .filter { File(it.localPath).isFile }
            .map { normalizeName(it.title) }
            .toHashSet()

        val missing = mutableListOf<MissingRemoteTrack>()
        var totalRemote = 0

        for (folderId in rootFolderIds) {
            val listing = GoogleDriveClient.fetchFolderListing(folderId)
            val savedSource = snap.driveFolders.firstOrNull { it.folderId == folderId }
            MusicLibraryStore.saveDriveFolder(
                context,
                folderId,
                savedSource?.url ?: MusicDrivePolicy.folderShareUrl(folderId),
                listing.folderName
            )
            totalRemote += collectMissingFromListing(listing, existingIds, existingTitles, missing)

            // 1階層下のサブフォルダも自動でチェックする
            for (sub in listing.folderEntries()) {
                val subListing = runCatching { GoogleDriveClient.fetchFolderListing(sub.id) }.getOrNull() ?: continue
                totalRemote += collectMissingFromListing(subListing, existingIds, existingTitles, missing)
            }
        }
        return missing to totalRemote
    }

    private suspend fun collectMissingFromListing(
        listing: DriveFolderListing,
        existingIds: Set<String>,
        existingTitles: Set<String>,
        outMissing: MutableList<MissingRemoteTrack>
    ): Int {
        val audios = listing.audioEntries()
        if (audios.isEmpty()) {
            return 0
        }
        val cover = listing.coverEntry()
        val coverLocalPath = resolveFolderCover(listing.folderId, cover)

        for (entry in audios) {
            if (entry.id in existingIds) {
                continue
            }
            val cleanBase = normalizeName(stripExtension(entry.name))
            if (cleanBase.isNotEmpty() && cleanBase in existingTitles) {
                continue
            }
            outMissing.add(
                MissingRemoteTrack(
                    folderId = listing.folderId,
                    folderName = listing.folderName,
                    entry = entry,
                    coverEntry = cover,
                    folderCoverLocalPath = coverLocalPath
                )
            )
        }
        return audios.size
    }

    private suspend fun resolveFolderCover(folderId: String, coverEntry: DriveRemoteEntry?): String? {
        if (coverEntry == null) {
            return null
        }
        val file = MusicLibraryStore.artFileFor(context, "folder_$folderId")
        if (file.isFile && file.length() > 0L) {
            return file.absolutePath
        }
        return runCatching {
            GoogleDriveClient.downloadFile(coverEntry.id, file)
            file.absolutePath
        }.getOrNull()
    }

    private fun downloadAllMissing() {
        val snap = MusicLibraryStore.snapshot.value
        val existingIds = snap.tracks.mapNotNull { it.driveFileId }.toSet()
        val remaining = missingTracks.filterNot { it.entry.id in existingIds }
        if (remaining.isEmpty()) {
            return
        }
        downloadGroup(remaining)
    }

    private fun downloadGroup(targets: List<MissingRemoteTrack>) {
        val grouped = targets.groupBy { it.folderId }
        val firstGroup = grouped.entries.firstOrNull() ?: return
        val folderItems = firstGroup.value
        val sample = folderItems.first()
        val rest = targets.filterNot { it.folderId == firstGroup.key }

        MusicDownloadManager.downloadEntries(
            context = context,
            folderId = sample.folderId,
            folderName = sample.folderName,
            entries = folderItems.map { it.entry },
            syncPlaylist = false,
            coverEntry = sample.coverEntry
        ) { _, _ ->
            if (rest.isNotEmpty()) {
                scope.launch { downloadGroup(rest) }
            }
        }
    }

    private fun showAddDriveFolderDialog() {
        val input = EditText(context).apply {
            hint = "https://drive.google.com/drive/folders/..."
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("Add Google Drive Folder")
            .setMessage("Paste a shared folder link to automatically detect new songs.")
            .setView(input)
            .setPositiveButton("Add & Check") { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                val folderId = MusicDrivePolicy.extractFolderId(raw)
                if (folderId == null) {
                    Toast.makeText(context, "Enter a valid Google Drive folder URL", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                MusicLibraryStore.saveDriveFolder(context, folderId, raw, "Google Drive")
                startAutoScan()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showNoFolderState() {
        setUiState(SmartUiState.EMPTY_OR_UP_TO_DATE)
        tvEmptyIcon.text = "☁"
        tvEmptyIcon.setTextColor(Color.parseColor("#D0BCFF"))
        tvEmptyTitle.text = "Connect Cloud Folder"
        tvEmptySub.text = "Add a Google Drive folder link once, and new songs will appear here automatically."
        btnRescan.text = "Add Drive Folder"
        btnRescan.setOnClickListener { showAddDriveFolderDialog() }
    }

    private fun showUpToDateState(totalRemote: Int) {
        setUiState(SmartUiState.EMPTY_OR_UP_TO_DATE)
        tvEmptyIcon.text = "✓"
        tvEmptyIcon.setTextColor(Color.parseColor("#86EFAC"))
        tvEmptyTitle.text = "Up to Date"
        tvEmptySub.text = "All $totalRemote cloud songs are already in your library."
        btnRescan.text = "Check Again"
        btnRescan.setOnClickListener { startAutoScan() }
    }

    private fun showErrorState(message: String) {
        setUiState(SmartUiState.EMPTY_OR_UP_TO_DATE)
        tvEmptyIcon.text = "!"
        tvEmptyIcon.setTextColor(Color.parseColor("#FCA5A5"))
        tvEmptyTitle.text = "Unable to Check"
        tvEmptySub.text = message
        btnRescan.text = "Retry"
        btnRescan.setOnClickListener { startAutoScan() }
    }

    private fun showMissingState(found: List<MissingRemoteTrack>) {
        setUiState(SmartUiState.MISSING_FOUND)
        tvFoundTitle.text = "${found.size} New Songs"
        tvFoundSub.text = "Songs not yet downloaded to this device"
        btnAddAll.text = "Add All (${found.size})"
        btnAddAll.isEnabled = true

        val snap = MusicLibraryStore.snapshot.value
        val byDriveId = snap.tracks
            .filter { !it.driveFileId.isNullOrBlank() && File(it.localPath).isFile }
            .associateBy { it.driveFileId!! }

        remoteThumbMap.clear()
        for (item in found) {
            RemoteAudioArtFetcher.cachedThumbPath(context, item.entry.id)?.let { path ->
                remoteThumbMap[item.entry.id] = path
            }
        }
        adapter.submit(found, emptySet(), byDriveId, remoteThumbMap)
        startRemoteThumbPrefetch(found)
    }

    private fun startRemoteThumbPrefetch(found: List<MissingRemoteTrack>) {
        thumbFetchJob?.cancel()
        val targets = found.filter { !remoteThumbMap.containsKey(it.entry.id) }
        if (targets.isEmpty()) {
            return
        }
        thumbFetchJob = scope.launch(Dispatchers.IO) {
            val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(context)
            val accessToken = if (gasUrl.isNotBlank() && gasToken.isNotBlank()) {
                runCatching {
                    GoogleDriveClient.requestDirectUploadSession(gasUrl, gasToken).accessToken
                }.getOrNull()
            } else {
                null
            }
            val semaphore = Semaphore(10)
            for (item in targets) {
                launch {
                    semaphore.withPermit {
                        val thumbPath = RemoteAudioArtFetcher.fetchThumbnail(
                            context = context,
                            fileId = item.entry.id,
                            driveAccessToken = accessToken
                        )
                        if (!thumbPath.isNullOrBlank()) {
                            withContext(Dispatchers.Main) {
                                remoteThumbMap[item.entry.id] = thumbPath
                                adapter.updateRemoteThumb(item.entry.id, thumbPath)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun setUiState(state: SmartUiState) {
        stateScanning.visibility = if (state == SmartUiState.SCANNING) View.VISIBLE else View.GONE
        stateEmpty.visibility = if (state == SmartUiState.EMPTY_OR_UP_TO_DATE) View.VISIBLE else View.GONE
        stateFound.visibility = if (state == SmartUiState.MISSING_FOUND) View.VISIBLE else View.GONE
    }

    private fun stripExtension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    private fun normalizeName(raw: String): String =
        raw.trim().lowercase().replace(Regex("""[\s_\-]+"""), "")
}
