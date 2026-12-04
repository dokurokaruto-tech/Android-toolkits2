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
        data object Favorites : DetailScreen()
        data object AllPlaylists : DetailScreen()
        data object LocalSongs : DetailScreen()
        data object AllTags : DetailScreen()
        data class Tag(val tagName: String) : DetailScreen()
        data class Playlist(val playlistId: String) : DetailScreen()
    }

    private var activeTabId: Int = R.id.music_nav_library
    private var detailScreen: DetailScreen? = null
    private var lastMiniArtPath: String? = null
    private var pendingCoverCallback: ((ByteArray) -> Unit)? = null

    private lateinit var tabHome: View
    private lateinit var tabLibrary: View
    private lateinit var tabSearch: View
    private lateinit var detailPanel: View
    private lateinit var bottomNav: BottomNavigationView

    private lateinit var tvFavCount: TextView
    private lateinit var tvPlaylistsCount: TextView
    private lateinit var tvLocalSongsCount: TextView
    private lateinit var tvTagsCount: TextView
    private lateinit var libraryPlaylistEmpty: View

    private lateinit var tvHomeDriveEmpty: View
    private lateinit var tvHomeTracksEmpty: View

    private lateinit var etSearch: EditText
    private lateinit var btnSearchClear: View
    private lateinit var tvSearchEmpty: View

    private lateinit var btnDetailAction: TextView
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

    private lateinit var libraryPlaylistAdapter: MusicPlaylistGridAdapter
    private lateinit var detailPlaylistAdapter: MusicPlaylistGridAdapter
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
            Toast.makeText(this@MusicActivity, "${count}曲を取り込みました", Toast.LENGTH_SHORT).show()
        }
    }

    private val coverImagePicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        val callback = pendingCoverCallback
        pendingCoverCallback = null
        if (uri == null || callback == null) {
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val bytes = MusicTrackEditor.readImageBytes(this@MusicActivity, uri)
            if (bytes == null) {
                Toast.makeText(this@MusicActivity, "画像の読み込みに失敗しました", Toast.LENGTH_SHORT).show()
                return@launch
            }
            callback(bytes)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_music)
        MusicLibraryStore.ensureLoaded(this)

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

        tvFavCount = findViewById(R.id.tv_favorites_count)
        tvPlaylistsCount = findViewById(R.id.tv_playlists_count)
        tvLocalSongsCount = findViewById(R.id.tv_local_songs_count)
        tvTagsCount = findViewById(R.id.tv_tags_count)
        libraryPlaylistEmpty = findViewById(R.id.layout_library_playlist_empty)

        tvHomeDriveEmpty = findViewById(R.id.tv_home_drive_empty)
        tvHomeTracksEmpty = findViewById(R.id.tv_home_tracks_empty)

        etSearch = findViewById(R.id.et_music_search)
        btnSearchClear = findViewById(R.id.btn_music_search_clear)
        tvSearchEmpty = findViewById(R.id.tv_music_search_empty)

        btnDetailAction = findViewById(R.id.btn_detail_action)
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
        libraryPlaylistAdapter = MusicPlaylistGridAdapter(
            onClick = { openDetail(DetailScreen.Playlist(it.id)) },
            onLongClick = { pl, anchor -> showPlaylistMenu(pl, anchor) }
        )
        findViewById<RecyclerView>(R.id.recycler_library_playlists).apply {
            layoutManager = GridLayoutManager(this@MusicActivity, PLAYLIST_GRID_COLUMNS)
            adapter = libraryPlaylistAdapter
        }

        detailPlaylistAdapter = MusicPlaylistGridAdapter(
            onClick = { openDetail(DetailScreen.Playlist(it.id)) },
            onLongClick = { pl, anchor -> showPlaylistMenu(pl, anchor) }
        )

        detailTrackAdapter = MusicTrackAdapter(
            onTrackClick = { _, list, idx -> MusicPlayerController.playQueue(this, list, idx) },
            onFavoriteClick = { MusicLibraryStore.toggleFavorite(this, it.id) },
            onMoreClick = { track, anchor -> showTrackMenu(track, anchor) }
        )

        detailTagAdapter = MusicTagListAdapter(
            onTagClick = { tag -> openDetail(DetailScreen.Tag(tag)) },
            onTagPlayClick = { tag -> playTracksForTag(tag, shuffled = false) }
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
            onTrackClick = { _, list, idx -> MusicPlayerController.playQueue(this, list, idx) },
            onFavoriteClick = { MusicLibraryStore.toggleFavorite(this, it.id) },
            onMoreClick = { track, anchor -> showTrackMenu(track, anchor) }
        )
        findViewById<RecyclerView>(R.id.recycler_home_recent_tracks).apply {
            layoutManager = LinearLayoutManager(this@MusicActivity)
            adapter = homeTrackAdapter
        }

        searchTrackAdapter = MusicTrackAdapter(
            onTrackClick = { _, list, idx -> MusicPlayerController.playQueue(this, list, idx) },
            onFavoriteClick = { MusicLibraryStore.toggleFavorite(this, it.id) },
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
        findViewById<View>(R.id.btn_empty_import_drive).setOnClickListener { openDriveDialog(null) }
        findViewById<View>(R.id.btn_library_add).setOnClickListener { showAddMenu(it) }

        findViewById<View>(R.id.row_music_favorites).setOnClickListener { openDetail(DetailScreen.Favorites) }
        findViewById<View>(R.id.row_music_playlists).setOnClickListener { openDetail(DetailScreen.AllPlaylists) }
        findViewById<View>(R.id.row_music_local_songs).setOnClickListener { openDetail(DetailScreen.LocalSongs) }
        findViewById<View>(R.id.row_music_tags).setOnClickListener { openDetail(DetailScreen.AllTags) }

        findViewById<View>(R.id.btn_detail_back).setOnClickListener { closeDetail() }
        findViewById<View>(R.id.btn_detail_play_all).setOnClickListener { playDetailTracks(shuffled = false) }
        findViewById<View>(R.id.btn_detail_shuffle).setOnClickListener { playDetailTracks(shuffled = true) }

        miniPlayer.setOnClickListener { openNowPlaying() }
        btnMiniPlayPause.setOnClickListener { MusicPlayerController.togglePlayPause(this) }
        findViewById<View>(R.id.btn_mini_next).setOnClickListener { MusicPlayerController.next(this) }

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
        tvFavCount.text = snap.favoriteTracks().size.toString()
        tvPlaylistsCount.text = snap.playlists.size.toString()
        tvLocalSongsCount.text = snap.tracks.size.toString()
        tvTagsCount.text = snap.allTagsWithCount().size.toString()

        libraryPlaylistAdapter.submit(snap)
        libraryPlaylistEmpty.visibility = if (snap.playlists.isEmpty()) View.VISIBLE else View.GONE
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
            DetailScreen.Favorites -> {
                val tracks = snap.favoriteTracks()
                cardDetailArt.visibility = View.GONE
                tvDetailTitle.text = getString(R.string.music_favorites)
                tvDetailSubtitle.text = "${tracks.size}曲"
                btnDetailAction.visibility = View.GONE
                detailPlayButtons.visibility = if (tracks.isEmpty()) View.GONE else View.VISIBLE
                showTrackDetailList(tracks, currentId, "ハートをタップしてお気に入りに追加できます。")
            }
            DetailScreen.LocalSongs -> {
                cardDetailArt.visibility = View.GONE
                tvDetailTitle.text = getString(R.string.music_local_songs)
                tvDetailSubtitle.text = "${snap.tracks.size}曲"
                btnDetailAction.visibility = View.VISIBLE
                btnDetailAction.text = "+ Import"
                btnDetailAction.setOnClickListener { openDriveDialog(null) }
                detailPlayButtons.visibility = if (snap.tracks.isEmpty()) View.GONE else View.VISIBLE
                showTrackDetailList(snap.tracks, currentId, "Google Drive または端末から曲を取り込んでください。")
            }
            DetailScreen.AllPlaylists -> {
                cardDetailArt.visibility = View.GONE
                tvDetailTitle.text = getString(R.string.music_playlists)
                tvDetailSubtitle.text = "${snap.playlists.size}件"
                btnDetailAction.visibility = View.VISIBLE
                btnDetailAction.text = "+ 作成"
                btnDetailAction.setOnClickListener { showCreatePlaylistDialog() }
                detailPlayButtons.visibility = View.GONE
                if (recyclerDetail.adapter !== detailPlaylistAdapter) {
                    recyclerDetail.layoutManager = GridLayoutManager(this, PLAYLIST_GRID_COLUMNS)
                    recyclerDetail.adapter = detailPlaylistAdapter
                }
                detailPlaylistAdapter.submit(snap)
                tvDetailEmpty.visibility = if (snap.playlists.isEmpty()) View.VISIBLE else View.GONE
                tvDetailEmpty.text = "プレイリストがまだありません。"
            }
            DetailScreen.AllTags -> {
                val tags = snap.allTagsWithCount()
                cardDetailArt.visibility = View.GONE
                tvDetailTitle.text = "音楽タグ"
                tvDetailSubtitle.text = "${tags.size}件（歌手・アルバムは自動付与）"
                btnDetailAction.visibility = View.GONE
                detailPlayButtons.visibility = View.GONE
                if (recyclerDetail.adapter !== detailTagAdapter) {
                    recyclerDetail.layoutManager = LinearLayoutManager(this)
                    recyclerDetail.adapter = detailTagAdapter
                }
                detailTagAdapter.submit(tags)
                tvDetailEmpty.visibility = if (tags.isEmpty()) View.VISIBLE else View.GONE
                tvDetailEmpty.text = "まだ音楽タグがありません。曲メニューからタグを追加できます。"
            }
            is DetailScreen.Tag -> {
                val tracks = snap.tracksWithTag(screen.tagName)
                cardDetailArt.visibility = View.GONE
                tvDetailTitle.text = "#${screen.tagName}"
                tvDetailSubtitle.text = "${tracks.size}曲"
                btnDetailAction.visibility = View.VISIBLE
                btnDetailAction.text = "タグ一覧"
                btnDetailAction.setOnClickListener { openDetail(DetailScreen.AllTags) }
                detailPlayButtons.visibility = if (tracks.isEmpty()) View.GONE else View.VISIBLE
                showTrackDetailList(tracks, currentId, "このタグが付いた曲はありません。")
            }
            is DetailScreen.Playlist -> {
                val playlist = snap.playlists.firstOrNull { it.id == screen.playlistId }
                if (playlist == null) {
                    closeDetail()
                    return
                }
                val tracks = snap.tracksForPlaylist(playlist)
                val cover = snap.coverPathForPlaylist(playlist)
                cardDetailArt.visibility = if (cover != null) View.VISIBLE else View.GONE
                if (cover != null) {
                    MusicArtworkBinder.bind(ivDetailArt, null, cover)
                }
                tvDetailTitle.text = playlist.name
                tvDetailSubtitle.text = if (playlist.subtitle.isNotBlank()) {
                    "${playlist.subtitle} · ${tracks.size}曲"
                } else {
                    "${tracks.size}曲"
                }
                btnDetailAction.visibility = View.VISIBLE
                if (!playlist.driveFolderId.isNullOrBlank()) {
                    btnDetailAction.text = "Drive同期"
                    btnDetailAction.setOnClickListener { openDriveDialog(playlist.driveFolderId) }
                } else {
                    btnDetailAction.text = "+ 曲を追加"
                    btnDetailAction.setOnClickListener { showPickTracksDialog(playlist) }
                }
                detailPlayButtons.visibility = if (tracks.isEmpty()) View.GONE else View.VISIBLE
                showTrackDetailList(tracks, currentId, "このプレイリストにはまだ曲がありません。")
            }
        }
    }

    private fun showTrackDetailList(tracks: List<MusicTrack>, currentId: String?, emptyMsg: String) {
        if (recyclerDetail.adapter !== detailTrackAdapter) {
            recyclerDetail.layoutManager = LinearLayoutManager(this)
            recyclerDetail.adapter = detailTrackAdapter
        }
        detailTrackAdapter.submit(tracks, currentId)
        tvDetailEmpty.visibility = if (tracks.isEmpty()) View.VISIBLE else View.GONE
        tvDetailEmpty.text = emptyMsg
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
        val tracks = when (val screen = detailScreen) {
            DetailScreen.Favorites -> snap.favoriteTracks()
            DetailScreen.LocalSongs -> snap.tracks
            is DetailScreen.Tag -> snap.tracksWithTag(screen.tagName)
            is DetailScreen.Playlist -> snap.playlists
                .firstOrNull { it.id == screen.playlistId }
                ?.let { snap.tracksForPlaylist(it) }
                .orEmpty()
            else -> emptyList()
        }
        if (tracks.isEmpty()) {
            return
        }
        MusicPlayerController.playQueue(this, tracks, startIndex = 0, startShuffled = shuffled)
    }

    private fun openDriveDialog(folderId: String?) {
        MusicDriveDialog(
            context = this,
            initialFolderId = folderId,
            onPlayTrack = { track ->
                val all = MusicLibraryStore.snapshot.value.tracks
                val idx = all.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
                MusicPlayerController.playQueue(this, all.ifEmpty { listOf(track) }, idx)
            },
            onRequestLocalAudio = { localAudioPicker.launch(arrayOf("audio/*")) }
        ).show()
    }

    private fun openNowPlaying() {
        if (MusicPlayerController.state.value.currentTrack == null) {
            return
        }
        MusicNowPlayingDialog(
            context = this,
            onAddToPlaylist = { track -> showAddToPlaylistDialog(track) },
            onEditTags = { track -> showEditTrackTagsDialog(track) }
        ).show()
    }

    private fun playTracksForTag(tagName: String, shuffled: Boolean) {
        val tracks = MusicLibraryStore.snapshot.value.tracksWithTag(tagName)
        if (tracks.isEmpty()) {
            Toast.makeText(this, "#$tagName の曲がありません", Toast.LENGTH_SHORT).show()
            return
        }
        MusicPlayerController.playQueue(this, tracks, startIndex = 0, startShuffled = shuffled)
        Toast.makeText(this, "#$tagName を再生（${tracks.size}曲）", Toast.LENGTH_SHORT).show()
    }

    private fun showAddMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 5, 0, "🎨 壁紙プレイヤーをデザイン")
        popup.menu.add(0, 1, 1, "新しいプレイリストを作成")
        popup.menu.add(0, 2, 2, "Google Drive フォルダを取り込む")
        popup.menu.add(0, 3, 3, "端末の音声ファイルを追加")
        popup.menu.add(0, 4, 4, "Google Drive 上書き設定 (GAS)")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                5 -> startActivity(MusicWallpaperDesignerActivity.createIntent(this))
                1 -> showCreatePlaylistDialog()
                2 -> openDriveDialog(null)
                3 -> localAudioPicker.launch(arrayOf("audio/*"))
                4 -> MusicTrackEditDialog.showDriveConfigDialog(this)
            }
            true
        }
        popup.show()
    }

    private fun showCreatePlaylistDialog(onCreated: (MusicPlaylist) -> Unit = {}) {
        val input = EditText(this).apply {
            hint = "プレイリスト名"
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("新しいプレイリスト")
            .setView(input)
            .setPositiveButton("作成") { _, _ ->
                val name = input.text?.toString().orEmpty().trim()
                if (name.isEmpty()) {
                    return@setPositiveButton
                }
                val pl = MusicLibraryStore.createPlaylist(this, name)
                onCreated(pl)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showPlaylistMenu(playlist: MusicPlaylist, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "名前を変更")
        if (!playlist.driveFolderId.isNullOrBlank()) {
            popup.menu.add(0, 2, 1, "Google Drive を開く")
        }
        popup.menu.add(0, 3, 2, "プレイリストを削除")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showRenamePlaylistDialog(playlist)
                2 -> openDriveDialog(playlist.driveFolderId)
                3 -> MusicLibraryStore.deletePlaylist(this, playlist.id)
            }
            true
        }
        popup.show()
    }

    private fun showRenamePlaylistDialog(playlist: MusicPlaylist) {
        val input = EditText(this).apply {
            setText(playlist.name)
            setSingleLine(true)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("プレイリスト名を変更")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                MusicLibraryStore.renamePlaylist(this, playlist.id, input.text?.toString().orEmpty())
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showTrackMenu(track: MusicTrack, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 5, 0, "🏷 音楽タグを編集")
        popup.menu.add(0, 4, 1, "曲情報・ジャケットを編集")
        popup.menu.add(0, 1, 2, "プレイリストに追加")
        val currentPlaylist = (detailScreen as? DetailScreen.Playlist)?.playlistId
        if (currentPlaylist != null) {
            popup.menu.add(0, 2, 3, "このプレイリストから外す")
        }
        popup.menu.add(0, 3, 4, "端末から曲を削除")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                5 -> showEditTrackTagsDialog(track)
                4 -> openTrackEditor(track)
                1 -> showAddToPlaylistDialog(track)
                2 -> if (currentPlaylist != null) {
                    MusicLibraryStore.removeTrackFromPlaylist(this, currentPlaylist, track.id)
                }
                3 -> confirmDeleteTrack(track)
            }
            true
        }
        popup.show()
    }

    private fun showEditTrackTagsDialog(track: MusicTrack) {
        val dp = resources.displayMetrics.density
        val pad = (18 * dp).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val autoTags = track.autoTags()
        val tvAuto = TextView(this).apply {
            text = if (autoTags.isNotEmpty()) {
                "自動タグ（歌手・アルバム）:\n" + autoTags.joinToString(" ") { "#$it" }
            } else {
                "自動タグ: なし"
            }
            textSize = 12f
            setTextColor(android.graphics.Color.parseColor("#A0A6B8"))
        }
        container.addView(tvAuto)

        val etTags = EditText(this).apply {
            hint = "例: ポップス, カワイイ系, 作業用"
            setText(track.tags.joinToString(", "))
            setSingleLine(false)
        }
        container.addView(etTags)

        val existingCustom = MusicLibraryStore.snapshot.value.allCustomTags()
        if (existingCustom.isNotEmpty()) {
            val tvSuggest = TextView(this).apply {
                text = "既存タグ（タップで追加）: " + existingCustom.take(12).joinToString(" ") { "#$it" }
                textSize = 11f
                setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                setPadding(0, (8 * dp).toInt(), 0, 0)
            }
            tvSuggest.setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("既存タグを選択")
                    .setItems(existingCustom.toTypedArray()) { _, which ->
                        val picked = existingCustom[which]
                        val cur = etTags.text.toString().trim()
                        val next = if (cur.isEmpty()) picked else "$cur, $picked"
                        etTags.setText(next)
                        etTags.setSelection(next.length)
                    }
                    .show()
            }
            container.addView(tvSuggest)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("音楽タグを編集: ${track.title}")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                val custom = etTags.text?.toString().orEmpty()
                    .split(',', '、', '\n')
                    .map { it.trim().removePrefix("#").trim() }
                    .filter { it.isNotEmpty() }
                MusicLibraryStore.updateTrackTags(this, track.id, custom)
                Toast.makeText(this, "音楽タグを保存しました（Drive自動同期予約済み）", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun openTrackEditor(track: MusicTrack) {
        MusicTrackEditDialog(
            context = this,
            track = track,
            onPickImage = { onPicked ->
                pendingCoverCallback = onPicked
                coverImagePicker.launch("image/*")
            }
        ).show()
    }

    private fun showAddToPlaylistDialog(track: MusicTrack) {
        val playlists = MusicLibraryStore.snapshot.value.playlists
        val names = playlists.map { it.name }.toTypedArray() + arrayOf("+ 新しいプレイリストを作成")
        AlertDialog.Builder(this)
            .setTitle("プレイリストに追加")
            .setItems(names) { _, which ->
                if (which == playlists.size) {
                    showCreatePlaylistDialog { created ->
                        MusicLibraryStore.addTracksToPlaylist(this, created.id, listOf(track.id))
                        Toast.makeText(this, "「${created.name}」に追加しました", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    val pl = playlists[which]
                    MusicLibraryStore.addTracksToPlaylist(this, pl.id, listOf(track.id))
                    Toast.makeText(this, "「${pl.name}」に追加しました", Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }

    private fun showPickTracksDialog(playlist: MusicPlaylist) {
        val allTracks = MusicLibraryStore.snapshot.value.tracks
        if (allTracks.isEmpty()) {
            Toast.makeText(this, "追加できる曲がありません", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = allTracks.map { "${it.title} - ${it.artist}" }.toTypedArray()
        val checked = BooleanArray(allTracks.size) { allTracks[it].id in playlist.trackIds }
        AlertDialog.Builder(this)
            .setTitle("曲を選択")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("保存") { _, _ ->
                val selectedIds = allTracks.filterIndexed { i, _ -> checked[i] }.map { it.id }
                val removedIds = playlist.trackIds.filterNot { it in selectedIds }
                removedIds.forEach { MusicLibraryStore.removeTrackFromPlaylist(this, playlist.id, it) }
                MusicLibraryStore.addTracksToPlaylist(this, playlist.id, selectedIds)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun confirmDeleteTrack(track: MusicTrack) {
        MaterialAlertDialogBuilder(this)
            .setTitle("曲を削除")
            .setMessage("「${track.title}」のダウンロード済みファイルを削除しますか？")
            .setPositiveButton("削除") { _, _ ->
                MusicLibraryStore.deleteTrack(this, track.id)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }
}
