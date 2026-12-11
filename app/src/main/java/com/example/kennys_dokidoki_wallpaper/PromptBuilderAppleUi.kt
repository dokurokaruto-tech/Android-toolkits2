package com.example.kennys_dokidoki_wallpaper

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Apple Music 思想のプロンプトビルダーUI＆Google Colab 連携コントローラ。
 *
 * - 漆黒キャンバス（#000000）＋ Apple Music レッド（#FA2D48）＋ すりガラス調サーフェス
 * - PC Forge ⇔ Google Colab ワンタップ切替＆接続テストシート
 * - カテゴリジャンプ＆🎲ランダム切替ピルバー
 * - 下部フローティングレシピバーから開く「生成スタジオ」ボトムシート
 */
class PromptBuilderAppleUi(
    private val activity: AppCompatActivity,
    private val builderRoot: View,
    private val builderScroll: NestedScrollView,
    private val recyclerPromptCards: RecyclerView,
    private val selectedStrip: View,
    private val stripHeader: FrameLayout,
    private val onRefreshModels: () -> Unit,
    private val onGenSettingsChanged: () -> Unit,
    private val onRequestGenerate: () -> Unit,
    private val onRequestReset: () -> Unit,
    private val onCardListChanged: () -> Unit
) {
    private val density: Float = activity.resources.displayMetrics.density
    private fun dp(v: Int): Int = (v * density).toInt()
    private fun dpf(v: Float): Float = v * density

    private val colorBg = Color.parseColor("#000000")
    private val colorSurface = Color.parseColor("#141418")
    private val colorSurfaceRaised = Color.parseColor("#1E1E24")
    private val colorCrimson = Color.parseColor("#FA2D48")
    private val colorCrimsonSoft = Color.parseColor("#2EFA2D48")
    private val colorBorder = Color.parseColor("#24FFFFFF")
    private val colorBorderCrimson = Color.parseColor("#4DFA2D48")
    private val colorTextPrimary = Color.parseColor("#FFFFFF")
    private val colorTextSecondary = Color.parseColor("#A1A1AA")
    private val colorOnline = Color.parseColor("#30D158")
    private val colorOffline = Color.parseColor("#FF453A")
    private val colorAmber = Color.parseColor("#FF9F0A")
    private val colorAmberSoft = Color.parseColor("#2BFF9F0A")
    private val colorOnlineSoft = Color.parseColor("#2630D158")
    private val colorCardDark = Color.parseColor("#18181F")

    private var enginePcBtn: TextView? = null
    private var engineColabBtn: TextView? = null
    private var statusDotView: View? = null
    private var statusLabelView: TextView? = null
    private var colabCuPill: TextView? = null
    private var colabConfigBtn: TextView? = null
    private var categoryPillsRow: LinearLayout? = null
    private var studioMiniPill: TextView? = null

    private var lastEngineReachable: Boolean? = null
    private var lastCuSnapshot: ColabDashboardSnapshot? = null
    private var lastCuAutoFetchMs: Long = 0L
    private var isCuRefreshing: Boolean = false

    fun attach() {
        styleExistingChrome()
        buildEngineBar()
        buildCategoryPillsBar()
        buildMiniStudioPill()
        refreshState()
        refreshColabCuSilently(force = false)
    }

    private fun styleExistingChrome() {
        builderRoot.setBackgroundColor(colorBg)

        // フローティング選択ストリップを Apple Music すりガラス調に統一
        selectedStrip.background = GradientDrawable().apply {
            setColor(Color.parseColor("#EC131318"))
            cornerRadii = floatArrayOf(
                dpf(22f), dpf(22f),
                dpf(22f), dpf(22f),
                0f, 0f,
                0f, 0f
            )
            setStroke(dp(1).coerceAtLeast(1), colorBorderCrimson)
        }

        // 上部の設定チップをダークピル調に統一
        val settingIds = listOf(
            R.id.btn_setting_resolution,
            R.id.btn_setting_steps,
            R.id.btn_setting_batch,
            R.id.btn_setting_sampler
        )
        settingIds.forEach { id ->
            builderRoot.findViewById<MaterialButton>(id)?.apply {
                backgroundTintList = ColorStateList.valueOf(colorSurfaceRaised)
                strokeColor = ColorStateList.valueOf(colorBorder)
                strokeWidth = dp(1).coerceAtLeast(1)
                setTextColor(colorTextPrimary)
            }
        }

        // 生成ボタンを Apple Music レッドに
        builderRoot.findViewById<MaterialButton>(R.id.btn_generate_concatenated_top)?.apply {
            backgroundTintList = ColorStateList.valueOf(colorCrimson)
            setTextColor(Color.WHITE)
            iconTint = ColorStateList.valueOf(Color.WHITE)
            cornerRadius = dp(20)
        }
    }

    private fun buildEngineBar() {
        val host = builderRoot.findViewById<LinearLayout>(R.id.ll_builder_engine_host) ?: return
        host.removeAllViews()
        host.orientation = LinearLayout.HORIZONTAL
        host.gravity = Gravity.CENTER_VERTICAL
        host.setPadding(dp(16), dp(2), dp(12), dp(8))

        // PC / Colab セグメント切替コンテナ
        val segWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply {
                setColor(colorSurfaceRaised)
                cornerRadius = dpf(18f)
                setStroke(dp(1).coerceAtLeast(1), colorBorder)
            }
        }

        val pcBtn = makeSegmentButton("PC") { switchEngine(useColab = false) }
        val colabBtn = makeSegmentButton("Colab") { switchEngine(useColab = true) }
        enginePcBtn = pcBtn
        engineColabBtn = colabBtn
        segWrap.addView(pcBtn)
        segWrap.addView(colabBtn)
        host.addView(segWrap)

        // 接続ステータス表示（ドット＋テキスト）
        val statusWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
            }
            setOnClickListener { probeActiveEngine(showToast = true) }
        }
        val dot = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(6)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorTextSecondary)
            }
        }
        val statusText = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(colorTextSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusDotView = dot
        statusLabelView = statusText
        statusWrap.addView(dot)
        statusWrap.addView(statusText)
        host.addView(statusWrap)

        // Google Colab CU 残高ピル（タップでネイティブ CU ダッシュボードを開く）
        val cuPill = TextView(activity).apply {
            text = "⚡ CU"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            background = GradientDrawable().apply {
                setColor(colorSurfaceRaised)
                cornerRadius = dpf(16f)
                setStroke(dp(1).coerceAtLeast(1), colorBorder)
            }
            setOnClickListener { showColabCuDashboardSheet() }
        }
        colabCuPill = cuPill
        host.addView(cuPill)

        // Colab 設定 / 起動ピルボタン
        val cfgBtn = TextView(activity).apply {
            text = "接続"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = GradientDrawable().apply {
                setColor(colorCrimsonSoft)
                cornerRadius = dpf(16f)
                setStroke(dp(1).coerceAtLeast(1), colorCrimson)
            }
            setOnClickListener { showColabSetupSheet() }
        }
        colabConfigBtn = cfgBtn
        host.addView(cfgBtn)
    }

    private fun makeSegmentButton(label: String, onClick: () -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener { onClick() }
        }
    }

    private fun buildCategoryPillsBar() {
        val hsv = builderRoot.findViewById<HorizontalScrollView>(R.id.hsv_builder_category_pills) ?: return
        hsv.removeAllViews()
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(4))
        }
        categoryPillsRow = row
        hsv.addView(row)
    }

    private fun buildMiniStudioPill() {
        val existing = stripHeader.findViewWithTag<View>("apple_studio_mini_pill")
        if (existing != null) stripHeader.removeView(existing)

        val pill = TextView(activity).apply {
            tag = "apple_studio_mini_pill"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(colorCrimsonSoft)
                cornerRadius = dpf(16f)
                setStroke(dp(1).coerceAtLeast(1), colorCrimson)
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL or Gravity.START
            ).apply {
                marginStart = dp(10)
            }
            setOnClickListener { showStudioSheet() }
        }
        studioMiniPill = pill
        stripHeader.addView(pill)
    }

    fun refreshState() {
        refreshEngineBar()
        refreshCategoryPills()
        refreshMiniStudioPill()
    }

    private fun refreshEngineBar() {
        val isColab = GenerationAgentClient.isColabEngine(activity)
        enginePcBtn?.apply {
            setTextColor(if (!isColab) Color.WHITE else colorTextSecondary)
            background = GradientDrawable().apply {
                setColor(if (!isColab) colorCrimson else Color.TRANSPARENT)
                cornerRadius = dpf(14f)
            }
        }
        engineColabBtn?.apply {
            setTextColor(if (isColab) Color.WHITE else colorTextSecondary)
            background = GradientDrawable().apply {
                setColor(if (isColab) colorCrimson else Color.TRANSPARENT)
                cornerRadius = dpf(14f)
            }
        }

        val dotColor = when (lastEngineReachable) {
            true -> colorOnline
            false -> colorOffline
            null -> colorTextSecondary
        }
        (statusDotView?.background as? GradientDrawable)?.setColor(dotColor)

        val colabUrl = GenerationAgentClient.getColabUrl(activity)
        statusLabelView?.text = if (isColab) {
            when {
                colabUrl.isBlank() -> "Colab URL未設定"
                lastEngineReachable == true -> "Colab 接続OK"
                lastEngineReachable == false -> "Colab 未応答"
                else -> "Colab 準備済"
            }
        } else {
            when (lastEngineReachable) {
                true -> "PC 接続OK"
                false -> "PC オフライン"
                null -> "PC Forge"
            }
        }
        colabConfigBtn?.visibility = if (isColab) View.VISIBLE else View.GONE
        refreshColabCuPill(isColab)
    }

    private fun refreshColabCuPill(isColabMode: Boolean) {
        val pill = colabCuPill ?: return
        val connected = ColabComputeClient.isConnected(activity)
        val cached = lastCuSnapshot?.ccu ?: ColabComputeClient.getCachedCcuInfo(activity)
        val isBurning = (cached?.assignmentsCount ?: 0) > 0 || (cached?.consumptionRateHourly ?: 0.0) > 0.01

        // Colab モード時、または PC モードでも GPU が稼働中（消し忘れ警告）なら表示
        pill.visibility = if (isColabMode || (connected && isBurning)) View.VISIBLE else View.GONE
        if (pill.visibility != View.VISIBLE) return

        when {
            !connected -> {
                pill.text = "⚡ CU連携"
                pill.setTextColor(Color.WHITE)
                pill.background = GradientDrawable().apply {
                    setColor(colorSurfaceRaised)
                    cornerRadius = dpf(16f)
                    setStroke(dp(1).coerceAtLeast(1), colorBorderCrimson)
                }
            }
            cached == null -> {
                pill.text = if (isCuRefreshing) "⚡ 取得中…" else "⚡ CU確認"
                pill.setTextColor(colorTextSecondary)
                pill.background = GradientDrawable().apply {
                    setColor(colorSurfaceRaised)
                    cornerRadius = dpf(16f)
                    setStroke(dp(1).coerceAtLeast(1), colorBorder)
                }
            }
            isBurning -> {
                val balStr = String.format(Locale.US, "%.1f", cached.currentBalance)
                val rateStr = String.format(Locale.US, "%.1f", cached.consumptionRateHourly)
                pill.text = "🔥 $balStr CU (-$rateStr/h)"
                pill.setTextColor(colorAmber)
                pill.background = GradientDrawable().apply {
                    setColor(colorAmberSoft)
                    cornerRadius = dpf(16f)
                    setStroke(dp(1).coerceAtLeast(1), colorAmber)
                }
            }
            else -> {
                val balStr = String.format(Locale.US, "%.1f", cached.currentBalance)
                val low = cached.currentBalance < 30.0
                pill.text = "⚡ $balStr CU"
                pill.setTextColor(if (low) colorOffline else colorOnline)
                pill.background = GradientDrawable().apply {
                    setColor(if (low) colorCrimsonSoft else colorOnlineSoft)
                    cornerRadius = dpf(16f)
                    setStroke(dp(1).coerceAtLeast(1), if (low) colorOffline else colorOnline)
                }
            }
        }
    }

    fun refreshColabCuSilently(force: Boolean = false) {
        if (!ColabComputeClient.isConnected(activity)) return
        if (isCuRefreshing) return
        val now = System.currentTimeMillis()
        if (!force && now - lastCuAutoFetchMs < 45_000L) return
        isCuRefreshing = true
        lastCuAutoFetchMs = now
        refreshColabCuPill(GenerationAgentClient.isColabEngine(activity))
        activity.lifecycleScope.launch {
            try {
                lastCuSnapshot = ColabComputeClient.fetchDashboardSnapshot(activity)
            } catch (_: Exception) {
                // バックグラウンド更新は静かに無視（ダッシュボード側で詳細表示）
            } finally {
                isCuRefreshing = false
                refreshColabCuPill(GenerationAgentClient.isColabEngine(activity))
            }
        }
    }

    private fun refreshCategoryPills() {
        val row = categoryPillsRow ?: return
        row.removeAllViews()

        val categories = PromptCardManager.categoryOrder.toList()
        if (categories.isEmpty()) return

        categories.forEach { cat ->
            val isRand = PromptCardManager.randomEnabledCategories.contains(cat)
            val selectedInCat = PromptCardManager.promptCards.count {
                it.category == cat && (PromptCardManager.selectionLevels[it.id] ?: 0) > 0
            }

            val chip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(6), dp(8), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(8)
                }
                background = GradientDrawable().apply {
                    setColor(if (selectedInCat > 0 || isRand) colorCrimsonSoft else colorSurfaceRaised)
                    cornerRadius = dpf(16f)
                    setStroke(
                        dp(1).coerceAtLeast(1),
                        if (selectedInCat > 0 || isRand) colorCrimson else colorBorder
                    )
                }
            }

            val labelTv = TextView(activity).apply {
                text = if (selectedInCat > 0) "$cat ($selectedInCat)" else cat
                textSize = 12f
                setTypeface(null, if (selectedInCat > 0 || isRand) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selectedInCat > 0 || isRand) Color.WHITE else colorTextSecondary)
                setOnClickListener {
                    if (PromptCardManager.collapsedCategories.contains(cat)) {
                        PromptCardManager.toggleCollapsed(activity, cat)
                        onCardListChanged()
                    }
                    scrollToCardsSection()
                }
            }

            val diceTv = TextView(activity).apply {
                text = "🎲"
                textSize = 12f
                alpha = if (isRand) 1.0f else 0.45f
                setPadding(dp(6), 0, dp(2), 0)
                setOnClickListener {
                    PromptCardManager.toggleRandom(activity, cat)
                    onCardListChanged()
                    refreshState()
                }
            }

            chip.addView(labelTv)
            chip.addView(diceTv)
            row.addView(chip)
        }
    }

    private fun scrollToCardsSection() {
        builderScroll.post {
            val top = recyclerPromptCards.top
            builderScroll.smoothScrollTo(0, top)
        }
    }

    private fun refreshMiniStudioPill() {
        val selCount = PromptCardManager.selectionLevels.count { it.value > 0 }
        val randCount = PromptCardManager.randomEnabledCategories.size
        val engineTag = if (GenerationAgentClient.isColabEngine(activity)) "Colab" else "PC"
        studioMiniPill?.text = when {
            selCount == 0 && randCount == 0 -> "✦ スタジオ ($engineTag)"
            randCount > 0 -> "✦ 選択$selCount · 🎲$randCount"
            else -> "✦ 選択$selCount · スタジオ"
        }
    }

    private fun switchEngine(useColab: Boolean) {
        val changed = GenerationAgentClient.isColabEngine(activity) != useColab
        GenerationAgentClient.setEngineMode(activity, useColab)
        if (changed) {
            lastEngineReachable = null
        }
        refreshState()
        if (useColab) {
            refreshColabCuSilently(force = false)
        }
        if (useColab && GenerationAgentClient.getColabUrl(activity).isBlank()) {
            showColabSetupSheet()
        } else {
            probeActiveEngine(showToast = false)
            onRefreshModels()
        }
    }

    fun probeActiveEngine(showToast: Boolean) {
        activity.lifecycleScope.launch {
            val diag = GenerationAgentClient.probe(activity, action = "エンジン接続確認")
            val ok = diag.code == AgentConnectionClassifier.OK
            lastEngineReachable = ok
            refreshEngineBar()
            if (showToast) {
                val msg = if (ok) {
                    if (GenerationAgentClient.isColabEngine(activity)) "Google Colab に接続しました" else "PC Forge に接続しました"
                } else {
                    diag.reason
                }
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
            if (ok) onRefreshModels()
        }
    }

    /** Apple Music「再生中」風の生成スタジオ・ボトムシート */
    fun showStudioSheet() {
        val dialog = BottomSheetDialog(activity)
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(colorSurface)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(28))
        }
        scroll.addView(root)

        // ハンドル
        root.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#44FFFFFF"))
                cornerRadius = dpf(2f)
            }
        })

        // タイトル行
        val headRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        headRow.addView(TextView(activity).apply {
            text = "Generation Studio"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        headRow.addView(makeChip("閉じる", active = false) { dialog.dismiss() })
        root.addView(headRow)

        // 1. 生成エンジンカード（PC / Google Colab）
        root.addView(makeSectionTitle("生成エンジン"))
        val engineRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        }
        val isColab = GenerationAgentClient.isColabEngine(activity)
        engineRow.addView(makeChip("🖥 PC Forge", active = !isColab) {
            dialog.dismiss()
            switchEngine(useColab = false)
        })
        engineRow.addView(makeChip("☁ Google Colab", active = isColab) {
            dialog.dismiss()
            switchEngine(useColab = true)
        })
        engineRow.addView(makeChip("Colab設定", active = false) {
            dialog.dismiss()
            showColabSetupSheet()
        })
        root.addView(engineRow)

        // 2. 解像度プリセット
        val prefs = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val curW = prefs.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH)
        val curH = prefs.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT)
        val curSteps = prefs.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS)
        val curBatch = prefs.getInt("gen_batch_count", BuilderGenSettingPolicy.DEFAULT_BATCH)
        val curSampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
            ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER

        root.addView(makeSectionTitle("解像度 ($curW × $curH)"))
        root.addView(makeHorizontalChipRow(
            BuilderGenSettingPolicy.SIZE_PRESETS.map { sp ->
                "${sp.label} (${sp.width}×${sp.height})" to (sp.width == curW && sp.height == curH)
            }
        ) { idx ->
            val sp = BuilderGenSettingPolicy.SIZE_PRESETS[idx]
            prefs.edit().putInt("gen_width", sp.width).putInt("gen_height", sp.height).apply()
            onGenSettingsChanged()
            dialog.dismiss()
            showStudioSheet()
        })

        // 3. バッチ枚数
        val batchChoices = listOf(1, 2, 4, 8, 12)
        root.addView(makeSectionTitle("生成枚数 ($curBatch 枚)"))
        root.addView(makeHorizontalChipRow(
            batchChoices.map { b -> "${b}枚" to (b == curBatch) }
        ) { idx ->
            prefs.edit().putInt("gen_batch_count", batchChoices[idx]).apply()
            onGenSettingsChanged()
            dialog.dismiss()
            showStudioSheet()
        })

        // 4. Steps
        val stepChoices = listOf(15, 20, 25, 28, 35)
        root.addView(makeSectionTitle("Steps ($curSteps)"))
        root.addView(makeHorizontalChipRow(
            stepChoices.map { s -> "$s" to (s == curSteps) }
        ) { idx ->
            prefs.edit().putInt("gen_steps", stepChoices[idx]).apply()
            onGenSettingsChanged()
            dialog.dismiss()
            showStudioSheet()
        })

        // 5. Sampler
        val samplerChoices = listOf("Euler a", "DPM++ 2M Karras", "DPM++ SDE Karras", "Euler", "DDIM")
        root.addView(makeSectionTitle("Sampler ($curSampler)"))
        root.addView(makeHorizontalChipRow(
            samplerChoices.map { s -> s to (s == curSampler) }
        ) { idx ->
            prefs.edit().putString("gen_sampler", samplerChoices[idx]).apply()
            onGenSettingsChanged()
            dialog.dismiss()
            showStudioSheet()
        })

        // 6. 現在のプロンプトプレビュー
        val selectedCards = PromptCardManager.promptCards.mapNotNull { card ->
            val lv = PromptCardManager.selectionLevels[card.id] ?: 0
            if (lv > 0) card to lv else null
        }
        val previewText = if (selectedCards.isEmpty()) {
            "（選択中のカードがありません）"
        } else {
            selectedCards.joinToString(", ") { (c, lv) ->
                val p = c.mainPrompt.trim()
                when (lv) {
                    2 -> "($p:1.2)"
                    3 -> "($p:1.4)"
                    else -> p
                }
            }
        }
        root.addView(makeSectionTitle("組み立てプロンプト（選択 ${selectedCards.size}件）"))
        root.addView(TextView(activity).apply {
            text = previewText
            textSize = 12f
            setTextColor(colorTextSecondary)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(colorSurfaceRaised)
                cornerRadius = dpf(14f)
                setStroke(dp(1).coerceAtLeast(1), colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(18)
            }
        })

        // 7. 下部アクション（リセット ＋ 大型赤生成ボタン）
        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val resetBtn = TextView(activity).apply {
            text = "リセット"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorTextPrimary)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(colorSurfaceRaised)
                cornerRadius = dpf(16f)
                setStroke(dp(1).coerceAtLeast(1), colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
            setOnClickListener {
                dialog.dismiss()
                onRequestReset()
            }
        }
        val genBtn = TextView(activity).apply {
            val engineLabel = if (GenerationAgentClient.isColabEngine(activity)) "Colabで生成" else "PCで生成"
            text = "✦ $engineLabel ($curBatch 枚)"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(14), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(colorCrimson)
                cornerRadius = dpf(16f)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                dialog.dismiss()
                onRequestGenerate()
            }
        }
        actionRow.addView(resetBtn)
        actionRow.addView(genBtn)
        root.addView(actionRow)

        dialog.setContentView(scroll)
        dialog.show()
    }

    /** Apple Music / iOS バッテリーヘルス風の Google Colab コンピュートユニット・ダッシュボード */
    fun showColabCuDashboardSheet() {
        val dialog = BottomSheetDialog(activity)
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(colorSurface)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(28))
        }
        scroll.addView(root)

        fun renderContent(snapshot: ColabDashboardSnapshot?, statusNote: String? = null, isLoading: Boolean = false) {
            root.removeAllViews()

            // ハンドル
            root.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#44FFFFFF"))
                    cornerRadius = dpf(2f)
                }
            })

            // ヘッダー行
            val headerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14) }
            }
            val titleCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            titleCol.addView(TextView(activity).apply {
                text = "Google Colab クレジット"
                textSize = 20f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorTextPrimary)
            })
            val email = snapshot?.accountEmail?.ifBlank { ColabComputeClient.getConnectedEmail(activity) }
                ?: ColabComputeClient.getConnectedEmail(activity)
            titleCol.addView(TextView(activity).apply {
                text = if (email.isNotBlank()) email else "公式 Colab API ライブモニター"
                textSize = 12f
                setTextColor(colorTextSecondary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            })
            headerRow.addView(titleCol)

            headerRow.addView(TextView(activity).apply {
                text = "接続設定"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = GradientDrawable().apply {
                    setColor(colorSurfaceRaised)
                    cornerRadius = dpf(16f)
                    setStroke(dp(1).coerceAtLeast(1), colorBorder)
                }
                setOnClickListener {
                    dialog.dismiss()
                    showColabSetupSheet()
                }
            })
            root.addView(headerRow)

            if (!statusNote.isNullOrBlank()) {
                root.addView(TextView(activity).apply {
                    text = statusNote
                    textSize = 12f
                    setTextColor(if (statusNote.startsWith("⚠")) colorAmber else colorTextSecondary)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = GradientDrawable().apply {
                        setColor(colorCardDark)
                        cornerRadius = dpf(12f)
                        setStroke(dp(1).coerceAtLeast(1), if (statusNote.startsWith("⚠")) colorAmber else colorBorder)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(12) }
                })
            }

            if (!ColabComputeClient.isConnected(activity)) {
                // 未連携状態：2ステップ OAuth オンボーディングカード
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(16), dp(16), dp(16))
                    background = GradientDrawable().apply {
                        setColor(colorCardDark)
                        cornerRadius = dpf(18f)
                        setStroke(dp(1).coerceAtLeast(1), colorBorderCrimson)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(14) }
                }

                card.addView(TextView(activity).apply {
                    text = "公式 Colab CLI と同じ仕組みでリアルタイム残高を表示"
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(colorTextPrimary)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                })
                card.addView(TextView(activity).apply {
                    text = "初回だけ Google 認証コードを登録すると、以降は自動でトークンを更新し、CU 残高・1時間あたりの消費レート・稼働中 GPU の確認とワンタップ停止がアプリ内で完結します。"
                    textSize = 12f
                    setLineSpacing(dpf(2f), 1f)
                    setTextColor(colorTextSecondary)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(14) }
                })

                // Step 1: 認証URLを開く
                val step1Btn = TextView(activity).apply {
                    text = "① Google 認証ページを開く"
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(dp(14), dp(13), dp(14), dp(13))
                    background = GradientDrawable().apply {
                        setColor(colorCrimson)
                        cornerRadius = dpf(14f)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(14) }
                    setOnClickListener {
                        val authUrl = ColabComputeClient.startLoopbackAuthSession { code, redirectUri ->
                            activity.runOnUiThread {
                                renderContent(null, "認証コードを自動受信しました。CU 残高を取得中…", isLoading = true)
                                activity.lifecycleScope.launch {
                                    try {
                                        val fresh = ColabComputeClient.exchangeAuthorizationCode(activity, code, redirectUri)
                                        lastCuSnapshot = fresh
                                        lastCuAutoFetchMs = System.currentTimeMillis()
                                        refreshEngineBar()
                                        renderContent(fresh, null, isLoading = false)
                                        Toast.makeText(activity, "Google Colab アカウントを自動連携しました", Toast.LENGTH_SHORT).show()
                                    } catch (e: Exception) {
                                        renderContent(null, "⚠ 自動連携に失敗しました: ${e.message}", isLoading = false)
                                    }
                                }
                            }
                        }
                        runCatching {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)))
                        }.onFailure {
                            ColabComputeClient.stopLoopbackAuthSession()
                            Toast.makeText(activity, "ブラウザを開けませんでした: ${it.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                card.addView(step1Btn)

                // Step 2: 認可コード入力 + 貼付
                card.addView(TextView(activity).apply {
                    text = "② 自動連携されない場合のみ、URL または認証コードを貼り付け"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(colorTextSecondary)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(6) }
                })

                val inputRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(12) }
                }
                val codeInput = EditText(activity).apply {
                    hint = "4/0A... の認証コード"
                    setHintTextColor(Color.parseColor("#66FFFFFF"))
                    setTextColor(colorTextPrimary)
                    textSize = 13f
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    setPadding(dp(12), dp(11), dp(12), dp(11))
                    background = GradientDrawable().apply {
                        setColor(colorSurfaceRaised)
                        cornerRadius = dpf(12f)
                        setStroke(dp(1).coerceAtLeast(1), colorBorder)
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
                val pasteBtn = TextView(activity).apply {
                    text = "📋 貼付"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    setPadding(dp(12), dp(11), dp(12), dp(11))
                    background = GradientDrawable().apply {
                        setColor(colorSurfaceRaised)
                        cornerRadius = dpf(12f)
                        setStroke(dp(1).coerceAtLeast(1), colorBorder)
                    }
                    setOnClickListener {
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
                        if (clip.isNotBlank()) {
                            codeInput.setText(clip)
                        } else {
                            Toast.makeText(activity, "クリップボードが空です", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                inputRow.addView(codeInput)
                inputRow.addView(pasteBtn)
                card.addView(inputRow)

                val connectBtn = TextView(activity).apply {
                    text = if (isLoading) "認証して残高を取得中…" else "認証して CU 残高を取得"
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                    setPadding(dp(14), dp(13), dp(14), dp(13))
                    isEnabled = !isLoading
                    alpha = if (isLoading) 0.6f else 1f
                    background = GradientDrawable().apply {
                        setColor(colorOnline)
                        cornerRadius = dpf(14f)
                    }
                    setOnClickListener {
                        val raw = codeInput.text?.toString()?.trim().orEmpty()
                        if (raw.isBlank()) {
                            Toast.makeText(activity, "認証コードを入力してください", Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        renderContent(null, "Google 認証と CU 残高を取得中…", isLoading = true)
                        activity.lifecycleScope.launch {
                            try {
                                val fresh = ColabComputeClient.exchangeAuthorizationCode(activity, raw)
                                lastCuSnapshot = fresh
                                lastCuAutoFetchMs = System.currentTimeMillis()
                                refreshEngineBar()
                                renderContent(fresh, null, isLoading = false)
                                Toast.makeText(activity, "Google Colab アカウントを連携しました", Toast.LENGTH_SHORT).show()
                            } catch (e: Exception) {
                                renderContent(null, "⚠ 連携に失敗しました: ${e.message}", isLoading = false)
                            }
                        }
                    }
                }
                card.addView(connectBtn)
                root.addView(card)
                return
            }

            // 連携済み状態：リッチな Hero CU ダッシュボード
            val ccu = snapshot?.ccu ?: ColabComputeClient.getCachedCcuInfo(activity)
            val assignments = snapshot?.assignments ?: emptyList()
            val isBurning = (ccu?.assignmentsCount ?: 0) > 0 || (ccu?.consumptionRateHourly ?: 0.0) > 0.01
            val balance = ccu?.currentBalance ?: 0.0
            val accentColor = when {
                isBurning -> colorAmber
                balance < 30.0 -> colorOffline
                else -> colorOnline
            }

            // Hero Balance Card
            val heroCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(16), dp(18), dp(16))
                background = GradientDrawable().apply {
                    setColor(colorCardDark)
                    cornerRadius = dpf(20f)
                    setStroke(dp(1).coerceAtLeast(1), accentColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14) }
            }

            // Hero Top Row: ラベル + ステータスバッジ
            val heroTop = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            heroTop.addView(TextView(activity).apply {
                text = "利用可能なコンピュートユニット"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorTextSecondary)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            heroTop.addView(TextView(activity).apply {
                text = if (isBurning) "● 稼働中" else "● アイドル"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (isBurning) colorAmber else colorOnline)
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = GradientDrawable().apply {
                    setColor(if (isBurning) colorAmberSoft else colorOnlineSoft)
                    cornerRadius = dpf(12f)
                }
            })
            heroCard.addView(heroTop)

            // Huge Balance Display
            val balanceRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.BOTTOM
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            balanceRow.addView(TextView(activity).apply {
                text = if (ccu != null) String.format(Locale.US, "%.2f", ccu.currentBalance) else "--.--"
                textSize = 38f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorTextPrimary)
            })
            balanceRow.addView(TextView(activity).apply {
                text = " CU"
                textSize = 16f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorTextSecondary)
                setPadding(dp(4), 0, 0, dp(6))
            })
            heroCard.addView(balanceRow)

            // Progress Gauge Bar (AI Pro 3か月上限目安 600 CU 基準)
            val gaugeTrack = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(8)
                ).apply { bottomMargin = dp(14) }
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#24FFFFFF"))
                    cornerRadius = dpf(4f)
                }
            }
            val ratio = (balance / 600.0).coerceIn(0.02, 1.0).toFloat()
            val gaugeFillWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                weightSum = 1f
            }
            gaugeFillWrap.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, ratio)
                background = GradientDrawable().apply {
                    setColor(accentColor)
                    cornerRadius = dpf(4f)
                }
            })
            gaugeFillWrap.addView(View(activity).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (1f - ratio).coerceAtLeast(0f))
            })
            gaugeTrack.addView(gaugeFillWrap)
            heroCard.addView(gaugeTrack)

            // 3-Column Metric Tiles
            val metricsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            fun makeMetricTile(label: String, value: String, valueColor: Int, endMarginDp: Int): LinearLayout {
                return LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = GradientDrawable().apply {
                        setColor(colorSurface)
                        cornerRadius = dpf(12f)
                        setStroke(dp(1).coerceAtLeast(1), colorBorder)
                    }
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(endMarginDp)
                    }
                    addView(TextView(activity).apply {
                        text = label
                        textSize = 10.5f
                        setTextColor(colorTextSecondary)
                    })
                    addView(TextView(activity).apply {
                        text = value
                        textSize = 14f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(valueColor)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(3) }
                    })
                }
            }

            val rateText = if (ccu != null) String.format(Locale.US, "%.2f/h", ccu.consumptionRateHourly) else "--"
            val vmText = if (ccu != null) "${ccu.assignmentsCount} 台" else "--"
            val remainText = ccu?.estimatedHoursRemaining?.let { hrs ->
                if (hrs >= 1.0) String.format(Locale.US, "約%.1f時間", hrs)
                else String.format(Locale.US, "約%.0f分", hrs * 60.0)
            } ?: "待機中"

            metricsRow.addView(makeMetricTile("消費レート", rateText, if (isBurning) colorAmber else colorTextPrimary, 8))
            metricsRow.addView(makeMetricTile("稼働VM", vmText, if (isBurning) colorAmber else colorOnline, 8))
            metricsRow.addView(makeMetricTile("残り目安", remainText, colorTextPrimary, 0))
            heroCard.addView(metricsRow)

            if (ccu != null && ccu.fetchedAtMs > 0L) {
                val fmt = SimpleDateFormat("HH:mm:ss", Locale.JAPAN).format(Date(ccu.fetchedAtMs))
                heroCard.addView(TextView(activity).apply {
                    text = "最終同期: $fmt（AI Pro 特典の月200 CU は90日で失効）"
                    textSize = 10.5f
                    setTextColor(colorTextSecondary)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(10) }
                })
            }
            root.addView(heroCard)

            // Active Runtimes & Stop Control Card
            val runtimeCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    setColor(colorCardDark)
                    cornerRadius = dpf(16f)
                    setStroke(dp(1).coerceAtLeast(1), if (isBurning) colorAmber else colorBorder)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14) }
            }
            runtimeCard.addView(TextView(activity).apply {
                text = "稼働中のランタイム管理"
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(colorTextPrimary)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            })

            if (assignments.isEmpty()) {
                runtimeCard.addView(TextView(activity).apply {
                    text = if (isBurning) {
                        "アクティブなセッションを検出しました。下の「更新」または全停止で解放できます。"
                    } else {
                        "✓ 稼働中のランタイムはありません（CU 消費ゼロ）"
                    }
                    textSize = 12f
                    setTextColor(if (isBurning) colorAmber else colorOnline)
                })
            } else {
                assignments.forEach { vm ->
                    val vmRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(12), dp(10), dp(10), dp(10))
                        background = GradientDrawable().apply {
                            setColor(colorSurface)
                            cornerRadius = dpf(12f)
                            setStroke(dp(1).coerceAtLeast(1), colorBorder)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                    }
                    val vmInfo = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    vmInfo.addView(TextView(activity).apply {
                        text = "${vm.variantLabel} · ${vm.accelerator} (${vm.machineShapeLabel})"
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(colorTextPrimary)
                    })
                    vmInfo.addView(TextView(activity).apply {
                        text = "ID: ${vm.endpoint.takeLast(14)}"
                        textSize = 10.5f
                        setTextColor(colorTextSecondary)
                    })
                    val stopOneBtn = TextView(activity).apply {
                        text = "■ 停止"
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        setPadding(dp(12), dp(7), dp(12), dp(7))
                        background = GradientDrawable().apply {
                            setColor(colorOffline)
                            cornerRadius = dpf(12f)
                        }
                        setOnClickListener {
                            renderContent(snapshot, "${vm.accelerator} ランタイムを停止中…", isLoading = true)
                            activity.lifecycleScope.launch {
                                try {
                                    ColabComputeClient.unassignRuntime(activity, vm.endpoint)
                                    val fresh = ColabComputeClient.fetchDashboardSnapshot(activity)
                                    lastCuSnapshot = fresh
                                    lastCuAutoFetchMs = System.currentTimeMillis()
                                    refreshEngineBar()
                                    renderContent(fresh, "✓ ${vm.accelerator} ランタイムを停止しました", isLoading = false)
                                } catch (e: Exception) {
                                    renderContent(snapshot, "⚠ 停止に失敗しました: ${e.message}", isLoading = false)
                                }
                            }
                        }
                    }
                    vmRow.addView(vmInfo)
                    vmRow.addView(stopOneBtn)
                    runtimeCard.addView(vmRow)
                }

                if (assignments.size >= 2) {
                    runtimeCard.addView(TextView(activity).apply {
                        text = "■ 全ランタイムを一括停止 (${assignments.size}台)"
                        textSize = 12.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        gravity = Gravity.CENTER
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = GradientDrawable().apply {
                            setColor(colorOffline)
                            cornerRadius = dpf(12f)
                        }
                        setOnClickListener {
                            renderContent(snapshot, "全ランタイムを停止中…", isLoading = true)
                            activity.lifecycleScope.launch {
                                try {
                                    val count = ColabComputeClient.unassignAllRuntimes(activity)
                                    val fresh = ColabComputeClient.fetchDashboardSnapshot(activity)
                                    lastCuSnapshot = fresh
                                    lastCuAutoFetchMs = System.currentTimeMillis()
                                    refreshEngineBar()
                                    renderContent(fresh, "✓ ${count}台のランタイムを停止しました", isLoading = false)
                                } catch (e: Exception) {
                                    renderContent(snapshot, "⚠ 一括停止に失敗しました: ${e.message}", isLoading = false)
                                }
                            }
                        }
                    })
                }
            }
            root.addView(runtimeCard)

            // Eligible GPUs / TPUs Section
            val gpus = ccu?.eligibleGpus.orEmpty()
            val tpus = ccu?.eligibleTpus.orEmpty()
            if (gpus.isNotEmpty() || tpus.isNotEmpty()) {
                root.addView(TextView(activity).apply {
                    text = "このアカウントで利用可能なアクセラレータ"
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(colorTextSecondary)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                })
                val chipScroll = HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(16) }
                }
                val chipRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                }
                gpus.forEach { gpu ->
                    chipRow.addView(TextView(activity).apply {
                        text = "GPU $gpu"
                        textSize = 11.5f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        setPadding(dp(11), dp(6), dp(11), dp(6))
                        background = GradientDrawable().apply {
                            setColor(colorSurfaceRaised)
                            cornerRadius = dpf(14f)
                            setStroke(dp(1).coerceAtLeast(1), colorOnline)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(8) }
                    })
                }
                tpus.forEach { tpu ->
                    chipRow.addView(TextView(activity).apply {
                        text = "TPU $tpu"
                        textSize = 11.5f
                        setTextColor(colorTextSecondary)
                        setPadding(dp(11), dp(6), dp(11), dp(6))
                        background = GradientDrawable().apply {
                            setColor(colorSurfaceRaised)
                            cornerRadius = dpf(14f)
                            setStroke(dp(1).coerceAtLeast(1), colorBorder)
                        }
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = dp(8) }
                    })
                }
                chipScroll.addView(chipRow)
                root.addView(chipScroll)
            }

            // Bottom Action Buttons
            val refreshBtn = TextView(activity).apply {
                text = if (isLoading) "最新データを取得中…" else "🔄 最新の残高・稼働状況を取得"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(13), dp(14), dp(13))
                isEnabled = !isLoading
                alpha = if (isLoading) 0.6f else 1f
                background = GradientDrawable().apply {
                    setColor(colorCrimson)
                    cornerRadius = dpf(14f)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                setOnClickListener {
                    renderContent(snapshot, "Google Colab API から最新残高を取得中…", isLoading = true)
                    activity.lifecycleScope.launch {
                        try {
                            val fresh = ColabComputeClient.fetchDashboardSnapshot(activity)
                            lastCuSnapshot = fresh
                            lastCuAutoFetchMs = System.currentTimeMillis()
                            refreshEngineBar()
                            renderContent(fresh, null, isLoading = false)
                        } catch (e: Exception) {
                            renderContent(snapshot, "⚠ 取得に失敗しました: ${e.message}", isLoading = false)
                        }
                    }
                }
            }
            root.addView(refreshBtn)

            root.addView(TextView(activity).apply {
                text = "Google アカウント連携を解除"
                textSize = 12f
                setTextColor(colorTextSecondary)
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(8), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener {
                    ColabComputeClient.disconnect(activity)
                    lastCuSnapshot = null
                    refreshEngineBar()
                    renderContent(null, "Google アカウントの連携を解除しました", isLoading = false)
                }
            })
        }

        // 初期描画（キャッシュがあれば即座に表示しつつ、連携済みなら最新値を自動取得）
        val initialSnapshot = lastCuSnapshot
        renderContent(initialSnapshot, null, isLoading = ColabComputeClient.isConnected(activity) && initialSnapshot == null)
        dialog.setContentView(scroll)
        dialog.show()

        if (ColabComputeClient.isConnected(activity)) {
            activity.lifecycleScope.launch {
                try {
                    val fresh = ColabComputeClient.fetchDashboardSnapshot(activity)
                    lastCuSnapshot = fresh
                    lastCuAutoFetchMs = System.currentTimeMillis()
                    refreshEngineBar()
                    if (dialog.isShowing) {
                        renderContent(fresh, null, isLoading = false)
                    }
                } catch (e: Exception) {
                    if (dialog.isShowing) {
                        renderContent(initialSnapshot, "⚠ 最新値の取得に失敗: ${e.message}", isLoading = false)
                    }
                }
            }
        }
    }

    /** Google Colab 接続設定＆ノートブック起動シート */
    fun showColabSetupSheet() {
        val dialog = BottomSheetDialog(activity)
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(colorSurface)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(28))
        }
        scroll.addView(root)

        root.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#44FFFFFF"))
                cornerRadius = dpf(2f)
            }
        })

        root.addView(TextView(activity).apply {
            text = "Google Colab 連携"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        })

        root.addView(TextView(activity).apply {
            text = "1. 下のボタンで Colab ノートブックを開いて実行（L4 GPU 推奨）\n2. ステップ3に表示された https://xxxx.trycloudflare.com をコピー\n3. 下の欄に貼り付けて「接続テスト」を押せば完了です"
            textSize = 12.5f
            setTextColor(colorTextSecondary)
            setLineSpacing(dpf(3f), 1f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
        })

        // ノートブック起動ボタン
        val openNbBtn = TextView(activity).apply {
            text = "☁ Colab ノートブックを開く（LunarTerminal_Colab_Forge）"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = GradientDrawable().apply {
                setColor(colorCrimson)
                cornerRadius = dpf(14f)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(16)
            }
            setOnClickListener {
                val url = GenerationAgentClient.getColabNotebookUrl(activity)
                runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                }.onFailure {
                    Toast.makeText(activity, "ブラウザを開けませんでした", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(openNbBtn)

        root.addView(makeSectionTitle("Colab 接続URL（trycloudflare.com）"))
        val urlInput = EditText(activity).apply {
            setText(GenerationAgentClient.getColabUrl(activity))
            hint = "https://xxxx.trycloudflare.com"
            setHintTextColor(Color.parseColor("#66FFFFFF"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(colorSurfaceRaised)
                cornerRadius = dpf(12f)
                setStroke(dp(1).coerceAtLeast(1), colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        root.addView(urlInput)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }

        val pasteBtn = TextView(activity).apply {
            text = "クリップボード貼付"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(colorSurfaceRaised)
                cornerRadius = dpf(14f)
                setStroke(dp(1).coerceAtLeast(1), colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
            setOnClickListener {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
                if (clip.isNotBlank()) {
                    urlInput.setText(clip)
                    Toast.makeText(activity, "URLを貼り付けました", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(activity, "クリップボードが空です", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val saveTestBtn = TextView(activity).apply {
            text = "保存して接続テスト"
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(colorCrimson)
                cornerRadius = dpf(14f)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                val entered = urlInput.text?.toString()?.trim().orEmpty()
                GenerationAgentClient.setColabUrl(activity, entered)
                GenerationAgentClient.setEngineMode(activity, true)
                dialog.dismiss()
                refreshState()
                probeActiveEngine(showToast = true)
            }
        }

        btnRow.addView(pasteBtn)
        btnRow.addView(saveTestBtn)
        root.addView(btnRow)

        dialog.setContentView(scroll)
        dialog.show()
    }

    private fun makeSectionTitle(title: String): TextView {
        return TextView(activity).apply {
            text = title
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colorTextSecondary)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
    }

    private fun makeChip(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(activity).apply {
            text = label
            textSize = 12.5f
            setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (active) Color.WHITE else colorTextSecondary)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(if (active) colorCrimson else colorSurfaceRaised)
                cornerRadius = dpf(16f)
                setStroke(dp(1).coerceAtLeast(1), if (active) colorCrimson else colorBorder)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeHorizontalChipRow(
        items: List<Pair<String, Boolean>>,
        onSelect: (Int) -> Unit
    ): HorizontalScrollView {
        val hsv = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(14)
            }
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        items.forEachIndexed { index, (label, active) ->
            row.addView(makeChip(label, active) { onSelect(index) })
        }
        hsv.addView(row)
        return hsv
    }
}
