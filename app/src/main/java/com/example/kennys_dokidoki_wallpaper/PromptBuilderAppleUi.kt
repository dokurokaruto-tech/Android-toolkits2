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

    private var enginePcBtn: TextView? = null
    private var engineColabBtn: TextView? = null
    private var statusDotView: View? = null
    private var statusLabelView: TextView? = null
    private var colabConfigBtn: TextView? = null
    private var categoryPillsRow: LinearLayout? = null
    private var studioMiniPill: TextView? = null

    private var lastEngineReachable: Boolean? = null

    fun attach() {
        styleExistingChrome()
        buildEngineBar()
        buildCategoryPillsBar()
        buildMiniStudioPill()
        refreshState()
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

        // Colab 設定 / 起動ピルボタン
        val cfgBtn = TextView(activity).apply {
            text = "Colab接続"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(6), dp(12), dp(6))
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
