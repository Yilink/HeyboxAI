package io.github.yilink1.heyboxai.hook

/**
 * 纯 Kotlin HTML 清洗与图片链接提取工具（零 Android 依赖，支持 JVM 单元测试）。
 *
 * 避免使用 android.text.Html.fromHtml：
 * 1. 保留 (∠・ω< )⌒☆、a < b > c 等颜文字与普通比较符，不误吞中间文本；
 * 2. 避免 <img> 被转成 U+FFFC 占位符；
 * 3. 在剥离前优先提取 data-original / data-src（回退 src）图片地址供多模态模型使用。
 */
object HtmlCleaner {

    private val IMG_TAG_REGEX = Regex("""(?i)<img\b[^>]*>""")
    private val ATTR_DATA_ORIGINAL = Regex("""(?i)\bdata-original\s*=\s*["']([^"'\s>]+)["']""")
    private val ATTR_DATA_SRC = Regex("""(?i)\bdata-src\s*=\s*["']([^"'\s>]+)["']""")
    private val ATTR_SRC = Regex("""(?i)\bsrc\s*=\s*["']([^"'\s>]+)["']""")

    private val BLOCK_BREAK_REGEX = Regex(
        """(?i)<(?:br\s*/?|/p|/div|/li|/tr|/h[1-6]|/blockquote|/pre)\b[^>]*>"""
    )
    private val CELL_BREAK_REGEX = Regex("""(?i)</(?:td|th)\b[^>]*>""")
    private val KNOWN_HTML_TAG_REGEX = Regex(
        """(?i)</?(?:a|abbr|article|aside|b|blockquote|body|br|button|code|dd|del|details|div|dl|dt|em|figcaption|figure|font|footer|h[1-6]|head|header|hr|html|i|iframe|img|ins|li|main|mark|nav|noscript|ol|p|picture|pre|q|s|script|section|small|source|span|strong|style|sub|summary|sup|table|tbody|td|tfoot|th|thead|tr|u|ul|video|at)\b[^>]*>"""
    )
    private val SCRIPT_OR_STYLE_REGEX = Regex(
        """(?is)<(script|style|noscript)\b[^>]*>.*?</\1>"""
    )
    private val NUMERIC_ENTITY_REGEX = Regex("""&#(x[0-9a-fA-F]+|\d+);""")
    private val MULTI_NEWLINE_REGEX = Regex("""\n{3,}""")

    /**
     * 从 HTML 片段中提取内嵌图片 URL（优先懒加载原图 data-original/data-src，去重保序，仅保留 http/https）。
     */
    fun extractImgTagUrls(raw: String): List<String> {
        if (raw.isBlank() || !raw.contains("<img", ignoreCase = true)) return emptyList()
        val seen = LinkedHashSet<String>()
        for (match in IMG_TAG_REGEX.findAll(raw)) {
            val tag = match.value
            val attrVal = ATTR_DATA_ORIGINAL.find(tag)?.groupValues?.getOrNull(1)
                ?: ATTR_DATA_SRC.find(tag)?.groupValues?.getOrNull(1)
                ?: ATTR_SRC.find(tag)?.groupValues?.getOrNull(1)
                ?: continue
            val url = decodeEntities(attrVal.trim())
            if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                seen.add(url)
            }
        }
        return seen.toList()
    }

    /**
     * 帖子正文与评论统一 HTML 清洗：保留段落换行、表格列分隔、剥离常见标签并解码 HTML 实体。
     */
    fun cleanHtml(html: String): String {
        if (html.isBlank()) return ""
        val hasTag = html.contains('<') && html.contains('>')
        val hasEntity = html.contains('&')
        if (!hasTag && !hasEntity) return html.trim()

        var text = html
        if (hasTag) {
            text = SCRIPT_OR_STYLE_REGEX.replace(text, "")
            text = BLOCK_BREAK_REGEX.replace(text, "\n")
            text = CELL_BREAK_REGEX.replace(text, " ")
            text = KNOWN_HTML_TAG_REGEX.replace(text, "")
        }
        if (hasEntity || text.contains('&')) {
            text = decodeEntities(text)
        }
        text = text.replace("\r\n", "\n").replace('\r', '\n')
        return MULTI_NEWLINE_REGEX.replace(text, "\n\n").trim()
    }

    fun cleanCommentHtml(raw: String): String = cleanHtml(raw)

    fun decodeEntities(input: String): String {
        if (!input.contains('&')) return input
        var text = input
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")

        if (text.contains("&#")) {
            text = NUMERIC_ENTITY_REGEX.replace(text) { m ->
                val rawNum = m.groupValues[1]
                val codePoint = if (rawNum.startsWith("x", ignoreCase = true)) {
                    rawNum.substring(1).toIntOrNull(16)
                } else {
                    rawNum.toIntOrNull(10)
                }
                if (codePoint != null && codePoint in 1..0x10FFFF && Character.isValidCodePoint(codePoint)) {
                    String(Character.toChars(codePoint))
                } else {
                    m.value
                }
            }
        }
        // &amp; 放在最后解，避免把 &amp;lt; 误两次解码成 <
        return text.replace("&amp;", "&")
    }
}
