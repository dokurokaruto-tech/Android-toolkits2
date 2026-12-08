package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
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
        if (!isContextValidForGlide(imageView.context)) {
            return
        }
        val file = resolveExistingFile(path) ?: resolveExistingFile(fallbackPath)
        if (file == null) {
            runCatching { Glide.with(imageView).clear(imageView) }
            imageView.setImageDrawable(null)
            imageView.visibility = View.GONE
            placeholder?.visibility = View.VISIBLE
            return
        }
        placeholder?.visibility = View.GONE
        imageView.visibility = View.VISIBLE
        runCatching { Glide.with(imageView).load(file).centerCrop().into(imageView) }
    }

    private fun isContextValidForGlide(context: Context?): Boolean {
        var ctx = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) {
                return !ctx.isDestroyed && !ctx.isFinishing
            }
            ctx = ctx.baseContext
        }
        return ctx != null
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
            "${playlist.subtitle} · ${tracks.size} songs"
        } else {
            "${tracks.size} songs"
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
    private val onMoreClick: (MusicTrack, View) -> Unit,
    private val onStartDrag: ((RecyclerView.ViewHolder) -> Unit)? = null,
    private val onTrackLongPress: ((MusicTrack) -> Unit)? = null
) : RecyclerView.Adapter<MusicTrackAdapter.Holder>() {

    private var items: MutableList<MusicTrack> = mutableListOf()
    private var playingTrackId: String? = null
    private var reorderEnabled: Boolean = false

    fun submit(tracks: List<MusicTrack>, currentTrackId: String?, enableReorder: Boolean = false) {
        items = tracks.toMutableList()
        playingTrackId = currentTrackId
        reorderEnabled = enableReorder
        notifyDataSetChanged()
    }

    fun moveLocal(from: Int, to: Int) {
        if (from !in items.indices || to !in items.indices || from == to) {
            return
        }
        val moved = items.removeAt(from)
        items.add(to, moved)
        notifyItemMoved(from, to)
    }

    fun currentTrackIds(): List<String> = items.map { it.id }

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

    @SuppressLint("ClickableViewAccessibility")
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

        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos in items.indices) {
                onTrackClick(items[pos], items.toList(), pos)
            }
        }
        val longPressAction: (() -> Unit)? = if (
            onTrackLongPress != null && StationaryLongPressPolicy.canOpenTrackEditor(track)
        ) {
            {
                val pos = holder.bindingAdapterPosition
                if (pos in items.indices) {
                    onTrackLongPress.invoke(items[pos])
                }
            }
        } else {
            null
        }
        TrackLongPressHelper.bind(holder.itemView, longPressAction)
        holder.more.setOnClickListener { view ->
            val pos = holder.bindingAdapterPosition
            if (pos in items.indices) {
                onMoreClick(items[pos], view)
            }
        }

        val showHandle = reorderEnabled && onStartDrag != null
        holder.dragHandle.visibility = if (showHandle) View.VISIBLE else View.GONE
        if (showHandle) {
            holder.dragHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag?.invoke(holder)
                    return@setOnTouchListener true
                }
                false
            }
        } else {
            holder.dragHandle.setOnTouchListener(null)
        }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val art: ImageView = view.findViewById(R.id.iv_track_art)
        val placeholder: View = view.findViewById(R.id.iv_track_placeholder)
        val title: TextView = view.findViewById(R.id.tv_track_title)
        val subtitle: TextView = view.findViewById(R.id.tv_track_subtitle)
        val more: ImageButton = view.findViewById(R.id.btn_track_more)
        val dragHandle: ImageView = view.findViewById(R.id.iv_track_drag_handle)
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
            holder.status.text = "Open folder"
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
            holder.status.text = if (activePercent > 0) "Downloading $activePercent%" else "Downloading..."
            holder.action.setImageResource(R.drawable.ic_md3_download)
            holder.action.setColorFilter(ContextCompat.getColor(ctx, R.color.music_text_secondary))
            holder.action.isEnabled = false
        } else if (localTrack != null) {
            holder.status.text = "Downloaded · Tap to play"
            holder.action.setImageResource(R.drawable.ic_music_play)
            holder.action.setColorFilter(ContextCompat.getColor(ctx, R.color.music_accent))
            holder.action.isEnabled = true
            holder.action.setOnClickListener { onPlayLocal(localTrack) }
        } else {
            holder.status.text = "Not downloaded (${MusicDrivePolicy.extensionOf(entry.name).uppercase()})"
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
