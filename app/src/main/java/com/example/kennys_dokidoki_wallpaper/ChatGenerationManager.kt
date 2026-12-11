package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * 画面が閉じられても、バックグラウンド（グローバルコルーチンスコープ）でAIからの返信を
 * 途切れずに受信してセッションを保存し続けるためのマネージャーよ☆
 */
object ChatGenerationManager {
    const val PREF_MAX_AUTO_RETRIES = "chat_max_auto_retries"
    const val DEFAULT_MAX_AUTO_RETRIES = 3
    const val MIN_MAX_AUTO_RETRIES = 0
    const val MAX_MAX_AUTO_RETRIES = 20

    fun getMaxAutoRetries(context: Context): Int {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        return prefs.getInt(PREF_MAX_AUTO_RETRIES, DEFAULT_MAX_AUTO_RETRIES)
            .coerceIn(MIN_MAX_AUTO_RETRIES, MAX_MAX_AUTO_RETRIES)
    }

    fun setMaxAutoRetries(context: Context, retries: Int) {
        val clamped = retries.coerceIn(MIN_MAX_AUTO_RETRIES, MAX_MAX_AUTO_RETRIES)
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_MAX_AUTO_RETRIES, clamped)
            .apply()
    }

    fun formatAutoRetriesSummary(context: Context): String {
        val retries = getMaxAutoRetries(context)
        return if (retries == 0) {
            "OFF（エラー時に自動再試行しない）"
        } else {
            "最大 ${retries} 回（空レスポンス・429・通信エラー時）"
        }
    }

    fun formatAutoRetriesShort(context: Context): String {
        val retries = getMaxAutoRetries(context)
        return if (retries == 0) "OFF" else "${retries}回"
    }

    fun showAutoRetryCountDialog(context: Context, onSaved: ((Int) -> Unit)? = null) {
        val dp = context.resources.displayMetrics.density
        var selectedRetries = getMaxAutoRetries(context)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((22 * dp).toInt(), (12 * dp).toInt(), (22 * dp).toInt(), (4 * dp).toInt())
        }

        val descView = TextView(context).apply {
            text = "空レスポンス・レート制限 (HTTP 429)・サーバー混雑・一時的な通信エラー時に自動で再試行する最大回数を設定します。0回にすると自動再試行をオフにします。"
            textSize = 13f
            alpha = 0.8f
            setPadding(0, 0, 0, (14 * dp).toInt())
        }
        root.addView(descView)

        val countLabel = TextView(context).apply {
            textSize = 22f
            setTypeface(Typeface.create("sans-serif", Typeface.BOLD))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val seekBar = SeekBar(context).apply {
            max = MAX_MAX_AUTO_RETRIES
            progress = selectedRetries
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (8 * dp).toInt()
                bottomMargin = (10 * dp).toInt()
            }
        }

        val minusBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "－"
            minWidth = 0
            minimumWidth = 0
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
        }
        val plusBtn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "＋"
            minWidth = 0
            minimumWidth = 0
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
        }

        fun syncUi(value: Int) {
            selectedRetries = value.coerceIn(MIN_MAX_AUTO_RETRIES, MAX_MAX_AUTO_RETRIES)
            countLabel.text = if (selectedRetries == 0) "OFF（0回）" else "${selectedRetries} 回"
            if (seekBar.progress != selectedRetries) {
                seekBar.progress = selectedRetries
            }
            minusBtn.isEnabled = selectedRetries > MIN_MAX_AUTO_RETRIES
            plusBtn.isEnabled = selectedRetries < MAX_MAX_AUTO_RETRIES
        }

        minusBtn.setOnClickListener { syncUi(selectedRetries - 1) }
        plusBtn.setOnClickListener { syncUi(selectedRetries + 1) }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) syncUi(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val stepperRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(minusBtn)
            addView(countLabel)
            addView(plusBtn)
        }
        root.addView(stepperRow)
        root.addView(seekBar)

        val presets = intArrayOf(0, 3, 5, 10, 15)
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        for (preset in presets) {
            val btn = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = if (preset == 0) "OFF" else "${preset}回"
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                insetTop = 0
                insetBottom = 0
                setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt())
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (3 * dp).toInt()
                    marginEnd = (3 * dp).toInt()
                }
                setOnClickListener { syncUi(preset) }
            }
            presetRow.addView(btn)
        }
        root.addView(presetRow)

        syncUi(selectedRetries)

        MaterialAlertDialogBuilder(context)
            .setTitle("エラー時の自動再試行回数")
            .setView(root)
            .setPositiveButton("保存") { _, _ ->
                setMaxAutoRetries(context, selectedRetries)
                val label = if (selectedRetries == 0) "OFF" else "${selectedRetries}回"
                Toast.makeText(context, "エラー時の自動再試行を $label に設定しました", Toast.LENGTH_SHORT).show()
                onSaved?.invoke(selectedRetries)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var activeJob: Job? = null
    private var activeConnection: HttpURLConnection? = null

    // 直前のジョブの遅延完了で、新しい生成の表示を壊さないための世代管理
    private var generationEpoch: Long = 0L
    private val interruptedEpochs = mutableSetOf<Long>()

    var isGenerating = false
        private set
    var activeSessionId: String? = null
        private set
    var activeAiNodeId: String? = null
        private set

    // 受信を監視するためのリスナー
    interface Listener {
        fun onProgress(
            text: String,
            isComplete: Boolean,
            modelName: String? = null,
            error: String? = null,
            nodeId: String? = null
        )
    }
    private val listeners = mutableListOf<Listener>()
    private var activeTree: ChatTree? = null
    private var activeImageUri: String? = null
    private var activeAiNode: ChatNode? = null
    private var activeAppContext: Context? = null

    fun currentTree(sessionId: String): ChatTree? =
        activeTree.takeIf { isGenerating && activeSessionId == sessionId }


    fun registerListener(listener: Listener) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun unregisterListener(listener: Listener) {
        listeners.remove(listener)
    }

    /**
     * 実行中の生成に中断を要求する。
     * 表示の最終確定は実行側の中断処理に任せ、ここでは確実に通信を切る。
     */
    fun cancelActiveGeneration(context: Context) {
        ChatReplyNotifications.abandon()
        activeConnection?.disconnectQuietly()
        val job = activeJob
        if (job != null) {
            interruptedEpochs.add(generationEpoch)
            job.cancel()
            return
        }
        // 実行中ジョブが無いのに途中状態だけ残ったときの保険
        isGenerating = false
        activeSessionId = null
        activeAiNodeId = null
        LlmForegroundService.stop(context)
    }

    // 生成を開始する
    fun startGeneration(
        context: Context,
        engine: String, // "CLOUD" or "LOCAL"
        sessionId: String,
        systemPrompt: String,
        chatTree: ChatTree,
        userNode: ChatNode,
        aiNode: ChatNode,
        imageUri: String? = null
    ) {
        // すでに動いていたら一度安全にキャンセル
        cancelActiveGeneration(context)

        val app = context.applicationContext
        isGenerating = true
        activeSessionId = sessionId
        activeAiNodeId = aiNode.id
        activeTree = chatTree
        activeImageUri = imageUri
        activeAiNode = aiNode
        activeAppContext = app
        ChatReplyNotifications.begin(sessionId, aiNode.id, imageUri)
        ChatRealtimeCloudSync.publishLiveStreamChunk(
            context = app,
            sessionId = sessionId,
            imageUri = imageUri,
            aiNode = aiNode,
            status = "streaming",
            force = true
        )

        // サービスを開始して、OSによるプロセスkillを防ぐのよ！
        LlmForegroundService.start(context)
        val epoch = ++generationEpoch
        activeJob = scope.launch {
            if (engine == "LOCAL") {
                runLocalResponse(app, epoch, sessionId, systemPrompt, chatTree, userNode, aiNode)
            } else {
                runCloudResponse(app, epoch, sessionId, systemPrompt, chatTree, userNode, aiNode)
            }
        }
    }

    private suspend fun runLocalResponse(
        context: Context,
        epoch: Long,
        sessionId: String,
        systemPrompt: String,
        chatTree: ChatTree,
        userNode: ChatNode,
        aiNode: ChatNode
    ) {
        val models = LocalModelManager.getAllModels(context)
        if (models.isEmpty()) {
            aiNode.text = "【エラー】モデルがダウンロードされていません。設定からダウンロードを実行してください。"
            saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true, error = "No local models")
            return
        }

        // 思考中アニメーション
        var tick = 0
        val thinkingJob = scope.launch {
            while (isActive) {
                delay(ChatPendingBubble.DOT_INTERVAL_MS)
                tick++
                aiNode.text = ChatPendingBubble.text(tick)
                notifyProgress(epoch, aiNode.text, false)
            }
        }

        try {
            // モデルが未ロードなら自動ロード
            if (!LlmInferenceEngine.isModelLoaded()) {
                aiNode.text = "📥 モデルをロードしています..."
                notifyProgress(epoch, aiNode.text, false)
                LlmForegroundService.updateNotification(context, "モデルをロード中... 🔄")

                val errorMsg = withContext(Dispatchers.IO) {
                    LlmInferenceEngine.autoLoadModelDetailed(context)
                }
                if (errorMsg != null) {
                    thinkingJob.cancel()
                    aiNode.text = "【エラー】モデルのロードに失敗しました。\n$errorMsg"
                    saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true, error = errorMsg)
                    return
                }
            }

            LlmForegroundService.start(context)
            LlmForegroundService.updateNotification(context, "${LlmInferenceEngine.loadedModelName} で推論中... 🧠✨")

            val history = getRecentHistory(chatTree, aiNode.parentId)
            val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val isSuggestEnabled = prefs.getBoolean("chat_suggest_reply", true)
            val mappedHistory = if (isSuggestEnabled && history.isNotEmpty() && history.last().isUser) {
                history.mapIndexed { index, node ->
                    if (index == history.lastIndex) {
                        node.copy(
                            text = ChatInstructionPolicy.applySuggestToUserText(
                                node.text,
                                true,
                                prefs.getString(ChatInstructionPolicy.SUGGEST_KEY, null),
                                prefs.getString("chat_suggest_custom_instructions", "") ?: ""
                            )
                        )
                    } else {
                        node
                    }
                }
            } else {
                history
            }
            val basePrompt = LlmInferenceEngine.buildChatPrompt(systemPrompt, mappedHistory)
            val prompt = ChatReasoningPolicy.applyLocalPrompt(
                basePrompt,
                LlmInferenceEngine.loadedModelName,
                ChatReasoningPolicy.Mode.fromPrefs(prefs)
            )

            // 最初の可視テキストが届くまで「返信中」表示を残しつつ、思考ブロックも追跡する
            var rawLocalOutput = ""
            var visibleStarted = false
            var reasoningStartedAt = 0L
            var tokenCount = 0

            withContext(Dispatchers.IO) {
                LlmInferenceEngine.generate(
                    prompt = prompt,
                    onToken = { token ->
                        scope.launch(Dispatchers.Main) {
                            if (epoch != generationEpoch || epoch in interruptedEpochs) {
                                return@launch
                            }
                            rawLocalOutput += token
                            tokenCount++
                            if (tokenCount % 10 == 0) {
                                LlmForegroundService.updateNotification(
                                    context,
                                    "生成中... ${tokenCount}トークン 🧠✨"
                                )
                            }
                            val extracted = ChatReasoningPolicy.extract(
                                "",
                                rawLocalOutput,
                                ChatReasoningPolicy.StreamStage.STREAMING
                            )
                            if (extracted.phase != ChatReasoningPolicy.Phase.NONE) {
                                if (reasoningStartedAt == 0L) {
                                    reasoningStartedAt = android.os.SystemClock.elapsedRealtime()
                                }
                                aiNode.reasoningText = extracted.reasoning
                                aiNode.reasoningPhase = extracted.phase
                                if (extracted.phase == ChatReasoningPolicy.Phase.FINISHED && aiNode.reasoningDurationMs == null) {
                                    aiNode.reasoningDurationMs = (android.os.SystemClock.elapsedRealtime() - reasoningStartedAt).coerceAtLeast(1L)
                                }
                            }
                            val visible = extracted.visibleContent
                            if (!visibleStarted) {
                                if (visible.isBlank()) {
                                    if (extracted.phase != ChatReasoningPolicy.Phase.NONE) {
                                        notifyProgress(epoch, aiNode.text, false)
                                    }
                                    return@launch
                                }
                                visibleStarted = true
                                thinkingJob.cancel()
                            }
                            aiNode.text = visible
                            ChatReplyNotifications.content(context, aiNode.id, token)
                            notifyProgress(epoch, aiNode.text, false)
                        }
                    },
                    onComplete = {
                        scope.launch(Dispatchers.Main) {
                            if (epoch != generationEpoch || epoch in interruptedEpochs) {
                                return@launch
                            }
                            thinkingJob.cancel()
                            val extracted = ChatReasoningPolicy.extract(
                                "",
                                rawLocalOutput,
                                ChatReasoningPolicy.StreamStage.COMPLETED
                            )
                            if (extracted.reasoning.isNotBlank()) {
                                aiNode.reasoningText = extracted.reasoning
                                aiNode.reasoningPhase = ChatReasoningPolicy.Phase.FINISHED
                                if (reasoningStartedAt > 0L && aiNode.reasoningDurationMs == null) {
                                    aiNode.reasoningDurationMs = (android.os.SystemClock.elapsedRealtime() - reasoningStartedAt).coerceAtLeast(1L)
                                }
                            } else {
                                aiNode.reasoningPhase = ChatReasoningPolicy.Phase.NONE
                            }
                            aiNode.text = extracted.visibleContent
                            aiNode.modelName = LlmInferenceEngine.loadedModelName
                            saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true)
                            LlmForegroundService.updateNotification(context, "推論完了 ✅ (${tokenCount}トークン)")
                            
                            Handler(Looper.getMainLooper()).postDelayed({
                                LlmForegroundService.stop(context)
                            }, 2000)
                        }
                    },
                    onError = { errorMsg ->
                        scope.launch(Dispatchers.Main) {
                            if (epoch != generationEpoch || epoch in interruptedEpochs) {
                                return@launch
                            }
                            thinkingJob.cancel()
                            if (ChatInterruptPolicy.isPendingPlaceholder(aiNode.text)) {
                                aiNode.text = "【エラー】推論プロセスで不具合が発生しました: $errorMsg"
                            }
                            saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true, error = errorMsg)
                        }
                    }
                )
            }
        } catch (cancel: CancellationException) {
            thinkingJob.cancel()
            finishInterrupted(context, sessionId, chatTree, aiNode, epoch)
            throw cancel
        } catch (e: Exception) {
            thinkingJob.cancel()
            aiNode.text = "【エラー】推論実行中に例外が発生しました: ${e.message}"
            saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true, error = e.message ?: "返信処理に失敗しました")
        }
    }

    private suspend fun runCloudResponse(
        context: Context,
        epoch: Long,
        sessionId: String,
        systemPrompt: String,
        chatTree: ChatTree,
        userNode: ChatNode,
        aiNode: ChatNode
    ) {
        var tick = 0
        aiNode.text = ChatPendingBubble.text(tick)
        notifyProgress(epoch, aiNode.text, false)
        val thinkingJob = scope.launch {
            while (isActive) {
                delay(ChatPendingBubble.DOT_INTERVAL_MS)
                tick++
                aiNode.text = ChatPendingBubble.text(tick)
                notifyProgress(epoch, aiNode.text, false)
            }
        }

        try {
            val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            val provider = prefs.getString("chat_cloud_provider", "GROK") ?: "GROK"
            
            var apiKey = ""
            var apiUrl = ""
            var modelName = ""
            
            if (provider == "OPENROUTER") {
                apiKey = OpenRouterManager.getActiveApiKey(context) ?: ""
                apiUrl = "https://openrouter.ai/api/v1/chat/completions"
                modelName = prefs.getString("chat_openrouter_model", "deepseek/deepseek-v4-flash:free") ?: "deepseek/deepseek-v4-flash:free"
            } else {
                apiKey = prefs.getString("xai_api_key", "")?.trim() ?: ""
                if (apiKey.isNotEmpty() && !apiKey.startsWith("xai-")) apiKey = "xai-$apiKey"
                apiUrl = "https://api.x.ai/v1/chat/completions"
                modelName = "grok-2-1212"
            }

            if (apiKey.isEmpty()) {
                thinkingJob.cancel()
                aiNode.text = "【エラー】${provider}のAPIキーが未設定です。"
                saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true, error = "API key missing")
                return
            }

            LlmForegroundService.updateNotification(context, "$modelName で返信を生成中... 🧠✨")

            val history = getRecentHistory(chatTree, aiNode.parentId)
            val isSuggestEnabled = prefs.getBoolean("chat_suggest_reply", true)
            
            val jsonArray = JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", systemPrompt))
            }
            for (i in history.indices) {
                val msg = history[i]
                val contentText = ChatInstructionPolicy.applySuggestToUserText(
                    msg.text,
                    isSuggestEnabled && i == history.lastIndex && msg.isUser,
                    prefs.getString(ChatInstructionPolicy.SUGGEST_KEY, null),
                    prefs.getString("chat_suggest_custom_instructions", "") ?: ""
                )
                jsonArray.put(JSONObject().put("role", if (msg.isUser) "user" else "assistant").put("content", contentText))
            }

            val requestBody = JSONObject().apply {
                put("messages", jsonArray)
                put("model", modelName)
                put("stream", true)
                if (provider == "OPENROUTER") {
                    OpenRouterRouting.apply(prefs, modelName, this)
                    ChatReasoningPolicy.applyOpenRouter(prefs, modelName, this)
                }
            }

            val maxAutoRetries = getMaxAutoRetries(context)
            val retryBackoffsMs = longArrayOf(2_000L, 4_000L, 7_000L)
            var finalStream = ChatReplyStreamState()
            var cloudOutcome: Triple<ChatReasoningPolicy.ExtractedReasoning, Long?, Boolean>? = null
            var terminalErrorText: String? = null
            var terminalErrorRaw: String? = null

            for (attempt in 0..maxAutoRetries) {
                if (epoch != generationEpoch || epoch in interruptedEpochs) {
                    return
                }
                val stream = ChatReplyStreamState()
                finalStream = stream
                var retryReason: String? = null
                var retryAfterMs: Long? = null

                val attemptOutcome = withContext(Dispatchers.IO) {
                    var rawReply = ""
                    var rawReasoning = ""
                    var reasoningStartedAt = 0L
                    var visibleStarted = false
                    var conn: HttpURLConnection? = null
                    try {
                        val url = URL(apiUrl)
                        conn = url.openConnection() as HttpURLConnection
                        // 中断要求から強制切断できるよう捕まえておく
                        activeConnection = conn
                        conn.apply {
                            requestMethod = "POST"
                            setRequestProperty("Authorization", "Bearer $apiKey")
                            setRequestProperty("Content-Type", "application/json")
                            if (provider == "OPENROUTER") {
                                setRequestProperty("HTTP-Referer", "https://github.com/example/android-toolkits")
                                setRequestProperty("X-Title", "Android Toolkits")
                            }
                            doOutput = true
                        }

                        OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(requestBody.toString()) }

                        val code = conn.responseCode
                        if (code == 200) {
                            // 「返信中」表示は最初の可視文字が届くまで残す
                            var usageCounted = false
                            val reader = conn.inputStream.bufferedReader()
                            reader.useLines { lines ->
                                lines.forEach { line ->
                                    if (!isActive) return@useLines
                                    if (line.startsWith("data: ")) {
                                        val data = line.substring(6).trim()
                                        if (data == "[DONE]") {
                                            stream.done()
                                            return@forEach
                                        }

                                        try {
                                            val json = JSONObject(data)
                                            if (!json.isNull("error")) {
                                                stream.fail()
                                                return@forEach
                                            }
                                            val choice = json.optJSONArray("choices")?.optJSONObject(0) ?: return@forEach
                                            stream.finishReason(if (choice.isNull("finish_reason")) { null } else { choice.optString("finish_reason") })
                                            val delta = choice.optJSONObject("delta") ?: return@forEach

                                            val reasoningDelta = ChatReasoningPolicy.reasoningDeltaFromChunk(delta)
                                            if (reasoningDelta.isNotEmpty()) {
                                                if (reasoningStartedAt == 0L) {
                                                    reasoningStartedAt = android.os.SystemClock.elapsedRealtime()
                                                }
                                                rawReasoning += reasoningDelta
                                                if (!usageCounted) {
                                                    usageCounted = true
                                                    if (provider == "OPENROUTER") {
                                                        OpenRouterManager.countFreeUsage(context, apiKey, modelName)
                                                    }
                                                }
                                                val extracted = ChatReasoningPolicy.extract(
                                                    rawReasoning,
                                                    rawReply,
                                                    ChatReasoningPolicy.StreamStage.STREAMING
                                                )
                                                withContext(Dispatchers.Main) {
                                                    if (epoch != generationEpoch || epoch in interruptedEpochs) {
                                                        return@withContext
                                                    }
                                                    aiNode.reasoningText = extracted.reasoning
                                                    aiNode.reasoningPhase = extracted.phase
                                                    notifyProgress(epoch, aiNode.text, false)
                                                }
                                            }

                                            if (delta.has("content") && !delta.isNull("content")) {
                                                val content = delta.getString("content")
                                                if (content.isEmpty()) {
                                                    return@forEach
                                                }
                                                rawReply += content
                                                if (!usageCounted) {
                                                    // 1文字でも受け取れば無料枠を消費したとみなす。停止しても減らす
                                                    usageCounted = true
                                                    if (provider == "OPENROUTER") {
                                                        OpenRouterManager.countFreeUsage(context, apiKey, modelName)
                                                    }
                                                }
                                                val extracted = ChatReasoningPolicy.extract(
                                                    rawReasoning,
                                                    rawReply,
                                                    ChatReasoningPolicy.StreamStage.STREAMING
                                                )
                                                if (extracted.phase != ChatReasoningPolicy.Phase.NONE && reasoningStartedAt == 0L) {
                                                    reasoningStartedAt = android.os.SystemClock.elapsedRealtime()
                                                }
                                                val finishedMs = if (
                                                    extracted.phase == ChatReasoningPolicy.Phase.FINISHED &&
                                                    reasoningStartedAt > 0L
                                                ) {
                                                    (android.os.SystemClock.elapsedRealtime() - reasoningStartedAt).coerceAtLeast(1L)
                                                } else {
                                                    null
                                                }
                                                val visible = extracted.visibleContent
                                                if (!visibleStarted) {
                                                    if (visible.isBlank()) {
                                                        if (extracted.phase != ChatReasoningPolicy.Phase.NONE) {
                                                            withContext(Dispatchers.Main) {
                                                                if (epoch != generationEpoch || epoch in interruptedEpochs) {
                                                                    return@withContext
                                                                }
                                                                aiNode.reasoningText = extracted.reasoning
                                                                aiNode.reasoningPhase = extracted.phase
                                                                notifyProgress(epoch, aiNode.text, false)
                                                            }
                                                        }
                                                        return@forEach
                                                    }
                                                    visibleStarted = true
                                                    thinkingJob.cancel()
                                                }

                                                withContext(Dispatchers.Main) {
                                                    if (epoch != generationEpoch || epoch in interruptedEpochs) {
                                                        return@withContext
                                                    }
                                                    if (extracted.phase != ChatReasoningPolicy.Phase.NONE) {
                                                        aiNode.reasoningText = extracted.reasoning
                                                        aiNode.reasoningPhase = extracted.phase
                                                        if (finishedMs != null && aiNode.reasoningDurationMs == null) {
                                                            aiNode.reasoningDurationMs = finishedMs
                                                        }
                                                    }
                                                    aiNode.text = visible
                                                    ChatReplyNotifications.content(context, aiNode.id, content)
                                                    notifyProgress(epoch, visible, false)
                                                }
                                            }
                                        } catch (e: Exception) {
                                            // パースエラー無視
                                        }
                                    }
                                }
                            }
                        } else {
                            val errorMsg = conn.errorStream?.bufferedReader()?.readText() ?: "Unknown error"
                            val retryHeaderSec = conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
                            if (retryHeaderSec != null && retryHeaderSec in 1L..15L) {
                                retryAfterMs = retryHeaderSec * 1000L
                            }
                            if ((code == 429 || code == 502 || code == 503 || code == 504) && attempt < maxAutoRetries) {
                                retryReason = if (code == 429) "レート制限 (HTTP 429)" else "サーバー混雑 (HTTP $code)"
                                return@withContext null
                            }
                            val retryNote = if (attempt > 0) "（自動再試行${attempt}回後）" else ""
                            terminalErrorText = when (code) {
                                429 -> "【エラー】リクエストが制限されました (HTTP 429)$retryNote。\n対象のモデルは現在、一時的に利用制限がかかっています。"
                                401 -> "【エラー】認証に失敗しました (HTTP 401)。"
                                404 -> "【エラー】指定されたモデルが見つかりません (HTTP 404)。"
                                else -> "【エラー】通信エラーが発生しました (Code: $code)$retryNote: $errorMsg"
                            }
                            terminalErrorRaw = errorMsg
                            return@withContext null
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (e: Exception) {
                        if (!visibleStarted && attempt < maxAutoRetries && epoch == generationEpoch && epoch !in interruptedEpochs) {
                            retryReason = "通信エラー (${e.javaClass.simpleName})"
                            return@withContext null
                        }
                        val retryNote = if (attempt > 0) "（自動再試行${attempt}回後）" else ""
                        terminalErrorText = "【エラー】通信エラー$retryNote: ${e.message}"
                        terminalErrorRaw = e.message ?: "返信処理に失敗しました"
                        return@withContext null
                    } finally {
                        conn?.disconnectQuietly()
                        if (activeConnection === conn) {
                            activeConnection = null
                        }
                    }
                    val finalExtracted = ChatReasoningPolicy.extract(
                        rawReasoning,
                        rawReply,
                        ChatReasoningPolicy.StreamStage.COMPLETED
                    )
                    val finalDuration = if (reasoningStartedAt > 0L) {
                        (android.os.SystemClock.elapsedRealtime() - reasoningStartedAt).coerceAtLeast(1L)
                    } else {
                        null
                    }
                    Triple(finalExtracted, finalDuration, true)
                }

                if (attemptOutcome != null) {
                    val replyText = attemptOutcome.first.visibleContent
                    if (stream.completed(replyText)) {
                        cloudOutcome = attemptOutcome
                        break
                    }
                    if (replyText.isBlank() && attempt < maxAutoRetries) {
                        retryReason = "空レスポンス"
                    } else {
                        cloudOutcome = attemptOutcome
                        break
                    }
                }

                if (retryReason != null && attempt < maxAutoRetries) {
                    val waitMs = retryAfterMs ?: retryBackoffsMs[attempt.coerceAtMost(retryBackoffsMs.lastIndex)]
                    val nextAttempt = attempt + 1
                    LlmForegroundService.updateNotification(
                        context,
                        "$modelName $retryReason のため自動再試行中 ($nextAttempt/$maxAutoRetries)..."
                    )
                    aiNode.reasoningText = ""
                    aiNode.reasoningPhase = ChatReasoningPolicy.Phase.NONE
                    aiNode.reasoningDurationMs = null
                    aiNode.text = "${ChatPendingBubble.text(tick)}\n（$retryReason のため自動再試行 $nextAttempt/$maxAutoRetries...）"
                    notifyProgress(epoch, aiNode.text, false)
                    delay(waitMs)
                } else {
                    break
                }
            }

            thinkingJob.cancel()
            if (cloudOutcome != null) {
                val (finalExtracted, finalDuration, _) = cloudOutcome
                if (finalExtracted.reasoning.isNotBlank()) {
                    aiNode.reasoningText = finalExtracted.reasoning
                    aiNode.reasoningPhase = ChatReasoningPolicy.Phase.FINISHED
                    if (aiNode.reasoningDurationMs == null && finalDuration != null) {
                        aiNode.reasoningDurationMs = finalDuration
                    }
                } else {
                    aiNode.reasoningPhase = ChatReasoningPolicy.Phase.NONE
                }
                val fullReply = finalExtracted.visibleContent
                aiNode.text = fullReply
                aiNode.modelName = modelName
                val error = if (finalStream.completed(fullReply)) {
                    null
                } else {
                    val retryNote = if (maxAutoRetries > 0) "（自動再試行${maxAutoRetries}回後）" else ""
                    "返信が空か、正常終了を確認できませんでした$retryNote。"
                }
                if (error != null) {
                    aiNode.text = fullReply + "\n【エラー】$error"
                }
                saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true, error = error)
            } else if (terminalErrorText != null) {
                aiNode.text = terminalErrorText
                aiNode.modelName = modelName
                saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true, error = terminalErrorRaw ?: terminalErrorText)
            }

        } catch (cancel: CancellationException) {
            thinkingJob.cancel()
            finishInterrupted(context, sessionId, chatTree, aiNode, epoch)
            throw cancel
        } catch (e: Exception) {
            thinkingJob.cancel()
            aiNode.text = "【エラー】システムエラーが発生しました: ${e.message}"
            saveAndNotify(epoch, context, sessionId, chatTree, aiNode, isComplete = true, error = e.message ?: "返信処理に失敗しました")
        } finally {
            if (activeConnection !== null) {
                activeConnection?.disconnectQuietly()
                activeConnection = null
            }
        }
    }

    /** ユーザーによる中断で確定する。部分出力は保持し、出力前なら中断マーカーにする。 */
    private fun finishInterrupted(
        context: Context,
        sessionId: String,
        chatTree: ChatTree,
        aiNode: ChatNode,
        epoch: Long
    ) {
        if (!aiNode.reasoningText.isNullOrBlank()) {
            aiNode.reasoningPhase = ChatReasoningPolicy.Phase.FINISHED
        } else {
            aiNode.reasoningPhase = ChatReasoningPolicy.Phase.NONE
        }
        aiNode.text = ChatInterruptPolicy.interruptedBubbleText(aiNode.text)
        ChatSessionManager.saveSessionData(context, sessionId, chatTree)
        ChatRealtimeCloudSync.finishLiveStream(
            context = context,
            sessionId = sessionId,
            imageUri = activeImageUri,
            aiNode = aiNode,
            status = "done"
        )
        ChatRealtimeCloudSync.schedulePushSessions(context, immediate = true)
        scope.launch(Dispatchers.Main) {
            if (epoch != generationEpoch) return@launch
            val finishedNodeId = activeAiNodeId
            isGenerating = false
            activeSessionId = null
            activeAiNodeId = null
            activeImageUri = null
            activeAiNode = null
            LlmForegroundService.stop(context)
            listeners.forEach {
                it.onProgress(aiNode.text, isComplete = true, modelName = aiNode.modelName, error = null, nodeId = finishedNodeId)
            }
        }

        // ローカル推論はネイティブ側を止められないため、遅れてきた完了通知で
        // 中断表示を上書きされないよう、この世代の印は残したままにする。
    }

    private fun HttpURLConnection.disconnectQuietly() {
        runCatching { disconnect() }
    }

    /** サジェスト再生成などで、対象ノードまでの直近履歴が必要なときに使う。 */
    fun recentHistory(chatTree: ChatTree, startNodeId: String?): List<ChatNode> =
        getRecentHistory(chatTree, startNodeId)

    private fun getRecentHistory(chatTree: ChatTree, startNodeId: String?): List<ChatNode> {
        val history = mutableListOf<ChatNode>()
        var trace = startNodeId
        while (trace != null) {
            val node = chatTree.nodes[trace]
            if (node != null) {
                history.add(0, node)
                trace = node.parentId
            } else break
        }
        return history.takeLast(10)
    }

    private fun saveAndNotify(
        epoch: Long,
        context: Context,
        sessionId: String,
        chatTree: ChatTree,
        aiNode: ChatNode,
        isComplete: Boolean,
        error: String? = null
    ) {
        if (isComplete && error == null) {
            ChatSuggestionParser.applyTo(aiNode)
        }

        // ディスクに即時保存
        ChatSessionManager.saveSessionData(context, sessionId, chatTree)
        if (isComplete) {
            ChatRealtimeCloudSync.finishLiveStream(
                context = context,
                sessionId = sessionId,
                imageUri = activeImageUri,
                aiNode = aiNode,
                status = if (error == null) "done" else "error"
            )
            ChatRealtimeCloudSync.schedulePushSessions(context, immediate = true)
        }
        
        // メインスレッドでリスナー通知＆クリーンアップ
        scope.launch(Dispatchers.Main) {
            if (epoch != generationEpoch || epoch in interruptedEpochs) return@launch

            // リスナーが停止アイコンや発光を戻せるよう、通知前に生成中フラグを落とす
            val finishedNodeId = activeAiNodeId
            if (isComplete) {
                if (error == null) {
                    ChatReplyNotifications.complete(context, aiNode.id)
                } else {
                    ChatReplyNotifications.abandon()
                }
                activeTree = null
                isGenerating = false
                activeSessionId = null
                activeAiNodeId = null
                activeImageUri = null
                activeAiNode = null
                LlmForegroundService.stop(context)
            }
            listeners.forEach {
                it.onProgress(aiNode.text, isComplete, modelName = aiNode.modelName, error = error, nodeId = finishedNodeId)
            }
        }
    }

    private fun notifyProgress(epoch: Long, text: String, isComplete: Boolean) {
        if (!isComplete && epoch == generationEpoch) {
            val app = activeAppContext
            val sid = activeSessionId
            val node = activeAiNode
            if (app != null && !sid.isNullOrBlank() && node != null) {
                ChatRealtimeCloudSync.publishLiveStreamChunk(
                    context = app,
                    sessionId = sid,
                    imageUri = activeImageUri,
                    aiNode = node,
                    status = "streaming",
                    force = false
                )
            }
        }
        scope.launch(Dispatchers.Main) {
            if (epoch != generationEpoch) return@launch
            listeners.forEach {
                it.onProgress(text, isComplete, nodeId = activeAiNodeId)
            }
        }
    }

}
