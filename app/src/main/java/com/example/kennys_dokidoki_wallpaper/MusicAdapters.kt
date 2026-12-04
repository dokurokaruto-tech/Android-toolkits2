package com.example.kennys_dokidoki_wallpaper

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import java.io.File

/**
 * ミュージック画面で使うアートワーク読み込み共通ヘルパー。
 */
internal object MusicArtworkBinder {

    fun bind(
        imageView: ImageView,
        placeholder: View?,
        path: String?,
        fallbackPath: String? = null
    ) {
        val file = resolveExistingFile(path) ?: resolveExistingFile(fallbackPath)
        if (file == null) {
            Glide.with(imageView).clear(imageView)
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            placeholder?.visibility = View.VISIBLE
            return
        }
        placeholder?.visibility = View.GONE
        imageView.visibility = View.VISIBLE
        Glide.with(imageView).load(file).centerCrop().into(imageView)
    }

    private fun resolveExistingFile(path: String?): File? {
        if (path.isNullOrBlank()) {
            return null
        }
        val file = File(path)
        return if (file.isFile) file else null
    }
}

/**
 * Library 画面下部・Playlists 画面の 2列正方形プレイリストグリッド用アダプター。
 */
internal class MusicPlaylistGridAdapter(
    private val onClick: (MusicPlaylist) -> Unit,
    private val onLongClick: (MusicPlaylist, View) -> Unit
) : RecyclerView.Adapter<MusicPlaylistGridAdapter.Holder>() {

    private var items: List<MusicPlaylist> = emptyList()
    private var snapshot: MusicLibrarySnapshot = MusicLibrarySnapshot()

    fun submit(newSnapshot: MusicLibrarySnapshot, list: List<MusicPlaylist> = newSnapshot.playlists) {
        snapshot = newSnapshot
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_music_playlist_grid, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val playlist = items[position]
        val tracks = snapshot.tracksForPlaylist(playlist)
        val coverPath = snapshot.coverPathForPlaylist(playlist)

        holder.title.text = playlist.name
        holder.subtitle.text = if (playlist.subtitle.isNotBlank()) {
            "${playlist.subtitle} · ${tracks.size}曲"
        } else {
            "${tracks.size}曲"
        }
        MusicArtworkBinder.bind(holder.art, holder.placeholder, coverPath)

        holder.itemView.setOnClickListener { onClick(playlist) }
        holder.itemView.setOnLongClickListener { view ->
            onLongClick(playlist, view)
            true
        }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val art: ImageView = view.findViewById(R.id.iv_playlist_art)
        val placeholder: View = view.findViewById(R.id.iv_playlist_placeholder)
        val title: TextView = view.findViewById(R.id.tv_playlist_title)
        val subtitle: TextView = view.findViewById(R.id.tv_playlist_subtitle)
    }
}

/**
 * 楽曲リスト（Favorites / Local Songs / Playlist詳細 / Search / Home）用アダプター。
 */
internal class MusicTrackAdapter(
    private val onTrackClick: (MusicTrack, List<MusicTrack>, Int) -> Unit,
    private val onFavoriteClick: (MusicTrack) -> Unit,
    private val onMoreClick: (MusicTrack, View) -> Unit
) : RecyclerView.Adapter<MusicTrackAdapter.Holder>() {

    private var items: List<MusicTrack> = emptyList()
    private var playingTrackId: String? = null

    fun submit(tracks: List<MusicTrack>, currentTrackId: String?) {
        items = tracks
        playingTrackId = currentTrackId
        notifyDataSetChanged()
    }

    fun updatePlaying(currentTrackId: String?) {
        if (playingTrackId == currentTrackId) {
            return
        }
        playingTrackId = currentTrackId
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_music_track, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val track = items[position]
        val ctx = holder.itemView.context
        val isPlaying = track.id == playingTrackId

        holder.title.text = track.title
        holder.title.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (isPlaying) R.color.music_accent else R.color.music_text_primary
            )
        )
        val duration = if (track.durationMs > 0L) {
            " · ${MusicDrivePolicy.formatDuration(track.durationMs)}"
        } else {
            ""
        }
        holder.subtitle.text = "${track.artist}$duration"

        MusicArtworkBinder.bind(holder.art, holder.placeholder, track.thumbPath, track.artPath)

        holder.favorite.setImageResource(
            if (track.isFavorite) R.drawable.ic_music_heart else R.drawable.ic_music_heart_outline
        )
        holder.favorite.setColorFilter(
            ContextCompat.getColor(
                ctx,
                if (track.isFavorite) R.color.music_accent else R.color.music_text_secondary
            )
        )

        holder.itemView.setOnClickListener { onTrackClick(track, items, position) }
        holder.favorite.setOnClickListener { onFavoriteClick(track) }
        holder.more.setOnClickListener { view -> onMoreClick(track, view) }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val art: ImageView = view.findViewById(R.id.iv_track_art)
        val placeholder: View = view.findViewById(R.id.iv_track_placeholder)
        val title: TextView = view.findViewById(R.id.tv_track_title)
        val subtitle: TextView = view.findViewById(R.id.tv_track_subtitle)
        val favorite: ImageButton = view.findViewById(R.id.btn_track_favorite)
        val more: ImageButton = view.findViewById(R.id.btn_track_more)
    }
}

