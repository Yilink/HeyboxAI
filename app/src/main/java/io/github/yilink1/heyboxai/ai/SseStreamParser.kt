package io.github.yilink1.heyboxai.ai

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.io.BufferedReader
import java.io.IOException

/**
 * 统一 AI 流式事件模型（纯 Kotlin，零 Android 依赖）。
 */
sealed class StreamEvent {
    data class ReasoningDelta(val text: String) : StreamEvent()
    data class ContentDelta(val text: String) : StreamEvent()
    data class Usage(
        val promptTokens: Int,
        val completionTokens: Int,
        val totalTokens: Int
    ) : StreamEvent()
    data class Finish(val reason: String) : StreamEvent()
    data class Notice(val message: String) : StreamEvent()
}

/**
 * 跨 chunk 边界的 `<think>...</think>` 内联思考标签拆分器。
 * 兼容把思考内容包在正文 `<think>` 标签中的模型，同时避开 Markdown 代码围栏内的 `<think>` 示例。
 */
internal class InlineThinkTagSplitter {

    companion object {
        private const val OPEN_TAG = "<think>"
        private const val CLOSE_TAG = "</think>"
        private const val FENCE = "```"
    }

    private var inThink = false
    private var inCodeFence = false
    private val pending = StringBuilder()

    fun feed(chunk: String, emitReasoning: (String) -> Unit, emitContent: (String) -> Unit) {
        if (chunk.isEmpty()) return
        pending.append(chunk)

        while (pending.isNotEmpty()) {
            val buf = pending.toString()
            if (inThink) {
                val idx = buf.indexOf(CLOSE_TAG, ignoreCase = true)
                if (idx >= 0) {
                    val before = buf.substring(0, idx)
                    if (before.isNotEmpty()) emitReasoning(before)
                    pending.delete(0, idx + CLOSE_TAG.length)
                    inThink = false
                } else {
                    val keepTail = partialSuffixMatchLen(buf, CLOSE_TAG)
                    val safeLen = buf.length - keepTail
                    if (safeLen > 0) {
                        emitReasoning(buf.substring(0, safeLen))
                        pending.delete(0, safeLen)
                    }
                    break
                }
            } else if (inCodeFence) {
                val fenceIdx = buf.indexOf(FENCE)
                if (fenceIdx >= 0) {
                    val end = fenceIdx + FENCE.length
                    emitContent(buf.substring(0, end))
                    pending.delete(0, end)
                    inCodeFence = false
                } else {
                    val keepTail = partialSuffixMatchLen(buf, FENCE)
                    val safeLen = buf.length - keepTail
                    if (safeLen > 0) {
                        emitContent(buf.substring(0, safeLen))
                        pending.delete(0, safeLen)
                    }
                    break
                }
            } else {
                val openIdx = buf.indexOf(OPEN_TAG, ignoreCase = true)
                val fenceIdx = buf.indexOf(FENCE)
                when {
                    fenceIdx >= 0 && (openIdx < 0 || fenceIdx < openIdx) -> {
                        val end = fenceIdx + FENCE.length
                        emitContent(buf.substring(0, end))
                        pending.delete(0, end)
                        inCodeFence = true
                    }
                    openIdx >= 0 -> {
                        val before = buf.substring(0, openIdx)
                        if (before.isNotEmpty()) emitContent(before)
                        pending.delete(0, openIdx + OPEN_TAG.length)
                        inThink = true
                    }
                    else -> {
                        val keepTail = maxOf(
                            partialSuffixMatchLen(buf, OPEN_TAG),
                            partialSuffixMatchLen(buf, FENCE)
                        )
                        val safeLen = buf.length - keepTail
                        if (safeLen > 0) {
                            emitContent(buf.substring(0, safeLen))
                            pending.delete(0, safeLen)
                        }
                        break
                    }
                }
            }
        }
    }

    fun flush(emitReasoning: (String) -> Unit, emitContent: (String) -> Unit) {
        if (pending.isEmpty()) return
        val rest = pending.toString()
        pending.setLength(0)
        if (inThink) emitReasoning(rest) else emitContent(rest)
    }

    private fun partialSuffixMatchLen(text: String, tag: String): Int {
        val maxCheck = minOf(text.length, tag.length - 1)
        for (len in maxCheck downTo 1) {
            if (text.regionMatches(text.length - len, tag, 0, len, ignoreCase = true)) {
                return len
            }
        }
        return 0
    }
}

/**
 * 逐行无缓冲 SSE / 整包 JSON 状态机解码器。
 * 每喂入一行立即产出可发射的事件列表，单次 JSON 解析零冗余。
 */
class SseLineDecoder {

