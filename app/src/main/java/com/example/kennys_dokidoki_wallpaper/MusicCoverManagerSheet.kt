package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Apple Music 風の「Artwork Manager」ボトムシート。
 * スマホ内ライブラリのジャケット無し／低解像度曲を自動抽出し、
 * iTunes Search API の高画質候補から目視選択して .ogg へ即埋め込みできる。
 */
internal object MusicCoverManagerSheet {

    private const val COLOR_SHEET_BG = 0xFF1C1C1E.toInt()
    private const val COLOR_SURFACE = 0xFF2C2C2E.toInt()
    private const val COLOR_SECONDARY = 0xFF8E8E93.toInt()
    private const val COLOR_HAIRLINE = 0x1FFFFFFF
    private const val COLOR_GRABBER = 0xFF48484A.toInt()
    private const val COLOR_BADGE_MISS_BG = 0xFF4A1F28.toInt()
    private const val COLOR_BADGE_MISS_FG = 0xFFFF8A9B.toInt()
    private const val COLOR_BADGE_LOW_BG = 0xFF4A3B1C.toInt()
    private const val COLOR_BADGE_LOW_FG = 0xFFFFD479.toInt()
    private const val COLOR_BADGE_OK_BG = 0xFF233A2E.toInt()
    private const val COLOR_BADGE_OK_FG = 0xFF7BE0AD.toInt()

    private enum class AuditFilter(val label: String) {
        NEEDS_FIX("Needs Fix"),
        MISSING("Missing"),
        LOW_RES("Low-Res"),
        ALL("All")
    }

