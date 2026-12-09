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
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Apple Music のデザイン言語（OLEDブラック + #1C1C1E 角丸カード + #FA2D48 アクセント）で統一した
 * 統合「クラウド同期」画面。楽曲・ジャケット・タグ・Favorite List をまとめて確認し、Go サイン後に反映する。
 */
internal object MusicDriveDiffDialog {

    private const val COLOR_BG = 0xFF000000.toInt()
    private const val COLOR_SURFACE = 0xFF1C1C1E.toInt()
    private const val COLOR_ELEVATED = 0xFF2C2C2E.toInt()
    private const val COLOR_DOCK = 0xFF111113.toInt()
    private const val COLOR_SECONDARY = 0xFF98989D.toInt()
    private const val COLOR_SUCCESS = 0xFF30D158.toInt()
    private const val COLOR_WARN = 0xFFFF9F0A.toInt()
    private const val COLOR_DANGER = 0xFFFF453A.toInt()
    private const val COLOR_HAIRLINE = 0x1AFFFFFF

    private sealed class SyncRow {
        data class TagDb(
            val diff: MusicTagSyncDiff,
            var plan: TagSyncPlan = TagSyncPlan(action = diff.suggestedAction)
        ) : SyncRow()
        data class Audio(val item: UnifiedSyncItem) : SyncRow()
    }

    fun show(
        context: Context,
        preloadedScan: DiffScanResult? = null,
        preloadedTagDiff: MusicTagSyncDiff? = null,
        onSyncCompleted: (() -> Unit)? = null
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dp = context.resources.displayMetrics.density
        val accent = ContextCompat.getColor(context, R.color.music_accent)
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

        // Apple Music 風ナビゲーションバー
        val navBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
        }
        val btnBack = TextView(context).apply {
            text = "‹ ライブラリ"
            textSize = 16.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((4 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { dialog.dismiss() }
        }
        navBar.addView(btnBack)
        navBar.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        var currentLayout = SyncViewLayout.LIST
        val btnLayout = TextView(context).apply {
            text = currentLayout.label
            textSize = 13.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(0x1FFA2D48)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (8 * dp).toInt()
            }
        }
        val btnRescan = TextView(context).apply {
            text = "再確認"
            textSize = 14.5f
            setTextColor(accent)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(0x1FFA2D48)
            }
        }
        navBar.addView(btnLayout)
        navBar.addView(btnRescan)
        root.addView(navBar)

