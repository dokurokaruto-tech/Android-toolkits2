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
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Google Drive のフォルダ階層を「マイドライブ」から辿って選択できる専用エクスプローラー GUI。
 * テキストで URL や ID を手入力せずに、タップ操作だけで同期先フォルダを決定できる。
 */
internal object DriveFolderPickerDialog {

    private const val ROOT_FOLDER_ID = "root"
    private const val ROOT_FOLDER_NAME = "マイドライブ"
    private const val COLOR_BG = 0xFF000000.toInt()
    private const val COLOR_SURFACE = 0xFF1C1C1E.toInt()
    private const val COLOR_ELEVATED = 0xFF2C2C2E.toInt()
    private const val COLOR_DOCK = 0xFF111113.toInt()
    private const val COLOR_ACCENT = 0xFFD0BCFF.toInt()
    private const val COLOR_ACCENT_SOFT = 0x26D0BCFF
    private const val COLOR_SECONDARY = 0xFF98989D.toInt()
    private const val COLOR_DANGER = 0xFFFF453A.toInt()

    private data class FolderCrumb(val id: String, val name: String)

    fun show(
        context: Context,
        gasUrl: String,
        gasToken: String,
        title: String = "Google Drive フォルダを選択",
        onSelected: (folderId: String, folderName: String) -> Unit
    ) {
        val cleanUrl = gasUrl.trim()
        val cleanToken = gasToken.trim()
        if (cleanUrl.isEmpty() || cleanToken.isEmpty()) {
            Toast.makeText(context, "先に GAS Web App URL とトークンを入力してください。", Toast.LENGTH_LONG).show()
            return
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_DOCK
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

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
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
        }
        val btnClose = TextView(context).apply {
            text = "‹ 閉じる"
            textSize = 16f
            setTextColor(COLOR_ACCENT)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        val btnUp = TextView(context).apply {
            text = "↑ 上の階層"
            textSize = 13.5f
            setTextColor(COLOR_ACCENT)
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(COLOR_ACCENT_SOFT)
            }
            visibility = View.GONE
        }
        navBar.addView(btnClose)
        navBar.addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        navBar.addView(btnUp)
        root.addView(navBar)

        // ヘッダー＋パンくず
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (20 * dp).toInt(), (12 * dp).toInt())
        }
        header.addView(TextView(context).apply {
            text = title
            textSize = 24f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
        })
        val tvBreadcrumb = TextView(context).apply {
            text = ROOT_FOLDER_NAME
            textSize = 13f
            setTextColor(COLOR_ACCENT)
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        header.addView(tvBreadcrumb)
        root.addView(header)

        // ローディング
        val loadingBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        loadingBox.addView(ProgressBar(context))
        val tvLoadingMsg = TextView(context).apply {
            text = "Google Drive へ接続中..."
            textSize = 13.5f
            setTextColor(COLOR_SECONDARY)
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), 0)
            gravity = Gravity.CENTER
        }
        loadingBox.addView(tvLoadingMsg)
        root.addView(loadingBox)

        // エラー / 空表示
        val tvEmpty = TextView(context).apply {
            textSize = 14f
            setTextColor(COLOR_SECONDARY)
            gravity = Gravity.CENTER
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(tvEmpty)

        // フォルダ一覧
        val folders = ArrayList<Pair<String, String>>()
        val crumbStack = ArrayDeque<FolderCrumb>().apply {
            addLast(FolderCrumb(ROOT_FOLDER_ID, ROOT_FOLDER_NAME))
        }
        var cachedAccessToken: String? = null
        var loadJob: Job? = null

        var openFolderRef: ((String, String, Boolean) -> Unit)? = null
        val adapter = FolderListAdapter(
            items = folders,
            dp = dp,
            onOpen = { id, name -> openFolderRef?.invoke(id, name, true) },
            onPick = { id, name ->
                onSelected(id, name)
                dialog.dismiss()
            }
        )
        val recycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
            visibility = View.GONE
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), (12 * dp).toInt())
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(recycler)

        // 下部選択ドック
        val dock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_DOCK)
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
        }
        val tvCurrentHint = TextView(context).apply {
            textSize = 12f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, 0, 0, (8 * dp).toInt())
            text = "フォルダをタップして中を開くか、右の「選択」を押してください"
        }
        val btnSelectCurrent = TextView(context).apply {
            text = "このフォルダを選択"
            textSize = 15f
            setTextColor(Color.BLACK)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            gravity = Gravity.CENTER
            setPadding(0, (13 * dp).toInt(), 0, (13 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(COLOR_ACCENT)
            }
        }
        dock.addView(tvCurrentHint)
        dock.addView(btnSelectCurrent)
        root.addView(dock)

        fun updateHeaderAndDock() {
            val current = crumbStack.last()
            tvBreadcrumb.text = crumbStack.joinToString(" › ") { it.name }
            btnUp.visibility = if (crumbStack.size > 1) View.VISIBLE else View.GONE
            val canSelectCurrent = current.id != ROOT_FOLDER_ID
            btnSelectCurrent.isEnabled = canSelectCurrent
            btnSelectCurrent.alpha = if (canSelectCurrent) 1f else 0.35f
            btnSelectCurrent.text = if (canSelectCurrent) {
                "「${current.name}」を選択"
            } else {
                "サブフォルダを選択してください"
            }
        }

        fun loadFolder(folderId: String, folderName: String, pushCrumb: Boolean) {
            loadJob?.cancel()
            if (pushCrumb) {
                crumbStack.addLast(FolderCrumb(folderId, folderName))
            }
            updateHeaderAndDock()
            loadingBox.visibility = View.VISIBLE
            recycler.visibility = View.GONE
            tvEmpty.visibility = View.GONE
            tvLoadingMsg.text = "「$folderName」を読み込み中..."

            loadJob = scope.launch {
                try {
                    val token = cachedAccessToken ?: GoogleDriveClient.requestDirectUploadSession(
                        cleanUrl,
                        cleanToken
                    ).accessToken.also { cachedAccessToken = it }

                    val children = GoogleDriveClient.listSubfoldersDirect(token, folderId)
                    loadingBox.visibility = View.GONE
                    folders.clear()
                    folders.addAll(children)
                    adapter.notifyDataSetChanged()

                    if (children.isEmpty()) {
                        recycler.visibility = View.GONE
                        tvEmpty.visibility = View.VISIBLE
                        tvEmpty.setTextColor(COLOR_SECONDARY)
                        tvEmpty.text = "このフォルダ内にサブフォルダはありません。\n下のボタンから現在のフォルダを選択できます。"
                    } else {
                        tvEmpty.visibility = View.GONE
                        recycler.visibility = View.VISIBLE
                    }
                } catch (e: Exception) {
                    loadingBox.visibility = View.GONE
                    recycler.visibility = View.GONE
                    tvEmpty.visibility = View.VISIBLE
                    tvEmpty.setTextColor(COLOR_DANGER)
                    tvEmpty.text = "フォルダ一覧の取得に失敗しました:\n${e.message ?: "不明なエラー"}"
                }
            }
        }
        openFolderRef = ::loadFolder

        btnUp.setOnClickListener {
            if (crumbStack.size <= 1) {
                return@setOnClickListener
            }
            crumbStack.removeLast()
            val prev = crumbStack.last()
            loadFolder(prev.id, prev.name, pushCrumb = false)
        }
        btnSelectCurrent.setOnClickListener {
            val current = crumbStack.last()
            if (current.id == ROOT_FOLDER_ID) {
                return@setOnClickListener
            }
            onSelected(current.id, current.name)
            dialog.dismiss()
        }

        dialog.setContentView(root)
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()
        loadFolder(ROOT_FOLDER_ID, ROOT_FOLDER_NAME, pushCrumb = false)
    }

    private class FolderListAdapter(
        private val items: List<Pair<String, String>>,
        private val dp: Float,
        private val onOpen: (String, String) -> Unit,
        private val onPick: (String, String) -> Unit
    ) : RecyclerView.Adapter<FolderListAdapter.Holder>() {

        class Holder(
            val row: LinearLayout,
            val tvName: TextView,
            val btnPick: TextView
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_SURFACE)
                }
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (8 * dp).toInt()
                }
            }
            val tvName = TextView(ctx).apply {
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * dp).toInt()
                }
            }
            val btnPick = TextView(ctx).apply {
                text = "選択"
                textSize = 12.5f
                setTextColor(COLOR_ACCENT)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(COLOR_ELEVATED)
                }
            }
            row.addView(tvName)
            row.addView(btnPick)
            return Holder(row, tvName, btnPick)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val (id, name) = items[position]
            holder.tvName.text = "📁  $name"
            holder.row.setOnClickListener { onOpen(id, name) }
            holder.btnPick.setOnClickListener { onPick(id, name) }
        }
    }
}
