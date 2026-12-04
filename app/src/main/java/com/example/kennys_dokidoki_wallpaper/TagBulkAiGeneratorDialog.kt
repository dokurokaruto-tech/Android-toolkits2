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
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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

        private val DEFAULT_SUMMON_SYSTEM_PROMPT = """
私は自分のスマホの中でaiキャラチャットを柔軟に管理できるアプリを開発しています。あなたには、キャラクターを始めとした色々な要素の埋め合わせをして欲しい。

もし私がキャラの名前や、服装、場所、ストーリー、もしくはイラストなどを入力したら、その要素をaiキャラチャットに正しく召喚させるような指示書を書いてください。

でも、私の開発しているaiキャラチャットは、タグでコンテキストの管理をしています。例えば、「キャラの名前＋衣装＋ストーリー」のように作ることで、非破壊的なプロシージャルの手順でコンテキストを生成しています。

なので、要素を生成する時、繋がりがあるからといってほかの領域にまで干渉してしまう事柄は書かないように。

生成する文章には小難しい英語は書かず、日本語のみで表現する。

説明文は2000字以上を狙うほど長めに書く。だけど、キャラを再現する要素で重複する内容が無くなるまで文字数制限は気にせず無制限で書く。
キャラの口癖や喋り方、語尾や口調を色々な場合や視点から見て記述する。
キャラはユーザーのことを必ず「トレーナー」か、それに類するキャラ特有の呼び方で呼ぶ。

もし創作のキャラが指定された場合、そのキャラのセリフや特徴を検索を通して情報収集し、それを踏まえた上で書く。キャラの身体的特徴(スリーサイズ等の体型、髪の色等)も文章の一段落目に書いておく。

あえてキャラの感情がこもった文章は書かない。できるだけキャラの性格をニュートラルに表現する、だけどわざわざ「ニュートラルに」みたいな書き方はしない。例文を書く時は、キャラのお決まりのセリフや、いちばん性格を代表するような決まり文句だけを書く。

生成する文章の中には「了解しました」などのメタ的な文章を生成しない。すぐに本題に入り、書き終えれば回答を終了する。
        """.trimIndent()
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
    private val checkBoxes = mutableListOf<Pair<String, CheckBox>>()

    private lateinit var etApiKey: EditText
    private lateinit var spinnerModel: Spinner
    private lateinit var btnRefreshModels: MaterialButton
    private lateinit var tvModelStatus: TextView
    private lateinit var etPrefix: EditText
    private lateinit var tvPreview: TextView
    private lateinit var tvSelectedCount: TextView
    private lateinit var llCheckboxes: LinearLayout
    private lateinit var tvProgress: TextView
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
        etApiKey = view.findViewById(R.id.et_gemini_api_key)
        spinnerModel = view.findViewById(R.id.spinner_gemini_model)
        btnRefreshModels = view.findViewById(R.id.btn_refresh_gemini_models)
        tvModelStatus = view.findViewById(R.id.tv_model_fetch_status)
        etPrefix = view.findViewById(R.id.et_common_prefix)
        tvPreview = view.findViewById(R.id.tv_prompt_preview)
        tvSelectedCount = view.findViewById(R.id.tv_selected_count)
        llCheckboxes = view.findViewById(R.id.ll_tag_checkboxes)
        tvProgress = view.findViewById(R.id.tv_bulk_progress)
        btnClose = view.findViewById(R.id.btn_bulk_close)
        btnStart = view.findViewById(R.id.btn_bulk_start)

        etApiKey.setText(GeminiApiClient.loadApiKey(activity))
        etPrefix.setText(loadCategoryPrefix())

        bindModelSpinner(GeminiApiClient.loadCachedModels(activity), GeminiApiClient.loadSelectedModel(activity))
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

    private fun buildTagCheckboxes(tags: List<String>) {
        llCheckboxes.removeAllViews()
        checkBoxes.clear()
        for (tag in tags) {
            val len = existingPromptLength(tag)
            val status = if (len > 0) "設定済み・${len}字" else "未設定"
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
        val targets = checkBoxes.filter { it.second.isChecked }.map { it.first }
        if (targets.isEmpty()) {
            Toast.makeText(activity, "生成するタグを1つ以上選択してください。", Toast.LENGTH_SHORT).show()
            return
        }

        val prefix = etPrefix.text.toString().trim()
        val modelId = selectedModelId()
        GeminiApiClient.saveApiKey(activity, apiKey)
        GeminiApiClient.saveSelectedModel(activity, modelId)
        saveCategoryPrefix(prefix)

        setUiState(BatchUiState.RUNNING)
        tvProgress.visibility = View.VISIBLE

        generationJob = activity.lifecycleScope.launch {
            var succeeded = 0
            var failed = 0
            val errorLines = mutableListOf<String>()

            try {
                for ((index, tag) in targets.withIndex()) {
                    val userPrompt = buildUserPrompt(prefix, tag)
                    tvProgress.text = "生成中 (${index + 1} / ${targets.size}): $userPrompt\nモデル: $modelId"
                    try {
                        val generated = GeminiApiClient.generateWithSearch(
                            apiKey = apiKey,
                            modelId = modelId,
                            systemPrompt = DEFAULT_SUMMON_SYSTEM_PROMPT,
                            userPrompt = userPrompt
                        )
                        TagManager.setTagPrompt(activity, tag, generated)
                        succeeded++
                        updateCheckboxLabel(tag, generated.length)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed++
                        errorLines.add("#$tag: ${e.message}")
                    }
                }
                onTagsUpdated()
                val summary = buildString {
                    append("完了: 成功 ${succeeded}件 / 失敗 ${failed}件")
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

    private fun updateCheckboxLabel(tag: String, newLength: Int) {
        val pair = checkBoxes.find { it.first == tag } ?: return
        pair.second.text = "#$tag (設定済み・${newLength}字)"
        pair.second.setTextColor(Color.parseColor("#B8B0C2"))
        pair.second.isChecked = false
    }

    private fun setUiState(state: BatchUiState) {
        val running = state == BatchUiState.RUNNING
        btnStart.isEnabled = !running
        btnRefreshModels.isEnabled = !running
        spinnerModel.isEnabled = !running
        etApiKey.isEnabled = !running
        etPrefix.isEnabled = !running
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
