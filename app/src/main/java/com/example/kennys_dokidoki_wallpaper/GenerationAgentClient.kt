package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

data class AgentGeneratedFolder(val date: String, val count: Int, val thumbnailUrl: String?)
data class AgentGeneratedImage(
    val name: String,
    val url: String,
    val thumbnailUrl: String,
    val createdAt: String,
    val tags: List<String> = emptyList(),
    val cardStates: Map<String, Int> = emptyMap(),
    val width: Int? = null,
    val height: Int? = null,
    val steps: Int? = null,
    val sampler: String? = null,
    val prompt: String? = null,
    val negativePrompt: String? = null,
    val seed: Long? = null,
    val randomPickedIds: Set<String> = emptySet(),
    val randomEnabledCategories: Set<String> = emptySet()
)

/** Civitai model download executed on the PC, beside Forge model folders. */
data class ModelImportRequest(
    val downloadUrl: String,
    val filename: String,
    val kind: String,
    val modelName: String = "",
    val versionName: String = "",
    val triggerWords: List<String> = emptyList(),
    val civitaiModelId: Long? = null,
    val civitaiVersionId: Long? = null,
    val thumbnailUrl: String? = null,
    val thumbnailBase64: String? = null,
    val civitaiToken: String? = null
)

data class ModelImportState(
    val id: String,
    val status: String,
    val kind: String,
    val filename: String,
    val downloaded: Long,
    val total: Long,
    val progress: Float,
    val targetPath: String?,
    val error: String?
) {
    val isTerminal: Boolean
        get() = status == "completed" || status == "failed"
    val isOk: Boolean
        get() = status == "completed"
}

/** One checkpoint file inside the PC checkpoint folder. */
data class CheckpointInfo(
    val name: String,
    val sizeBytes: Long,
    val modified: String
)

data class AgentTaskResult(
    val index: Int,
    val purpose: String,
    val url: String,
    val target: ThumbnailBindPolicy.Target?,
    val metadata: JSONObject
)

data class AgentJobState(
    val id: String,
    val status: String,
    val total: Int,
    val completed: Int,
    val failed: Int,
    val pending: Int = 0,
    val progress: Float,
    val currentImageProgress: Float = 0f,
    val previewUrl: String?,
    val imageUrls: List<String>,
    val error: String?,
    val taskResults: List<AgentTaskResult> = emptyList(),
    val taskResultsSupported: Boolean = false,
    val refreshableIndices: List<Int>? = null
) {
    val legacyImageUrls: List<String> get() = if (taskResultsSupported) emptyList() else imageUrls
    val isTerminal: Boolean
        get() = status in setOf("completed", "partial_failed", "failed", "canceled")
}

/**
 * Client for pc-generation-agent. A submitted job lives on the PC, so closing Android
 * never cancels the requested image count. The last job id is persisted for reconnect.
 */
object GenerationAgentClient {
    internal const val LIBRARY_PAGE_SIZE = 60
    private val insertionMutex = Mutex()
    private const val INSERTION_KEY = "generation_agent_pending_insertion"
    private const val ACTIVE_JOB_KEY = "generation_agent_active_job_id"
    private const val ACTIVE_JOB_TAGS_KEY = "generation_agent_active_job_tags"
    private const val ACTIVE_JOB_CARDS_KEY = "generation_agent_active_job_cards"
    private const val ACTIVE_JOB_RANDOM_KEY = "generation_agent_active_job_random"
    private const val ACTIVE_JOB_KIND_KEY = "generation_agent_active_job_kind"
    private const val ACTIVE_JOB_THUMB_TARGETS_KEY = "generation_agent_active_job_thumb_targets"
    private const val LAST_GOOD_URL_KEY = "remote_server_url_last_good"
    private const val ALT_URL_KEY = "remote_server_url_alts"
    private const val ENGINE_MODE_KEY = "generation_engine_mode"
    private const val COLAB_URL_KEY = "colab_server_url"
    private const val COLAB_NOTEBOOK_URL_KEY = "colab_notebook_url"
    const val DEFAULT_COLAB_NOTEBOOK_URL = "https://colab.research.google.com/drive/1AeAo12GvNBnFc5EQcSAG9MH4x_-BE006"
    private const val TAG = "GenerationAgent"

