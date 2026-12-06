package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * Favorite List の表示順を再生リスト風の横長ジャケットリスト＋ハンバーガーハンドルで
 * ドラッグ並べ替えできる Apple Music 風の大型ポップアップモーダル。
 */
internal object MusicFavoriteListReorderDialog {

    fun show(context: Context) {
        val snap = MusicLibraryStore.snapshot.value
        if (snap.favoriteListTags.size < 2) {
            Toast.makeText(context, "並べ替えるには Favorite List に 2 件以上必要です", Toast.LENGTH_SHORT).show()
            return
        }

        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.68f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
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

        // Apple Music 風グラバーバー
        root.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams((40 * dp).toInt(), (4 * dp).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (10 * dp).toInt()
                bottomMargin = (4 * dp).toInt()
            }
            background = GradientDrawable().apply {
                cornerRadius = 2f * dp
                setColor(0x55FFFFFF)
            }
        })

        // ヘッダーバー
        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        val btnCancel = TextView(context).apply {
            text = "キャンセル"
            textSize = 15f
            setTextColor(0xFF98989D.toInt())
            setPadding((6 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        val tvTitle = TextView(context).apply {
            text = "Favorite List 並べ替え"
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnDone = TextView(context).apply {
            text = "完了"
            textSize = 15.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt())
        }
        topBar.addView(btnCancel)
        topBar.addView(tvTitle)
        topBar.addView(btnDone)
        root.addView(topBar)

        root.addView(TextView(context).apply {
            text = "右端の ≡ を上下にドラッグして順番を変更できます"
            textSize = 12.5f
            setTextColor(0xFF98989D.toInt())
            setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), (10 * dp).toInt())
        })

        root.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * dp).toInt())
            setBackgroundColor(0x1FFFFFFF)
        })

        lateinit var touchHelper: ItemTouchHelper
        val adapter = ReorderRowAdapter(
            snapshot = snap,
            onStartDrag = { holder -> touchHelper.startDrag(holder) }
        )

        val recycler = RecyclerView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            setPadding(0, (6 * dp).toInt(), 0, (14 * dp).toInt())
            clipToPadding = false
        }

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
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                adapter.moveLocal(from, to)
                return true
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                    viewHolder.itemView.setBackgroundColor(0xFF2C2C2E.toInt())
                    viewHolder.itemView.elevation = 10f * dp
                    viewHolder.itemView.animate().scaleX(1.02f).scaleY(1.02f).setDuration(110L).start()
                }
            }

            override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(rv, viewHolder)
                viewHolder.itemView.setBackgroundColor(Color.TRANSPARENT)
                viewHolder.itemView.elevation = 0f
                viewHolder.itemView.animate().scaleX(1f).scaleY(1f).setDuration(110L).start()
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
        })
        touchHelper.attachToRecyclerView(recycler)
        root.addView(recycler)

        btnDone.setOnClickListener {
            MusicLibraryStore.setFavoriteListTags(context, adapter.currentTags())
            dialog.dismiss()
        }

        dialog.setContentView(root)
        dialog.show()

        val dm = context.resources.displayMetrics
        dialog.window?.setLayout(
            (dm.widthPixels * 0.94f).toInt(),
            (dm.heightPixels * 0.86f).toInt()
        )
    }

    private class ReorderRowAdapter(
        private val snapshot: MusicLibrarySnapshot,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
    ) : RecyclerView.Adapter<ReorderRowAdapter.Holder>() {

        private val items: MutableList<String> = snapshot.favoriteListTags.toMutableList()

        fun currentTags(): List<String> = items.toList()

        fun moveLocal(from: Int, to: Int) {
            if (from !in items.indices || to !in items.indices || from == to) return
            val moved = items.removeAt(from)
            items.add(to, moved)
            notifyItemMoved(from, to)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                )
                setPadding((16 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
            }

            val artBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams((52 * dp).toInt(), (52 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 10f * dp
                    setColor(0xFF2C2C2E.toInt())
                }
                clipToOutline = true
            }
            val ivArt = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val tvPlaceholder = TextView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                gravity = Gravity.CENTER
                text = "♪"
                textSize = 20f
                setTextColor(0xFF8E8E93.toInt())
            }
            artBox.addView(tvPlaceholder)
            artBox.addView(ivArt)
            row.addView(artBox)

            val metaCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (14 * dp).toInt()
                    marginEnd = (8 * dp).toInt()
                }
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 15.5f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvSub = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(0xFF98989D.toInt())
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
            metaCol.addView(tvTitle)
            metaCol.addView(tvSub)
            row.addView(metaCol)

            val ivHandle = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt())
                setPadding((10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt(), (10 * dp).toInt())
                setImageResource(R.drawable.ic_music_drag_handle)
                setColorFilter(0xFF98989D.toInt())
                contentDescription = "Drag to reorder"
            }
            row.addView(ivHandle)

            return Holder(row, ivArt, tvPlaceholder, tvTitle, tvSub, ivHandle)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val tag = items[position]
            val count = snapshot.tracksWithTag(tag).size
            val coverPath = snapshot.coverPathForTag(tag)

            holder.tvTitle.text = tag
            holder.tvSub.text = "$count songs"
            MusicArtworkBinder.bind(holder.ivArt, holder.placeholder, coverPath)

            holder.ivHandle.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    onStartDrag(holder)
                }
                true
            }
        }

        override fun getItemCount(): Int = items.size

        class Holder(
            itemView: View,
            val ivArt: ImageView,
            val placeholder: View,
            val tvTitle: TextView,
            val tvSub: TextView,
            val ivHandle: ImageView
        ) : RecyclerView.ViewHolder(itemView)
    }
}