        // Hero タイトル + ステータスサマリー
        val headerBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (4 * dp).toInt(), (20 * dp).toInt(), (12 * dp).toInt())
        }
        headerBlock.addView(TextView(context).apply {
            text = "クラウド同期"
            textSize = 31f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            letterSpacing = -0.02f
        })
        val tvSubtitle = TextView(context).apply {
            text = "Google Drive と楽曲・タグ・Favorite List を照合中..."
            textSize = 13.5f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (4 * dp).toInt(), 0, 0)
        }
        headerBlock.addView(tvSubtitle)

        val statsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, (12 * dp).toInt(), 0, 0)
        }
        headerBlock.addView(statsRow)
        root.addView(headerBlock)

        // 一括プリセットピルバー
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), (12 * dp).toInt())
            clipToPadding = false
        }
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetScroll.addView(presetRow)
        root.addView(presetScroll)

        // 中央コンテンツホスト
        val centerBox = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        // スキャン中のみ中央に表示するシンプルローディング
        val loadingBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        val scanProgress = ProgressBar(context).apply {
            indeterminateTintList = android.content.res.ColorStateList.valueOf(accent)
        }
        val tvLoadingHint = TextView(context).apply {
            text = "Drive と照合しています..."
            textSize = 13.5f
            setTextColor(COLOR_SECONDARY)
            setPadding(0, (12 * dp).toInt(), 0, 0)
        }
        loadingBox.addView(scanProgress)
        loadingBox.addView(tvLoadingHint)
        centerBox.addView(loadingBox)

        // 最新状態 / エラー表示（Apple Music 風ヒーローカード）
        val emptyBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding((32 * dp).toInt(), (24 * dp).toInt(), (32 * dp).toInt(), (24 * dp).toInt())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        val emptyIconCircle = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams((68 * dp).toInt(), (68 * dp).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x2230D158)
            }
        }
        val ivEmptyIcon = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams((34 * dp).toInt(), (34 * dp).toInt(), Gravity.CENTER)
            setImageResource(R.drawable.ic_md3_check)
            setColorFilter(COLOR_SUCCESS)
        }
        emptyIconCircle.addView(ivEmptyIcon)
        val tvEmptyTitle = TextView(context).apply {
            text = "すべて最新状態です"
            textSize = 20f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            setPadding(0, (16 * dp).toInt(), 0, (6 * dp).toInt())
        }
        val tvEmptyDesc = TextView(context).apply {
            textSize = 13.5f
            setTextColor(COLOR_SECONDARY)
            gravity = Gravity.CENTER
            setLineSpacing(4f * dp, 1f)
        }
        val btnRetry = TextView(context).apply {
            text = "再試行"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            minHeight = (48 * dp).toInt()
            minWidth = (148 * dp).toInt()
            visibility = View.GONE
            setPadding((24 * dp).toInt(), (12 * dp).toInt(), (24 * dp).toInt(), (12 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 24f * dp
                setColor(accent)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (18 * dp).toInt()
            }
        }
        emptyBox.addView(emptyIconCircle)
        emptyBox.addView(tvEmptyTitle)
        emptyBox.addView(tvEmptyDesc)
        emptyBox.addView(btnRetry)
        centerBox.addView(emptyBox)

        val gridLm = GridLayoutManager(context, currentLayout.spanCount)
        val recycler = RecyclerView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            layoutManager = gridLm
            visibility = View.GONE
            setPadding((12 * dp).toInt(), (4 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt())
            clipToPadding = false
        }
        centerBox.addView(recycler)
        root.addView(centerBox)

        // ボトムドック
        val bottomDock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_DOCK)
            visibility = View.GONE
        }
        bottomDock.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * dp).toInt())
            setBackgroundColor(COLOR_HAIRLINE)
        })
        val dockInner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
        }
        val btnExecute = TextView(context).apply {
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            setPadding((16 * dp).toInt(), (15 * dp).toInt(), (16 * dp).toInt(), (15 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 14f * dp
                setColor(accent)
            }
        }
        val bottomSpeedBar = SyncProgressDashboardView(context, accent).apply {
            visibility = View.GONE
        }
        dockInner.addView(btnExecute)
        dockInner.addView(bottomSpeedBar)
        bottomDock.addView(dockInner)
        root.addView(bottomDock)

        var currentScan: DiffScanResult? = null
        var audioItems: List<UnifiedSyncItem> = emptyList()
        var rows: MutableList<SyncRow> = mutableListOf()
        val remoteThumbPaths = ConcurrentHashMap<String, String>()

        fun refreshExecuteButton() {
            val queued = MusicDriveDiffSync.queuedKeys()
            val running = MusicDriveDiffSync.isSyncRunning()
            val addableAudio = audioItems.count { it.action != SyncAction.SKIP && it.syncKey() !in queued }
            val activeTag = if (running) 0 else rows.count { it is SyncRow.TagDb && it.plan.isExecutable(it.diff) }
            val totalActive = addableAudio + activeTag
            if (running) {
                btnExecute.visibility = if (totalActive > 0) View.VISIBLE else View.GONE
                btnExecute.isEnabled = totalActive > 0
                btnExecute.alpha = 1f
                btnExecute.text = "＋ キューへ追加 ($totalActive 件)"
            } else {
                btnExecute.visibility = View.VISIBLE
                btnExecute.isEnabled = totalActive > 0
                btnExecute.alpha = if (totalActive > 0) 1f else 0.4f
                btnExecute.text = if (totalActive > 0) "同期を開始 ($totalActive 件)" else "同期する項目を選択"
            }
        }

        val inspectingKeys = ConcurrentHashMap.newKeySet<String>()
        lateinit var adapter: UnifiedSyncAdapter
        adapter = UnifiedSyncAdapter(
            accentColor = accent,
            remoteThumbPaths = remoteThumbPaths,
            inspectingKeys = inspectingKeys,
            onRowChanged = { refreshExecuteButton() },
            onOpenTagDetail = { tagRow, adapterPos ->
                MusicTagDiffDetailDialog.show(
                    context = context,
                    diff = tagRow.diff,
                    initialPlan = tagRow.plan
                ) { updatedPlan ->
                    tagRow.plan = updatedPlan
                    if (adapterPos in rows.indices) {
                        adapter.notifyItemChanged(adapterPos)
                    } else {
                        adapter.notifyDataSetChanged()
                    }
                    refreshExecuteButton()
                }
            },
            onInspectDetail = { item, adapterPos ->
                val cand = item.diffCandidate ?: return@UnifiedSyncAdapter
                val key = item.syncKey()
                if (!inspectingKeys.add(key)) {
                    return@UnifiedSyncAdapter
                }
                adapter.notifyItemChanged(adapterPos)
                scope.launch {
                    val detailed = MusicDriveDiffSync.inspectCandidateDetail(context, cand)
                    inspectingKeys.remove(key)
                    if (detailed != null) {
                        item.diffCandidate = detailed
                    } else {
                        Toast.makeText(context, "詳細情報の取得に失敗しました", Toast.LENGTH_SHORT).show()
                    }
                    val curPos = rows.indexOfFirst { it is SyncRow.Audio && it.item.syncKey() == key }
                    if (curPos >= 0) {
                        adapter.notifyItemChanged(curPos)
                    }
                }
            }
        )
        gridLm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (adapter.isFullWidthRow(position)) gridLm.spanCount else 1
            }
        }
        recycler.adapter = adapter
        btnLayout.setOnClickListener {
            currentLayout = currentLayout.next()
            btnLayout.text = currentLayout.label
            gridLm.spanCount = currentLayout.spanCount
            adapter.layoutMode = currentLayout
            adapter.notifyDataSetChanged()
        }

        fun makeStatChip(label: String, color: Int): TextView = TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(color)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((10 * dp).toInt(), (5 * dp).toInt(), (10 * dp).toInt(), (5 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12f * dp
                setColor((color and 0x00FFFFFF) or 0x22000000)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (8 * dp).toInt()
            }
        }

        fun makePresetPill(label: String, preset: SyncPreset): TextView = TextView(context).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            setPadding((14 * dp).toInt(), (8 * dp).toInt(), (14 * dp).toInt(), (8 * dp).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 18f * dp
                setColor(COLOR_SURFACE)
                setStroke((1 * dp).toInt(), COLOR_HAIRLINE)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = (8 * dp).toInt()
            }
            setOnClickListener {
                MusicDriveDiffSync.applyPreset(audioItems, preset)
                val tagAction = when (preset) {
                    SyncPreset.PREFER_CLOUD -> TagSyncAction.CLOUD_TO_PHONE
                    SyncPreset.PREFER_DEVICE, SyncPreset.MIRROR_DEVICE -> TagSyncAction.PHONE_TO_CLOUD
                    SyncPreset.CLEAR_ALL -> TagSyncAction.SKIP
                }
                for (r in rows) {
                    if (r is SyncRow.TagDb) {
                        r.plan = r.plan.copy(action = tagAction)
                    }
                }
                adapter.notifyDataSetChanged()
                refreshExecuteButton()
            }
        }

        presetRow.addView(makePresetPill("クラウドを優先", SyncPreset.PREFER_CLOUD))
        presetRow.addView(makePresetPill("この端末を優先", SyncPreset.PREFER_DEVICE))
        presetRow.addView(makePresetPill("この端末と完全一致", SyncPreset.MIRROR_DEVICE))
        presetRow.addView(makePresetPill("すべてスキップ", SyncPreset.CLEAR_ALL))

        fun renderResult(scan: DiffScanResult, tagDiff: MusicTagSyncDiff?) {
            currentScan = scan
            loadingBox.visibility = View.GONE
            btnRescan.isEnabled = true

            if (!scan.errorMessage.isNullOrBlank()) {
                audioItems = emptyList()
                rows = mutableListOf()
                adapter.submit(rows)
                statsRow.visibility = View.GONE
                presetScroll.visibility = View.GONE
                recycler.visibility = View.GONE
                bottomDock.visibility = View.GONE
                emptyBox.visibility = View.VISIBLE
                btnRetry.visibility = View.VISIBLE
                emptyIconCircle.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x22FF453A)
                }
                ivEmptyIcon.setImageResource(R.drawable.ic_music_cloud)
                ivEmptyIcon.setColorFilter(COLOR_DANGER)
                tvEmptyTitle.text = "同期チェックに失敗しました"
                tvEmptyDesc.text = scan.errorMessage
                tvSubtitle.text = "通信状態や Google Drive 認証を確認して再試行してください"
                return
            }

            audioItems = MusicDriveDiffSync.buildUnifiedItems(scan)
            val builtRows = ArrayList<SyncRow>(audioItems.size + 1)
            if (tagDiff != null && tagDiff.hasChanges) {
                builtRows.add(SyncRow.TagDb(tagDiff, TagSyncPlan(action = tagDiff.suggestedAction)))
            }
            for (item in audioItems) {
                builtRows.add(SyncRow.Audio(item))
            }
            rows = builtRows

            if (rows.isEmpty()) {
                clearBadgeIfUpToDate(context, totalChanges = 0)
                onSyncCompleted?.invoke()
                statsRow.visibility = View.GONE
                presetScroll.visibility = View.GONE
                recycler.visibility = View.GONE
                bottomDock.visibility = View.GONE
                emptyBox.visibility = View.VISIBLE
                btnRetry.visibility = View.GONE
                emptyIconCircle.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0x2230D158)
                }
                ivEmptyIcon.setImageResource(R.drawable.ic_md3_check)
                ivEmptyIcon.setColorFilter(COLOR_SUCCESS)
                tvEmptyTitle.text = "すべて最新状態です"
                tvEmptyDesc.text = "${scan.checkedTrackCount} 曲・タグ・Favorite List すべて Google Drive と一致しています。"
                tvSubtitle.text = "照合完了 (${scan.checkedTrackCount} 曲)"
                return
            }

            emptyBox.visibility = View.GONE
            btnRetry.visibility = View.GONE
            statsRow.removeAllViews()
            if (tagDiff != null && tagDiff.hasChanges) {
                statsRow.addView(makeStatChip("タグ / Favorite", accent))
            }
            if (scan.driveOnlyFiles.isNotEmpty()) {
                statsRow.addView(makeStatChip("新曲 ${scan.driveOnlyFiles.size}", COLOR_SUCCESS))
            }
            if (scan.candidates.isNotEmpty()) {
                statsRow.addView(makeStatChip("変更 ${scan.candidates.size}", COLOR_WARN))
            }
            if (scan.phoneOnlyTracks.isNotEmpty()) {
                statsRow.addView(makeStatChip("未送信 ${scan.phoneOnlyTracks.size}", accent))
            }
            statsRow.visibility = View.VISIBLE
            tvSubtitle.text = "各カードをタップして同期方法を個別に切り替えられます"

            presetScroll.visibility = View.VISIBLE
            recycler.visibility = View.VISIBLE
            bottomDock.visibility = View.VISIBLE
            for (r in rows) {
                if (r is SyncRow.Audio && r.item.kind == SyncItemKind.DRIVE_ONLY) {
                    val fid = r.item.remoteMeta?.id ?: continue
                    val cached = RemoteAudioArtFetcher.cachedThumbPath(context, fid)
                    if (!cached.isNullOrBlank()) {
                        remoteThumbPaths[fid] = cached
                    }
                }
            }
            adapter.submit(rows)
            refreshExecuteButton()

            // 未キャッシュの「クラウドの新曲」ジャケットを並列 Range 取得して逐次反映する
            val driveOnlyNeedArt = rows.mapIndexedNotNull { idx, r ->
                if (r is SyncRow.Audio && r.item.kind == SyncItemKind.DRIVE_ONLY) {
                    val fid = r.item.remoteMeta?.id
                    if (!fid.isNullOrBlank() && !remoteThumbPaths.containsKey(fid)) idx to fid else null
                } else {
                    null
                }
            }
            if (driveOnlyNeedArt.isNotEmpty()) {
                scope.launch(Dispatchers.IO) {
                    val (gasUrl, gasToken) = MusicLibraryStore.loadDriveSyncConfig(context)
                    val accessToken = if (gasUrl.isNotBlank() && gasToken.isNotBlank()) {
                        runCatching {
                            DriveSessionCache.acquire(context, gasUrl, gasToken).accessToken
                        }.getOrNull()
                    } else {
                        null
                    }
                    val sem = Semaphore(4)
                    coroutineScope {
                        driveOnlyNeedArt.map { (rowIdx, fid) ->
                            async(Dispatchers.IO) {
                                sem.withPermit {
                                    val thumb = runCatching {
                                        RemoteAudioArtFetcher.fetchThumbnail(context, fid, accessToken)
                                    }.getOrNull()
                                    if (!thumb.isNullOrBlank()) {
                                        remoteThumbPaths[fid] = thumb
                                        withContext(Dispatchers.Main) {
                                            if (rowIdx in rows.indices) {
                                                adapter.notifyItemChanged(rowIdx)
                                            }
                                        }
                                    }
                                }
                            }
                        }.awaitAll()
                    }
                }
            }
        }

        fun runFullScan() {
            btnRescan.isEnabled = false
            loadingBox.visibility = View.VISIBLE
            emptyBox.visibility = View.GONE
            recycler.visibility = View.GONE
            presetScroll.visibility = View.GONE
            bottomDock.visibility = View.GONE
            statsRow.visibility = View.GONE
            tvSubtitle.text = "Google Drive と楽曲・タグ・Favorite List を照合中..."

            scope.launch {
                val (scan, tagPair) = coroutineScope {
                    val d1 = async(Dispatchers.IO) {
                        MusicDriveDiffSync.scanDiffs(context) { msg ->
                            scope.launch { tvLoadingHint.text = msg }
                        }
                    }
                    val d2 = async(Dispatchers.IO) {
                        MusicTagCloudSync.fetchTagDiff(context)
                    }
                    d1.await() to d2.await()
                }
                renderResult(scan, tagPair.first)
            }
        }

        btnRescan.setOnClickListener { runFullScan() }
        btnRetry.setOnClickListener { runFullScan() }

        btnExecute.setOnClickListener {
            val queued = MusicDriveDiffSync.queuedKeys()
            val wasRunning = MusicDriveDiffSync.isSyncRunning()
            val activeAudio = audioItems.filter { it.action != SyncAction.SKIP && it.syncKey() !in queued }
            val activeTagRow = if (wasRunning) {
                null
            } else {
                rows.filterIsInstance<SyncRow.TagDb>().firstOrNull { it.plan.isExecutable(it.diff) }
            }
            if (activeAudio.isEmpty() && activeTagRow == null) {
                return@setOnClickListener
            }

            if (wasRunning) {
                val added = MusicDriveDiffSync.startBackgroundSync(
                    context = context,
                    items = activeAudio,
                    targetFolderId = currentScan?.targetDriveFolderId,
                    activeTagDiff = null
                )
                if (added) {
                    Toast.makeText(context, "${activeAudio.size}曲を同期キューへ追加しました", Toast.LENGTH_SHORT).show()
                    refreshExecuteButton()
                }
                return@setOnClickListener
            }

            val dlNew = activeAudio.count { it.kind == SyncItemKind.DRIVE_ONLY && it.action == SyncAction.DRIVE_TO_PHONE }
            val pullMod = activeAudio.count { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.DRIVE_TO_PHONE }
            val pushMod = activeAudio.count { it.kind == SyncItemKind.MODIFIED && it.action == SyncAction.PHONE_TO_DRIVE }
            val uploadNew = activeAudio.count { it.kind == SyncItemKind.PHONE_ONLY && it.action == SyncAction.PHONE_TO_DRIVE }
            val trashCnt = activeAudio.count { it.action == SyncAction.TRASH_DRIVE }

            val lines = buildList {
                if (activeTagRow != null) {
                    val p = activeTagRow.plan
                    val d = activeTagRow.diff
                    val selCnt = p.selectedItemCount(d)
                    val tagDesc = when {
                        p.hasPushItems(d) && p.hasPullItems(d) ->
                            "• タグ / Favorite List を双方向同期 ($selCnt 件)"
                        p.hasPushItems(d) ->
                            "• この端末のタグ / Favorite List をクラウドへ反映 ($selCnt 件)"
                        else ->
                            "• クラウドのタグ / Favorite List を端末へ反映 ($selCnt 件)"
                    }
                    add(tagDesc)
                }
                if (dlNew > 0) add("• Drive の新曲をダウンロード: $dlNew 曲")
                if (pullMod > 0) add("• クラウド版を端末へ反映: $pullMod 曲")
                if (pushMod > 0) add("• 端末版を Drive へ反映: $pushMod 曲")
                if (uploadNew > 0) add("• 端末のみの曲を Drive へ送信: $uploadNew 曲")
                if (trashCnt > 0) add("• Drive からゴミ箱へ移動: $trashCnt 曲")
            }

            MaterialAlertDialogBuilder(context)
                .setTitle("クラウド同期を実行")
                .setMessage(lines.joinToString("\n"))
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("実行する") { _, _ ->
                    MusicDriveDiffSync.startBackgroundSync(
                        context = context,
                        items = audioItems,
                        targetFolderId = currentScan?.targetDriveFolderId,
                        activeTagDiff = activeTagRow?.diff,
                        activeTagPlan = activeTagRow?.plan
                    )
                }
                .show()
        }

        fun renderActiveSyncUi(st: MusicSyncSessionState) {
            val tel = st.telemetry
            val queued = MusicDriveDiffSync.queuedKeys()
            loadingBox.visibility = View.GONE
            presetScroll.visibility = View.GONE
            statsRow.visibility = View.GONE
            btnRescan.isEnabled = false
            bottomDock.visibility = View.VISIBLE
            bottomSpeedBar.showPopUpIfHidden()
            bottomSpeedBar.render(tel)

            if (audioItems.isEmpty() && st.activeItems.isNotEmpty()) {
                audioItems = st.activeItems
            }
            val remainingRows = ArrayList<SyncRow>()
            for (item in audioItems) {
                if (item.syncKey() !in tel.completedKeys) {
                    remainingRows.add(SyncRow.Audio(item))
                }
            }
            adapter.queuedKeys = queued
            adapter.itemProgress = tel.itemProgress
            adapter.failedKeys = tel.failedKeys
            adapter.submit(remainingRows)

            if (remainingRows.isEmpty()) {
                recycler.visibility = View.GONE
                emptyBox.visibility = View.VISIBLE
                tvEmptyTitle.text = "同期を仕上げています..."
                tvEmptyDesc.text = tel.phaseTitle
            } else {
                emptyBox.visibility = View.GONE
                recycler.visibility = View.VISIBLE
            }
            tvSubtitle.text = "同期を実行中（残り ${remainingRows.size} 件・未投入アイテムはタップで追加可能）"
            refreshExecuteButton()
        }

        // バックグラウンド同期セッションの進捗を監視（完了しても画面を閉じず次の Go サイン準備）
        var sawRunningInDialog = false
        scope.launch {
            MusicDriveDiffSync.sessionState.collect { st ->
                if (st.running) {
                    sawRunningInDialog = true
                    renderActiveSyncUi(st)
                } else if (sawRunningInDialog) {
                    sawRunningInDialog = false
                    btnRescan.isEnabled = true
                    bottomSpeedBar.hideBar()
                    adapter.queuedKeys = emptySet()
                    adapter.itemProgress = emptyMap()
                    adapter.failedKeys = st.telemetry.failedKeys

                    val completedKeys = st.telemetry.completedKeys
                    audioItems = audioItems.filter { it.syncKey() !in completedKeys }
                    val nextRows = ArrayList<SyncRow>()
                    for (item in audioItems) {
                        nextRows.add(SyncRow.Audio(item))
                    }
                    rows = nextRows
                    adapter.submit(rows)

                    val summary = MusicDriveDiffSync.consumeCompletedSummary()
                    if (!summary.isNullOrBlank()) {
                        Toast.makeText(context, summary, Toast.LENGTH_LONG).show()
                    }
                    if (rows.isEmpty()) {
                        clearBadgeIfUpToDate(context, totalChanges = 0)
                    }
                    onSyncCompleted?.invoke()

                    if (rows.isEmpty()) {
                        recycler.visibility = View.GONE
                        presetScroll.visibility = View.GONE
                        bottomDock.visibility = View.GONE
                        emptyBox.visibility = View.VISIBLE
                        tvEmptyTitle.text = "同期が完了しました"
                        tvEmptyDesc.text = "残りの差分はありません"
                        tvSubtitle.text = "すべて最新状態です"
                    } else {
                        emptyBox.visibility = View.GONE
                        presetScroll.visibility = View.VISIBLE
                        recycler.visibility = View.VISIBLE
                        bottomDock.visibility = View.VISIBLE
                        tvSubtitle.text = "同期完了 · 残り ${rows.size}件（次の Go サインを出せます）"
                        refreshExecuteButton()
                    }
                }
            }
        }

        dialog.setOnDismissListener {
            scope.cancel()
            if (!MusicDriveDiffSync.isSyncRunning()) {
                MusicDriveDiffSync.clearStage(context)
            }
        }
        dialog.setContentView(root)
        dialog.show()

        if (MusicDriveDiffSync.isSyncRunning()) {
            // 進行中の同期セッションがある場合は新規スキャンを始めずそのまま進捗へ再接続する
            renderActiveSyncUi(MusicDriveDiffSync.sessionState.value)
        } else if (preloadedScan != null) {
            renderResult(preloadedScan, preloadedTagDiff)
        } else {
            runFullScan()
        }
    }

    /** 同期スキャンの実差分が 0 件なら、クラウド同期ボタンの数字バッジを即座に消去する */
    internal fun clearBadgeIfUpToDate(context: Context, totalChanges: Int) {
        if (totalChanges == 0) {
            CloudDirtyTracker.clearAll(context, SyncDomain.MUSIC)
        }
    }

    private class UnifiedSyncAdapter(
        private val accentColor: Int,
        private val remoteThumbPaths: Map<String, String>,
        private val inspectingKeys: Set<String>,
        private val onRowChanged: () -> Unit,
        private val onOpenTagDetail: (SyncRow.TagDb, Int) -> Unit,
        private val onInspectDetail: (UnifiedSyncItem, Int) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        companion object {
            private const val TYPE_TAG_DB = 0
            private const val TYPE_AUDIO = 1
            private const val TYPE_AUDIO_GRID = 2
            private const val COLOR_GRID_SCRIM = 0xB3000000.toInt()
        }

        var layoutMode: SyncViewLayout = SyncViewLayout.LIST
        var queuedKeys: Set<String> = emptySet()
        var itemProgress: Map<String, Int> = emptyMap()
        var failedKeys: Set<String> = emptySet()
        private var items: List<SyncRow> = emptyList()

        fun isFullWidthRow(position: Int): Boolean = items.getOrNull(position) is SyncRow.TagDb

        fun submit(list: List<SyncRow>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is SyncRow.TagDb -> TYPE_TAG_DB
            is SyncRow.Audio -> if (layoutMode == SyncViewLayout.LIST) TYPE_AUDIO else TYPE_AUDIO_GRID
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            val dp = ctx.resources.displayMetrics.density
            return when (viewType) {
                TYPE_TAG_DB -> createTagCardHolder(ctx, dp)
                TYPE_AUDIO_GRID -> createAudioGridHolder(ctx, parent, dp)
                else -> createAudioCardHolder(ctx, dp)
            }
        }

        private fun computeGridCellSize(parent: ViewGroup, dp: Float): Int {
            val width = parent.measuredWidth.takeIf { it > 0 }
                ?: parent.resources.displayMetrics.widthPixels
            val pad = (24 * dp).toInt()
            return ((width - pad) / layoutMode.spanCount.coerceAtLeast(1)).coerceAtLeast((108 * dp).toInt())
        }

        private fun createAudioGridHolder(ctx: Context, parent: ViewGroup, dp: Float): AudioGridHolder {
            val cellSize = computeGridCellSize(parent, dp)
            val card = FrameLayout(ctx).apply {
                background = GradientDrawable().apply {
                    cornerRadius = 14f * dp
                    setColor(COLOR_SURFACE)
                }
                clipToOutline = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    cellSize
                ).apply {
                    val m = (4 * dp).toInt()
                    setMargins(m, m, m, m)
                }
            }
            val tvPlaceholder = TextView(ctx).apply {
                text = "♪"
                textSize = 30f
                setTextColor(COLOR_SECONDARY)
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val ivThumb = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val tvPill = TextView(ctx).apply {
                textSize = 10.5f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
                setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply {
                    val m = (6 * dp).toInt()
                    setMargins(m, m, m, m)
                }
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 11.5f
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setBackgroundColor(COLOR_GRID_SCRIM)
                setPadding((8 * dp).toInt(), (5 * dp).toInt(), (8 * dp).toInt(), (5 * dp).toInt())
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            }
            val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                progressTintList = android.content.res.ColorStateList.valueOf(accentColor)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x44FFFFFF)
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    (5 * dp).toInt(),
                    Gravity.BOTTOM
                )
            }
            card.addView(tvPlaceholder)
            card.addView(ivThumb)
            card.addView(tvPill)
            card.addView(tvTitle)
            card.addView(progressBar)
            return AudioGridHolder(card, ivThumb, tvPlaceholder, tvTitle, tvPill, progressBar)
        }

        private fun createTagCardHolder(ctx: Context, dp: Float): TagHolder {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (12 * dp).toInt()
                }
                setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 16f * dp
                    setColor(COLOR_SURFACE)
                    setStroke((1 * dp).toInt(), 0x33FA2D48)
                }
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iconCircle = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(0x28FA2D48)
                }
            }
            iconCircle.addView(TextView(ctx).apply {
                text = "★"
                textSize = 20f
                setTextColor(accentColor)
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            })
            topRow.addView(iconCircle)

            val metaCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (12 * dp).toInt()
                    marginEnd = (10 * dp).toInt()
                }
            }
            val tvTitle = TextView(ctx).apply {
                text = "タグ・メタデータ & Favorite List"
                textSize = 15.5f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            }
            val tvSub = TextView(ctx).apply {
                text = "タップで詳細比較・個別選択（ピルで方向切替）"
                textSize = 12f
                setTextColor(COLOR_SECONDARY)
                setPadding(0, (2 * dp).toInt(), 0, 0)
            }
            metaCol.addView(tvTitle)
            metaCol.addView(tvSub)
            topRow.addView(metaCol)

            val tvPill = TextView(ctx).apply {
                textSize = 12f
                minHeight = (36 * dp).toInt()
                gravity = Gravity.CENTER
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
            }
            topRow.addView(tvPill)
            card.addView(topRow)

            val tvSummary = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(0xFFD1D1D6.toInt())
                setLineSpacing(4f * dp, 1f)
                setPadding(0, (10 * dp).toInt(), 0, 0)
            }
            card.addView(tvSummary)

            val btnDetail = TextView(ctx).apply {
                text = "詳細を比較・個別選択 ›"
                textSize = 12.5f
                setTextColor(accentColor)
                minHeight = (40 * dp).toInt()
                gravity = Gravity.CENTER_VERTICAL
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(0x1FFA2D48)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (10 * dp).toInt()
                }
            }
            card.addView(btnDetail)

            return TagHolder(card, tvSub, tvPill, tvSummary, btnDetail)
        }

        private fun createAudioCardHolder(ctx: Context, dp: Float): AudioHolder {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (10 * dp).toInt()
                }
                setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 16f * dp
                    setColor(COLOR_SURFACE)
                    setStroke((1 * dp).toInt(), COLOR_HAIRLINE)
                }
            }

            val topRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val artBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams((50 * dp).toInt(), (50 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 10f * dp
                    setColor(COLOR_ELEVATED)
                }
                clipToOutline = true
            }
            val ivThumb = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val tvThumbPlaceholder = TextView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                gravity = Gravity.CENTER
                text = "♪"
                textSize = 20f
                setTextColor(COLOR_SECONDARY)
            }
            artBox.addView(tvThumbPlaceholder)
            artBox.addView(ivThumb)
            topRow.addView(artBox)

            val metaCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (12 * dp).toInt()
                    marginEnd = (10 * dp).toInt()
                }
            }
            val tvBadge = TextView(ctx).apply {
                textSize = 11f
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
            }
            val tvTitle = TextView(ctx).apply {
                textSize = 15f
                setTextColor(Color.WHITE)
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, (1 * dp).toInt(), 0, 0)
            }
            val tvSubtitle = TextView(ctx).apply {
                textSize = 12.5f
                setTextColor(COLOR_SECONDARY)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            metaCol.addView(tvBadge)
            metaCol.addView(tvTitle)
            metaCol.addView(tvSubtitle)
            topRow.addView(metaCol)

            val tvActionPill = TextView(ctx).apply {
                textSize = 12f
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                setPadding((11 * dp).toInt(), (6 * dp).toInt(), (11 * dp).toInt(), (6 * dp).toInt())
            }
            topRow.addView(tvActionPill)
            card.addView(topRow)

            // ジャケット比較行（カバー変更がある曲のみ表示）
            val compareRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
                setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
            }
            val beforeArt = createArtColumn(ctx, dp)
            val arrow = TextView(ctx).apply {
                text = "→"
                textSize = 18f
                setTextColor(accentColor)
                setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
                setPadding((14 * dp).toInt(), 0, (14 * dp).toInt(), (14 * dp).toInt())
            }
            val afterArt = createArtColumn(ctx, dp)
            compareRow.addView(beforeArt.container)
            compareRow.addView(arrow)
            compareRow.addView(afterArt.container)
            card.addView(compareRow)

            val tvReasons = TextView(ctx).apply {
                textSize = 12f
                setTextColor(0xFFC7C7CC.toInt())
                setLineSpacing(3f * dp, 1f)
                setPadding(0, (8 * dp).toInt(), 0, 0)
            }
            card.addView(tvReasons)

            val btnInspectDetail = TextView(ctx).apply {
                text = "詳細を確認"
                textSize = 12f
                setTextColor(accentColor)
                setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
                minHeight = (36 * dp).toInt()
                gravity = Gravity.CENTER_VERTICAL
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (12 * dp).toInt(), (6 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 12f * dp
                    setColor(0x1FFA2D48)
                }
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (8 * dp).toInt()
                }
            }
            card.addView(btnInspectDetail)

            val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 0
                progressTintList = android.content.res.ColorStateList.valueOf(accentColor)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x33FFFFFF)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (4 * dp).toInt()
                ).apply {
                    topMargin = (8 * dp).toInt()
                }
            }
            card.addView(progressBar)
            return AudioHolder(
                card,
                ivThumb,
                tvThumbPlaceholder,
                tvBadge,
                tvTitle,
                tvSubtitle,
                tvActionPill,
                compareRow,
                beforeArt,
                afterArt,
                tvReasons,
                btnInspectDetail,
                progressBar
            )
        }

        private fun createArtColumn(ctx: Context, dp: Float): ArtColumn {
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
            }
            val box = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams((70 * dp).toInt(), (70 * dp).toInt())
                background = GradientDrawable().apply {
                    cornerRadius = 10f * dp
                    setColor(COLOR_ELEVATED)
                }
                clipToOutline = true
            }
            val iv = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val ph = TextView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                gravity = Gravity.CENTER
                text = "♪"
                textSize = 22f
                setTextColor(COLOR_SECONDARY)
            }
            box.addView(ph)
            box.addView(iv)
            val cap = TextView(ctx).apply {
                textSize = 11f
                setTextColor(COLOR_SECONDARY)
                setPadding(0, (4 * dp).toInt(), 0, 0)
            }
            col.addView(box)
            col.addView(cap)
            return ArtColumn(col, iv, ph, cap)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val dp = holder.itemView.resources.displayMetrics.density
            when (val row = items[position]) {
                is SyncRow.TagDb -> {
                    val h = holder as TagHolder
                    val plan = row.plan
                    val diff = row.diff
                    h.tvSummary.text = diff.buildCompactSummary(plan)
                    val suggestLabel = if (diff.suggestedAction == TagSyncAction.PHONE_TO_CLOUD) {
                        "推奨: 端末 → クラウド"
                    } else {
                        "推奨: クラウド → 端末"
                    }
                    h.tvSub.text = "$suggestLabel · タップで詳細比較（ピルで方向切替）"

                    val executable = plan.isExecutable(diff)
                    val (pillText, pillBg, pillFg) = when {
                        !executable -> Triple("スキップ", COLOR_ELEVATED, COLOR_SECONDARY)
                        plan.hasPushItems(diff) && plan.hasPullItems(diff) ->
                            Triple("双方向 ↻", 0x26FF9F0A, COLOR_WARN)
                        plan.action == TagSyncAction.PHONE_TO_CLOUD || plan.hasPushItems(diff) ->
                            Triple("端末 → クラウド ↻", 0x28FA2D48, accentColor)
                        else ->
                            Triple("クラウド → 端末 ↻", 0x2630D158, COLOR_SUCCESS)
                    }
                    h.tvPill.text = pillText
                    h.tvPill.setTextColor(pillFg)
                    h.tvPill.background = GradientDrawable().apply {
                        cornerRadius = 14f * dp
                        setColor(pillBg)
                    }
                    h.itemView.alpha = if (executable) 1f else 0.58f

                    h.tvPill.setOnClickListener {
                        row.plan = row.plan.copy(action = row.plan.action.next())
                        val pos = h.bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            notifyItemChanged(pos)
                        }
                        onRowChanged()
                    }
                    val openDetail = View.OnClickListener {
                        val pos = h.bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            onOpenTagDetail(row, pos)
                        }
                    }
                    h.btnDetail.setOnClickListener(openDetail)
                    h.itemView.setOnClickListener(openDetail)
                }
                is SyncRow.Audio -> {
                    if (holder is AudioGridHolder) {
                        bindAudioGridHolder(holder, row.item, dp)
                        return
                    }
                    val h = holder as AudioHolder
                    val item = row.item
                    when (item.kind) {
                        SyncItemKind.DRIVE_ONLY -> {
                            val remote = item.remoteMeta!!
                            h.tvBadge.text = "● クラウドの新曲"
                            h.tvBadge.setTextColor(COLOR_SUCCESS)
                            h.tvTitle.text = remote.name.substringBeforeLast('.')
                            h.tvSubtitle.text = formatMb(remote.sizeBytes)
                            val cachedThumb = remoteThumbPaths[remote.id]
                            MusicArtworkBinder.bind(
                                h.ivThumb,
                                h.tvThumbPlaceholder,
                                cachedThumb,
                                null
                            )
                            h.compareRow.visibility = View.GONE
                            h.tvReasons.visibility = View.GONE
                        }
                        SyncItemKind.MODIFIED -> {
                            val cand = item.diffCandidate!!
                            val isJacketOnly = cand.coverChanged && !cand.contentChanged
                            h.tvBadge.text = when {
                                isJacketOnly && cand.remoteJacketFile != null && cand.localArtWidth <= 0 -> "● ジャケット追加"
                                isJacketOnly && cand.remoteJacketFile == null -> "● ジャケット送信"
                                isJacketOnly -> "● ジャケット同期"
                                cand.contentChanged -> "● 変更あり"
                                else -> "● タイトル変更"
                            }
                            h.tvBadge.setTextColor(
                                if (isJacketOnly && cand.remoteJacketFile != null) COLOR_SUCCESS else COLOR_WARN
                            )
                            h.tvTitle.text = cand.track.title
                            h.tvSubtitle.text = cand.track.artist
                            MusicArtworkBinder.bind(
                                h.ivThumb,
                                h.tvThumbPlaceholder,
                                cand.track.thumbPath,
                                cand.track.artPath
                            )
                            val showCompare = isJacketOnly
                            h.compareRow.visibility = if (showCompare) View.VISIBLE else View.GONE
                            if (showCompare) {
                                MusicArtworkBinder.bind(
                                    h.beforeArt.ivArt,
                                    h.beforeArt.ivPlaceholder,
                                    cand.track.thumbPath,
                                    cand.track.artPath
                                )
                                h.beforeArt.tvCaption.text =
                                    if (cand.localArtWidth > 0) "端末 ${cand.localArtWidth}×${cand.localArtHeight}" else "端末 なし"
                                MusicArtworkBinder.bind(
                                    h.afterArt.ivArt,
                                    h.afterArt.ivPlaceholder,
                                    cand.stagedThumbFile?.absolutePath,
                                    cand.stagedArtFile?.absolutePath
                                )
                                h.afterArt.tvCaption.text = when {
                                    cand.remoteArtWidth > 0 -> "クラウド ${cand.remoteArtWidth}×${cand.remoteArtHeight}"
                                    cand.remoteJacketFile != null -> "クラウド 画像あり"
                                    else -> "クラウド なし"
                                }
                                h.afterArt.tvCaption.setTextColor(COLOR_SUCCESS)
                            }
                            h.tvReasons.visibility = View.VISIBLE
                            h.tvReasons.text = cand.changeReasons.joinToString("\n") { "• $it" }
                        }
                        SyncItemKind.PHONE_ONLY -> {
                            val track = item.phoneTrack!!
                            h.tvBadge.text = "● 未アップロード"
                            h.tvBadge.setTextColor(accentColor)
                            h.tvTitle.text = track.title
                            h.tvSubtitle.text = track.artist
                            MusicArtworkBinder.bind(
                                h.ivThumb,
                                h.tvThumbPlaceholder,
                                track.thumbPath,
                                track.artPath
                            )
                            h.compareRow.visibility = View.GONE
                            h.tvReasons.visibility = View.GONE
                        }
                    }

                    val itemKey = item.syncKey()
                    val isQueued = itemKey in queuedKeys
                    val activePct = itemProgress[itemKey]
                    val isFailed = itemKey in failedKeys
                    val isInspecting = itemKey in inspectingKeys
                    val canInspect = item.kind == SyncItemKind.MODIFIED &&
                        item.diffCandidate?.contentChanged == true &&
                        item.diffCandidate?.previewStatus != DiffPreviewStatus.LOADED &&
                        !isQueued
                    if (canInspect) {
                        h.btnInspectDetail.visibility = View.VISIBLE
                        h.btnInspectDetail.isEnabled = !isInspecting
                        h.btnInspectDetail.alpha = if (isInspecting) 0.55f else 1f
                        h.btnInspectDetail.text = if (isInspecting) "詳細を取得中..." else "詳細を確認"
                        h.btnInspectDetail.setOnClickListener {
                            val pos = h.bindingAdapterPosition
                            if (pos != RecyclerView.NO_POSITION) {
                                onInspectDetail(item, pos)
                            }
                        }
                    } else {
                        h.btnInspectDetail.visibility = View.GONE
                        h.btnInspectDetail.setOnClickListener(null)
                    }
                    val (pillText, pillBg, pillFg) = when {
                        isFailed -> Triple("失敗", 0x26FF453A, COLOR_DANGER)
                        activePct != null -> Triple("同期中 ${activePct}%", 0x2630D158, COLOR_SUCCESS)
                        isQueued -> Triple("待機中", 0x28FA2D48, accentColor)
                        item.action == SyncAction.DRIVE_TO_PHONE -> Triple(
                            if (item.kind == SyncItemKind.DRIVE_ONLY) "ダウンロード" else "クラウドを反映",
                            0x2630D158,
                            COLOR_SUCCESS
                        )
                        item.action == SyncAction.PHONE_TO_DRIVE -> Triple(
                            if (item.kind == SyncItemKind.PHONE_ONLY) "Driveへ送信" else "この端末を反映",
                            0x28FA2D48,
                            accentColor
                        )
                        item.action == SyncAction.TRASH_DRIVE -> Triple("Driveから削除", 0x26FF453A, COLOR_DANGER)
                        else -> Triple("スキップ", COLOR_ELEVATED, COLOR_SECONDARY)
                    }
                    h.tvActionPill.text = pillText
                    h.tvActionPill.setTextColor(pillFg)
                    h.tvActionPill.background = GradientDrawable().apply {
                        cornerRadius = 14f * dp
                        setColor(pillBg)
                    }
                    if (activePct != null) {
                        h.progressBar.visibility = View.VISIBLE
                        h.progressBar.isIndeterminate = activePct <= 0
                        h.progressBar.progress = activePct
                    } else {
                        h.progressBar.visibility = View.GONE
                    }
                    h.itemView.alpha = if (item.action == SyncAction.SKIP) 0.55f else 1f
                    h.itemView.setOnClickListener {
                        if (isQueued) {
                            return@setOnClickListener
                        }
                        item.cycleAction()
                        val pos = h.bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            notifyItemChanged(pos)
                        }
                        onRowChanged()
                    }
                }
            }
        }

        private fun bindAudioGridHolder(h: AudioGridHolder, item: UnifiedSyncItem, dp: Float) {
            val lp = h.card.layoutParams
            val targetSize = computeGridCellSize(h.card.parent as? ViewGroup ?: h.card, dp)
            if (lp.height != targetSize) {
                lp.height = targetSize
                h.card.layoutParams = lp
            }
            when (item.kind) {
                SyncItemKind.DRIVE_ONLY -> {
                    val remote = item.remoteMeta!!
                    h.tvTitle.text = remote.name.substringBeforeLast('.')
                    MusicArtworkBinder.bind(h.ivThumb, h.tvPlaceholder, remoteThumbPaths[remote.id], null)
                }
                SyncItemKind.MODIFIED -> {
                    val cand = item.diffCandidate!!
                    h.tvTitle.text = cand.track.title
                    MusicArtworkBinder.bind(
                        h.ivThumb,
                        h.tvPlaceholder,
                        cand.stagedThumbFile?.absolutePath ?: cand.track.thumbPath,
                        cand.stagedArtFile?.absolutePath ?: cand.track.artPath
                    )
                }
                SyncItemKind.PHONE_ONLY -> {
                    val track = item.phoneTrack!!
                    h.tvTitle.text = track.title
                    MusicArtworkBinder.bind(h.ivThumb, h.tvPlaceholder, track.thumbPath, track.artPath)
                }
            }
            val itemKey = item.syncKey()
            val isQueued = itemKey in queuedKeys
            val activePct = itemProgress[itemKey]
            val isFailed = itemKey in failedKeys
            val (pillText, pillBg) = when {
                isFailed -> "失敗" to (0xE6FF453A.toInt())
                activePct != null -> "${activePct}%" to (0xE630D158.toInt())
                isQueued -> "待機" to ((accentColor and 0x00FFFFFF) or 0xE6000000.toInt())
                item.action == SyncAction.DRIVE_TO_PHONE -> (if (item.kind == SyncItemKind.DRIVE_ONLY) "↓ DL" else "↓ 反映") to (0xE630D158.toInt())
                item.action == SyncAction.PHONE_TO_DRIVE -> "↑ 送信" to ((accentColor and 0x00FFFFFF) or 0xE6000000.toInt())
                item.action == SyncAction.TRASH_DRIVE -> "削除" to (0xE6FF453A.toInt())
                else -> "SKIP" to (0xCC3A3A3C.toInt())
            }
            h.tvPill.text = pillText
            h.tvPill.setTextColor(Color.WHITE)
            h.tvPill.background = GradientDrawable().apply {
                cornerRadius = 10f * dp
                setColor(pillBg)
            }
            if (activePct != null) {
                h.progressBar.visibility = View.VISIBLE
                h.progressBar.isIndeterminate = activePct <= 0
                h.progressBar.progress = activePct
            } else {
                h.progressBar.visibility = View.GONE
            }
            h.card.alpha = if (item.action == SyncAction.SKIP) 0.45f else 1f
            h.card.setOnClickListener {
                if (isQueued) {
                    return@setOnClickListener
                }
                item.cycleAction()
                val pos = h.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    notifyItemChanged(pos)
                }
                onRowChanged()
            }
        }

        private fun formatMb(bytes: Long): String =
            if (bytes > 0L) String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0)) else ""

        class ArtColumn(
            val container: LinearLayout,
            val ivArt: ImageView,
            val ivPlaceholder: View,
            val tvCaption: TextView
        )

        class TagHolder(
            itemView: View,
            val tvSub: TextView,
            val tvPill: TextView,
            val tvSummary: TextView,
            val btnDetail: TextView
        ) : RecyclerView.ViewHolder(itemView)

        class AudioGridHolder(
            val card: FrameLayout,
            val ivThumb: ImageView,
            val tvPlaceholder: TextView,
            val tvTitle: TextView,
            val tvPill: TextView,
            val progressBar: ProgressBar
        ) : RecyclerView.ViewHolder(card)

        class AudioHolder(
            itemView: View,
            val ivThumb: ImageView,
            val tvThumbPlaceholder: View,
            val tvBadge: TextView,
            val tvTitle: TextView,
            val tvSubtitle: TextView,
            val tvActionPill: TextView,
            val compareRow: LinearLayout,
            val beforeArt: ArtColumn,
            val afterArt: ArtColumn,
            val tvReasons: TextView,
            val btnInspectDetail: TextView,
            val progressBar: ProgressBar
        ) : RecyclerView.ViewHolder(itemView)
    }
}
