package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/**
 * Library 画面の「Favorite List」2列正方形ジャケットグリッド用アダプター。
 * 編集モード時は Apple Music 風にカードを直接ドラッグして並び替えられる。
 */
internal class MusicFavoriteTagGridAdapter(
    private val onClick: (String) -> Unit,
    private val onLongClick: (String, View) -> Unit,
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit = {}
) : RecyclerView.Adapter<MusicFavoriteTagGridAdapter.Holder>() {

    private var tags: MutableList<String> = mutableListOf()
    private var snapshot: MusicLibrarySnapshot = MusicLibrarySnapshot()
    var reorderMode: Boolean = false
        private set

    fun submit(newSnapshot: MusicLibrarySnapshot) {
        snapshot = newSnapshot
        tags = newSnapshot.favoriteListTags.toMutableList()
        notifyDataSetChanged()
    }

    fun setReorderMode(enabled: Boolean) {
        if (reorderMode == enabled) return
        reorderMode = enabled
        notifyDataSetChanged()
    }

    fun currentTags(): List<String> = tags.toList()

    fun moveLocal(from: Int, to: Int) {
        if (from !in tags.indices || to !in tags.indices || from == to) return
        val item = tags.removeAt(from)
        tags.add(to, item)
        notifyItemMoved(from, to)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_music_playlist_grid, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = tags.size

    @SuppressLint("ClickableViewAccessibility")
    override fun onBindViewHolder(holder: Holder, position: Int) {
        val tag = tags[position]
        val tracks = snapshot.tracksWithTag(tag)
        val coverPath = snapshot.coverPathForTag(tag)

        holder.title.text = if (reorderMode) "≡  $tag" else tag
        holder.subtitle.text = if (reorderMode) "ドラッグで並べ替え" else "${tracks.size} songs"
        MusicArtworkBinder.bind(holder.art, holder.placeholder, coverPath)

        val targetScale = if (reorderMode) 0.96f else 1f
        holder.itemView.scaleX = targetScale
        holder.itemView.scaleY = targetScale
        holder.itemView.alpha = 1f

        if (reorderMode) {
            holder.itemView.setOnClickListener(null)
            holder.itemView.setOnLongClickListener(null)
            holder.itemView.setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    onStartDrag(holder)
                }
                false
            }
        } else {
            holder.itemView.setOnTouchListener(null)
            holder.itemView.setOnClickListener { onClick(tag) }
            holder.itemView.setOnLongClickListener { view ->
                onLongClick(tag, view)
                true
            }
        }
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val art: ImageView = view.findViewById(R.id.iv_playlist_art)
        val placeholder: View = view.findViewById(R.id.iv_playlist_placeholder)
        val title: TextView = view.findViewById(R.id.tv_playlist_title)
        val subtitle: TextView = view.findViewById(R.id.tv_playlist_subtitle)
    }
}
