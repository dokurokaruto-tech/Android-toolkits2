package com.example.kennys_dokidoki_wallpaper

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Apple Music 風のタグ選択モーダル。
 * お気に入りタグを常に最上部に優先表示し、Favorite List への登録や新規タグ作成を行う。
 */
internal object MusicTagPickerSheet {

    fun showForFavoriteList(context: Context) {
        val snap = MusicLibraryStore.snapshot.value
        showPicker(
            context = context,
            title = "Favorite List",
            initialSelected = snap.favoriteListTags,
            excludedLower = emptySet()
        ) { chosen ->
            MusicLibraryStore.setFavoriteListTags(context, chosen)
        }
    }

    /** Song Info から呼び出し、この楽曲へ付与するタグをプール（お気に入り優先）から選択する */
    fun showForTrackTags(
        context: Context,
        initialSelected: List<String>,
        excludedLower: Set<String> = emptySet(),
        onDone: (List<String>) -> Unit
    ) {
        showPicker(
            context = context,
            title = "Select Tags",
            initialSelected = initialSelected,
            excludedLower = excludedLower,
            onDone = onDone
        )
    }

    private fun showPicker(
        context: Context,
        title: String,
        initialSelected: List<String>,
        excludedLower: Set<String>,
        onDone: (List<String>) -> Unit
    ) {
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        val selectedLower = LinkedHashMap<String, String>()
        for (item in initialSelected) {
            val clean = item.trim()
            if (clean.isNotEmpty()) {
                selectedLower[clean.lowercase()] = clean
            }
        }

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.68f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 22f * dp
                setColor(0xFF1C1C1E.toInt())
                setStroke((1 * dp).toInt(), 0x26FFFFFF)
            }
            clipToOutline = true
        }
        root.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams((40 * dp).toInt(), (4 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (10 * dp).toInt()
                bottomMargin = (2 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 2f * dp
                setColor(0x55FFFFFF)
            }
        })

        // トップバー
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
            text = title
            textSize = 17f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnDone = TextView(context).apply {
            textSize = 15.5f
            setTextColor(accent)
            setTypeface(typeface, Typeface.BOLD)
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
        }
        fun refreshDoneLabel() {
            btnDone.text = "Done (${selectedLower.size})"
        }
        refreshDoneLabel()

        btnDone.setOnClickListener {
            onDone(selectedLower.values.toList())
            dialog.dismiss()
        }
        topBar.addView(btnCancel)
        topBar.addView(tvTitle)
        topBar.addView(btnDone)
        root.addView(topBar)

        // 検索 + 新規タグ追加バー
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), (10 * dp).toInt())
        }
        val etSearch = EditText(context).apply {
            hint = "Search tags..."
            textSize = 14.5f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#8E8A9B"))
            setSingleLine(true)
            background = GradientDrawable().apply {
                cornerRadius = 12 * dp
                setColor(0xFF1C1B24.toInt())
            }
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnNew = TextView(context).apply {
            text = "+ New"
            textSize = 14f
            setTextColor(accent)
            setTypeface(typeface, Typeface.BOLD)
            setPadding((12 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt())
        }
        searchRow.addView(etSearch)
        searchRow.addView(btnNew)
        root.addView(searchRow)

        lateinit var adapter: TagRowAdapter
        fun currentSortedTags(query: String): List<Pair<String, Int>> {
            val currentSnap = MusicLibraryStore.snapshot.value
            val all = currentSnap.allTagsWithCount()
                .filterNot { it.first.lowercase() in excludedLower }
            val q = query.trim().lowercase()
            // allTagsWithCount() が既にお気に入り星タグ最優先でソート済み
            return if (q.isEmpty()) all else all.filter { it.first.lowercase().contains(q) }
        }

        adapter = TagRowAdapter(
            accentColor = accent,
            isStarred = { tag -> MusicLibraryStore.snapshot.value.isFavoriteTag(tag) },
            isSelected = { tag -> tag.lowercase() in selectedLower },
            onToggle = { tag ->
                val key = tag.lowercase()
                if (key in selectedLower) {
                    selectedLower.remove(key)
                } else {
                    selectedLower[key] = tag
                }
                refreshDoneLabel()
            }
        )
        adapter.submit(currentSortedTags(""))

        val recycler = RecyclerView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
        }
        root.addView(recycler)

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                adapter.submit(currentSortedTags(s?.toString().orEmpty()))
            }
        })

        btnNew.setOnClickListener {
            val input = EditText(context).apply {
                hint = "New tag name"
                setSingleLine(true)
            }
            AlertDialog.Builder(context)
                .setTitle("New Tag")
                .setView(input)
                .setPositiveButton("Create") { _, _ ->
                    val name = input.text?.toString().orEmpty().trim().removePrefix("#").trim()
                    if (name.isEmpty()) {
                        return@setPositiveButton
                    }
                    MusicLibraryStore.addTagToPool(context, name)
                    selectedLower[name.lowercase()] = name
                    refreshDoneLabel()
                    adapter.submit(currentSortedTags(etSearch.text?.toString().orEmpty()))
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        dialog.setContentView(root)
        dialog.show()
        val dm = context.resources.displayMetrics
        dialog.window?.setLayout(
            (dm.widthPixels * 0.94f).toInt(),
            (dm.heightPixels * 0.86f).toInt()
        )
    }

    private class TagRowAdapter(
        private val accentColor: Int,
        private val isStarred: (String) -> Boolean,
        private val isSelected: (String) -> Boolean,
        private val onToggle: (String) -> Unit
    ) : RecyclerView.Adapter<TagRowAdapter.Holder>() {

        private var items: List<Pair<String, Int>> = emptyList()

        fun submit(list: List<Pair<String, Int>>) {
            items = list
            notifyDataSetChanged()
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
                setPadding((18 * dp).toInt(), (13 * dp).toInt(), (18 * dp).toInt(), (13 * dp).toInt())
            }
            val tvCheck = TextView(ctx).apply {
                val s = (24 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(s, s).apply {
                    marginEnd = (12 * dp).toInt()
                }
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(Color.WHITE)
            }
            val tvName = TextView(ctx).apply {
                textSize = 15.5f
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvCount = TextView(ctx).apply {
                textSize = 13f
                setTextColor(Color.parseColor("#9A96A8"))
            }
            row.addView(tvCheck)
            row.addView(tvName)
            row.addView(tvCount)
            return Holder(row, tvCheck, tvName, tvCount)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val (tag, count) = items[position]
            val dp = holder.itemView.resources.displayMetrics.density
            val selected = isSelected(tag)
            val starred = isStarred(tag)

            if (selected) {
                holder.tvCheck.text = "✓"
                holder.tvCheck.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accentColor)
                }
            } else {
                holder.tvCheck.text = ""
                holder.tvCheck.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.TRANSPARENT)
                    setStroke((1.5f * dp).toInt(), Color.parseColor("#7D798A"))
                }
            }
            holder.tvName.text = if (starred) "★ #$tag" else "#$tag"
            holder.tvCount.text = "$count songs"
            holder.itemView.setOnClickListener {
                onToggle(tag)
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    notifyItemChanged(pos)
                }
            }
        }

        override fun getItemCount(): Int = items.size

        class Holder(
            itemView: View,
            val tvCheck: TextView,
            val tvName: TextView,
            val tvCount: TextView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
