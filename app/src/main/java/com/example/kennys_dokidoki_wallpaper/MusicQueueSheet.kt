package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Apple Music 風の「Playing Next」再生リストボトムシート。
 * ジャケット付きで再生キューを表示し、右端のハンバーガーアイコンのドラッグ操作で
 * 曲順を視覚的に並び替えられる。シャッフル切替にもリアルタイム追従する。
 */
internal object MusicQueueSheet {

    fun show(context: Context, onDismiss: () -> Unit = {}) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val dialog = BottomSheetDialog(context, com.google.android.material.R.style.Theme_Material3_Dark_BottomSheetDialog)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF16151C.toInt())
                cornerRadii = floatArrayOf(22 * dp, 22 * dp, 22 * dp, 22 * dp, 0f, 0f, 0f, 0f)
            }
            setPadding(0, (10 * dp).toInt(), 0, (16 * dp).toInt())
        }

        // 上部ドラッグバー
        val handle = View(context).apply {
            layoutParams = LinearLayout.LayoutParams((40 * dp).toInt(), (4 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (12 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 2 * dp
                setColor(0x55FFFFFF)
            }
        }
        root.addView(handle)

        // ヘッダー (Playing Next + 現在リスト枠 + 再生モードボタン)
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((20 * dp).toInt(), 0, (12 * dp).toInt(), (10 * dp).toInt())
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvTitle = TextView(context).apply {
            text = "Playing Next"
            textSize = 19f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val tvListChip = TextView(context).apply {
            textSize = 12.5f
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(0xFF282534.toInt())
                setStroke((1 * dp).toInt(), 0x44FFFFFF)
            }
            setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = (10 * dp).toInt()
                marginEnd = (6 * dp).toInt()
            }
            setOnClickListener { showFavoriteListPicker(context) }
        }
        titleRow.addView(tvTitle)
        titleRow.addView(tvListChip)

        val tvSubtitle = TextView(context).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#9A96A8"))
        }
        titleCol.addView(titleRow)
        titleCol.addView(tvSubtitle)
        header.addView(titleCol)

        val btnMode = ImageButton(context).apply {
            val s = (42 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(s, s)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "Playback mode"
            setOnClickListener { MusicPlayerController.cyclePlayMode() }
        }
        header.addView(btnMode)
        root.addView(header)

        // 区切り線
        root.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * dp).toInt().coerceAtLeast(1)
            )
            setBackgroundColor(0x22FFFFFF)
        })

        val maxSheetHeight = (context.resources.displayMetrics.heightPixels * 0.62f).toInt()
        val recycler = object : RecyclerView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val cappedHeightSpec = MeasureSpec.makeMeasureSpec(maxSheetHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthSpec, cappedHeightSpec)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            layoutManager = LinearLayoutManager(context)
            clipToPadding = false
            setPadding(0, (6 * dp).toInt(), 0, (12 * dp).toInt())
        }
        root.addView(recycler)

        val tvEmpty = TextView(context).apply {
            text = "Queue is empty"
            textSize = 14f
            setTextColor(Color.parseColor("#9A96A8"))
            gravity = Gravity.CENTER
            setPadding(0, (48 * dp).toInt(), 0, (48 * dp).toInt())
            visibility = View.GONE
        }
        root.addView(tvEmpty)

        var isDragging = false
        lateinit var touchHelper: ItemTouchHelper
        val adapter = QueueAdapter(
            onItemClick = { pos -> MusicPlayerController.playAtQueueIndex(context, pos) },
            onStartDrag = { holder -> touchHelper.startDrag(holder) }
        )
        recycler.adapter = adapter

        touchHelper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onMove(
                rv: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) {
                    return false
                }
                adapter.moveLocal(from, to)
                MusicPlayerController.moveQueueItem(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    isDragging = true
                    viewHolder?.itemView?.apply {
                        setBackgroundColor(0xFF282534.toInt())
                        elevation = 8 * dp
                    }
                }
            }

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                viewHolder.itemView.apply {
                    setBackgroundColor(Color.TRANSPARENT)
                    elevation = 0f
                }
                isDragging = false
                val st = MusicPlayerController.state.value
                adapter.submit(st.queue, st.queueIndex)
            }
        })
        touchHelper.attachToRecyclerView(recycler)

        scope.launch {
            MusicPlayerController.state.collect { st ->
                val modeLabel = when (st.playbackMode) {
                    PlaybackMode.REPEAT_ALL -> "Repeat All"
                    PlaybackMode.REPEAT_ONE -> "Repeat One"
                    PlaybackMode.SHUFFLE -> "Shuffle"
                }
                tvListChip.text = "${st.queueLabel} ▾"
                tvSubtitle.text = "${st.queue.size} songs · $modeLabel"

                val accent = ContextCompat.getColor(context, R.color.music_accent)
                when (st.playbackMode) {
                    PlaybackMode.REPEAT_ALL -> btnMode.setImageResource(R.drawable.ic_music_repeat)
                    PlaybackMode.REPEAT_ONE -> btnMode.setImageResource(R.drawable.ic_music_repeat_one)
                    PlaybackMode.SHUFFLE -> btnMode.setImageResource(R.drawable.ic_music_shuffle)
                }
                btnMode.setColorFilter(accent)

                tvEmpty.visibility = if (st.queue.isEmpty()) View.VISIBLE else View.GONE
                recycler.visibility = if (st.queue.isEmpty()) View.GONE else View.VISIBLE

                if (!isDragging) {
                    adapter.submit(st.queue, st.queueIndex)
                }
            }
        }

        dialog.setContentView(root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.setOnDismissListener {
            scope.cancel()
            onDismiss()
        }
        dialog.show()

        val initialIndex = MusicPlayerController.state.value.queueIndex
        if (initialIndex > 0) {
            recycler.post {
                (recycler.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(initialIndex, (48 * dp).toInt())
            }
        }
    }

    /** 存在するすべての Favorite List を先頭ジャケット付きで一覧表示し、タップで現在の再生リストを置き換える */
    private fun showFavoriteListPicker(context: Context) {
        MusicLibraryStore.ensureLoaded(context)
        val snap = MusicLibraryStore.snapshot.value
        val favList = snap.favoriteListTags
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        val currentLabel = MusicPlayerController.state.value.queueLabel

        val pickerDialog = BottomSheetDialog(
            context,
            com.google.android.material.R.style.Theme_Material3_Dark_BottomSheetDialog
        )
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFF1A1922.toInt())
                cornerRadii = floatArrayOf(22 * dp, 22 * dp, 22 * dp, 22 * dp, 0f, 0f, 0f, 0f)
            }
            setPadding(0, (10 * dp).toInt(), 0, (18 * dp).toInt())
        }

        root.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams((40 * dp).toInt(), (4 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = (12 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 2 * dp
                setColor(0x55FFFFFF)
            }
        })

        root.addView(TextView(context).apply {
            text = "Favorite List"
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), (10 * dp).toInt())
        })

        root.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (1 * dp).toInt().coerceAtLeast(1)
            )
            setBackgroundColor(0x22FFFFFF)
        })

        if (favList.isEmpty()) {
            root.addView(TextView(context).apply {
                text = "No Favorite List tags yet."
                textSize = 14f
                setTextColor(Color.parseColor("#9A96A8"))
                gravity = Gravity.CENTER
                setPadding((20 * dp).toInt(), (32 * dp).toInt(), (20 * dp).toInt(), (32 * dp).toInt())
            })
        } else {
            val maxPickerHeight = (context.resources.displayMetrics.heightPixels * 0.55f).toInt()
            val listRecycler = object : RecyclerView(context) {
                override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                    val capped = MeasureSpec.makeMeasureSpec(maxPickerHeight, MeasureSpec.AT_MOST)
                    super.onMeasure(widthSpec, capped)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                layoutManager = LinearLayoutManager(context)
                adapter = FavoriteListPickerAdapter(
                    snapshot = snap,
                    tags = favList,
                    currentLabel = currentLabel,
                    accentColor = accent
                ) { chosenTag ->
                    val tracks = snap.tracksWithTag(chosenTag)
                    if (tracks.isEmpty()) {
                        android.widget.Toast.makeText(
                            context,
                            "No songs in #$chosenTag",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                        return@FavoriteListPickerAdapter
                    }
                    MusicPlayerController.switchQueuePreservingMode(
                        context = context,
                        tracks = tracks,
                        queueLabel = "#$chosenTag"
                    )
                    pickerDialog.dismiss()
                }
            }
            root.addView(listRecycler)
        }

        pickerDialog.setContentView(root)
        pickerDialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        pickerDialog.behavior.skipCollapsed = true
        pickerDialog.show()
    }

    private class FavoriteListPickerAdapter(
        private val snapshot: MusicLibrarySnapshot,
        private val tags: List<String>,
        private val currentLabel: String,
        private val accentColor: Int,
        private val onPick: (String) -> Unit
    ) : RecyclerView.Adapter<FavoriteListPickerAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            val row = LinearLayout(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
            }
            val artBox = FrameLayout(ctx).apply {
                val s = (48 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                background = GradientDrawable().apply {
                    cornerRadius = 8 * dp
                    setColor(0xFF282534.toInt())
                }
                clipToOutline = true
            }
            val ivPlaceholder = ImageView(ctx).apply {
                val s = (22 * dp).toInt()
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
            artBox.addView(ivPlaceholder)
            artBox.addView(ivArt)
            row.addView(artBox)

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (14 * dp).toInt()
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvName = TextView(ctx).apply {
                textSize = 15.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvCount = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(Color.parseColor("#9A96A8"))
            }
            textCol.addView(tvName)
            textCol.addView(tvCount)
            row.addView(textCol)

            val tvActive = TextView(ctx).apply {
                textSize = 16f
                setTextColor(accentColor)
            }
            row.addView(tvActive)
            return Holder(row, ivArt, ivPlaceholder, tvName, tvCount, tvActive)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val tag = tags[position]
            val tracks = snapshot.tracksWithTag(tag)
            val cover = snapshot.coverPathForTag(tag)
            val isCurrent = currentLabel.equals("#$tag", ignoreCase = true)

            holder.tvName.text = "#$tag"
            holder.tvName.setTextColor(if (isCurrent) accentColor else Color.WHITE)
            holder.tvCount.text = "${tracks.size} songs"
            holder.tvActive.text = if (isCurrent) "✓" else ""
            MusicArtworkBinder.bind(holder.ivArt, holder.ivPlaceholder, cover)
            holder.itemView.setOnClickListener { onPick(tag) }
        }

        override fun getItemCount(): Int = tags.size

        class Holder(
            itemView: View,
            val ivArt: ImageView,
            val ivPlaceholder: View,
            val tvName: TextView,
            val tvCount: TextView,
            val tvActive: TextView
        ) : RecyclerView.ViewHolder(itemView)
    }

    private class QueueAdapter(
        private val onItemClick: (Int) -> Unit,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
    ) : RecyclerView.Adapter<QueueAdapter.Holder>() {

        private val items = mutableListOf<MusicTrack>()
        private var currentIndex: Int = -1

        fun submit(queue: List<MusicTrack>, activeIndex: Int) {
            items.clear()
            items.addAll(queue)
            currentIndex = activeIndex
            notifyDataSetChanged()
        }

        fun moveLocal(from: Int, to: Int) {
            if (from !in items.indices || to !in items.indices) {
                return
            }
            val item = items.removeAt(from)
            items.add(to, item)
            currentIndex = when {
                currentIndex == from -> to
                from < currentIndex && to >= currentIndex -> currentIndex - 1
                from > currentIndex && to <= currentIndex -> currentIndex + 1
                else -> currentIndex
            }
            notifyItemMoved(from, to)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density

            val row = LinearLayout(ctx).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((18 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            }

            val artBox = FrameLayout(ctx).apply {
                val s = (46 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                background = GradientDrawable().apply {
                    cornerRadius = 7 * dp
                    setColor(0xFF262430.toInt())
                }
                clipToOutline = true
            }
            val ivPlaceholder = ImageView(ctx).apply {
                val s = (22 * dp).toInt()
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
            artBox.addView(ivPlaceholder)
            artBox.addView(ivArt)
            row.addView(artBox)

            val textCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (12 * dp).toInt()
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 14.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvArtist = TextView(ctx).apply {
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor("#9A96A8"))
            }
            textCol.addView(tvTitle)
            textCol.addView(tvArtist)
            row.addView(textCol)

            val ivHandle = ImageView(ctx).apply {
                val s = (42 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
                setImageResource(R.drawable.ic_music_drag_handle)
                setColorFilter(Color.parseColor("#8E8A9B"))
                contentDescription = "Reorder"
            }
            row.addView(ivHandle)

            return Holder(row, ivArt, ivPlaceholder, tvTitle, tvArtist, ivHandle)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val track = items[position]
            val ctx = holder.itemView.context
            val isPlaying = position == currentIndex

            holder.tvTitle.text = track.title
            holder.tvTitle.setTextColor(
                if (isPlaying) ContextCompat.getColor(ctx, R.color.music_accent) else Color.WHITE
            )
            holder.tvArtist.text = track.artist
            MusicArtworkBinder.bind(holder.ivArt, holder.ivPlaceholder, track.thumbPath, track.artPath)

            holder.itemView.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onItemClick(pos)
                }
            }
            holder.ivHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag(holder)
                }
                false
            }
        }

        override fun getItemCount(): Int = items.size

        class Holder(
            itemView: View,
            val ivArt: ImageView,
            val ivPlaceholder: View,
            val tvTitle: TextView,
            val tvArtist: TextView,
            val ivHandle: ImageView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
