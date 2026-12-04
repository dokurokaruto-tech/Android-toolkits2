package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class GeminiModelInfo(
    val id: String,
    val displayName: String
) {
    fun label(): String = if (displayName.isNotBlank() && displayName != id) {
        "$displayName ($id)"
    } else {
        id
    }
}

data class GeminiGroundingSource(
    val title: String,
    val uri: String
)

enum class GoogleSearchMode {
    ENABLED_FORCE,
    DISABLED
}

data class GeminiGenerateResult(
    val text: String,
    val searchQueries: List<String>,
    val sources: List<GeminiGroundingSource>,
    val searchRequested: Boolean,
    val retriedForSearch: Boolean = false
) {
    val usedGoogleSearch: Boolean
        get() = searchQueries.isNotEmpty() || sources.isNotEmpty()
}

/**
 * Gemini Developer API (v1beta) のモデル一覧取得および generateContent 呼び出しを担うドライバ層。
 */
internal object GeminiApiClient {

    const val DEFAULT_MODEL_ID = "gemini-4-hydrogen"
    private const val DEFAULT_MODEL_DISPLAY = "Gemini 4 Hydrogen"
    private const val THINKING_LEVEL_LOW = "LOW"
    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    private const val PREFS_NAME = "settings"
    private const val KEY_API_KEY = "gemini_api_key"
    private const val KEY_SELECTED_MODEL = "gemini_bulk_tag_model"
    private const val KEY_MODELS_CACHE = "gemini_models_cache_json"
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 180_000

    private const val FORCE_SEARCH_SYSTEM_DIRECTIVE =
        "【必須ツール実行ルール】回答を書き始める前に、必ず google_search ツールを最低1回以上実行して、" +
            "対象の公式情報・プロフィール・外見・口調・代表セリフ等をWeb検索で確認すること。" +
            "内部知識だけで回答することは禁止する。検索結果を確認した上で本題のみを出力すること。"

    fun loadApiKey(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
    }

