package com.example.kennys_dokidoki_wallpaper

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide

internal sealed class SearchListRow {
    data class SectionHeader(
        val title: String,
        val subtitle: String = "",
        val badgeColor: Int? = null,
        val loading: Boolean = false
    ) : SearchListRow()

    data class LocalTrackRow(
        val track: MusicTrack,
        val indexInLocal: Int
    ) : SearchListRow()

    data class OnlineTrackRow(
        val item: OnlineTrackResult
    ) : SearchListRow()

    data class StatusRow(
        val message: String
    ) : SearchListRow()
}

/**
 * Search タブ用の Apple Music 風統合アダプター。
 * 常に端末内ライブラリを上部に表示し、有効化されたアドオン（YouTube Music / SoundCloud）の
 * オンライン検索結果をその下にセクション表示する。
 */
internal class MusicUnifiedSearchAdapter(
    private val onLocalTrackClick: (MusicTrack, List<MusicTrack>, Int) -> Unit,
    private val onLocalMoreClick: (MusicTrack, View) -> Unit,
    private val onOnlineTrackClick: (OnlineTrackResult) -> Unit,
    private val onOnlineDownloadClick: (OnlineTrackResult) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_LOCAL = 1
        private const val TYPE_ONLINE = 2
        private const val TYPE_STATUS = 3
    }

    private var rows: List<SearchListRow> = emptyList()
    private var localTracks: List<MusicTrack> = emptyList()
    private var playingTrackId: String? = null
    private var loadingStreamId: String? = null
    private var downloadingIds: Set<String> = emptySet()
    private var downloadedSourceIds: Set<String> = emptySet()

    fun submit(
        newRows: List<SearchListRow>,
        currentLocalTracks: List<MusicTrack>,
        currentTrackId: String?,
        resolvingStreamId: String?,
        activeDownloadingIds: Set<String>,
        libraryDownloadedIds: Set<String>
    ) {
        rows = newRows
        localTracks = currentLocalTracks
        playingTrackId = currentTrackId
        loadingStreamId = resolvingStreamId
        downloadingIds = activeDownloadingIds
        downloadedSourceIds = libraryDownloadedIds
        notifyDataSetChanged()
    }

    fun updatePlaying(currentTrackId: String?) {
        if (playingTrackId != currentTrackId) {
            playingTrackId = currentTrackId
            notifyDataSetChanged()
        }
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is SearchListRow.SectionHeader -> TYPE_HEADER
        is SearchListRow.LocalTrackRow -> TYPE_LOCAL
        is SearchListRow.OnlineTrackRow -> TYPE_ONLINE
        is SearchListRow.StatusRow -> TYPE_STATUS
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        val dp = ctx.resources.displayMetrics.density
        return when (viewType) {
            TYPE_HEADER -> {
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(0, (16 * dp).toInt(), 0, (8 * dp).toInt())
                }
                val dot = View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams((8 * dp).toInt(), (8 * dp).toInt()).apply {
                        marginEnd = (8 * dp).toInt()
                    }
                    visibility = View.GONE
                }
                val tvTitle = TextView(ctx).apply {
                    textSize = 18f
                    setTextColor(Color.WHITE)
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    letterSpacing = -0.01f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvSub = TextView(ctx).apply {
                    textSize = 12f
                    setTextColor(0xFF8E8E93.toInt())
                }
                val pb = ProgressBar(ctx).apply {
                    isIndeterminate = true
                    layoutParams = LinearLayout.LayoutParams((16 * dp).toInt(), (16 * dp).toInt()).apply {
                        marginStart = (8 * dp).toInt()
                    }
                    visibility = View.GONE
                }
                row.addView(dot)
                row.addView(tvTitle)
                row.addView(tvSub)
                row.addView(pb)
                HeaderHolder(row, dot, tvTitle, tvSub, pb)
            }
            TYPE_LOCAL -> {
                val view = LayoutInflater.from(ctx).inflate(R.layout.item_music_track, parent, false)
                LocalHolder(view)
            }
            TYPE_ONLINE -> {
                val root = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
                }
                val artBox = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams((50 * dp).toInt(), (50 * dp).toInt()).apply {
                        marginEnd = (12 * dp).toInt()
                    }
                    background = GradientDrawable().apply {
                        cornerRadius = 10 * dp
                        setColor(0xFF25242B.toInt())
                    }
                    clipToOutline = true
                }
                val tvPlaceholder = TextView(ctx).apply {
                    text = "♪"
                    textSize = 18f
                    setTextColor(0xFF8E8E93.toInt())
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val ivArt = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val pbStream = ProgressBar(ctx).apply {
                    isIndeterminate = true
                    setPadding((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
                    setBackgroundColor(0x99000000.toInt())
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    visibility = View.GONE
                }
                artBox.addView(tvPlaceholder)
                artBox.addView(ivArt)
                artBox.addView(pbStream)
                root.addView(artBox)

                val infoCol = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = (8 * dp).toInt()
                    }
                }
                val tvTitle = TextView(ctx).apply {
                    textSize = 15f
                    setTextColor(Color.WHITE)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val tvSubtitle = TextView(ctx).apply {
                    textSize = 12.5f
                    setTextColor(0xFF8E8E93.toInt())
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, (2 * dp).toInt(), 0, 0)
                }
                infoCol.addView(tvTitle)
                infoCol.addView(tvSubtitle)
                root.addView(infoCol)

                val dlBox = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        (32 * dp).toInt()
                    )
                }
                val btnDownload = TextView(ctx).apply {
                    text = "↓ DL"
                    textSize = 12f
                    setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                    gravity = Gravity.CENTER
                    setPadding((11 * dp).toInt(), 0, (11 * dp).toInt(), 0)
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
                val pbDownload = ProgressBar(ctx).apply {
                    isIndeterminate = true
                    layoutParams = FrameLayout.LayoutParams((22 * dp).toInt(), (22 * dp).toInt(), Gravity.CENTER)
                    visibility = View.GONE
                }
                dlBox.addView(btnDownload)
                dlBox.addView(pbDownload)
                root.addView(dlBox)

                OnlineHolder(root, ivArt, tvPlaceholder, pbStream, tvTitle, tvSubtitle, btnDownload, pbDownload)
            }
            else -> {
                val tv = TextView(ctx).apply {
                    textSize = 13f
                    setTextColor(0xFF8E8E93.toInt())
                    gravity = Gravity.CENTER
                    setPadding((12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt())
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
                StatusHolder(tv)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = rows[position]
        val ctx = holder.itemView.context
        val dp = ctx.resources.displayMetrics.density
        val accent = ContextCompat.getColor(ctx, R.color.music_accent)

        when (row) {
            is SearchListRow.SectionHeader -> {
                val h = holder as HeaderHolder
                h.tvTitle.text = row.title
                h.tvSub.text = row.subtitle
                h.tvSub.visibility = if (row.subtitle.isBlank()) View.GONE else View.VISIBLE
                h.pb.visibility = if (row.loading) View.VISIBLE else View.GONE
                if (row.badgeColor != null) {
                    h.dot.visibility = View.VISIBLE
                    h.dot.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(row.badgeColor)
                    }
                } else {
                    h.dot.visibility = View.GONE
                }
            }
            is SearchListRow.LocalTrackRow -> {
                val h = holder as LocalHolder
                val track = row.track
                val isPlaying = track.id == playingTrackId
                h.title.text = track.title
                h.title.setTextColor(
                    if (isPlaying) accent else ContextCompat.getColor(ctx, R.color.music_text_primary)
                )
                h.subtitle.text = if (track.album.isNotBlank()) {
                    "${track.artist} · ${track.album}"
                } else {
                    track.artist
                }
                h.dragHandle.visibility = View.GONE
                MusicArtworkBinder.bind(h.art, h.placeholder, track.thumbPath, track.artPath)
                h.itemView.setOnClickListener {
                    onLocalTrackClick(track, localTracks, row.indexInLocal)
                }
                h.more.setOnClickListener { view ->
                    onLocalMoreClick(track, view)
                }
            }
            is SearchListRow.OnlineTrackRow -> {
                val h = holder as OnlineHolder
                val item = row.item
                val isStreamingNow = playingTrackId == "stream_${item.id}"
                val isResolving = loadingStreamId == item.id
                val isDownloading = item.id in downloadingIds
                val isDownloaded = "dl_${item.addon.id}_${item.sourceId}" in downloadedSourceIds

                h.tvTitle.text = item.title
                h.tvTitle.setTextColor(if (isStreamingNow) accent else Color.WHITE)

                val metaParts = ArrayList<String>(3)
                if (item.artist.isNotBlank()) metaParts.add(item.artist)
                if (item.album.isNotBlank()) metaParts.add(item.album)
                if (item.durationMs > 0L) metaParts.add(MusicDrivePolicy.formatDuration(item.durationMs))
                h.tvSubtitle.text = metaParts.joinToString(" · ")

                h.pbStream.visibility = if (isResolving) View.VISIBLE else View.GONE

                if (!item.artworkUrl.isNullOrBlank()) {
                    h.tvPlaceholder.visibility = View.GONE
                    h.ivArt.visibility = View.VISIBLE
                    runCatching {
                        Glide.with(h.ivArt).load(item.artworkUrl).centerCrop().into(h.ivArt)
                    }
                } else {
                    runCatching { Glide.with(h.ivArt).clear(h.ivArt) }
                    h.ivArt.setImageDrawable(null)
                    h.ivArt.visibility = View.GONE
                    h.tvPlaceholder.visibility = View.VISIBLE
                }

                when {
                    isDownloading -> {
                        h.btnDownload.visibility = View.INVISIBLE
                        h.pbDownload.visibility = View.VISIBLE
                    }
                    isDownloaded -> {
                        h.pbDownload.visibility = View.GONE
                        h.btnDownload.visibility = View.VISIBLE
                        h.btnDownload.text = "✓ DL済"
                        h.btnDownload.setTextColor(0xFF30D158.toInt())
                        h.btnDownload.background = GradientDrawable().apply {
                            cornerRadius = 16 * dp
                            setColor(0x2230D158)
                        }
                        h.btnDownload.setOnClickListener(null)
                    }
                    else -> {
                        h.pbDownload.visibility = View.GONE
                        h.btnDownload.visibility = View.VISIBLE
                        h.btnDownload.text = "↓ DL"
                        h.btnDownload.setTextColor(accent)
                        h.btnDownload.background = GradientDrawable().apply {
                            cornerRadius = 16 * dp
                            setColor(0x22FA2D48)
                        }
                        h.btnDownload.setOnClickListener { onOnlineDownloadClick(item) }
                    }
                }

                h.itemView.setOnClickListener {
                    if (!isResolving) {
                        onOnlineTrackClick(item)
                    }
                }
            }
            is SearchListRow.StatusRow -> {
                (holder as StatusHolder).tv.text = row.message
            }
        }
    }

    private class HeaderHolder(
        view: View,
        val dot: View,
        val tvTitle: TextView,
        val tvSub: TextView,
        val pb: ProgressBar
    ) : RecyclerView.ViewHolder(view)

    private class LocalHolder(view: View) : RecyclerView.ViewHolder(view) {
        val dragHandle: ImageView = view.findViewById(R.id.iv_track_drag_handle)
        val art: ImageView = view.findViewById(R.id.iv_track_art)
        val placeholder: View = view.findViewById(R.id.iv_track_placeholder)
        val title: TextView = view.findViewById(R.id.tv_track_title)
        val subtitle: TextView = view.findViewById(R.id.tv_track_subtitle)
        val more: ImageButton = view.findViewById(R.id.btn_track_more)
    }

    private class OnlineHolder(
        view: View,
        val ivArt: ImageView,
        val tvPlaceholder: TextView,
        val pbStream: ProgressBar,
        val tvTitle: TextView,
        val tvSubtitle: TextView,
        val btnDownload: TextView,
        val pbDownload: ProgressBar
    ) : RecyclerView.ViewHolder(view)

    private class StatusHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)
}
