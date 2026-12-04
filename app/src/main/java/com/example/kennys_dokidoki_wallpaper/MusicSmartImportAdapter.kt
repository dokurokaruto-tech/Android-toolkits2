package com.example.kennys_dokidoki_wallpaper

import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import java.io.File

internal data class MissingRemoteTrack(
    val folderId: String,
    val folderName: String,
    val entry: DriveRemoteEntry,
    val coverEntry: DriveRemoteEntry?,
    val folderCoverLocalPath: String?
) {
    fun displayTitle(): String {
        val raw = entry.name.trim()
        val dot = raw.lastIndexOf('.')
        return if (dot > 0) raw.substring(0, dot) else raw
    }
}

/**
 * 未取り込みの楽曲をジャケット主体の2列カードで見やすく表示するアダプター。
 */
internal class MusicSmartImportAdapter(
    private val onAddSingle: (MissingRemoteTrack) -> Unit
) : RecyclerView.Adapter<MusicSmartImportAdapter.ViewHolder>() {

    private var items: List<MissingRemoteTrack> = emptyList()
    private var activeDownloadIds: Set<String> = emptySet()
    private var completedTrackMap: Map<String, MusicTrack> = emptyMap()
    private val remoteThumbMap = HashMap<String, String>()

    fun submit(
        list: List<MissingRemoteTrack>,
        downloadingFileIds: Set<String>,
        completedByDriveId: Map<String, MusicTrack>,
        remoteThumbs: Map<String, String> = emptyMap()
    ) {
        items = list
        activeDownloadIds = downloadingFileIds
        completedTrackMap = completedByDriveId
        if (remoteThumbs.isNotEmpty()) {
            remoteThumbMap.putAll(remoteThumbs)
        }
        notifyDataSetChanged()
    }

    fun updateRemoteThumb(fileId: String, thumbPath: String) {
        remoteThumbMap[fileId] = thumbPath
        val index = items.indexOfFirst { it.entry.id == fileId }
        if (index >= 0) {
            notifyItemChanged(index)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val ctx = parent.context
        val dp = ctx.resources.displayMetrics.density

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                val m = (6 * dp).toInt()
                setMargins(m, m, m, (10 * dp).toInt())
            }
            background = GradientDrawable().apply {
                cornerRadius = 16 * dp
                setColor(0xFF1A1920.toInt())
            }
            setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt())
        }

        val artContainer = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (148 * dp).toInt()
            )
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(0xFF262430.toInt())
            }
            clipToOutline = true
        }

        val ivPlaceholder = ImageView(ctx).apply {
            val s = (44 * dp).toInt()
            layoutParams = FrameLayout.LayoutParams(s, s, Gravity.CENTER)
            setImageResource(R.drawable.ic_home_music)
            setColorFilter(Color.parseColor("#8E8A9B"))
        }

        val ivArt = ImageView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }

        val tvBadge = TextView(ctx).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = (8 * dp).toInt()
                marginEnd = (8 * dp).toInt()
            }
        }

        artContainer.addView(ivPlaceholder)
        artContainer.addView(ivArt)
        artContainer.addView(tvBadge)
        card.addView(artContainer)

        val tvTitle = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 13.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
            }
        }
        val tvSub = TextView(ctx).apply {
            setTextColor(Color.parseColor("#9A96A8"))
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2 * dp).toInt()
            }
        }

        card.addView(tvTitle)
        card.addView(tvSub)
        return ViewHolder(card, ivArt, ivPlaceholder, tvBadge, tvTitle, tvSub)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        val dp = holder.itemView.resources.displayMetrics.density
        val downloaded = completedTrackMap[item.entry.id]
        val isDownloading = item.entry.id in activeDownloadIds

        holder.tvTitle.text = downloaded?.title?.ifBlank { item.displayTitle() } ?: item.displayTitle()
        holder.tvSub.text = downloaded?.artist?.ifBlank { item.folderName } ?: item.folderName

        // ジャケット表示（DL済み実ジャケット → クラウド先頭抽出サムネ → フォルダカバー）
        val artPath = downloaded?.thumbPath
            ?: downloaded?.artPath
            ?: remoteThumbMap[item.entry.id]
            ?: item.folderCoverLocalPath
        val artFile = artPath?.let { File(it) }
        if (artFile != null && artFile.isFile) {
            holder.ivPlaceholder.visibility = View.GONE
            holder.ivArt.visibility = View.VISIBLE
            Glide.with(holder.ivArt.context).load(artFile).centerCrop().into(holder.ivArt)
        } else {
            Glide.with(holder.ivArt.context).clear(holder.ivArt)
            holder.ivArt.visibility = View.GONE
            holder.ivPlaceholder.visibility = View.VISIBLE
        }

        when {
            downloaded != null -> {
                holder.tvBadge.visibility = View.VISIBLE
                holder.tvBadge.text = "✓ Added"
                holder.tvBadge.background = pillDrawable(0xCC2E7D32.toInt(), dp)
                holder.itemView.setOnClickListener(null)
            }
            isDownloading -> {
                holder.tvBadge.visibility = View.VISIBLE
                holder.tvBadge.text = "Adding"
                holder.tvBadge.background = pillDrawable(0xCC6750A4.toInt(), dp)
                holder.itemView.setOnClickListener(null)
            }
            else -> {
                holder.tvBadge.visibility = View.VISIBLE
                holder.tvBadge.text = "+ Add"
                holder.tvBadge.background = pillDrawable(0xB3000000.toInt(), dp)
                holder.itemView.setOnClickListener { onAddSingle(item) }
            }
        }
    }

    override fun getItemCount(): Int = items.size

    private fun pillDrawable(color: Int, dp: Float): GradientDrawable = GradientDrawable().apply {
        cornerRadius = 12 * dp
        setColor(color)
    }

    class ViewHolder(
        itemView: View,
        val ivArt: ImageView,
        val ivPlaceholder: View,
        val tvBadge: TextView,
        val tvTitle: TextView,
        val tvSub: TextView
    ) : RecyclerView.ViewHolder(itemView)
}
