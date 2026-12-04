package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class BulkPromptPreset(
    val id: String,
    val name: String,
    val prompt: String
)

/**
 * AI召喚用文章の一括生成で使うシステムプロンプトのプリセットを永続化するストア。
 */
internal object TagBulkPromptStore {

    private const val PREFS_NAME = "tag_bulk_ai_prefs"
    private const val KEY_PRESETS = "bulk_prompt_presets_json"
    private const val KEY_SELECTED_ID = "bulk_prompt_selected_id"
    private const val KEY_LAST_VARIANT_NAME = "bulk_last_variant_name"
    private const val KEY_GOOGLE_SEARCH_ENABLED = "bulk_google_search_enabled"
    private const val DEFAULT_PRESET_ID = "default_ai_summon_v1"
    private const val DEFAULT_PRESET_NAME = "デフォルト（AI召喚指示書）"

    val DEFAULT_SYSTEM_PROMPT = """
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

    fun loadPresets(context: Context): List<BulkPromptPreset> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_PRESETS, null)
        if (raw.isNullOrBlank()) {
            val initial = listOf(defaultPreset())
            savePresets(context, initial)
            return initial
        }
        val parsed = parsePresets(raw)
        if (parsed.isEmpty()) {
            val initial = listOf(defaultPreset())
            savePresets(context, initial)
            return initial
        }
        return parsed
    }

    fun loadSelectedPresetId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SELECTED_ID, DEFAULT_PRESET_ID)?.trim().orEmpty()
            .ifBlank { DEFAULT_PRESET_ID }
    }

    fun saveSelectedPresetId(context: Context, presetId: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SELECTED_ID, presetId)
            .apply()
    }

    fun addPreset(context: Context, name: String, prompt: String): BulkPromptPreset {
        val list = loadPresets(context).toMutableList()
        val created = BulkPromptPreset(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "プリセット ${list.size + 1}" },
            prompt = prompt.trim()
        )
        list.add(created)
        savePresets(context, list)
        saveSelectedPresetId(context, created.id)
        return created
    }

    fun updatePreset(context: Context, presetId: String, name: String, prompt: String): List<BulkPromptPreset> {
        val list = loadPresets(context).map { preset ->
            if (preset.id == presetId) {
                preset.copy(
                    name = name.trim().ifBlank { preset.name },
                    prompt = prompt.trim()
                )
            } else {
                preset
            }
        }
        savePresets(context, list)
        return list
    }

    fun deletePreset(context: Context, presetId: String): List<BulkPromptPreset> {
        val remaining = loadPresets(context).filterNot { it.id == presetId }
        val finalList = if (remaining.isEmpty()) listOf(defaultPreset()) else remaining
        savePresets(context, finalList)
        saveSelectedPresetId(context, finalList.first().id)
        return finalList
    }

    fun loadLastVariantName(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_VARIANT_NAME, "")?.trim().orEmpty()
    }

    fun saveLastVariantName(context: Context, name: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_VARIANT_NAME, name.trim())
            .apply()
    }

    fun loadSearchMode(context: Context): GoogleSearchMode {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(KEY_GOOGLE_SEARCH_ENABLED, true)
        return if (enabled) GoogleSearchMode.ENABLED_FORCE else GoogleSearchMode.DISABLED
    }

    fun saveSearchMode(context: Context, mode: GoogleSearchMode) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_GOOGLE_SEARCH_ENABLED, mode == GoogleSearchMode.ENABLED_FORCE)
            .apply()
    }

    private fun defaultPreset(): BulkPromptPreset = BulkPromptPreset(
        id = DEFAULT_PRESET_ID,
        name = DEFAULT_PRESET_NAME,
        prompt = DEFAULT_SYSTEM_PROMPT
    )

    private fun savePresets(context: Context, presets: List<BulkPromptPreset>) {
        val arr = JSONArray()
        for (p in presets) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("prompt", p.prompt)
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESETS, arr.toString())
            .apply()
    }

    private fun parsePresets(raw: String): List<BulkPromptPreset> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val list = ArrayList<BulkPromptPreset>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val name = obj.optString("name").trim()
            val prompt = obj.optString("prompt")
            if (id.isNotEmpty() && name.isNotEmpty()) {
                list.add(BulkPromptPreset(id = id, name = name, prompt = prompt))
            }
        }
        return list
    }
}
