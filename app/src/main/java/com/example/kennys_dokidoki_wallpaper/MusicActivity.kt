package com.example.kennys_dokidoki_wallpaper

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ミュージックプレイヤー画面。
 *
 *   [Library (デフォルト)] ── Favorites / Playlists / Local Songs / Playlist(2列グリッド)
 *   [Home]                 ── 登録済み Google Drive フォルダ & ダウンロード済み楽曲
 *   [Search]               ── 曲名・アーティスト・アルバムの即時検索
 *   [Mini Player]          ── タップでフルスクリーン再生コントロール (MusicNowPlayingDialog)
 */
class MusicActivity : AppCompatActivity() {

    private companion object {
        const val PLAYLIST_GRID_COLUMNS = 2
        const val MINI_PROGRESS_MAX = 1000
        const val HOME_RECENT_LIMIT = 20
        const val EXTRA_DEBUG_TAB = "debug_tab"
        const val EXTRA_DEBUG_QUERY = "debug_query"
        const val TAB_HOME = "home"
        const val TAB_SEARCH = "search"
    }

    private sealed class DetailScreen {
        data object LocalSongs : DetailScreen()
        data object AllTags : DetailScreen()
        data class Tag(val tagName: String) : DetailScreen()
    }

    private var activeTabId: Int = R.id.music_nav_library
    private var detailScreen: DetailScreen? = null
    private var lastMiniArtPath: String? = null
    private var pendingCoverTag: String? = null
    private var draggingTagTracks = false
    private lateinit var detailTouchHelper: ItemTouchHelper

    private lateinit var tabHome: View
    private lateinit var tabLibrary: View
    private lateinit var tabSearch: View
    private lateinit var detailPanel: View
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var tvLocalSongsCount: TextView
    private lateinit var tvTagsCount: TextView
    private lateinit var libraryFavoriteEmpty: View

    private lateinit var tvHomeDriveEmpty: View
    private lateinit var tvHomeTracksEmpty: View

    private lateinit var etSearch: EditText
    private lateinit var btnSearchClear: View
    private lateinit var tvSearchEmpty: View

    private lateinit var btnDetailAction: TextView
    private lateinit var btnDetailKebab: ImageButton
    private lateinit var cardDetailArt: View
    private lateinit var ivDetailArt: ImageView
    private lateinit var tvDetailTitle: TextView
    private lateinit var tvDetailSubtitle: TextView
    private lateinit var detailPlayButtons: View
    private lateinit var detailTagSearchBox: View
    private lateinit var etDetailTagSearch: EditText
    private lateinit var btnDetailTagSearchClear: ImageButton
    private lateinit var recyclerDetail: RecyclerView
    private lateinit var tvDetailEmpty: TextView

    private lateinit var miniPlayer: View
    private lateinit var ivMiniArt: ImageView
    private lateinit var tvMiniTitle: TextView
    private lateinit var tvMiniArtist: TextView
    private lateinit var btnMiniPlayPause: ImageButton
    private lateinit var progressMini: ProgressBar

    private enum class CloudSyncBtnState {
        IDLE,
        SCANNING,
        HAS_CHANGES,
        UP_TO_DATE
    }

    private lateinit var favoriteTagAdapter: MusicFavoriteTagGridAdapter
    private lateinit var btnLibraryCloudSync: View
    private lateinit var ivCloudSyncIcon: ImageView
    private lateinit var pbCloudSyncLoading: ProgressBar
    private lateinit var tvCloudSyncBadge: TextView
    private var cloudSyncState: CloudSyncBtnState = CloudSyncBtnState.IDLE
    private var cachedDriveScan: DiffScanResult? = null
    private var cachedTagDiff: MusicTagSyncDiff? = null
    private var cachedScanLibrarySig: Int? = null
    private lateinit var detailTrackAdapter: MusicTrackAdapter
    private lateinit var detailTagAdapter: MusicTagListAdapter
    private lateinit var homeDriveAdapter: MusicSavedDriveAdapter
    private lateinit var homeTrackAdapter: MusicTrackAdapter
    private lateinit var unifiedSearchAdapter: MusicUnifiedSearchAdapter
    private lateinit var layoutSearchActiveAddons: LinearLayout
    private var onlineSearchJob: Job? = null
    private val onlineResultsByAddon = LinkedHashMap<MusicSearchAddon, List<OnlineTrackResult>>()
    private val onlineLoadingAddons = HashSet<MusicSearchAddon>()
    private var lastOnlineQuery: String = ""
    private var resolvingStreamId: String? = null
    private val downloadingOnlineIds = HashSet<String>()

