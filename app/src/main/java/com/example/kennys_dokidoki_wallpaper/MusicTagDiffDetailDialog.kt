package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

/**
 * タグ・Favorite List・並び順・楽曲メタデータの全差分を省略なしで比較し、
 * 全体方向（クラウド→端末 / 端末→クラウド / スキップ）と項目ごとの反映有無・曲別方向を指定できる詳細画面。
 */
internal object MusicTagDiffDetailDialog {

    private const val COLOR_BG = 0xFF000000.toInt()
    private const val COLOR_SURFACE = 0xFF1C1C1E.toInt()
    private const val COLOR_ELEVATED = 0xFF2C2C2E.toInt()
    private const val COLOR_DOCK = 0xFF111113.toInt()
    private const val COLOR_SECONDARY = 0xFF98989D.toInt()
    private const val COLOR_BODY = 0xFFD1D1D6.toInt()
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_HAIRLINE = 0x1AFFFFFF
    private const val MIN_TOUCH_DP = 48

    private enum class CategoryFilter(val label: String) {
        ALL("すべて"),
        FAVORITE("Favorite List"),
        TAG_POOL("タグ一覧"),
        ORDER("並び順"),
        TRACKS("楽曲メタデータ")
    }

    private enum class PresenceSide {
        CLOUD_ONLY,
        PHONE_ONLY
    }

    private sealed class DetailRow(val category: CategoryFilter, val searchBlob: String) {
        data class FavoriteItem(
            val tag: String,
            val side: PresenceSide
        ) : DetailRow(CategoryFilter.FAVORITE, tag.lowercase(Locale.ROOT))

        data class PoolTagItem(
            val tag: String,
            val side: PresenceSide
        ) : DetailRow(CategoryFilter.TAG_POOL, tag.lowercase(Locale.ROOT))

        data class OrderItem(
            val tag: String,
            val localCount: Int,
            val remoteCount: Int
        ) : DetailRow(CategoryFilter.ORDER, tag.lowercase(Locale.ROOT))

        data class TrackItem(
            val change: TrackTagChange,
            val lines: List<String>
        ) : DetailRow(
            CategoryFilter.TRACKS,
            buildString {
                append(change.title).append(' ')
                append(change.oldArtist).append(' ')
                append(change.newArtist).append(' ')
                append(change.oldAlbum).append(' ')
                append(change.newAlbum).append(' ')
                append(change.oldTags.joinToString(" ")).append(' ')
                append(change.newTags.joinToString(" "))
            }.lowercase(Locale.ROOT)
        )
    }

