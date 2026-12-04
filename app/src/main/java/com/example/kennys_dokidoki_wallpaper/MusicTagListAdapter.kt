package com.example.kennys_dokidoki_wallpaper

import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/**
 * 音楽タグ一覧（タグ名・該当曲数・即時再生ボタン）を表示するアダプター。
 */
internal class MusicTagListAdapter(
    private val onTagClick: (String) -> Unit,
    private val onTagPlayClick: (String) -> Unit
) : RecyclerView.Adapter<MusicTagListAdapter.ViewHolder>() {

    private var entries: List<Pair<String, Int>> = emptyList()

    fun submit(items: List<Pair<String, Int>>) {
        entries = items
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
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt())
        }
        val tvName = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setTextColor(Color.WHITE)
            textSize = 15f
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
            setColorFilter(Color.parseColor("#D0BCFF"))
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "Play tag"
        }
        row.addView(tvName)
        row.addView(tvCount)
        row.addView(btnPlay)
        return ViewHolder(row, tvName, tvCount, btnPlay)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val (tag, count) = entries[position]
        holder.tvName.text = "#$tag"
        holder.tvCount.text = "$count songs"
        holder.itemView.setOnClickListener { onTagClick(tag) }
        holder.btnPlay.setOnClickListener { onTagPlayClick(tag) }
    }

    override fun getItemCount(): Int = entries.size

    class ViewHolder(
        itemView: View,
        val tvName: TextView,
        val tvCount: TextView,
        val btnPlay: ImageButton
    ) : RecyclerView.ViewHolder(itemView)
}
