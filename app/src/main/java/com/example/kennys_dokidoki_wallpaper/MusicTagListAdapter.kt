package com.example.kennys_dokidoki_wallpaper

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView

/**
 * タグプール一覧（お気に入り星トグル・タグ名・該当曲数・即時再生ボタン）を表示するアダプター。
 */
internal class MusicTagListAdapter(
    private val onTagClick: (String) -> Unit,
    private val onTagPlayClick: (String) -> Unit,
    private val onTagFavoriteClick: (String) -> Unit
) : RecyclerView.Adapter<MusicTagListAdapter.ViewHolder>() {

    private var entries: List<Pair<String, Int>> = emptyList()
    private var favoriteKeys: Set<String> = emptySet()

    fun submit(items: List<Pair<String, Int>>, favorites: List<String>) {
        entries = items
        favoriteKeys = favorites.map { it.trim().lowercase() }.toHashSet()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val ctx = parent.context
        val dp = ctx.resources.displayMetrics.density
        val row = LinearLayout(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
        }
        val btnFav = TextView(ctx).apply {
            val s = (40 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(s, s)
            gravity = Gravity.CENTER
            textSize = 19f
        }
        val tvName = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setTextColor(Color.WHITE)
            textSize = 15.5f
        }
        val tvCount = TextView(ctx).apply {
            setTextColor(Color.parseColor("#A0A6B8"))
            textSize = 13f
            setPadding(0, 0, (10 * dp).toInt(), 0)
        }
        val btnPlay = ImageButton(ctx).apply {
            val size = (40 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
            setImageResource(R.drawable.ic_music_play)
            setColorFilter(ContextCompat.getColor(ctx, R.color.music_accent))
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "Play tag"
        }
        row.addView(btnFav)
        row.addView(tvName)
        row.addView(tvCount)
        row.addView(btnPlay)
        return ViewHolder(row, btnFav, tvName, tvCount, btnPlay)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val (tag, count) = entries[position]
        val isFav = tag.trim().lowercase() in favoriteKeys
        val accent = ContextCompat.getColor(holder.itemView.context, R.color.music_accent)

        holder.btnFav.text = if (isFav) "★" else "☆"
        holder.btnFav.setTextColor(if (isFav) accent else Color.parseColor("#7D798A"))
        holder.tvName.text = "#$tag"
        holder.tvCount.text = "$count songs"

        holder.btnFav.setOnClickListener { onTagFavoriteClick(tag) }
        holder.itemView.setOnClickListener { onTagClick(tag) }
        holder.btnPlay.setOnClickListener { onTagPlayClick(tag) }
    }

    override fun getItemCount(): Int = entries.size

    class ViewHolder(
        itemView: View,
        val btnFav: TextView,
        val tvName: TextView,
        val tvCount: TextView,
        val btnPlay: ImageButton
    ) : RecyclerView.ViewHolder(itemView)
}
