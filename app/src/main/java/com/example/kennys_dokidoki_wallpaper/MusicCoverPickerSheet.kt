package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File

/**
 * アプリ内の楽曲ジャケット一覧（3列グリッド）から、
 * Favorite List（タグ）の代表ジャケットを選ぶピッカー画面。
 */
internal object MusicCoverPickerSheet {

    private const val GRID_COLUMNS = 3

    fun showForTag(context: Context, tagName: String) {
        val tracksWithArt = MusicLibraryStore.snapshot.value.tracks.filter { track ->
            val path = track.artPath ?: track.thumbPath
            !path.isNullOrBlank() && File(path).isFile
        }
        if (tracksWithArt.isEmpty()) {
            Toast.makeText(context, "No artwork available in library", Toast.LENGTH_SHORT).show()
            return
        }

        val dp = context.resources.displayMetrics.density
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
            text = "Choose Artwork"
            textSize = 17f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams((56 * dp).toInt(), 1)
        }
        topBar.addView(btnCancel)
        topBar.addView(tvTitle)
        topBar.addView(spacer)
        root.addView(topBar)

        val recycler = RecyclerView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            layoutManager = GridLayoutManager(context, GRID_COLUMNS)
            clipToPadding = false
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (24 * dp).toInt())
            adapter = CoverGridAdapter(tracksWithArt) { chosenTrack ->
                val chosenPath = chosenTrack.artPath ?: chosenTrack.thumbPath
                if (!chosenPath.isNullOrBlank()) {
                    MusicLibraryStore.setTagCustomCover(context, tagName, chosenPath)
                }
                dialog.dismiss()
            }
        }
        root.addView(recycler)

        dialog.setContentView(root)
        dialog.show()
    }

    private class CoverGridAdapter(
        private val items: List<MusicTrack>,
        private val onPick: (MusicTrack) -> Unit
    ) : RecyclerView.Adapter<CoverGridAdapter.Holder>() {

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
            val ivArt = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            artBox.addView(ivArt)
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
            cell.addView(tvTitle)
            return Holder(cell, ivArt, tvTitle)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val track = items[position]
            holder.tvTitle.text = track.title
            MusicArtworkBinder.bind(holder.ivArt, null, track.thumbPath, track.artPath)
            holder.itemView.setOnClickListener { onPick(track) }
        }

        override fun getItemCount(): Int = items.size

        class Holder(
            itemView: View,
            val ivArt: ImageView,
            val tvTitle: TextView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
