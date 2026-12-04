package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * タグカテゴリー単位で Gemini API (Google検索ON / Effort LOW) を用いて
 * AI召喚用文章を選択的に一括生成するダイアログ。
 */
internal class TagBulkAiGeneratorDialog(
    private val activity: AppCompatActivity,
    private val categoryName: String,
    private val onTagsUpdated: () -> Unit
) {

    companion object {
        private const val PREFS_NAME = "tag_bulk_ai_prefs"
        private const val KEY_PREFIX_BASE = "category_prefix_"
        private const val MAX_DISPLAYED_SOURCES = 4
    }

    private enum class ModelFetchMode {
        AUTO,
        MANUAL
    }

    private enum class BatchUiState {
        IDLE,
        RUNNING
    }

    private var dialog: AppCompatDialog? = null
    private var generationJob: Job? = null
    private var models: List<GeminiModelInfo> = emptyList()
    private var presets: List<BulkPromptPreset> = emptyList()
    private val checkBoxes = mutableListOf<Pair<String, CheckBox>>()

    private lateinit var tvPolicy: TextView
    private lateinit var llTopStatusCard: LinearLayout
    private lateinit var switchGoogleSearch: SwitchMaterial
    private lateinit var etApiKey: EditText
    private lateinit var spinnerModel: Spinner
    private lateinit var btnRefreshModels: MaterialButton
    private lateinit var tvModelStatus: TextView
    private lateinit var etVariantName: EditText
    private lateinit var btnFillVariantTemplate: MaterialButton
    private lateinit var etPrefix: EditText
    private lateinit var tvPreview: TextView
    private lateinit var spinnerPreset: Spinner
    private lateinit var btnSavePreset: MaterialButton
    private lateinit var btnAddPreset: MaterialButton
    private lateinit var btnRenamePreset: MaterialButton
    private lateinit var btnDeletePreset: MaterialButton
    private lateinit var etSystemPrompt: EditText
    private lateinit var tvSelectedCount: TextView
    private lateinit var llCheckboxes: LinearLayout
    private lateinit var tvProgress: TextView
    private lateinit var tvSearchHeader: TextView
    private lateinit var tvSearchLog: TextView
    private lateinit var btnClose: MaterialButton
    private lateinit var btnStart: MaterialButton

    fun show() {
        val category = TagManager.categories.find { it.name == categoryName }
        val tags = category?.tags?.toList().orEmpty()
        if (tags.isEmpty()) {
            Toast.makeText(activity, "カテゴリー『$categoryName』にタグがありません。", Toast.LENGTH_SHORT).show()
            return
        }

        val (_, view) = Md3PopupDialog.inflate(activity, R.layout.dialog_tag_bulk_ai)
        bindViews(view, tags)
        val popup = Md3PopupDialog.show(activity, view)
        dialog = popup
        popup.setOnDismissListener {
            generationJob?.cancel()
            generationJob = null
        }

        // ダイアログを開いたらまず最新のモデル一覧を取得する
        if (etApiKey.text.toString().trim().isNotEmpty()) {
            refreshModelsFromApi(ModelFetchMode.AUTO)
        } else {
            tvModelStatus.text = "APIキーを入力して「更新」を押すとモデル一覧を取得します。"
        }
    }

    private fun bindViews(view: View, tags: List<String>) {
        view.findViewById<TextView>(R.id.tv_bulk_ai_title).text = "AI召喚用文章を一括生成（$categoryName）"
        tvPolicy = view.findViewById(R.id.tv_bulk_ai_policy)
        llTopStatusCard = view.findViewById(R.id.ll_top_status_card)
        switchGoogleSearch = view.findViewById(R.id.switch_google_search)
        etApiKey = view.findViewById(R.id.et_gemini_api_key)
        spinnerModel = view.findViewById(R.id.spinner_gemini_model)
        btnRefreshModels = view.findViewById(R.id.btn_refresh_gemini_models)
        tvModelStatus = view.findViewById(R.id.tv_model_fetch_status)
        etVariantName = view.findViewById(R.id.et_variant_name)
        btnFillVariantTemplate = view.findViewById(R.id.btn_fill_variant_template)
        etPrefix = view.findViewById(R.id.et_common_prefix)
        tvPreview = view.findViewById(R.id.tv_prompt_preview)
        spinnerPreset = view.findViewById(R.id.spinner_prompt_preset)
        btnSavePreset = view.findViewById(R.id.btn_save_prompt_preset)
        btnAddPreset = view.findViewById(R.id.btn_add_prompt_preset)
        btnRenamePreset = view.findViewById(R.id.btn_rename_prompt_preset)
        btnDeletePreset = view.findViewById(R.id.btn_delete_prompt_preset)
        etSystemPrompt = view.findViewById(R.id.et_system_prompt)
        tvSelectedCount = view.findViewById(R.id.tv_selected_count)
        llCheckboxes = view.findViewById(R.id.ll_tag_checkboxes)
        tvProgress = view.findViewById(R.id.tv_bulk_progress)
        tvSearchHeader = view.findViewById(R.id.tv_search_evidence_header)
        tvSearchLog = view.findViewById(R.id.tv_search_evidence_log)
        btnClose = view.findViewById(R.id.btn_bulk_close)
        btnStart = view.findViewById(R.id.btn_bulk_start)

        etApiKey.setText(GeminiApiClient.loadApiKey(activity))
        etVariantName.setText(TagBulkPromptStore.loadLastVariantName(activity))
        etPrefix.setText(loadCategoryPrefix())

        val initialSearchMode = TagBulkPromptStore.loadSearchMode(activity)
        switchGoogleSearch.isChecked = initialSearchMode == GoogleSearchMode.ENABLED_FORCE
        updatePolicySubtitle(initialSearchMode)
        switchGoogleSearch.setOnCheckedChangeListener { _, isChecked ->
            val mode = if (isChecked) GoogleSearchMode.ENABLED_FORCE else GoogleSearchMode.DISABLED
            TagBulkPromptStore.saveSearchMode(activity, mode)
            updatePolicySubtitle(mode)
        }

        bindModelSpinner(GeminiApiClient.loadCachedModels(activity), GeminiApiClient.loadSelectedModel(activity))
        bindPromptPresets(TagBulkPromptStore.loadPresets(activity), TagBulkPromptStore.loadSelectedPresetId(activity))
        buildTagCheckboxes(tags)
        updateSelectionUi(tags)

        btnRefreshModels.setOnClickListener {
            val key = etApiKey.text.toString().trim()
            if (key.isEmpty()) {
                Toast.makeText(activity, "先に Gemini API キーを入力してください。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            GeminiApiClient.saveApiKey(activity, key)
            refreshModelsFromApi(ModelFetchMode.MANUAL)
        }

        btnFillVariantTemplate.setOnClickListener {
            val dateLabel = SimpleDateFormat("M月d日", Locale.JAPAN).format(Date())
            val shortModel = selectedModelId().removePrefix("gemini-")
            etVariantName.setText("${dateLabel}に${shortModel}で作った文章")
        }

        wirePresetButtons()

        etPrefix.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                updatePreview(tags)
            }
        })

        view.findViewById<MaterialButton>(R.id.btn_select_empty_only).setOnClickListener {
            checkBoxes.forEach { (tag, cb) ->
                cb.isChecked = existingPromptLength(tag) == 0
            }
            updateSelectionUi(tags)
        }
        view.findViewById<MaterialButton>(R.id.btn_select_all_tags).setOnClickListener {
            checkBoxes.forEach { (_, cb) -> cb.isChecked = true }
            updateSelectionUi(tags)
        }
        view.findViewById<MaterialButton>(R.id.btn_clear_all_tags).setOnClickListener {
            checkBoxes.forEach { (_, cb) -> cb.isChecked = false }
            updateSelectionUi(tags)
        }

        btnClose.setOnClickListener {
            if (generationJob?.isActive == true) {
                generationJob?.cancel()
                tvProgress.text = "生成を中止しました（生成済み分は保存済み）。"
                setUiState(BatchUiState.IDLE)
                return@setOnClickListener
            }
            dialog?.dismiss()
        }

        btnStart.setOnClickListener {
            startGeneration(tags)
        }
    }

    private fun wirePresetButtons() {
        btnSavePreset.setOnClickListener {
            val current = currentPreset() ?: return@setOnClickListener
            val text = etSystemPrompt.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(activity, "プロンプトが空です。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val updated = TagBulkPromptStore.updatePreset(activity, current.id, current.name, text)
            bindPromptPresets(updated, current.id)
            Toast.makeText(activity, "『${current.name}』を上書き保存しました。", Toast.LENGTH_SHORT).show()
        }

        btnAddPreset.setOnClickListener {
            val text = etSystemPrompt.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(activity, "保存するプロンプトを入力してください。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val input = EditText(activity).apply {
                hint = "プリセット名（例: 衣装用指示書）"
            }
            AlertDialog.Builder(activity)
                .setTitle("新規プロンプトプリセット")
                .setView(input)
                .setPositiveButton("作成") { _, _ ->
                    val name = input.text.toString().trim()
                    val created = TagBulkPromptStore.addPreset(activity, name, text)
                    bindPromptPresets(TagBulkPromptStore.loadPresets(activity), created.id)
                    Toast.makeText(activity, "『${created.name}』を追加しました。", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        btnRenamePreset.setOnClickListener {
            val current = currentPreset() ?: return@setOnClickListener
            val input = EditText(activity).apply { setText(current.name) }
            AlertDialog.Builder(activity)
                .setTitle("プリセット名の変更")
                .setView(input)
                .setPositiveButton("保存") { _, _ ->
                    val newName = input.text.toString().trim()
                    if (newName.isEmpty()) {
                        return@setPositiveButton
                    }
                    val updated = TagBulkPromptStore.updatePreset(
                        activity,
                        current.id,
                        newName,
                        etSystemPrompt.text.toString()
                    )
                    bindPromptPresets(updated, current.id)
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        btnDeletePreset.setOnClickListener {
            val current = currentPreset() ?: return@setOnClickListener
            AlertDialog.Builder(activity)
                .setTitle("プリセットを削除")
                .setMessage("『${current.name}』を削除しますか？")
                .setPositiveButton("削除") { _, _ ->
                    val updated = TagBulkPromptStore.deletePreset(activity, current.id)
                    bindPromptPresets(updated, updated.first().id)
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }
    }

    private fun bindPromptPresets(list: List<BulkPromptPreset>, targetId: String) {
        presets = list
        val names = list.map { it.name }
        val adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, names).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerPreset.adapter = adapter
        val idx = list.indexOfFirst { it.id == targetId }.coerceAtLeast(0)
        if (list.isNotEmpty()) {
            spinnerPreset.setSelection(idx)
            etSystemPrompt.setText(list[idx].prompt)
        }
        spinnerPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = presets.getOrNull(position) ?: return
                TagBulkPromptStore.saveSelectedPresetId(activity, chosen.id)
                etSystemPrompt.setText(chosen.prompt)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun currentPreset(): BulkPromptPreset? =
        presets.getOrNull(spinnerPreset.selectedItemPosition) ?: presets.firstOrNull()

    private fun buildTagCheckboxes(tags: List<String>) {
        llCheckboxes.removeAllViews()
        checkBoxes.clear()
        for (tag in tags) {
            val variants = TagManager.getTagPromptVariants(tag)
            val len = existingPromptLength(tag)
            val status = when {
                variants.size >= 2 -> "${variants.size}通り・${len}字"
                len > 0 -> "設定済み・${len}字"
                else -> "未設定"
            }
            val cb = CheckBox(activity).apply {
                text = "#$tag ($status)"
                setTextColor(if (len > 0) Color.parseColor("#B8B0C2") else Color.parseColor("#E6E1E5"))
                textSize = 13f
                isChecked = false
                setOnCheckedChangeListener { _, _ -> updateSelectionUi(tags) }
            }
            llCheckboxes.addView(cb)
            checkBoxes.add(tag to cb)
        }
    }

    private fun bindModelSpinner(list: List<GeminiModelInfo>, targetModelId: String) {
        models = list
        val labels = list.map { it.label() }
        val adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerModel.adapter = adapter
        val idx = list.indexOfFirst { it.id == targetModelId }
            .takeIf { it >= 0 }
            ?: list.indexOfFirst { it.id == GeminiApiClient.DEFAULT_MODEL_ID }.coerceAtLeast(0)
        if (list.isNotEmpty()) {
            spinnerModel.setSelection(idx)
        }
        spinnerModel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val chosen = models.getOrNull(position) ?: return
                GeminiApiClient.saveSelectedModel(activity, chosen.id)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun refreshModelsFromApi(mode: ModelFetchMode) {
        val apiKey = etApiKey.text.toString().trim()
        if (apiKey.isEmpty()) {
            return
        }
        btnRefreshModels.isEnabled = false
        tvModelStatus.text = "モデル一覧を取得中..."
        activity.lifecycleScope.launch {
            try {
                val currentModel = selectedModelId()
                val fetched = GeminiApiClient.fetchModels(activity, apiKey)
                bindModelSpinner(fetched, currentModel)
                tvModelStatus.text = "モデル一覧を更新しました（${fetched.size}件）"
            } catch (e: Exception) {
                tvModelStatus.text = if (mode == ModelFetchMode.AUTO) {
                    "キャッシュ表示中（モデル更新失敗: ${e.message}）"
                } else {
                    "更新失敗: ${e.message}"
                }
            } finally {
                btnRefreshModels.isEnabled = true
            }
        }
    }

    private fun startGeneration(allTags: List<String>) {
        if (generationJob?.isActive == true) {
            return
        }
        val apiKey = etApiKey.text.toString().trim()
        if (apiKey.isEmpty()) {
            Toast.makeText(activity, "Gemini API キーを入力してください。", Toast.LENGTH_SHORT).show()
            return
        }
        val systemPrompt = etSystemPrompt.text.toString().trim()
        if (systemPrompt.isEmpty()) {
            Toast.makeText(activity, "指示プロンプトを入力してください。", Toast.LENGTH_SHORT).show()
            return
        }
        val targets = checkBoxes.filter { it.second.isChecked }.map { it.first }
        if (targets.isEmpty()) {
            Toast.makeText(activity, "生成するタグを1つ以上選択してください。", Toast.LENGTH_SHORT).show()
            return
        }

        val prefix = etPrefix.text.toString().trim()
        val variantName = etVariantName.text.toString().trim()
        val modelId = selectedModelId()
        val searchMode = currentSearchMode()
        GeminiApiClient.saveApiKey(activity, apiKey)
        GeminiApiClient.saveSelectedModel(activity, modelId)
        TagBulkPromptStore.saveLastVariantName(activity, variantName)
        TagBulkPromptStore.saveSearchMode(activity, searchMode)
        saveCategoryPrefix(prefix)

        setUiState(BatchUiState.RUNNING)
        llTopStatusCard.visibility = View.VISIBLE
        val searchLogBuilder = StringBuilder()
        tvSearchLog.text = if (searchMode == GoogleSearchMode.ENABLED_FORCE) {
            "Google検索の実行結果を待機中..."
        } else {
            "Google検索OFFで生成中..."
        }

        generationJob = activity.lifecycleScope.launch {
            var succeeded = 0
            var failed = 0
            var searchUsedCount = 0
            val errorLines = mutableListOf<String>()

            try {
                for ((index, tag) in targets.withIndex()) {
                    val userPrompt = buildUserPrompt(prefix, tag)
                    tvProgress.text = "生成中 (${index + 1} / ${targets.size}): $userPrompt（$modelId）"
                    try {
                        val result = GeminiApiClient.generateWithSearch(
                            apiKey = apiKey,
                            modelId = modelId,
                            systemPrompt = systemPrompt,
                            userPrompt = userPrompt,
                            searchMode = searchMode
                        )
                        TagManager.upsertTagPromptVariant(activity, tag, variantName, result.text)
                        succeeded++
                        if (result.usedGoogleSearch) {
                            searchUsedCount++
                        }
                        appendSearchLog(searchLogBuilder, tag, variantName, result)
                        tvSearchLog.text = searchLogBuilder.toString().trim()
                        updateCheckboxLabel(tag)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed++
                        errorLines.add("#$tag: ${e.message}")
                        searchLogBuilder.append("#$tag → ❌ 失敗: ${e.message}\n\n")
                        tvSearchLog.text = searchLogBuilder.toString().trim()
                    }
                }
                onTagsUpdated()
                val summary = buildString {
                    if (searchMode == GoogleSearchMode.ENABLED_FORCE) {
                        append("完了: 成功 ${succeeded}件 / 失敗 ${failed}件（Google検索実行 ${searchUsedCount}/${succeeded}件）")
                    } else {
                        append("完了: 成功 ${succeeded}件 / 失敗 ${failed}件（Google検索OFF）")
                    }
                    if (errorLines.isNotEmpty()) {
                        append("\n")
                        append(errorLines.take(3).joinToString("\n"))
                    }
                }
                tvProgress.text = summary
                Toast.makeText(activity, "生成完了（成功 ${succeeded}件 / 失敗 ${failed}件）", Toast.LENGTH_SHORT).show()
            } catch (_: CancellationException) {
                onTagsUpdated()
            } finally {
                setUiState(BatchUiState.IDLE)
                updateSelectionUi(allTags)
            }
        }
    }

    private fun appendSearchLog(
        sb: StringBuilder,
        tag: String,
        variantName: String,
        result: GeminiGenerateResult
    ) {
        val savedAs = variantName.ifBlank { TagVariantPolicy.ORIGINAL_NAME }
        sb.append("#$tag → 「$savedAs」 (${result.text.length}字)\n")
        if (!result.searchRequested) {
            sb.append("  ⚪ Google検索OFF（モデル内部知識で生成）\n\n")
            return
        }
        if (result.usedGoogleSearch) {
            val retryNote = if (result.retriedForSearch) "・再試行で実行" else ""
            sb.append("  ✅ Google検索実行済み（クエリ${result.searchQueries.size}件 / 参照${result.sources.size}件$retryNote）\n")
            for (query in result.searchQueries) {
                sb.append("  🔎 $query\n")
            }
            for (src in result.sources.take(MAX_DISPLAYED_SOURCES)) {
                sb.append("  🌐 ${src.title}\n")
            }
        } else {
            sb.append("  ⚠️ 再試行後も検索クエリなし（モデル側が検索を省略）\n")
        }
        sb.append("\n")
    }

    private fun currentSearchMode(): GoogleSearchMode =
        if (switchGoogleSearch.isChecked) GoogleSearchMode.ENABLED_FORCE else GoogleSearchMode.DISABLED

    private fun updatePolicySubtitle(mode: GoogleSearchMode) {
        val searchLabel = if (mode == GoogleSearchMode.ENABLED_FORCE) "強制ON" else "OFF"
        tvPolicy.text = "Gemini API / Effort: LOW / Google検索: $searchLabel"
    }

    private fun updateCheckboxLabel(tag: String) {
        val pair = checkBoxes.find { it.first == tag } ?: return
        val variants = TagManager.getTagPromptVariants(tag)
        val len = existingPromptLength(tag)
        val status = if (variants.size >= 2) "${variants.size}通り・${len}字" else "設定済み・${len}字"
        pair.second.text = "#$tag ($status)"
        pair.second.setTextColor(Color.parseColor("#B8B0C2"))
        pair.second.isChecked = false
    }

    private fun setUiState(state: BatchUiState) {
        val running = state == BatchUiState.RUNNING
        btnStart.isEnabled = !running
        btnRefreshModels.isEnabled = !running
        spinnerModel.isEnabled = !running
        switchGoogleSearch.isEnabled = !running
        etApiKey.isEnabled = !running
        etVariantName.isEnabled = !running
        btnFillVariantTemplate.isEnabled = !running
        etPrefix.isEnabled = !running
        spinnerPreset.isEnabled = !running
        btnSavePreset.isEnabled = !running
        btnAddPreset.isEnabled = !running
        btnRenamePreset.isEnabled = !running
        btnDeletePreset.isEnabled = !running
        etSystemPrompt.isEnabled = !running
        checkBoxes.forEach { (_, cb) -> cb.isEnabled = !running }
        btnClose.text = if (running) "中止" else "閉じる"
    }

    private fun updateSelectionUi(tags: List<String>) {
        val count = checkBoxes.count { it.second.isChecked }
        tvSelectedCount.text = "生成対象タグ (${count}件選択 / 全${tags.size}件)"
        btnStart.text = if (count > 0) "選択タグを生成 (${count}件)" else "選択タグを生成"
        updatePreview(tags)
    }

    private fun updatePreview(tags: List<String>) {
        val sampleTag = checkBoxes.firstOrNull { it.second.isChecked }?.first
            ?: tags.firstOrNull()
            ?: return
        val prefix = etPrefix.text.toString().trim()
        tvPreview.text = "送信例: 「${buildUserPrompt(prefix, sampleTag)}」"
    }

    private fun buildUserPrompt(prefix: String, tag: String): String {
        if (prefix.isBlank()) {
            return tag
        }
        return "$prefix $tag"
    }

    private fun selectedModelId(): String {
        val pos = spinnerModel.selectedItemPosition
        return models.getOrNull(pos)?.id ?: GeminiApiClient.loadSelectedModel(activity)
    }

    private fun existingPromptLength(tag: String): Int {
        val variants = TagManager.getTagPromptVariants(tag)
        val defaultName = TagVariantPolicy.defaultVariantName(variants)
        return variants.find { it.name == defaultName }?.text?.trim()?.length ?: 0
    }

    private fun loadCategoryPrefix(): String {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_PREFIX_BASE + categoryName, "")?.trim().orEmpty()
    }

    private fun saveCategoryPrefix(prefix: String) {
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_PREFIX_BASE + categoryName, prefix).apply()
    }
}