    private fun settings(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun isColabEngine(context: Context): Boolean =
        settings(context).getString(ENGINE_MODE_KEY, "pc") == "colab"

    fun setEngineMode(context: Context, useColab: Boolean) {
        settings(context).edit().putString(ENGINE_MODE_KEY, if (useColab) "colab" else "pc").apply()
    }

    fun getColabUrl(context: Context): String =
        normalizeColabBase(settings(context).getString(COLAB_URL_KEY, "") ?: "")

    fun setColabUrl(context: Context, rawUrl: String) {
        settings(context).edit().putString(COLAB_URL_KEY, normalizeColabBase(rawUrl)).apply()
    }

    fun getColabNotebookUrl(context: Context): String =
        settings(context).getString(COLAB_NOTEBOOK_URL_KEY, DEFAULT_COLAB_NOTEBOOK_URL)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_COLAB_NOTEBOOK_URL

    fun setColabNotebookUrl(context: Context, rawUrl: String) {
        val clean = rawUrl.trim()
        if (clean.isNotBlank()) {
            settings(context).edit().putString(COLAB_NOTEBOOK_URL_KEY, clean).apply()
        }
    }

    private fun normalizeBase(raw: String): String {
        var url = raw.trim().removeSuffix("/")
        if (url.isNotEmpty() && !url.startsWith("http")) url = "http://$url"
        return url
    }

    private fun normalizeColabBase(raw: String): String {
        var url = raw.trim().removeSuffix("/")
        if (url.isNotEmpty() && !url.startsWith("http")) url = "https://$url"
        return url
    }

    private fun primaryUrl(context: Context): String =
        if (isColabEngine(context)) {
            getColabUrl(context)
        } else {
            normalizeBase(settings(context).getString("remote_server_url", "") ?: "")
        }

    fun candidateBases(context: Context): List<String> {
        if (isColabEngine(context)) {
            val colab = getColabUrl(context)
            return if (colab.isNotBlank()) listOf(colab) else emptyList()
        }
        val prefs = settings(context)
        val ordered = mutableListOf<String>()
        ordered.add(normalizeBase(prefs.getString(LAST_GOOD_URL_KEY, "") ?: ""))
        ordered.add(primaryUrl(context))
        (prefs.getString(ALT_URL_KEY, "") ?: "")
            .split(',', '\n', ' ', ';')
            .map { normalizeBase(it) }
            .forEach { ordered.add(it) }
        return ordered.filter { it.isNotBlank() }.distinct()
    }

    private fun rememberGoodBase(context: Context, base: String) {
        if (base.isBlank() || isColabEngine(context)) return
        settings(context).edit().putString(LAST_GOOD_URL_KEY, base).apply()
    }

    private fun baseUrl(context: Context): String =
        candidateBases(context).firstOrNull() ?: ""

    private fun apiKey(context: Context): String =
        (settings(context).getString("generation_agent_api_key", "") ?: "").trim()

    /** Builds a URL suitable for Glide too. Query auth is used because Glide cannot see our HTTP headers. */
    fun absoluteUrl(context: Context, pathOrUrl: String): String {
        val plain = if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) {
            pathOrUrl
        } else {
            baseUrl(context) + if (pathOrUrl.startsWith("/")) pathOrUrl else "/$pathOrUrl"
        }
        val key = apiKey(context)
        if (key.isBlank() || Regex("[?&]token=").containsMatchIn(plain)) return plain
        val separator = if (plain.contains('?')) "&" else "?"
        return "$plain${separator}token=${URLEncoder.encode(key, "UTF-8")}"
    }

    fun hasPendingJob(context: Context): Boolean =
        !settings(context).getString(ACTIVE_JOB_KEY, null).isNullOrBlank()

    fun activeJobId(context: Context): String? =
        settings(context).getString(ACTIVE_JOB_KEY, null)?.takeIf { it.isNotBlank() }

    fun persistPrepared(context: Context, prepared: List<GeneratedImageTagBinding.PreparedImage>) {
        settings(context).edit()
            .putString(ACTIVE_JOB_TAGS_KEY, GeneratedImageTagBinding.encodeTagLists(prepared.map { it.tags }))
            .putString(ACTIVE_JOB_CARDS_KEY, GeneratedImageTagBinding.encodeCardStateLists(prepared.map { it.cardStates }))
            .putString(
                ACTIVE_JOB_RANDOM_KEY,
                GeneratedImageTagBinding.encodeRandomMetaLists(
                    prepared.map { it.randomPickedIds },
                    prepared.map { it.randomEnabledCategories }
                )
            )
            .commit()
    }

    fun persistedPrepared(context: Context): List<GeneratedImageTagBinding.PreparedImage> {
        val tagLists = GeneratedImageTagBinding.decodeTagLists(settings(context).getString(ACTIVE_JOB_TAGS_KEY, null))
        val cardLists = GeneratedImageTagBinding.decodeCardStateLists(settings(context).getString(ACTIVE_JOB_CARDS_KEY, null))
        val randomLists = GeneratedImageTagBinding.decodeRandomMetaLists(settings(context).getString(ACTIVE_JOB_RANDOM_KEY, null))
        return tagLists.mapIndexed { index, tags ->
            val random = randomLists.getOrNull(index)
            GeneratedImageTagBinding.PreparedImage(
                prompt = "",
                negativePrompt = "",
                tags = tags,
                cardStates = cardLists.getOrNull(index).orEmpty(),
                randomPickedIds = random?.first.orEmpty(),
                randomEnabledCategories = random?.second.orEmpty()
            )
        }
    }

    fun isThumbnailJob(context: Context): Boolean =
        settings(context).getString(ACTIVE_JOB_KIND_KEY, ThumbnailBindPolicy.JOB_KIND_IMAGE) ==
            ThumbnailBindPolicy.JOB_KIND_THUMBNAIL

    fun pendingThumbnailTargets(context: Context): List<ThumbnailBindPolicy.Target> =
        ThumbnailBindPolicy.decodeTargets(settings(context).getString(ACTIVE_JOB_THUMB_TARGETS_KEY, null))

    suspend fun isAvailable(context: Context): Boolean {
        val diagnosis = probe(context)
        return diagnosis.code == AgentConnectionClassifier.OK ||
            diagnosis.code == AgentConnectionClassifier.SD_DOWN
    }

