package io.github.yilink1.heyboxai.ai

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.net.URI
import java.util.Locale

/**
 * 纯 Kotlin OpenAI 聊天请求体构造器（显式 JsonObject/JsonArray 构建，天然免疫 R8 混淆）。
 *
 * - 纯文本消息一律输出标准 `"content": "..."` 字符串，保证 100% 兼容所有中转站与本地模型；
 * - 仅当用户消息附带有效 `imageUrls` 时才切换为 OpenAI Vision 多模态数组格式，并限额与过滤不支持格式。
 */
object AiPayloadBuilder {

    const val MAX_IMAGES_PER_MESSAGE = 4
    private const val MAX_URL_LENGTH = 2048
    private val UNSUPPORTED_EXTS = listOf(".svg", ".gif", ".ico", ".mp4", ".webm", ".mov")
    private val SENSITIVE_QUERY_KEYS = Regex("""(?:^|&)(?:heybox_id|imei|device_info|hkey|nonce|oaid|android_id)=""", RegexOption.IGNORE_CASE)

    data class ChatMessageInput(
        val role: String,
        val content: String,
        val imageUrls: List<String> = emptyList()
    )

    internal fun isValidImageUrl(raw: String): Boolean {
        val url = raw.trim()
        if (url.length !in 10..MAX_URL_LENGTH) return false
        if (url.any { it.isWhitespace() || it.isISOControl() }) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (uri.host.isNullOrBlank()) return false
        val pathLower = uri.path.orEmpty().lowercase(Locale.ROOT)
        if (UNSUPPORTED_EXTS.any { pathLower.endsWith(it) }) return false
        val rawQuery = uri.rawQuery.orEmpty()
        if (rawQuery.isNotEmpty() && SENSITIVE_QUERY_KEYS.containsMatchIn(rawQuery)) return false
        return true
    }

    fun buildChatRequestBody(
        model: String,
        messages: List<ChatMessageInput>,
        stream: Boolean = true,
        includeUsage: Boolean = true
    ): String {
        val root = JsonObject()
        root.addProperty("model", model.trim())
        root.addProperty("stream", stream)

        if (stream && includeUsage) {
            val streamOpts = JsonObject()
            streamOpts.addProperty("include_usage", true)
            root.add("stream_options", streamOpts)
        }

        val msgArr = JsonArray()
        for (m in messages) {
            val msgObj = JsonObject()
            msgObj.addProperty("role", m.role)

            val validImages = if (m.role == "user" && m.imageUrls.isNotEmpty()) {
                m.imageUrls
                    .asSequence()
                    .map { it.trim() }
                    .filter { isValidImageUrl(it) }
                    .distinct()
                    .take(MAX_IMAGES_PER_MESSAGE)
                    .toList()
            } else {
                emptyList()
            }

            if (validImages.isEmpty()) {
                msgObj.addProperty("content", m.content)
            } else {
                val parts = JsonArray()
                if (m.content.isNotBlank()) {
                    val textPart = JsonObject()
                    textPart.addProperty("type", "text")
                    textPart.addProperty("text", m.content)
                    parts.add(textPart)
                }
                for (url in validImages) {
                    val imgUrlObj = JsonObject()
                    imgUrlObj.addProperty("url", url)
                    imgUrlObj.addProperty("detail", "auto")

                    val imgPart = JsonObject()
                    imgPart.addProperty("type", "image_url")
                    imgPart.add("image_url", imgUrlObj)
                    parts.add(imgPart)
                }
                msgObj.add("content", parts)
            }
            msgArr.add(msgObj)
        }
        root.add("messages", msgArr)
        return root.toString()
    }
}