    companion object {
        private val gson = Gson()
        private const val MAX_NON_SSE_CHARS = 1_000_000
        private const val MAX_DATA_FRAME_CHARS = 1_000_000
        private val REASONING_KEYS = arrayOf("reasoning_content", "reasoning", "thinking")
    }

    private var sawAnyLine = false
    private var sawSse = false
    private var currentEventType = ""
    private val dataLines = StringBuilder()
    private val nonSse = StringBuilder()
    private val thinkSplitter = InlineThinkTagSplitter()
    var isDone: Boolean = false
        private set

    fun feedLine(rawLine: String): List<StreamEvent> {
        if (isDone) return emptyList()
        val line = if (!sawAnyLine && rawLine.startsWith('\uFEFF')) {
            rawLine.substring(1)
        } else {
            rawLine
        }
        sawAnyLine = true

        val trimmed = line.trim()
        val out = ArrayList<StreamEvent>(2)

        if (trimmed.isEmpty()) {
            if (sawSse) flushSseFrame(out)
            return out
        }

        // 依据 SSE 规范，字段名必须位于行首（无前导空白）；同时若已累计 HTML 文本（以 '<' 开头）不再误判为 SSE
        val canStartSseField = !line[0].isWhitespace() &&
            (sawSse || !nonSse.toString().trimStart().startsWith("<"))

        if (canStartSseField && line.startsWith(":")) {
            return emptyList()
        }

        if (canStartSseField && line.startsWith("event:")) {
            sawSse = true
            currentEventType = line.removePrefix("event:").trim()
            return emptyList()
        }

        if (canStartSseField && (line.startsWith("id:") || line.startsWith("retry:"))) {
            sawSse = true
            return emptyList()
        }

        if (canStartSseField && line.startsWith("data:")) {
            sawSse = true
            val part = line.removePrefix("data:").trimStart()
            // 兼容不发空行分隔的流式代理：若已有完整 JSON 行且新行是新 JSON 对象或 [DONE]，立即冲刷上一帧
            if (dataLines.isNotEmpty() && (part == "[DONE]" || (part.startsWith("{") && dataLines.toString().trim().endsWith("}")))) {
                flushSseFrame(out)
                if (isDone) return out
            }
            if (dataLines.length < MAX_DATA_FRAME_CHARS) {
                if (dataLines.isNotEmpty()) dataLines.append('\n')
                val remain = MAX_DATA_FRAME_CHARS - dataLines.length
                if (remain > 0) dataLines.append(part.take(remain))
            }
            // 单行标准 JSON 帧或 [DONE] 立即单次解析发射，不等下一空行，保证首字最低延迟
            val cur = dataLines.toString().trim()
            if (cur == "[DONE]") {
                flushSseFrame(out)
            } else if (cur.startsWith("{") && cur.endsWith("}")) {
                val parsed = runCatching { gson.fromJson(cur, JsonObject::class.java) }.getOrNull()
                if (parsed != null) {
                    flushSseFrame(out, preParsedJson = parsed)
                }
            }
            return out
        }

        if (!sawSse && nonSse.length < MAX_NON_SSE_CHARS) {
            nonSse.append(line).append('\n')
        }
        return emptyList()
    }

    fun finish(): List<StreamEvent> {
        val out = ArrayList<StreamEvent>(4)
        if (sawSse && dataLines.isNotEmpty() && !isDone) {
            flushSseFrame(out)
        }
        if (!sawSse && nonSse.isNotEmpty()) {
            val raw = nonSse.toString().trim()
            if (raw.startsWith("<!DOCTYPE", ignoreCase = true) || raw.startsWith("<html", ignoreCase = true)) {
                throw IOException("服务商返回网页而非 JSON 接口响应，请检查接口地址或代理配置")
            }
            val json = runCatching { gson.fromJson(raw, JsonObject::class.java) }.getOrNull()
                ?: throw IOException("服务商返回非 OpenAI JSON 格式，请检查接口地址")
            processJsonObject(json, raw, isSse = false, out = out)
        }
        thinkSplitter.flush(
            emitReasoning = { out.add(StreamEvent.ReasoningDelta(it)) },
            emitContent = { out.add(StreamEvent.ContentDelta(it)) }
        )
        return out
    }

    private fun flushSseFrame(out: MutableList<StreamEvent>, preParsedJson: JsonObject? = null) {
        if (dataLines.isEmpty()) {
            currentEventType = ""
            return
        }
        val payload = dataLines.toString().trim()
        dataLines.setLength(0)
        val eventType = currentEventType
        currentEventType = ""

        if (payload.isEmpty()) return
        if (payload == "[DONE]") {
            isDone = true
            return
        }
        if (eventType.equals("error", ignoreCase = true)) {
            val detail = AiErrorFormatter.extractErrorDetail(payload).ifBlank { payload.take(160) }
            throw IOException("API 返回错误: $detail")
        }
        val json = preParsedJson ?: runCatching { gson.fromJson(payload, JsonObject::class.java) }.getOrNull() ?: return
        processJsonObject(json, payload, isSse = true, out = out)
    }

