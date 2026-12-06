package com.example.kennys_dokidoki_wallpaper

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/**
 * Library 画面の「Favorite List」2列正方形ジャケットグリッド用アダプター。
 */
internal class MusicFavoriteTagGridAdapter(
    private val onClick: (String) -> Unit,
    private val onLongClick: (String, View) -> Unit
) : RecyclerView.Adapter<MusicFavoriteTagGridAdapter.Holder>() {

    private var tags: List<String> = emptyList()
    private var snapshot: MusicLibrarySnapshot = MusicLibrarySnapshot()

    fun submit(newSnapshot: MusicLibrarySnapshot) {
        snapshot = newSnapshot
        tags = newSnapshot.favoriteListTags
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_music_playlist_grid, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = tags.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val tag = tags[position]
        val tracks = snapshot.tracksWithTag(tag)
        val coverPath = snapshot.coverPathForTag(tag)

        holder.title.text = tag
        holder.subtitle.text = "${tracks.size} songs"
        MusicArtworkBinder.bind(holder.art, holder.placeholder, coverPath)

        holder.itemView.setOnClickListener { onClick(tag) }
        holder.itemView.setOnLongClickListener { view ->
            onLongClick(tag, view)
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