    fun show(context: Context) {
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

        root.addView(buildGrabber(context, dp))

        // ヘッダー
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(context).apply {
            text = "Artwork Manager"
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            letterSpacing = -0.02f
        }
        val tvSubtitle = TextView(context).apply {
            text = "Scanning library..."
            textSize = 13f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (2 * dp).toInt(), 0, 0)
        }
        titleCol.addView(tvTitle)
        titleCol.addView(tvSubtitle)
        header.addView(titleCol)
        header.addView(TextView(context).apply {
            text = "Close"
            textSize = 16f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        // Apple Music 風セグメントピルバー
        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((18 * dp).toInt(), (2 * dp).toInt(), (18 * dp).toInt(), (12 * dp).toInt())
        }
        val filterButtons = HashMap<AuditFilter, TextView>()
        var currentFilter = AuditFilter.NEEDS_FIX
        var allAudits: List<TrackCoverAudit> = emptyList()
        lateinit var adapter: AuditListAdapter

        fun styleFilterButtons() {
            for ((f, btn) in filterButtons) {
                val active = f == currentFilter
                btn.background = GradientDrawable().apply {
                    cornerRadius = 16 * dp
                    setColor(if (active) accent else COLOR_SURFACE)
                }
                btn.setTextColor(if (active) Color.WHITE else COLOR_SECONDARY)
            }
        }

        val tvEmpty = TextView(context).apply {
            text = "All artworks look great ✓"
            textSize = 15f
            setTextColor(COLOR_BADGE_OK_FG)
            gravity = Gravity.CENTER
            setPadding((20 * dp).toInt(), (42 * dp).toInt(), (20 * dp).toInt(), (42 * dp).toInt())
            visibility = View.GONE
        }

        val progress = ProgressBar(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (28 * dp).toInt()
                bottomMargin = (28 * dp).toInt()
            }
        }

        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.54f).toInt()
        val recycler = object : RecyclerView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxListHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthSpec, capped)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            layoutManager = LinearLayoutManager(context)
            visibility = View.GONE
        }

        fun applyFilter() {
            val filtered = when (currentFilter) {
                AuditFilter.NEEDS_FIX -> allAudits.filter { it.status != CoverQualityStatus.OK }
                AuditFilter.MISSING -> allAudits.filter { it.status == CoverQualityStatus.MISSING }
                AuditFilter.LOW_RES -> allAudits.filter { it.status == CoverQualityStatus.LOW_RES }
                AuditFilter.ALL -> allAudits
            }
            adapter.submit(filtered)
            tvEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
            recycler.visibility = if (filtered.isEmpty()) View.GONE else View.VISIBLE
        }

        for (filter in AuditFilter.entries) {
            val pill = TextView(context).apply {
                text = filter.label
                textSize = 12.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                gravity = Gravity.CENTER
                setPadding((12 * dp).toInt(), (7 * dp).toInt(), (12 * dp).toInt(), (7 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * dp).toInt()
                }
                setOnClickListener {
                    currentFilter = filter
                    styleFilterButtons()
                    applyFilter()
                }
            }
            filterButtons[filter] = pill
            filterRow.addView(pill)
        }
        styleFilterButtons()
        root.addView(filterRow)
        root.addView(hairline(context, dp, 0f))
        root.addView(progress)
        root.addView(tvEmpty)
        root.addView(recycler)

        fun refreshAudit() {
            scope.launch {
                MusicLibraryStore.ensureLoaded(context)
                val tracks = MusicLibraryStore.snapshot.value.tracks
                val results = MusicCoverAuditService.auditLibrary(tracks)
                allAudits = results
                val miss = results.count { it.status == CoverQualityStatus.MISSING }
                val low = results.count { it.status == CoverQualityStatus.LOW_RES }
                tvSubtitle.text = "${miss + low} Needs Fix · $miss Missing · $low Low-Res"
                progress.visibility = View.GONE
                applyFilter()
            }
        }

        adapter = AuditListAdapter { audit ->
            showItunesPickerSheet(context, audit, accent) { _ ->
                refreshAudit()
            }
        }
        recycler.adapter = adapter

        // 下部クイック導線: 編集後にすぐ Google Drive 差分確認＆上書きへ進める
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((18 * dp).toInt(), (12 * dp).toInt(), (18 * dp).toInt(), (2 * dp).toInt())
        }
        val btnSyncDrive = TextView(context).apply {
            text = "Check & Sync Changes with Drive"
            textSize = 14.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(COLOR_SURFACE)
                setStroke((1 * dp).toInt(), 0x26FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                dialog.dismiss()
                MusicDriveDiffDialog.show(context)
            }
        }
        footer.addView(btnSyncDrive)
        root.addView(footer)

        dialog.setContentView(root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()

        refreshAudit()
    }

    /** Song Info などから単曲の iTunes 高画質ジャケット検索シートを直接開く */
    fun showForTrack(
        context: Context,
        track: MusicTrack,
        onApplied: (ItunesCoverCandidate) -> Unit = {}
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        scope.launch {
            val audit = MusicCoverAuditService.auditLibrary(listOf(track)).firstOrNull()
                ?: TrackCoverAudit(track, 0, 0, CoverQualityStatus.MISSING)
            showItunesPickerSheet(context, audit, accent) { chosen ->
                onApplied(chosen)
            }
            scope.cancel()
        }
    }

    /** 単曲向けの Apple Music 風 iTunes 高画質ジャケット検索・適用シート */
    private fun showItunesPickerSheet(
        context: Context,
        audit: TrackCoverAudit,
        accent: Int,
        onApplied: (ItunesCoverCandidate) -> Unit
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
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
            setPadding(0, (10 * dp).toInt(), 0, (16 * dp).toInt())
        }
        root.addView(buildGrabber(context, dp))

        // ヘッダー
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((20 * dp).toInt(), (2 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt())
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(context).apply {
            text = audit.track.title
            textSize = 18f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val curLabel = if (audit.artWidth > 0) "${audit.artWidth}×${audit.artHeight}" else "No Artwork"
        titleCol.addView(TextView(context).apply {
            text = "${audit.track.artist} · Current: $curLabel"
            textSize = 12.5f
            setTextColor(COLOR_SECONDARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        header.addView(titleCol)
        header.addView(TextView(context).apply {
            text = "Close"
            textSize = 15.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { pickerDialog.dismiss() }
        })
        root.addView(header)

        // 検索バー
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((18 * dp).toInt(), (2 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
        }
        val etQuery = EditText(context).apply {
            setText("${audit.track.title} ${audit.track.artist}".trim())
            hint = "Search iTunes artwork..."
            setHintTextColor(COLOR_SECONDARY)
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = GradientDrawable().apply {
                cornerRadius = 10 * dp
                setColor(COLOR_SURFACE)
            }
            setPadding((12 * dp).toInt(), (9 * dp).toInt(), (12 * dp).toInt(), (9 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * dp).toInt()
            }
        }
        val btnSearch = TextView(context).apply {
            text = "Search"
            textSize = 13.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = GradientDrawable().apply {
                cornerRadius = 10 * dp
                setColor(accent)
            }
            setPadding((14 * dp).toInt(), (9 * dp).toInt(), (14 * dp).toInt(), (9 * dp).toInt())
        }
        searchRow.addView(etQuery)
        searchRow.addView(btnSearch)
        root.addView(searchRow)

        // 選択中ジャケットの Before → After プレビュー＋実解像度表示バー
        val previewBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(COLOR_SURFACE)
            }
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins((18 * dp).toInt(), 0, (18 * dp).toInt(), (8 * dp).toInt())
            }
        }
        val ivSelectedPreview = ImageView(context).apply {
            val s = (48 * dp).toInt()
            layoutParams = LinearLayout.LayoutParams(s, s)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                cornerRadius = 8 * dp
                setColor(COLOR_SHEET_BG)
            }
            clipToOutline = true
        }
        val previewInfo = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (12 * dp).toInt()
            }
        }
        val tvSelectedTitle = TextView(context).apply {
            text = "Select an artwork below"
            textSize = 13.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val tvSelectedRes = TextView(context).apply {
            text = "Current: $curLabel"
            textSize = 12f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (2 * dp).toInt(), 0, 0)
        }
        previewInfo.addView(tvSelectedTitle)
        previewInfo.addView(tvSelectedRes)
        previewBar.addView(ivSelectedPreview)
        previewBar.addView(previewInfo)
        root.addView(previewBar)

        val tvState = TextView(context).apply {
            text = "Searching iTunes..."
            textSize = 13f
            setTextColor(COLOR_SECONDARY)
            gravity = Gravity.CENTER
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
        }
        root.addView(tvState)

        var selectedCandidate: ItunesCoverCandidate? = null
        var applying = false

        val btnApply = TextView(context).apply {
            text = "Apply High-Res Artwork"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(accent)
            }
            alpha = 0.45f
            isEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), 0)
            }
        }

        val gridAdapter = ItunesGridAdapter(accentColor = accent) { cand ->
            selectedCandidate = cand
            btnApply.isEnabled = !applying
            btnApply.alpha = if (btnApply.isEnabled) 1f else 0.45f
            tvSelectedTitle.text = cand.album.ifBlank { cand.title }
            tvSelectedRes.text = "Current: $curLabel  →  Loading resolution..."
            tvSelectedRes.setTextColor(COLOR_SECONDARY)
            Glide.with(ivSelectedPreview)
                .asBitmap()
                .load(cand.imageUrl)
                .override(Target.SIZE_ORIGINAL)
                .listener(object : RequestListener<Bitmap> {
                    override fun onLoadFailed(
                        e: GlideException?,
                        model: Any?,
                        target: Target<Bitmap>,
                        isFirstResource: Boolean
                    ): Boolean {
                        tvSelectedRes.text = "Current: $curLabel  →  Failed to load"
                        return false
                    }

                    override fun onResourceReady(
                        resource: Bitmap,
                        model: Any,
                        target: Target<Bitmap>?,
                        dataSource: DataSource,
                        isFirstResource: Boolean
                    ): Boolean {
                        val resLabel = "${resource.width}×${resource.height}"
                        tvSelectedRes.text = "Current: $curLabel  →  Selected: $resLabel"
                        tvSelectedRes.setTextColor(COLOR_BADGE_OK_FG)
                        return false
                    }
                })
                .into(ivSelectedPreview)
        }

        val maxGridHeight = (context.resources.displayMetrics.heightPixels * 0.44f).toInt()
        val grid = object : RecyclerView(context) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val capped = MeasureSpec.makeMeasureSpec(maxGridHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthSpec, capped)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            layoutManager = GridLayoutManager(context, 3)
            setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), 0)
            clipToPadding = false
            adapter = gridAdapter
        }
        root.addView(grid)
        root.addView(btnApply)

        fun executeSearch() {
            val q = etQuery.text?.toString().orEmpty().trim()
            if (q.isEmpty()) {
                return
            }
            selectedCandidate = null
            btnApply.isEnabled = false
            btnApply.alpha = 0.45f
            tvState.visibility = View.VISIBLE
            tvState.text = "Searching iTunes..."
            gridAdapter.submit(emptyList())
            scope.launch {
                val results = MusicCoverAuditService.searchItunes(q)
                if (results.isEmpty()) {
                    tvState.text = "No results. Try shortening the query."
                } else {
                    tvState.visibility = View.GONE
                    gridAdapter.submit(results)
                }
            }
        }

        btnSearch.setOnClickListener { executeSearch() }
        etQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                executeSearch()
                true
            } else {
                false
            }
        }

        btnApply.setOnClickListener {
            val chosen = selectedCandidate ?: return@setOnClickListener
            if (applying) {
                return@setOnClickListener
            }
            applying = true
            btnApply.isEnabled = false
            btnApply.alpha = 0.5f
            btnApply.text = "Embedding into audio..."
            scope.launch {
                val bytes = MusicCoverAuditService.downloadImageBytes(chosen.imageUrl)
                if (bytes == null || bytes.isEmpty()) {
                    Toast.makeText(context, "Failed to download artwork", Toast.LENGTH_SHORT).show()
                    applying = false
                    btnApply.isEnabled = true
                    btnApply.alpha = 1f
                    btnApply.text = "Apply High-Res Artwork"
                    return@launch
                }
                MusicCoverAuditService.applyCoverToTrack(context, audit.track, bytes)
                Toast.makeText(context, "Updated artwork for ${audit.track.title}", Toast.LENGTH_SHORT).show()
                pickerDialog.dismiss()
                onApplied(chosen)
            }
        }

        pickerDialog.setContentView(root)
        pickerDialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        pickerDialog.behavior.skipCollapsed = true
        pickerDialog.setOnDismissListener { scope.cancel() }
        pickerDialog.show()

        executeSearch()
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

    private class AuditListAdapter(
        private val onClick: (TrackCoverAudit) -> Unit
    ) : RecyclerView.Adapter<AuditListAdapter.Holder>() {

        private val items = mutableListOf<TrackCoverAudit>()

        fun submit(list: List<TrackCoverAudit>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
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
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((20 * dp).toInt(), (9 * dp).toInt(), (18 * dp).toInt(), (9 * dp).toInt())
            }
            val artBox = FrameLayout(ctx).apply {
                val s = (50 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s)
                background = GradientDrawable().apply {
                    cornerRadius = 8 * dp
                    setColor(COLOR_SURFACE)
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
                    marginEnd = (10 * dp).toInt()
                }
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 15.5f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvArtist = TextView(ctx).apply {
                textSize = 13f
                setTextColor(COLOR_SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(tvTitle)
            textCol.addView(tvArtist)
            row.addView(textCol)

            val tvBadge = TextView(ctx).apply {
                textSize = 11.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
            }
            row.addView(tvBadge)
            wrapper.addView(row)

            val divider = hairline(ctx, dp, 84f)
            wrapper.addView(divider)
            return Holder(wrapper, ivArt, ivPlaceholder, tvTitle, tvArtist, tvBadge, divider, dp)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.track.title
            holder.tvArtist.text = item.track.artist
            MusicArtworkBinder.bind(
                holder.ivArt,
                holder.ivPlaceholder,
                item.track.thumbPath,
                item.track.artPath
            )
            val (label, bg, fg) = when (item.status) {
                CoverQualityStatus.MISSING -> Triple("Missing", COLOR_BADGE_MISS_BG, COLOR_BADGE_MISS_FG)
                CoverQualityStatus.LOW_RES -> Triple(
                    "${item.artWidth}×${item.artHeight}",
                    COLOR_BADGE_LOW_BG,
                    COLOR_BADGE_LOW_FG
                )
                CoverQualityStatus.OK -> Triple(
                    "${item.artWidth}×${item.artHeight}",
                    COLOR_BADGE_OK_BG,
                    COLOR_BADGE_OK_FG
                )
            }
            holder.tvBadge.text = label
            holder.tvBadge.setTextColor(fg)
            holder.tvBadge.background = GradientDrawable().apply {
                cornerRadius = 6 * holder.dp
                setColor(bg)
            }
            holder.divider.visibility = if (position == items.lastIndex) View.GONE else View.VISIBLE
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class Holder(
            itemView: View,
            val ivArt: ImageView,
            val ivPlaceholder: View,
            val tvTitle: TextView,
            val tvArtist: TextView,
            val tvBadge: TextView,
            val divider: View,
            val dp: Float
        ) : RecyclerView.ViewHolder(itemView)
    }

    private class ItunesGridAdapter(
        private val accentColor: Int,
        private val onPick: (ItunesCoverCandidate) -> Unit
    ) : RecyclerView.Adapter<ItunesGridAdapter.Holder>() {

        private val items = mutableListOf<ItunesCoverCandidate>()
        private var selectedPos = -1

        fun submit(list: List<ItunesCoverCandidate>) {
            items.clear()
            items.addAll(list)
            selectedPos = -1
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((5 * dp).toInt(), (5 * dp).toInt(), (5 * dp).toInt(), (8 * dp).toInt())
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val iv = ImageView(ctx).apply {
                val side = ((ctx.resources.displayMetrics.widthPixels - 58 * dp) / 3f).toInt().coerceAtLeast(80)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, side)
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
            }
            val tv = TextView(ctx).apply {
                textSize = 11f
                setTextColor(COLOR_SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            cell.addView(iv)
            cell.addView(tv)
            return Holder(cell, iv, tv, dp)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val selected = position == selectedPos
            holder.itemView.background = GradientDrawable().apply {
                cornerRadius = 10 * holder.dp
                setColor(if (selected) 0x33FFFFFF else Color.TRANSPARENT)
                if (selected) {
                    setStroke((2 * holder.dp).toInt().coerceAtLeast(2), accentColor)
                }
            }
            holder.iv.background = GradientDrawable().apply {
                cornerRadius = 8 * holder.dp
                setColor(COLOR_SURFACE)
            }
            Glide.with(holder.iv)
                .load(item.imageUrl)
                .centerCrop()
                .into(holder.iv)
            holder.tv.text = item.album.ifBlank { item.title }
            holder.itemView.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) {
                    return@setOnClickListener
                }
                val old = selectedPos
                selectedPos = pos
                if (old >= 0) {
                    notifyItemChanged(old)
                }
                notifyItemChanged(pos)
                onPick(items[pos])
            }
        }

        override fun getItemCount(): Int = items.size

        class Holder(
            itemView: View,
            val iv: ImageView,
            val tv: TextView,
            val dp: Float
        ) : RecyclerView.ViewHolder(itemView)
    }
}