    private fun processJsonObject(
        json: JsonObject,
        raw: String,
        isSse: Boolean,
        out: MutableList<StreamEvent>
    ) {
        checkErrorField(json, raw)
        val usage = extractUsage(json)
        if (usage != null) out.add(usage)

        val choices = json.get("choices")?.takeIf { it.isJsonArray }?.asJsonArray
        if (choices == null || choices.size() == 0) {
            if (usage == null) {
                val detail = AiErrorFormatter.extractErrorDetail(raw)
                if (detail.isNotEmpty()) throw IOException("API 返回错误: $detail")
            }
            return
        }

        val choice0 = choices[0]?.takeIf { it.isJsonObject }?.asJsonObject ?: return
        val msg = if (isSse) {
            choice0.get("delta")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: choice0.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
        } else {
            choice0.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
                ?: choice0.get("delta")?.takeIf { it.isJsonObject }?.asJsonObject
        }

        if (msg != null) {
            val reasoning = extractReasoningFromObject(msg)
            if (reasoning.isNotEmpty()) {
                out.add(StreamEvent.ReasoningDelta(reasoning))
            }
            val content = extractTextContent(msg.get("content"))
            if (content.isNotEmpty()) {
                thinkSplitter.feed(
                    chunk = content,
                    emitReasoning = { out.add(StreamEvent.ReasoningDelta(it)) },
                    emitContent = { out.add(StreamEvent.ContentDelta(it)) }
                )
            }
        }

        val finishReason = safeString(choice0.get("finish_reason"))
        if (finishReason.isNotBlank()) {
            out.add(StreamEvent.Finish(finishReason))
        }
    }

    private fun checkErrorField(json: JsonObject, raw: String) {
        val err = json.get("error")
        if (err != null && !err.isJsonNull) {
            val detail = AiErrorFormatter.extractErrorDetail(raw).ifBlank { err.toString().take(160) }
            throw IOException("API 返回错误: $detail")
        }
    }

    private fun extractReasoningFromObject(obj: JsonObject): String {
        for (key in REASONING_KEYS) {
            val text = extractTextContent(obj.get(key))
            if (text.isNotEmpty()) return text
        }
        return ""
    }

    private fun extractTextContent(elem: JsonElement?): String {
        if (elem == null || elem.isJsonNull) return ""
        return when {
            elem.isJsonPrimitive -> runCatching { elem.asString }.getOrDefault("")
            elem.isJsonArray -> {
                val sb = StringBuilder()
                for (part in elem.asJsonArray) {
                    if (part != null && part.isJsonObject) {
                        val t = safeString(part.asJsonObject.get("text"))
                        if (t.isNotEmpty()) sb.append(t)
                    } else if (part != null && part.isJsonPrimitive) {
                        sb.append(runCatching { part.asString }.getOrDefault(""))
                    }
                }
                sb.toString()
            }
            else -> ""
        }
    }

    private fun extractUsage(json: JsonObject): StreamEvent.Usage? {
        val u = json.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val prompt = safeInt(u.get("prompt_tokens")) ?: safeInt(u.get("input_tokens")) ?: 0
        val completion = safeInt(u.get("completion_tokens")) ?: safeInt(u.get("output_tokens")) ?: 0
        val total = safeInt(u.get("total_tokens")) ?: (prompt + completion)
        if (prompt <= 0 && completion <= 0 && total <= 0) return null
        return StreamEvent.Usage(prompt, completion, total)
    }

    private fun safeString(elem: JsonElement?): String {
        if (elem == null || elem.isJsonNull || !elem.isJsonPrimitive) return ""
        return runCatching { elem.asString }.getOrDefault("")
    }

    private fun safeInt(elem: JsonElement?): Int? {
        if (elem == null || elem.isJsonNull || !elem.isJsonPrimitive) return null
        return runCatching { elem.asInt }.getOrNull()
    }
}

object SseStreamParser {

    suspend fun parseSuspend(
        reader: BufferedReader,
        onCheckCancelled: suspend () -> Unit = {},
        emit: suspend (StreamEvent) -> Unit
    ) {
        val decoder = SseLineDecoder()
        var line: String? = null
        while (!decoder.isDone && reader.readLine().also { line = it } != null) {
            onCheckCancelled()
            val events = decoder.feedLine(line ?: "")
            for (ev in events) emit(ev)
        }
        val tail = decoder.finish()
        for (ev in tail) emit(ev)
    }
}
