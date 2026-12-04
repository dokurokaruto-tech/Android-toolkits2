package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Apple Music 風のジャケットグリッドから1曲または複数曲を選んで
 * プレイリストへ追加・編集できるピッカー画面。
 */
internal object MusicSongPickerSheet {

    private const val GRID_COLUMNS = 3

    fun show(context: Context, playlist: MusicPlaylist) {
        val allTracks = MusicLibraryStore.snapshot.value.tracks
        if (allTracks.isEmpty()) {
            Toast.makeText(context, "No songs available", Toast.LENGTH_SHORT).show()
            return
        }

        val dp = context.resources.displayMetrics.density
        val selectedIds = LinkedHashSet<String>(playlist.trackIds)
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E0D12.toInt())
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // トップバー: Cancel / Add Songs / Done
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        val btnCancel = TextView(context).apply {
            text = "Cancel"
            textSize = 15.5f
            setTextColor(Color.parseColor("#9A96A8"))
            setPadding((6 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        val tvTitle = TextView(context).apply {
            text = playlist.name
            textSize = 17f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        val btnDone = TextView(context).apply {
            textSize = 15.5f
            setTextColor(accent)
            setTypeface(typeface, Typeface.BOLD)
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
        }
        fun refreshDoneLabel() {
            btnDone.text = "Done (${selectedIds.size})"
        }
        refreshDoneLabel()

        btnDone.setOnClickListener {
            val removedIds = playlist.trackIds.filterNot { it in selectedIds }
            removedIds.forEach { MusicLibraryStore.removeTrackFromPlaylist(context, playlist.id, it) }
            val addedIds = selectedIds.filterNot { it in playlist.trackIds }
            if (addedIds.isNotEmpty()) {
                MusicLibraryStore.addTracksToPlaylist(context, playlist.id, addedIds)
            }
            dialog.dismiss()
        }

        topBar.addView(btnCancel)
        topBar.addView(tvTitle)
        topBar.addView(btnDone)
        root.addView(topBar)

        // 検索ボックス
        val etSearch = EditText(context).apply {
            hint = "Search songs, artists, tags"
            textSize = 14.5f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8E8A9B"))
            setSingleLine(true)
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(0xFF1C1B24.toInt())
            }
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (14 * dp).toInt()
                marginEnd = (14 * dp).toInt()
                bottomMargin = (10 * dp).toInt()
            }
        }
        root.addView(etSearch)

        // 3列ジャケットグリッド
        val adapter = JacketGridAdapter(
            selectedIds = selectedIds,
            accentColor = accent,
            onToggle = { trackId ->
                if (!selectedIds.add(trackId)) {
                    selectedIds.remove(trackId)
                }
                refreshDoneLabel()
            }
        )
        adapter.submit(allTracks)

        val recycler = RecyclerView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            layoutManager = GridLayoutManager(context, GRID_COLUMNS)
            clipToPadding = false
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (24 * dp).toInt())
            this.adapter = adapter
        }
        root.addView(recycler)

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty().trim().lowercase()
                val filtered = if (q.isEmpty()) {
                    allTracks
                } else {
                    allTracks.filter { t ->
                        t.title.lowercase().contains(q) ||
                            t.artist.lowercase().contains(q) ||
                            t.album.lowercase().contains(q) ||
                            t.effectiveTags().any { it.lowercase().contains(q) }
                    }
                }
                adapter.submit(filtered)
            }
        })

        dialog.setContentView(root)
        dialog.show()
    }

    private class JacketGridAdapter(
        private val selectedIds: Set<String>,
        private val accentColor: Int,
        private val onToggle: (String) -> Unit
    ) : RecyclerView.Adapter<JacketGridAdapter.Holder>() {

        private var items: List<MusicTrack> = emptyList()

        fun submit(list: List<MusicTrack>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            val screenW = ctx.resources.displayMetrics.widthPixels
            val tileSize = ((screenW - (44 * dp)) / GRID_COLUMNS).toInt().coerceAtLeast((88 * dp).toInt())

            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    val m = (4 * dp).toInt()
                    setMargins(m, m, m, (10 * dp).toInt())
                }
            }

            val artBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tileSize)
                background = GradientDrawable().apply {
                    cornerRadius = 10 * dp
                    setColor(0xFF22202B.toInt())
                }
                clipToOutline = true
            }
            val ivPlaceholder = ImageView(ctx).apply {
                val s = (34 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(s, s, Gravity.CENTER)
                setImageResource(R.drawable.ic_home_music)
                setColorFilter(Color.parseColor("#7D798A"))
            }
            val ivArt = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val vDim = View(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setBackgroundColor(0x55000000)
                visibility = View.GONE
            }
            val tvCheck = TextView(ctx).apply {
                val s = (24 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(s, s, Gravity.TOP or Gravity.END).apply {
                    topMargin = (6 * dp).toInt()
                    marginEnd = (6 * dp).toInt()
                }
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(Color.WHITE)
            }
            artBox.addView(ivPlaceholder)
            artBox.addView(ivArt)
            artBox.addView(vDim)
            artBox.addView(tvCheck)
            cell.addView(artBox)

            val tvTitle = TextView(ctx).apply {
                textSize = 12f
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (5 * dp).toInt() }
            }
            val tvArtist = TextView(ctx).apply {
                textSize = 10.5f
                setTextColor(Color.parseColor("#9A96A8"))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            cell.addView(tvTitle)
            cell.addView(tvArtist)

            return Holder(cell, ivArt, ivPlaceholder, vDim, tvCheck, tvTitle, tvArtist)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val track = items[position]
            val dp = holder.itemView.resources.displayMetrics.density
            val isSelected = track.id in selectedIds

            holder.tvTitle.text = track.title
            holder.tvArtist.text = track.artist
            MusicArtworkBinder.bind(holder.ivArt, holder.ivPlaceholder, track.thumbPath, track.artPath)

            holder.vDim.visibility = if (isSelected) View.VISIBLE else View.GONE
            if (isSelected) {
                holder.tvCheck.text = "✓"
                holder.tvCheck.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accentColor)
                }
            } else {
                holder.tvCheck.text = ""
                holder.tvCheck.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x66000000)
                    setStroke((1.5f * dp).toInt(), 0xCCFFFFFF.toInt())
                }
            }

            holder.itemView.setOnClickListener {
                onToggle(track.id)
                val idx = holder.bindingAdapterPosition
                if (idx != RecyclerView.NO_POSITION) {
                    notifyItemChanged(idx)
                }
            }
        }

        override fun getItemCount(): Int = items.size

        class Holder(
            itemView: View,
            val ivArt: ImageView,
            val ivPlaceholder: View,
            val vDim: View,
            val tvCheck: TextView,
            val tvTitle: TextView,
            val tvArtist: TextView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
