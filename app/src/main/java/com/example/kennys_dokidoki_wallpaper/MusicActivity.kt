package com.example.kennys_dokidoki_wallpaper

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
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
    private lateinit var recyclerDetail: RecyclerView
    private lateinit var tvDetailEmpty: TextView

    private lateinit var miniPlayer: View
    private lateinit var ivMiniArt: ImageView
    private lateinit var tvMiniTitle: TextView
    private lateinit var tvMiniArtist: TextView
    private lateinit var btnMiniPlayPause: ImageButton
    private lateinit var progressMini: ProgressBar

    private lateinit var favoriteTagAdapter: MusicFavoriteTagGridAdapter
    private lateinit var favoriteTagTouchHelper: ItemTouchHelper
    private lateinit var btnFavoriteListEdit: TextView
    private var favoriteTagsOrderDirty = false
    private lateinit var detailTrackAdapter: MusicTrackAdapter
    private lateinit var detailTagAdapter: MusicTagListAdapter
    private lateinit var homeDriveAdapter: MusicSavedDriveAdapter
    private lateinit var homeTrackAdapter: MusicTrackAdapter
    private lateinit var searchTrackAdapter: MusicTrackAdapter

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
        MusicTapSoundPlayer.preload(this)

        setupInsets()
        bindViews()
        setupAdapters()
        setupListeners()
        setupBackNavigation()
        observeFlows()

        bottomNav.selectedItemId = R.id.music_nav_library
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

        btnDetailAction = findViewById(R.id.btn_detail_action)
        btnDetailKebab = findViewById(R.id.btn_detail_kebab)
        cardDetailArt = findViewById(R.id.card_detail_art)
        ivDetailArt = findViewById(R.id.iv_detail_art)
        tvDetailTitle = findViewById(R.id.tv_detail_title)
        tvDetailSubtitle = findViewById(R.id.tv_detail_subtitle)
        detailPlayButtons = findViewById(R.id.layout_detail_play_buttons)
        recyclerDetail = findViewById(R.id.recycler_music_detail)
        tvDetailEmpty = findViewById(R.id.tv_detail_empty)

        miniPlayer = findViewById(R.id.music_mini_player)
        ivMiniArt = findViewById(R.id.iv_mini_art)
        tvMiniTitle = findViewById(R.id.tv_mini_title)
        tvMiniArtist = findViewById(R.id.tv_mini_artist)
        btnMiniPlayPause = findViewById(R.id.btn_mini_play_pause)
        progressMini = findViewById(R.id.progress_mini_player)
    }

    private fun setupAdapters() {
        favoriteTagAdapter = MusicFavoriteTagGridAdapter(
            onClick = { tag -> openDetail(DetailScreen.Tag(tag)) },
            onLongClick = { tag, anchor -> showTagMenu(tag, anchor) },
            onStartDrag = { holder -> favoriteTagTouchHelper.startDrag(holder) }
        )
        val rvFavoriteTags = findViewById<RecyclerView>(R.id.recycler_library_playlists).apply {
            layoutManager = GridLayoutManager(this@MusicActivity, PLAYLIST_GRID_COLUMNS)
            adapter = favoriteTagAdapter
        }
        favoriteTagTouchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                rv: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (!favoriteTagAdapter.reorderMode) return false
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                favoriteTagAdapter.moveLocal(from, to)
                favoriteTagsOrderDirty = true
                return true
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    viewHolder.itemView.animate()
                        .scaleX(1.04f)
                        .scaleY(1.04f)
                        .alpha(0.92f)
                        .setDuration(130L)
                        .start()
                    viewHolder.itemView.elevation = 16f
                }
            }

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                val restScale = if (favoriteTagAdapter.reorderMode) 0.96f else 1f
                viewHolder.itemView.animate()
                    .scaleX(restScale)
                    .scaleY(restScale)
                    .alpha(1f)
                    .setDuration(130L)
                    .start()
                viewHolder.itemView.elevation = 0f
                if (favoriteTagsOrderDirty) {
                    favoriteTagsOrderDirty = false
                    MusicLibraryStore.setFavoriteListTags(this@MusicActivity, favoriteTagAdapter.currentTags())
                }
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
        })
        favoriteTagTouchHelper.attachToRecyclerView(rvFavoriteTags)

        btnFavoriteListEdit = findViewById(R.id.btn_favorite_list_edit)
        btnFavoriteListEdit.setOnClickListener {
            val next = !favoriteTagAdapter.reorderMode
            favoriteTagAdapter.setReorderMode(next)
            btnFavoriteListEdit.text = if (next) "完了" else "編集"
            if (!next && favoriteTagsOrderDirty) {
                favoriteTagsOrderDirty = false
                MusicLibraryStore.setFavoriteListTags(this@MusicActivity, favoriteTagAdapter.currentTags())
            }
        }

        detailTrackAdapter = MusicTrackAdapter(
            onTrackClick = { _, list, idx ->
                val label = when (val screen = detailScreen) {
                    is DetailScreen.Tag -> "#${screen.tagName}"
                    else -> "Local Songs"
                }
                MusicPlayerController.playQueue(this, list, idx, queueLabel = label)
            },
            onMoreClick = { track, anchor -> showTrackMenu(track, anchor) },
            onStartDrag = { holder -> detailTouchHelper.startDrag(holder) }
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
                MusicLibraryStore.setTagTrackOrder(
                    this@MusicActivity,
                    tagScreen.tagName,
                    detailTrackAdapter.currentTrackIds()
                )
            }
        })
        detailTouchHelper.attachToRecyclerView(recyclerDetail)

        detailTagAdapter = MusicTagListAdapter(
            onTagClick = { tag -> openDetail(DetailScreen.Tag(tag)) },
            onTagPlayClick = { tag -> playTracksForTag(tag, shuffled = false) },
            onTagFavoriteClick = { tag -> MusicLibraryStore.toggleFavoriteTag(this, tag) }
        )

        homeDriveAdapter = MusicSavedDriveAdapter(
            onOpen = { openDriveDialog(it.folderId) },
            onDelete = { MusicLibraryStore.removeDriveFolder(this, it.folderId) }
        )
        findViewById<RecyclerView>(R.id.recycler_home_drive_folders).apply {
            layoutManager = LinearLayoutManager(this@MusicActivity)
            adapter = homeDriveAdapter
        }

        homeTrackAdapter = MusicTrackAdapter(
            onTrackClick = { _, list, idx -> MusicPlayerController.playQueue(this, list, idx, queueLabel = "Downloaded") },
            onMoreClick = { track, anchor -> showTrackMenu(track, anchor) }
        )
        findViewById<RecyclerView>(R.id.recycler_home_recent_tracks).apply {
            layoutManager = LinearLayoutManager(this@MusicActivity)
            adapter = homeTrackAdapter
        }

        searchTrackAdapter = MusicTrackAdapter(
            onTrackClick = { _, list, idx -> MusicPlayerController.playQueue(this, list, idx, queueLabel = "Search") },
            onMoreClick = { track, anchor -> showTrackMenu(track, anchor) }
        )
        findViewById<RecyclerView>(R.id.recycler_music_search).apply {
            layoutManager = LinearLayoutManager(this@MusicActivity)
            adapter = searchTrackAdapter
        }
    }

    private fun setupListeners() {
        findViewById<View>(R.id.btn_library_import).setOnClickListener { openDriveDialog(null) }
        findViewById<View>(R.id.btn_home_import_drive).setOnClickListener { openDriveDialog(null) }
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
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(this, l.sfxPlayPause, l.sfxVolume)
            MusicPlayerController.togglePlayPause(this)
        }
        findViewById<View>(R.id.btn_mini_next).setOnClickListener {
            val l = MusicWallpaperLayoutStore.activeLayout.value
            MusicTapSoundPlayer.play(this, l.sfxPrevNext, l.sfxVolume)
            MusicPlayerController.next(this)
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString().orEmpty()
                btnSearchClear.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                renderSearch(MusicLibraryStore.snapshot.value)
            }
        })
        btnSearchClear.setOnClickListener { etSearch.text.clear() }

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
            MusicLibraryStore.snapshot.collect { snap ->
                MusicPlayerController.syncLibrary(snap.tracks)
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
                searchTrackAdapter.updatePlaying(trackId)
            }
        }
    }

    private fun renderLibrary(snap: MusicLibrarySnapshot) {
        tvLocalSongsCount.text = snap.tracks.size.toString()
        tvTagsCount.text = snap.allTagsWithCount().size.toString()

        if (!favoriteTagAdapter.reorderMode) {
            favoriteTagAdapter.submit(snap)
        }
        btnFavoriteListEdit.visibility = if (snap.favoriteListTags.size >= 2) View.VISIBLE else View.GONE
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

    private fun renderSearch(snap: MusicLibrarySnapshot) {
        val query = etSearch.text?.toString().orEmpty().trim().lowercase()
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
        searchTrackAdapter.submit(matched, MusicPlayerController.state.value.currentTrack?.id)
        tvSearchEmpty.visibility = if (matched.isEmpty() && query.isNotEmpty()) View.VISIBLE else View.GONE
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
                detailPlayButtons.visibility = if (snap.tracks.isEmpty()) View.GONE else View.VISIBLE
                showTrackDetailList(snap.tracks, currentId, "Import songs from Google Drive or device storage.")
            }
            DetailScreen.AllTags -> {
                val tags = snap.allTagsWithCount()
                cardDetailArt.visibility = View.GONE
                tvDetailTitle.text = "Tags"
                tvDetailSubtitle.text = "${tags.size} tags · ★ Favorites pinned to top"
                btnDetailAction.visibility = View.VISIBLE
                btnDetailAction.text = "+ New Tag"
                btnDetailAction.setOnClickListener { showCreateTagDialog() }
                btnDetailKebab.visibility = View.GONE
                detailPlayButtons.visibility = View.GONE
                if (recyclerDetail.adapter !== detailTagAdapter) {
                    recyclerDetail.layoutManager = LinearLayoutManager(this)
                    recyclerDetail.adapter = detailTagAdapter
                }
                detailTagAdapter.submit(tags, snap.favoriteTags)
                tvDetailEmpty.visibility = if (tags.isEmpty()) View.VISIBLE else View.GONE
                tvDetailEmpty.text = "No tags yet. Tap + New Tag to create one."
            }
            is DetailScreen.Tag -> {
                val tracks = snap.tracksWithTag(screen.tagName)
                val cover = snap.coverPathForTag(screen.tagName)
                cardDetailArt.visibility = View.VISIBLE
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
        detailTrackAdapter.submit(tracks, currentId, enableReorder)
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
            DetailScreen.LocalSongs -> snap.tracks to "Local Songs"
            is DetailScreen.Tag -> snap.tracksWithTag(screen.tagName) to "#${screen.tagName}"
            else -> emptyList<MusicTrack>() to "Local Songs"
        }
        if (tracks.isEmpty()) {
            return
        }
        MusicPlayerController.playQueue(this, tracks, startIndex = 0, startShuffled = shuffled, queueLabel = label)
    }

    private fun openDriveDialog(folderId: String?) {
        MusicSmartImportDialog(
            context = this,
            initialFolderId = folderId,
            onRequestLocalAudio = { localAudioPicker.launch(arrayOf("audio/*")) }
        ).show()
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
        popup.menu.add(0, 2, 3, "Sync Google Drive")
        popup.menu.add(0, 3, 4, "Add Local Audio")
        popup.menu.add(0, 4, 5, "Drive Sync Settings (GAS)")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                5 -> startActivity(MusicWallpaperDesignerActivity.createIntent(this))
                6 -> MusicLockOverlayService.openAccessibilitySettings(this)
                8 -> MusicCoverManagerSheet.show(this)
                2 -> MusicDriveDiffDialog.show(this, onOpenFolderBrowser = { openDriveDialog(null) })
                3 -> localAudioPicker.launch(arrayOf("audio/*"))
                4 -> MusicTrackEditDialog.showDriveConfigDialog(this)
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