    private val localAudioPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) {
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val count = MusicLocalImporter.importUris(this@MusicActivity, uris)
            Toast.makeText(this@MusicActivity, "Imported $count songs", Toast.LENGTH_SHORT).show()
        }
    }

    private val tagCoverImagePicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        val tag = pendingCoverTag
        pendingCoverTag = null
        if (uri == null || tag.isNullOrBlank()) {
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val bytes = MusicTrackEditor.readImageBytes(this@MusicActivity, uri)
            if (bytes == null) {
                Toast.makeText(this@MusicActivity, "Failed to load image", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val key = "tag_${tag.lowercase().hashCode()}_${System.currentTimeMillis()}"
            val artFile = MusicLibraryStore.artFileFor(this@MusicActivity, key)
            val thumbFile = MusicLibraryStore.thumbFileFor(this@MusicActivity, key)
            val (savedArt, _) = MusicMetadataReader.saveArtFromBytes(bytes, artFile, thumbFile)
            if (savedArt != null) {
                MusicLibraryStore.setTagCustomCover(this@MusicActivity, tag, savedArt)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_music)
        MusicLibraryStore.ensureLoaded(this)
        MusicWallpaperLayoutStore.ensureLoaded(this)
        MusicSearchAddonStore.ensureLoaded(this)
        MusicTapSoundPlayer.preload(this)

        setupInsets()
        bindViews()
        setupAdapters()
        setupListeners()
        setupBackNavigation()
        observeFlows()

        bottomNav.selectedItemId = R.id.music_nav_library
        applyDebugLaunchIntent()
    }

    /** ADB デバッグ起動時に指定タブ・検索クエリへ直行する */
    private fun applyDebugLaunchIntent() {
        val tab = intent?.getStringExtra(EXTRA_DEBUG_TAB)?.lowercase()
        when (tab) {
            TAB_HOME -> bottomNav.selectedItemId = R.id.music_nav_home
            TAB_SEARCH -> bottomNav.selectedItemId = R.id.music_nav_search
        }

        val query = intent?.getStringExtra(EXTRA_DEBUG_QUERY)?.trim()
        if (!query.isNullOrEmpty()) {
            bottomNav.selectedItemId = R.id.music_nav_search
            etSearch.setText(query)
            etSearch.setSelection(query.length)
        }
    }

    private fun setupInsets() {
        val root = findViewById<View>(R.id.music_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        bottomNav = findViewById(R.id.music_bottom_nav)
        ViewCompat.setOnApplyWindowInsetsListener(bottomNav) { v, insets ->
            v.setPadding(0, 0, 0, 0)
            insets
        }
    }

    private fun bindViews() {
        tabHome = findViewById(R.id.music_tab_home)
        tabLibrary = findViewById(R.id.music_tab_library)
        tabSearch = findViewById(R.id.music_tab_search)
        detailPanel = findViewById(R.id.music_detail_panel)

        tvLocalSongsCount = findViewById(R.id.tv_local_songs_count)
        tvTagsCount = findViewById(R.id.tv_tags_count)
        libraryFavoriteEmpty = findViewById(R.id.layout_library_playlist_empty)

        tvHomeDriveEmpty = findViewById(R.id.tv_home_drive_empty)
        tvHomeTracksEmpty = findViewById(R.id.tv_home_tracks_empty)

        etSearch = findViewById(R.id.et_music_search)
        btnSearchClear = findViewById(R.id.btn_music_search_clear)
        tvSearchEmpty = findViewById(R.id.tv_music_search_empty)
        layoutSearchActiveAddons = findViewById(R.id.layout_search_active_addons)

        btnDetailAction = findViewById(R.id.btn_detail_action)
        btnDetailKebab = findViewById(R.id.btn_detail_kebab)
        cardDetailArt = findViewById(R.id.card_detail_art)
        ivDetailArt = findViewById(R.id.iv_detail_art)
        tvDetailTitle = findViewById(R.id.tv_detail_title)
        tvDetailSubtitle = findViewById(R.id.tv_detail_subtitle)
        detailPlayButtons = findViewById(R.id.layout_detail_play_buttons)
        detailTagSearchBox = findViewById(R.id.layout_detail_tag_search)
        etDetailTagSearch = findViewById(R.id.et_detail_tag_search)
        btnDetailTagSearchClear = findViewById(R.id.btn_detail_tag_search_clear)
        recyclerDetail = findViewById(R.id.recycler_music_detail)
        tvDetailEmpty = findViewById(R.id.tv_detail_empty)

        miniPlayer = findViewById(R.id.music_mini_player)
        ivMiniArt = findViewById(R.id.iv_mini_art)
        tvMiniTitle = findViewById(R.id.tv_mini_title)
        tvMiniArtist = findViewById(R.id.tv_mini_artist)
        btnMiniPlayPause = findViewById(R.id.btn_mini_play_pause)
        progressMini = findViewById(R.id.progress_mini_player)

        btnLibraryCloudSync = findViewById(R.id.btn_library_cloud_sync)
        ivCloudSyncIcon = findViewById(R.id.iv_cloud_sync_icon)
        pbCloudSyncLoading = findViewById(R.id.pb_cloud_sync_loading)
        tvCloudSyncBadge = findViewById(R.id.tv_cloud_sync_badge)
        tvCloudSyncBadge.background = GradientDrawable().apply {
            cornerRadius = 12f * resources.displayMetrics.density
            setColor(ContextCompat.getColor(this@MusicActivity, R.color.music_accent))
        }
        renderCloudSyncButton(CloudSyncBtnState.IDLE)
    }

    private fun setupAdapters() {
        favoriteTagAdapter = MusicFavoriteTagGridAdapter(
            onClick = { tag -> openDetail(DetailScreen.Tag(tag)) },
            onLongClick = { tag, anchor -> showTagMenu(tag, anchor) }
        )
        findViewById<RecyclerView>(R.id.recycler_library_playlists).apply {
            layoutManager = GridLayoutManager(this@MusicActivity, PLAYLIST_GRID_COLUMNS)
            adapter = favoriteTagAdapter
        }

        findViewById<View>(R.id.btn_favorite_list_more).setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            popup.menu.add(0, 1, 0, "順番を変更")
            popup.setOnMenuItemClickListener { item ->
                if (item.itemId == 1) {
                    MusicFavoriteListReorderDialog.show(this)
                    true
                } else {
                    false
                }
            }
            popup.show()
        }

        detailTrackAdapter = MusicTrackAdapter(
            onTrackClick = { _, list, idx ->
                val label = when (val screen = detailScreen) {
                    is DetailScreen.Tag -> "#${screen.tagName}"
                    else -> "All Songs"
                }
                MusicPlayerController.playQueue(this, list, idx, queueLabel = label)
            },
            onMoreClick = { track, anchor -> showTrackMenu(track, anchor) },
            onStartDrag = { holder -> detailTouchHelper.startDrag(holder) },
            onTrackLongPress = { track -> openTrackDetail(track) }
        )

        detailTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                rv: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (detailScreen !is DetailScreen.Tag) {
                    return false
                }
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) {
                    return false
                }
                detailTrackAdapter.moveLocal(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    draggingTagTracks = true
                    viewHolder?.itemView?.setBackgroundColor(0xFF2C2C2E.toInt())
                }
            }

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                viewHolder.itemView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                draggingTagTracks = false
                val tagScreen = detailScreen as? DetailScreen.Tag ?: return
                val orderedIds = detailTrackAdapter.currentTrackIds()
                // clearView can run during RecyclerView layout detach; defer store update past layout.
                rv.post {
                    MusicLibraryStore.setTagTrackOrder(
                        this@MusicActivity,
                        tagScreen.tagName,
                        orderedIds
                    )
                }
            }
        })
        detailTouchHelper.attachToRecyclerView(recyclerDetail)

        detailTagAdapter = MusicTagListAdapter(
            onTagClick = { tag -> openDetail(DetailScreen.Tag(tag)) },
            onTagPlayClick = { tag -> playTracksForTag(tag, shuffled = false) },
            onTagFavoriteClick = { tag -> MusicLibraryStore.toggleFavoriteTag(this, tag) }
        )

        homeDriveAdapter = MusicSavedDriveAdapter(
            onOpen = { openCloudSyncDialog() },
            onDelete = { MusicLibraryStore.removeDriveFolder(this, it.folderId) }
        )
        findViewById<RecyclerView>(R.id.recycler_home_drive_folders).apply {
            layoutManager = LinearLayoutManager(this@MusicActivity)
            adapter = homeDriveAdapter
        }

        homeTrackAdapter = MusicTrackAdapter(
            onTrackClick = { _, list, idx -> MusicPlayerController.playQueue(this, list, idx, queueLabel = "Downloaded") },
            onMoreClick = { track, anchor -> showTrackMenu(track, anchor) },
            onTrackLongPress = { track -> openTrackDetail(track) }
        )
        findViewById<RecyclerView>(R.id.recycler_home_recent_tracks).apply {
            layoutManager = LinearLayoutManager(this@MusicActivity)
            adapter = homeTrackAdapter
        }

        unifiedSearchAdapter = MusicUnifiedSearchAdapter(
            onLocalTrackClick = { _, list, idx -> MusicPlayerController.playQueue(this, list, idx, queueLabel = "Search") },
            onLocalMoreClick = { track, anchor -> showTrackMenu(track, anchor) },
            onOnlineTrackClick = { item -> playOnlineStream(item) },
            onOnlineDownloadClick = { item -> downloadOnlineTrack(item) }
        )
        findViewById<RecyclerView>(R.id.recycler_music_search).apply {
            layoutManager = LinearLayoutManager(this@MusicActivity)
            adapter = unifiedSearchAdapter
        }
    }

    private fun setupListeners() {
        btnLibraryCloudSync.setOnClickListener { onCloudSyncButtonClicked() }
        findViewById<View>(R.id.btn_home_import_drive).setOnClickListener { openCloudSyncDialog() }
        findViewById<View>(R.id.btn_favorite_list_add).setOnClickListener {
            MusicTagPickerSheet.showForFavoriteList(this)
        }
        findViewById<View>(R.id.btn_empty_import_drive).setOnClickListener {
            MusicTagPickerSheet.showForFavoriteList(this)
        }
        findViewById<View>(R.id.btn_library_add).setOnClickListener { showAddMenu(it) }

        findViewById<View>(R.id.row_music_local_songs).setOnClickListener { openDetail(DetailScreen.LocalSongs) }
        findViewById<View>(R.id.row_music_tags).setOnClickListener { openDetail(DetailScreen.AllTags) }

        findViewById<View>(R.id.btn_detail_back).setOnClickListener { closeDetail() }
        findViewById<View>(R.id.btn_detail_play_all).setOnClickListener { playDetailTracks(shuffled = false) }
        findViewById<View>(R.id.btn_detail_shuffle).setOnClickListener { playDetailTracks(shuffled = true) }

        miniPlayer.setOnClickListener { openNowPlaying() }
        btnMiniPlayPause.setOnClickListener {
            MusicPlayerController.togglePlayPause(this)
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(this, l.effectiveSfx(MusicTapSound.KEYPRESS), l.sfxVolume)
        }
        findViewById<View>(R.id.btn_mini_next).setOnClickListener {
            MusicPlayerController.next(this)
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(this, l.effectiveSfx(MusicTapSound.KEYPRESS), l.sfxVolume)
        }

        findViewById<View>(R.id.btn_music_search_addons).setOnClickListener {
            MusicSearchAddonsSheet.show(this) {
                renderActiveAddonChips()
                scheduleOnlineSearch(etSearch.text?.toString().orEmpty(), immediate = true)
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                btnSearchClear.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                renderSearch(MusicLibraryStore.snapshot.value)
                scheduleOnlineSearch(query, immediate = false)
            }
        })
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(etSearch.windowToken, 0)
                scheduleOnlineSearch(etSearch.text?.toString().orEmpty(), immediate = true)
                true
            } else {
                false
            }
        }
        btnSearchClear.setOnClickListener {
            etSearch.text.clear()
            onlineSearchJob?.cancel()
            onlineResultsByAddon.clear()
            onlineLoadingAddons.clear()
            lastOnlineQuery = ""
            renderSearch(MusicLibraryStore.snapshot.value)
        }

        etDetailTagSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                btnDetailTagSearchClear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                if (detailScreen is DetailScreen.AllTags) {
                    renderDetail(MusicLibraryStore.snapshot.value)
                }
            }
        })
        btnDetailTagSearchClear.setOnClickListener { etDetailTagSearch.text.clear() }

        bottomNav.setOnItemSelectedListener { item ->
            activeTabId = item.itemId
            detailScreen = null
            updateTabVisibility()
            true
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (detailScreen != null) {
                    closeDetail()
                    return
                }
                if (activeTabId != R.id.music_nav_library) {
                    bottomNav.selectedItemId = R.id.music_nav_library
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            var isInitialSnapshot = true
            MusicLibraryStore.snapshot.collect { snap ->
                if (isInitialSnapshot) {
                    isInitialSnapshot = false
                } else {
                    MusicPlayerController.syncLibrary(snap.tracks)
                }
                invalidateStaleCloudScanIfNeeded(snap)
                renderLibrary(snap)
                renderHome(snap)
                renderSearch(snap)
                renderDetail(snap)
            }
        }
        lifecycleScope.launch {
            MusicPlayerController.state.collect { st ->
                renderMiniPlayer(st)
                val trackId = st.currentTrack?.id
                detailTrackAdapter.updatePlaying(trackId)
                homeTrackAdapter.updatePlaying(trackId)
                unifiedSearchAdapter.updatePlaying(trackId)
            }
        }
        lifecycleScope.launch {
            MusicSearchAddonStore.enabledAddons.collect {
                renderActiveAddonChips()
                renderSearch(MusicLibraryStore.snapshot.value)
            }
        }
        lifecycleScope.launch {
            MusicDriveDiffSync.sessionState.collect { st ->
                if (st.running) {
                    renderCloudSyncButton(CloudSyncBtnState.SCANNING)
                } else if (!st.completedSummary.isNullOrBlank()) {
                    val summary = MusicDriveDiffSync.consumeCompletedSummary()
                    if (!summary.isNullOrBlank()) {
                        Toast.makeText(this@MusicActivity, summary, Toast.LENGTH_LONG).show()
                    }
                    cachedDriveScan = null
                    cachedTagDiff = null
                    cachedScanLibrarySig = librarySyncSignature(MusicLibraryStore.snapshot.value)
                    val remainingDirty = CloudDirtyTracker.musicCount.value
                    if (remainingDirty > 0) {
                        renderCloudSyncButton(CloudSyncBtnState.HAS_CHANGES, changeCount = remainingDirty)
                    } else {
                        renderCloudSyncButton(CloudSyncBtnState.UP_TO_DATE)
                    }
                }
            }
        }
        CloudDirtyTracker.init(this)
        lifecycleScope.launch {
            CloudDirtyTracker.musicCount.collect { dirtyCount ->
                if (MusicDriveDiffSync.isSyncRunning() || cloudSyncState == CloudSyncBtnState.SCANNING) {
                    return@collect
                }
                if (dirtyCount > 0) {
                    cachedDriveScan = null
                    cachedTagDiff = null
                    cachedScanLibrarySig = null
                    renderCloudSyncButton(CloudSyncBtnState.HAS_CHANGES, changeCount = dirtyCount)
                } else if (cachedDriveScan == null && cloudSyncState == CloudSyncBtnState.HAS_CHANGES) {
                    renderCloudSyncButton(CloudSyncBtnState.IDLE)
                }
            }
        }
    }

    private fun renderLibrary(snap: MusicLibrarySnapshot) {
        tvLocalSongsCount.text = snap.tracks.size.toString()
        tvTagsCount.text = snap.allTagsWithCount().size.toString()

        favoriteTagAdapter.submit(snap)
        libraryFavoriteEmpty.visibility = if (snap.favoriteListTags.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderHome(snap: MusicLibrarySnapshot) {
        homeDriveAdapter.submit(snap.driveFolders)
        tvHomeDriveEmpty.visibility = if (snap.driveFolders.isEmpty()) View.VISIBLE else View.GONE

        val recent = snap.tracks
            .sortedByDescending { maxOf(it.lastPlayedAtMs, it.addedAtMs) }
            .take(HOME_RECENT_LIMIT)
        homeTrackAdapter.submit(recent, MusicPlayerController.state.value.currentTrack?.id)
        tvHomeTracksEmpty.visibility = if (recent.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderActiveAddonChips() {
        val enabled = MusicSearchAddonStore.enabledAddons.value
        layoutSearchActiveAddons.removeAllViews()
        if (enabled.isEmpty()) {
            layoutSearchActiveAddons.visibility = View.GONE
            return
        }
        val dp = resources.displayMetrics.density
        layoutSearchActiveAddons.visibility = View.VISIBLE
        for (addon in MusicSearchAddon.entries) {
            if (addon !in enabled) continue
            val chip = TextView(this).apply {
                text = "● ${addon.badgeLabel}"
                textSize = 11.5f
                setTextColor(Color.WHITE)
                setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 12 * dp
                    setColor((addon.accentColorInt and 0x00FFFFFF) or 0x33000000)
                    setStroke((1 * dp).toInt(), (addon.accentColorInt and 0x00FFFFFF) or 0x88000000.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (6 * dp).toInt()
                }
                setOnClickListener {
                    MusicSearchAddonsSheet.show(this@MusicActivity) {
                        renderActiveAddonChips()
                        scheduleOnlineSearch(etSearch.text?.toString().orEmpty(), immediate = true)
                    }
                }
            }
            layoutSearchActiveAddons.addView(chip)
        }
    }

    private fun scheduleOnlineSearch(rawQuery: String, immediate: Boolean) {
        val q = rawQuery.trim()
        val enabled = MusicSearchAddonStore.enabledAddons.value
        onlineSearchJob?.cancel()
        if (q.isEmpty() || enabled.isEmpty()) {
            onlineResultsByAddon.clear()
            onlineLoadingAddons.clear()
            lastOnlineQuery = ""
            renderSearch(MusicLibraryStore.snapshot.value)
            return
        }
        if (!immediate && q == lastOnlineQuery && onlineResultsByAddon.isNotEmpty()) {
            return
        }
        onlineSearchJob = lifecycleScope.launch {
            if (!immediate) {
                delay(450L)
            }
            lastOnlineQuery = q
            onlineResultsByAddon.clear()
            onlineLoadingAddons.clear()
            val targetAddons = MusicSearchAddon.entries.filter { it in enabled }
            onlineLoadingAddons.addAll(targetAddons)
            renderSearch(MusicLibraryStore.snapshot.value)

            coroutineScope {
                for (addon in targetAddons) {
                    launch {
                        val results = runCatching {
                            MusicOnlineSearchService.search(this@MusicActivity, addon, q)
                        }.getOrDefault(emptyList())
                        if (lastOnlineQuery == q) {
                            onlineLoadingAddons.remove(addon)
                            onlineResultsByAddon[addon] = results
                            renderSearch(MusicLibraryStore.snapshot.value)
                        }
                    }
                }
            }
        }
    }

    private fun playOnlineStream(item: OnlineTrackResult) {
        if (resolvingStreamId != null) {
            return
        }
        resolvingStreamId = item.id
        renderSearch(MusicLibraryStore.snapshot.value)
        lifecycleScope.launch {
            try {
                val track = MusicOnlineSearchService.prepareEphemeralStreamTrack(this@MusicActivity, item)
                resolvingStreamId = null
                renderSearch(MusicLibraryStore.snapshot.value)
                MusicPlayerController.playQueue(
                    context = this@MusicActivity,
                    tracks = listOf(track),
                    startIndex = 0,
                    queueLabel = item.addon.badgeLabel
                )
            } catch (e: Exception) {
                resolvingStreamId = null
                renderSearch(MusicLibraryStore.snapshot.value)
                Toast.makeText(
                    this@MusicActivity,
                    "ストリーム再生に失敗しました: ${e.message ?: "不明なエラー"}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun downloadOnlineTrack(item: OnlineTrackResult) {
        if (item.id in downloadingOnlineIds) {
            return
        }
        downloadingOnlineIds.add(item.id)
        renderSearch(MusicLibraryStore.snapshot.value)
        lifecycleScope.launch {
            try {
                val saved = MusicOnlineSearchService.downloadToLibrary(this@MusicActivity, item)
                downloadingOnlineIds.remove(item.id)
                renderSearch(MusicLibraryStore.snapshot.value)
                Toast.makeText(
                    this@MusicActivity,
                    "端末へ保存しました: ${saved.title}",
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                downloadingOnlineIds.remove(item.id)
                renderSearch(MusicLibraryStore.snapshot.value)
                Toast.makeText(
                    this@MusicActivity,
                    "ダウンロード失敗: ${e.message ?: "不明なエラー"}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun renderSearch(snap: MusicLibrarySnapshot) {
        val rawQuery = etSearch.text?.toString().orEmpty().trim()
        val query = rawQuery.lowercase()
        val matched = if (query.isEmpty()) {
            snap.tracks
        } else {
            snap.tracks.filter { track ->
                track.title.lowercase().contains(query) ||
                    track.artist.lowercase().contains(query) ||
                    track.album.lowercase().contains(query) ||
                    track.effectiveTags().any { it.lowercase().contains(query) }
            }
        }

        val enabledAddons = MusicSearchAddonStore.enabledAddons.value
        val rows = ArrayList<SearchListRow>(matched.size + 24)

        // 1. 端末内ライブラリを必ず最上部に表示
        if (matched.isNotEmpty()) {
            if (query.isNotEmpty() || enabledAddons.isNotEmpty()) {
                rows.add(SearchListRow.SectionHeader("ライブラリ", "${matched.size} 曲"))
            }
            matched.forEachIndexed { index, track ->
                rows.add(SearchListRow.LocalTrackRow(track, index))
            }
        }

        // 2. ネット検索結果（有効化済みアドオン）は必ず端末内結果の下に表示
        if (query.isNotEmpty() && enabledAddons.isNotEmpty()) {
            for (addon in MusicSearchAddon.entries) {
                if (addon !in enabledAddons) continue
                val isLoading = addon in onlineLoadingAddons
                val list = onlineResultsByAddon[addon].orEmpty()
                rows.add(
                    SearchListRow.SectionHeader(
                        title = addon.displayName,
                        subtitle = if (isLoading) "検索中..." else if (list.isNotEmpty()) "${list.size} 件" else "",
                        badgeColor = addon.accentColorInt,
                        loading = isLoading
                    )
                )
                if (!isLoading) {
                    if (list.isEmpty()) {
                        rows.add(SearchListRow.StatusRow("${addon.displayName} で見つかりませんでした"))
                    } else {
                        for (item in list) {
                            rows.add(SearchListRow.OnlineTrackRow(item))
                        }
                    }
                }
            }
        }

        val downloadedIds = snap.tracks.mapTo(HashSet()) { it.id }
        unifiedSearchAdapter.submit(
            newRows = rows,
            currentLocalTracks = matched,
            currentTrackId = MusicPlayerController.state.value.currentTrack?.id,
            resolvingStreamId = resolvingStreamId,
            activeDownloadingIds = downloadingOnlineIds.toSet(),
            libraryDownloadedIds = downloadedIds
        )
        tvSearchEmpty.visibility = if (rows.isEmpty() && query.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderDetail(snap: MusicLibrarySnapshot) {
        val screen = detailScreen ?: return
        val currentId = MusicPlayerController.state.value.currentTrack?.id

        when (screen) {
            DetailScreen.LocalSongs -> {
                cardDetailArt.visibility = View.GONE
                tvDetailTitle.text = getString(R.string.music_local_songs)
                tvDetailSubtitle.text = "${snap.tracks.size} songs"
                btnDetailAction.visibility = View.GONE
                btnDetailKebab.visibility = View.GONE
                detailTagSearchBox.visibility = View.GONE
                detailPlayButtons.visibility = if (snap.tracks.isEmpty()) View.GONE else View.VISIBLE
                showTrackDetailList(snap.tracks, currentId, "Import songs from Google Drive or device storage.")
            }
            DetailScreen.AllTags -> {
                val allTags = snap.allTagsWithCount()
                val query = etDetailTagSearch.text?.toString().orEmpty().trim().lowercase()
                val tags = if (query.isEmpty()) {
                    allTags
                } else {
                    allTags.filter { (tagName, _) -> tagName.lowercase().contains(query) }
                }
                cardDetailArt.visibility = View.GONE
                tvDetailTitle.text = "Tags"
                tvDetailSubtitle.text = if (query.isEmpty()) {
                    "${allTags.size} tags · ★ Favorites pinned to top"
                } else {
                    "${tags.size} / ${allTags.size} tags"
                }
                btnDetailAction.visibility = View.VISIBLE
                btnDetailAction.text = "+ New Tag"
                btnDetailAction.setOnClickListener { showCreateTagDialog() }
                btnDetailKebab.visibility = View.GONE
                detailPlayButtons.visibility = View.GONE
                detailTagSearchBox.visibility = View.VISIBLE
                if (recyclerDetail.adapter !== detailTagAdapter) {
                    recyclerDetail.layoutManager = LinearLayoutManager(this)
                    recyclerDetail.adapter = detailTagAdapter
                }
                detailTagAdapter.submit(tags, snap.favoriteTags)
                tvDetailEmpty.visibility = if (tags.isEmpty()) View.VISIBLE else View.GONE
                tvDetailEmpty.text = if (query.isEmpty()) {
                    "No tags yet. Tap + New Tag to create one."
                } else {
                    "該当するタグがありません"
                }
            }
            is DetailScreen.Tag -> {
                val tracks = snap.tracksWithTag(screen.tagName)
                val cover = snap.coverPathForTag(screen.tagName)
                cardDetailArt.visibility = View.VISIBLE
                detailTagSearchBox.visibility = View.GONE
                if (cover != null) {
                    MusicArtworkBinder.bind(ivDetailArt, null, cover)
                } else {
                    ivDetailArt.visibility = View.VISIBLE
                    ivDetailArt.setImageResource(R.drawable.ic_home_music)
                }
                cardDetailArt.setOnClickListener { showTagCoverPickerMenu(screen.tagName) }
                tvDetailTitle.text = "#${screen.tagName}"
                val favBadge = if (snap.isFavoriteTag(screen.tagName)) "★ Favorite · " else ""
                tvDetailSubtitle.text = "${favBadge}${tracks.size} songs"
                btnDetailAction.visibility = View.VISIBLE
                btnDetailAction.text = "+ Songs"
                btnDetailAction.setOnClickListener { MusicSongPickerSheet.showForTag(this, screen.tagName) }
                btnDetailKebab.visibility = View.VISIBLE
                btnDetailKebab.setOnClickListener { anchor -> showTagMenu(screen.tagName, anchor) }
                detailPlayButtons.visibility = if (tracks.isEmpty()) View.GONE else View.VISIBLE
                if (!draggingTagTracks) {
                    showTrackDetailList(
                        tracks = tracks,
                        currentId = currentId,
                        emptyMsg = "No songs with this tag. Tap + Songs to add.",
                        enableReorder = true
                    )
                }
            }
        }
    }

    private fun showTrackDetailList(
        tracks: List<MusicTrack>,
        currentId: String?,
        emptyMsg: String,
        enableReorder: Boolean = false
    ) {
        if (recyclerDetail.adapter !== detailTrackAdapter) {
            recyclerDetail.layoutManager = LinearLayoutManager(this)
            recyclerDetail.adapter = detailTrackAdapter
        }
        if (recyclerDetail.isComputingLayout) {
            recyclerDetail.post {
                detailTrackAdapter.submit(tracks, currentId, enableReorder)
            }
        } else {
            detailTrackAdapter.submit(tracks, currentId, enableReorder)
        }
        tvDetailEmpty.visibility = if (tracks.isEmpty()) View.VISIBLE else View.GONE
        tvDetailEmpty.text = emptyMsg
    }

    private fun showTagCoverPickerMenu(tagName: String) {
        val hasCustom = MusicLibraryStore.snapshot.value.customCoverPathForTag(tagName) != null
        val options = buildList {
            add("Choose from Songs in App")
            add("Choose from Device Storage")
            if (hasCustom) {
                add("Reset to First Song Artwork")
            }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("List Cover Artwork")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> MusicCoverPickerSheet.showForTag(this, tagName)
                    1 -> {
                        pendingCoverTag = tagName
                        tagCoverImagePicker.launch("image/*")
                    }
                    2 -> MusicLibraryStore.setTagCustomCover(this, tagName, null)
                }
            }
            .show()
    }

    private fun renderMiniPlayer(st: MusicPlaybackState) {
        val track = st.currentTrack
        if (track == null) {
            miniPlayer.visibility = View.GONE
            return
        }
        miniPlayer.visibility = View.VISIBLE
        tvMiniTitle.text = track.title
        tvMiniArtist.text = track.artist
        btnMiniPlayPause.setImageResource(
            if (st.isPlaying) R.drawable.ic_music_pause else R.drawable.ic_music_play
        )
        val miniArtKey = track.thumbPath ?: track.artPath
        if (lastMiniArtPath != miniArtKey) {
            lastMiniArtPath = miniArtKey
            MusicArtworkBinder.bind(ivMiniArt, null, track.thumbPath, track.artPath)
        }
        val progress = if (st.durationMs > 0L) {
            ((st.positionMs * MINI_PROGRESS_MAX) / st.durationMs).toInt().coerceIn(0, MINI_PROGRESS_MAX)
        } else {
            0
        }
        progressMini.progress = progress
    }

    private fun openDetail(screen: DetailScreen) {
        detailScreen = screen
        updateTabVisibility()
        renderDetail(MusicLibraryStore.snapshot.value)
    }

    private fun closeDetail() {
        detailScreen = null
        updateTabVisibility()
    }

    private fun updateTabVisibility() {
        val showingDetail = detailScreen != null
        detailPanel.visibility = if (showingDetail) View.VISIBLE else View.GONE
        tabHome.visibility = if (!showingDetail && activeTabId == R.id.music_nav_home) View.VISIBLE else View.GONE
        tabLibrary.visibility = if (!showingDetail && activeTabId == R.id.music_nav_library) View.VISIBLE else View.GONE
        tabSearch.visibility = if (!showingDetail && activeTabId == R.id.music_nav_search) View.VISIBLE else View.GONE
    }

    private fun playDetailTracks(shuffled: Boolean) {
        val snap = MusicLibraryStore.snapshot.value
        val (tracks, label) = when (val screen = detailScreen) {
            DetailScreen.LocalSongs -> snap.tracks to "All Songs"
            is DetailScreen.Tag -> snap.tracksWithTag(screen.tagName) to "#${screen.tagName}"
            else -> emptyList<MusicTrack>() to "All Songs"
        }
        if (tracks.isEmpty()) {
            return
        }
        MusicPlayerController.playQueue(this, tracks, startIndex = 0, startShuffled = shuffled, queueLabel = label)
    }

    private fun onCloudSyncButtonClicked() {
        if (MusicDriveDiffSync.isSyncRunning()) {
            openCloudSyncDialog()
            return
        }
        when (cloudSyncState) {
            CloudSyncBtnState.IDLE -> startInPlaceCloudCheck()
            CloudSyncBtnState.SCANNING,
            CloudSyncBtnState.HAS_CHANGES,
            CloudSyncBtnState.UP_TO_DATE -> openCloudSyncDialog()
        }
    }

    private fun librarySyncSignature(snap: MusicLibrarySnapshot): Int {
        var h = snap.favoriteListTags.hashCode()
        h = 31 * h + snap.tagCustomCovers.hashCode()
        h = 31 * h + snap.tracks.size
        for (t in snap.tracks) {
            h = 31 * h + t.id.hashCode()
            h = 31 * h + t.title.hashCode()
            h = 31 * h + t.artist.hashCode()
            h = 31 * h + t.album.hashCode()
            h = 31 * h + (t.artPath?.hashCode() ?: 0)
            h = 31 * h + (t.thumbPath?.hashCode() ?: 0)
            h = 31 * h + t.tags.hashCode()
            h = 31 * h + t.loopEnabled.hashCode()
            h = 31 * h + t.loopStartMs.hashCode()
            h = 31 * h + t.loopEndMs.hashCode()
            h = 31 * h + t.leadingSilenceMs.hashCode()
            h = 31 * h + (t.driveFileId?.hashCode() ?: 0)
        }
        return h
    }

    private fun invalidateStaleCloudScanIfNeeded(snap: MusicLibrarySnapshot) {
        if (MusicDriveDiffSync.isSyncRunning()) {
            return
        }
        val prevSig = cachedScanLibrarySig ?: return
        val curSig = librarySyncSignature(snap)
        if (curSig != prevSig && cloudSyncState != CloudSyncBtnState.SCANNING) {
            cachedDriveScan = null
            cachedTagDiff = null
            cachedScanLibrarySig = null
            val dirty = CloudDirtyTracker.musicCount.value
            if (dirty > 0) {
                renderCloudSyncButton(CloudSyncBtnState.HAS_CHANGES, changeCount = dirty)
            } else {
                renderCloudSyncButton(CloudSyncBtnState.IDLE)
            }
        }
    }

    private fun startInPlaceCloudCheck() {
        renderCloudSyncButton(CloudSyncBtnState.SCANNING)
        val scanStartSig = librarySyncSignature(MusicLibraryStore.snapshot.value)
        lifecycleScope.launch {
            val (scan, tagPair) = coroutineScope {
                val driveDeferred = async(Dispatchers.IO) {
                    MusicDriveDiffSync.scanDiffs(this@MusicActivity) {}
                }
                val tagDeferred = async(Dispatchers.IO) {
                    MusicTagCloudSync.fetchTagDiff(this@MusicActivity)
                }
                driveDeferred.await() to tagDeferred.await()
            }
            if (!scan.errorMessage.isNullOrBlank()) {
                cachedDriveScan = null
                cachedTagDiff = null
                cachedScanLibrarySig = null
                renderCloudSyncButton(CloudSyncBtnState.IDLE)
                Toast.makeText(this@MusicActivity, scan.errorMessage, Toast.LENGTH_LONG).show()
                return@launch
            }
            val tagDiff = tagPair.first
            val latestSig = librarySyncSignature(MusicLibraryStore.snapshot.value)
            if (latestSig != scanStartSig) {
                // スキャン中にジャケットや曲情報が編集された場合はキャッシュせず再スキャン可能に戻す
                cachedDriveScan = null
                cachedTagDiff = null
                cachedScanLibrarySig = null
                renderCloudSyncButton(CloudSyncBtnState.IDLE)
                return@launch
            }
            cachedDriveScan = scan
            cachedTagDiff = tagDiff
            cachedScanLibrarySig = latestSig
            val totalChanges = scan.candidates.size +
                scan.driveOnlyFiles.size +
                scan.phoneOnlyTracks.size +
                if (tagDiff?.hasChanges == true) 1 else 0
            if (totalChanges > 0) {
                renderCloudSyncButton(CloudSyncBtnState.HAS_CHANGES, changeCount = totalChanges)
            } else {
                CloudDirtyTracker.clearAll(this@MusicActivity, SyncDomain.MUSIC)
                renderCloudSyncButton(CloudSyncBtnState.UP_TO_DATE)
            }
        }
    }

    private fun renderCloudSyncButton(state: CloudSyncBtnState, changeCount: Int = 0) {
        cloudSyncState = state
        val accent = ContextCompat.getColor(this, R.color.music_accent)
        when (state) {
            CloudSyncBtnState.IDLE -> {
                pbCloudSyncLoading.visibility = View.GONE
                tvCloudSyncBadge.visibility = View.GONE
                ivCloudSyncIcon.visibility = View.VISIBLE
                ivCloudSyncIcon.setImageResource(R.drawable.ic_music_cloud)
                ivCloudSyncIcon.setColorFilter(accent)
            }
            CloudSyncBtnState.SCANNING -> {
                ivCloudSyncIcon.visibility = View.GONE
                tvCloudSyncBadge.visibility = View.GONE
                pbCloudSyncLoading.visibility = View.VISIBLE
            }
            CloudSyncBtnState.HAS_CHANGES -> {
                pbCloudSyncLoading.visibility = View.GONE
                ivCloudSyncIcon.visibility = View.GONE
                tvCloudSyncBadge.visibility = View.VISIBLE
                tvCloudSyncBadge.text = changeCount.toString()
                tvCloudSyncBadge.scaleX = 0.7f
                tvCloudSyncBadge.scaleY = 0.7f
                tvCloudSyncBadge.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
            }
            CloudSyncBtnState.UP_TO_DATE -> {
                pbCloudSyncLoading.visibility = View.GONE
                tvCloudSyncBadge.visibility = View.GONE
                ivCloudSyncIcon.visibility = View.VISIBLE
                ivCloudSyncIcon.setImageResource(R.drawable.ic_md3_check)
                ivCloudSyncIcon.setColorFilter(Color.parseColor("#30D158"))
                ivCloudSyncIcon.scaleX = 0.7f
                ivCloudSyncIcon.scaleY = 0.7f
                ivCloudSyncIcon.animate().scaleX(1f).scaleY(1f).setDuration(180L).start()
            }
        }
    }

    private fun openCloudSyncDialog() {
        MusicDriveDiffDialog.show(
            context = this,
            preloadedScan = cachedDriveScan,
            preloadedTagDiff = cachedTagDiff,
            onSyncCompleted = {
                cachedDriveScan = null
                cachedTagDiff = null
                cachedScanLibrarySig = librarySyncSignature(MusicLibraryStore.snapshot.value)
                val remainingDirty = CloudDirtyTracker.musicCount.value
                if (remainingDirty > 0) {
                    renderCloudSyncButton(CloudSyncBtnState.HAS_CHANGES, changeCount = remainingDirty)
                } else {
                    renderCloudSyncButton(CloudSyncBtnState.UP_TO_DATE)
                }
            }
        )
    }

    private fun openNowPlaying() {
        if (MusicPlayerController.state.value.currentTrack == null) {
            return
        }
        MusicNowPlayingDialog(
            context = this,
            onEditTags = { track -> openTrackDetail(track) }
        ).show()
    }

    private fun playTracksForTag(tagName: String, shuffled: Boolean) {
        val tracks = MusicLibraryStore.snapshot.value.tracksWithTag(tagName)
        if (tracks.isEmpty()) {
            Toast.makeText(this, "No songs for #$tagName", Toast.LENGTH_SHORT).show()
            return
        }
        MusicPlayerController.playQueue(
            this,
            tracks,
            startIndex = 0,
            startShuffled = shuffled,
            queueLabel = "#$tagName"
        )
        Toast.makeText(this, "Playing #$tagName (${tracks.size} songs)", Toast.LENGTH_SHORT).show()
    }

    private fun showAddMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val lockStatus = if (MusicLockOverlayService.isEnabled(this)) "ON" else "OFF"
        popup.menu.add(0, 5, 0, "Wallpaper Designer")
        popup.menu.add(0, 6, 1, "Lock Screen Controls ($lockStatus)")
        popup.menu.add(0, 8, 2, "Artwork Manager")
        popup.menu.add(0, 3, 3, "Add Local Audio")
        popup.menu.add(0, 4, 4, "App Cloud & Storage Settings")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                5 -> startActivity(MusicWallpaperDesignerActivity.createIntent(this))
                6 -> MusicLockOverlayService.openAccessibilitySettings(this)
                8 -> MusicCoverManagerSheet.show(this)
                3 -> localAudioPicker.launch(arrayOf("audio/*"))
                4 -> AppCloudSyncSettingsDialog.show(this)
            }
            true
        }
        popup.show()
    }

    private fun showCreateTagDialog() {
        val input = EditText(this).apply {
            hint = "Tag name"
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("New Tag")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text?.toString().orEmpty().trim().removePrefix("#").trim()
                if (name.isEmpty()) {
                    return@setPositiveButton
                }
                MusicLibraryStore.addTagToPool(this, name)
                MusicSongPickerSheet.showForTag(this, name)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTagMenu(tag: String, anchor: View) {
        val snap = MusicLibraryStore.snapshot.value
        val inList = snap.isInFavoriteList(tag)
        val isStarred = snap.isFavoriteTag(tag)
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Assign Songs")
        popup.menu.add(0, 2, 1, if (inList) "Remove from Favorite List" else "Add to Favorite List")
        popup.menu.add(0, 3, 2, if (isStarred) "Remove ★ Favorite Tag" else "Mark as ★ Favorite Tag")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> MusicSongPickerSheet.showForTag(this, tag)
                2 -> MusicLibraryStore.toggleFavoriteListTag(this, tag)
                3 -> MusicLibraryStore.toggleFavoriteTag(this, tag)
            }
            true
        }
        popup.show()
    }

    private fun showTrackMenu(track: MusicTrack, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 4, 0, "Song Info")
        popup.menu.add(0, 3, 1, "Delete from Device")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                4 -> openTrackDetail(track)
                3 -> confirmDeleteTrack(track)
            }
            true
        }
        popup.show()
    }

    private fun openTrackDetail(track: MusicTrack) {
        startActivity(MusicTrackDetailActivity.createIntent(this, track.id))
    }

    private fun confirmDeleteTrack(track: MusicTrack) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Song")
            .setMessage("Delete downloaded file for \"${track.title}\"?")
            .setPositiveButton("Delete") { _, _ ->
                MusicLibraryStore.deleteTrack(this, track.id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
