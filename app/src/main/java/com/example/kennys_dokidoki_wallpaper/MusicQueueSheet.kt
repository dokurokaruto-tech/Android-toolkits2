package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Apple Music 風の「Playing Next」再生リストボトムシート。
 * 右端の大きめなリスト切替ピルからすべての Favorite List（先頭ジャケット付き）へ
 * 切り替えられ、右端のハンバーガーアイコンのドラッグで曲順を並び替えられる。
 */
internal object MusicQueueSheet {

    private const val COLOR_SHEET_BG = 0xFF1C1C1E.toInt()
    private const val COLOR_PILL_BG = 0xFF2C2C2E.toInt()
    private const val COLOR_DRAG_BG = 0xFF2C2C2E.toInt()
    private const val COLOR_SECONDARY = 0xFF8E8E93.toInt()
    private const val COLOR_HAIRLINE = 0x1FFFFFFF
    private const val COLOR_GRABBER = 0xFF48484A.toInt()
    private const val ALL_SONGS_LABEL = "All Songs"
    private const val LEGACY_LOCAL_SONGS_LABEL = "Local Songs"

    fun show(context: Context, onDismiss: () -> Unit = {}) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        val dialog = BottomSheetDialog(
            context,
            com.google.android.material.R.style.Theme_Material3_Dark_BottomSheetDialog
        )

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_SHEET_BG)
                cornerRadii = floatArrayOf(24 * dp, 24 * dp, 24 * dp, 24 * dp, 0f, 0f, 0f, 0f)
            }
            setPadding(0, (10 * dp).toInt(), 0, (16 * dp).toInt())
        }

        // Apple 風グラバー
        root.addView(buildGrabber(context, dp))

        // ヘッダー: 左=Playing Next + 曲数/モード、右端=大きめなリスト切替ボタン
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (12 * dp).toInt()
            }
        }
        val tvTitle = TextView(context).apply {
            text = "Playing Next"
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            letterSpacing = -0.02f
        }
        val tvSubtitle = TextView(context).apply {
            textSize = 13f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (2 * dp).toInt(), 0, 0)
            setOnClickListener {
                val layout = activeSfxLayout(context)
                MusicTapSoundPlayer.play(context, layout.effectiveSfx(MusicTapSound.KEYPRESS), layout.sfxVolume)
                MusicPlayerController.cyclePlayMode()
            }
        }
        titleCol.addView(tvTitle)
        titleCol.addView(tvSubtitle)
        header.addView(titleCol)

        // 右端の大きめなリスト切替ボタン（Apple Music 風カプセル）
        val listButton = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (44 * dp).toInt()
            background = GradientDrawable().apply {
                cornerRadius = 22 * dp
                setColor(COLOR_PILL_BG)
                setStroke((1 * dp).toInt(), 0x26FFFFFF)
            }
            setPadding((16 * dp).toInt(), (9 * dp).toInt(), (14 * dp).toInt(), (9 * dp).toInt())
            isClickable = true
            isFocusable = true
        }
        val tvListLabel = TextView(context).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (168 * dp).toInt()
        }
        val tvChevron = TextView(context).apply {
            text = " ▾"
            textSize = 16f
            setTextColor(accent)
            setTypeface(typeface, Typeface.BOLD)
        }
        listButton.addView(tvListLabel)
        listButton.addView(tvChevron)
        header.addView(listButton)
        root.addView(header)

        // ヘアライン区切り線
        root.addView(hairline(context, dp, startMarginDp = 0f))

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
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
            clipToPadding = false
            setPadding(0, (4 * dp).toInt(), 0, (12 * dp).toInt())
        }
        root.addView(recycler)

        val tvEmpty = TextView(context).apply {
            text = "Queue is empty"
            textSize = 15f
            setTextColor(COLOR_SECONDARY)
            gravity = Gravity.CENTER
            setPadding(0, (44 * dp).toInt(), 0, (44 * dp).toInt())
            visibility = View.GONE
        }
        root.addView(tvEmpty)

        var isDragging = false
        var previewLabel: String? = null
        var previewTracks: MutableList<MusicTrack>? = null
        lateinit var touchHelper: ItemTouchHelper
        lateinit var adapter: QueueAdapter

        fun renderCurrentView(st: MusicPlaybackState) {
            val modeLabel = when (st.playbackMode) {
                PlaybackMode.REPEAT_ALL -> "Repeat All"
                PlaybackMode.REPEAT_ONE -> "Repeat One"
                PlaybackMode.SHUFFLE -> "Shuffle"
            }
            val pTracks = previewTracks
            val pLabel = previewLabel
            val displayLabel = pLabel ?: st.queueLabel
            val displayList = pTracks ?: st.queue
            val activeIdx = if (pTracks != null) {
                val curId = st.currentTrack?.id
                if (curId != null) pTracks.indexOfFirst { it.id == curId } else -1
            } else {
                st.queueIndex
            }

            val labelText = displayLabel.removePrefix("#")
            if (tvListLabel.text?.toString() != labelText) {
                tvListLabel.text = labelText
            }
            val subtitleText = "${displayList.size} Songs · $modeLabel"
            if (tvSubtitle.text?.toString() != subtitleText) {
                tvSubtitle.text = subtitleText
            }
            val emptyVis = if (displayList.isEmpty()) View.VISIBLE else View.GONE
            if (tvEmpty.visibility != emptyVis) {
                tvEmpty.visibility = emptyVis
            }
            val recyclerVis = if (displayList.isEmpty()) View.GONE else View.VISIBLE
            if (recycler.visibility != recyclerVis) {
                recycler.visibility = recyclerVis
            }

            if (!isDragging) {
                adapter.submit(displayList, activeIdx)
            }
        }

        // 右端の大きめなリスト切替ボタン（タップでプレビュー表示のみ更新。再生開始まで実キューは変えない）
        listButton.setOnClickListener {
            playFavoriteListButtonSound(context)
            showFavoriteListPicker(
                context = context,
                displayedLabel = previewLabel ?: MusicPlayerController.state.value.queueLabel
            ) { chosenLabel, tracks ->
                playTrackItemSound(context)
                previewLabel = chosenLabel
                previewTracks = tracks.toMutableList()
                renderCurrentView(MusicPlayerController.state.value)
                recycler.scrollToPosition(0)
            }
        }

        adapter = QueueAdapter(
            accentColor = accent,
            onItemClick = { pos ->
                playTrackItemSound(context)
                val pTracks = previewTracks
                val pLabel = previewLabel
                if (pTracks != null && pLabel != null && pos in pTracks.indices) {
                    val currentMode = MusicPlayerController.state.value.playbackMode
                    val shuffled = currentMode == PlaybackMode.SHUFFLE
                    MusicPlayerController.playQueue(
                        context = context,
                        tracks = pTracks.toList(),
                        startIndex = pos,
                        startShuffled = shuffled,
                        queueLabel = pLabel
                    )
                    if (currentMode == PlaybackMode.REPEAT_ONE) {
                        MusicPlayerController.setPlaybackMode(PlaybackMode.REPEAT_ONE)
                    }
                    previewTracks = null
                    previewLabel = null
                } else {
                    MusicPlayerController.playAtQueueIndex(context, pos)
                }
            },
            onItemLongPress = { track ->
                TrackLongPressHelper.openTrackEditor(context, track) {
                    dialog.dismiss()
                }
            },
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
                val pTracks = previewTracks
                if (pTracks != null) {
                    if (from in pTracks.indices && to in pTracks.indices) {
                        val moved = pTracks.removeAt(from)
                        pTracks.add(to, moved)
                    }
                } else {
                    MusicPlayerController.moveQueueItem(from, to)
                }
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    isDragging = true
                    viewHolder?.itemView?.apply {
                        setBackgroundColor(COLOR_DRAG_BG)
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
                renderCurrentView(MusicPlayerController.state.value)
            }
        })
        touchHelper.attachToRecyclerView(recycler)

        scope.launch {
            MusicPlayerController.state.collect { st ->
                renderCurrentView(st)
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

    /** Apple Music 風の Favorite List 切替シート（先頭に全曲リスト・選択時はプレビュー表示のみ） */
    private fun showFavoriteListPicker(
        context: Context,
        displayedLabel: String,
        onPreviewSelected: (queueLabel: String, tracks: List<MusicTrack>) -> Unit
    ) {
        MusicLibraryStore.ensureLoaded(context)
        val snap = MusicLibraryStore.snapshot.value
        val entries = buildPickerEntries(snap, displayedLabel)
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)

        val pickerDialog = BottomSheetDialog(
            context,
            com.google.android.material.R.style.Theme_Material3_Dark_BottomSheetDialog
        )
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_SHEET_BG)
                cornerRadii = floatArrayOf(24 * dp, 24 * dp, 24 * dp, 24 * dp, 0f, 0f, 0f, 0f)
            }
            setPadding(0, (10 * dp).toInt(), 0, (18 * dp).toInt())
        }

        root.addView(buildGrabber(context, dp))

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (18 * dp).toInt(), (14 * dp).toInt())
        }
        header.addView(TextView(context).apply {
            text = "Favorite List"
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            letterSpacing = -0.02f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(context).apply {
            text = "Close"
            textSize = 16f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { pickerDialog.dismiss() }
        })
        root.addView(header)
        root.addView(hairline(context, dp, startMarginDp = 0f))

        if (entries.isEmpty()) {
            root.addView(TextView(context).apply {
                text = "No songs or Favorite List items yet."
                textSize = 15f
                setTextColor(COLOR_SECONDARY)
                gravity = Gravity.CENTER
                setPadding((20 * dp).toInt(), (36 * dp).toInt(), (20 * dp).toInt(), (36 * dp).toInt())
            })
        } else {
            val maxPickerHeight = (context.resources.displayMetrics.heightPixels * 0.56f).toInt()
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
                    entries = entries,
                    accentColor = accent
                ) { entry ->
                    if (entry.tracks.isEmpty()) {
                        Toast.makeText(context, "No songs in ${entry.title}", Toast.LENGTH_SHORT).show()
                        return@FavoriteListPickerAdapter
                    }
                    onPreviewSelected(entry.queueLabel, entry.tracks)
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

    private fun buildPickerEntries(
        snap: MusicLibrarySnapshot,
        displayedLabel: String
    ): List<PickerEntry> {
        val entries = ArrayList<PickerEntry>(snap.favoriteListTags.size + 1)
        val normalized = displayedLabel.removePrefix("#")
        val allTracks = snap.tracks

        if (allTracks.isNotEmpty() || snap.favoriteListTags.isNotEmpty()) {
            val allCover = allTracks.firstOrNull { !it.artPath.isNullOrBlank() }?.artPath
                ?: allTracks.firstOrNull { !it.thumbPath.isNullOrBlank() }?.thumbPath
            val isAllCurrent = normalized.equals(ALL_SONGS_LABEL, ignoreCase = true) ||
                normalized.equals(LEGACY_LOCAL_SONGS_LABEL, ignoreCase = true)
            entries.add(
                PickerEntry(
                    title = ALL_SONGS_LABEL,
                    queueLabel = ALL_SONGS_LABEL,
                    tracks = allTracks,
                    coverPath = allCover,
                    isCurrent = isAllCurrent
                )
            )
        }

        for (tag in snap.favoriteListTags) {
            entries.add(
                PickerEntry(
                    title = tag,
                    queueLabel = "#$tag",
                    tracks = snap.tracksWithTag(tag),
                    coverPath = snap.coverPathForTag(tag),
                    isCurrent = normalized.equals(tag, ignoreCase = true)
                )
            )
        }
        return entries
    }

    private fun activeSfxLayout(context: Context): MusicWallpaperLayout {
        val km = context.getSystemService(android.app.KeyguardManager::class.java)
        return if (km?.isKeyguardLocked == true) {
            MusicWallpaperLayoutStore.activeLockLayout.value
        } else {
            MusicWallpaperLayoutStore.activeLayout.value
        }
    }

    private fun playTrackItemSound(context: Context) {
        val layout = activeSfxLayout(context)
        MusicTapSoundPlayer.play(context, layout.effectiveSfx(MusicTapSound.KEYPRESS), layout.sfxVolume)
    }

    private fun playFavoriteListButtonSound(context: Context) {
        val layout = activeSfxLayout(context)
        MusicTapSoundPlayer.play(context, layout.effectiveSfx(MusicTapSound.NOTES), layout.sfxVolume)
    }

    private fun buildGrabber(context: Context, dp: Float): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams((36 * dp).toInt(), (5 * dp).toInt()).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = (10 * dp).toInt()
        }
        background = GradientDrawable().apply {
            cornerRadius = 2.5f * dp
            setColor(COLOR_GRABBER)
        }
    }

    private fun hairline(context: Context, dp: Float, startMarginDp: Float): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (0.6f * dp).toInt().coerceAtLeast(1)
        ).apply {
            marginStart = (startMarginDp * dp).toInt()
        }
        setBackgroundColor(COLOR_HAIRLINE)
    }

    private data class PickerEntry(
        val title: String,
        val queueLabel: String,
        val tracks: List<MusicTrack>,
        val coverPath: String?,
        val isCurrent: Boolean
    )

    private class FavoriteListPickerAdapter(
        private val entries: List<PickerEntry>,
        private val accentColor: Int,
        private val onPick: (PickerEntry) -> Unit
    ) : RecyclerView.Adapter<FavoriteListPickerAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density

            val wrapper = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val row = LinearLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), (10 * dp).toInt())
            }
            val artBox = FrameLayout(ctx).apply {
                val s = (56 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                background = GradientDrawable().apply {
                    cornerRadius = 10 * dp
                    setColor(COLOR_PILL_BG)
                    setStroke((0.6f * dp).toInt().coerceAtLeast(1), COLOR_HAIRLINE)
                }
                clipToOutline = true
            }
            val ivPlaceholder = ImageView(ctx).apply {
                val s = (24 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(s, s, Gravity.CENTER)
                setImageResource(R.drawable.ic_home_music)
                setColorFilter(COLOR_SECONDARY)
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
                    marginEnd = (10 * dp).toInt()
                }
            }
            val tvName = TextView(ctx).apply {
                textSize = 17f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvCount = TextView(ctx).apply {
                textSize = 13.5f
                setTextColor(COLOR_SECONDARY)
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
            textCol.addView(tvName)
            textCol.addView(tvCount)
            row.addView(textCol)

            val tvActive = TextView(ctx).apply {
                textSize = 18f
                setTextColor(accentColor)
                setTypeface(typeface, Typeface.BOLD)
            }
            row.addView(tvActive)
            wrapper.addView(row)

            val divider = hairline(ctx, dp, startMarginDp = 90f)
            wrapper.addView(divider)
            return Holder(wrapper, ivArt, ivPlaceholder, tvName, tvCount, tvActive, divider)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = entries[position]

            holder.tvName.text = entry.title
            holder.tvName.setTextColor(if (entry.isCurrent) accentColor else Color.WHITE)
            holder.tvCount.text = "${entry.tracks.size} Songs"
            holder.tvActive.text = if (entry.isCurrent) "✓" else ""
            holder.divider.visibility = if (position == entries.lastIndex) View.GONE else View.VISIBLE
            MusicArtworkBinder.bind(holder.ivArt, holder.ivPlaceholder, entry.coverPath)
            holder.itemView.setOnClickListener { onPick(entry) }
        }

        override fun getItemCount(): Int = entries.size

        class Holder(
            itemView: View,
            val ivArt: ImageView,
            val ivPlaceholder: View,
            val tvName: TextView,
            val tvCount: TextView,
            val tvActive: TextView,
            val divider: View
        ) : RecyclerView.ViewHolder(itemView)
    }

    private class QueueAdapter(
        private val accentColor: Int,
        private val onItemClick: (Int) -> Unit,
        private val onItemLongPress: (MusicTrack) -> Unit,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
    ) : RecyclerView.Adapter<QueueAdapter.Holder>() {

        private val items = mutableListOf<MusicTrack>()
        private var currentIndex: Int = -1

        fun submit(queue: List<MusicTrack>, activeIndex: Int) {
            val plan = MusicQueueUpdatePolicy.planUpdate(items, currentIndex, queue, activeIndex)
            when (plan.kind) {
                QueueUpdateKind.NONE -> return
                QueueUpdateKind.ACTIVE_ONLY -> {
                    currentIndex = plan.newActiveIndex
                    if (plan.oldActiveIndex in items.indices) {
                        notifyItemChanged(plan.oldActiveIndex)
                    }
                    if (plan.newActiveIndex in items.indices && plan.newActiveIndex != plan.oldActiveIndex) {
                        notifyItemChanged(plan.newActiveIndex)
                    }
                    return
                }
                QueueUpdateKind.FULL -> {
                    items.clear()
                    items.addAll(queue)
                    currentIndex = plan.newActiveIndex
                    notifyDataSetChanged()
                }
            }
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

            val wrapper = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val row = LinearLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((20 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            }

            val artBox = FrameLayout(ctx).apply {
                val s = (48 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                background = GradientDrawable().apply {
                    cornerRadius = 8 * dp
                    setColor(COLOR_PILL_BG)
                    setStroke((0.6f * dp).toInt().coerceAtLeast(1), COLOR_HAIRLINE)
                }
                clipToOutline = true
            }
            val ivPlaceholder = ImageView(ctx).apply {
                val s = (22 * dp).toInt()
                layoutParams = FrameLayout.LayoutParams(s, s, Gravity.CENTER)
                setImageResource(R.drawable.ic_home_music)
                setColorFilter(COLOR_SECONDARY)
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
            val tvTitle = TextView(ctx).apply {
                textSize = 15.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvArtist = TextView(ctx).apply {
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(COLOR_SECONDARY)
                setPadding(0, (1 * dp).toInt(), 0, 0)
            }
            textCol.addView(tvTitle)
            textCol.addView(tvArtist)
            row.addView(textCol)

            val ivHandle = ImageView(ctx).apply {
                val s = (42 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
                setImageResource(R.drawable.ic_music_drag_handle)
                setColorFilter(0xFF636366.toInt())
                contentDescription = "Reorder"
            }
            row.addView(ivHandle)
            wrapper.addView(row)

            val divider = hairline(ctx, dp, startMarginDp = 82f)
            wrapper.addView(divider)

            return Holder(wrapper, ivArt, ivPlaceholder, tvTitle, tvArtist, ivHandle, divider)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val track = items[position]
            val isPlaying = position == currentIndex

            holder.tvTitle.text = track.title
            holder.tvTitle.setTextColor(if (isPlaying) accentColor else Color.WHITE)
            holder.tvArtist.text = track.artist
            holder.divider.visibility = if (position == items.lastIndex) View.GONE else View.VISIBLE
            MusicArtworkBinder.bind(holder.ivArt, holder.ivPlaceholder, track.thumbPath, track.artPath)

            holder.itemView.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onItemClick(pos)
                }
            }
            val longPressAction: (() -> Unit)? = if (StationaryLongPressPolicy.canOpenTrackEditor(track)) {
                {
                    val pos = holder.bindingAdapterPosition
                    if (pos in items.indices) {
                        onItemLongPress(items[pos])
                    }
                }
            } else {
                null
            }
            TrackLongPressHelper.bind(holder.itemView, longPressAction)
            holder.ivHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag(holder)
                    return@setOnTouchListener true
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
            val ivHandle: ImageView,
            val divider: View
        ) : RecyclerView.ViewHolder(itemView)
    }
}
