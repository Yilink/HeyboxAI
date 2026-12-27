package io.github.yilink1.heyboxai.ui

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 聊天气泡与每次生成独立的流式气泡句柄（杜绝并发任务共享同一个 streamingTv 导致的错位覆盖）。
 */
internal class ChatMessageViews(
    private val ui: SheetUiKit,
    private val markdown: MarkdownRenderer
) {
    private val activity get() = ui.activity
    private val pal get() = ui.pal
    private var latestRegenerateBtn: View? = null

    private data class ReasoningSection(
        val box: LinearLayout,
        val titleTv: TextView,
        val contentTv: TextView,
        val setExpanded: (Boolean) -> Unit
    )

    fun hideLatestRegenerateButton() {
        latestRegenerateBtn?.visibility = View.GONE
        latestRegenerateBtn = null
    }

    fun buildUserBubble(text: String): View {
        val tv = TextView(activity).apply {
            this.text = text
            textSize = 14.5f
            setTextColor(pal.userBubbleText)
            setLineSpacing(ui.dp(3).toFloat(), 1.1f)
            setTextIsSelectable(true)
            background = ui.roundedCorners(pal.userBubbleBg, 16, 16, 4, 16)
            setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10))
            maxWidth = (activity.resources.displayMetrics.widthPixels * 0.75).toInt()
        }
        return FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ui.dp(16) }
            addView(
                tv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.END
                )
            )
        }
    }

    fun buildAssistantBubble(
        answerMarkdown: String,
        reasoning: String = "",
        showReasoning: Boolean = true,
        isWelcome: Boolean = false,
        onRegenerate: (() -> Unit)? = null
    ): View {
        val holder = newAssistantHolder()
        if (showReasoning && reasoning.isNotBlank()) {
            val section = createReasoningSection(
                initialTitle = "思考过程 (${reasoning.length} 字)",
                initialText = reasoning,
                initiallyExpanded = false,
                selectable = true
            )
            holder.addView(section.box)
        }
        val tv = newAssistantAnswerView()
        markdown.render(tv, answerMarkdown, selectable = true)
        holder.addView(tv, assistantBubbleLp())
        if (!isWelcome) {
            holder.addView(makeActionFooter(answerMarkdown, onRegenerate))
        }
        return holder
    }

    fun createStreamingHandle(container: LinearLayout): StreamingBubbleHandle {
        val holder = newAssistantHolder()
        val section = createReasoningSection(
            initialTitle = "正在思考",
            initialText = "",
            initiallyExpanded = true,
            selectable = false
        )
        section.box.visibility = View.GONE

        val answerTv = newAssistantAnswerView()
        holder.addView(section.box)
        holder.addView(answerTv, assistantBubbleLp())
        container.addView(holder)

        return StreamingBubbleHandle(
            holder = holder,
            reasoningBox = section.box,
            reasoningTitleTv = section.titleTv,
            reasoningContentTv = section.contentTv,
            answerTv = answerTv,
            toggleReasoningCollapsed = { collapse -> section.setExpanded(!collapse) }
        )
    }

    private fun createReasoningSection(
        initialTitle: String,
        initialText: String,
        initiallyExpanded: Boolean,
        selectable: Boolean
    ): ReasoningSection {
        var expanded = initiallyExpanded
        val upIcon = GlyphDrawable(GlyphDrawable.Kind.CHEVRON_UP, pal.text3)
        val downIcon = GlyphDrawable(GlyphDrawable.Kind.CHEVRON_DOWN, pal.text3)

        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = ui.dp(48)
                leftMargin = ui.dp(4)
                bottomMargin = ui.dp(6)
            }
        }
        box.addView(View(activity).apply {
            background = ui.rounded(pal.reasoningStroke, 2)
            layoutParams = LinearLayout.LayoutParams(ui.dp(2).coerceAtLeast(2), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                topMargin = ui.dp(2)
                bottomMargin = ui.dp(2)
                rightMargin = ui.dp(9)
            }
        })
        val inner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = ui.dp(22)
        }
        val titleTv = TextView(activity).apply {
            text = initialTitle
            textSize = 12f
            typeface = ui.tfMedium
            setTextColor(pal.text3)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val chevron = ImageView(activity).apply {
            setImageDrawable(if (expanded) upIcon else downIcon)
            layoutParams = LinearLayout.LayoutParams(ui.dp(12), ui.dp(12))
        }
        header.addView(titleTv)
        header.addView(chevron)

        val contentTv = TextView(activity).apply {
            text = initialText
            textSize = 12.5f
            setTextColor(pal.text3)
            setLineSpacing(ui.dp(2).toFloat(), 1.12f)
            if (selectable) setTextIsSelectable(true)
            setPadding(0, ui.dp(4), 0, ui.dp(2))
            visibility = if (expanded) View.VISIBLE else View.GONE
        }

        val setExpanded: (Boolean) -> Unit = { show ->
            expanded = show
            contentTv.visibility = if (expanded) View.VISIBLE else View.GONE
            chevron.setImageDrawable(if (expanded) upIcon else downIcon)
        }

        header.setOnClickListener { setExpanded(!expanded) }
        inner.addView(header)
        inner.addView(contentTv)
        box.addView(inner)
        return ReasoningSection(box, titleTv, contentTv, setExpanded)
    }

    private fun newAssistantHolder(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = ui.dp(8) }
    }

    private fun newAssistantAnswerView(): TextView = TextView(activity).apply {
        textSize = 14.5f
        setTextColor(pal.text)
        setLinkTextColor(pal.linkBlue)
        setLineSpacing(ui.dp(3).toFloat(), 1.1f)
        background = ui.roundedCorners(pal.aiCardBg, 16, 16, 16, 4, pal.aiCardStroke)
        setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
    }

    private fun assistantBubbleLp(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = ui.dp(48) }

    private fun makeActionFooter(answerMarkdown: String, onRegenerate: (() -> Unit)?): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = ui.dp(4) }
        }
        row.addView(TextView(activity).apply {
            text = "复制"
            textSize = 12f
            setTextColor(pal.text3)
            minWidth = ui.dp(40)
            minHeight = ui.dp(32)
            gravity = Gravity.CENTER
            setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4))
            ui.applyRipple(this, 8)
            setOnClickListener {
                if (ui.copyToClipboard("AI回复", answerMarkdown)) {
                    Toast.makeText(activity, "已复制", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(activity, "复制失败", Toast.LENGTH_SHORT).show()
                }
            }
        })
        if (onRegenerate != null) {
            hideLatestRegenerateButton()
            val regenBtn = TextView(activity).apply {
                text = "重新生成"
                textSize = 12f
                setTextColor(pal.text3)
                minWidth = ui.dp(56)
                minHeight = ui.dp(32)
                gravity = Gravity.CENTER
                setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4))
                ui.applyRipple(this, 8)
                setOnClickListener { onRegenerate() }
            }
            latestRegenerateBtn = regenBtn
            row.addView(regenBtn)
        }
        return row
    }

    inner class StreamingBubbleHandle(
        val holder: LinearLayout,
        private val reasoningBox: LinearLayout,
        private val reasoningTitleTv: TextView,
        private val reasoningContentTv: TextView,
        private val answerTv: TextView,
        private val toggleReasoningCollapsed: (Boolean) -> Unit
    ) {
        private var thinkingAnim: ObjectAnimator? = null
        private var finalized = false

        fun showThinking(label: String = "思考中") {
            answerTv.text = label
            answerTv.setTextColor(pal.text3)
            thinkingAnim?.cancel()
            thinkingAnim = ObjectAnimator.ofFloat(answerTv, View.ALPHA, 1f, 0.35f).apply {
                duration = 800
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        }

        fun clearThinkingIndicator() {
            thinkingAnim?.cancel()
            thinkingAnim = null
            answerTv.alpha = 1f
            answerTv.setTextColor(pal.text)
        }

        fun updateReasoning(reasoningText: String, showReasoning: Boolean) {
            if (!showReasoning || reasoningText.isBlank()) return
            if (reasoningBox.visibility != View.VISIBLE) {
                reasoningBox.visibility = View.VISIBLE
            }
            reasoningTitleTv.text = "正在思考 (${reasoningText.length} 字)"
            reasoningContentTv.text = reasoningText
        }

        fun updateAnswer(markdownText: String) {
            clearThinkingIndicator()
            markdown.render(answerTv, markdownText, selectable = false)
        }

        fun finalize(
            answerMarkdown: String,
            reasoningText: String,
            showReasoning: Boolean,
            onRegenerate: (() -> Unit)?
        ) {
            if (finalized) return
            finalized = true
            clearThinkingIndicator()
            if (showReasoning && reasoningText.isNotBlank()) {
                reasoningBox.visibility = View.VISIBLE
                reasoningTitleTv.text = "思考过程 (${reasoningText.length} 字)"
                reasoningContentTv.text = reasoningText
                reasoningContentTv.setTextIsSelectable(true)
                toggleReasoningCollapsed(true)
            } else {
                reasoningBox.visibility = View.GONE
            }
            markdown.render(answerTv, answerMarkdown, selectable = true)
            holder.addView(makeActionFooter(answerMarkdown, onRegenerate))
        }

        fun dispose() {
            thinkingAnim?.cancel()
            thinkingAnim = null
            answerTv.alpha = 1f
        }
    }
}