    fun saveApiKey(context: Context, apiKey: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_API_KEY, apiKey.trim()).apply()
    }

    fun loadSelectedModel(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SELECTED_MODEL, DEFAULT_MODEL_ID)?.trim()
            ?.ifBlank { DEFAULT_MODEL_ID }
            ?: DEFAULT_MODEL_ID
    }

    fun saveSelectedModel(context: Context, modelId: String) {
        val cleaned = modelId.trim().removePrefix("models/")
        if (cleaned.isEmpty()) {
            return
        }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SELECTED_MODEL, cleaned).apply()
    }

    fun loadCachedModels(context: Context): List<GeminiModelInfo> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_MODELS_CACHE, null)
        val parsed = if (raw.isNullOrBlank()) emptyList() else parseModelsResponse(raw)
        return ensureDefaultModelPresent(parsed)
    }

    suspend fun fetchModels(context: Context, apiKey: String): List<GeminiModelInfo> =
        withContext(Dispatchers.IO) {
            val trimmedKey = apiKey.trim()
            if (trimmedKey.isEmpty()) {
                throw IOException("Gemini API キーを入力してください。")
            }
            val url = "$BASE_URL/models?pageSize=200"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = 30_000
                setRequestProperty("x-goog-api-key", trimmedKey)
                setRequestProperty("Accept", "application/json")
            }
            val body = try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    throw IOException("モデル一覧取得エラー (HTTP $code): ${extractErrorMessage(text)}")
                }
                text
            } finally {
                conn.disconnect()
            }

            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MODELS_CACHE, body)
                .apply()

            ensureDefaultModelPresent(parseModelsResponse(body))
        }

    /**
     * Thinking effort=LOW でテキストと検索証跡を生成する。
     * searchMode が ENABLED_FORCE の場合は Google 検索を必須指示し、未実行なら1回自動再試行する。
     */
    suspend fun generateWithSearch(
        apiKey: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        searchMode: GoogleSearchMode = GoogleSearchMode.ENABLED_FORCE
    ): GeminiGenerateResult = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            throw IOException("Gemini API キーが未設定です。")
        }
        val cleanModel = modelId.trim().removePrefix("models/").ifBlank { DEFAULT_MODEL_ID }
        val effectiveSystem = if (searchMode == GoogleSearchMode.ENABLED_FORCE) {
            "$systemPrompt\n\n$FORCE_SEARCH_SYSTEM_DIRECTIVE"
        } else {
            systemPrompt
        }
        val effectiveUser = if (searchMode == GoogleSearchMode.ENABLED_FORCE) {
            "「$userPrompt」について、必ず最初に google_search ツールで公式プロフィール・身体的特徴・口調・口癖・代表セリフ・最新情報をWeb検索してから指示書を作成してください。"
        } else {
            userPrompt
        }

        val first = runGenerateWithThinkingFallback(
            apiKey = trimmedKey,
            modelId = cleanModel,
            systemPrompt = effectiveSystem,
            userPrompt = effectiveUser,
            searchMode = searchMode
        )
        if (searchMode != GoogleSearchMode.ENABLED_FORCE || first.usedGoogleSearch) {
            return@withContext first
        }

        // Google検索がスキップされた場合、検索実行を最優先で要求して1回だけ再試行する
        val retryUser = "先ほどはWeb検索が実行されませんでした。内部知識だけで答えずに、" +
            "必ず google_search ツールを呼び出して「$userPrompt 公式 プロフィール セリフ 口調」等の最新Web情報を検索し、" +
            "その検索結果に基づいて指示書を作成してください。"
        val second = runGenerateWithThinkingFallback(
            apiKey = trimmedKey,
            modelId = cleanModel,
            systemPrompt = effectiveSystem,
            userPrompt = retryUser,
            searchMode = searchMode
        )
        if (second.usedGoogleSearch) {
            second.copy(retriedForSearch = true)
        } else {
            first.copy(retriedForSearch = true)
        }
    }

    private fun runGenerateWithThinkingFallback(
        apiKey: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        searchMode: GoogleSearchMode
    ): GeminiGenerateResult {
        val payload = buildGenerateRequest(
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            thinkingMode = ThinkingMode.LOW,
            searchMode = searchMode
        )
        return try {
            executeGenerate(apiKey, modelId, payload, searchMode)
        } catch (firstErr: IOException) {
            val msg = firstErr.message.orEmpty().lowercase()
            val thinkingRejected = msg.contains("thinking") && (msg.contains("400") || msg.contains("not supported"))
            if (!thinkingRejected) {
                throw firstErr
            }
            // 旧世代モデル等で thinkingLevel 非対応の場合のみ thinkingConfig を省いて再試行する
            val fallbackPayload = buildGenerateRequest(
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                thinkingMode = ThinkingMode.OMIT,
                searchMode = searchMode
            )
            executeGenerate(apiKey, modelId, fallbackPayload, searchMode)
        }
    }

    private fun executeGenerate(
        apiKey: String,
        modelId: String,
        requestJson: String,
        searchMode: GoogleSearchMode
    ): GeminiGenerateResult {
        val encodedModel = URLEncoder.encode(modelId, "UTF-8")
        val url = "$BASE_URL/models/$encodedModel:generateContent"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("x-goog-api-key", apiKey)
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("Accept", "application/json")
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(requestJson)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Gemini API エラー (HTTP $code): ${extractErrorMessage(text)}")
            }
            return parseGenerateResult(text, searchMode == GoogleSearchMode.ENABLED_FORCE)
        } finally {
            conn.disconnect()
        }
    }

    private enum class ThinkingMode {
        LOW,
        OMIT
    }

    private fun buildGenerateRequest(
        systemPrompt: String,
        userPrompt: String,
        thinkingMode: ThinkingMode,
        searchMode: GoogleSearchMode
    ): String {
        val root = JSONObject()
        if (systemPrompt.isNotBlank()) {
            root.put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
        }
        root.put(
            "contents",
            JSONArray().put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            )
        )
        if (searchMode == GoogleSearchMode.ENABLED_FORCE) {
            root.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        }

        if (thinkingMode == ThinkingMode.LOW) {
            val thinking = JSONObject().put("thinkingLevel", THINKING_LEVEL_LOW)
            root.put("generationConfig", JSONObject().put("thinkingConfig", thinking))
        }
        return root.toString()
    }

    private fun parseGenerateResult(responseText: String, searchRequested: Boolean): GeminiGenerateResult {
        val root = runCatching { JSONObject(responseText) }.getOrNull()
            ?: throw IOException("Gemini API の応答を解析できませんでした。")
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            val detail = if (blockReason.isNotBlank()) " ($blockReason)" else ""
            throw IOException("応答候補が空でした$detail")
        }
        val firstCandidate = candidates.optJSONObject(0)
            ?: throw IOException("応答候補の解析に失敗しました。")
        val content = firstCandidate.optJSONObject("content")
        val parts = content?.optJSONArray("parts")
            ?: throw IOException("応答テキストが含まれていません。")

        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought", false)) {
                continue
            }
            val piece = part.optString("text")
            if (piece.isNotEmpty()) {
                sb.append(piece)
            }
        }
        val resultText = sb.toString().trim()
        if (resultText.isEmpty()) {
            throw IOException("生成結果が空でした。")
        }

        val grounding = firstCandidate.optJSONObject("groundingMetadata")
        val queries = parseSearchQueries(grounding)
        val sources = parseGroundingSources(grounding)
        return GeminiGenerateResult(
            text = resultText,
            searchQueries = queries,
            sources = sources,
            searchRequested = searchRequested
        )
    }

    private fun parseSearchQueries(grounding: JSONObject?): List<String> {
        val arr = grounding?.optJSONArray("webSearchQueries") ?: return emptyList()
        val list = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val q = arr.optString(i).trim()
            if (q.isNotEmpty() && !list.contains(q)) {
                list.add(q)
            }
        }
        return list
    }

    private fun parseGroundingSources(grounding: JSONObject?): List<GeminiGroundingSource> {
        val chunks = grounding?.optJSONArray("groundingChunks") ?: return emptyList()
        val list = ArrayList<GeminiGroundingSource>()
        val seen = HashSet<String>()
        for (i in 0 until chunks.length()) {
            val web = chunks.optJSONObject(i)?.optJSONObject("web") ?: continue
            val uri = web.optString("uri").trim()
            val title = web.optString("title").trim().ifBlank { uri }
            if (title.isEmpty()) {
                continue
            }
            val key = if (uri.isNotEmpty()) uri else title
            if (seen.add(key)) {
                list.add(GeminiGroundingSource(title = title, uri = uri))
            }
        }
        return list
    }

    private fun parseModelsResponse(rawJson: String): List<GeminiModelInfo> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("models") ?: return emptyList()
        val list = ArrayList<GeminiModelInfo>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val methods = obj.optJSONArray("supportedGenerationMethods")
            if (!supportsGenerateContent(methods)) {
                continue
            }
            val id = obj.optString("name").removePrefix("models/").trim()
            if (id.isEmpty() || !id.contains("gemini", ignoreCase = true)) {
                continue
            }
            val display = obj.optString("displayName").trim().ifBlank { id }
            list.add(GeminiModelInfo(id = id, displayName = display))
        }
        return list.sortedWith(compareByDescending<GeminiModelInfo> { it.id == DEFAULT_MODEL_ID }.thenBy { it.id })
    }

    private fun supportsGenerateContent(methods: JSONArray?): Boolean {
        if (methods == null) {
            return false
        }
        for (i in 0 until methods.length()) {
            if (methods.optString(i) == "generateContent") {
                return true
            }
        }
        return false
    }

    private fun ensureDefaultModelPresent(models: List<GeminiModelInfo>): List<GeminiModelInfo> {
        if (models.any { it.id == DEFAULT_MODEL_ID }) {
            return models
        }
        val result = ArrayList<GeminiModelInfo>(models.size + 1)
        result.add(GeminiModelInfo(DEFAULT_MODEL_ID, DEFAULT_MODEL_DISPLAY))
        result.addAll(models)
        return result
    }

    private fun extractErrorMessage(raw: String): String {
        val parsed = runCatching { JSONObject(raw) }.getOrNull()
        val msg = parsed?.optJSONObject("error")?.optString("message").orEmpty()
        if (msg.isNotBlank()) {
            return msg.take(240)
        }
        return raw.take(240).ifBlank { "詳細不明" }
    }
}