    fun show(
        context: Context,
        diff: MusicTagSyncDiff,
        initialPlan: TagSyncPlan,
        onConfirmed: (TagSyncPlan) -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_DOCK
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        var draftAction = initialPlan.action
        val excludedTracks = LinkedHashSet(initialPlan.excludedTrackIds)
        val excludedFavs = LinkedHashSet(initialPlan.excludedFavoriteLists)
        val excludedPool = LinkedHashSet(initialPlan.excludedPoolTags)
        val excludedOrders = LinkedHashSet(initialPlan.excludedOrderTags)
        val trackOverrides = LinkedHashMap(initialPlan.trackSourceOverrides)

        fun currentPlan(): TagSyncPlan = TagSyncPlan(
            action = draftAction,
            excludedTrackIds = HashSet(excludedTracks),
            excludedFavoriteLists = HashSet(excludedFavs),
            excludedPoolTags = HashSet(excludedPool),
            excludedOrderTags = HashSet(excludedOrders),
            trackSourceOverrides = HashMap(trackOverrides)
        )

        val allRows = buildAllRows(diff)
        var selectedFilter = CategoryFilter.ALL
        var searchQuery = ""
        var visibleRows: List<DetailRow> = allRows

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        // ナビゲーションバー
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (4 * dp).toInt())
        }
        val btnBack = TextView(context).apply {
            text = "‹ 戻る"
            textSize = 16f
            setTextColor(accent)
            minHeight = (MIN_TOUCH_DP * dp).toInt()
            gravity = Gravity.CENTER_VERTICAL
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((6 * dp).toInt(), 0, (12 * dp).toInt(), 0)
            setOnClickListener { dialog.dismiss() }
        }
        val tvTitle = TextView(context).apply {
            text = "タグ・メタデータ詳細比較"
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnSelectAll = makeSmallPill(context, "全選択", accent, dp)
        val btnClearAll = makeSmallPill(context, "全解除", COLOR_SECONDARY, dp)
        navBar.addView(btnBack)
        navBar.addView(tvTitle)
        navBar.addView(btnSelectAll)
        navBar.addView(btnClearAll)
        root.addView(navBar)

        // 全体方向セレクタ（3状態）
        val dirCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
        }
        val dirRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCloudToPhone = makeDirButton(context, "クラウド → 端末", dp)
        val btnPhoneToCloud = makeDirButton(context, "端末 → クラウド", dp)
        val btnSkipAll = makeDirButton(context, "スキップ", dp)
        dirRow.addView(btnCloudToPhone)
        dirRow.addView(btnPhoneToCloud)
        dirRow.addView(btnSkipAll)
        val tvDirHint = TextView(context).apply {
            textSize = 12f
            setTextColor(COLOR_SECONDARY)
            setPadding((2 * dp).toInt(), (6 * dp).toInt(), 0, 0)
        }
        dirCard.addView(dirRow)
        dirCard.addView(tvDirHint)
        root.addView(dirCard)

        // 検索バー
        val etSearch = EditText(context).apply {
            hint = "曲名・タグ・アーティストで絞り込み"
            setHintTextColor(COLOR_SECONDARY)
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            minHeight = (MIN_TOUCH_DP * dp).toInt()
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(COLOR_SURFACE)
                setStroke((1 * dp).toInt(), COLOR_HAIRLINE)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins((16 * dp).toInt(), 0, (16 * dp).toInt(), (8 * dp).toInt())
            }
        }
        root.addView(etSearch)

        // カテゴリフィルタチップ
        val filterScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), (8 * dp).toInt())
        }
        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        filterScroll.addView(filterRow)
        root.addView(filterScroll)

        // 省略なしの全件リスト
        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setPadding((14 * dp).toInt(), (4 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt())
            clipToPadding = false
        }
        root.addView(recycler)

        // ボトム確定バー
        val bottomDock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_DOCK)
        }
        bottomDock.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * dp).toInt())
            setBackgroundColor(COLOR_HAIRLINE)
        })
        val btnConfirm = TextView(context).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            minHeight = (MIN_TOUCH_DP * dp).toInt()
            setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(accent)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            }
        }
        bottomDock.addView(btnConfirm)
        root.addView(bottomDock)

        val filterChips = LinkedHashMap<CategoryFilter, TextView>()
        lateinit var adapter: DetailAdapter

        fun refreshConfirmText() {
            val plan = currentPlan()
            val sel = plan.selectedItemCount(diff)
            val total = plan.totalItemCount(diff)
            btnConfirm.text = if (plan.action == TagSyncAction.SKIP && sel == 0) {
                "スキップで確定"
            } else {
                "設定を確定（反映対象 $sel / $total 件）"
            }
        }

        fun refreshDirButtons() {
            styleDirButton(btnCloudToPhone, draftAction == TagSyncAction.CLOUD_TO_PHONE, COLOR_SUCCESS, dp)
            styleDirButton(btnPhoneToCloud, draftAction == TagSyncAction.PHONE_TO_CLOUD, accent, dp)
            styleDirButton(btnSkipAll, draftAction == TagSyncAction.SKIP, COLOR_SECONDARY, dp)
            tvDirHint.text = when (draftAction) {
                TagSyncAction.CLOUD_TO_PHONE -> "チェック中の項目をクラウド側（music_tags_pc.json）の内容で端末へ反映します"
                TagSyncAction.PHONE_TO_CLOUD -> "チェック中の項目を端末の内容でクラウド（music_tags_pc.json）へ上書き反映します"
                TagSyncAction.SKIP -> "全体はスキップ（曲ごとに個別方向を指定した項目のみ反映されます）"
            }
            refreshConfirmText()
        }

        fun applyFilter() {
            val q = searchQuery.trim().lowercase(Locale.ROOT)
            visibleRows = allRows.filter { row ->
                val catOk = selectedFilter == CategoryFilter.ALL || row.category == selectedFilter
                val qOk = q.isEmpty() || row.searchBlob.contains(q)
                catOk && qOk
            }
            for ((cat, chip) in filterChips) {
                val active = cat == selectedFilter
                chip.setTextColor(if (active) Color.WHITE else COLOR_SECONDARY)
                chip.background = GradientDrawable().apply {
                    cornerRadius = 16f * dp
                    setColor(if (active) accent else COLOR_SURFACE)
                    if (!active) {
                        setStroke((1 * dp).toInt(), COLOR_HAIRLINE)
                    }
                }
            }
            adapter.submit(visibleRows)
        }

        adapter = DetailAdapter(
            accentColor = accent,
            globalActionProvider = { draftAction },
            isCheckedProvider = { row ->
                when (row) {
                    is DetailRow.FavoriteItem -> row.tag !in excludedFavs
                    is DetailRow.PoolTagItem -> row.tag !in excludedPool
                    is DetailRow.OrderItem -> row.tag !in excludedOrders
                    is DetailRow.TrackItem -> row.change.trackId !in excludedTracks
                }
            },
            trackOverrideProvider = { trackId -> trackOverrides[trackId] },
            onToggleChecked = { row, checked ->
                when (row) {
                    is DetailRow.FavoriteItem -> updateSet(excludedFavs, row.tag, checked)
                    is DetailRow.PoolTagItem -> updateSet(excludedPool, row.tag, checked)
                    is DetailRow.OrderItem -> updateSet(excludedOrders, row.tag, checked)
                    is DetailRow.TrackItem -> updateSet(excludedTracks, row.change.trackId, checked)
                }
                refreshConfirmText()
            },
            onCycleTrackOverride = { trackId ->
                val cur = trackOverrides[trackId]
                val next = when (cur) {
                    null -> TagSyncAction.PHONE_TO_CLOUD
                    TagSyncAction.PHONE_TO_CLOUD -> TagSyncAction.CLOUD_TO_PHONE
                    else -> null
                }
                if (next == null) {
                    trackOverrides.remove(trackId)
                } else {
                    trackOverrides[trackId] = next
                    excludedTracks.remove(trackId)
                }
                refreshConfirmText()
            }
        )
        recycler.adapter = adapter

        // カテゴリチップ生成（件数0の個別カテゴリは省いてスッキリさせる）
        for (cat in CategoryFilter.entries) {
            val count = if (cat == CategoryFilter.ALL) allRows.size else allRows.count { it.category == cat }
            if (cat != CategoryFilter.ALL && count == 0) {
                continue
            }
            val chip = TextView(context).apply {
                text = "${cat.label} ($count)"
                textSize = 12.5f
                minHeight = (36 * dp).toInt()
                gravity = Gravity.CENTER
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = (8 * dp).toInt()
                }
                setOnClickListener {
                    selectedFilter = cat
                    applyFilter()
                }
            }
            filterChips[cat] = chip
            filterRow.addView(chip)
        }

        btnCloudToPhone.setOnClickListener {
            draftAction = TagSyncAction.CLOUD_TO_PHONE
            refreshDirButtons()
            adapter.notifyDataSetChanged()
        }
        btnPhoneToCloud.setOnClickListener {
            draftAction = TagSyncAction.PHONE_TO_CLOUD
            refreshDirButtons()
            adapter.notifyDataSetChanged()
        }
        btnSkipAll.setOnClickListener {
            draftAction = TagSyncAction.SKIP
            refreshDirButtons()
            adapter.notifyDataSetChanged()
        }

        btnSelectAll.setOnClickListener {
            for (row in visibleRows) {
                when (row) {
                    is DetailRow.FavoriteItem -> excludedFavs.remove(row.tag)
                    is DetailRow.PoolTagItem -> excludedPool.remove(row.tag)
                    is DetailRow.OrderItem -> excludedOrders.remove(row.tag)
                    is DetailRow.TrackItem -> excludedTracks.remove(row.change.trackId)
                }
            }
            adapter.notifyDataSetChanged()
            refreshConfirmText()
        }
        btnClearAll.setOnClickListener {
            for (row in visibleRows) {
                when (row) {
                    is DetailRow.FavoriteItem -> excludedFavs.add(row.tag)
                    is DetailRow.PoolTagItem -> excludedPool.add(row.tag)
                    is DetailRow.OrderItem -> excludedOrders.add(row.tag)
                    is DetailRow.TrackItem -> excludedTracks.add(row.change.trackId)
                }
            }
            adapter.notifyDataSetChanged()
            refreshConfirmText()
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                applyFilter()
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        btnConfirm.setOnClickListener {
            onConfirmed(currentPlan())
            dialog.dismiss()
        }

        refreshDirButtons()
        applyFilter()
        dialog.setContentView(root)
        dialog.show()
    }

    private fun buildAllRows(diff: MusicTagSyncDiff): List<DetailRow> {
        val out = ArrayList<DetailRow>()
        for (tag in diff.addedFavoriteLists) {
            out.add(DetailRow.FavoriteItem(tag, PresenceSide.CLOUD_ONLY))
        }
        for (tag in diff.removedFavoriteLists) {
            out.add(DetailRow.FavoriteItem(tag, PresenceSide.PHONE_ONLY))
        }
        for (tag in diff.addedPoolTags) {
            out.add(DetailRow.PoolTagItem(tag, PresenceSide.CLOUD_ONLY))
        }
        for (tag in diff.removedPoolTags) {
            out.add(DetailRow.PoolTagItem(tag, PresenceSide.PHONE_ONLY))
        }
        for (tag in diff.orderChangedTags) {
            out.add(
                DetailRow.OrderItem(
                    tag = tag,
                    localCount = diff.localTagTrackOrders[tag]?.size ?: 0,
                    remoteCount = diff.remoteTagTrackOrders[tag]?.size ?: 0
                )
            )
        }
        for (ch in diff.trackTagChanges) {
            out.add(DetailRow.TrackItem(ch, ch.formatDiffLines()))
        }
        return out
    }

    private fun updateSet(excluded: MutableSet<String>, key: String, included: Boolean) {
        if (included) {
            excluded.remove(key)
        } else {
            excluded.add(key)
        }
    }

    private fun makeSmallPill(ctx: Context, label: String, color: Int, dp: Float): TextView = TextView(ctx).apply {
        text = label
        textSize = 12f
        setTextColor(color)
        minHeight = (36 * dp).toInt()
        gravity = Gravity.CENTER
        setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
        setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 14f * dp
            setColor((color and 0x00FFFFFF) or 0x20000000)
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = (6 * dp).toInt()
        }
    }

    private fun makeDirButton(ctx: Context, label: String, dp: Float): TextView = TextView(ctx).apply {
        text = label
        textSize = 12.5f
        gravity = Gravity.CENTER
        minHeight = (44 * dp).toInt()
        setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        setPadding((8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt(), (8 * dp).toInt())
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = (6 * dp).toInt()
        }
    }

    private fun styleDirButton(btn: TextView, selected: Boolean, activeColor: Int, dp: Float) {
        btn.setTextColor(if (selected) Color.WHITE else COLOR_SECONDARY)
        btn.background = GradientDrawable().apply {
            cornerRadius = 12f * dp
            if (selected) {
                setColor(activeColor)
            } else {
                setColor(COLOR_SURFACE)
                setStroke((1 * dp).toInt(), COLOR_HAIRLINE)
            }
        }
    }

    private class DetailAdapter(
        private val accentColor: Int,
        private val globalActionProvider: () -> TagSyncAction,
        private val isCheckedProvider: (DetailRow) -> Boolean,
        private val trackOverrideProvider: (String) -> TagSyncAction?,
        private val onToggleChecked: (DetailRow, Boolean) -> Unit,
        private val onCycleTrackOverride: (String) -> Unit
    ) : RecyclerView.Adapter<DetailAdapter.RowHolder>() {

        private var rows: List<DetailRow> = emptyList()

        fun submit(next: List<DetailRow>) {
            rows = next
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * dp).toInt()
                }
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_SURFACE)
                    setStroke((1 * dp).toInt(), COLOR_HAIRLINE)
                }
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val cb = CheckBox(ctx).apply {
                buttonTintList = ColorStateList.valueOf(accentColor)
                minWidth = (MIN_TOUCH_DP * dp).toInt()
                minHeight = (MIN_TOUCH_DP * dp).toInt()
            }
            val titleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvCategory = TextView(ctx).apply {
                textSize = 11f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 14.5f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            }
            titleCol.addView(tvCategory)
            titleCol.addView(tvTitle)

            val tvBadge = TextView(ctx).apply {
                textSize = 11.5f
                minHeight = (36 * dp).toInt()
                gravity = Gravity.CENTER
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                setPadding((10 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt(), (4 * dp).toInt())
            }
            topRow.addView(cb)
            topRow.addView(titleCol)
            topRow.addView(tvBadge)
            card.addView(topRow)

            val tvDetail = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(COLOR_BODY)
                setLineSpacing(4f * dp, 1f)
                setPadding((10 * dp).toInt(), (4 * dp).toInt(), (4 * dp).toInt(), (2 * dp).toInt())
            }
            card.addView(tvDetail)
            return RowHolder(card, cb, tvCategory, tvTitle, tvBadge, tvDetail)
        }

        override fun onBindViewHolder(holder: RowHolder, position: Int) {
            val row = rows[position]
            val dp = holder.itemView.resources.displayMetrics.density
            val globalAction = globalActionProvider()
            val checked = isCheckedProvider(row)

            holder.cb.setOnCheckedChangeListener(null)
            holder.cb.isChecked = checked
            holder.cb.setOnCheckedChangeListener { _, isChecked ->
                onToggleChecked(row, isChecked)
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    notifyItemChanged(pos)
                }
            }

            when (row) {
                is DetailRow.FavoriteItem -> bindPresenceRow(
                    holder, "Favorite List", "#${row.tag}", row.side, globalAction, checked, dp
                )
                is DetailRow.PoolTagItem -> bindPresenceRow(
                    holder, "タグ一覧", "#${row.tag}", row.side, globalAction, checked, dp
                )
                is DetailRow.OrderItem -> {
                    holder.tvCategory.text = "並び順"
                    holder.tvCategory.setTextColor(COLOR_SECONDARY)
                    holder.tvTitle.text = "#${row.tag}"
                    holder.tvDetail.text = "端末 ${row.localCount}曲 ↔ クラウド ${row.remoteCount}曲"
                    val (label, bg, fg) = when {
                        !checked || globalAction == TagSyncAction.SKIP ->
                            Triple("スキップ", COLOR_ELEVATED, COLOR_SECONDARY)
                        globalAction == TagSyncAction.CLOUD_TO_PHONE ->
                            Triple("クラウド順を採用", 0x2630D158, COLOR_SUCCESS)
                        else ->
                            Triple("端末順を送信", 0x28FA2D48, accentColor)
                    }
                    styleBadge(holder.tvBadge, label, bg, fg, dp)
                    holder.tvBadge.setOnClickListener(null)
                    holder.itemView.alpha = if (checked && globalAction != TagSyncAction.SKIP) 1f else 0.55f
                }
                is DetailRow.TrackItem -> {
                    val override = trackOverrideProvider(row.change.trackId)
                    val effAction = if (!checked) TagSyncAction.SKIP else (override ?: globalAction)
                    holder.tvCategory.text = "楽曲メタデータ"
                    holder.tvCategory.setTextColor(accentColor)
                    holder.tvTitle.text = row.change.title
                    holder.tvDetail.text = row.lines.joinToString("\n") { "• $it" }

                    val (label, bg, fg) = when {
                        !checked -> Triple("除外", COLOR_ELEVATED, COLOR_SECONDARY)
                        override == TagSyncAction.PHONE_TO_CLOUD ->
                            Triple("端末を採用 ↻", 0x28FA2D48, accentColor)
                        override == TagSyncAction.CLOUD_TO_PHONE ->
                            Triple("クラウドを採用 ↻", 0x2630D158, COLOR_SUCCESS)
                        globalAction == TagSyncAction.PHONE_TO_CLOUD ->
                            Triple("全体(端末→雲) ↻", 0x28FA2D48, accentColor)
                        globalAction == TagSyncAction.CLOUD_TO_PHONE ->
                            Triple("全体(雲→端末) ↻", 0x2630D158, COLOR_SUCCESS)
                        else -> Triple("全体(スキップ) ↻", COLOR_ELEVATED, COLOR_SECONDARY)
                    }
                    styleBadge(holder.tvBadge, label, bg, fg, dp)
                    holder.tvBadge.setOnClickListener {
                        onCycleTrackOverride(row.change.trackId)
                        val pos = holder.bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            notifyItemChanged(pos)
                        }
                    }
                    holder.itemView.alpha = if (effAction == TagSyncAction.SKIP) 0.55f else 1f
                }
            }

            holder.itemView.setOnClickListener {
                holder.cb.isChecked = !holder.cb.isChecked
            }
        }

        private fun bindPresenceRow(
            holder: RowHolder,
            categoryLabel: String,
            title: String,
            side: PresenceSide,
            globalAction: TagSyncAction,
            checked: Boolean,
            dp: Float
        ) {
            holder.tvCategory.text = categoryLabel
            holder.tvCategory.setTextColor(COLOR_SECONDARY)
            holder.tvTitle.text = title
            holder.tvDetail.text = if (side == PresenceSide.PHONE_ONLY) {
                "端末 あり ↔ クラウド なし"
            } else {
                "端末 なし ↔ クラウド あり"
            }
            val (label, bg, fg) = when {
                !checked || globalAction == TagSyncAction.SKIP ->
                    Triple("スキップ", COLOR_ELEVATED, COLOR_SECONDARY)
                globalAction == TagSyncAction.CLOUD_TO_PHONE && side == PresenceSide.CLOUD_ONLY ->
                    Triple("端末へ追加", 0x2630D158, COLOR_SUCCESS)
                globalAction == TagSyncAction.CLOUD_TO_PHONE && side == PresenceSide.PHONE_ONLY ->
                    Triple("端末から削除", 0x26FF453A, 0xFFFF453A.toInt())
                globalAction == TagSyncAction.PHONE_TO_CLOUD && side == PresenceSide.PHONE_ONLY ->
                    Triple("クラウドへ追加", 0x28FA2D48, accentColor)
                else ->
                    Triple("クラウドから削除", 0x26FF453A, 0xFFFF453A.toInt())
            }
            styleBadge(holder.tvBadge, label, bg, fg, dp)
            holder.tvBadge.setOnClickListener(null)
            holder.itemView.alpha = if (checked && globalAction != TagSyncAction.SKIP) 1f else 0.55f
        }

        private fun styleBadge(tv: TextView, label: String, bg: Int, fg: Int, dp: Float) {
            tv.text = label
            tv.setTextColor(fg)
            tv.background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor(bg)
            }
        }

        class RowHolder(
            itemView: View,
            val cb: CheckBox,
            val tvCategory: TextView,
            val tvTitle: TextView,
            val tvBadge: TextView,
            val tvDetail: TextView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
