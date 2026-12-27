package io.github.yilink1.heyboxai.ui

import android.content.Intent
import android.graphics.Canvas
import android.net.Uri
import android.text.Spanned
import android.text.style.ClickableSpan
import android.util.Log
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.TextView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tables.TableRowSpan
import io.noties.markwon.ext.tables.TableTheme
import kotlin.math.abs

/**
 * 封装 Markwon 渲染、安全外链跳转、表格首帧防闪烁预测量，以及「文字可选中 + 链接可点击」共存处理。
 */
internal class MarkdownRenderer(private val ui: SheetUiKit) {

    companion object {
        private const val TAG = "HeyboxAI_Markdown"
    }

    private val fallbackBubbleContentWidthPx: Int
        get() = (ui.activity.resources.displayMetrics.widthPixels - ui.dp(108)).coerceAtLeast(ui.dp(180))

    private val markwon: Markwon by lazy {
        Markwon.builder(ui.activity)
            .usePlugin(TablePlugin.create { builder: TableTheme.Builder ->
                builder.tableBorderColor(ui.pal.stroke)
                    .tableBorderWidth(ui.dp(1).coerceAtLeast(1))
                    .tableCellPadding(ui.dp(6))
                    .tableHeaderRowBackgroundColor(ui.pal.codeBg)
                    .tableOddRowBackgroundColor(ui.pal.aiCardBg)
                    .tableEvenRowBackgroundColor(ui.pal.surface)
            })
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun configureTheme(builder: MarkwonTheme.Builder) {
                    builder.linkColor(ui.pal.linkBlue)
                        .blockQuoteColor(ui.pal.quoteBar)
                        .codeBackgroundColor(ui.pal.codeBg)
                        .codeBlockBackgroundColor(ui.pal.codeBg)
                        .codeTextColor(ui.pal.text)
                        .codeBlockTextColor(ui.pal.text)
                        .headingBreakHeight(0)
                        .headingTextSizeMultipliers(floatArrayOf(1.28f, 1.18f, 1.10f, 1.04f, 1f, 1f))
                        .thematicBreakColor(ui.pal.stroke)
                }

                override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                    // 安全外链校验：只允许 http/https，并捕获宿主无可用浏览器异常
                    builder.linkResolver { view, link ->
                        val trimmed = link.trim()
                        val validScheme = trimmed.startsWith("http://", ignoreCase = true) ||
                            trimmed.startsWith("https://", ignoreCase = true)
                        if (!validScheme) return@linkResolver
                        try {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(trimmed)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            view.context.startActivity(intent)
                        } catch (e: Throwable) {
                            Log.w(TAG, "打开外链失败: ${e.message}")
                        }
                    }
                }

                override fun beforeSetText(textView: TextView, markdown: Spanned) {
                    // Markwon TableRowSpan 首次排版前预测量列宽，规避流式输出与初帧加载时的压扁抽搐
                    val measured = (textView.width - textView.paddingLeft - textView.paddingRight)
                        .takeIf { it > 0 }
                        ?: textView.layout?.width
                        ?: fallbackBubbleContentWidthPx
                    if (measured <= 0) return

                    val rows = markdown.getSpans(0, markdown.length, TableRowSpan::class.java)
                    if (rows.isNullOrEmpty()) return

                    val measureCanvas = object : Canvas() {
                        override fun getWidth(): Int = measured
                    }
                    val paint = textView.paint
                    for (row in rows) {
                        val start = markdown.getSpanStart(row)
                        val end = markdown.getSpanEnd(row)
                        if (start >= 0 && end >= start) {
                            runCatching {
                                row.draw(measureCanvas, markdown, start, end, 0f, 0, 0, 0, paint)
                            }
                        }
                    }
                }
            })
            .build()
    }

    fun render(textView: TextView, markdown: String, selectable: Boolean) {
        markwon.setMarkdown(textView, markdown)
        if (selectable) {
            enableSelectableWithClickableLinks(textView)
        }
    }

    /**
     * 解决 Android TextView 调用 setTextIsSelectable(true) 后覆盖 LinkMovementMethod 导致全部链接失效的问题：
     * 保留长按框选文本能力，同时在短按命中 ClickableSpan 且未选中文本时正常触发链接点击。
     */
    fun enableSelectableWithClickableLinks(textView: TextView) {
        if (!textView.isTextSelectable) {
            textView.setTextIsSelectable(true)
        }
        val touchSlop = ViewConfiguration.get(textView.context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var downTime = 0L

        textView.setOnTouchListener { v, event ->
            val tv = v as? TextView ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downTime = event.eventTime
                }
                MotionEvent.ACTION_UP -> {
                    val moved = abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop
                    val isTap = !moved && (event.eventTime - downTime) < ViewConfiguration.getLongPressTimeout()
                    val hasSelection = tv.selectionStart >= 0 && tv.selectionEnd > tv.selectionStart
                    if (isTap && !hasSelection) {
                        val spanned = tv.text as? Spanned
                        val layout = tv.layout
                        if (spanned != null && layout != null) {
                            val x = (event.x - tv.totalPaddingLeft + tv.scrollX).toInt()
                            val y = (event.y - tv.totalPaddingTop + tv.scrollY).toInt()
                            if (y in 0 until layout.height) {
                                val line = layout.getLineForVertical(y)
                                val xf = x.toFloat()
                                if (xf in layout.getLineLeft(line)..layout.getLineRight(line)) {
                                    val offset = layout.getOffsetForHorizontal(line, xf)
                                    val links = spanned.getSpans(offset, offset, ClickableSpan::class.java)
                                    if (!links.isNullOrEmpty()) {
                                        tv.cancelLongPress()
                                        tv.isPressed = false
                                        links[0].onClick(tv)
                                        return@setOnTouchListener true
                                    }
                                }
                            }
                        }
                    }
                }
            }
            false
        }
    }
}
