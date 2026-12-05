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
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)
        val selectedLower = LinkedHashMap<String, String>()
        for (fav in snap.favoriteTags) {
            selectedLower[fav.lowercase()] = fav
        }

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
            text = "Favorite List"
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
            MusicLibraryStore.setFavoriteTags(context, selectedLower.values.toList())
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
            val all = MusicLibraryStore.snapshot.value.allTagsWithCount()
            val q = query.trim().lowercase()
            val filtered = if (q.isEmpty()) all else all.filter { it.first.lowercase().contains(q) }
            // お気に入り登録済み（または選択中）のタグを上に優先表示
            return filtered.sortedWith(
                compareByDescending<Pair<String, Int>> { it.first.lowercase() in selectedLower }
                    .thenByDescending { it.second }
                    .thenBy { it.first.lowercase() }
            )
        }

        adapter = TagRowAdapter(
            accentColor = accent,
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
    }

    private class TagRowAdapter(
        private val accentColor: Int,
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
            val tvStar = TextView(ctx).apply {
                textSize = 18f
                setPadding(0, 0, (12 * dp).toInt(), 0)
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
            row.addView(tvStar)
            row.addView(tvName)
            row.addView(tvCount)
            return Holder(row, tvStar, tvName, tvCount)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val (tag, count) = items[position]
            val selected = isSelected(tag)
            holder.tvStar.text = if (selected) "★" else "☆"
            holder.tvStar.setTextColor(if (selected) accentColor else Color.parseColor("#7D798A"))
            holder.tvName.text = "#$tag"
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
            val tvStar: TextView,
            val tvName: TextView,
            val tvCount: TextView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