/**
 * Google Drive フォルダ内のサブフォルダ・音声トラック一覧アダプター。
 */
internal class MusicDriveEntryAdapter(
    private val onFolderOpen: (DriveRemoteEntry) -> Unit,
    private val onToggleSelect: (DriveRemoteEntry) -> Unit,
    private val onDownloadOne: (DriveRemoteEntry) -> Unit,
    private val onPlayLocal: (MusicTrack) -> Unit
) : RecyclerView.Adapter<MusicDriveEntryAdapter.Holder>() {

    private var entries: List<DriveRemoteEntry> = emptyList()
    private var selectedIds: Set<String> = emptySet()
    private var downloadedByDriveId: Map<String, MusicTrack> = emptyMap()
    private var activeDownloadId: String? = null
    private var activePercent: Int = 0

    fun submit(
        newEntries: List<DriveRemoteEntry>,
        newSelected: Set<String>,
        downloaded: Map<String, MusicTrack>,
        downloadingId: String?,
        downloadingPercent: Int
    ) {
        entries = newEntries
        selectedIds = newSelected
        downloadedByDriveId = downloaded
        activeDownloadId = downloadingId
        activePercent = downloadingPercent
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_music_drive_entry, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = entries.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val entry = entries[position]
        val ctx = holder.itemView.context

        holder.name.text = entry.name

        if (entry.kind == DriveEntryKind.FOLDER) {
            holder.checkbox.visibility = View.INVISIBLE
            holder.icon.setImageResource(R.drawable.ic_music_folder_outline)
            holder.icon.setColorFilter(ContextCompat.getColor(ctx, R.color.music_accent))
            holder.status.text = "フォルダを開く"
            holder.action.setImageResource(R.drawable.ic_music_chevron_right)
            holder.action.setColorFilter(ContextCompat.getColor(ctx, R.color.music_text_secondary))
            holder.itemView.setOnClickListener { onFolderOpen(entry) }
            holder.action.setOnClickListener { onFolderOpen(entry) }
            return
        }

        val localTrack = downloadedByDriveId[entry.id]
        val isDownloading = entry.id == activeDownloadId

        holder.checkbox.visibility = View.VISIBLE
        holder.checkbox.setOnCheckedChangeListener(null)
        holder.checkbox.isChecked = entry.id in selectedIds
        holder.checkbox.setOnClickListener { onToggleSelect(entry) }

        holder.icon.setImageResource(R.drawable.ic_home_music)
        holder.icon.setColorFilter(
            ContextCompat.getColor(
                ctx,
                if (localTrack != null) R.color.music_accent else R.color.music_text_secondary
            )
        )

        if (isDownloading) {
            holder.status.text = if (activePercent > 0) "ダウンロード中 $activePercent%" else "ダウンロード中..."
            holder.action.setImageResource(R.drawable.ic_md3_download)
            holder.action.setColorFilter(ContextCompat.getColor(ctx, R.color.music_text_secondary))
            holder.action.isEnabled = false
        } else if (localTrack != null) {
            holder.status.text = "ダウンロード済 · タップで再生"
            holder.action.setImageResource(R.drawable.ic_music_play)
            holder.action.setColorFilter(ContextCompat.getColor(ctx, R.color.music_accent))
            holder.action.isEnabled = true
            holder.action.setOnClickListener { onPlayLocal(localTrack) }
        } else {
            holder.status.text = "未ダウンロード (${MusicDrivePolicy.extensionOf(entry.name).uppercase()})"
            holder.action.setImageResource(R.drawable.ic_md3_download)
            holder.action.setColorFilter(ContextCompat.getColor(ctx, R.color.music_accent))
            holder.action.isEnabled = true
            holder.action.setOnClickListener { onDownloadOne(entry) }
        }

        holder.itemView.setOnClickListener { onToggleSelect(entry) }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val checkbox: CheckBox = view.findViewById(R.id.cb_drive_entry)
        val icon: ImageView = view.findViewById(R.id.iv_drive_entry_icon)
        val name: TextView = view.findViewById(R.id.tv_drive_entry_name)
        val status: TextView = view.findViewById(R.id.tv_drive_entry_status)
        val action: ImageButton = view.findViewById(R.id.btn_drive_entry_action)
    }
}

/**
 * 登録済み Google Drive フォルダ一覧アダプター（Home / Driveダイアログ共用）。
 */
internal class MusicSavedDriveAdapter(
    private val onOpen: (DriveFolderSource) -> Unit,
    private val onDelete: (DriveFolderSource) -> Unit
) : RecyclerView.Adapter<MusicSavedDriveAdapter.Holder>() {

    private var items: List<DriveFolderSource> = emptyList()

    fun submit(list: List<DriveFolderSource>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_music_drive_folder, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val folder = items[position]
        holder.name.text = folder.name
        holder.id.text = folder.url
        holder.itemView.setOnClickListener { onOpen(folder) }
        holder.delete.setOnClickListener { onDelete(folder) }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.tv_saved_drive_name)
        val id: TextView = view.findViewById(R.id.tv_saved_drive_id)
        val delete: ImageButton = view.findViewById(R.id.btn_saved_drive_delete)
    }
}