    /** 接続先へ /health を叩き、成功でも失敗でも原因を残す。予備URLがあれば順に試す。 */
    suspend fun probe(context: Context, action: String = "接続テスト"): AgentConnectionDiagnosis = withContext(Dispatchers.IO) {
        val bases = candidateBases(context)
        if (bases.isEmpty()) {
            val diagnosis = AgentConnectionClassifier.fromException(
                IOException(if (isColabEngine(context)) "Google Colab の接続URLが未設定です。Colab接続からURLを貼り付けてください" else "PC生成エージェントのURLが未設定です"),
                "(未設定)",
                "/api/v1/health"
            )
            AgentConnectionLog.record(context, action, diagnosis)
            return@withContext diagnosis
        }
        val reports = mutableListOf<String>()
        var lastFail: AgentConnectionDiagnosis? = null
        for (base in bases) {
            try {
                val json = requestOnce(context, base, "/api/v1/health", "GET", null)
                rememberGoodBase(context, base)
                val diagnosis = AgentConnectionClassifier.fromHealth(
                    service = json.optString("service"),
                    sdReachable = if (json.has("sd_reachable")) json.optBoolean("sd_reachable") else null,
                    target = AgentConnectionClassifier.redactUrl(base)
                ).let { result ->
                    if (base != primaryUrl(context) && primaryUrl(context).isNotBlank()) {
                        result.copy(
                            nextStep = "通ったのは $base 。主URL ${primaryUrl(context)} は届いていない。PC画面の Alternative network URL を主URLにするか、予備URLに 100.x を入れておく。"
                        )
                    } else result
                }
                AgentConnectionLog.record(context, action, diagnosis)
                return@withContext diagnosis
            } catch (error: Exception) {
                val diagnosis = AgentConnectionClassifier.fromException(
                    error,
                    AgentConnectionClassifier.redactUrl(base),
                    "/api/v1/health"
                )
                reports.add("${AgentConnectionClassifier.redactUrl(base)} → ${diagnosis.code}")
                lastFail = diagnosis
                AgentConnectionLog.record(context, "$action ${diagnosis.code}", diagnosis)
            }
        }
        val failed = lastFail ?: AgentConnectionClassifier.fromException(
            IOException("接続先が空です"),
            "(未設定)",
            "/api/v1/health"
        )
        val combined = failed.copy(
            reason = failed.reason + " 試した接続先: " + reports.joinToString(" / "),
            nextStep = failed.nextStep
        )
        AgentConnectionLog.record(context, action, combined)
        combined
    }

    suspend fun submit(
        context: Context,
        requests: List<AgentGenerationRequest>,
        persistForReconnect: Boolean = true,
        jobKind: String = ThumbnailBindPolicy.JOB_KIND_IMAGE,
        thumbnailTargets: List<ThumbnailBindPolicy.Target> = emptyList()
    ): AgentJobState = withContext(Dispatchers.IO) {
        require(requests.isNotEmpty()) { "生成リクエストが空です" }
        val body = JSONObject().apply {
            put("client_request_id", UUID.randomUUID().toString())
            put("tasks", encodeTasks(requests, thumbnailTargets))
        }
        val state = parseJob(context, requestJson(context, "/api/v1/jobs", "POST", body))
        if (persistForReconnect) {
            // Synchronous commit closes the tiny crash window between PC acceptance and local reconnect state.
            // Tags are stored with the job so a later reconnect can still bind them after the app died.
            val editor = settings(context).edit()
                .putString(ACTIVE_JOB_KEY, state.id)
                .putString(ACTIVE_JOB_KIND_KEY, jobKind)
                .putString(ACTIVE_JOB_TAGS_KEY, GeneratedImageTagBinding.encodeTagLists(requests.map { it.tags }))
                .putString(ACTIVE_JOB_CARDS_KEY, GeneratedImageTagBinding.encodeCardStateLists(requests.map { it.cardStates }))
                .putString(
                    ACTIVE_JOB_RANDOM_KEY,
                    GeneratedImageTagBinding.encodeRandomMetaLists(
                        requests.map { it.randomPickedIds },
                        requests.map { it.randomEnabledCategories }
                    )
                )
            if (jobKind == ThumbnailBindPolicy.JOB_KIND_THUMBNAIL) {
                editor.putString(ACTIVE_JOB_THUMB_TARGETS_KEY, ThumbnailBindPolicy.encodeTargets(thumbnailTargets))
            } else {
                editor.remove(ACTIVE_JOB_THUMB_TARGETS_KEY)
            }
            editor.commit()
        }
        seedCompletedResults(context, state)
        state
    }

    suspend fun getJob(context: Context, jobId: String): AgentJobState = withContext(Dispatchers.IO) {
        parseJob(context, requestJson(context, "/api/v1/jobs/$jobId"))
    }

