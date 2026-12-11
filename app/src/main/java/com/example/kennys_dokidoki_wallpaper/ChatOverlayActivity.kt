package com.example.kennys_dokidoki_wallpaper

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.random.Random
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.core.view.ViewCompat
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textview.MaterialTextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** 
 * 上部をフェードアウト（透明化）させるためのカスタムレイアウト
 */
class FadingLayout @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    var fadeEnabled = false
    var fadeStart = 300f
    var fadeHeight = 50f

    private val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (fadeEnabled && ev.y < (fadeStart + fadeHeight)) {
            // フェードエリア内なら、子ビュー（RecyclerView）にイベントを渡さないわ！
            return true 
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (fadeEnabled && event.y < (fadeStart + fadeHeight)) {
            // ここでイベントを吸収！目隠しエリアを触ってもチャットは動かさないわよ☆
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!fadeEnabled) {
            super.dispatchDraw(canvas)
            return
        }
        val saveLayer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        super.dispatchDraw(canvas)

        val gradient = LinearGradient(
            0f, fadeStart,
            0f, fadeStart + fadeHeight,
            intArrayOf(0x00000000, 0xFF000000.toInt()),
            null,
            Shader.TileMode.CLAMP
        )
        maskPaint.shader = gradient
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
        canvas.restoreToCount(saveLayer)
    }
}

// --- データモデル ---
data class ChatDisplayItem(
    val node: ChatNode,
    val siblingIndex: Int,
    val siblingCount: Int
)

// --- アダプター ---
class ChatAdapter(
    private val messages: List<ChatDisplayItem>,
    private val onRegenerate: (ChatNode) -> Unit,
    private val onEditUser: (ChatNode) -> Unit,
    private val onNavigateBranch: (ChatNode, Int) -> Unit,
    private val onSelectSuggestion: (String) -> Unit,
    private val onRetrySuggestions: (ChatNode) -> Unit
) : RecyclerView.Adapter<ChatAdapter.ViewHolder>() {

    /** 再生成を押されてから結果が返るまでのノードID。この間はローディング表示にする。 */
    var retryingSuggestionNodeId: String? = null
    companion object {
        const val PAYLOAD_STREAM = "stream"
    }

    private var bubbleOpacity: Int = 60
    private var bubbleWidth: Int = 670
    private val manualReasoningOverrides = mutableMapOf<String, ChatReasoningPolicy.AccordionState>()

    init {
        setHasStableIds(true)
    }

    private fun effectiveReasoningPhase(node: ChatNode): ChatReasoningPolicy.Phase {
        if (node.reasoningPhase == ChatReasoningPolicy.Phase.THINKING) {
            val active = ChatGenerationManager.isGenerating &&
                ChatGenerationManager.activeAiNodeId == node.id
            return if (active) {
                ChatReasoningPolicy.Phase.THINKING
            } else {
                ChatReasoningPolicy.Phase.FINISHED
            }
        }
        if (node.reasoningPhase == ChatReasoningPolicy.Phase.FINISHED || !node.reasoningText.isNullOrBlank()) {
            return ChatReasoningPolicy.Phase.FINISHED
        }
        return ChatReasoningPolicy.Phase.NONE
    }

    private fun bindReasoningSection(holder: ViewHolder, node: ChatNode) {
        val phase = effectiveReasoningPhase(node)
        val reasoning = node.reasoningText?.trim().orEmpty()
        if (phase == ChatReasoningPolicy.Phase.NONE || (reasoning.isEmpty() && phase != ChatReasoningPolicy.Phase.THINKING)) {
            holder.layoutReasoningSection.visibility = View.GONE
            holder.btnReasoningHeader.setOnClickListener(null)
            return
        }

        holder.layoutReasoningSection.visibility = View.VISIBLE
        holder.tvReasoningHeader.text = ChatReasoningPolicy.headerLabel(phase, node.reasoningDurationMs)
        holder.tvReasoningBody.text = reasoning

        val state = ChatReasoningPolicy.resolveAccordion(phase, manualReasoningOverrides[node.id])
        val expanded = state == ChatReasoningPolicy.AccordionState.EXPANDED && reasoning.isNotEmpty()
        holder.layoutReasoningBody.visibility = if (expanded) View.VISIBLE else View.GONE
        holder.ivReasoningChevron.rotation = if (expanded) 180f else 0f

        holder.btnReasoningHeader.setOnClickListener {
            val currentPhase = effectiveReasoningPhase(node)
            val currentState = ChatReasoningPolicy.resolveAccordion(
                currentPhase,
                manualReasoningOverrides[node.id]
            )
            val next = if (currentState == ChatReasoningPolicy.AccordionState.EXPANDED) {
                ChatReasoningPolicy.AccordionState.COLLAPSED
            } else {
                ChatReasoningPolicy.AccordionState.EXPANDED
            }
            manualReasoningOverrides[node.id] = next
            val pos = holder.bindingAdapterPosition
            if (pos in messages.indices) {
                notifyItemChanged(pos)
            }
        }
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.any { it == PAYLOAD_STREAM }) {
            bindStreamingPayload(holder, messages[position].node)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    fun bindStreamingPayload(holder: ViewHolder, node: ChatNode) {
        if (node.isUser) {
            holder.textUser.text = node.text
            holder.itemView.requestLayout()
            return
        }
        bindReasoningSection(holder, node)
        val visible = ChatSuggestionParser.visibleText(node.text)
        val hasReasoning = effectiveReasoningPhase(node) != ChatReasoningPolicy.Phase.NONE
        if (hasReasoning && ChatPendingBubble.isPending(visible)) {
            holder.textAi.text = ""
            holder.textAi.visibility = View.GONE
        } else {
            holder.textAi.visibility = View.VISIBLE
            holder.textAi.text = visible
        }
        val streaming = (ChatGenerationManager.isGenerating && ChatGenerationManager.activeAiNodeId == node.id) ||
            node.text.startsWith("思考中") ||
            node.text.startsWith("推論中") ||
            ChatPendingBubble.isPending(node.text) ||
            node.text.startsWith("🧠") ||
            node.text.startsWith("📥")
        holder.btnAiRegen.visibility = if (streaming) View.GONE else View.VISIBLE
        holder.btnAiCopy.visibility = if (streaming) View.GONE else View.VISIBLE
        bindSuggestionViews(holder, node, isLastMessage = true)
        holder.itemView.requestLayout()
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        val pos = holder.bindingAdapterPosition
        if (pos !in messages.indices) return
        onBindViewHolder(holder, pos)
    }

    override fun onViewRecycled(holder: ViewHolder) {
        stopSuggestPulse(holder)
        super.onViewRecycled(holder)
    }

    private fun bindSuggestionViews(holder: ViewHolder, node: ChatNode, isLastMessage: Boolean) {
        val prefs = holder.itemView.context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean("chat_suggest_reply", true)
        val generatingThis = ChatGenerationManager.isGenerating &&
            ChatGenerationManager.activeAiNodeId == node.id
        val phase = ChatSuggestionUiPolicy.phase(
            enabled = enabled,
            isLastMessage = isLastMessage,
            isUser = node.isUser,
            generatingThis = generatingThis,
            retryingThis = retryingSuggestionNodeId == node.id,
            rawText = node.text,
            suggestionA = node.suggestionA,
            suggestionB = node.suggestionB,
            suggestionC = node.suggestionC
        )
        when (phase) {
            ChatSuggestionUiPolicy.Phase.HIDDEN -> {
                stopSuggestPulse(holder)
                holder.layoutSuggestions.visibility = View.GONE
            }
            ChatSuggestionUiPolicy.Phase.GENERATING -> {
                holder.layoutSuggestions.visibility = View.VISIBLE
                holder.layoutSuggestLoading.visibility = View.VISIBLE
                holder.layoutSuggestChoices.visibility = View.GONE
                holder.btnSuggestRetry.visibility = View.GONE
                holder.tvSuggestLoading.text = ChatSuggestionUiPolicy.LOADING_LABEL
                startSuggestPulse(holder)
            }
            ChatSuggestionUiPolicy.Phase.FAILED -> {
                // 返信は終わったのに候補が取れなかった。履歴から作り直すボタンだけ出す
                stopSuggestPulse(holder)
                holder.layoutSuggestions.visibility = View.VISIBLE
                holder.layoutSuggestLoading.visibility = View.GONE
                holder.layoutSuggestChoices.visibility = View.GONE
                holder.btnSuggestRetry.visibility = View.VISIBLE
                holder.btnSuggestRetry.text = ChatSuggestionUiPolicy.RETRY_LABEL
                holder.btnSuggestRetry.setOnClickListener { onRetrySuggestions(node) }
            }
            ChatSuggestionUiPolicy.Phase.READY -> {
                stopSuggestPulse(holder)
                holder.layoutSuggestions.visibility = View.VISIBLE
                holder.layoutSuggestLoading.visibility = View.GONE
                holder.btnSuggestRetry.visibility = View.GONE
                holder.layoutSuggestChoices.visibility = View.VISIBLE
                holder.btnSuggestA.text = node.suggestionA?.let { "A: $it" }.orEmpty()
                holder.btnSuggestB.text = node.suggestionB?.let { "B: $it" }.orEmpty()
                holder.btnSuggestC.text = node.suggestionC?.let { "C: $it" }.orEmpty()
                holder.btnSuggestA.visibility = if (node.suggestionA.isNullOrBlank()) View.GONE else View.VISIBLE
                holder.btnSuggestB.visibility = if (node.suggestionB.isNullOrBlank()) View.GONE else View.VISIBLE
                holder.btnSuggestC.visibility = if (node.suggestionC.isNullOrBlank()) View.GONE else View.VISIBLE
                holder.btnSuggestA.setOnClickListener { onSelectSuggestion(node.suggestionA ?: "") }
                holder.btnSuggestB.setOnClickListener { onSelectSuggestion(node.suggestionB ?: "") }
                holder.btnSuggestC.setOnClickListener { onSelectSuggestion(node.suggestionC ?: "") }
            }
        }
    }

    private fun startSuggestPulse(holder: ViewHolder) {
        if (holder.suggestPulse?.isRunning == true) return
        stopSuggestPulse(holder)
        val views = listOf(
            holder.tvSuggestLoading,
            holder.suggestSkelA,
            holder.suggestSkelB,
            holder.suggestSkelC
        )
        val anims = views.mapIndexed { index, view ->
            ObjectAnimator.ofFloat(view, View.ALPHA, 0.35f, 1f).apply {
                duration = 650
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                startDelay = index * 90L
            }
        }
        holder.suggestPulse = AnimatorSet().apply {
            playTogether(anims)
            start()
        }
    }

    private fun stopSuggestPulse(holder: ViewHolder) {
        holder.suggestPulse?.cancel()
        holder.suggestPulse = null
        holder.tvSuggestLoading.alpha = 1f
        holder.suggestSkelA.alpha = 1f
        holder.suggestSkelB.alpha = 1f
        holder.suggestSkelC.alpha = 1f
    }

    override fun getItemId(position: Int): Long {
        return messages[position].node.id.hashCode().toLong()
    }

    fun setBubbleOpacity(opacity: Int) {
        this.bubbleOpacity = opacity
        notifyDataSetChanged()
    }

    fun setBubbleWidth(width: Int) {
        this.bubbleWidth = width
        notifyDataSetChanged()
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val containerAi: LinearLayout = view.findViewById(R.id.container_ai)
        val bubbleAi: LinearLayout = view.findViewById(R.id.bubble_ai)
        val layoutReasoningSection: LinearLayout = view.findViewById(R.id.layout_reasoning_section)
        val btnReasoningHeader: LinearLayout = view.findViewById(R.id.btn_reasoning_header)
        val tvReasoningHeader: TextView = view.findViewById(R.id.tv_reasoning_header)
        val ivReasoningChevron: ImageView = view.findViewById(R.id.iv_reasoning_chevron)
        val layoutReasoningBody: LinearLayout = view.findViewById(R.id.layout_reasoning_body)
        val tvReasoningBody: TextView = view.findViewById(R.id.tv_reasoning_body)
        val textAi: TextView = view.findViewById(R.id.text_message_ai)
        val imageAi: ImageView = view.findViewById(R.id.image_message_ai)
        val btnAiPrev: TextView = view.findViewById(R.id.btn_ai_prev)
        val btnAiNext: TextView = view.findViewById(R.id.btn_ai_next)
        val tvAiBranch: TextView = view.findViewById(R.id.tv_ai_branch)
        val btnAiRegen: TextView = view.findViewById(R.id.btn_ai_regenerate)
        val btnAiCopy: TextView = view.findViewById(R.id.btn_ai_copy)
        val layoutSuggestions: LinearLayout = view.findViewById(R.id.layout_suggestions)
        val layoutSuggestLoading: LinearLayout = view.findViewById(R.id.layout_suggest_loading)
        val layoutSuggestChoices: LinearLayout = view.findViewById(R.id.layout_suggest_choices)
        val tvSuggestLoading: TextView = view.findViewById(R.id.tv_suggest_loading)
        val suggestSkelA: View = view.findViewById(R.id.suggest_skel_a)
        val suggestSkelB: View = view.findViewById(R.id.suggest_skel_b)
        val suggestSkelC: View = view.findViewById(R.id.suggest_skel_c)
        val btnSuggestA: TextView = view.findViewById(R.id.btn_suggest_a)
        val btnSuggestB: TextView = view.findViewById(R.id.btn_suggest_b)
        val btnSuggestC: TextView = view.findViewById(R.id.btn_suggest_c)
        val btnSuggestRetry: TextView = view.findViewById(R.id.btn_suggest_retry)
        var suggestPulse: AnimatorSet? = null

        val containerUser: LinearLayout = view.findViewById(R.id.container_user)
        val textUser: TextView = view.findViewById(R.id.text_message_user)
        val btnUserEdit: TextView = view.findViewById(R.id.btn_user_edit)
        val btnUserPrev: TextView = view.findViewById(R.id.btn_user_prev)
        val btnUserNext: TextView = view.findViewById(R.id.btn_user_next)
        val tvUserBranch: TextView = view.findViewById(R.id.tv_user_branch)
        val btnUserCopy: TextView = view.findViewById(R.id.btn_user_copy)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chat_message, parent, false)
        return ViewHolder(view)
    }

    private fun copyToClipboard(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("chat_message", text)
        clipboard.setPrimaryClip(clip)
        Toast.makeText(context, "クリップボードにコピーしました。", Toast.LENGTH_SHORT).show()
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = messages[position]
        val node = item.node
        val alpha = (bubbleOpacity * 2.55).toInt().coerceIn(0, 255)
        
        val density = holder.itemView.context.resources.displayMetrics.density
        val maxWidthPx = (bubbleWidth * density).toInt()

        if (node.isUser) {
            holder.containerAi.visibility = View.GONE
            holder.containerUser.visibility = View.VISIBLE
            
            holder.textUser.text = node.text
            holder.textUser.background.alpha = alpha
            
            holder.textUser.maxWidth = maxWidthPx
            holder.textUser.minWidth = maxWidthPx
            holder.containerUser.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                width = maxWidthPx
            }

            holder.btnUserEdit.setOnClickListener { onEditUser(node) }
            holder.btnUserCopy.setOnClickListener { copyToClipboard(holder.itemView.context, node.text) }

            if (item.siblingCount > 1) {
                holder.tvUserBranch.visibility = View.VISIBLE
                holder.btnUserPrev.visibility = View.VISIBLE
                holder.btnUserNext.visibility = View.VISIBLE
                holder.tvUserBranch.text = "${item.siblingIndex + 1}/${item.siblingCount}"
                holder.btnUserPrev.setOnClickListener { onNavigateBranch(node, item.siblingIndex - 1) }
                holder.btnUserNext.setOnClickListener { onNavigateBranch(node, item.siblingIndex + 1) }
                
                holder.btnUserPrev.alpha = if (item.siblingIndex > 0) 1.0f else 0.3f
                holder.btnUserNext.alpha = if (item.siblingIndex < item.siblingCount - 1) 1.0f else 0.3f
                holder.btnUserPrev.isEnabled = item.siblingIndex > 0
                holder.btnUserNext.isEnabled = item.siblingIndex < item.siblingCount - 1
            } else {
                holder.tvUserBranch.visibility = View.GONE
                holder.btnUserPrev.visibility = View.GONE
                holder.btnUserNext.visibility = View.GONE
            }

        } else {
            holder.containerAi.visibility = View.VISIBLE
            holder.containerUser.visibility = View.GONE
            
            // HTMLの<img>タグ、またはMarkdownの![...] (url) をパースして画像があれば表示するわよ！
            val imgRegex = "(?i)<img[^>]+src=\"([^\"]+)\"[^>]*>".toRegex()
            val mdImgRegex = """!\[.*?\]\((.*?)\)""".toRegex()
            
            var imageUrl: String? = null
            var cleanText = node.text
            
            val htmlMatch = imgRegex.find(node.text)
            if (htmlMatch != null) {
                imageUrl = htmlMatch.groups[1]?.value
                cleanText = node.text.replace(imgRegex, "").trim()
            } else {
                val mdMatch = mdImgRegex.find(node.text)
                if (mdMatch != null) {
                    imageUrl = mdMatch.groups[1]?.value
                    cleanText = node.text.replace(mdImgRegex, "").trim()
                }
            }
            
            if (!imageUrl.isNullOrEmpty()) {
                holder.imageAi.visibility = View.VISIBLE
                com.bumptech.glide.Glide.with(holder.itemView.context)
                    .load(imageUrl)
                    .into(holder.imageAi)
                
                holder.imageAi.setOnClickListener {
                    val context = holder.itemView.context
                    val dialog = android.app.Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                    val frameLayout = android.widget.FrameLayout(context).apply {
                        setBackgroundColor(android.graphics.Color.BLACK)
                        layoutParams = android.view.ViewGroup.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                    val fullImageView = android.widget.ImageView(context).apply {
                        layoutParams = android.widget.FrameLayout.LayoutParams(
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                        )
                        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                        adjustViewBounds = true
                    }
                    com.bumptech.glide.Glide.with(context)
                        .load(imageUrl)
                        .into(fullImageView)
                    
                    frameLayout.addView(fullImageView)
                    
                    val closeListener = android.view.View.OnClickListener {
                        dialog.dismiss()
                    }
                    fullImageView.setOnClickListener(closeListener)
                    frameLayout.setOnClickListener(closeListener)
                    
                    dialog.setContentView(frameLayout)
                    dialog.show()
                }
            } else {
                holder.imageAi.visibility = View.GONE
                holder.imageAi.setOnClickListener(null)
            }
            bindReasoningSection(holder, node)
            val displayText = ChatSuggestionParser.visibleText(cleanText)
            val hasReasoning = effectiveReasoningPhase(node) != ChatReasoningPolicy.Phase.NONE

            if (hasReasoning && ChatPendingBubble.isPending(displayText)) {
                holder.textAi.text = ""
                holder.textAi.visibility = View.GONE
            } else {
                holder.textAi.visibility = View.VISIBLE
                // モデル名がある場合は小さく表示するわよ！
                if (node.modelName != null && !displayText.startsWith("推論中") && !ChatPendingBubble.isPending(displayText) && !displayText.startsWith("🧠 推論中") && !displayText.startsWith("📥 モデルをロード")) {
                    val ssb = SpannableStringBuilder(displayText)
                    ssb.append("\n\n")
                    val start = ssb.length
                    ssb.append("via ${node.modelName}")
                    ssb.setSpan(ForegroundColorSpan(Color.GRAY), start, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(RelativeSizeSpan(0.7f), start, ssb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    holder.textAi.text = ssb
                } else {
                    holder.textAi.text = displayText
                }
            }
            holder.bubbleAi.background.alpha = alpha
            
            holder.textAi.maxWidth = maxWidthPx
            holder.textAi.minWidth = maxWidthPx
            holder.containerAi.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                width = maxWidthPx
            }

            holder.btnAiRegen.setOnClickListener { onRegenerate(node) }
            holder.btnAiCopy.setOnClickListener { copyToClipboard(holder.itemView.context, displayText) }
            
            if ((ChatGenerationManager.isGenerating && ChatGenerationManager.activeAiNodeId == node.id) ||
                node.text.startsWith("思考中") ||
                node.text.startsWith("推論中") ||
                ChatPendingBubble.isPending(node.text) ||
                node.text.startsWith("🧠") ||
                node.text.startsWith("📥")
            ) {
                holder.btnAiRegen.visibility = View.GONE
                holder.btnAiCopy.visibility = View.GONE
            } else {
                holder.btnAiRegen.visibility = View.VISIBLE
                holder.btnAiCopy.visibility = View.VISIBLE
            }

            if (item.siblingCount > 1) {
                holder.tvAiBranch.visibility = View.VISIBLE
                holder.btnAiPrev.visibility = View.VISIBLE
                holder.btnAiNext.visibility = View.VISIBLE
                holder.tvAiBranch.text = "${item.siblingIndex + 1}/${item.siblingCount}"
                holder.btnAiPrev.setOnClickListener { onNavigateBranch(node, item.siblingIndex - 1) }
                holder.btnAiNext.setOnClickListener { onNavigateBranch(node, item.siblingIndex + 1) }
                
                holder.btnAiPrev.alpha = if (item.siblingIndex > 0) 1.0f else 0.3f
                holder.btnAiNext.alpha = if (item.siblingIndex < item.siblingCount - 1) 1.0f else 0.3f
                holder.btnAiPrev.isEnabled = item.siblingIndex > 0
                holder.btnAiNext.isEnabled = item.siblingIndex < item.siblingCount - 1
            } else {
                holder.tvAiBranch.visibility = View.GONE
                holder.btnAiPrev.visibility = View.GONE
                holder.btnAiNext.visibility = View.GONE
            }

            bindSuggestionViews(holder, node, isLastMessage = position == messages.size - 1)
        }
    }
    override fun getItemCount() = messages.size
}

/** セッション選択用のアダプター */
class ChatSessionAdapter(
    private val sessions: List<Pair<String, String>>,
    private val onSelect: (String, String) -> Unit,
    private val onMenuClick: (String, String, View) -> Unit
) : RecyclerView.Adapter<ChatSessionAdapter.ViewHolder>() {
    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tv_session_name)
        val btnMenu: ImageButton = view.findViewById(R.id.btn_session_menu)
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chat_session, parent, false)
        return ViewHolder(view)
    }
    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val (id, name) = sessions[position]
        holder.tvName.text = name
        holder.itemView.setOnClickListener { onSelect(id, name) }
        holder.btnMenu.setOnClickListener { onMenuClick(id, name, it) }
    }
    override fun getItemCount() = sessions.size
}

private const val TOOL_FINDER_ACTION = "TOOL_FINDER"

class ChatOverlayActivity : androidx.appcompat.app.AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener, ChatGenerationManager.Listener {

    private val OPENROUTER_API_URL = "https://openrouter.ai/api/v1/chat/completions"

    /** OpenRouter未選択時に使う既定モデル */
    private val DEFAULT_OPENROUTER_MODEL = "deepseek/deepseek-v4-flash:free"

    private var chatTree = ChatTree(mutableMapOf(), null)
    private val displayMessages = mutableListOf<ChatDisplayItem>()
    private lateinit var adapter: ChatAdapter
    
    private val coroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val replyNoticeOwner = Any()
    private var replyChatResumed = false
    private var replySessionPinned: String? = null
    private var currentChatId: String? = null
        set(value) {
            field = value
            if (replyChatResumed) {
                ChatReplyNotifications.viewing(this, replyNoticeOwner, value)
            }
        }

