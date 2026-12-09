package com.example.kennys_dokidoki_wallpaper

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * ローカルLLM推論（Llamatik / MediaPipe）は APK 軽量化のため削除済み。
 * 既存呼び出し元との互換性を保ちつつ、誤って呼ばれた場合はクラウド推論利用を案内する。
 */
object LlmInferenceEngine {

    private const val REMOVED_MESSAGE =
        "ローカルLLM推論機能は軽量化のため削除されました。OpenRouter 等のクラウド推論をご利用ください。"

    enum class ModelState {
        UNLOADED,
        LOADING,
        LOADED,
        ERROR
    }

    var modelState: ModelState = ModelState.UNLOADED
        private set

    var loadedModelName: String? = null
        private set

    var lastErrorMessage: String? = null
        private set

    suspend fun loadModelDetailed(context: Context, modelFile: File): String? {
        modelState = ModelState.UNLOADED
        loadedModelName = null
        lastErrorMessage = REMOVED_MESSAGE
        return REMOVED_MESSAGE
    }

    fun unloadModel() {
        modelState = ModelState.UNLOADED
        loadedModelName = null
    }

    fun isModelLoaded(): Boolean = false

    suspend fun generate(
        prompt: String,
        onToken: (String) -> Unit,
        onComplete: () -> Unit,
        onError: (String) -> Unit
    ) {
        withContext(Dispatchers.Main) {
            onError(REMOVED_MESSAGE)
        }
    }

    fun buildChatPrompt(systemPrompt: String, history: List<ChatNode>): String {
        val sb = StringBuilder()
        sb.append("<|im_start|>system\n")
        sb.append(systemPrompt)
        sb.append("<|im_end|>\n")
        for (msg in history) {
            val role = if (msg.isUser) "user" else "assistant"
            sb.append("<|im_start|>$role\n")
            sb.append(msg.text)
            sb.append("<|im_end|>\n")
        }
        sb.append("<|im_start|>assistant\n")
        return sb.toString()
    }

    suspend fun autoLoadModelDetailed(context: Context): String? {
        lastErrorMessage = REMOVED_MESSAGE
        return REMOVED_MESSAGE
    }

    suspend fun autoLoadModel(context: Context): Boolean = false
}
