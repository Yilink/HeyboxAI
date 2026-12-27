package io.github.yilink1.heyboxai.ai

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AiClient(
    private val baseUrl: String,
    apiKey: String,
    model: String,
    private val httpClient: OkHttpClient = defaultClient,
    private val testHttpClient: OkHttpClient = defaultTestClient
) {
    private val trimmedApiKey: String = apiKey.trim()
    private val trimmedModel: String = model.trim()

    companion object {
        // 共享连接池，避免每次请求都新建 OkHttpClient（宿主进程内长期运行）
        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS) // 推理模型首 token 可能较慢
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        // 复用连接池，收紧测试与拉取模型列表的读取超时
        private val defaultTestClient = defaultClient.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val gson = Gson()
        private const val MAX_JSON_BODY_BYTES = 4 * 1024 * 1024L
        private const val MAX_ERROR_BODY_BYTES = 256 * 1024L

        fun friendlyError(e: Throwable): String = AiErrorFormatter.friendlyError(e)
        fun resolveChatEndpoint(rawBaseUrl: String): String = AiUrlNormalizer.resolveChatEndpoint(rawBaseUrl)
        fun resolveModelsEndpoint(rawBaseUrl: String): String = AiUrlNormalizer.resolveModelsEndpoint(rawBaseUrl)

        private fun readBodyBounded(body: ResponseBody?, maxBytes: Long): String {
            if (body == null) return ""
            return runCatching {
                val source = body.source()
                source.request(maxBytes)
                val buf = source.buffer
                val count = minOf(buf.size, maxBytes)
                buf.copy().readString(count, Charsets.UTF_8)
            }.getOrDefault("")
        }

        private fun looksLikeStreamOptionsRejected(code: Int, errBody: String?): Boolean {
            if (code != 400) return false
            if (errBody.isNullOrBlank()) return true
            return errBody.contains("stream_options", ignoreCase = true) ||
                errBody.contains("include_usage", ignoreCase = true) ||
                errBody.contains("extra_forbidden", ignoreCase = true) ||
                errBody.contains("additional properties", ignoreCase = true)
        }

        private fun looksLikeContextLengthError(errBody: String?): Boolean {
            if (errBody.isNullOrBlank()) return false
            return errBody.contains("context_length", ignoreCase = true) ||
                errBody.contains("maximum context", ignoreCase = true) ||
                errBody.contains("too many tokens", ignoreCase = true) ||
                errBody.contains("token limit", ignoreCase = true)
        }

        private fun looksLikeModelNotFoundError(errBody: String?): Boolean {
            if (errBody.isNullOrBlank()) return false
            return errBody.contains("model_not_found", ignoreCase = true) ||
                errBody.contains("model does not exist", ignoreCase = true) ||
                errBody.contains("unknown model", ignoreCase = true)
        }
    }

    data class Message(
        val role: String,
        val content: String
    )

    data class TestResult(val success: Boolean, val message: String, val latencyMs: Long = 0)

    private val activeCallRef = AtomicReference<Call?>(null)

    private fun Request.Builder.applyAuthHeader(): Request.Builder {
        if (trimmedApiKey.isNotEmpty()) {
            addHeader("Authorization", "Bearer $trimmedApiKey")
        }
        return this
    }

    /**
     * 测试连通性：与真实对话保持一致（不传 max_tokens，走 stream=true），
     * 读到首个有效输出/思考 chunk 即刻断连返回成功，兼容推理模型与各类中转站；
     * 没填模型时退化为 GET /models 并校验 OpenAI JSON 响应格式。
     */
    suspend fun testConnection(): TestResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        val useStreamChat = trimmedModel.isNotBlank()
        val request = try {
            val endpoint = if (useStreamChat) {
                resolveChatEndpoint(baseUrl)
            } else {
                resolveModelsEndpoint(baseUrl)
            }
            if (endpoint.isBlank()) {
                return@withContext TestResult(false, "请先填写有效的接口地址", 0)
            }
            if (useStreamChat) {
                val payload = AiPayloadBuilder.buildChatRequestBody(
                    model = trimmedModel,
                    messages = listOf(AiPayloadBuilder.ChatMessageInput("user", "hi")),
                    stream = true,
                    includeUsage = false
                )
                Request.Builder()
                    .url(endpoint)
                    .applyAuthHeader()
                    .post(payload.toRequestBody(JSON))
                    .build()
            } else {
                Request.Builder()
                    .url(endpoint)
                    .applyAuthHeader()
                    .get()
                    .build()
            }
        } catch (e: Exception) {
            return@withContext TestResult(false, friendlyError(e), System.currentTimeMillis() - start)
        }

        val call = testHttpClient.newCall(request)
        val handle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            runCatching { call.cancel() }
        }
        try {
            call.execute().use { response ->
                val headerLatency = System.currentTimeMillis() - start
                if (!response.isSuccessful) {
                    val errBody = readBodyBounded(response.body, MAX_ERROR_BODY_BYTES)
                    return@withContext TestResult(
                        false,
                        AiErrorFormatter.describeHttpError(response.code, errBody),
                        headerLatency
                    )
                }
                if (!useStreamChat) {
                    val raw = readBodyBounded(response.body, MAX_JSON_BODY_BYTES)
                    val json = runCatching { gson.fromJson(raw, JsonObject::class.java) }.getOrNull()
                    val dataArr = json?.get("data")?.takeIf { it.isJsonArray }
                    if (dataArr == null) {
                        val detail = AiErrorFormatter.extractErrorDetail(raw)
                        val msg = if (detail.isNotEmpty()) {
                            "API 返回错误：$detail"
                        } else {
                            "接口返回非标准模型列表格式，请检查接口地址"
                        }
                        return@withContext TestResult(false, msg, headerLatency)
                    }
                    return@withContext TestResult(true, "连接成功 (响应延迟: ${headerLatency}ms)", headerLatency)
                }

                val bodyStream = response.body?.byteStream()
                    ?: return@withContext TestResult(false, "服务商返回空响应，请检查接口地址", headerLatency)

                val reader = BufferedReader(InputStreamReader(bodyStream, Charsets.UTF_8))
                try {
                    SseStreamParser.parseSuspend(
                        reader = reader,
                        onCheckCancelled = { currentCoroutineContext().ensureActive() }
                    ) { ev ->
                        when (ev) {
                            is StreamEvent.ContentDelta,
                            is StreamEvent.ReasoningDelta,
                            is StreamEvent.Finish -> {
                                runCatching { call.cancel() }
                                throw EarlySuccessSignal()
                            }
                            is StreamEvent.Usage,
                            is StreamEvent.Notice -> Unit
                        }
                    }
                } catch (_: EarlySuccessSignal) {
                    val firstTokenLatency = System.currentTimeMillis() - start
                    return@withContext TestResult(true, "连接成功 (响应延迟: ${firstTokenLatency}ms)", firstTokenLatency)
                }

                val latency = System.currentTimeMillis() - start
                TestResult(false, "服务商未返回有效响应，请检查模型名称或中转站配置", latency)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val latency = System.currentTimeMillis() - start
            TestResult(false, friendlyError(e), latency)
        } finally {
            handle?.dispose()
        }
    }

    private class EarlySuccessSignal : RuntimeException()

    /**
     * 自动拉取当前供应商支持的模型列表（带协程取消断网与超时保护）。
     */
    suspend fun fetchModels(): Result<List<String>> = withContext(Dispatchers.IO) {
        val endpoint = resolveModelsEndpoint(baseUrl)
        if (endpoint.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("请先填写有效的接口地址"))
        }
        val request = try {
            Request.Builder()
                .url(endpoint)
                .applyAuthHeader()
                .get()
                .build()
        } catch (e: Exception) {
            return@withContext Result.failure(IOException(friendlyError(e), e))
        }

        val call = testHttpClient.newCall(request)
        val handle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            runCatching { call.cancel() }
        }
        try {
            call.execute().use { response ->
                currentCoroutineContext().ensureActive()
                if (!response.isSuccessful) {
                    val errBody = readBodyBounded(response.body, MAX_ERROR_BODY_BYTES)
                    return@withContext Result.failure(
                        IOException(AiErrorFormatter.describeHttpError(response.code, errBody))
                    )
                }

                val body = readBodyBounded(response.body, MAX_JSON_BODY_BYTES)
                if (body.isBlank()) {
                    return@withContext Result.failure(IOException("服务商返回空响应"))
                }
                val json = runCatching { gson.fromJson(body, JsonObject::class.java) }.getOrNull()
                val dataArray = json?.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
                if (dataArray == null) {
                    val detail = AiErrorFormatter.extractErrorDetail(body)
                    val msg = if (detail.isNotEmpty()) {
                        "API 返回错误：$detail"
                    } else if (body.trimStart().startsWith("<!DOCTYPE", true) || body.trimStart().startsWith("<html", true)) {
                        "服务商返回网页而非 JSON 接口响应，请检查接口地址"
                    } else {
                        "服务商返回的模型列表格式不兼容"
                    }
                    return@withContext Result.failure(IOException(msg))
                }

                val list = mutableListOf<String>()
                for (elem in dataArray) {
                    if (elem != null && elem.isJsonObject) {
                        val idElem = elem.asJsonObject.get("id")
                        if (idElem != null && !idElem.isJsonNull && idElem.isJsonPrimitive) {
                            val id = idElem.asString.trim()
                            if (id.isNotBlank()) list.add(id)
                        }
                    }
                }
                Result.success(list.distinct().sorted())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(IOException(friendlyError(e), e))
        } finally {
            handle?.dispose()
        }
    }

    /**
     * 立即切断底层活跃 HTTP 连接。
     */
    fun cancelActiveCall() {
        runCatching { activeCallRef.get()?.cancel() }
    }

    /**
     * 富事件流式聊天接口：支持推理思考增量、正文增量、真实 Token 用量与多模态图片消息。
     * - 老旧中转站不识别 `stream_options` 返回 400 时自动去掉该字段重试；
     * - 附带图片但模型不支持 Vision 或外链图片无法拉取（400/422）时，自动降级为纯文本重试并通知调用方。
     */
    fun chatStreamEvents(
        messages: List<AiPayloadBuilder.ChatMessageInput>,
        requestUsage: Boolean = true
    ): Flow<StreamEvent> = flow {
        val endpoint = resolveChatEndpoint(baseUrl)
        if (endpoint.isBlank()) throw IllegalArgumentException("接口地址为空")

        var tryIncludeUsage = requestUsage
        var currentMessages = messages
        var hasImages = currentMessages.any { it.role == "user" && it.imageUrls.any(AiPayloadBuilder::isValidImageUrl) }

        while (true) {
            val payload = AiPayloadBuilder.buildChatRequestBody(
                model = trimmedModel,
                messages = currentMessages,
                stream = true,
                includeUsage = tryIncludeUsage
            )
            val request = Request.Builder()
                .url(endpoint)
                .applyAuthHeader()
                .post(payload.toRequestBody(JSON))
                .build()

            val call = httpClient.newCall(request)
            activeCallRef.set(call)
            val handle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                runCatching { call.cancel() }
            }

            var retryWithoutUsage = false
            var retryWithoutImages = false
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        val errBody = readBodyBounded(response.body, MAX_ERROR_BODY_BYTES)
                        when {
                            tryIncludeUsage && looksLikeStreamOptionsRejected(response.code, errBody) -> {
                                retryWithoutUsage = true
                            }
                            hasImages &&
                                (response.code == 400 || response.code == 422) &&
                                !looksLikeContextLengthError(errBody) &&
                                !looksLikeModelNotFoundError(errBody) -> {
                                retryWithoutImages = true
                            }
                            else -> {
                                throw IOException(AiErrorFormatter.describeHttpError(response.code, errBody))
                            }
                        }
                    } else {
                        val bodyStream = response.body?.byteStream()
                            ?: throw IOException("响应流为空")
                        val reader = BufferedReader(InputStreamReader(bodyStream, Charsets.UTF_8))
                        SseStreamParser.parseSuspend(
                            reader = reader,
                            onCheckCancelled = { currentCoroutineContext().ensureActive() }
                        ) { ev ->
                            emit(ev)
                        }
                    }
                }
            } finally {
                activeCallRef.compareAndSet(call, null)
                handle?.dispose()
            }

            if (retryWithoutUsage) {
                tryIncludeUsage = false
                continue
            }
            if (retryWithoutImages) {
                hasImages = false
                currentMessages = currentMessages.map {
                    if (it.imageUrls.isNotEmpty()) it.copy(imageUrls = emptyList()) else it
                }
                emit(StreamEvent.Notice("当前模型不支持看图或图片无法访问，已自动转为纯文本"))
                continue
            }
            break
        }
    }.flowOn(Dispatchers.IO)
}