    private val replyPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        ChatReplyNotifications.configure(this, if (granted) { ChatReplyNoticePolicy.Setting.ON } else { ChatReplyNoticePolicy.Setting.OFF })
        if (!granted) {
            Toast.makeText(this, "通知はOFFです。Androidの設定から通知を許可できます。", Toast.LENGTH_LONG).show()
        }
    }

    /** 直近の読み込みで閲覧位置の復元まで済ませたか。壁紙変更時の末尾スクロール抑止用 */
    private var lastLoadScheduledViewportRestore = false
    private var currentImageEntry: ImageEntry? = null

    /** タグごとに発動させる性格（バリエーション名）の選択結果 */
    private var activeTagVariants = mutableMapOf<String, String>()

    /** 同じ画像に対して選択UIを二重に表示しないためのガード */
    private var variantPickerShownForImage: String? = null

    private lateinit var tvOpenRouterCounter: TextView
    private var openRouterBalanceLabel: OpenRouterBalanceLabel? = null

    /** 残数表記の左に出す「現在のモデル」ボタン。タップでモデル選択を開く */
    private lateinit var btnCurrentModel: TextView

    private lateinit var chatInput: EditText
    private lateinit var btnSend: ImageButton
    private lateinit var btnGenerateFirstUserLine: ImageButton
    private lateinit var btnOptions: ImageButton
    private var btnCloudRefresh: ImageButton? = null
    private var cloudRefreshAnim: ObjectAnimator? = null
    private var cloudSyncInFlight: Boolean = false
    private var personaPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    // 別端末生成のライブ受信（Drive Live Stream Watch）用状態
    private var liveWatchJob: Job? = null
    private var liveWatchSessionId: String? = null
    private var liveWatchNodeId: String? = null
    private var liveTargetText: String = ""
    private var liveDisplayedLen: Int = 0
    private val liveTypewriterHandler = Handler(Looper.getMainLooper())
    private val liveTypewriterRunnable = object : Runnable {
        override fun run() {
            val nodeId = liveWatchNodeId ?: return
            val node = chatTree.nodes[nodeId] ?: return
            val target = liveTargetText
            if (liveDisplayedLen < target.length) {
                val remaining = target.length - liveDisplayedLen
                val step = when {
                    remaining > 180 -> 14
                    remaining > 80 -> 8
                    remaining > 24 -> 4
                    else -> 2
                }
                liveDisplayedLen = (liveDisplayedLen + step).coerceAtMost(target.length)
                node.text = target.substring(0, liveDisplayedLen)
                val idx = displayMessages.indexOfLast { it.node.id == nodeId }
                if (idx >= 0) {
                    applyStreamingItemChange(idx)
                }
                if (liveDisplayedLen < target.length && replyChatResumed && liveWatchJob?.isActive == true) {
                    liveTypewriterHandler.postDelayed(this, 36L)
                }
            }
        }
    }
    private var firstUserLineGenerationJob: Job? = null
    private var firstUserLineGenerationToken = 0L
    private var isGeneratingFirstUserLine = false
    private lateinit var recyclerView: RecyclerView
    private val chatStick = ChatStickToBottom()
    private var userScrollingChat = false
    private var bottomScrollSeq = 0
    private var viewportRestoreSeq = 0

    /** チャット画面のダイアログ類だけ本物の Material Design 3（Google公式アプリ風）を当てるためのコンテキスト */
    private val md3Context: Context by lazy {
        ContextThemeWrapper(this, com.google.android.material.R.style.Theme_Material3_Dark_NoActionBar)
    }

    private fun md3Color(attr: Int): Int = MaterialColors.getColor(md3Context, attr, 0)

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private fun updateCounter() {
        openRouterBalanceLabel?.refresh()
        refreshCurrentModelButton()
    }

    private fun toggleReasoningMode() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val next = ChatReasoningPolicy.toggle(prefs)
        val label = if (next == ChatReasoningPolicy.Mode.ENABLED) {
            "推論をONにしました（${ChatReasoningPolicy.Effort.fromPrefs(prefs).label}）。"
        } else {
            "推論をOFFにしました。"
        }
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
    }

    /** 残数表記の左の「現在のモデル」ボタンを最新化する。OpenRouter以外のエンジンでは隠す */
    private fun refreshCurrentModelButton() {
        if (!::btnCurrentModel.isInitialized) {
            return
        }
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD")
        val provider = prefs.getString("chat_cloud_provider", "GROK")
        if (engine != "CLOUD" || provider != "OPENROUTER") {
            btnCurrentModel.visibility = View.GONE
            return
        }
        val modelId = prefs.getString("chat_openrouter_model", DEFAULT_OPENROUTER_MODEL)
        btnCurrentModel.text = modelDisplayName(modelId)
        btnCurrentModel.visibility = View.VISIBLE
    }

    /** モデルIDの表示名。キャッシュ済み一覧にあれば人間 readable な名前、無ければIDそのもの */
    private fun modelDisplayName(modelId: String?): String {
        if (modelId == null) {
            return getString(R.string.model_current_none)
        }
        if (openRouterModels.none { it.id == modelId }) {
            loadCachedOpenRouterModels()
        }
        return openRouterModels.firstOrNull { it.id == modelId }?.name ?: modelId
    }

    // タップ判定用
    private var tapCount: Int = 0
    private val tapTimeout: Long = 350L
    private val tapTimeoutHandler = Handler(Looper.getMainLooper())
    private var lastTapTime: Long = 0
    private val tapRunnable = Runnable {
        if (tapCount >= 2) {
            executeTapAction(tapCount)
        }
        tapCount = 0
    }

    private var holdRunnable: Runnable? = null
    private val holdTimeout = 400L
    private var longPressRunnable: Runnable? = null
    private val longPress1sTimeout = 1000L
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private val TOUCH_TOLERANCE = 50f

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        ev?.let {
            when (it.action) {
                MotionEvent.ACTION_DOWN -> {
                    val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_SHOW_SET_NAME")
                    intent.setPackage(packageName)
                    sendBroadcast(intent)

                    tapTimeoutHandler.removeCallbacks(tapRunnable)
                    
                    downX = it.x
                    downY = it.y
                    downTime = System.currentTimeMillis()

                    if (tapCount == 1 && (downTime - lastTapTime) <= tapTimeout) {
                        holdRunnable = Runnable {
                            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                            val action = prefs.getString("action_tap_2_hold", "NONE") ?: "NONE"
                            executeActionString(action)
                            tapCount = 0
                        }
                        tapTimeoutHandler.postDelayed(holdRunnable!!, holdTimeout)
                    } else if (tapCount == 2 && (downTime - lastTapTime) <= tapTimeout) {
                        holdRunnable = Runnable {
                            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                            val action = prefs.getString("action_tap_3_hold", "NONE") ?: "NONE"
                            executeActionString(action)
                            tapCount = 0
                        }
                        tapTimeoutHandler.postDelayed(holdRunnable!!, holdTimeout)
                    } else {
                        if ((downTime - lastTapTime) > tapTimeout) {
                            tapCount = 0
                        }
                        if (tapCount == 0) {
                            longPressRunnable = Runnable {
                                val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                                val action = prefs.getString("action_hold_2s", "NONE") ?: "NONE"
                                executeActionString(action)
                                tapCount = 0
                            }
                            tapTimeoutHandler.postDelayed(longPressRunnable!!, longPress1sTimeout)
                        }
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = it.x - downX
                    val dy = it.y - downY
                    val distance = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                    if (distance > TOUCH_TOLERANCE) {
                        holdRunnable?.let { r -> tapTimeoutHandler.removeCallbacks(r); holdRunnable = null }
                        longPressRunnable?.let { r -> tapTimeoutHandler.removeCallbacks(r); longPressRunnable = null }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdRunnable?.let { r -> tapTimeoutHandler.removeCallbacks(r); holdRunnable = null }
                    longPressRunnable?.let { r -> tapTimeoutHandler.removeCallbacks(r); longPressRunnable = null }
                    if (it.action == MotionEvent.ACTION_UP) {
                        val dx = it.x - downX
                        val dy = it.y - downY
                        val distance = Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                        
                        if (distance <= TOUCH_TOLERANCE && (System.currentTimeMillis() - downTime) < 300L) {
                            val currentTime = System.currentTimeMillis()
                            if (currentTime - lastTapTime > tapTimeout) {
                                tapCount = 1
                            } else {
                                tapCount++
                            }
                            lastTapTime = currentTime
                            tapTimeoutHandler.postDelayed(tapRunnable, tapTimeout)
                        }
                    }
                }
                else -> {}
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun executeTapAction(count: Int) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val defaultAction = when (count) {
            2 -> "NEXT_IMAGE"
            3 -> "NEXT_SET"
            else -> "NONE"
        }
        val action = prefs.getString("action_tap_$count", defaultAction) ?: "NONE"
        executeActionString(action)
    }

    private fun executeActionString(action: String) {
        if (action == "TOGGLE_AI_CHAT") {
            finish()
        } else if (action == "EDIT_TAGS") {
            // チャット表示中の画像を直接開く。壁紙サービス経由だと
            // 登録壁紙の画像になり、生成画像の閲覧から来た場合に
            // 別画像のタグ編集が開いてしまう。
            val entry = currentImageEntry
            if (entry == null) {
                Toast.makeText(this, "表示中の画像がありません。", Toast.LENGTH_SHORT).show()
                return
            }
            startActivity(Intent(this, ImageTagEditorActivity::class.java).apply {
                putExtra("IMAGE_URI", entry.uri.toString())
            })
        } else if (action == TOOL_FINDER_ACTION) {
            Toast.makeText(this, "ツールファインダーはホーム画面で利用できます。", Toast.LENGTH_SHORT).show()
        } else if (action != "NONE") {
            val intent = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_EXECUTE_ACTION")
            intent.setPackage(packageName)
            intent.putExtra("action_string", action)
            sendBroadcast(intent)
        }
    }

    private val wallpaperChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED") {
                runOnUiThread {
                    persistCurrentChatLink()
                    currentChatId?.let { ChatSessionManager.saveSessionData(this@ChatOverlayActivity, it, chatTree) }
                    DataManager.loadData(this@ChatOverlayActivity)
                    val previousChatId = currentChatId
                    loadCurrentSession()
                    val restored = lastLoadScheduledViewportRestore
                    lastLoadScheduledViewportRestore = false
                    if (currentChatId != previousChatId) {
                        if (!restored) {
                            chatStick.stickForNewContent()
                            scrollChatToBottom(force = true)
                        }
                    } else if (!restored) {
                        followChatIfStuck()
                    }
                }
            }
        }
    }

    private fun hideKeyboard() {
        val view = this.currentFocus
        if (view != null) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    private fun chatDistanceFromBottomPx(): Int {
        if (!::recyclerView.isInitialized) return 0
        return ChatAutoScrollPolicy.distanceFromBottom(
            recyclerView.computeVerticalScrollRange(),
            recyclerView.computeVerticalScrollOffset(),
            recyclerView.computeVerticalScrollExtent()
        )
    }

    private fun isUserInteractingWithChat(): Boolean {
        if (userScrollingChat) return true
        if (!::recyclerView.isInitialized) return false
        return recyclerView.scrollState == RecyclerView.SCROLL_STATE_DRAGGING
    }

    private fun cancelPendingBottomScroll() {
        bottomScrollSeq++
        if (::recyclerView.isInitialized) {
            recyclerView.removeCallbacks(tuneChatToBottomRunnable)
        }
    }

    private val tuneChatToBottomRunnable = Runnable {
        if (!::recyclerView.isInitialized) return@Runnable
        if (isUserInteractingWithChat()) return@Runnable
        if (recyclerView.scrollState == RecyclerView.SCROLL_STATE_DRAGGING) return@Runnable
        if (displayMessages.isEmpty()) return@Runnable
        val last = displayMessages.size - 1
        val lastView = recyclerView.layoutManager?.findViewByPosition(last) ?: return@Runnable
        val dy = lastView.bottom - (recyclerView.height - recyclerView.paddingBottom)
        if (dy != 0) recyclerView.scrollBy(0, dy)
    }

    private fun scrollChatToBottom(force: Boolean = false) {
        if (!::recyclerView.isInitialized) return
        if (displayMessages.isEmpty()) return
        if (isUserInteractingWithChat()) return
        if (!force && !shouldMoveChatWithGeneration()) return
        val seq = ++bottomScrollSeq
        val last = displayMessages.size - 1
        recyclerView.scrollToPosition(last)
        recyclerView.removeCallbacks(tuneChatToBottomRunnable)
        recyclerView.post {
            if (seq != bottomScrollSeq) return@post
            tuneChatToBottomRunnable.run()
        }
    }

    private fun shouldMoveChatWithGeneration(): Boolean {
        return ChatAutoScrollPolicy.shouldFollowStreamingNewLine(
            userInteracting = isUserInteractingWithChat(),
            distanceFromBottomPx = chatDistanceFromBottomPx(),
            followThresholdPx = chatStick.rejoinThresholdPx
        )
    }

    private fun lastVisibleChatPosition(): Int {
        if (!::recyclerView.isInitialized) return RecyclerView.NO_POSITION
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return RecyclerView.NO_POSITION
        return lm.findLastVisibleItemPosition()
    }

    private fun captureChatViewport(): ChatAutoScrollPolicy.ViewportAnchor? {
        if (!::recyclerView.isInitialized) return null
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return null
        val position = lm.findFirstVisibleItemPosition()
        if (position == RecyclerView.NO_POSITION) return null
        val child = lm.findViewByPosition(position) ?: recyclerView.getChildAt(0) ?: return null
        val offsetPx = child.top - recyclerView.paddingTop
        return ChatAutoScrollPolicy.ViewportAnchor(position, offsetPx)
    }

    private fun restoreChatViewport(anchor: ChatAutoScrollPolicy.ViewportAnchor) {
        if (!::recyclerView.isInitialized) return
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val child = lm.findViewByPosition(anchor.position)
        if (child != null) {
            val dy = ChatAutoScrollPolicy.scrollByToRestoreChild(
                currentTop = child.top,
                paddingTop = recyclerView.paddingTop,
                savedOffsetPx = anchor.offsetPx
            )
            if (dy != 0) recyclerView.scrollBy(0, dy)
        } else if (anchor.position in displayMessages.indices) {
            recyclerView.scrollToPosition(anchor.position)
        }
    }

    private fun restoreChatViewportAfterLayout(anchor: ChatAutoScrollPolicy.ViewportAnchor) {
        if (!::recyclerView.isInitialized) return
        val seq = ++viewportRestoreSeq
        fun runRestore() {
            if (seq != viewportRestoreSeq) return
            if (isUserInteractingWithChat()) return
            restoreChatViewport(anchor)
        }
        recyclerView.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View?,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int
            ) {
                recyclerView.removeOnLayoutChangeListener(this)
                runRestore()
            }
        })
        recyclerView.post {
            runRestore()
            recyclerView.post { runRestore() }
        }
    }

    /**
     * 閲覧位置をチャットごとに保存する。端末に書くので再起動後も残る。
     * 先頭メッセージのIDと位置・ずれ・末尾にいたかを残す。
     */
    private fun saveChatViewport() {
        val chatId = currentChatId ?: return
        val anchor = captureChatViewport()
        val nodeId = anchor?.let { displayMessages.getOrNull(it.position)?.node?.id }
        val atBottom = chatDistanceFromBottomPx() <= chatStick.rejoinThresholdPx
        ChatSessionManager.saveViewport(
            this, chatId,
            ChatSessionManager.ChatViewport(
                nodeId, anchor?.position ?: 0, anchor?.offsetPx ?: 0, atBottom
            )
        )
    }

    /**
     * 保存した閲覧位置から再開する。メッセージが消えていたら近い位置へ寄せる。
     * 末尾にいた・記録なし・空なら今まで通り末尾へ。
     */
    private fun restoreSavedChatViewport(sessionId: String) {
        lastLoadScheduledViewportRestore = true
        cancelPendingBottomScroll()
        val saved = ChatSessionManager.loadViewport(this, sessionId)
        if (saved == null || saved.atBottom || displayMessages.isEmpty()) {
            chatStick.stickForNewContent()
            scrollChatToBottom(force = true)
            return
        }
        var index = if (saved.nodeId != null) {
            displayMessages.indexOfFirst { it.node.id == saved.nodeId }
        } else {
            -1
        }
        if (index < 0) {
            index = saved.position.coerceIn(0, displayMessages.lastIndex)
        }
        chatStick.release()
        restoreChatViewportAfterLayout(ChatAutoScrollPolicy.ViewportAnchor(index, saved.offsetPx))
    }

    private fun followChatIfStuck() {
        if (shouldMoveChatWithGeneration()) {
            scrollChatToBottom()
        } else {
            cancelPendingBottomScroll()
        }
    }

    private fun applyStreamingItemChange(index: Int) {
        if (!::adapter.isInitialized) return

        val follow = ChatAutoScrollPolicy.shouldFollowStreamingNewLine(
            userInteracting = isUserInteractingWithChat(),
            distanceFromBottomPx = chatDistanceFromBottomPx(),
            followThresholdPx = chatStick.rejoinThresholdPx
        )
        val holder = if (::recyclerView.isInitialized) {
            recyclerView.findViewHolderForAdapterPosition(index) as? ChatAdapter.ViewHolder
        } else {
            null
        }
        val bind = ChatAutoScrollPolicy.shouldBindStreamingText(
            itemIsAttached = holder != null,
            lastVisiblePosition = lastVisibleChatPosition(),
            changedIndex = index
        )
        if (!bind) {
            if (follow) {
                viewportRestoreSeq++
                scrollChatToBottom(force = true)
            } else {
                cancelPendingBottomScroll()
            }
            return
        }
        // ストリーミングで吹き出しが成長する前の高さを記憶しておく。
        // ドラッグ中もストリーミング本文は更新（テキストは伸びる）させたいが、
        // 改行のたびに表示位置がずれるのは防ぐため、成長分だけ後で打ち消す。
        val preHeight = holder?.itemView?.height ?: -1
        if (holder != null && index in displayMessages.indices) {
            adapter.bindStreamingPayload(holder, displayMessages[index].node)
        }
        adapter.notifyItemChanged(index, ChatAdapter.PAYLOAD_STREAM)
        if (follow) {
            viewportRestoreSeq++
            scrollChatToBottom(force = true)
        } else {
            cancelPendingBottomScroll()
            if (holder != null && preHeight >= 0) {
                compensateStreamingGrowth(holder, preHeight)
            }
        }
    }

    /**
     * ストリーミングで吹き出しが成長した分だけビューポートを打ち消しスクロールし、
     * ユーザーが見ている位置を保つ。ドラッグ中もストリーミングは更新させつつ、
     * 「改行のたびに表示がずれる」のを防ぐための仕組み。
     *
     * 吹き出しの「高さの増加分(growth)」は、ユーザーの指スクロールの影響を一切受けない
     * 純粋な値なので、これを基準にする。stackFromEnd では最後尾アイテムが成長すると
     * 手前が上へずれるため、成長分だけ scrollBy(0, -growth) で戻せば見ている位置が安定する。
     * 慣性スクロール中も打ち消す：指を離したあとのフリングで残り速度がある状態で改行が
     * 来ても、RecyclerView 側でフリングが継続するので、見ている文は動かない。
     */
    private fun compensateStreamingGrowth(holder: RecyclerView.ViewHolder, preHeight: Int) {
        if (!::recyclerView.isInitialized) return
        val view = holder.itemView
        val seq = ++viewportRestoreSeq
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View?, left: Int, top: Int, right: Int, bottom: Int,
                oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
            ) {
                if (seq != viewportRestoreSeq) {
                    view.removeOnLayoutChangeListener(this)
                    return
                }
                view.removeOnLayoutChangeListener(this)
                val growth = view.height - preHeight
                if (ChatAutoScrollPolicy.shouldCompensateStreamingGrowth(growth)) {
                    recyclerView.scrollBy(0, -growth)
                }
            }
        }
        view.addOnLayoutChangeListener(listener)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        replySessionPinned = savedInstanceState?.getString(ChatReplyNotifications.EXTRA_SESSION)
            ?: intent.getStringExtra(ChatReplyNotifications.EXTRA_SESSION)
        applyPinnedChatWindowCover()
        setContentView(R.layout.activity_chat_overlay)
        applyPinnedChatWindowCover()

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root_layout)) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            
            findViewById<View>(R.id.btn_close_chat).let {
                val lp = it.layoutParams as ViewGroup.MarginLayoutParams
                lp.topMargin = systemBars.top + (16 * resources.displayMetrics.density).toInt()
                it.layoutParams = lp
            }
            findViewById<View>(R.id.btn_options).let {
                val lp = it.layoutParams as ViewGroup.MarginLayoutParams
                lp.topMargin = systemBars.top + (16 * resources.displayMetrics.density).toInt()
                it.layoutParams = lp
            }

            findViewById<View>(R.id.bottom_controls_container).let {
                val lp = it.layoutParams as ViewGroup.MarginLayoutParams
                val bottomPadding = if (imeInsets.bottom > systemBars.bottom) {
                    imeInsets.bottom + (8 * resources.displayMetrics.density).toInt()
                } else {
                    systemBars.bottom + (6 * resources.displayMetrics.density).toInt()
                }
                lp.bottomMargin = bottomPadding
                it.layoutParams = lp
            }
            
            insets
        }

        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.registerOnSharedPreferenceChangeListener(this)

        val personaPrefs = getSharedPreferences("user_persona_prefs", Context.MODE_PRIVATE)
        val pListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (!ChatRealtimeCloudSync.isApplyingRemote && key != null && key in ChatRealtimeCloudSync.WATCHED_PERSONA_KEYS) {
                ChatRealtimeCloudSync.schedulePushConfig(this@ChatOverlayActivity)
            }
        }
        personaPrefsListener = pListener
        personaPrefs.registerOnSharedPreferenceChangeListener(pListener)

        val filter = IntentFilter("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED")
        ContextCompat.registerReceiver(this, wallpaperChangeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        recyclerView = findViewById(R.id.chat_recycler_view)
        recyclerView.isFocusable = false
        recyclerView.isFocusableInTouchMode = false
        recyclerView.itemAnimator = null

        val density = resources.displayMetrics.density
        chatStick.leaveThresholdPx = (4 * density).toInt().coerceAtLeast(8)
        chatStick.rejoinThresholdPx = (12 * density).toInt().coerceAtLeast(24)
        
        val layoutManager = LinearLayoutManager(this).apply {
            stackFromEnd = true
        }
        recyclerView.layoutManager = layoutManager
        
        adapter = ChatAdapter(
            displayMessages,
            onRegenerate = { node ->
                regenerateResponse(node, recyclerView)
            },
            onEditUser = { node ->
                showEditUserMessageDialog(node, recyclerView)
            },
            onNavigateBranch = { node, newIndex ->
                navigateBranch(node, newIndex)
                chatStick.stickForNewContent()
                scrollChatToBottom(force = true)
            },
            onSelectSuggestion = { text ->
                sendSuggestedMessage(text)
            },
            onRetrySuggestions = { node ->
                retrySuggestions(node)
            }
        )
        recyclerView.adapter = adapter

        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        userScrollingChat = true
                        viewportRestoreSeq++
                        cancelPendingBottomScroll()
                        chatStick.onUserMoved(chatDistanceFromBottomPx(), allowRejoin = false)
                    }
                    RecyclerView.SCROLL_STATE_SETTLING -> {
                        if (userScrollingChat) {
                            chatStick.onUserMoved(chatDistanceFromBottomPx(), allowRejoin = false)
                        }
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        if (userScrollingChat) {
                            chatStick.onUserMoved(chatDistanceFromBottomPx(), allowRejoin = true)
                        }
                        userScrollingChat = false
                        saveChatViewport()
                        if (ChatGenerationManager.isGenerating &&
                            ::adapter.isInitialized &&
                            displayMessages.isNotEmpty()
                        ) {
                            val follow = shouldMoveChatWithGeneration()
                            val last = displayMessages.lastIndex
                            val bind = ChatAutoScrollPolicy.shouldBindStreamingText(
                                itemIsAttached = recyclerView.findViewHolderForAdapterPosition(last) != null,
                                lastVisiblePosition = lastVisibleChatPosition(),
                                changedIndex = last
                            )
                            val anchor = if (!follow) captureChatViewport() else null
                            if (bind) {
                                adapter.notifyItemChanged(last, ChatAdapter.PAYLOAD_STREAM)
                            }
                            if (follow) {
                                viewportRestoreSeq++
                                scrollChatToBottom(force = true)
                            } else {
                                cancelPendingBottomScroll()
                                if (anchor != null) restoreChatViewportAfterLayout(anchor)
                            }
                        }
                    }
                }
            }

            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (!userScrollingChat && rv.scrollState != RecyclerView.SCROLL_STATE_DRAGGING) return
                if (dy < 0) {
                    cancelPendingBottomScroll()
                }
                chatStick.onUserMoved(chatDistanceFromBottomPx(), allowRejoin = false)
            }
        })

        try {
            TagManager.loadTags(this)
            DataManager.loadData(this)
            UserPersonaManager.loadPersonas(this)
            MemoryManager.loadMemories(this)
            loadCurrentSession()
        } catch (e: Exception) {
            Log.e("ChatOverlay", "loadCurrentSession failed", e)
        }

        val btnClose = findViewById<ImageButton>(R.id.btn_close_chat)
        setupCloudRefreshButton(btnClose)
        btnOptions = findViewById(R.id.btn_options)
        findViewById<ImageButton>(R.id.btn_chat_set_images)?.setOnClickListener {
            showChatSetImagePicker()
        }
        btnSend = findViewById(R.id.btn_send)
        chatInput = findViewById(R.id.chat_input)
        btnGenerateFirstUserLine = findViewById(R.id.btn_generate_first_user_line)
        btnGenerateFirstUserLine.setOnClickListener { confirmFirstLine() }
        tvOpenRouterCounter = findViewById(R.id.tv_openrouter_counter)
        updateFirstLineButton()
        openRouterBalanceLabel = OpenRouterBalanceLabel(tvOpenRouterCounter, this) {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val engine = prefs.getString("chat_llm_engine", "CLOUD")
            val provider = prefs.getString("chat_cloud_provider", "GROK")
            if (engine == "CLOUD" && provider == "OPENROUTER") {
                prefs.getString("chat_openrouter_model", DEFAULT_OPENROUTER_MODEL)
            } else {
                null
            }
        }
        tvOpenRouterCounter.setOnClickListener {
            showOpenRouterKeySelector()
        }
        btnCurrentModel = findViewById(R.id.btn_current_model)
        btnCurrentModel.setOnClickListener {
            showMaterialModelPicker()
        }

        updateCounter()
        try {
            applyVisualConfigs()
        } catch (e: Exception) {
            Log.e("ChatOverlay", "applyVisualConfigs failed", e)
        }

        btnClose.setOnClickListener { view ->
            val allTagsOrdered = TagManager.categories.flatMap { it.tags }
            val priorityMap = allTagsOrdered.withIndex().associate { it.value to it.index }
            val tags = currentImageEntry?.tags?.toList()?.sortedBy { priorityMap[it] ?: Int.MAX_VALUE } ?: emptyList()
            
            val dialog = MaterialAlertDialogBuilder(md3Context).create()
            
            val dialogView = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(64, 64, 64, 64)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#1C1B1F"))
                    setStroke(3, android.graphics.Color.parseColor("#49454F"))
                    cornerRadius = 48f
                }
                
                val prompt = getActiveImageTagsPrompt()
                val charCount = prompt.length
                val tokenCount = TagManager.estimateTokenCount(prompt)

                addView(TextView(this@ChatOverlayActivity).apply {
                    text = "ACTIVE CONTEXT"
                    setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                    textSize = 12f
                    letterSpacing = 0.2f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                })

                addView(TextView(this@ChatOverlayActivity).apply {
                    text = "Total: $charCount chars | Approx. $tokenCount tokens"
                    setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                    textSize = 10f
                    setPadding(0, 4, 0, 32)
                })
                
                val scrollView = ScrollView(this@ChatOverlayActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        weight = 1f
                    }
                }
                
                val tagsContainer = LinearLayout(this@ChatOverlayActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                
                if (tags.isEmpty()) {
                    tagsContainer.addView(TextView(this@ChatOverlayActivity).apply {
                        text = "タグが設定されていません"
                        setTextColor(android.graphics.Color.GRAY)
                        setPadding(0, 16, 0, 16)
                    })
                } else {
                    tags.forEach { tag ->
                        val variants = TagManager.getTagPromptVariants(tag)
                        val prompt = activePromptFor(tag)
                        val tChars = prompt.length
                        val tTokens = TagManager.estimateTokenCount(prompt)
                        val tagLabel = if (variants.size >= 2) {
                            "$tag ［${activeVariantNameFor(tag)}］"
                        } else {
                            tag
                        }

                        val tagRow = LinearLayout(this@ChatOverlayActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            setPadding(48, 32, 48, 32)
                            background = android.graphics.drawable.GradientDrawable().apply {
                                setColor(android.graphics.Color.parseColor("#2B2930"))
                                setStroke(2, android.graphics.Color.parseColor("#49454F"))
                                cornerRadius = 24f
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply {
                                setMargins(0, 16, 0, 16)
                            }
                            
                            addView(TextView(this@ChatOverlayActivity).apply {
                                text = "# "
                                setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                                textSize = 16f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                            })
                            
                            addView(LinearLayout(this@ChatOverlayActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                                
                                addView(TextView(this@ChatOverlayActivity).apply {
                                    text = tagLabel
                                    setTextColor(android.graphics.Color.WHITE)
                                    textSize = 16f
                                })
                                
                                addView(TextView(this@ChatOverlayActivity).apply {
                                    text = "$tChars chars | approx. $tTokens tokens"
                                    setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                                    textSize = 10f
                                })
                            })
                            
                            addView(TextView(this@ChatOverlayActivity).apply {
                                text = "EDIT"
                                setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                                textSize = 12f
                                letterSpacing = 0.1f
                                setTypeface(null, android.graphics.Typeface.BOLD)
                            })
                            
                            setOnClickListener {
                                dialog.dismiss()
                                val intent = Intent(this@ChatOverlayActivity, TagPromptEditorActivity::class.java)
                                intent.putExtra("TAG_NAME", tag)
                                startActivity(intent)
                            }
                        }
                        tagsContainer.addView(tagRow)
                    }
                }
                
                scrollView.addView(tagsContainer)
                addView(scrollView)
                
                addView(View(this@ChatOverlayActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2).apply {
                        setMargins(0, 48, 0, 32)
                    }
                    setBackgroundColor(android.graphics.Color.parseColor("#2B2930"))
                })

                val viewAllPromptsBtn = LinearLayout(this@ChatOverlayActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER
                    setPadding(32, 24, 32, 24)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#2B2930"))
                        setStroke(2, android.graphics.Color.parseColor("#49454F"))
                        cornerRadius = 24f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 0, 0, 16)
                    }
                    
                    addView(TextView(this@ChatOverlayActivity).apply {
                        text = ChatInstructionCopy.TITLE
                        setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                        textSize = 14f
                        letterSpacing = 0.1f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    })
                    
                    setOnClickListener {
                        showAllPromptsDialog()
                    }
                }
                addView(viewAllPromptsBtn)

                val closeChatBtn = LinearLayout(this@ChatOverlayActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER
                    setPadding(32, 24, 32, 24)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#1C1B1F"))
                        cornerRadius = 24f
                    }
                    
                    addView(TextView(this@ChatOverlayActivity).apply {
                        text = "✖  CLOSE"
                        setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                        textSize = 14f
                        letterSpacing = 0.1f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                    })
                    
                    setOnClickListener {
                        dialog.dismiss()
                        hideKeyboard()
                    }
                }
                addView(closeChatBtn)
            }
            
            dialog.setView(dialogView)
            dialog.show()
            dialog.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.85).toInt(),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        btnOptions.setOnClickListener { view ->
            showOptionsMenu(view)
        }

        val btnAdd = findViewById<ImageButton>(R.id.btn_add)
        setupExtraMenu()
        btnAdd.setOnClickListener {
            toggleExtraMenu()
        }

        btnSend.setOnClickListener {
            val action = ChatInterruptPolicy.actionFor(
                ChatGenerationManager.isGenerating,
                ChatGenerationManager.activeSessionId,
                currentChatId
            )
            if (action == ChatInterruptPolicy.SendAction.STOP) {
                ChatGenerationManager.cancelActiveGeneration(this)
                updateSendButtonForGeneration()
                return@setOnClickListener
            }
            val typed = chatInput.text.toString().trim()
            submitOutgoingUserMessage(typed)
        }
        updateSendButtonForGeneration()
    }

    private var sendButtonInStopMode = false
    private val inputGlow by lazy { ChatInputGlow(findViewById(R.id.input_container)) }

    /** 生成中は送信ボタンを停止ボタンに切り替える。場面ごとに必ずここから直す。 */
    private fun updateSendButtonForGeneration() {
        if (!::btnSend.isInitialized) {
            return
        }
        val stop = ChatInterruptPolicy.actionFor(
            ChatGenerationManager.isGenerating,
            ChatGenerationManager.activeSessionId,
            currentChatId
        ) == ChatInterruptPolicy.SendAction.STOP
        inputGlow.setSparklesEnabled(isGeneratingFirstUserLine)
        inputGlow.setActive(stop || isGeneratingFirstUserLine)
        if (stop != sendButtonInStopMode) {
            sendButtonInStopMode = stop
            if (stop) {
                btnSend.setImageResource(R.drawable.ic_md3_gen_stop)
                btnSend.contentDescription = getString(R.string.chat_stop_generation)
            } else {
                btnSend.setImageResource(R.drawable.ic_md3_send)
                btnSend.contentDescription = getString(R.string.chat_send_message)
            }
        }
        updateFirstLineButton()
    }

    private fun updateFirstLineButton() {
        if (!::btnGenerateFirstUserLine.isInitialized) {
            return
        }
        val hasUserMessage = displayMessages.any { it.node.isUser }
        if (hasUserMessage) {
            btnGenerateFirstUserLine.visibility = View.GONE
            return
        }
        val enabled = !isGeneratingFirstUserLine && !ChatGenerationManager.isGenerating
        btnGenerateFirstUserLine.visibility = View.VISIBLE
        btnGenerateFirstUserLine.isEnabled = enabled
        btnGenerateFirstUserLine.alpha = if (enabled) 1f else if (isGeneratingFirstUserLine) 0.75f else 0.45f
        btnGenerateFirstUserLine.contentDescription = if (isGeneratingFirstUserLine) {
            "最初のユーザーセリフを生成中"
        } else {
            "最初のユーザーセリフを生成"
        }
    }

    private fun confirmFirstLine() {
        if (isGeneratingFirstUserLine || displayMessages.any { it.node.isUser }) {
            return
        }
        val currentInput = chatInput.text?.toString().orEmpty()
        if (currentInput.isBlank()) {
            generateFirstLine(currentInput)
            return
        }
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("最初のセリフを生成")
            .setMessage("入力中の文章を生成したセリフに置き換えますか？")
            .setPositiveButton("生成して置き換える") { _, _ -> generateFirstLine(currentInput) }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun generateFirstLine(inputAtRequest: String) {
        if (isGeneratingFirstUserLine || ChatGenerationManager.isGenerating || displayMessages.any { it.node.isUser }) {
            return
        }
        UserPersonaManager.loadPersonas(this)
        MemoryManager.loadMemories(this)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val profile = ChatSuggestProfileStore.active(this)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        val userPersonaId = UserPersonaManager.activePersonaId
        val sessionIdAtRequest = currentChatId
        val imageUriAtRequest = currentImageEntry?.uri?.toString()
        val history = ChatGenerationManager.recentHistory(chatTree, chatTree.currentNodeId)
        val systemPrompt = buildString {
            append(ChatInstructionPolicy.roleText(prefs.getString(ChatInstructionPolicy.ROLE_KEY, null)))
            append("\n")
            append(getUserPersonaPrompt())
            append(getActiveImageTagsPrompt())
            append(getMemoriesPrompt())
            append("\n\n【今回の生成タスク】キャラクターとして返答するのではなく、ユーザー本人が会話へ送る最初の発言だけを代筆する。")
        }
        val targetCharacters = ChatSuggestProfileStore.targetCharacters(this, userPersonaId)
        val request = ChatFirstUserLinePolicy.buildRequest(
            profile.name,
            profile.instructions,
            targetCharacters
        )
        val token = ++firstUserLineGenerationToken
        isGeneratingFirstUserLine = true
        updateSendButtonForGeneration()

        firstUserLineGenerationJob = coroutineScope.launch {
            try {
                if (engine == "LOCAL" && !LlmInferenceEngine.isModelLoaded()) {
                    val loadError = withContext(Dispatchers.IO) {
                        LlmInferenceEngine.autoLoadModelDetailed(this@ChatOverlayActivity)
                    }
                    if (loadError != null) {
                        Toast.makeText(
                            this@ChatOverlayActivity,
                            "ローカルモデルを読み込めませんでした。\n$loadError",
                            Toast.LENGTH_LONG
                        ).show()
                        return@launch
                    }
                }

                val raw = ChatSuggestionRetry.generateRaw(
                    context = this@ChatOverlayActivity,
                    systemPrompt = systemPrompt,
                    history = history,
                    request = request
                )
                updateCounter()
                if (token != firstUserLineGenerationToken) {
                    return@launch
                }
                if (currentChatId != sessionIdAtRequest ||
                    currentImageEntry?.uri?.toString() != imageUriAtRequest ||
                    UserPersonaManager.activePersonaId != userPersonaId ||
                    ChatSuggestProfileStore.active(this@ChatOverlayActivity).id != profile.id
                ) {
                    return@launch
                }
                val generated = ChatFirstUserLinePolicy.cleanGeneratedLine(raw)
                if (generated == null) {
                    Toast.makeText(
                        this@ChatOverlayActivity,
                        "最初のセリフを生成できませんでした。エンジンやAPIキーを確認してください。",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                insertFirstLine(generated, inputAtRequest)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Exception) {
                Log.e("ChatOverlay", "Initial user line generation failed", error)
                Toast.makeText(
                    this@ChatOverlayActivity,
                    "最初のセリフを生成できませんでした。",
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                if (token == firstUserLineGenerationToken) {
                    firstUserLineGenerationJob = null
                    isGeneratingFirstUserLine = false
                    updateSendButtonForGeneration()
                }
            }
        }
    }

    private fun insertFirstLine(generated: String, inputAtRequest: String) {
        val currentInput = chatInput.text?.toString().orEmpty()
        if (currentInput == inputAtRequest) {
            setFirstLine(generated)
            return
        }
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("入力欄が変更されました")
            .setMessage("生成中に入力した文章があります。生成文で置き換えるか、末尾へ追加できます。")
            .setPositiveButton("置き換える") { _, _ -> setFirstLine(generated) }
            .setNeutralButton("末尾に追加") { _, _ ->
                val latest = chatInput.text?.toString().orEmpty()
                setFirstLine(if (latest.isBlank()) generated else "$latest\n$generated")
            }
            .setNegativeButton("入力を残す", null)
            .show()
    }

    private fun setFirstLine(text: String) {
        chatInput.setText(text)
        chatInput.setSelection(chatInput.text?.length ?: 0)
        chatInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showSoftInput(chatInput, InputMethodManager.SHOW_IMPLICIT)
        Toast.makeText(
            this,
            "最初のセリフを入力欄に入れました。確認・編集してから送信してください。",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun cancelFirstLine() {
        firstUserLineGenerationToken++
        firstUserLineGenerationJob?.cancel()
        firstUserLineGenerationJob = null
        isGeneratingFirstUserLine = false
        updateSendButtonForGeneration()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        replySessionPinned = intent.getStringExtra(ChatReplyNotifications.EXTRA_SESSION)
        applyPinnedChatWindowCover()
        try {
            TagManager.loadTags(this)
            loadCurrentSession()
        } catch (e: Exception) {
            Log.e("ChatOverlay", "onNewIntent loadCurrentSession failed", e)
        }
        applyVisualConfigs()
    }

    private fun applyPinnedChatWindowCover() {
        val pinned = ChatPinnedBackgroundPolicy.shouldCoverLiveWallpaper(intent.getStringExtra("IMAGE_URI"))
        if (pinned) {
            window.setBackgroundDrawableResource(android.R.color.black)
            window.decorView.setBackgroundColor(Color.BLACK)
            findViewById<View>(R.id.root_layout)?.setBackgroundColor(Color.BLACK)
            findViewById<ImageView>(R.id.chat_background_image)?.apply {
                visibility = View.VISIBLE
                setBackgroundColor(Color.BLACK)
                if (drawable == null) setImageDrawable(ColorDrawable(Color.BLACK))
            }
        } else {
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.decorView.setBackgroundColor(Color.TRANSPARENT)
            findViewById<View>(R.id.root_layout)?.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    // --- Remote Model Data ---
    private data class RemoteModel(
        val id: String,
        val name: String,
        val isFree: Boolean,
        val contextLength: Int,
        val pricePerMillion: Double,
        val outputPricePerMillion: Double,
        val created: Long,
        val reasoningCapability: ChatReasoningPolicy.Capability = ChatReasoningPolicy.Capability.UNSUPPORTED
    )

    private var openRouterModels: List<RemoteModel> = emptyList()
    private var openRouterSortByDate: Boolean = true

    private fun loadCachedOpenRouterModels() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val json = prefs.getString("cached_openrouter_models", null) ?: return
        try {
            val dataArray = JSONObject(json).getJSONArray("data")
            val newList = mutableListOf<RemoteModel>()
            for (i in 0 until dataArray.length()) {
                val obj = dataArray.getJSONObject(i)
                if (!OpenRouterModelVisibility.isSelectable(obj.getString("id"))) {
                    continue
                }
                val pricing = obj.optJSONObject("pricing")
                val isFree = pricing?.optString("prompt") == "0" && pricing?.optString("completion") == "0"
                val price = pricing?.optDouble("prompt", 0.0) ?: 0.0
                val outputPrice = pricing?.optDouble("completion", 0.0) ?: 0.0
                
                newList.add(RemoteModel(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    isFree = isFree,
                    contextLength = obj.optInt("context_length", 0),
                    pricePerMillion = price * 1000000.0,
                    outputPricePerMillion = outputPrice * 1000000.0,
                    created = obj.optLong("created", 0),
                    reasoningCapability = ChatReasoningPolicy.capabilityOf(obj)
                ))
            }
            openRouterModels = newList
        } catch (e: Exception) {
            Log.e("ChatOverlay", "Failed to parse cached models", e)
        }
    }

    private fun fetchOpenRouterModels(onComplete: ((Boolean) -> Unit)? = null) {
        coroutineScope.launch(Dispatchers.IO) {
            var success = false
            try {
                val url = URL("https://openrouter.ai/api/v1/models")
                val conn = url.openConnection() as HttpURLConnection
                if (conn.responseCode == 200) {
                    val response = conn.inputStream.bufferedReader().use { it.readText() }

                    val dataArray = JSONObject(response).getJSONArray("data")
                    val newList = mutableListOf<RemoteModel>()
                    for (i in 0 until dataArray.length()) {
                        val obj = dataArray.getJSONObject(i)
                        if (!OpenRouterModelVisibility.isSelectable(obj.getString("id"))) {
                            continue
                        }
                        val pricing = obj.optJSONObject("pricing")
                        val isFree = (pricing?.optString("prompt") == "0" || pricing?.optDouble("prompt", 1.0) == 0.0) &&
                                     (pricing?.optString("completion") == "0" || pricing?.optDouble("completion", 1.0) == 0.0)
                        val price = pricing?.optDouble("prompt", 0.0) ?: 0.0
                        val outputPrice = pricing?.optDouble("completion", 0.0) ?: 0.0

                        newList.add(RemoteModel(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            isFree = isFree,
                            contextLength = obj.optInt("context_length", 0),
                            pricePerMillion = price * 1000000.0,
                            outputPricePerMillion = outputPrice * 1000000.0,
                            created = obj.optLong("created", 0),
                            reasoningCapability = ChatReasoningPolicy.capabilityOf(obj)
                        ))
                    }
                    openRouterModels = newList

                    getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                        .putString("cached_openrouter_models", response)
                        .apply()
                    success = true
                }
                conn.disconnect()
            } catch (e: Exception) {
                success = false
            }
            withContext(Dispatchers.Main) {
                onComplete?.invoke(success)
            }
        }
    }

    /**
     * モデル選択画面（Material Design 3 調）。
     * アプリ全体は独自のネオンテーマだが、この画面だけはガッチガチの MD3（Google公式アプリ風）にする。
     * 開くたびに必ずモデルリストを最新化してから表示する。
     */
    private fun showMaterialModelPicker() {
        // ベースラインの Material3（ダーク）テーマで包み、この画面だけ本物の MD3 配色にする
        val md3 = ContextThemeWrapper(this, com.google.android.material.R.style.Theme_Material3_Dark_NoActionBar)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val currentModel = prefs.getString("chat_openrouter_model", null)

        val view = LayoutInflater.from(md3).inflate(R.layout.dialog_model_picker_md3, null)
        val search = view.findViewById<EditText>(R.id.et_model_search)
        val rv = view.findViewById<RecyclerView>(R.id.rv_models)
        val progress = view.findViewById<com.google.android.material.progressindicator.CircularProgressIndicator>(R.id.progress_models)
        val empty = view.findViewById<TextView>(R.id.tv_empty)
        val count = view.findViewById<TextView>(R.id.tv_count)
        val chipAll = view.findViewById<com.google.android.material.chip.Chip>(R.id.chip_all)
        val chipFree = view.findViewById<com.google.android.material.chip.Chip>(R.id.chip_free)
        val chipFav = view.findViewById<com.google.android.material.chip.Chip>(R.id.chip_fav)
        val tvCurrentModel = view.findViewById<TextView>(R.id.tv_current_model)
        val layoutReasoning = view.findViewById<View>(R.id.layout_picker_reasoning)
        val tvReasoningSub = view.findViewById<TextView>(R.id.tv_picker_reasoning_subtitle)
        val switchReasoning = view.findViewById<MaterialSwitch>(R.id.switch_picker_reasoning)
        val btnSort = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_sort)
        val btnRefresh = view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_refresh)

        rv.layoutManager = LinearLayoutManager(md3)

        val dialog = createChatPopup(view)
        var providerPicker: androidx.appcompat.app.AppCompatDialog? = null
        dialog.setOnDismissListener { providerPicker?.dismiss() }

        var filter = ModelListFilter.ALL
        var favorites = ModelFavorites.load(prefs)
        var isLoading = false

        // 未選択なら既定モデルが実質の選択中。表示名はキャッシュ済み一覧から解決する
        val currentModelId = currentModel ?: DEFAULT_OPENROUTER_MODEL

        fun syncReasoningRow() {
            layoutReasoning.visibility = View.VISIBLE
            val enabled = ChatReasoningPolicy.Mode.fromPrefs(prefs) == ChatReasoningPolicy.Mode.ENABLED
            switchReasoning.setOnCheckedChangeListener(null)
            switchReasoning.isChecked = enabled
            val currentSupports = openRouterModels
                .firstOrNull { it.id == currentModelId }
                ?.let { it.reasoningCapability == ChatReasoningPolicy.Capability.SUPPORTED }
                ?: ChatReasoningPolicy.supportsOpenRouter(
                    currentModelId,
                    prefs.getString("cached_openrouter_models", null)
                )
            val effort = ChatReasoningPolicy.Effort.fromPrefs(prefs)
            tvReasoningSub.text = if (!currentSupports) {
                "推論対応モデルで有効（選択中モデルは非対応）"
            } else if (enabled) {
                "推論ON · ${effort.label}（タップで強度を変更）"
            } else {
                "推論を行わず即答（OFF · タップで強度を選択）"
            }
            switchReasoning.setOnCheckedChangeListener { _, checked ->
                val next = if (checked) {
                    ChatReasoningPolicy.Mode.ENABLED
                } else {
                    ChatReasoningPolicy.Mode.DISABLED
                }
                ChatReasoningPolicy.save(prefs, next)
                syncReasoningRow()
            }
        }
        layoutReasoning.setOnClickListener {
            showReasoningOptions { syncReasoningRow() }
        }

        fun updateCurrentBar() {
            tvCurrentModel.text = openRouterModels
                .firstOrNull { it.id == currentModelId }?.name ?: currentModelId
            syncReasoningRow()
        }

        fun render() {
            updateCurrentBar()
            // 取得中はリストも空表示も隠し、スピナーだけを出す（MD3らしい挙動）
            if (isLoading) {
                rv.visibility = View.GONE
                empty.visibility = View.GONE
                return
            }
            val query = search.text.toString()
            val filtered = openRouterModels.filter {
                val passFilter = when (filter) {
                    ModelListFilter.ALL -> true
                    ModelListFilter.FREE -> it.isFree
                    ModelListFilter.FAVORITE -> it.id in favorites
                }
                passFilter && ModelSearch.matches(it.name, it.id, query)
            }
            val sorted = if (openRouterSortByDate) {
                filtered.sortedByDescending { it.created }
            } else {
                filtered.sortedBy { it.name.lowercase() }
            }
            count.text = getString(R.string.model_result_count, filtered.size)
            empty.setText(
                if (openRouterModels.isEmpty()) R.string.model_load_empty else R.string.model_search_empty
            )
            if (sorted.isEmpty()) {
                rv.visibility = View.GONE
                empty.visibility = View.VISIBLE
            } else {
                empty.visibility = View.GONE
                rv.visibility = View.VISIBLE
                val items = sorted.map {
                    ModelMd3Item(
                        it.id, it.name, it.contextLength, it.isFree,
                        it.pricePerMillion, it.outputPricePerMillion,
                        it.reasoningCapability
                    )
                }
                rv.adapter = ModelMd3Adapter(
                    items, currentModel,
                    onToggleFavorite = { item ->
                        // 星だけ押した場合はリストを作り直さず差し替える（スクロール位置維持）
                        favorites = ModelFavorites.toggle(prefs, item.id)
                        (rv.adapter as? ModelMd3Adapter)?.updateFavorites(favorites)
                    }
                ) onSelect@ { item ->
                    if (providerPicker?.isShowing == true) {
                        return@onSelect
                    }
                    (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                        .hideSoftInputFromWindow(search.windowToken, 0)
                    providerPicker = OpenRouterProviderPicker.show(
                        this,
                        coroutineScope,
                        item,
                        onReasoningChanged = { syncReasoningRow() }
                    ) { endpoint ->
                        OpenRouterRouting.save(prefs, item.id, endpoint?.tag)
                        updateCounter()
                        val providerName = endpoint?.name ?: getString(R.string.or_provider_auto_short)
                        Toast.makeText(
                            this, getString(R.string.or_provider_selected, item.name, providerName),
                            Toast.LENGTH_SHORT
                        ).show()
                        dialog.dismiss()
                        if (findViewById<View>(R.id.extra_menu_scroll).visibility == View.VISIBLE) {
                            toggleExtraMenu()
                        }
                    }
                }
            }
        }

        fun setLoading(loading: Boolean) {
            isLoading = loading
            if (loading) {
                progress.show()
                empty.visibility = View.GONE
            } else {
                progress.hide()
            }
            render()
        }

        search.doAfterTextChanged { render() }

        val filterClick = View.OnClickListener {
            filter = when {
                chipFree.isChecked -> ModelListFilter.FREE
                chipFav.isChecked -> ModelListFilter.FAVORITE
                else -> ModelListFilter.ALL
            }
            render()
        }
        chipAll.setOnClickListener(filterClick)
        chipFree.setOnClickListener(filterClick)
        chipFav.setOnClickListener(filterClick)

        fun updateSortLabel() {
            btnSort.text = if (openRouterSortByDate) "新着順" else "名前順"
        }
        updateSortLabel()
        btnSort.setOnClickListener {
            openRouterSortByDate = !openRouterSortByDate
            updateSortLabel()
            render()
        }

        fun doRefresh() {
            setLoading(true)
            fetchOpenRouterModels { success ->
                if (!dialog.isShowing) return@fetchOpenRouterModels
                setLoading(false)
                if (!success && openRouterModels.isEmpty()) {
                    Toast.makeText(this, "モデルリストの取得に失敗しました。", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnRefresh.setOnClickListener { doRefresh() }

        dialog.show()

        // 開くたびに必ず最新リストを取得してから表示
        doRefresh()
    }

    /**
     * チャット画面用のコンシェルジュ実行口。
     * 単体データ(選択・設定・サムネイル)は直接触り、画面物(生成・絞り込み)はMainへ依頼する。
     */
    private fun chatConciergeHost(): ConciergeHost = object : ConciergeHost {
        // ビルダー画面は無い。MainActivity.onResumeで再同期する
        override fun refreshBuilder() {
        }

        // タグ画面は無い。TagManagerは保存時に即時反映済み
        override fun refreshTags() {
        }

        override fun applyPreset(preset: Preset) {
            val available = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(
                preset.activePromptStates.filterKeys { it in available }
            )
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(preset.randomEnabledCategories)
            saveChatGenSettings(preset.width, preset.height, preset.steps, preset.batchCount, preset.sampler)
            PromptCardManager.saveCards(this@ChatOverlayActivity)
            Toast.makeText(this@ChatOverlayActivity, "プリセット『${preset.name}』を適用しました。", Toast.LENGTH_SHORT).show()
        }

        override fun selectCards(ids: Collection<String>, mode: CardSelectionMode) {
            val valid = ids.filter { id -> PromptCardManager.promptCards.any { it.id == id } }.toSet()
            if (mode == CardSelectionMode.REPLACE) {
                if (valid.isEmpty()) {
                    return
                }
                PromptCardManager.selectionLevels.clear()
            }
            valid.forEach { PromptCardManager.selectionLevels.put(it, 1) }
            PromptCardManager.saveInteractiveState(this@ChatOverlayActivity)
        }

        override fun filterImages(tag: String) {
            openMainForConcierge {
                putExtra("concierge_filter_apply", true)
                putExtra("concierge_filter_tag", tag)
            }
        }

        override fun startGeneration() {
            openMainForConcierge { putExtra("concierge_auto_generate", true) }
        }

        override fun selectionSnapshot(): Map<String, Int> =
            PromptCardManager.selectionLevels.toMap()

        override fun restoreSelection(levels: Map<String, Int>) {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(levels)
            PromptCardManager.saveInteractiveState(this@ChatOverlayActivity)
        }

        override fun builderSnapshot(): ConciergeBuilderState {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            return ConciergeBuilderState(
                selection = PromptCardManager.selectionLevels.toMap(),
                random = PromptCardManager.randomEnabledCategories.toSet(),
                width = prefs.getInt("gen_width", 720),
                height = prefs.getInt("gen_height", 1280),
                steps = prefs.getInt("gen_steps", 20),
                batch = prefs.getInt("gen_batch_count", 1),
                sampler = prefs.getString("gen_sampler", "Euler a") ?: "Euler a"
            )
        }

        override fun restoreBuilder(state: ConciergeBuilderState) {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.selectionLevels.putAll(state.selection)
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(state.random)
            saveChatGenSettings(state.width, state.height, state.steps, state.batch, state.sampler)
            PromptCardManager.saveCards(this@ChatOverlayActivity)
        }

        // チャット画面に絞り込み表示は無い。履歴の取消はMain側の解除扱いになる
        override fun filterSnapshot(): ConciergeFilterState = ConciergeFilterState(null, false)

        override fun setFilter(target: String?, has: Boolean) {
            openMainForConcierge {
                putExtra("concierge_filter_apply", true)
                putExtra("concierge_filter_tag", if (has) target else null)
            }
        }

        override fun openBulkThumbnails(kind: ThumbKind, category: String, onDone: (Int) -> Unit) {
            if (kind == ThumbKind.CARD) {
                val cards = PromptCardManager.promptCards.filter { it.category == category }
                if (cards.isEmpty()) {
                    Toast.makeText(this@ChatOverlayActivity, "このカテゴリーには対象がありません。", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return
                }
                BulkThumbnailDialog.show(
                    this@ChatOverlayActivity,
                    "カードの一括サムネイル",
                    cards.map { BulkThumbnailPickerPolicy.entry(it.id, it.label, it.thumbnailUri?.toString()) }
                ) { ids ->
                    val items = cards.filter { it.id in ids.toSet() }.map { card ->
                        val (prompt, negative) = concatenatedPromptForCard(card.mainPrompt, card.negativePrompt)
                        ThumbnailBindPolicy.Item(
                            ThumbnailBindPolicy.Target.card(card.id),
                            AgentGenerationRequest(
                                prompt = prompt,
                                negativePrompt = negative,
                                width = 1080,
                                height = 1920,
                                steps = 20,
                                samplerName = "Euler a",
                                purpose = "thumbnail"
                            )
                        )
                    }
                    onDone(if (ThumbnailGenerationCoordinator.start(this@ChatOverlayActivity, items)) ids.size else 0)
                }
            } else {
                val presets = PresetManager.presets.filter { it.category == category }
                if (presets.isEmpty()) {
                    Toast.makeText(this@ChatOverlayActivity, "このカテゴリーには対象がありません。", Toast.LENGTH_SHORT).show()
                    onDone(0)
                    return
                }
                BulkThumbnailDialog.show(
                    this@ChatOverlayActivity,
                    "プリセットの一括サムネイル",
                    presets.map { BulkThumbnailPickerPolicy.entry(it.id, it.name, it.thumbnailUri?.toString()) }
                ) { ids ->
                    val items = presets.filter { it.id in ids.toSet() }.mapNotNull { preset ->
                        val request = PresetThumbnailPromptPolicy.request(
                            preset = preset,
                            roster = PromptCardManager.promptCards.toList(),
                            randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
                            chance = { Random.nextInt(100) },
                            pickIndex = { size -> Random.nextInt(size) }
                        ) ?: return@mapNotNull null
                        ThumbnailBindPolicy.Item(ThumbnailBindPolicy.Target.preset(preset.id), request)
                    }
                    if (items.isEmpty()) {
                        Toast.makeText(this@ChatOverlayActivity, "カードもランダム対象も無い。", Toast.LENGTH_SHORT).show()
                        onDone(0)
                        return@show
                    }
                    onDone(if (ThumbnailGenerationCoordinator.start(this@ChatOverlayActivity, items)) items.size else 0)
                }
            }
        }
    }

    /** Main画面へ依頼を投げる。既に居れば手前の画面を畳んで戻る */
    private fun openMainForConcierge(fill: Intent.() -> Unit) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            fill()
        })
    }

    private fun saveChatGenSettings(width: Int, height: Int, steps: Int, batch: Int, sampler: String) {
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putInt("gen_width", width)
            .putInt("gen_height", height)
            .putInt("gen_steps", steps)
            .putInt("gen_batch_count", batch)
            .putString("gen_sampler", sampler)
            .apply()
    }

    /** 選択中カード+対象カードの結合プロンプト。MainActivityと同一規則 */
    private fun concatenatedPromptForCard(targetMain: String, targetNegative: String): Pair<String, String> {
        val order = PromptCardManager.categoryOrder
        val selected = PromptCardManager.selectionLevels.keys.mapNotNull { id ->
            PromptCardManager.promptCards.firstOrNull { it.id == id }
                ?.let { it to (PromptCardManager.selectionLevels[id] ?: 1) }
        }.sortedBy { order.indexOf(it.first.category).let { i -> if (i >= 0) i else Int.MAX_VALUE } }
        val main = (selected.map { (card, level) ->
            when (level) {
                2 -> "(${card.mainPrompt}:1.2)"
                3 -> "(${card.mainPrompt}:1.6)"
                else -> card.mainPrompt
            }
        } + targetMain).filter { it.isNotEmpty() }.joinToString(", ").trim()
        val negative = (selected.map { it.first.negativePrompt } + targetNegative)
            .filter { it.isNotEmpty() }.distinct().joinToString(", ").trim()
        return main to negative
    }

    private fun setupExtraMenu() {
        loadCachedOpenRouterModels()
        showMainMenu()
        findViewById<View>(R.id.btn_chat_concierge).setOnClickListener {
            if (PromptCardManager.promptCards.isEmpty()) {
                PromptCardManager.loadCards(this)
            }
            if (PresetManager.presets.isEmpty()) {
                PresetManager.loadPresets(this)
            }
            JevConciergeDialog.show(this, ConciergeEntry.CHAT, chatConciergeHost())
        }
    }

    private fun showMainMenu() {
        val grid = findViewById<GridLayout>(R.id.extra_menu_grid)
        grid.removeAllViews()
        grid.columnCount = 4

        val items = listOf(
            Triple("Storylines", R.drawable.ic_md3_chat, { showSessionSelectionDialog() }),
            Triple("User", R.drawable.ic_md3_person, { showPersonaDialog() }),
            Triple("Character", R.drawable.ic_md3_photo_library, { showEditActiveImageSetDialog() }),
            Triple("Model", R.drawable.ic_md3_smart_toy, { showModelMenu() }),
            Triple("Instruction", R.drawable.ic_md3_description, { showAllPromptsDialog() }),
            Triple("Keys", R.drawable.ic_md3_key, { showApiKeysMenu() }),
            Triple("Visuals", R.drawable.ic_md3_tune, { showVisualConfigDialog() }),
            Triple("Suggest", R.drawable.ic_md3_lightbulb, { showSuggestSettingsDialog() })
        )

        for ((label, iconRes, action) in items) {
            addMenuIcon(grid, label, iconRes) {
                action()
                if (label != "Model" && label != "Keys") toggleExtraMenu()
            }
        }
    }

    private fun showSuggestSettingsDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        UserPersonaManager.loadPersonas(this)

        val profiles = ChatSuggestProfileStore.load(this).toMutableList()
        val personas = UserPersonaManager.personas.toList()
        val targetLengths = ChatSuggestProfileStore.loadTargetCharacters(this).toMutableMap()
        val activeProfileId = ChatSuggestProfileStore.active(this).id
        var selectedProfileIndex = profiles.indexOfFirst { it.id == activeProfileId }.coerceAtLeast(0)
        var selectedLinkedPersonaId: String? = null
        val targetPersonaIds = listOf<String?>(null) + personas.map { it.id }
        var selectedTargetPersonaId = UserPersonaManager.activePersonaId
            ?.takeIf { activeId -> targetPersonaIds.contains(activeId) }
        var bindingProfile = false

        val content = LayoutInflater.from(md3Context)
            .inflate(R.layout.dialog_chat_suggest_settings, null, false)
        val suggestSwitch = content.findViewById<MaterialSwitch>(R.id.switch_suggest_enabled).apply {
            isChecked = prefs.getBoolean("chat_suggest_reply", true)
        }
        val profileSelector = content.findViewById<android.widget.AutoCompleteTextView>(R.id.act_suggest_profile)
        val profileNameInput = content.findViewById<EditText>(R.id.et_suggest_profile_name)
        val linkedPersonaSelector = content.findViewById<android.widget.AutoCompleteTextView>(R.id.act_suggest_linked_persona)
        val instructionsInput = content.findViewById<EditText>(R.id.et_suggest_profile_instructions)
        val targetPersonaSelector = content.findViewById<android.widget.AutoCompleteTextView>(R.id.act_first_line_target_persona)
        val targetLengthLayout = content.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_first_line_target_chars)
        val targetLengthInput = content.findViewById<EditText>(R.id.et_first_line_target_chars)
        val addProfileButton = content.findViewById<MaterialButton>(R.id.btn_add_suggest_profile)
        val deleteProfileButton = content.findViewById<MaterialButton>(R.id.btn_delete_suggest_profile)

        val profileLabels = profiles.map { it.name }.toMutableList()
        val profileAdapter = android.widget.ArrayAdapter(
            md3Context,
            android.R.layout.simple_dropdown_item_1line,
            profileLabels
        )
        profileSelector.setAdapter(profileAdapter)

        val linkedPersonaIds = listOf<String?>(null) + personas.map { it.id }
        val linkedPersonaLabels = (listOf("連動しない") + personas.map { it.name }).toMutableList()
        linkedPersonaSelector.setAdapter(
            android.widget.ArrayAdapter(
                md3Context,
                android.R.layout.simple_dropdown_item_1line,
                linkedPersonaLabels
            )
        )

        val targetPersonaLabels = (listOf("共通（ペルソナ未設定）") + personas.map { it.name }).toMutableList()
        targetPersonaSelector.setAdapter(
            android.widget.ArrayAdapter(
                md3Context,
                android.R.layout.simple_dropdown_item_1line,
                targetPersonaLabels
            )
        )

        fun personaLabel(personaId: String?): String {
            if (personaId == null) return "共通（ペルソナ未設定）"
            return personas.firstOrNull { it.id == personaId }?.name ?: "連動しない"
        }

        fun refreshProfileLabels() {
            profileLabels.clear()
            profileLabels.addAll(profiles.map { it.name })
            profileAdapter.notifyDataSetChanged()
        }

        fun captureCurrentProfile() {
            val current = profiles.getOrNull(selectedProfileIndex) ?: return
            profiles[selectedProfileIndex] = current.copy(
                name = profileNameInput.text?.toString().orEmpty().trim().ifBlank { current.name },
                instructions = instructionsInput.text?.toString().orEmpty(),
                personaId = selectedLinkedPersonaId
            )
        }

        fun bindSelectedProfile() {
            val profile = profiles.getOrNull(selectedProfileIndex) ?: return
            bindingProfile = true
            selectedLinkedPersonaId = profile.personaId?.takeIf { id -> personas.any { it.id == id } }
            profileSelector.setText(profile.name, false)
            profileNameInput.setText(profile.name)
            instructionsInput.setText(profile.instructions)
            val linkedIndex = linkedPersonaIds.indexOf(selectedLinkedPersonaId).coerceAtLeast(0)
            linkedPersonaSelector.setText(linkedPersonaLabels[linkedIndex], false)
            deleteProfileButton.isEnabled = profiles.size > 1
            bindingProfile = false
        }

        fun captureTargetLength(): Boolean {
            val value = targetLengthInput.text?.toString()?.trim()?.toIntOrNull()
            if (value == null || value !in ChatFirstUserLinePolicy.MIN_TARGET_CHARACTERS..ChatFirstUserLinePolicy.MAX_TARGET_CHARACTERS) {
                targetLengthLayout.error = "${ChatFirstUserLinePolicy.MIN_TARGET_CHARACTERS}〜${ChatFirstUserLinePolicy.MAX_TARGET_CHARACTERS}文字で入力してください。"
                return false
            }
            targetLengthLayout.error = null
            targetLengths[selectedTargetPersonaId] = value
            return true
        }

        fun bindSelectedTargetLength() {
            targetPersonaSelector.setText(personaLabel(selectedTargetPersonaId), false)
            targetLengthInput.setText(
                (targetLengths[selectedTargetPersonaId] ?: ChatFirstUserLinePolicy.DEFAULT_TARGET_CHARACTERS).toString()
            )
            targetLengthLayout.error = null
        }

        profileSelector.setOnItemClickListener { _, _, position, _ ->
            if (position !in profiles.indices) return@setOnItemClickListener
            captureCurrentProfile()
            refreshProfileLabels()
            selectedProfileIndex = position
            bindSelectedProfile()
        }
        linkedPersonaSelector.setOnItemClickListener { _, _, position, _ ->
            if (bindingProfile || position !in linkedPersonaIds.indices) return@setOnItemClickListener
            selectedLinkedPersonaId = linkedPersonaIds[position]
        }
        targetPersonaSelector.setOnItemClickListener { _, _, position, _ ->
            if (position !in targetPersonaIds.indices) return@setOnItemClickListener
            if (!captureTargetLength()) {
                targetPersonaSelector.setText(personaLabel(selectedTargetPersonaId), false)
                return@setOnItemClickListener
            }
            selectedTargetPersonaId = targetPersonaIds[position]
            bindSelectedTargetLength()
        }

        fun refreshProfileSelector() {
            refreshProfileLabels()
            profileSelector.setText(profiles.getOrNull(selectedProfileIndex)?.name.orEmpty(), false)
            deleteProfileButton.isEnabled = profiles.size > 1
        }

        addProfileButton.setOnClickListener {
            captureCurrentProfile()
            val nameInput = com.google.android.material.textfield.TextInputEditText(md3Context).apply {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                setSingleLine(true)
            }
            val nameLayout = com.google.android.material.textfield.TextInputLayout(md3Context).apply {
                hint = "プロフィール名"
                setBoxBackgroundMode(com.google.android.material.textfield.TextInputLayout.BOX_BACKGROUND_OUTLINE)
                addView(
                    nameInput,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                )
            }
            val addContent = LinearLayout(md3Context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24.dp(), 8.dp(), 24.dp(), 4.dp())
                addView(nameLayout)
            }
            val addDialog = MaterialAlertDialogBuilder(md3Context)
                .setTitle("Suggestプロフィールを追加")
                .setView(addContent)
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("追加", null)
                .create()
            addDialog.setOnShowListener {
                addDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val name = nameInput.text?.toString().orEmpty().trim()
                    if (name.isBlank()) {
                        nameLayout.error = "プロフィール名を入力してください。"
                    } else {
                        profiles += ChatSuggestProfile(
                            name = name,
                            personaId = UserPersonaManager.activePersonaId
                        )
                        selectedProfileIndex = profiles.lastIndex
                        refreshProfileSelector()
                        bindSelectedProfile()
                        addDialog.dismiss()
                    }
                }
            }
            addDialog.show()
        }

        deleteProfileButton.setOnClickListener {
            if (profiles.size <= 1) {
                Toast.makeText(this, "最後のプロフィールは削除できません。", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            captureCurrentProfile()
            val deleting = profiles[selectedProfileIndex]
            MaterialAlertDialogBuilder(md3Context)
                .setTitle("プロフィールを削除")
                .setMessage("「${deleting.name}」を削除しますか？")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("削除") { _, _ ->
                    profiles.removeAt(selectedProfileIndex)
                    selectedProfileIndex = selectedProfileIndex.coerceAtMost(profiles.lastIndex)
                    refreshProfileSelector()
                    bindSelectedProfile()
                }
                .show()
        }

        bindSelectedProfile()
        bindSelectedTargetLength()

        val dialog = MaterialAlertDialogBuilder(md3Context)
            .setTitle("サジェスト設定")
            .setView(content)
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            val maxWidth = minOf(560.dp(), resources.displayMetrics.widthPixels - 32.dp())
            val maxHeight = (resources.displayMetrics.heightPixels * 0.86f).toInt()
            dialog.window?.setLayout(maxWidth, maxHeight)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                captureCurrentProfile()
                refreshProfileLabels()
                if (!captureTargetLength()) {
                    targetLengthInput.requestFocus()
                    return@setOnClickListener
                }

                val selected = profiles[selectedProfileIndex]
                val profilesToSave = profiles.mapIndexed { index, profile ->
                    if (index != selectedProfileIndex && selected.personaId != null && profile.personaId == selected.personaId) {
                        profile.copy(personaId = null)
                    } else {
                        profile
                    }
                }
                ChatSuggestProfileStore.save(this@ChatOverlayActivity, profilesToSave, selected.id)
                ChatSuggestProfileStore.saveTargetCharacters(this@ChatOverlayActivity, targetLengths)
                prefs.edit().putBoolean("chat_suggest_reply", suggestSwitch.isChecked).apply()

                Toast.makeText(this@ChatOverlayActivity, "サジェスト設定を保存しました。", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                showMainMenu()
                if (::adapter.isInitialized) {
                    adapter.notifyDataSetChanged()
                }
            }
        }
        dialog.show()
    }

    private fun showApiKeysMenu() {
        val grid = findViewById<GridLayout>(R.id.extra_menu_grid)
        grid.removeAllViews()
        grid.columnCount = 4

        addMenuIcon(grid, "Back", R.drawable.ic_md3_close) {
            showMainMenu()
        }

        addMenuIcon(grid, "Grok Key", R.drawable.ic_md3_key) {
            showApiKeyInputDialog("GROK")
        }

        addMenuIcon(grid, "OpenRouter Key", R.drawable.ic_md3_key) {
            showApiKeyInputDialog("OPENROUTER")
        }
    }

    private fun showModelMenu() {
        val grid = findViewById<GridLayout>(R.id.extra_menu_grid)
        grid.removeAllViews()
        grid.columnCount = 4

        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        val provider = prefs.getString("chat_cloud_provider", "GROK") ?: "GROK"

        addMenuIcon(grid, "Back", R.drawable.ic_md3_close) {
            showMainMenu()
        }

        val grokLabel = if (engine == "CLOUD" && provider == "GROK") "● Grok" else "Grok"
        addMenuIcon(grid, grokLabel, R.drawable.ic_md3_bolt) {
            prefs.edit().putString("chat_llm_engine", "CLOUD").putString("chat_cloud_provider", "GROK").apply()
            Toast.makeText(this, "AIエンジンをGrokに切り替えました。", Toast.LENGTH_SHORT).show()
            showMainMenu()
        }

        val orLabel = if (engine == "CLOUD" && provider == "OPENROUTER") "● OpenRouter" else "OpenRouter"
        addMenuIcon(grid, orLabel, R.drawable.ic_md3_smart_toy) {
            showMaterialModelPicker()
        }

        val localLabel = if (engine == "LOCAL") "● Local" else "Local"
        addMenuIcon(grid, localLabel, R.drawable.ic_md3_phone) {
            val models = LocalModelManager.getAllModels(this)
            if (models.isEmpty()) {
                Toast.makeText(this, "利用可能なモデルが見つかりません。ダウンロードを実行してください。", Toast.LENGTH_SHORT).show()
                startActivity(Intent(this, LocalModelActivity::class.java))
                return@addMenuIcon
            }
            prefs.edit().putString("chat_llm_engine", "LOCAL").apply()
            coroutineScope.launch {
                LlmInferenceEngine.autoLoadModel(this@ChatOverlayActivity)
            }
            Toast.makeText(this, "AIエンジンをローカルエンジンに切り替えました。", Toast.LENGTH_SHORT).show()
            showMainMenu()
        }

        val localName = LlmInferenceEngine.loadedModelName
            ?: LocalModelManager.getSelectedModel(this)?.file?.nameWithoutExtension
            ?: LocalModelManager.getFirstAvailableModel(this)?.file?.nameWithoutExtension
        if (ChatReasoningPolicy.isCurrentTargetSupported(prefs, DEFAULT_OPENROUTER_MODEL, localName)) {
            val mode = ChatReasoningPolicy.Mode.fromPrefs(prefs)
            val effort = ChatReasoningPolicy.Effort.fromPrefs(prefs)
            val reasoningLabel = if (mode == ChatReasoningPolicy.Mode.ENABLED) {
                "● 推論 ${effort.shortLabel}"
            } else {
                "推論 OFF"
            }
            addMenuIcon(grid, reasoningLabel, R.drawable.ic_md3_lightbulb) {
                showReasoningOptions { showModelMenu() }
            }
        }

        val retryShort = ChatGenerationManager.formatAutoRetriesShort(this)
        addMenuIcon(grid, "再試行 $retryShort", R.drawable.ic_md3_refresh) {
            ChatGenerationManager.showAutoRetryCountDialog(md3Context) {
                showModelMenu()
            }
        }
    }

    private fun addMenuIcon(grid: GridLayout, label: String, iconRes: Int, onClick: () -> Unit) {
        val inflater = LayoutInflater.from(this)
        val itemView = inflater.inflate(R.layout.item_extra_menu_icon, grid, false)
        itemView.findViewById<TextView>(R.id.menu_label).text = label
        itemView.findViewById<ImageView>(R.id.menu_icon).setImageResource(iconRes)
        itemView.setOnClickListener { onClick() }
        grid.addView(itemView)
    }

    private fun toggleExtraMenu() {
        val scroll = findViewById<androidx.core.widget.NestedScrollView>(R.id.extra_menu_scroll)
        val grid = findViewById<GridLayout>(R.id.extra_menu_grid)
        val btnAdd = findViewById<ImageButton>(R.id.btn_add)
        
        if (scroll.visibility == View.VISIBLE) {
            scroll.animate()
                .alpha(0f)
                .translationY(50f)
                .setDuration(200)
                .withEndAction { 
                    scroll.visibility = View.GONE 
                    btnAdd.setImageResource(R.drawable.ic_md3_add)
                    btnAdd.animate().rotation(0f).setDuration(200).start()
                    showMainMenu() 
                }
                .start()
        } else {
            showMainMenu()
            scroll.visibility = View.VISIBLE
            
            val maxHeight = (resources.displayMetrics.heightPixels * 0.5).toInt()
            scroll.post {
                if (grid.height > maxHeight) {
                    scroll.layoutParams.height = maxHeight
                } else {
                    scroll.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                }
                scroll.requestLayout()
            }

            scroll.alpha = 0f
            scroll.translationY = 50f
            scroll.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(300)
                .start()
            
            btnAdd.setImageResource(R.drawable.ic_md3_close)
            btnAdd.animate().rotation(90f).setDuration(300).start()
        }
    }

    private fun handleResetChat() {
        if (chatTree.nodes.isEmpty() && currentChatId == null) {
            Toast.makeText(this, "履歴が空です。", Toast.LENGTH_SHORT).show()
            return
        }

        MaterialAlertDialogBuilder(md3Context)
            .setTitle("チャットのリセット")
            .setMessage("現在の会話履歴をすべて消去し、最初からやり直しますか？\n保存されていないデータは失われます。")
            .setPositiveButton("リセット") { _, _ ->
                val chatIdToDelete = currentChatId
                chatIdToDelete?.let {
                    ChatSessionManager.saveViewport(this, it, ChatSessionManager.ChatViewport(null, 0, 0, true))
                }
                bindChatToImage(currentImageEntry, null)
                currentChatId = null

                if (chatIdToDelete != null) {
                    val name = ChatSessionManager.getSessionName(this, chatIdToDelete)
                    if (name?.startsWith("⏳ ") == true) {
                        ChatSessionManager.deleteSession(this, chatIdToDelete)
                    }
                }

                chatTree = ChatTree(mutableMapOf(), null)
                persistImageBinding(currentImageEntry, saveLibrary = true)
                buildDisplayList()
                Toast.makeText(this, "チャットをリセットしました。新しいセッションを開始します。", Toast.LENGTH_SHORT).show()

                // 新しいチャットになるので、性格の選択UIをもう一度出す
                variantPickerShownForImage = null
                scheduleTagVariantPicker()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun showEngineSelectionDialog() {
        showModelMenu()
        toggleExtraMenu()
    }

    private fun buildDisplayList(preserveViewport: Boolean = false) {
        displayMessages.clear()
        val path = mutableListOf<ChatNode>()
        var trace = chatTree.currentNodeId
        while (trace != null) {
            val node = chatTree.nodes[trace]
            if (node != null) {
                path.add(0, node)
                trace = node.parentId
            } else break
        }
        
        for (node in path) {
            val siblings = if (node.parentId == null) {
                chatTree.nodes.values.filter { it.parentId == null }.map { it.id }
            } else {
                chatTree.nodes[node.parentId]!!.childrenIds
            }
            val idx = siblings.indexOf(node.id)
            displayMessages.add(ChatDisplayItem(node, idx, siblings.size))
        }
        
        if (::adapter.isInitialized) {
            val lm = if (::recyclerView.isInitialized) recyclerView.layoutManager else null
            val state = if (preserveViewport) lm?.onSaveInstanceState() else null
            adapter.notifyDataSetChanged()
            if (state != null) lm?.onRestoreInstanceState(state)
        }
        updateFirstLineButton()
    }

    private fun addNodeToTree(newNode: ChatNode) {
        chatTree.nodes[newNode.id] = newNode
        if (newNode.parentId != null) {
            chatTree.nodes[newNode.parentId]?.childrenIds?.add(newNode.id)
            chatTree.nodes[newNode.parentId]?.lastActiveChildId = newNode.id
        }
        chatTree.currentNodeId = newNode.id
        buildDisplayList()
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
    }

    private fun navigateBranch(node: ChatNode, newIndex: Int) {
        val siblings = if (node.parentId == null) {
            chatTree.nodes.values.filter { it.parentId == null }.map { it.id }
        } else {
            chatTree.nodes[node.parentId]!!.childrenIds
        }
        if (newIndex in siblings.indices) {
            val newActiveSiblingId = siblings[newIndex]
            if (node.parentId != null) {
                chatTree.nodes[node.parentId]!!.lastActiveChildId = newActiveSiblingId
            }
            
            var curr = newActiveSiblingId
            while (chatTree.nodes[curr]?.lastActiveChildId != null) {
                curr = chatTree.nodes[curr]!!.lastActiveChildId!!
            }
            chatTree.currentNodeId = curr
            buildDisplayList()
            currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
        }
    }

    private fun regenerateResponse(aiNode: ChatNode, recyclerView: RecyclerView) {
        val parentId = aiNode.parentId 
        val newAiNode = ChatNode(text = ChatPendingBubble.text(0), isUser = false, parentId = parentId)
        addNodeToTree(newAiNode)
        chatStick.stickForNewContent()
        scrollChatToBottom(force = true)

        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        
        val userNode = chatTree.nodes[parentId] ?: return
        var systemPrompt = ChatInstructionPolicy.roleText(prefs.getString(ChatInstructionPolicy.ROLE_KEY, null)) + "\n" + getUserPersonaPrompt() + getActiveImageTagsPrompt() + getMemoriesPrompt()
        val sessionId = currentChatId ?: ""
        
        ChatGenerationManager.startGeneration(this, engine, sessionId, systemPrompt, chatTree, userNode, newAiNode, currentImageEntry?.uri?.toString())
        updateSendButtonForGeneration()
    }

    private fun showEditUserMessageDialog(userNode: ChatNode, recyclerView: RecyclerView) {
        val input = EditText(this).apply {
            setText(userNode.text)
            setTextColor(Color.WHITE)
        }
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("メッセージを編集して再送信")
            .setView(input)
            .setPositiveButton("送信") { _, _ ->
                val newText = input.text.toString().trim()
                if (newText.isNotEmpty()) {
                    val parentId = userNode.parentId
                    val newNode = ChatNode(text = newText, isUser = true, parentId = parentId)
                    addNodeToTree(newNode)
                    sendToLlm(newNode, recyclerView)
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun applyChatBackgroundDim() {
        val dimOverlay = findViewById<View>(R.id.dim_overlay) ?: return
        if (intent.getStringExtra("IMAGE_URI") != null) {
            dimOverlay.alpha = 0f
            return
        }
        val wallpaperOpacity = getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getInt("chat_wallpaper_opacity", 100)
        dimOverlay.alpha = (100 - wallpaperOpacity) / 100f
    }

    private fun applyVisualConfigs() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        applyChatBackgroundDim()
        if (!::adapter.isInitialized) return
        val bubbleOpacity = prefs.getInt("chat_bubble_opacity", 60)
        adapter.setBubbleOpacity(bubbleOpacity)
        val bubbleWidth = prefs.getInt("chat_bubble_width", 670)
        adapter.setBubbleWidth(bubbleWidth)
        val inputOpacity = prefs.getInt("chat_input_opacity", 100)
        findViewById<View>(R.id.input_container).alpha = inputOpacity / 100f

        val fadeEnabled = prefs.getBoolean("chat_fade_enabled", false)
        val fadeLayout = findViewById<FadingLayout>(R.id.fade_layout)
        val recyclerView = findViewById<RecyclerView>(R.id.chat_recycler_view)
        val density = resources.displayMetrics.density
        
        fadeLayout.fadeEnabled = fadeEnabled
        if (fadeEnabled) {
            val fStart = prefs.getInt("chat_fade_start", 300)
            fadeLayout.fadeStart = fStart.toFloat() * density
            val fHeightProgress = prefs.getInt("chat_fade_height_progress", 40)
            val totalFadeHeight = (fHeightProgress + 10).toFloat() * density
            fadeLayout.fadeHeight = totalFadeHeight
            
            val extraMargin = (32 * density).toInt()
            val totalPaddingTop = (fadeLayout.fadeStart + totalFadeHeight).toInt() + extraMargin
            
            recyclerView.setPadding(0, totalPaddingTop, 0, (16 * density).toInt())
        } else {
            recyclerView.setPadding(0, (64 * density).toInt(), 0, (16 * density).toInt())
        }
        recyclerView.clipToPadding = false
        fadeLayout.invalidate()
    }

    override fun onResume() {
        super.onResume()
        replyChatResumed = true
        ChatReplyNotifications.viewing(this, replyNoticeOwner, currentChatId)

        updateSendButtonForGeneration()
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.edit().putBoolean("is_chat_active", true).apply()
        updateChatActiveSetLabel()
        currentChatId?.let { chatId ->
            val isGeneratingThisSession = ChatGenerationManager.isGenerating && ChatGenerationManager.activeSessionId == chatId
            if (isGeneratingThisSession) {
                recyclerView.post {
                    chatStick.syncFromDistance(chatDistanceFromBottomPx())
                    followChatIfStuck()
                }
            } else if (chatTree.nodes.isEmpty()) {
                chatTree = ChatSessionManager.loadSessionData(this, chatId)
                buildDisplayList()
                restoreSavedChatViewport(chatId)
            }
        }
        ChatGenerationManager.registerListener(this)
        triggerCloudSync(force = false, showFeedback = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(ChatReplyNotifications.EXTRA_SESSION, replySessionPinned)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        replyChatResumed = false
        ChatReplyNotifications.leave(replyNoticeOwner)
        super.onPause()
        persistCurrentChatLink()
        saveChatViewport()
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.edit().putBoolean("is_chat_active", false).apply()
        ChatGenerationManager.unregisterListener(this)
        stopLiveWatch()
        ChatRealtimeCloudSync.flushPendingPushesAsync(this)
    }

    override fun onDestroy() {
        cancelFirstLine()
        ChatReplyNotifications.leave(replyNoticeOwner)
        super.onDestroy()
        ChatGenerationManager.unregisterListener(this)
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        settingsPrefs.edit().putBoolean("is_chat_active", false).apply()
        settingsPrefs.unregisterOnSharedPreferenceChangeListener(this)
        personaPrefsListener?.let {
            getSharedPreferences("user_persona_prefs", Context.MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(it)
        }
        personaPrefsListener = null
        stopLiveWatch()
        try {
            unregisterReceiver(wallpaperChangeReceiver)
        } catch (e: Exception) {
        }
        persistCurrentChatLink()
        saveChatViewport()
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
    }

    override fun onProgress(text: String, isComplete: Boolean, modelName: String?, error: String?, nodeId: String?) {
        runOnUiThread {
            updateSendButtonForGeneration()
            val aiNodeId = nodeId ?: ChatGenerationManager.activeAiNodeId ?: return@runOnUiThread
            val aiNode = chatTree.nodes[aiNodeId] ?: return@runOnUiThread

            if (error != null) {
                if (ChatInterruptPolicy.isPendingPlaceholder(aiNode.text)) {
                    aiNode.text = "【エラー】${error}"
                }
            } else {
                aiNode.text = text
                if (modelName != null) {
                    aiNode.modelName = modelName
                }
            }

            val index = displayMessages.indexOfLast { it.node.id == aiNodeId }
            val move = shouldMoveChatWithGeneration()
            if (index >= 0 && ::adapter.isInitialized) {
                if (isComplete || error != null) {
                    val holder = if (::recyclerView.isInitialized) {
                        recyclerView.findViewHolderForAdapterPosition(index)
                    } else {
                        null
                    }
                    val bind = ChatAutoScrollPolicy.shouldBindStreamingText(
                        itemIsAttached = holder != null,
                        lastVisiblePosition = lastVisibleChatPosition(),
                        changedIndex = index
                    )
                    val anchor = if (!move) captureChatViewport() else null
                    if (bind) {
                        adapter.notifyItemChanged(index)
                    }
                    if (move) {
                        viewportRestoreSeq++
                        scrollChatToBottom(force = true)
                    } else {
                        cancelPendingBottomScroll()
                        if (anchor != null) restoreChatViewportAfterLayout(anchor)
                    }
                } else {
                    applyStreamingItemChange(index)
                }
            } else if (move) {
                buildDisplayList()
                viewportRestoreSeq++
                scrollChatToBottom(force = true)
            } else if (index < 0 && ::adapter.isInitialized) {
                val anchor = captureChatViewport()
                buildDisplayList()
                if (anchor != null) restoreChatViewportAfterLayout(anchor)
            }

            if (isComplete) {
                updateCounter()
                val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
                if (ChatSuggestionUiPolicy.shouldToastFailure(
                        enabled = prefs.getBoolean("chat_suggest_reply", true),
                        isComplete = true,
                        isError = error != null,
                        suggestionA = aiNode.suggestionA,
                        suggestionB = aiNode.suggestionB,
                        suggestionC = aiNode.suggestionC
                    )
                ) {
                    Toast.makeText(this, ChatSuggestionUiPolicy.FAILED_TOAST, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (!ChatRealtimeCloudSync.isApplyingRemote && key != null && key in ChatRealtimeCloudSync.WATCHED_SETTINGS_KEYS) {
            ChatRealtimeCloudSync.schedulePushConfig(this)
        }
        if (key?.startsWith("chat_") == true || key == "openrouter_api_key" || key == "cached_openrouter_models") {
            runOnUiThread {
                applyVisualConfigs()
                updateCounter()
            }
        }
    }

    private fun isDraftGeneratedImage(entry: ImageEntry?): Boolean {
        val uri = entry?.uri?.toString() ?: return false
        return DataManager.findImageByUri(uri) == null
    }

    private fun persistImageBinding(entry: ImageEntry?, saveLibrary: Boolean = false) {
        val target = entry ?: return
        if (isDraftGeneratedImage(target)) {
            GeneratedImageDraftStore.save(this, target.uri, target)
        } else if (saveLibrary) {
            DataManager.saveData(this, createBackup = false)
        }
    }

    private fun bindChatToImage(entry: ImageEntry?, chatId: String?) {
        if (chatId != currentChatId) {
            replySessionPinned = null
        }
        entry?.linkedChatId = chatId
        val uri = entry?.uri ?: return
        val key = GeneratedImageIdentity.canonicalKey(uri.toString())
        ChatSessionManager.setLinkedChatId(this, key, chatId)
        if (key != uri.toString()) {
            ChatSessionManager.setLinkedChatId(this, uri.toString(), chatId)
        }
    }

    private fun persistCurrentChatLink() {
        val entry = currentImageEntry ?: return
        val chatId = entry.linkedChatId ?: currentChatId
        if (chatId.isNullOrBlank()) return
        entry.linkedChatId = chatId
        bindChatToImage(entry, chatId)
                    persistImageBinding(entry, saveLibrary = true)
    }

    private fun createNewSessionFromTags(isAutoGenerated: Boolean = false) {
        val tags = currentImageEntry?.tags?.take(3) ?: emptyList()
        val sessionName = if (tags.isNotEmpty()) {
            tags.joinToString(" ") { "#$it" }
        } else {
            "Untitled Session"
        }
        val prefix = if (isAutoGenerated) "⏳ " else ""
        val newId = ChatSessionManager.createNewSession(this, prefix + sessionName)
        
        bindChatToImage(currentImageEntry, newId)
        currentChatId = newId
        
        persistImageBinding(currentImageEntry)
    }

    private fun getMemoriesPrompt(): String {
        if (MemoryManager.memories.isEmpty()) return ""
        val builder = StringBuilder("\n過去の記憶:\n")
        MemoryManager.memories.forEach { builder.append("- $it\n") }
        return builder.toString()
    }

    private var lastLoadedImageUri: String? = null

    private fun loadCurrentSession() {
        cancelFirstLine()
        val notifiedSession = replySessionPinned
        lastLoadScheduledViewportRestore = false
        persistCurrentChatLink()
        saveChatViewport()
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }

        replySessionPinned = notifiedSession
        intent.removeExtra(ChatReplyNotifications.EXTRA_SESSION)
        if (notifiedSession != null) {
            if (ChatSessionManager.getSessionName(this, notifiedSession) == null) {
                replySessionPinned = null
                Toast.makeText(this, "このチャットは削除されています。", Toast.LENGTH_LONG).show()
                return
            }
            val imageUri = intent.getStringExtra("IMAGE_URI")
            val image = DataManager.allImages.find { it.uri.toString() == imageUri }
                ?: imageUri?.let { GeneratedImageDraftStore.entryFor(this, android.net.Uri.parse(it)) }
            // 結びつけが変わった画像へ古い会話を再保存しない。
            currentImageEntry = image?.takeIf {
                val link = it.linkedChatId
                    ?: ChatSessionManager.getLinkedChatId(this, GeneratedImageIdentity.canonicalKey(it.uri.toString()))
                    ?: ChatSessionManager.getLinkedChatId(this, it.uri.toString())
                link == notifiedSession
            }
            lastLoadedImageUri = currentImageEntry?.uri?.toString()
            currentChatId = notifiedSession
            chatTree = ChatGenerationManager.currentTree(notifiedSession)
                ?: ChatSessionManager.loadSessionData(this, notifiedSession)
            val background = findViewById<ImageView>(R.id.chat_background_image)
            background.setImageDrawable(null)
            background.visibility = if (currentImageEntry == null) { View.GONE } else { View.VISIBLE }
            currentImageEntry?.let { Glide.with(this).load(it.uri).into(background) }
            buildDisplayList()
            restoreSavedChatViewport(notifiedSession)
            updateIntegrityWarnings()
            return
        }

        val intentUri = intent.getStringExtra("IMAGE_URI")
        if (intentUri == null) {
            findViewById<ImageView>(R.id.chat_background_image)?.apply {
                visibility = View.GONE
                setImageDrawable(null)
            }
        }
        updateChatActiveSetLabel()

        val entry = if (intentUri != null) {
            DataManager.allImages.find { it.uri.toString() == intentUri }
                ?: GeneratedImageDraftStore.entryFor(this, android.net.Uri.parse(intentUri))
        } else {
            val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            val activeSetName = currentChatSetName() ?: return
            val activeIndex = settingsPrefs.getInt("last_index_for_album_$activeSetName", 0)
            val set = DataManager.imageSetList.find { it.name == activeSetName } ?: return
            val filtered = set.filterImages(DataManager.allImages).filter { it.isActive }
            if (filtered.isEmpty()) return
            filtered[activeIndex.coerceIn(0, filtered.size - 1)]
        }

        if (entry != null) {
            val entryUri = entry.uri.toString()
            val imageChanged = entryUri != lastLoadedImageUri
            lastLoadedImageUri = entryUri

            val bgView = findViewById<ImageView>(R.id.chat_background_image)
            if (intentUri != null) {
                bgView.visibility = View.VISIBLE
                bgView.setBackgroundColor(Color.BLACK)
                val cached = OriginalImageMemoryCache.getFileIfPresent(entry.uri)
                val thumbnail = ChatPinnedBackgroundPolicy.thumbnailUri(
                    intent.getStringExtra("THUMBNAIL_URI"),
                    entry.thumbnailUri?.toString()
                )
                val request = Glide.with(this)
                    .load(cached ?: entryUri)
                    .diskCacheStrategy(
                        if (cached != null) DiskCacheStrategy.RESOURCE
                        else ImageStoragePolicy.glideDiskCache(entry.uri)
                    )
                    .placeholder(ColorDrawable(Color.BLACK))
                    .error(ColorDrawable(Color.BLACK))
                    .dontAnimate()
                if (cached == null && thumbnail != null) {
                    request.thumbnail(Glide.with(this).load(android.net.Uri.parse(thumbnail)))
                }
                request.into(bgView)
            } else {
                bgView.visibility = View.GONE
                bgView.setImageDrawable(null)
            }
            applyChatBackgroundDim()

            currentImageEntry = entry
            val storedLink = ChatSessionManager.getLinkedChatId(this, GeneratedImageIdentity.canonicalKey(entryUri))
                ?: ChatSessionManager.getLinkedChatId(this, entryUri)
            val resolvedChatId = entry.linkedChatId ?: storedLink
            if (!resolvedChatId.isNullOrBlank() && entry.linkedChatId != resolvedChatId) {
                entry.linkedChatId = resolvedChatId
            }
            if (!entry.linkedChatId.isNullOrBlank() && storedLink != entry.linkedChatId) {
                ChatSessionManager.setLinkedChatId(this, entryUri, entry.linkedChatId)
            }

            val decision = ChatRestorePolicy.decide(
                imageChanged = imageChanged,
                resolvedChatId = resolvedChatId,
                currentChatId = currentChatId,
                memoryHasMessages = chatTree.nodes.isNotEmpty()
            )
            when (decision.action) {
                ChatRestorePolicy.Action.KEEP_MEMORY -> { }
                ChatRestorePolicy.Action.LOAD_DISK -> {
                    val sessionId = decision.sessionId
                    if (!sessionId.isNullOrBlank()) {
                        currentChatId = sessionId
                        chatTree = ChatGenerationManager.currentTree(sessionId)
                            ?: ChatSessionManager.loadSessionData(this, sessionId)
                        checkAndInitializeGreeting()
                        buildDisplayList()
                        restoreSavedChatViewport(sessionId)
                    }
                }
                ChatRestorePolicy.Action.RELINK_MEMORY -> {
                    bindChatToImage(entry, currentChatId)
                    DataManager.saveData(this, createBackup = false)
                }
                ChatRestorePolicy.Action.START_FRESH -> {
                    currentChatId = null
                    chatTree = ChatTree(mutableMapOf(), null)
                    checkAndInitializeGreeting()
                    buildDisplayList()
                }
            }
            
            updateIntegrityWarnings()
            scheduleTagVariantPicker()
        }
    }

    /**
     * チャットがまだ始まっていない状態なら、複数の文章（性格）を持つタグの
     * 選択UIを画面の最初に表示する。ビュー構築が終わってから表示するため一旦postする。
     */
    private fun scheduleTagVariantPicker(force: Boolean = false) {
        findViewById<View>(R.id.root_layout).post {
            maybeShowTagVariantPicker(force)
        }
    }

    /**
     * 複数の文章を持つタグがあれば性格選択UIを出す。
     * @return 実際にUIを表示したかどうか
     */
    private fun maybeShowTagVariantPicker(force: Boolean = false): Boolean {
        val entry = currentImageEntry ?: return false
        val imageKey = GeneratedImageIdentity.canonicalKey(entry.uri.toString())

        if (!force) {
            // 同じ画像で一度出したら、同じ起動中は出し直さない
            if (variantPickerShownForImage == imageKey) return false
            // チャットがひとつも存在していない（ユーザーの発言がまだ無い）時だけ出す
            if (chatTree.nodes.values.any { it.isUser }) return false
        }

        val priorityMap = TagManager.categories.flatMap { it.tags }
            .withIndex().associate { it.value to it.index }
        val effective = TagManager.getEffectiveTags(entry.tags)
        val multiTags = effective
            .filter { TagManager.getTagPromptVariants(it).size >= 2 }
            .sortedBy { priorityMap[it] ?: Int.MAX_VALUE }

        variantPickerShownForImage = imageKey
        if (multiTags.isEmpty()) return false

        activeTagVariants.clear()
        activeTagVariants.putAll(TagVariantPolicy.loadSelection(this, imageKey))
        showTagVariantPickerDialog(imageKey, multiTags)
        return true
    }

    /**
     * Material Design 3 の選択画面：タグごとに「どの性格を発動させるか」を選ぶ。
     */
    private fun showTagVariantPickerDialog(imageKey: String, multiTags: List<String>) {
        val (_, view) = Md3PopupDialog.inflate(this, R.layout.dialog_tag_variant_picker)
        val sections = view.findViewById<LinearLayout>(R.id.ll_variant_picker_sections)

        val selections = mutableMapOf<String, String>()
        selections.putAll(activeTagVariants)

        multiTags.forEach { tag ->
            val variants = TagManager.getTagPromptVariants(tag)

            val label = MaterialTextView(md3Context).apply {
                text = "#$tag（${variants.size}通り）"
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
                setTextColor(md3Color(com.google.android.material.R.attr.colorPrimary))
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 16.dp() }
                layoutParams = params
            }
            sections.addView(label)

            val preview = MaterialTextView(md3Context).apply {
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                setTextColor(md3Color(com.google.android.material.R.attr.colorOnSurfaceVariant))
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 4.dp() }
                layoutParams = params
            }

            fun refreshPreview() {
                val name = selections[tag]
                val text = TagVariantPolicy.resolveText(variants, name)
                val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                preview.text = firstLine.ifEmpty { "（まだ文章が書かれていない）" }
            }
            refreshPreview()
            sections.addView(preview)

            val group = com.google.android.material.button.MaterialButtonToggleGroup(md3Context).apply {
                isSingleSelection = true
                isSelectionRequired = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 8.dp() }
            }

            val defaultName = TagVariantPolicy.defaultVariantName(variants)
            val storedName = selections[tag]?.takeIf { saved -> variants.any { it.name == saved } }
            val selectedName = storedName ?: defaultName
            selections[tag] = selectedName

            variants.forEach { variant ->
                val btn = MaterialButton(md3Context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    id = View.generateViewId()
                    text = variant.name
                    isCheckable = true
                    isChecked = variant.name == selectedName
                }
                group.addView(btn)
            }
            group.addOnButtonCheckedListener { _, checkedId, isChecked ->
                if (!isChecked) return@addOnButtonCheckedListener
                val checkedIndex = group.indexOfChild(view.findViewById<View>(checkedId))
                if (checkedIndex in variants.indices) {
                    selections[tag] = variants[checkedIndex].name
                    refreshPreview()
                }
            }
            sections.addView(group)
        }

        val dialog = Md3PopupDialog.show(this, view)

        view.findViewById<View>(R.id.btn_variant_picker_close).setOnClickListener {
            dialog.dismiss()
        }
        view.findViewById<View>(R.id.btn_variant_picker_apply).setOnClickListener {
            activeTagVariants.clear()
            activeTagVariants.putAll(selections)
            TagVariantPolicy.saveSelection(this, imageKey, selections)
            dialog.dismiss()
            Toast.makeText(this, "発動させる性格を設定したわよ！", Toast.LENGTH_SHORT).show()
        }
    }

    /** 現在の画像で、タグに発動させる性格（バリエーション名）を返す。 */
    private fun activeVariantNameFor(tag: String): String {
        return TagVariantPolicy.resolveName(TagManager.getTagPromptVariants(tag), activeTagVariants[tag])
    }

    /** 現在の画像で、タグが実際に発動させる文章を返す。 */
    private fun activePromptFor(tag: String): String {
        return TagVariantPolicy.resolveText(TagManager.getTagPromptVariants(tag), activeTagVariants[tag])
    }

    private fun checkAndInitializeGreeting() {
        val entry = currentImageEntry ?: return
        if (chatTree.nodes.isEmpty()) {
            val meta = TavernCardParser.getTavernMeta(entry.description)
            val greeting = meta?.optString("first_mes")
            if (!greeting.isNullOrBlank()) {
                if (currentChatId == null) {
                    createNewSessionFromTags(isAutoGenerated = true)
                }
                val firstNode = ChatNode(
                    id = java.util.UUID.randomUUID().toString(),
                    text = greeting,
                    isUser = false,
                    parentId = null
                )
                chatTree.nodes[firstNode.id] = firstNode
                chatTree.currentNodeId = firstNode.id
                currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }
            }
        }
    }

    private fun updateIntegrityWarnings() {
        val container = findViewById<LinearLayout>(R.id.warning_container) ?: return
        container.removeAllViews()

        val entry = currentImageEntry ?: return
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val monitoredCats = prefs.getStringSet("integrity_monitored_categories", emptySet()) ?: emptySet()
        val monitorImageDesc = prefs.getBoolean("integrity_monitor_image_description", false)
        
        if (monitoredCats.isEmpty() && !monitorImageDesc) return

        if (monitorImageDesc && entry.description.isNullOrBlank()) {
            val warningView = TextView(this).apply {
                text = "⚠️ 個別プロンプトが未設定です"
                setTextColor(android.graphics.Color.parseColor("#FFCC00"))
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setPadding(16, 8, 16, 8)
                background = GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#33FFCC00"))
                    cornerRadius = 8f
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 8, 0, 8)
                }
            }
            container.addView(warningView)
        }

        val imageTags = entry.tags
        monitoredCats.forEach { catName ->
            val category = TagManager.categories.find { it.name == catName } ?: return@forEach
            val hasTagInCategory = imageTags.any { tag -> category.tags.contains(tag) }
            
            if (!hasTagInCategory) {
                val warningView = TextView(this).apply {
                    text = "⚠️ $catName タグが入っていません"
                    setTextColor(android.graphics.Color.parseColor("#FFCC00"))
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(16, 8, 16, 8)
                    background = GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#33FFCC00"))
                        cornerRadius = 8f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 8, 0, 8)
                    }
                }
                container.addView(warningView)
            }
        }
    }

    private fun showOptionsMenu(view: View) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val localName = LlmInferenceEngine.loadedModelName
            ?: LocalModelManager.getSelectedModel(this)?.file?.nameWithoutExtension
            ?: LocalModelManager.getFirstAvailableModel(this)?.file?.nameWithoutExtension
        val supportsReasoning = ChatReasoningPolicy.isCurrentTargetSupported(
            prefs,
            DEFAULT_OPENROUTER_MODEL,
            localName
        )
        val retryShort = ChatGenerationManager.formatAutoRetriesShort(this)
        val entries = buildList<Pair<String, () -> Unit>> {
            add("ビジュアル設定" to { showVisualConfigDialog() })
            add("チャットの結びつけ" to { showSessionSelectionDialog() })
            add("性格を選択" to {
                if (!maybeShowTagVariantPicker(force = true)) {
                    Toast.makeText(this@ChatOverlayActivity, "この画像には性格を選べるタグ（複数の文章を持つタグ）がないわよ！", Toast.LENGTH_SHORT).show()
                }
            })
            add("新しいチャットを開始" to {
                if (currentChatId != null) {
                    showStartNewChatDialog()
                } else {
                    if (chatTree.nodes.isNotEmpty()) {
                        handleResetChat()
                    } else {
                        Toast.makeText(this@ChatOverlayActivity, "現在、新しいチャットセッションが開始されています。", Toast.LENGTH_SHORT).show()
                    }
                }
            })
            add("返信通知のON / OFF" to { showReplyNoticeOptions() })
            add("エラー時の自動再試行回数（現在: $retryShort）" to {
                ChatGenerationManager.showAutoRetryCountDialog(md3Context)
            })
            if (supportsReasoning) {
                val reasoningSummary = ChatReasoningPolicy.currentSummary(prefs)
                add("推論・エフォート設定（現在: $reasoningSummary）" to { showReasoningOptions() })
            }
        }
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("チャットオプション")
            .setItems(entries.map { it.first }.toTypedArray()) { _, which ->
                entries.getOrNull(which)?.second?.invoke()
            }
            .show()
    }

    private fun showReasoningOptions(onUpdated: (() -> Unit)? = null) {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val efforts = ChatReasoningPolicy.Effort.values()
        val isEnabled = ChatReasoningPolicy.Mode.fromPrefs(prefs) == ChatReasoningPolicy.Mode.ENABLED
        val currentEffort = ChatReasoningPolicy.Effort.fromPrefs(prefs)
        val labels = Array(efforts.size + 1) { idx ->
            if (idx == 0) "OFF（推論せず即答）" else "ON · ${efforts[idx - 1].label}"
        }
        val current = if (!isEnabled) {
            0
        } else {
            efforts.indexOf(currentEffort).let { if (it >= 0) it + 1 else 2 }
        }
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("推論（思考）とエフォート設定")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                dialog.dismiss()
                if (which == 0) {
                    ChatReasoningPolicy.save(prefs, ChatReasoningPolicy.Mode.DISABLED)
                    Toast.makeText(this, "推論をOFFにしました。", Toast.LENGTH_SHORT).show()
                } else {
                    val selected = efforts.getOrElse(which - 1) { ChatReasoningPolicy.Effort.DEFAULT }
                    ChatReasoningPolicy.save(prefs, ChatReasoningPolicy.Mode.ENABLED)
                    ChatReasoningPolicy.saveEffort(prefs, selected)
                    Toast.makeText(this, "推論をON（${selected.label}）にしました。", Toast.LENGTH_SHORT).show()
                }
                onUpdated?.invoke()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showReplyNoticeOptions() {
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("返信通知（開始・完了）")
            .setSingleChoiceItems(arrayOf("OFF", "ON"), if (ChatReplyNotifications.enabled(this)) { 1 } else { 0 }) { dialog, which ->
                dialog.dismiss()
                if (which == 0) {
                    ChatReplyNotifications.configure(this, ChatReplyNoticePolicy.Setting.OFF)
                } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                    androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    replyPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    ChatReplyNotifications.configure(this, ChatReplyNoticePolicy.Setting.ON)
                }
            }
            .setNeutralButton("Androidの通知設定") { _, _ ->
                startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName))
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showStartNewChatDialog() {
        val cbDelete = android.widget.CheckBox(md3Context).apply {
            text = "現在のチャット履歴を完全に削除する"
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        }
        val cbApplyToOthers = android.widget.CheckBox(md3Context).apply {
            text = "このチャットを結びつけている他の全画像も、一斉に新しいチャットへ切り替える"
            setPadding(8.dp(), 8.dp(), 8.dp(), 8.dp())
        }
        val content = LinearLayout(md3Context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24.dp(), 8.dp(), 24.dp(), 8.dp())
            addView(cbDelete)
            addView(cbApplyToOthers)
        }
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("新しいチャットを開始")
            .setView(content)
            .setPositiveButton("開始") { _, _ ->
                processStartNewChat(cbDelete.isChecked, cbApplyToOthers.isChecked)
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun processStartNewChat(deleteOld: Boolean, applyToOthers: Boolean) {
        val oldChatId = currentChatId ?: return
        saveChatViewport()
        
        var newChatId: String? = null
        
        if (applyToOthers) {
            val tags = currentImageEntry?.tags?.take(3) ?: emptyList()
            val sessionName = if (tags.isNotEmpty()) tags.joinToString(" ") { "#$it" } else "Untitled Session"
            newChatId = ChatSessionManager.createNewSession(this, sessionName)
            
            val updates = mutableMapOf<String, String?>()
            DataManager.allImages.forEach { img ->
                if (img.linkedChatId == oldChatId) {
                    img.linkedChatId = newChatId
                    updates[img.uri.toString()] = newChatId
                }
            }
            ChatSessionManager.setLinkedChatIds(this, updates)
        } else {
            bindChatToImage(currentImageEntry, null)
        }
        
        currentChatId = newChatId
        
        if (deleteOld) {
            ChatSessionManager.deleteSession(this, oldChatId)
            if (!applyToOthers) {
                val updates = mutableMapOf<String, String?>()
                DataManager.allImages.forEach { img ->
                    if (img.linkedChatId == oldChatId) {
                        img.linkedChatId = null
                        updates[img.uri.toString()] = null
                    }
                }
                ChatSessionManager.setLinkedChatIds(this, updates)
            }
        }
        
        persistImageBinding(currentImageEntry, saveLibrary = true)
        
        chatTree = ChatTree(mutableMapOf(), null)
        buildDisplayList()
        Toast.makeText(this, "新規セッションの準備が完了しました。", Toast.LENGTH_SHORT).show()

        // 新しいチャットになるので、性格の選択UIをもう一度出す
        variantPickerShownForImage = null
        scheduleTagVariantPicker()
    }

    private fun showVisualConfigDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_visual_config, null)
        
        val sbWallpaper = dialogView.findViewById<SeekBar>(R.id.sb_wallpaper_opacity)
        val tvWallpaper = dialogView.findViewById<TextView>(R.id.tv_wallpaper_opacity_val)
        val sbBubble = dialogView.findViewById<SeekBar>(R.id.sb_bubble_opacity)
        val tvBubble = dialogView.findViewById<TextView>(R.id.tv_bubble_opacity_val)
        val sbWidth = dialogView.findViewById<SeekBar>(R.id.sb_bubble_width)
        val tvWidth = dialogView.findViewById<TextView>(R.id.tv_bubble_width_val)
        val sbInput = dialogView.findViewById<SeekBar>(R.id.sb_input_opacity)
        val tvInput = dialogView.findViewById<TextView>(R.id.tv_input_opacity_val)

        val swFade = dialogView.findViewById<SwitchCompat>(R.id.sw_fade_effect)
        val layoutFade = dialogView.findViewById<LinearLayout>(R.id.layout_fade_controls)
        val sbFadeStart = dialogView.findViewById<SeekBar>(R.id.sb_fade_start)
        val tvFadeStart = dialogView.findViewById<TextView>(R.id.tv_fade_start_val)
        val sbFadeHeight = dialogView.findViewById<SeekBar>(R.id.sb_fade_height)
        val tvFadeHeight = dialogView.findViewById<TextView>(R.id.tv_fade_height_val)

        val wOpacity = prefs.getInt("chat_wallpaper_opacity", 100)
        sbWallpaper.progress = wOpacity
        tvWallpaper.text = "$wOpacity%"

        val bOpacity = prefs.getInt("chat_bubble_opacity", 60)
        sbBubble.progress = bOpacity
        tvBubble.text = "$bOpacity%"

        val bWidth = prefs.getInt("chat_bubble_width", 670)
        sbWidth.progress = bWidth
        tvWidth.text = "${bWidth}px"

        val iOpacity = prefs.getInt("chat_input_opacity", 100)
        sbInput.progress = iOpacity
        tvInput.text = "$iOpacity%"

        val fEnabled = prefs.getBoolean("chat_fade_enabled", false)
        swFade.isChecked = fEnabled
        layoutFade.visibility = if (fEnabled) View.VISIBLE else View.GONE

        val fStart = prefs.getInt("chat_fade_start", 300)
        sbFadeStart.progress = fStart
        tvFadeStart.text = "${fStart}px"

        val fHeightProgress = prefs.getInt("chat_fade_height_progress", 40)
        sbFadeHeight.max = 90
        sbFadeHeight.progress = fHeightProgress
        tvFadeHeight.text = "${fHeightProgress + 10}px"

        sbWallpaper.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvWallpaper.text = "$p%"
                prefs.edit().putInt("chat_wallpaper_opacity", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbBubble.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvBubble.text = "$p%"
                prefs.edit().putInt("chat_bubble_opacity", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbWidth.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvWidth.text = "${p}px"
                prefs.edit().putInt("chat_bubble_width", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbInput.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvInput.text = "$p%"
                prefs.edit().putInt("chat_input_opacity", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        swFade.setOnCheckedChangeListener { _, isChecked ->
            layoutFade.visibility = if (isChecked) View.VISIBLE else View.GONE
            prefs.edit().putBoolean("chat_fade_enabled", isChecked).apply()
        }

        sbFadeStart.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                tvFadeStart.text = "${p}px"
                prefs.edit().putInt("chat_fade_start", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        sbFadeHeight.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, b: Boolean) {
                val realValue = p + 10
                tvFadeHeight.text = "${realValue}px"
                prefs.edit().putInt("chat_fade_height_progress", p).apply()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        MaterialAlertDialogBuilder(md3Context)
            .setView(dialogView)
            .setPositiveButton("閉じる", null)
            .show()
    }

    private fun showSessionSelectionDialog() {
        val allSessions = ChatSessionManager.getAllSessions(this)
        val savedSessions = allSessions.filter { !it.second.startsWith("⏳ ") }.toMutableList()
        
        if (savedSessions.isEmpty()) {
            Toast.makeText(this, "保存されたチャットセッションが存在しません。一時チャットに名称を設定して保存してください。", Toast.LENGTH_LONG).show()
            return
        }

        val rv = RecyclerView(md3Context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 800)
            layoutManager = LinearLayoutManager(this@ChatOverlayActivity)
        }

        val dialog = MaterialAlertDialogBuilder(md3Context)
            .setTitle("どのチャットを呼び出す？")
            .setView(rv)
            .setNegativeButton("キャンセル", null)
            .create()

        val sessionAdapter = ChatSessionAdapter(
            savedSessions,
            onSelect = { id, name ->
                showSessionPreviewDialog(id, name, dialog)
            },
            onMenuClick = { id, name, anchor ->
                showSessionContextMenu(id, name, anchor, dialog) {
                    dialog.dismiss()
                    showSessionSelectionDialog()
                }
            }
        )
        rv.adapter = sessionAdapter
        dialog.show()
    }

    private fun showSessionPreviewDialog(sessionId: String, sessionName: String, parentDialog: AlertDialog) {
        val previewTree = ChatSessionManager.loadSessionData(this, sessionId)
        
        val path = mutableListOf<ChatNode>()
        var trace = previewTree.currentNodeId
        while (trace != null) {
            val node = previewTree.nodes[trace]
            if (node != null) {
                path.add(0, node)
                trace = node.parentId
            } else break
        }
        
        val recentMessages = path.takeLast(10)
        val previewText = StringBuilder()
        if (recentMessages.isEmpty()) {
            previewText.append("メッセージはありません。")
        } else {
            recentMessages.forEach { msg ->
                val speaker = if (msg.isUser) "あなた" else "AI"
                previewText.append("[$speaker]\n${msg.text}\n\n")
            }
        }
        
        val dialog = MaterialAlertDialogBuilder(md3Context).create()
        
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1C1B1F"))
                setStroke(3, android.graphics.Color.parseColor("#49454F"))
                cornerRadius = 48f
            }
            
            addView(TextView(this@ChatOverlayActivity).apply {
                text = "PREVIEW: $sessionName"
                setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                textSize = 14f
                letterSpacing = 0.1f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, 24)
            })
            
            val scrollView = ScrollView(this@ChatOverlayActivity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    (resources.displayMetrics.density * 250).toInt()
                )
            }
            val tvPreview = TextView(this@ChatOverlayActivity).apply {
                text = previewText.toString().trim()
                setTextColor(android.graphics.Color.parseColor("#E6E1E5"))
                textSize = 13f
            }
            scrollView.addView(tvPreview)
            addView(scrollView)
            
            addView(View(this@ChatOverlayActivity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2).apply {
                    setMargins(0, 32, 0, 32)
                }
                setBackgroundColor(android.graphics.Color.parseColor("#2B2930"))
            })
            
            val btnLayout = LinearLayout(this@ChatOverlayActivity).apply {
                orientation = LinearLayout.VERTICAL
                
                val btnLinkSingle = TextView(this@ChatOverlayActivity).apply {
                    text = "この画像だけに結びつける"
                    setTextColor(android.graphics.Color.WHITE)
                    setPadding(32, 24, 32, 24)
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#1C1B1F"))
                        setStroke(2, android.graphics.Color.parseColor("#D0BCFF"))
                        cornerRadius = 16f
                    }
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener {
                        bindChatToImage(currentImageEntry, sessionId)
                        DataManager.saveData(this@ChatOverlayActivity, createBackup = false)
                        loadCurrentSession()
                        dialog.dismiss()
                        parentDialog.dismiss()
                        Toast.makeText(this@ChatOverlayActivity, "この画像にセッションを紐付けました。", Toast.LENGTH_SHORT).show()
                    }
                }
                
                val btnLinkSet = TextView(this@ChatOverlayActivity).apply {
                    text = "今のセット全体に結びつける"
                    setTextColor(android.graphics.Color.BLACK)
                    setPadding(32, 24, 32, 24)
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#6750A4"))
                        cornerRadius = 16f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 16, 0, 16)
                    }
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener {
                        linkSessionToSet(sessionId)
                        dialog.dismiss()
                        parentDialog.dismiss()
                        Toast.makeText(this@ChatOverlayActivity, "アルバム内の全画像にセッションを紐付けました。", Toast.LENGTH_SHORT).show()
                    }
                }

                val btnDelete = TextView(this@ChatOverlayActivity).apply {
                    text = "このチャットを削除する"
                    setTextColor(android.graphics.Color.parseColor("#F2B8B5")) 
                    setPadding(32, 24, 32, 24)
                    gravity = android.view.Gravity.CENTER
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(android.graphics.Color.parseColor("#2B2930"))
                        setStroke(2, android.graphics.Color.parseColor("#F2B8B5"))
                        cornerRadius = 16f
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, 0, 0, 16)
                    }
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener {
                        MaterialAlertDialogBuilder(md3Context)
                            .setTitle("最終確認")
                            .setMessage("『$sessionName』を完全に削除してもいい？\n結びついている画像の履歴も消えてしまうわ。")
                            .setPositiveButton("削除する") { _, _ ->
                                ChatSessionManager.deleteSession(this@ChatOverlayActivity, sessionId)
                                Toast.makeText(this@ChatOverlayActivity, "セッションを削除しました。", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                                parentDialog.dismiss()
                                
                                if (currentChatId == sessionId) {
                                    bindChatToImage(currentImageEntry, null)
                                    DataManager.saveData(this@ChatOverlayActivity, createBackup = false)
                                    loadCurrentSession()
                                }
                                
                                showSessionSelectionDialog()
                            }
                            .setNegativeButton("やめる", null)
                            .show()
                    }
                }

                val btnCancel = TextView(this@ChatOverlayActivity).apply {
                    text = "キャンセル"
                    setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                    setPadding(32, 24, 32, 24)
                    gravity = android.view.Gravity.CENTER
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setOnClickListener { dialog.dismiss() }
                }
                
                addView(btnLinkSet)
                addView(btnLinkSingle)
                addView(btnDelete)
                addView(btnCancel)
            }
            addView(btnLayout)
        }
        
        dialog.setView(dialogView)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun linkSessionToSet(sessionId: String) {
        replySessionPinned = null
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val activeSetName = settingsPrefs.getString("active_album_name_chat", null)
            ?: settingsPrefs.getString("active_album_name", null)
            ?: return
        val set = DataManager.imageSetList.find { it.name == activeSetName } ?: return
        
        val images = set.filterImages(DataManager.allImages)
        images.forEach { it.linkedChatId = sessionId }
        
        DataManager.saveData(this)
        loadCurrentSession()
    }

    private fun showSessionContextMenu(sessionId: String, currentName: String, anchor: View, parentDialog: AlertDialog, onUpdate: () -> Unit) {
        MaterialAlertDialogBuilder(md3Context)
            .setTitle(currentName)
            .setItems(arrayOf("名前を変更", "このチャットを削除")) { _, which ->
                when (which) {
                    0 -> showRenameInputDialog(sessionId, currentName, onUpdate)
                    1 -> MaterialAlertDialogBuilder(md3Context)
                        .setTitle("削除の確認")
                        .setMessage("『$currentName』を削除しますか？この操作は取り消せません。")
                        .setPositiveButton("削除") { _, _ ->
                            ChatSessionManager.deleteSession(this, sessionId)
                            Toast.makeText(this, "削除しました。", Toast.LENGTH_SHORT).show()
                            onUpdate()
                        }
                        .setNegativeButton("キャンセル", null)
                        .show()
                }
            }
            .show()
    }

    private fun showRenameInputDialog(sessionId: String, currentName: String, onUpdate: () -> Unit) {
        val input = EditText(md3Context).apply {
            setText(currentName)
        }
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("セッション名の変更")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    ChatSessionManager.renameSession(this, sessionId, newName)
                    Toast.makeText(this, "名称を変更しました。", Toast.LENGTH_SHORT).show()
                    onUpdate()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun sendSuggestedMessage(text: String) {
        submitOutgoingUserMessage(text)
    }

    /** サジェストだけを作り直す。会話履歴を渡し、返信本文は触らない。 */
    private fun retrySuggestions(node: ChatNode) {
        if (adapter.retryingSuggestionNodeId != null) {
            return
        }
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val history = ChatGenerationManager.recentHistory(chatTree, node.id)
        val rules = ChatInstructionPolicy.generationSuggestRules(
            prefs.getString(ChatInstructionPolicy.SUGGEST_KEY, null),
            prefs.getString("chat_suggest_custom_instructions", "") ?: ""
        )
        val systemPrompt = ChatInstructionPolicy.roleText(prefs.getString(ChatInstructionPolicy.ROLE_KEY, null)) +
            "\n" + getUserPersonaPrompt()

        adapter.retryingSuggestionNodeId = node.id
        refreshSuggestionRow(node.id)

        coroutineScope.launch {
            val raw = ChatSuggestionRetry.generate(this@ChatOverlayActivity, systemPrompt, history, rules)
            updateCounter()
            val parsed = ChatSuggestionRetry.parse(raw)
            if (parsed != null) {
                node.suggestionA = parsed.suggestionA
                node.suggestionB = parsed.suggestionB
                node.suggestionC = parsed.suggestionC
                currentChatId?.let { ChatSessionManager.saveSessionData(this@ChatOverlayActivity, it, chatTree) }
            } else {
                Toast.makeText(this@ChatOverlayActivity, ChatSuggestionUiPolicy.FAILED_TOAST, Toast.LENGTH_SHORT).show()
            }
            adapter.retryingSuggestionNodeId = null
            refreshSuggestionRow(node.id)
        }
    }

    private fun refreshSuggestionRow(nodeId: String) {
        val index = displayMessages.indexOfLast { it.node.id == nodeId }
        if (index >= 0) {
            adapter.notifyItemChanged(index)
        }
    }

    private fun submitOutgoingUserMessage(text: String) {
        if (text.isEmpty()) return
        cancelFirstLine()

        hideKeyboard()
        if (findViewById<View>(R.id.extra_menu_scroll).visibility == View.VISIBLE) {
            toggleExtraMenu()
        }
        if (currentChatId == null) {
            createNewSessionFromTags(isAutoGenerated = true)
        }
        val newNode = ChatNode(text = text, isUser = true, parentId = chatTree.currentNodeId)
        addNodeToTree(newNode)
        sendToLlm(newNode, recyclerView)
        chatInput.text.clear()
    }

    private fun sendToLlm(userNode: ChatNode, recyclerView: RecyclerView) {
        val aiNode = ChatNode(text = ChatPendingBubble.text(0), isUser = false, parentId = userNode.id)
        addNodeToTree(aiNode)
        chatStick.stickForNewContent()
        scrollChatToBottom(force = true)

        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val engine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"

        var systemPrompt = ChatInstructionPolicy.roleText(prefs.getString(ChatInstructionPolicy.ROLE_KEY, null)) + "\n" + getUserPersonaPrompt() + getActiveImageTagsPrompt() + getMemoriesPrompt()

        val isSuggestEnabled = prefs.getBoolean("chat_suggest_reply", true)
        if (isSuggestEnabled) {
            systemPrompt += "\n\n" + ChatInstructionPolicy.generationSuggestRules(
                prefs.getString(ChatInstructionPolicy.SUGGEST_KEY, null),
                prefs.getString("chat_suggest_custom_instructions", "") ?: ""
            )
        }

        val sessionId = currentChatId ?: ""
        ChatGenerationManager.startGeneration(this, engine, sessionId, systemPrompt, chatTree, userNode, aiNode, currentImageEntry?.uri?.toString())
        updateSendButtonForGeneration()
    }

    private fun showOpenRouterKeySelector() {
        val entries = OpenRouterManager.getApiKeys(this)
        if (entries.isEmpty()) {
            showOpenRouterKeyManagerDialog()
            return
        }

        val activeKey = OpenRouterManager.getActiveApiKey(this)
        val manualKey = OpenRouterManager.getManualSelectedKey(this)

        val dialog = MaterialAlertDialogBuilder(md3Context).create()
        
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1C1B1F"))
                setStroke(3, android.graphics.Color.parseColor("#49454F")) 
                cornerRadius = 48f
            }
        }

        dialogView.addView(TextView(this).apply {
            text = "SELECT ACCOUNT"
            setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            textSize = 14f
            letterSpacing = 0.2f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, 32)
        })

        entries.forEachIndexed { index, entry ->
            val count = OpenRouterManager.getUsageCount(this, entry.key)
            val max = entry.dailyMax
            val chargedMark = if (entry.charged) " [課金済み]" else ""
            val isManual = (entry.key == manualKey)
            val isActive = (entry.key == activeKey && manualKey == null)

            val btn = Button(this).apply {
                val breakdown = OpenRouterUsageCloudSync.getDeviceBreakdown(this@ChatOverlayActivity, entry.key)
                val breakdownText = if (breakdown.size >= 2) {
                    " · " + breakdown.joinToString(" / ") { (dev, cnt) -> "$dev:$cnt" }
                } else {
                    ""
                }
                var btnText = "${index + 1}. ${entry.label}$chargedMark ($count/$max$breakdownText)"
                if (isManual) btnText = "● $btnText (手動選択中)"
                else if (isActive) btnText = "○ $btnText (自動選択中)"
                text = btnText
                
                setTextColor(if (isManual || isActive) android.graphics.Color.parseColor("#D0BCFF") else Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (isManual || isActive) android.graphics.Color.parseColor("#2B2930") else android.graphics.Color.parseColor("#2B2930"))
                    setStroke(2, if (isManual || isActive) android.graphics.Color.parseColor("#D0BCFF") else android.graphics.Color.TRANSPARENT)
                    cornerRadius = 24f
                }
                
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                params.bottomMargin = 16
                layoutParams = params
                
                setOnClickListener {
                    if (count >= max) {
                        Toast.makeText(this@ChatOverlayActivity, "そのアカウントは使い切ってるわよ！別のを選んでね。", Toast.LENGTH_SHORT).show()
                    } else {
                        OpenRouterManager.setManualSelectedKey(this@ChatOverlayActivity, entry.key)
                        updateCounter()
                        dialog.dismiss()
                        Toast.makeText(this@ChatOverlayActivity, "アカウント『${entry.label}』に切り替えたわよ！☆", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            dialogView.addView(btn)
        }

        dialogView.addView(View(this).apply { 
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 32) 
        })

        val btnAuto = Button(this).apply {
            text = "自動ローテーションに戻す"
            setTextColor(Color.WHITE)
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                OpenRouterManager.setManualSelectedKey(this@ChatOverlayActivity, null)
                updateCounter()
                dialog.dismiss()
                Toast.makeText(this@ChatOverlayActivity, "自動ローテーションに戻したわ！", Toast.LENGTH_SHORT).show()
            }
        }
        dialogView.addView(btnAuto)

        val btnManage = Button(this).apply {
            text = "管理画面を開く"
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = 16
            layoutParams = params
            setOnClickListener {
                dialog.dismiss()
                showOpenRouterKeyManagerDialog()
            }
        }
        dialogView.addView(btnManage)

        dialog.setView(dialogView)
        dialog.show()
    }

    private fun showOpenRouterKeyManagerDialog() {
        val entries = OpenRouterManager.getApiKeys(this)
        val dialog = MaterialAlertDialogBuilder(md3Context).create()
        
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1C1B1F"))
                setStroke(3, android.graphics.Color.parseColor("#49454F")) 
                cornerRadius = 48f
            }
        }

        dialogView.addView(TextView(this).apply {
            text = "OPENROUTER API KEYS"
            setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            textSize = 14f
            letterSpacing = 0.2f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, 16)
        })

        dialogView.addView(TextView(this).apply {
            text = "ドラッグして優先順位を変更できるわよ！"
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            textSize = 10f
            setPadding(0, 0, 0, 32)
        })

        val rvKeys = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@ChatOverlayActivity)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f
            )
        }

        var orderAdapter: ApiKeyOrderAdapter? = null
        val touchHelper = ItemTouchHelper(object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder): Int {
                return makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            }
            override fun onMove(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val list = OpenRouterManager.getApiKeys(this@ChatOverlayActivity).toMutableList()
                val from = viewHolder.adapterPosition
                val to = target.adapterPosition
                val moved = list.removeAt(from)
                list.add(to, moved)
                OpenRouterManager.saveApiKeys(this@ChatOverlayActivity, list)
                orderAdapter?.moveItem(from, to)
                return true
            }
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
            override fun isLongPressDragEnabled(): Boolean = false 
            
            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    viewHolder?.itemView?.alpha = 0.7f
                    viewHolder?.itemView?.scaleX = 1.02f
                    viewHolder?.itemView?.scaleY = 1.02f
                }
                super.onSelectedChanged(viewHolder, actionState)
            }
            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.alpha = 1.0f
                viewHolder.itemView.scaleX = 1.0f
                viewHolder.itemView.scaleY = 1.0f
                updateCounter()
            }
        })

        orderAdapter = ApiKeyOrderAdapter(
            entries.toMutableList(), 
            this,
            onStartDrag = { vh -> touchHelper.startDrag(vh) },
            onItemClick = { pos -> 
                val currentEntries = OpenRouterManager.getApiKeys(this)
                showEditLabelDialog(currentEntries[pos], pos) {
                    showOpenRouterKeyManagerDialog()
                    dialog.dismiss()
                }
            },
            onDelete = { pos ->
                val list = OpenRouterManager.getApiKeys(this).toMutableList()
                list.removeAt(pos)
                OpenRouterManager.saveApiKeys(this@ChatOverlayActivity, list)
                showOpenRouterKeyManagerDialog()
                dialog.dismiss()
                updateCounter()
            }
        )
        rvKeys.adapter = orderAdapter
        touchHelper.attachToRecyclerView(rvKeys)
        dialogView.addView(rvKeys)

        val btnAdd = Button(this).apply {
            text = "+ 新しいアカウントを追加"
            setTextColor(Color.WHITE)
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = 32
            layoutParams = params
            setOnClickListener {
                val container = LinearLayout(this@ChatOverlayActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 32, 48, 32)
                }
                val inputLabel = EditText(this@ChatOverlayActivity).apply {
                    hint = "アカウント名 (例: メイン)"
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.GRAY)
                }
                val inputKey = EditText(this@ChatOverlayActivity).apply {
                    hint = "APIキー (sk-or-v1-...)"
                    setTextColor(Color.WHITE)
                    setHintTextColor(Color.GRAY)
                }
                container.addView(inputLabel)
                container.addView(inputKey)

                MaterialAlertDialogBuilder(md3Context)
                    .setTitle("アカウントの追加")
                    .setView(container)
                    .setPositiveButton("追加") { _, _ ->
                        val newLabel = inputLabel.text.toString().trim().ifEmpty { "Account #${entries.size + 1}" }
                        val newKey = inputKey.text.toString().trim()
                        if (newKey.isNotEmpty()) {
                            val list = OpenRouterManager.getApiKeys(this@ChatOverlayActivity).toMutableList()
                            list.add(OpenRouterManager.ApiKeyEntry(newKey, newLabel))
                            OpenRouterManager.saveApiKeys(this@ChatOverlayActivity, list)
                            
                            showOpenRouterKeyManagerDialog() 
                            dialog.dismiss()
                            
                            updateCounter()
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }
        dialogView.addView(btnAdd)

        val btnDone = Button(this).apply {
            text = "完了"
            setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = 16
            layoutParams = params
            setOnClickListener { dialog.dismiss() }
        }
        dialogView.addView(btnDone)

        dialog.setView(dialogView)
        dialog.show()
    }

    private fun showEditLabelDialog(entry: OpenRouterManager.ApiKeyEntry, position: Int, onComplete: () -> Unit) {
        val density = resources.displayMetrics.density
        val dp24 = (24 * density).toInt()
        val dp16 = (16 * density).toInt()
        val dp12 = (12 * density).toInt()
        val dp48 = (48 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp24, dp24, dp24, dp24)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1C1B1F"))
                setStroke(2, android.graphics.Color.parseColor("#49454F"))
                cornerRadius = 48f
            }
        }

        // 最上部: 課金済みアカウントかどうかのトグル＋クレジット残高表示
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val chargedTitle = TextView(this).apply {
            text = "CHARGED (課金済みアカウント)"
            setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            textSize = 11f
            letterSpacing = 0.1f
            setTypeface(null, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val swCharged = SwitchCompat(this).apply { isChecked = entry.charged }
        switchRow.addView(chargedTitle)
        switchRow.addView(swCharged)
        container.addView(switchRow)

        val tvBalance = TextView(this).apply {
            visibility = View.GONE
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            textSize = 12f
            setPadding(dp12, dp12, 0, dp12)
        }
        container.addView(tvBalance)

        val inputLabel = EditText(this).apply {
            setText(entry.label)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "Account Name"
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            setPadding(dp16, dp12, dp16, dp12)
            minHeight = dp48
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val inputApiKey = EditText(this).apply {
            setText(entry.key)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "sk-or-v1-..."
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            setPadding(dp16, dp12, dp16, dp12)
            minHeight = dp48
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val currentCount = OpenRouterManager.getUsageCount(this, entry.key)
        val inputCount = EditText(this).apply {
            setText(currentCount.toString())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "0 - max"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            setPadding(dp16, dp12, dp16, dp12)
            minHeight = dp48
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val inputMax = EditText(this).apply {
            setText(entry.dailyMax.toString())
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "Default 50, Charged 1000"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            background = ContextCompat.getDrawable(context, R.drawable.bg_persona_item)
            setPadding(dp16, dp12, dp16, dp12)
            minHeight = dp48
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        fun addLabel(text: String) {
            container.addView(TextView(this).apply {
                this.text = text
                setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                textSize = 11f
                letterSpacing = 0.1f
                setPadding(dp12, 0, 0, dp12 / 2)
            })
        }

        addLabel("ACCOUNT LABEL")
        container.addView(inputLabel)

        container.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp16) })

        addLabel("API KEY")
        container.addView(inputApiKey)

        container.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp16) })

        addLabel("DAILY USAGE COUNT")
        container.addView(inputCount)

        container.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp16) })

        addLabel("DAILY USAGE MAX")
        container.addView(inputMax)

        val scrollView = android.widget.ScrollView(this).apply {
            addView(container)
        }

        var balanceJob: Job? = null
        val balanceDebounce = Handler(Looper.getMainLooper())
        var balancePending: Runnable? = null
        var dialog: androidx.appcompat.app.AlertDialog? = null

        fun hideBalance() {
            balanceJob?.cancel()
            balancePending?.let { balanceDebounce.removeCallbacks(it) }
            balancePending = null
            tvBalance.visibility = View.GONE
        }

        fun fetchBalance() {
            tvBalance.visibility = View.VISIBLE
            val key = inputApiKey.text.toString().trim()
            if (key.isEmpty()) {
                tvBalance.text = "APIキーを入力してください"
                return
            }
            tvBalance.text = "残高確認中..."
            balanceJob?.cancel()
            balanceJob = coroutineScope.launch {
                val info = withContext(Dispatchers.IO) { OpenRouterManager.fetchCreditInfo(key) }
                if (dialog?.isShowing != true) {
                    return@launch
                }
                tvBalance.text = if (info == null) {
                    "残高の確認に失敗しました"
                } else {
                    String.format(
                        "クレジット残高: $%.2f (購入 $%.2f / 使用 $%.2f)",
                        info.remaining, info.totalCredits, info.totalUsage
                    )
                }
            }
        }

        fun scheduleBalance() {
            if (!swCharged.isChecked) {
                return
            }
            balancePending?.let { balanceDebounce.removeCallbacks(it) }
            balancePending = Runnable { fetchBalance() }
                .also { balanceDebounce.postDelayed(it, 700L) }
        }

        dialog = MaterialAlertDialogBuilder(md3Context)
            .setTitle("ACCOUNT CONFIG")
            .setView(scrollView)
            .setPositiveButton("SAVE") { _, _ ->
                val newKey = inputApiKey.text.toString().trim().ifEmpty { entry.key }
                val newLabel = inputLabel.text.toString().trim().ifEmpty { entry.label }
                val newCharged = swCharged.isChecked
                val newMax = inputMax.text.toString().trim().toIntOrNull()?.coerceAtLeast(1)
                    ?: if (newCharged) OpenRouterManager.CHARGED_DAILY_MAX else OpenRouterManager.DEFAULT_DAILY_MAX

                val list = OpenRouterManager.getApiKeys(this).toMutableList()
                list[position] = OpenRouterManager.ApiKeyEntry(newKey, newLabel, newCharged, newMax)
                OpenRouterManager.saveApiKeys(this, list)

                val newCountStr = inputCount.text.toString().trim()
                val newCount = newCountStr.toIntOrNull()?.coerceIn(0, newMax) ?: currentCount
                OpenRouterManager.setUsageCount(this, newKey, newCount)

                hideBalance()
                onComplete()
                updateCounter()
                Toast.makeText(this, "情報を同期したわよ！☆", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("CANCEL", null)
            .create()

        swCharged.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                inputMax.setText(OpenRouterManager.CHARGED_DAILY_MAX.toString())
                fetchBalance()
            } else {
                inputMax.setText(OpenRouterManager.DEFAULT_DAILY_MAX.toString())
                hideBalance()
            }
        }

        inputApiKey.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                scheduleBalance()
            }
        })

        dialog.show()
        if (entry.charged) fetchBalance()
    }

    private fun showApiKeyInputDialog(provider: String) {
        if (provider == "OPENROUTER") {
            showOpenRouterKeyManagerDialog()
            return
        }
        val input = EditText(this).apply {
            hint = "xai-..."
            setTextColor(Color.WHITE)
        }
        val keyName = "xai_api_key"
        
        MaterialAlertDialogBuilder(md3Context)
            .setTitle("${provider} API Key")
            .setMessage("APIキーを入力してください。")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
                val key = input.text.toString().trim()
                if (key.isNotEmpty()) {
                    getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(keyName, key).apply()
                    Toast.makeText(this, "APIキーを保存しました。再度リクエストを試行してください。", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun getUserPersonaPrompt() = UserPersonaManager.activePersona?.let { 
        "\nユーザー設定（『${it.name}』モード）:\n${it.mergedPrompt}\n" 
    } ?: ""

    private fun getActiveImageTagsPrompt(): String {
        val entry = currentImageEntry ?: return ""
        val tags = entry.tags
        
        val builder = StringBuilder()
        
        val cleanDesc = TavernCardParser.cleanDescriptionText(entry.description)
        if (cleanDesc.isNotBlank()) {
            builder.append("\n【現在の画像の個別詳細設定】:\n$cleanDesc\n")
        }

        if (tags.isNotEmpty()) {
            val effectiveTags = TagManager.getEffectiveTags(tags)
            builder.append("\n【現在の画像属性（タグ）】:\n")
            effectiveTags.forEach { builder.append("- $it: ${activePromptFor(it)}\n") }
        }
        
        return builder.toString()
    }

    private fun showAllPromptsDialog() {
        val snapshot = buildInstructionSnapshot()
        val categories = ChatInstructionPolicy.categories(snapshot)
        val expanded = mutableSetOf<ChatInstructionPolicy.Kind>()
        val (_, view) = Md3PopupDialog.inflate(this, R.layout.dialog_chat_instructions)
        view.findViewById<TextView>(R.id.tv_instruction_title).text = ChatInstructionCopy.TITLE
        val countView = view.findViewById<TextView>(R.id.tv_instruction_count)
        countView.text = ChatInstructionPolicy.countLine(categories)
        val rv = view.findViewById<RecyclerView>(R.id.rv_instruction_sections)
        rv.layoutManager = LinearLayoutManager(view.context)
        val dialog = Md3PopupDialog.show(this, view)
        lateinit var adapter: ChatInstructionAdapter
        fun paint() {
            val latest = ChatInstructionPolicy.categories(buildInstructionSnapshot())
            countView.text = ChatInstructionPolicy.countLine(latest)
            adapter.submit(ChatInstructionPolicy.visibleRows(latest, expanded))
        }
        adapter = ChatInstructionAdapter(
            onCategory = { category ->
                val next = if (category.kind in expanded) {
                    emptySet()
                } else {
                    setOf(category.kind)
                }
                expanded.clear()
                expanded.addAll(next)
                paint()
            },
            onLeaf = { leaf -> showInstructionDetail(leaf) { paint() } }
        )
        rv.adapter = adapter
        paint()
        view.findViewById<View>(R.id.btn_instruction_close).setOnClickListener { dialog.dismiss() }
    }

    private fun buildInstructionSnapshot(): ChatInstructionPolicy.Snapshot {
        UserPersonaManager.loadPersonas(this)
        MemoryManager.loadMemories(this)
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val persona = UserPersonaManager.activePersona
        val entry = currentImageEntry
        val tags = if (entry == null) {
            emptyList()
        } else {
            TagManager.getEffectiveTags(entry.tags).map { tag -> tag to activePromptFor(tag) }
        }
        val personaItems = persona?.items
            ?.filter { it.isEnabled && it.content.isNotBlank() }
            ?.map {
                ChatInstructionPolicy.PersonaLine(
                    it.id,
                    it.content,
                    PersonaCategories.nameOf(PersonaPool.byId(it.id)?.categoryId.orEmpty())
                )
            }
            .orEmpty()
            .ifEmpty {
                listOfNotNull(
                    persona?.mergedPrompt
                        ?.takeIf { it.isNotBlank() }
                        ?.let { ChatInstructionPolicy.PersonaLine(persona.id, it) }
                )
            }
        return ChatInstructionPolicy.Snapshot(
            roleText = ChatInstructionPolicy.roleText(prefs.getString(ChatInstructionPolicy.ROLE_KEY, null)),
            personaName = persona?.name,
            personaItems = personaItems,
            imageDescription = entry?.let { TavernCardParser.cleanDescriptionText(it.description) },
            tags = tags,
            memories = MemoryManager.memories.toList(),
            suggestEnabled = prefs.getBoolean("chat_suggest_reply", true),
            suggestBody = ChatInstructionPolicy.suggestText(prefs.getString(ChatInstructionPolicy.SUGGEST_KEY, null)),
            suggestExtra = prefs.getString("chat_suggest_custom_instructions", "") ?: ""
        )
    }

    private fun showInstructionDetail(leaf: ChatInstructionPolicy.Leaf, onSaved: () -> Unit) {
        val (_, view) = Md3PopupDialog.inflate(this, R.layout.dialog_chat_instruction_detail)
        view.findViewById<TextView>(R.id.tv_instruction_detail_title).text = leaf.title
        view.findViewById<TextView>(R.id.tv_instruction_detail_sub).text = leaf.subtitle
        val editor = view.findViewById<EditText>(R.id.et_instruction_detail_body)
        editor.setText(if (leaf.empty) "" else leaf.body)
        editor.setSelection(editor.text?.length ?: 0)
        val dialog = Md3PopupDialog.show(this, view)
        view.findViewById<View>(R.id.btn_instruction_detail_back).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.btn_instruction_detail_save).setOnClickListener {
            if (saveInstructionLeaf(leaf.target, editor.text?.toString().orEmpty())) {
                Toast.makeText(this, ChatInstructionCopy.SAVED, Toast.LENGTH_SHORT).show()
                onSaved()
                dialog.dismiss()
            } else {
                Toast.makeText(this, "保存できなかった。", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveInstructionLeaf(target: ChatInstructionPolicy.Target, raw: String): Boolean {
        val body = raw.trim()
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        return when (target.kind) {
            ChatInstructionPolicy.Kind.ROLE -> {
                prefs.edit().putString(ChatInstructionPolicy.ROLE_KEY, body).apply()
                true
            }
            ChatInstructionPolicy.Kind.USER -> saveUserInstruction(target.key, body)
            ChatInstructionPolicy.Kind.IMAGE -> saveImageInstruction(body)
            ChatInstructionPolicy.Kind.TAG -> {
                if (target.key.isBlank()) return false
                // いま発動中の性格（バリエーション）の文章だけを書き換える
                TagManager.setTagPromptVariant(this, target.key, activeVariantNameFor(target.key), body)
                true
            }
            ChatInstructionPolicy.Kind.MEMORY -> {
                MemoryManager.loadMemories(this)
                val index = target.key.toIntOrNull() ?: return false
                if (index in MemoryManager.memories.indices) {
                    if (body.isEmpty()) MemoryManager.removeMemory(this, index)
                    else MemoryManager.editMemory(this, index, body)
                } else if (body.isNotEmpty()) {
                    MemoryManager.addMemory(this, body)
                }
                true
            }
            ChatInstructionPolicy.Kind.SUGGEST -> {
                prefs.edit().putString(ChatInstructionPolicy.SUGGEST_KEY, body).apply()
                true
            }
            ChatInstructionPolicy.Kind.SUGGEST_EXTRA -> {
                ChatSuggestProfileStore.updateActiveInstructions(this, body)
                true
            }
        }
    }

    /**
     * 指示書ブラウザからの保存。文そのものは全ペルソナ共通なので、ここでの編集も共有される。
     * 空欄にしたときは「消す」のではなく、このペルソナでだけ消す（=off）。
     */
    private fun saveUserInstruction(key: String, body: String): Boolean {
        UserPersonaManager.loadPersonas(this)
        val persona = UserPersonaManager.activePersona
        val line = PersonaPool.byId(key)
        if (persona == null) {
            if (body.isEmpty()) {
                return false
            }
            UserPersonaManager.addPersona(this, "メイン", "", listOf(PersonaItem(content = body)))
            return true
        }
        when {
            body.isEmpty() && line != null ->
                UserPersonaManager.setInstructionEnabled(this, persona.id, line.id, on = false)
            body.isEmpty() -> return false
            line == null -> PersonaPool.add(this, body)
            else -> PersonaPool.update(this, line.id, body)
        }
        UserPersonaManager.syncWithRegistry(this)
        return true
    }

    private fun saveImageInstruction(body: String): Boolean {
        val entry = currentImageEntry ?: return false
        val live = DataManager.findImageByUri(entry.uri.toString()) ?: entry
        val meta = TavernCardParser.getTavernMeta(live.description)
        live.description = when {
            body.isEmpty() && meta != null -> "\n\n<TavernMeta>\n$meta\n</TavernMeta>"
            body.isEmpty() -> null
            meta != null -> "$body\n\n<TavernMeta>\n$meta\n</TavernMeta>"
            else -> body
        }
        currentImageEntry = live
        persistImageBinding(live, saveLibrary = true)
        return true
    }

    private fun showChatSettingsDialog() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val currentEngine = prefs.getString("chat_llm_engine", "CLOUD") ?: "CLOUD"
        val isTemporary = ChatSessionManager.getSessionName(this, currentChatId ?: "")?.startsWith("⏳ ") ?: true
        val sessionName = ChatSessionManager.getSessionName(this, currentChatId ?: "")?.replace("⏳ ", "") ?: "新規チャット"

        val dialog = MaterialAlertDialogBuilder(md3Context).create()
        
        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 64, 64, 64)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1C1B1F"))
                setStroke(3, android.graphics.Color.parseColor("#49454F")) 
                cornerRadius = 48f
            }

            addView(TextView(this@ChatOverlayActivity).apply {
                text = "CHAT SETTINGS"
                setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
                textSize = 14f; letterSpacing = 0.2f; setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 0, 0, 8)
            })
            
            addView(TextView(this@ChatOverlayActivity).apply {
                text = if (isTemporary) "STATUS: TEMPORARY (UNSAVED)" else "STATUS: LINKED SESSION"
                setTextColor(if (isTemporary) android.graphics.Color.parseColor("#FFCC00") else android.graphics.Color.parseColor("#D0BCFF"))
                textSize = 10f; setPadding(0, 0, 0, 32)
            })

            addView(TextView(this@ChatOverlayActivity).apply {
                text = "SESSION NAME"
                setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                textSize = 10f; setPadding(0, 0, 0, 8)
            })
            val etName = EditText(this@ChatOverlayActivity).apply {
                setText(sessionName)
                setTextColor(android.graphics.Color.WHITE)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(android.graphics.Color.parseColor("#2B2930"))
                    cornerRadius = 12f
                }
                setPadding(24, 16, 24, 16)
                textSize = 14f
            }
            addView(etName)

            val btnContainer = LinearLayout(this@ChatOverlayActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 32, 0, 32)
                
                val btnSave = createStyledButton(if (isTemporary) "💾 名前を付けて保存" else "📝 名前を更新") {
                    val newName = etName.text.toString().trim()
                    if (newName.isNotEmpty()) {
                        currentChatId?.let { id ->
                            ChatSessionManager.renameSession(this@ChatOverlayActivity, id, newName)
                            Toast.makeText(this@ChatOverlayActivity, "保存しました。", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                        }
                    }
                }
                addView(btnSave)

                addView(android.widget.Space(this@ChatOverlayActivity).apply { layoutParams = LinearLayout.LayoutParams(1, 16) })
                val btnApplySet = createStyledButton("🔗 今のセット全体に結びつける", "#D0BCFF") {
                    currentChatId?.let { id ->
                        linkSessionToSet(id)
                        dialog.dismiss()
                    }
                }
                addView(btnApplySet)

                addView(android.widget.Space(this@ChatOverlayActivity).apply { layoutParams = LinearLayout.LayoutParams(1, 16) })
                val btnDiscard = createStyledButton("🗑️ この会話を破棄する", "#F2B8B5") {
                    handleResetChat()
                    dialog.dismiss()
                }
                addView(btnDiscard)
            }
            addView(btnContainer)

            addView(View(this@ChatOverlayActivity).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2).apply { setMargins(0, 0, 0, 32) }
                setBackgroundColor(android.graphics.Color.parseColor("#2B2930"))
            })
            
            val engineBtn = createStyledButton("🧠 エンジン: ${if (currentEngine == "CLOUD") "クラウド" else "ローカル"}") {
                dialog.dismiss()
                showEngineSelectionDialog()
            }
            addView(engineBtn)

            val btnClose = TextView(this@ChatOverlayActivity).apply {
                text = "CLOSE"
                setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
                gravity = android.view.Gravity.CENTER; setPadding(0, 48, 0, 0)
                setTypeface(null, android.graphics.Typeface.BOLD)
                setOnClickListener { dialog.dismiss() }
            }
            addView(btnClose)
        }
        
        dialog.setView(dialogView)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9).toInt(),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun createStyledButton(txt: String, colorStr: String = "#FFFFFF", onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(32, 24, 32, 24)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#2B2930"))
                setStroke(2, android.graphics.Color.parseColor(colorStr))
                cornerRadius = 16f
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(TextView(this@ChatOverlayActivity).apply {
                text = txt
                setTextColor(android.graphics.Color.parseColor(colorStr))
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            setOnClickListener { onClick() }
        }
    }

    private fun createChatPopup(view: View): androidx.appcompat.app.AppCompatDialog {
        val dialog = androidx.appcompat.app.AppCompatDialog(view.context, R.style.ThemeOverlay_Kennys_Md3Popup)
        dialog.supportRequestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        // リストだけを伸縮させ、検索欄と操作ボタンを画面内に保つ。
        dialog.setContentView(
            view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        dialog.setOnShowListener {
            val metrics = resources.displayMetrics
            dialog.window?.setLayout(
                Md3PopupDialog.popupWidth(metrics.widthPixels),
                Md3PopupDialog.popupHeight(metrics.heightPixels)
            )
            dialog.window?.setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
        }
        return dialog
    }

    private fun showPersonaDialog() {
        UserPersonaManager.loadPersonas(this)
        val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_user_persona)
        val rvPersonas = dialogView.findViewById<RecyclerView>(R.id.rv_personas)
        val btnAdd = dialogView.findViewById<View>(R.id.btn_add_persona)
        val btnClear = dialogView.findViewById<View>(R.id.btn_clear_persona)
        
        val status = dialogView.findViewById<TextView>(R.id.tv_persona_status)
        val empty = dialogView.findViewById<View>(R.id.tv_personas_empty)
        val dialog = createChatPopup(dialogView)
        dialog.show()
        dialogView.findViewById<View>(R.id.btn_close_persona).setOnClickListener { dialog.dismiss() }
        rvPersonas.layoutManager = LinearLayoutManager(dialogView.context)

        fun refreshList() {
            val active = UserPersonaManager.activePersona
            status.text = active?.let { getString(R.string.persona_current, it.name) }
                ?: getString(R.string.persona_none)
            btnClear.isEnabled = active != null
            empty.visibility = if (UserPersonaManager.personas.isEmpty()) View.VISIBLE else View.GONE
            rvPersonas.adapter = UserPersonaAdapter(
                UserPersonaManager.personas.toList(),
                UserPersonaManager.activePersonaId,
                { persona ->
                    val previousPersonaId = UserPersonaManager.activePersonaId
                    UserPersonaManager.setActivePersona(this, persona.id)
                    ChatSuggestProfileStore.activateForPersonaChange(
                        this,
                        previousPersonaId,
                        UserPersonaManager.activePersonaId
                    )
                    refreshList()
                },
                { persona, anchor -> showPersonaOptionsDialog(persona, anchor) { refreshList() } }
            )
        }

        btnAdd.setOnClickListener {
            showEditPersonaDialog(null) { refreshList() }
        }

        btnClear.setOnClickListener {
            val previousPersonaId = UserPersonaManager.activePersonaId
            UserPersonaManager.setActivePersona(this, null)
            ChatSuggestProfileStore.activateForPersonaChange(
                this,
                previousPersonaId,
                UserPersonaManager.activePersonaId
            )
            refreshList()
        }

        refreshList()
    }

    private fun showEditActiveImageSetDialog() {
        val settingsPrefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val activeSetName = settingsPrefs.getString("active_album_name_chat", null)
            ?: settingsPrefs.getString("active_album_name", null)
            ?: return
        
        val intent = Intent(this, ImageTagEditorActivity::class.java).apply {
            putExtra("SET_NAME", activeSetName)
            putExtra("CREATE_NEW_SET", false)
        }
        startActivity(intent)
    }

    private fun currentChatSetName(): String? =
        DataManager.resolveActiveSetName(this, forChat = true)

    private fun updateChatActiveSetLabel() {
        val labelView = findViewById<TextView>(R.id.tv_chat_active_set) ?: return
        val activeSet = DataManager.resolveActiveSet(this, forChat = true)
        val text = ChatActiveSetPolicy.formatBottomSetLabel(
            sets = DataManager.imageSetList,
            allImages = DataManager.allImages,
            activeSet = activeSet,
            isChat = true,
            threeJsCount = ThreeJsWorkStore.workCount(this),
            musicCount = MusicLibraryStore.snapshot.value.tracks.size
        )
        if (text.isNullOrBlank()) {
            labelView.visibility = View.GONE
        } else {
            labelView.text = text
            labelView.visibility = View.VISIBLE
        }
    }

    private fun showChatSetImagePicker() {
        DataManager.loadData(this)
        val setName = currentChatSetName()
        val images = ChatSetImagePicker.imagesForActiveSet(
            DataManager.allImages,
            DataManager.imageSetList,
            setName
        )
        if (images.isEmpty()) {
            Toast.makeText(this, "今のセットに表示できる画像がない。", Toast.LENGTH_SHORT).show()
            return
        }

        val currentUri = currentImageEntry?.uri?.toString()
        val dialog = MaterialAlertDialogBuilder(md3Context).create()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 36)
            background = GradientDrawable().apply {
                setColor(android.graphics.Color.parseColor("#1C1B1F"))
                setStroke(3, Color.parseColor("#49454F"))
                cornerRadius = 40f
            }
        }
        root.addView(TextView(this).apply {
            text = "SET IMAGES"
            setTextColor(android.graphics.Color.parseColor("#D0BCFF"))
            textSize = 14f
            letterSpacing = 0.15f
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "${setName ?: ""}  ・  ${images.size}枚  ・  1列3枚"
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            textSize = 11f
            setPadding(0, 8, 0, 16)
        })

        val rv = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@ChatOverlayActivity, ChatSetImagePicker.GRID_COLUMNS)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.62).toInt()
            )
            adapter = ChatSetImageAdapter(images, currentUri) { index, entry ->
                switchToChatSetImage(index, entry)
                dialog.dismiss()
            }
            setHasFixedSize(true)
        }
        root.addView(rv)
        root.addView(TextView(this).apply {
            text = "閉じる"
            setTextColor(android.graphics.Color.parseColor("#CAC4D0"))
            gravity = android.view.Gravity.CENTER
            setPadding(0, 24, 0, 0)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { dialog.dismiss() }
        })

        dialog.setView(root)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.94).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        val currentIndex = ChatSetImagePicker.indexOfUri(images, currentUri)
        if (currentIndex >= 0) {
            rv.post { rv.scrollToPosition(currentIndex) }
        }
    }

    private fun switchToChatSetImage(index: Int, entry: ImageEntry) {
        val setName = currentChatSetName() ?: return
        if (!ChatSetImagePicker.canSelect(
                ChatSetImagePicker.imagesForActiveSet(
                    DataManager.allImages,
                    DataManager.imageSetList,
                    setName
                ).size,
                index
            )
        ) return

        persistCurrentChatLink()
        currentChatId?.let { ChatSessionManager.saveSessionData(this, it, chatTree) }

        getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putInt("last_index_for_album_$setName", index)
            .putInt("active_image_index", index)
            .apply()

        if (intent.hasExtra("IMAGE_URI")) {
            intent.putExtra("IMAGE_URI", entry.uri.toString())
            setIntent(intent)
        }

        val broadcast = Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED")
        broadcast.setPackage(packageName)
        sendBroadcast(broadcast)
    }

    private fun showPersonaOptionsDialog(persona: UserPersona, anchor: View, onUpdate: () -> Unit) {
        val popup = PopupMenu(anchor.context, anchor)
        popup.menu.add("名前と設定を編集")
        popup.menu.add("このペルソナを複製")
        popup.menu.add("このペルソナを削除")
        
        popup.setOnMenuItemClickListener { item ->
            when (item.title) {
                "名前と設定を編集" -> showEditPersonaDialog(persona, onUpdate)
                "このペルソナを複製" -> {
                    val newName = "${persona.name} (コピー)"
                    // 行のidは共通の一覧を指しているので、複製でもそのまま引き継ぐ
                    val newItems = persona.items.map { it.copy() }
                    UserPersonaManager.addPersona(this, newName, persona.description, newItems)
                    onUpdate()
                }
                "このペルソナを削除" -> {
                    MaterialAlertDialogBuilder(md3Context)
                        .setTitle("削除の確認")
                        .setMessage("『${persona.name}』を削除しますか？")
                        .setPositiveButton("削除") { _, _ ->
                            val previousPersonaId = UserPersonaManager.activePersonaId
                            UserPersonaManager.removePersona(this, persona.id)
                            ChatSuggestProfileStore.activateForPersonaChange(
                                this,
                                previousPersonaId,
                                UserPersonaManager.activePersonaId
                            )
                            onUpdate()
                        }
                        .setNegativeButton("キャンセル", null)
                        .show()
                }
                else -> {}
            }
            true
        }
        popup.show()
    }

    /** 共通の行を1本文だけ直す。ここでの編集は、その文を使っている全ペルソナへ返る。 */
    private fun showDetailEditDialog(
        line: PersonaPoolEntry,
        onSave: (String) -> Unit,
        onDelete: () -> Unit
    ) {
        val (_, detailView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_instruction)
        val etDetail = detailView.findViewById<EditText>(R.id.et_instruction_detail)
        val btnCancel = detailView.findViewById<View>(R.id.btn_cancel_instruction)
        val btnSave = detailView.findViewById<View>(R.id.btn_save_instruction)
        val btnDelete = detailView.findViewById<View>(R.id.btn_delete_instruction)

        detailView.findViewById<TextView>(R.id.tv_dialog_title).setText(R.string.persona_pool_entry_edit)
        detailView.findViewById<TextView>(R.id.tv_detail_hint).setText(R.string.persona_pool_entry_hint)
        etDetail.setText(line.body)

        val detailDialog = createChatPopup(detailView)

        btnCancel.setOnClickListener {
            detailDialog.dismiss()
        }

        btnSave.setOnClickListener {
            val content = etDetail.text.toString()
            onSave(content)
            detailDialog.dismiss()
        }

        btnDelete.setOnClickListener {
            MaterialAlertDialogBuilder(md3Context)
                .setTitle("共通指示書を削除")
                .setMessage("この指示書を共有一覧と、すべてのペルソナから削除します。よろしいですか？")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("削除") { _, _ ->
                    onDelete()
                    detailDialog.dismiss()
                }
                .show()
        }

        detailDialog.show()
    }

    /**
     * ペルソナの編集。指示書は全ペルソナで同じ一覧を枠ごとに並べたもので、
     * ここで変えた文・枠・並びはそのまま他のペルソナに返る。
     * このペルソナ固有なのは、各行を点けるか消すかだけ。
     */
    private fun showEditPersonaDialog(persona: UserPersona?, onUpdate: () -> Unit) {
        val (_, dialogView) = Md3PopupDialog.inflate(this, R.layout.dialog_edit_persona)
        val etName = dialogView.findViewById<EditText>(R.id.et_persona_name)
        val nameInput = dialogView.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.til_persona_name)
        etName.doAfterTextChanged { nameInput.error = null }

        dialogView.findViewById<TextView>(R.id.tv_edit_persona_title)
            .setText(if (persona == null) R.string.persona_new else R.string.persona_edit)
        etName.setText(persona?.name ?: "")

        val list = dialogView.findViewById<RecyclerView>(R.id.rv_instructions)
        list.layoutManager = LinearLayoutManager(dialogView.context)
        // on/off だけがこのペルソナの情報。保存するまで他のペルソナには触らない
        val off = persona?.items
            ?.filterNot { it.isEnabled }
            ?.mapTo(mutableSetOf()) { it.id }
            ?: mutableSetOf()

        lateinit var adapter: PersonaInstructionsAdapter
        val sync = {
            UserPersonaManager.syncWithRegistry(this)
            adapter.paint()
        }

        var touchHelper: ItemTouchHelper? = null
        adapter = PersonaInstructionsAdapter(
            lines = { PersonaPool.all().map { entry -> PersonaGroupPolicy.Line(entry, entry.id !in off) } },
            categories = { PersonaCategories.all() },
            onStartDrag = { viewHolder -> touchHelper?.startDrag(viewHolder) },
            onToggle = { entry, on ->
                if (on) {
                    off.remove(entry.id)
                } else {
                    off.add(entry.id)
                }
                adapter.paint()
            },
            onEdit = { line ->
                showDetailEditDialog(
                    line = line,
                    onSave = { body ->
                        if (!PersonaPool.update(this, line.id, body)) {
                            toastPersonaDuplicate()
                        }
                        sync()
                    },
                    onDelete = {
                        UserPersonaManager.removeSharedInstruction(this, line.id)
                        off.remove(line.id)
                        sync()
                    }
                )
            },
            onAddTo = { group -> addSharedLine(group, sync) },
            onArrange = { order ->
                PersonaPool.arrange(this, order)
                sync()
            }
        )
        list.adapter = adapter
        adapter.paint()
        touchHelper = ItemTouchHelper(PersonaTouchHelperCallback(adapter)).apply {
            attachToRecyclerView(list)
        }

        dialogView.findViewById<View>(R.id.btn_persona_categories).setOnClickListener {
            PersonaCategoryDialog.show(this) {
                // 枠の並びが結合順なので、一覧側の並びもそれに合わせて揃える
                PersonaPool.applyCategoryOrder(this, PersonaCategories.all())
                sync()
            }
        }
        dialogView.findViewById<View>(R.id.btn_persona_pool).setOnClickListener {
            PersonaPoolDialog.show(this, sync)
        }

        val dialog = createChatPopup(dialogView)
        dialogView.findViewById<View>(R.id.btn_cancel_persona).setOnClickListener { dialog.dismiss() }
        dialogView.findViewById<View>(R.id.btn_save_persona).setOnClickListener {
            commitPersona(persona, etName.text.toString(), nameInput, off, onUpdate, dialog)
        }
        dialog.show()
    }

    /** 枠の ＋ から、全ペルソナ共通の行を1本作る。同じ文が既にあってもそのままその行を使う。 */
    private fun addSharedLine(group: PersonaGroupPolicy.Group, onDone: () -> Unit) {
        PersonaTextInputDialog.show(
            this,
            getString(R.string.persona_line_new_title, group.name),
            getString(R.string.persona_line_new_hint),
            "",
            PersonaTextInputDialog.Mode.BODY
        ) { body ->
            val added = PersonaPool.add(this, body, group.id)
            if (added == null) {
                // 同じ文が既にあれば、その行をこの枠へ移す（一覧は全ペルソナ共通）
                PersonaPool.arrange(this, sharedOrder(group, body))
                Toast.makeText(this, R.string.persona_line_reused, Toast.LENGTH_SHORT).show()
            }
            onDone()
        }
    }

    /** 同じ文の行を、指定の枠の先頭へ移した一覧。 */
    private fun sharedOrder(group: PersonaGroupPolicy.Group, body: String): List<Pair<String, String>> {
        val hit = PersonaPool.all().firstOrNull { it.body.trim() == body.trim() } ?: return emptyList()
        return listOf(hit.id to group.id) + PersonaPool.all()
            .filter { it.id != hit.id }
            .map { it.id to it.categoryId }
    }

    private fun toastPersonaDuplicate() {
        Toast.makeText(this, R.string.persona_duplicate, Toast.LENGTH_SHORT).show()
    }

    /** 名前と on/off だけをこのペルソナに保存する。文と枠は共通の一覧が持ち続ける。 */
    private fun commitPersona(
        persona: UserPersona?,
        rawName: String,
        nameInput: com.google.android.material.textfield.TextInputLayout,
        off: Set<String>,
        onUpdate: () -> Unit,
        dialog: androidx.appcompat.app.AppCompatDialog
    ) {
        val name = rawName.trim()
        if (name.isEmpty()) {
            nameInput.error = getString(R.string.persona_name_required)
            return
        }
        val items = PersonaPool.all().map { entry ->
            PersonaItem(id = entry.id, content = entry.body, isEnabled = entry.id !in off)
        }
        if (persona == null) {
            UserPersonaManager.addPersona(this, name, "", items)
        } else {
            UserPersonaManager.editPersona(this, persona.id, name, persona.description, items)
        }
        onUpdate()
        dialog.dismiss()
    }


    // -------------------------------------------------------------------------
    // リアルタイムクラウド同期・更新ボタン・別端末ライブ受信
    // -------------------------------------------------------------------------

    private fun setupCloudRefreshButton(btnClose: ImageButton) {
        val root = findViewById<ConstraintLayout>(R.id.root_layout) ?: return
        val refreshBtn = ImageButton(this).apply {
            id = View.generateViewId()
            setBackgroundResource(R.drawable.circle_bg_dark)
            setImageResource(R.drawable.ic_md3_refresh)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#E6E1E5"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "クラウド同期・更新"
            setOnClickListener {
                triggerCloudSync(force = true, showFeedback = true)
            }
        }
        val sizePx = 48.dp()
        val lp = ConstraintLayout.LayoutParams(sizePx, sizePx).apply {
            startToEnd = btnClose.id
            topToTop = btnClose.id
            bottomToBottom = btnClose.id
            marginStart = 8.dp()
        }
        root.addView(refreshBtn, lp)
        btnCloudRefresh = refreshBtn
    }

    private fun setCloudRefreshSpinning(spinning: Boolean) {
        val btn = btnCloudRefresh ?: return
        if (spinning) {
            if (cloudRefreshAnim?.isRunning != true) {
                cloudRefreshAnim = ObjectAnimator.ofFloat(btn, View.ROTATION, 0f, 360f).apply {
                    duration = 850L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = android.view.animation.LinearInterpolator()
                    start()
                }
            }
            btn.alpha = 0.85f
        } else {
            cloudRefreshAnim?.cancel()
            cloudRefreshAnim = null
            btn.rotation = 0f
            btn.alpha = 1.0f
        }
    }

    private fun triggerCloudSync(force: Boolean, showFeedback: Boolean) {
        if (cloudSyncInFlight) return
        // この端末自身がAI生成中の場合はセッション上書きを避ける
        if (ChatGenerationManager.isGenerating) {
            if (showFeedback) {
                Toast.makeText(this, "この端末で生成中のため完了後に同期されます", Toast.LENGTH_SHORT).show()
            }
            return
        }
        cloudSyncInFlight = true
        if (showFeedback) {
            setCloudRefreshSpinning(true)
        }

        coroutineScope.launch {
            val result = try {
                ChatRealtimeCloudSync.syncNow(this@ChatOverlayActivity, force = force)
            } finally {
                cloudSyncInFlight = false
                setCloudRefreshSpinning(false)
            }

            if (isFinishing || isDestroyed) return@launch
            if (result.skippedByCooldown) return@launch

            if (result.errorMessage != null) {
                if (showFeedback) {
                    Toast.makeText(this@ChatOverlayActivity, "同期失敗: ${result.errorMessage}", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            if (result.anyUpdated) {
                applyCloudSyncUpdatesToUi(result)
            }

            // 別端末が同じイラスト/セッションで生成中ならライブ受信モードへ自動接続
            val live = result.liveStream
            val currentUriStr = currentImageEntry?.uri?.toString()
            val matchedLive = ChatRealtimeCloudSync.matchesLiveStreamTarget(
                context = this@ChatOverlayActivity,
                state = live,
                currentSessionId = currentChatId,
                currentImageUri = currentUriStr
            )
            if (matchedLive && live != null) {
                startLiveWatch(live)
                if (showFeedback) {
                    Toast.makeText(this@ChatOverlayActivity, "別端末の生成をライブ受信中...", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }

            if (showFeedback) {
                val msg = if (result.anyUpdated) {
                    val parts = mutableListOf<String>()
                    if (result.sessionsUpdated) parts.add("会話")
                    if (result.configUpdated) parts.add("指示書/設定")
                    if (result.tagsUpdated) parts.add("タグ")
                    "最新に更新しました（${parts.joinToString("・")}）"
                } else {
                    "すでに最新です"
                }
                Toast.makeText(this@ChatOverlayActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applyCloudSyncUpdatesToUi(result: ChatRealtimeCloudSync.SyncPullResult) {
        if (result.sessionsUpdated) {
            // 画像紐付けが別端末で新規作成されていた場合にも対応する
            val entry = currentImageEntry
            if (entry != null) {
                val remoteLinked = ChatSessionManager.getLinkedChatId(this, entry.uri.toString())
                if (!remoteLinked.isNullOrBlank() && remoteLinked != currentChatId) {
                    entry.linkedChatId = remoteLinked
                    currentChatId = remoteLinked
                }
            }
            val chatId = currentChatId
            if (!chatId.isNullOrBlank() && !ChatGenerationManager.isGenerating) {
                chatTree = ChatSessionManager.loadSessionData(this, chatId)
                buildDisplayList(preserveViewport = true)
            }
        }
        if (result.configUpdated) {
            UserPersonaManager.loadPersonas(this)
            if (::adapter.isInitialized) {
                adapter.notifyDataSetChanged()
            }
        }
        if (result.tagsUpdated) {
            TagManager.loadTags(this, forceReload = true)
            updateIntegrityWarnings()
        }
    }

    private fun startLiveWatch(initialState: ChatRealtimeCloudSync.LiveStreamState) {
        if (ChatGenerationManager.isGenerating || !replyChatResumed) return
        if (liveWatchJob?.isActive == true && liveWatchNodeId == initialState.nodeId) {
            applyLiveStreamSnapshot(initialState)
            return
        }
        stopLiveWatch()

        // 別端末で同じイラストに対して別セッションIDが生成中だった場合はそのセッションへ切り替える
        if (initialState.sessionId.isNotBlank() && initialState.sessionId != currentChatId) {
            currentChatId = initialState.sessionId
            chatTree = ChatSessionManager.loadSessionData(this, initialState.sessionId)
            buildDisplayList()
        }

        liveWatchSessionId = initialState.sessionId
        liveWatchNodeId = initialState.nodeId
        liveTargetText = ""
        liveDisplayedLen = 0
        applyLiveStreamSnapshot(initialState)
        setCloudRefreshSpinning(true)

        liveWatchJob = coroutineScope.launch {
            try {
                while (isActive && replyChatResumed && !ChatGenerationManager.isGenerating) {
                    delay(ChatRealtimeCloudSync.LIVE_WATCH_POLL_MS)
                    if (!replyChatResumed || isFinishing || isDestroyed) break
                    val state = ChatRealtimeCloudSync.fetchLiveStreamState(this@ChatOverlayActivity) ?: break
                    if (state.nodeId != liveWatchNodeId && state.sessionId != liveWatchSessionId) break

                    applyLiveStreamSnapshot(state)

                    if (state.status == "done" || state.status == "error" || !state.isFresh()) {
                        // 最終本文を即時反映し、完了済みセッションJSON（サジェスト含む）を1回Pullして確定
                        val node = liveWatchNodeId?.let { chatTree.nodes[it] }
                        if (node != null && state.text.isNotEmpty()) {
                            node.text = state.text
                            liveDisplayedLen = state.text.length
                            if (state.reasoningText.isNotBlank()) {
                                node.reasoningText = state.reasoningText
                                node.reasoningPhase = ChatReasoningPolicy.Phase.FINISHED
                            }
                            val idx = displayMessages.indexOfLast { it.node.id == node.id }
                            if (idx >= 0 && ::adapter.isInitialized) {
                                adapter.notifyItemChanged(idx)
                            }
                        }
                        stopLiveWatch()
                        delay(600L)
                        if (replyChatResumed && !isFinishing && !isDestroyed) {
                            triggerCloudSync(force = true, showFeedback = false)
                        }
                        break
                    }
                }
            } finally {
                setCloudRefreshSpinning(false)
            }
        }
    }

    private fun stopLiveWatch() {
        liveWatchJob?.cancel()
        liveWatchJob = null
        liveTypewriterHandler.removeCallbacks(liveTypewriterRunnable)
        liveWatchSessionId = null
        liveWatchNodeId = null
        liveTargetText = ""
        liveDisplayedLen = 0
        setCloudRefreshSpinning(false)
    }

    private fun applyLiveStreamSnapshot(state: ChatRealtimeCloudSync.LiveStreamState) {
        if (state.nodeId.isBlank()) return
        var node = chatTree.nodes[state.nodeId]
        var inserted = false
        if (node == null) {
            val parentId = state.parentId.takeIf { it.isNotBlank() && chatTree.nodes.containsKey(it) }
                ?: chatTree.currentNodeId
            node = ChatNode(
                id = state.nodeId,
                text = "",
                isUser = false,
                parentId = parentId,
                modelName = state.modelName.takeIf { it.isNotBlank() }
            )
            chatTree.nodes[node.id] = node
            if (parentId != null) {
                val parent = chatTree.nodes[parentId]
                if (parent != null) {
                    if (!parent.childrenIds.contains(node.id)) {
                        parent.childrenIds.add(node.id)
                    }
                    parent.lastActiveChildId = node.id
                }
            }
            chatTree.currentNodeId = node.id
            inserted = true
        }

        if (state.modelName.isNotBlank()) {
            node.modelName = state.modelName
        }
        if (state.reasoningText.isNotBlank()) {
            node.reasoningText = state.reasoningText
            node.reasoningPhase = if (state.text.isBlank() && state.status == "streaming") {
                ChatReasoningPolicy.Phase.THINKING
            } else {
                ChatReasoningPolicy.Phase.FINISHED
            }
        }

        if (inserted) {
            buildDisplayList()
            scrollChatToBottom(force = true)
        }

        val incomingText = state.text
        if (incomingText.isNotEmpty()) {
            if (incomingText.length < liveDisplayedLen || !incomingText.startsWith(liveTargetText.take(liveDisplayedLen.coerceAtMost(liveTargetText.length)))) {
                // プレースホルダー（思考中ドット等）から本本文へ切り替わった場合は先頭からスムーズに表示
                liveDisplayedLen = 0
                node.text = ""
            }
            liveTargetText = incomingText
            liveTypewriterHandler.removeCallbacks(liveTypewriterRunnable)
            liveTypewriterHandler.post(liveTypewriterRunnable)
        } else {
            val idx = displayMessages.indexOfLast { it.node.id == node.id }
            if (idx >= 0) {
                applyStreamingItemChange(idx)
            }
        }
    }

}