    suspend fun fetchFolders(context: Context): List<AgentGeneratedFolder> = withContext(Dispatchers.IO) {
        val array = requestJson(context, "/api/v1/library/dates").optJSONArray("dates") ?: JSONArray()
        buildList {
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                val thumbnail = item.optString("thumbnail_url").takeIf { it.isNotBlank() }
                add(AgentGeneratedFolder(item.getString("date"), item.optInt("count"), thumbnail?.let { absoluteUrl(context, it) }))
            }
        }
    }

    suspend fun deleteLibraryImage(context: Context, uri: android.net.Uri): Boolean {
        val ref = GeneratedImageIdentity.remoteRef(uri.toString()) ?: return false
        return deleteLibraryImage(context, ref.date, ref.name)
    }

    suspend fun deleteLibraryImage(context: Context, date: String, name: String): Boolean = withContext(Dispatchers.IO) {
        val encodedDate = URLEncoder.encode(date, "UTF-8")
        val encodedName = URLEncoder.encode(name, "UTF-8")
        try {
            requestJson(context, "/api/v1/library/images?date=$encodedDate&name=$encodedName", "DELETE")
            true
        } catch (error: IOException) {
            if (error.message?.contains("HTTP 404") == true) true else throw error
        }
    }

    suspend fun fetchImages(context: Context, date: String): List<AgentGeneratedImage> = withContext(Dispatchers.IO) {
        val encodedDate = URLEncoder.encode(date, "UTF-8")
        val array = requestJson(context, "/api/v1/library/images?date=$encodedDate").optJSONArray("images") ?: JSONArray()
        parseLibraryImages(context, array)
    }

    data class ImagePage(val images: List<AgentGeneratedImage>, val nextCursor: String?, val indexing: Boolean)

    data class PcResolvedMetadata(
        val tags: List<String>,
        val date: String
    )

    data class PcMetadataResolveResponse(
        val matched: Map<String, PcResolvedMetadata>,
        val allKnownTags: List<String>
    )

    suspend fun resolveMetadataByNames(
        context: Context,
        names: List<String>
    ): PcMetadataResolveResponse = withContext(Dispatchers.IO) {
        val body = JSONObject().put("names", JSONArray(names))
        val response = requestJson(
            context = context,
            path = "/api/v1/library/resolve-metadata",
            method = "POST",
            body = body,
            timeoutMs = 90_000
        )
        val matchedObj = response.optJSONObject("matched") ?: JSONObject()
        val matched = HashMap<String, PcResolvedMetadata>()
        matchedObj.keys().forEach { key ->
            val item = matchedObj.optJSONObject(key) ?: return@forEach
            val tagsArr = item.optJSONArray("tags") ?: JSONArray()
            val tags = buildList {
                for (i in 0 until tagsArr.length()) {
                    val t = tagsArr.optString(i).trim()
                    if (t.isNotEmpty()) {
                        add(t)
                    }
                }
            }
            matched[key] = PcResolvedMetadata(
                tags = tags,
                date = item.optString("date", "")
            )
        }
        val allTagsArr = response.optJSONArray("all_known_tags") ?: JSONArray()
        val allTags = buildList {
            for (i in 0 until allTagsArr.length()) {
                val t = allTagsArr.optString(i).trim()
                if (t.isNotEmpty()) {
                    add(t)
                }
            }
        }
        PcMetadataResolveResponse(matched = matched, allKnownTags = allTags)
    }

    suspend fun fetchImagePage(context: Context, date: String, cursor: String? = null): ImagePage = withContext(Dispatchers.IO) {
        val query = "date=${URLEncoder.encode(date, "UTF-8")}&limit=$LIBRARY_PAGE_SIZE" +
            (cursor?.let { "&cursor=${URLEncoder.encode(it, "UTF-8")}" } ?: "")
        val response = requestJson(context, "/api/v1/library/page?$query")
        ImagePage(
            parseLibraryImages(context, response.optJSONArray("images") ?: JSONArray()),
            response.optString("next_cursor").takeIf { !response.isNull("next_cursor") && it.isNotBlank() },
            response.optBoolean("indexing", false)
        )
    }

    private fun parseLibraryImages(context: Context, array: JSONArray): List<AgentGeneratedImage> =
        buildList {
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                val tagsArray = item.optJSONArray("tags") ?: JSONArray()
                val tags = buildList {
                    for (tagIndex in 0 until tagsArray.length()) {
                        val tag = tagsArray.optString(tagIndex).trim()
                        if (tag.isNotEmpty()) add(tag)
                    }
                }
                val parameters = item.optJSONObject("parameters")
                add(
                    AgentGeneratedImage(
                        name = item.getString("name"),
                        url = absoluteUrl(context, item.getString("url")),
                        thumbnailUrl = absoluteUrl(
                            context,
                            item.optString("thumbnail_url", item.getString("url"))
                        ),
                        createdAt = item.optString("created_at"),
                        tags = tags,
                        cardStates = GeneratedImageTagBinding.parseCardStates(item.optJSONObject("card_states")),
                        width = parameters?.optInt("width", 0)?.takeIf { it > 0 },
                        height = parameters?.optInt("height", 0)?.takeIf { it > 0 },
                        steps = parameters?.optInt("steps", 0)?.takeIf { it > 0 },
                        sampler = parameters?.optString("sampler_name")?.takeIf { it.isNotBlank() },
                        prompt = parameters?.optString("prompt")?.takeIf { it.isNotBlank() },
                        negativePrompt = parameters?.optString("negative_prompt")?.takeIf { it.isNotBlank() },
                        seed = GeneratedImageReplayPolicy.parseSeed(
                            if (parameters?.has("seed") == true) parameters.opt("seed") else null
                        ),
                        randomPickedIds = GeneratedImageTagBinding.parseStringSet(item.optJSONArray("random_picked_ids")),
                        randomEnabledCategories = GeneratedImageTagBinding.parseStringSet(item.optJSONArray("random_categories"))
                    )
                )
            }
        }


    suspend fun cancel(context: Context, jobId: String) {
        withContext(Dispatchers.IO) { requestJson(context, "/api/v1/jobs/$jobId/cancel", "POST", JSONObject()) }
    }

    suspend fun stopAfterCurrent(context: Context, jobId: String) {
        withContext(Dispatchers.IO) { requestJson(context, "/api/v1/jobs/$jobId/stop-after-current", "POST", JSONObject()) }
    }

    suspend fun skip(context: Context, jobId: String) {
        withContext(Dispatchers.IO) { requestJson(context, "/api/v1/jobs/$jobId/skip", "POST", JSONObject()) }
    }

    suspend fun refreshPending(
        context: Context,
        jobId: String,
        requests: List<AgentGenerationRequest>
    ): AgentJobState = withContext(Dispatchers.IO) {
        require(requests.isNotEmpty()) { "更新する生成リクエストが空です" }
        val body = JSONObject().apply {
            put("tasks", encodeTasks(requests))
        }
        parseJob(context, requestJson(context, "/api/v1/jobs/$jobId/refresh-pending", "POST", body))
    }

    fun hasPendingInsertion(context: Context): Boolean = settings(context).contains(INSERTION_KEY)

    fun discardInsertion(context: Context) {
        settings(context).edit().remove(INSERTION_KEY).commit()
    }

    suspend fun insertNext(
        context: Context,
        requests: List<AgentGenerationRequest>,
        targets: List<ThumbnailBindPolicy.Target> = emptyList()
    ): AgentJobState = withContext(Dispatchers.IO) {
        insertionMutex.withLock {
            check(!hasPendingInsertion(context)) { "未確認の割り込みを先に再送してください" }
            require(requests.isNotEmpty())
            val id = activeJobId(context) ?: error("生成ジョブの受理待ちです。少し待って再試行してください")
            val body = JSONObject().put("client_request_id", UUID.randomUUID().toString())
                .put("tasks", encodeTasks(requests, targets))
            val envelope = JSONObject().put("job_id", id).put("body", body)
            check(settings(context).edit().putString(INSERTION_KEY, envelope.toString()).commit()) {
                "割り込み要求を端末へ保存できませんでした"
            }
            sendPendingInsertion(context) ?: error("割り込み要求がありません")
        }
    }

    suspend fun retryInsertion(context: Context): AgentJobState? = withContext(Dispatchers.IO) {
        insertionMutex.withLock { sendPendingInsertion(context) }
    }

    private fun sendPendingInsertion(context: Context): AgentJobState? {
        val raw = settings(context).getString(INSERTION_KEY, null) ?: return null
        val saved = JSONObject(raw)
        val id = saved.getString("job_id")
        val state = parseJob(context, requestJson(context, "/api/v1/jobs/$id/insert-next", "POST", saved.getJSONObject("body")))
        discardInsertion(context)
        return state
    }

    /** Monitors only while Android is alive. PC execution itself is independent of this loop. */
    suspend fun monitor(
        context: Context,
        initial: AgentJobState? = null,
        silent: Boolean = false,
        clearReconnectState: Boolean = true
    ): AgentJobState {
        val jobId = initial?.id ?: settings(context).getString(ACTIVE_JOB_KEY, null)
            ?: throw IllegalStateException("再接続する生成ジョブがありません")
        var state = initial ?: getJob(context, jobId)
        seedCompletedResults(context, state)
        GenerationProgressManager.startGeneration(
            batchMode = !silent,
            total = state.total,
            silent = silent
        )
        var controlSent = ""
        var connectionFailures = 0
        try {
            while (!state.isTerminal) {
                GenerationProgressManager.updateBatchProgress(
                    (state.completed + state.failed + 1).coerceAtMost(state.total), state.total, state.completed
                )
                val preview = if (!state.previewUrl.isNullOrBlank()) {
                    downloadPreview(context, state.previewUrl)
                } else null
                GenerationProgressManager.updateState(
                    true,
                    state.progress,
                    preview ?: GenerationProgressManager.state.value.currentImage,
                    "PCで生成中... ${state.completed}/${state.total}"
                )

                try {
                    when {
                        GenerationProgressManager.shouldInterrupt && controlSent != "cancel" -> {
                            cancel(context, jobId)
                            controlSent = "cancel"
                        }
                        GenerationProgressManager.shouldStopGracefully && controlSent.isEmpty() -> {
                            stopAfterCurrent(context, jobId)
                            controlSent = "stop"
                        }
                        GenerationProgressManager.shouldSkip -> {
                            skip(context, jobId)
                            GenerationProgressManager.shouldSkip = false
                        }
                    }
                    delay(1500)
                    state = getJob(context, jobId)
                    seedCompletedResults(context, state)
                    connectionFailures = 0
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    connectionFailures++
                    val diagnosis = AgentConnectionClassifier.fromException(
                        error,
                        AgentConnectionClassifier.redactUrl(baseUrl(context)),
                        "/api/v1/jobs/$jobId"
                    )
                    AgentConnectionLog.record(context, "監視再接続 $connectionFailures", diagnosis)
                    Log.w(TAG, "Agent monitor reconnect $connectionFailures ${diagnosis.code}", error)
                    GenerationProgressManager.updateState(
                        true, state.progress, GenerationProgressManager.state.value.currentImage,
                        "再接続中 ${connectionFailures}/5 [${diagnosis.code}] ${diagnosis.title}"
                    )
                    if (connectionFailures >= 5) throw IOException(diagnosis.displayText(), error)
                    delay(2000)
                }
            }
            seedCompletedResults(context, state)
            GenerationProgressManager.updateBatchProgress(
                state.completed + state.failed, state.total, state.completed
            )
            if (clearReconnectState) {
                clearReconnectState(context)
            }
            return state
        } finally {
            GenerationProgressManager.endGeneration(force = true)
        }
    }

    /**
     * Generates a card thumbnail on the PC and returns its remote URI.
     * ThumbnailBinder then downloads the compressed JPEG and stores it on device.
     */
    suspend fun generateThumbnail(
        context: Context,
        request: AgentGenerationRequest
    ): android.net.Uri {
        val diagnosis = probe(context)
        if (diagnosis.code != AgentConnectionClassifier.OK &&
            diagnosis.code != AgentConnectionClassifier.SD_DOWN
        ) {
            throw IOException(diagnosis.displayText())
        }
        val accepted = submit(
            context,
            listOf(request.copy(purpose = "thumbnail")),
            persistForReconnect = true,
            jobKind = ThumbnailBindPolicy.JOB_KIND_THUMBNAIL
        )
        val completed = monitor(
            context,
            initial = accepted,
            silent = false
        )
        val url = completed.imageUrls.firstOrNull()
            ?: throw IOException(completed.error ?: "PCにサムネイルが保存されませんでした")
        return android.net.Uri.parse(url)
    }

    suspend fun resumePendingJob(context: Context): AgentJobState? {
        val id = settings(context).getString(ACTIVE_JOB_KEY, null) ?: return null
        return try {
            try {
                retryInsertion(context)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Log.w(TAG, "Pending insertion still unconfirmed", error)
            }
            val state = getJob(context, id)
            if (state.isTerminal) {
                seedCompletedResults(context, state)
                clearReconnectState(context)
                GenerationProgressManager.endGeneration(force = true)
                null
            } else {
                monitor(context, state)
            }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.w(TAG, "Could not resume agent job yet", error)
            GenerationProgressManager.endGeneration(force = true)
            null
        }
    }

    private fun encodeTasks(
        requests: List<AgentGenerationRequest>,
        targets: List<ThumbnailBindPolicy.Target> = emptyList()
    ): JSONArray {
        require(targets.isEmpty() || targets.size == requests.size) { "サムネイルの対象数が一致しません" }
        val tasks = JSONArray()
        requests.forEachIndexed { index, request ->
            tasks.put(JSONObject().apply {
                put("prompt", request.prompt)
                put("negative_prompt", request.negativePrompt)
                put("width", request.width)
                put("height", request.height)
                put("steps", request.steps)
                put("cfg_scale", 7)
                put("sampler_name", request.samplerName)
                put("purpose", request.purpose)
                targets.getOrNull(index)?.let { target ->
                    require(request.purpose == "thumbnail" && target.isValid)
                    put("binding", JSONObject().put("kind", target.kind).put("id", target.id))
                }
                request.seed?.takeIf { it >= 0L }?.let { put("seed", it) }
                val tags = JSONArray()
                request.tags.forEach { tag ->
                    if (tag.isNotBlank()) tags.put(tag)
                }
                put("tags", tags)
                put("card_states", JSONObject().also { states ->
                    request.cardStates.forEach { (id, level) ->
                        if (id.isNotBlank() && level in 1..3) states.put(id, level)
                    }
                })
                put("random_picked_ids", GeneratedImageTagBinding.encodeStringSet(request.randomPickedIds))
                put("random_categories", GeneratedImageTagBinding.encodeStringSet(request.randomEnabledCategories))
            })
        }
        return tasks
    }

    private fun seedCompletedResults(context: Context, state: AgentJobState) {
        if (!state.taskResultsSupported) {
            seedCompletedUrls(context, state.imageUrls)
            return
        }
        // 配列の順番ではなく、各タスクが保持する用途・対象・実際の生成条件で処理する。
        val thumbnailResults = GenerationTaskResultPolicy.thumbnails(state.taskResults, pendingThumbnailTargets(context))
        thumbnailResults.forEach { (target, result) ->
            val thumbnail = ThumbnailLocalCachePolicy.toMobileThumbnailUrl(result.url) ?: result.url
            val local = ThumbnailLocalCache.existingLocal(context, target, thumbnail)
            ThumbnailBinder.applyOne(context, target, local ?: android.net.Uri.parse(thumbnail))
        }
        GenerationTaskResultPolicy.images(state.taskResults).forEach { result ->
            val metadata = result.metadata
            val params = metadata.optJSONObject("parameters") ?: JSONObject()
            GeneratedImageDraftStore.seedGeneratedSource(
                context, android.net.Uri.parse(result.url),
                GeneratedImageTagBinding.parseStringSet(metadata.optJSONArray("tags")).toList(),
                GeneratedImageTagBinding.parseCardStates(metadata.optJSONObject("card_states")),
                params.optInt("width").takeIf { it > 0 },
                params.optInt("height").takeIf { it > 0 },
                params.optInt("steps").takeIf { it > 0 },
                params.optString("sampler_name").takeIf { it.isNotBlank() },
                params.optString("prompt").takeIf { it.isNotBlank() },
                GeneratedImageTagBinding.parseStringSet(metadata.optJSONArray("random_picked_ids")),
                GeneratedImageTagBinding.parseStringSet(metadata.optJSONArray("random_categories")),
                GeneratedImageReplayPolicy.parseSeed(params.opt("seed")),
                params.optString("negative_prompt")
            )
        }
    }

    private fun seedCompletedUrls(context: Context, urls: List<String>) {
        if (urls.isEmpty()) return
        if (isThumbnailJob(context)) {
            ThumbnailBinder.applyCompleted(context, urls, pendingThumbnailTargets(context))
            return
        }
        val prepared = LiveBatchCoordinator.currentPrepared().ifEmpty { persistedPrepared(context) }
        if (prepared.isEmpty()) return
        val tagsByUrl = GeneratedImageTagBinding.tagsForCompletedUrls(urls, prepared).toMap()
        val cardsByUrl = GeneratedImageTagBinding.cardStatesForCompletedUrls(urls, prepared).toMap()
        urls.forEachIndexed { order, url ->
            val item = GeneratedImageTagBinding.taskIndexFromUrl(url)
                ?.let { prepared.getOrNull(it - 1) }
                ?: prepared.getOrNull(order)
            GeneratedImageDraftStore.seedGeneratedSource(
                context,
                android.net.Uri.parse(url),
                tagsByUrl[url].orEmpty(),
                cardsByUrl[url].orEmpty(),
                prompt = item?.prompt,
                randomPickedIds = item?.randomPickedIds.orEmpty(),
                randomEnabledCategories = item?.randomEnabledCategories.orEmpty()
            )
        }
    }

    private fun clearReconnectState(context: Context) {
        LiveBatchCoordinator.clear(settings(context).getString(ACTIVE_JOB_KEY, null))
        settings(context).edit()
            .remove(ACTIVE_JOB_KEY)
            .remove(ACTIVE_JOB_TAGS_KEY)
            .remove(ACTIVE_JOB_CARDS_KEY)
            .remove(ACTIVE_JOB_RANDOM_KEY)
            .remove(ACTIVE_JOB_KIND_KEY)
            .remove(ACTIVE_JOB_THUMB_TARGETS_KEY)
            .apply()
    }

    private fun parseJob(context: Context, json: JSONObject): AgentJobState {
        val images = json.optJSONArray("images") ?: JSONArray()
        val imageUrls = buildList {
            for (index in 0 until images.length()) {
                val path = images.optJSONObject(index)?.optString("url").orEmpty()
                if (path.isNotBlank()) add(absoluteUrl(context, path))
            }
        }
        val taskResults = buildList {
            for (index in 0 until images.length()) {
                val item = images.optJSONObject(index) ?: continue
                if (!item.has("task_index") || item.optString("url").isBlank()) {
                    continue
                }
                val binding = item.optJSONObject("binding")
                add(AgentTaskResult(
                    item.getInt("task_index"), item.optString("purpose", "image"),
                    absoluteUrl(context, item.getString("url")),
                    ThumbnailBindPolicy.parseTarget(binding?.optString("kind"), binding?.optString("id")),
                    item.optJSONObject("metadata") ?: JSONObject()
                ))
            }
        }
        val refreshable = json.optJSONArray("refreshable_task_indices")?.let { array ->
            List(array.length()) { array.getInt(it) }
        }
        val total = json.optInt("total", 1)
        val completed = json.optInt("completed")
        val failed = json.optInt("failed")
        val pending = if (json.has("pending")) {
            json.optInt("pending").coerceAtLeast(0)
        } else {
            0
        }
        val overall = json.optDouble("progress", 0.0).toFloat().coerceIn(0f, 1f)
        val rawCurrent = if (json.has("current_image_progress")) {
            json.optDouble("current_image_progress", 0.0).toFloat()
        } else {
            null
        }
        return AgentJobState(
            id = json.getString("id"),
            status = json.getString("status"),
            total = total,
            completed = completed,
            failed = failed,
            pending = pending,
            progress = overall,
            currentImageProgress = GenerationRingProgressPolicy.currentImage(
                rawCurrent,
                overall,
                completed,
                total
            ),
            previewUrl = json.optString("preview_url").takeIf { it.isNotBlank() },
            imageUrls = imageUrls,
            taskResults = taskResults,
            taskResultsSupported = json.optInt("task_results_version") >= 1,
            refreshableIndices = refreshable,
            error = json.optString("error").takeIf { it.isNotBlank() && it != "null" }
        )
    }

    private fun requestJson(
        context: Context,
        path: String,
        method: String = "GET",
        body: JSONObject? = null,
        recordFailure: Boolean = true,
        timeoutMs: Int = 15_000
    ): JSONObject {
        val bases = candidateBases(context)
        if (bases.isEmpty()) {
            val error = IOException(if (isColabEngine(context)) "Google Colab の接続URLが未設定です。Colab接続からURLを貼り付けてください" else "PC生成エージェントのURLが未設定です")
            if (recordFailure) {
                AgentConnectionLog.record(
                    context,
                    "$method $path",
                    AgentConnectionClassifier.fromException(error, "(未設定)", path)
                )
            }
            throw error
        }
        var lastError: Exception? = null
        for (base in bases) {
            try {
                val json = requestOnce(context, base, path, method, body, timeoutMs)
                rememberGoodBase(context, base)
                return json
            } catch (error: Exception) {
                lastError = error
                if (error is CancellationException) throw error
                val diagnosis = AgentConnectionClassifier.fromException(
                    error,
                    AgentConnectionClassifier.redactUrl(base),
                    path
                )
                if (recordFailure) {
                    AgentConnectionLog.record(context, "$method $path", diagnosis)
                }
                if (!AgentConnectionClassifier.shouldTryNextEndpoint(diagnosis.code)) throw error
            }
        }
        throw lastError ?: IOException("PC生成エージェントとの通信に失敗しました")
    }

    private fun requestOnce(
        context: Context,
        base: String,
        path: String,
        method: String,
        body: JSONObject?,
        timeoutMs: Int = 15_000
    ): JSONObject {
        val target = if (path.startsWith("http")) path else "$base${if (path.startsWith('/')) path else "/$path"}"
        val connection = (URL(target).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5000
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            val key = apiKey(context)
            if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer $key")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
        }
        try {
            if (body != null) OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
            val status = connection.responseCode
            val source = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = source?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val detail = runCatching { JSONObject(text).optString("error") }.getOrDefault(text)
                throw IOException("PC生成エージェント HTTP $status: $detail")
            }
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun fetchHealth(context: Context): JSONObject = withContext(Dispatchers.IO) {
        requestJson(context, "/api/v1/health")
    }

    suspend fun fetchCheckpoints(context: Context): Pair<List<CheckpointInfo>, String?> =
        withContext(Dispatchers.IO) {
            val json = requestJson(context, "/api/v1/models/checkpoints")
            val array = json.optJSONArray("checkpoints") ?: JSONArray()
            val list = buildList {
                for (index in 0 until array.length()) {
                    val item = array.getJSONObject(index)
                    add(
                        CheckpointInfo(
                            item.optString("name"),
                            item.optLong("size"),
                            item.optString("modified")
                        )
                    )
                }
            }
            list to json.optString("active").takeIf { it.isNotBlank() }
        }

    suspend fun setActiveCheckpoint(context: Context, name: String): String? =
        withContext(Dispatchers.IO) {
            // Weight reload takes a while; outlast the agent-side 150s SD call.
            val json = requestJson(
                context,
                "/api/v1/models/checkpoints/active",
                "POST",
                JSONObject().apply { put("name", name) },
                timeoutMs = 170_000
            )
            json.optString("active").takeIf { it.isNotBlank() }
        }

    fun checkpointPreviewUrl(context: Context, name: String): String =
        absoluteUrl(context, "/api/v1/models/checkpoints/preview?name=${URLEncoder.encode(name, "UTF-8")}")

    suspend fun submitModelImport(context: Context, request: ModelImportRequest): ModelImportState =
        withContext(Dispatchers.IO) {
            val body = JSONObject().apply {
                put("download_url", request.downloadUrl)
                put("filename", request.filename)
                put("kind", request.kind)
                put("model_name", request.modelName)
                put("version_name", request.versionName)
                put("trigger_words", JSONArray(request.triggerWords))
                request.civitaiModelId?.let { put("civitai_model_id", it) }
                request.civitaiVersionId?.let { put("civitai_version_id", it) }
                request.thumbnailUrl?.let { put("thumbnail_url", it) }
                request.thumbnailBase64?.let { put("thumbnail_base64", it) }
                request.civitaiToken?.let { put("civitai_token", it) }
            }
            parseImport(requestJson(context, "/api/v1/model-imports", "POST", body))
        }

    suspend fun getModelImport(context: Context, id: String): ModelImportState =
        withContext(Dispatchers.IO) {
            parseImport(requestJson(context, "/api/v1/model-imports/$id"))
        }

    private fun parseImport(json: JSONObject): ModelImportState {
        return ModelImportState(
            id = json.getString("id"),
            status = json.optString("status"),
            kind = json.optString("kind"),
            filename = json.optString("filename"),
            downloaded = json.optLong("bytes_downloaded"),
            total = json.optLong("bytes_total"),
            progress = json.optDouble("progress", 0.0).toFloat().coerceIn(0f, 1f),
            targetPath = json.optString("target_path").takeIf { it.isNotBlank() },
            error = json.optString("error").takeIf { it.isNotBlank() }
        )
    }

    private suspend fun downloadPreview(context: Context, path: String) = withContext(Dispatchers.IO) {
        try {
            val connection = URL(absoluteUrl(context, path)).openConnection().apply {
                connectTimeout = 3000
                readTimeout = 5000
                useCaches = false
            }
            connection.getInputStream().use { BitmapFactory.decodeStream(it) }
        } catch (_: Exception) {
            null
        }
    }
}
