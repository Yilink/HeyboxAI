package io.github.yilink1.heyboxai.ai

import com.google.gson.JsonParser
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.StringReader
import java.net.SocketTimeoutException

class AiProtocolTest {

    @Test
    fun urlNormalizerHandlesStandardHashSuffixQueryStringsAndLocalDetection() {
        assertEquals(
            "https://api.deepseek.com/v1/chat/completions",
            AiUrlNormalizer.resolveChatEndpoint("https://api.deepseek.com/v1/")
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            AiUrlNormalizer.resolveChatEndpoint("api.openai.com/v1/CHAT/COMPLETIONS")
        )
        assertEquals(
            "https://custom.relay.example/raw/endpoint",
            AiUrlNormalizer.resolveChatEndpoint("https://custom.relay.example/raw/endpoint#")
        )
        assertEquals(
            "https://my.openai.azure.com/openai/deployments/gpt4/chat/completions?api-version=2024-06-01",
            AiUrlNormalizer.resolveChatEndpoint("https://my.openai.azure.com/openai/deployments/gpt4?api-version=2024-06-01")
        )
        assertEquals(
            "https://api.deepseek.com/v1/models",
            AiUrlNormalizer.resolveModelsEndpoint("https://api.deepseek.com/v1/chat/completions")
        )
        assertEquals("", AiUrlNormalizer.resolveChatEndpoint("   "))
        assertEquals("", AiUrlNormalizer.resolveChatEndpoint("#"))
        assertEquals("", AiUrlNormalizer.resolveChatEndpoint("https://"))
        assertEquals("", AiUrlNormalizer.resolveChatEndpoint("ftp://invalid.example"))

        assertTrue(AiUrlNormalizer.isLocalEndpoint("http://localhost:11434/v1"))
        assertTrue(AiUrlNormalizer.isLocalEndpoint("http://127.0.0.1:1234/v1"))
        assertTrue(AiUrlNormalizer.isLocalEndpoint("http://192.168.1.5:8080/v1"))
        assertTrue(AiUrlNormalizer.isLocalEndpoint("http://10.0.0.2:8080/v1"))
        assertTrue(AiUrlNormalizer.isLocalEndpoint("http://172.16.5.1:8080/v1"))
        assertTrue(AiUrlNormalizer.isLocalEndpoint("http://[::1]:11434/v1"))
        assertFalse(AiUrlNormalizer.isLocalEndpoint("https://api.example.com/v10.0.1"))
    }

    @Test
    fun errorFormatterHandlesJsonNullsChineseIaeAndCancellationMessages() {
        assertEquals("连接超时，请检查网络或代理", AiErrorFormatter.friendlyError(SocketTimeoutException()))
        assertEquals("连接已中断", AiErrorFormatter.friendlyError(IOException("canceled")))
        assertEquals("连接已中断", AiErrorFormatter.friendlyError(IOException("stream was reset: CANCEL")))
        assertEquals("请先填写接口地址", AiErrorFormatter.friendlyError(IllegalArgumentException("请先填写接口地址")))
        assertEquals("接口地址或 API Key 格式不正确", AiErrorFormatter.friendlyError(IllegalArgumentException("Unexpected char")))

        assertEquals(
            "invalid api key",
            AiErrorFormatter.extractErrorDetail("""{"error":{"message":"invalid api key"}}""")
        )
        assertEquals(
            "rate_limit",
            AiErrorFormatter.extractErrorDetail("""{"error":{"message":null,"code":"rate_limit"}}""")
        )
        assertEquals("", AiErrorFormatter.extractErrorDetail("""["not", "an", "object"]"""))
        assertTrue(AiErrorFormatter.describeHttpError(401, """{"error":"bad key"}""").contains("bad key"))
    }

    @Test
    fun sseParserHandlesBomReasoningThinkOutsideCodeFenceAndUsage() = runTest {
        val sse = "\uFEFF" + """
            : OPENROUTER PROCESSING
            data: {"choices":[{"delta":{"reasoning_content":"先分析主楼"}}]}

            data: {"choices":[{"delta":{"content":"<thi"}}]}
            data: {"choices":[{"delta":{"content":"nk>再看评论</think>最终结论："}}]}
            data: {"choices":[{"delta":{"content":"```xml\n<think>示例</think>\n```"}}]}
            data: {"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":45,"total_tokens":165}}
            data: {"choices":[{"delta":{},"finish_reason":"stop"}]}
            data: [DONE]
        """.trimIndent()

        val events = mutableListOf<StreamEvent>()
        SseStreamParser.parseSuspend(BufferedReader(StringReader(sse))) { events.add(it) }

        val reasoning = events.filterIsInstance<StreamEvent.ReasoningDelta>().joinToString("") { it.text }
        val content = events.filterIsInstance<StreamEvent.ContentDelta>().joinToString("") { it.text }
        val usage = events.filterIsInstance<StreamEvent.Usage>().single()
        val finish = events.filterIsInstance<StreamEvent.Finish>().single()

        assertEquals("先分析主楼再看评论", reasoning)
        assertEquals("最终结论：```xml\n<think>示例</think>\n```", content)
        assertEquals(120, usage.promptTokens)
        assertEquals(45, usage.completionTokens)
        assertEquals(165, usage.totalTokens)
        assertEquals("stop", finish.reason)
    }

    @Test
    fun sseParserThrowsOnEventErrorAndHtmlWithJsDataLines() = runTest {
        val errorSse = """
            event: error
            data: {"error":{"message":"quota exceeded"}}
        """.trimIndent()
        try {
            SseStreamParser.parseSuspend(BufferedReader(StringReader(errorSse))) {}
            fail("Expected IOException for event: error")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("quota exceeded"))
        }

        val htmlWithScript = """
            <!DOCTYPE html>
            <html><body><script>
              const cfg = {
                id: "waf-check",
                data: "payload"
              };
            </script></body></html>
        """.trimIndent()
        try {
            SseStreamParser.parseSuspend(BufferedReader(StringReader(htmlWithScript))) {}
            fail("Expected IOException for HTML response")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("网页"))
        }
    }

    @Test
    fun payloadBuilderFiltersUnsupportedUrlsAndCapsImages() {
        val textBody = AiPayloadBuilder.buildChatRequestBody(
            model = "deepseek-chat",
            messages = listOf(AiPayloadBuilder.ChatMessageInput("user", "总结一下")),
            stream = true,
            includeUsage = true
        )
        val textJson = JsonParser.parseString(textBody).asJsonObject
        assertTrue(textJson.getAsJsonObject("stream_options").get("include_usage").asBoolean)
        val firstMsg = textJson.getAsJsonArray("messages")[0].asJsonObject
        assertTrue(firstMsg.get("content").isJsonPrimitive)
        assertEquals("总结一下", firstMsg.get("content").asString)

        val visionBody = AiPayloadBuilder.buildChatRequestBody(
            model = "gpt-4o",
            messages = listOf(
                AiPayloadBuilder.ChatMessageInput(
                    role = "user",
                    content = "看看配置单",
                    imageUrls = listOf(
                        "https://img.heybox.cn/1.jpg",
                        "https://img.heybox.cn/1.jpg", // dup
                        "ftp://invalid.example/a.png",
                        "https://",
                        "https://img.heybox.cn/icon.svg",
                        "https://img.heybox.cn/anim.gif",
                        "https://img.heybox.cn/2.png"
                    )
                )
            ),
            stream = true,
            includeUsage = false
        )
        val visionJson = JsonParser.parseString(visionBody).asJsonObject
        assertFalse(visionJson.has("stream_options"))
        val parts = visionJson.getAsJsonArray("messages")[0].asJsonObject.getAsJsonArray("content")
        assertEquals(3, parts.size()) // 1 text + 2 valid unique images
        assertEquals("image_url", parts[1].asJsonObject.get("type").asString)
    }

    @Test
    fun aiClientRetriesWithoutStreamOptionsButDoesNotRetryUnknownModel() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"Unknown parameter: stream_options"}}""")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\ndata: [DONE]\n\n")
            )

            val client = AiClient(
                baseUrl = server.url("/v1").toString(),
                apiKey = "sk-test",
                model = "compat-model",
                httpClient = OkHttpClient(),
                testHttpClient = OkHttpClient()
            )
            val events = client.chatStreamEvents(
                listOf(AiPayloadBuilder.ChatMessageInput("user", "hi")),
                requestUsage = true
            ).toList()

            assertEquals(2, server.requestCount)
            assertTrue(server.takeRequest().body.readUtf8().contains("stream_options"))
            assertFalse(server.takeRequest().body.readUtf8().contains("stream_options"))
            assertEquals("你好", events.filterIsInstance<StreamEvent.ContentDelta>().joinToString("") { it.text })

            // unknown model 不应误判为 stream_options 重试
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"unknown model: bad-model"}}""")
            )
            val before = server.requestCount
            try {
                client.chatStreamEvents(listOf(AiPayloadBuilder.ChatMessageInput("user", "hi"))).toList()
                fail("Expected IOException")
            } catch (_: IOException) {
            }
            assertEquals(before + 1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun aiClientAutoFallsBackToTextOnlyWhenVisionRejected() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"unknown variant `image_url`, expected `text`"}}""")
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"纯文本降级成功\"}}]}\n\ndata: [DONE]\n\n")
            )

            val client = AiClient(
                baseUrl = server.url("/v1").toString(),
                apiKey = "sk-test",
                model = "deepseek-chat",
                httpClient = OkHttpClient(),
                testHttpClient = OkHttpClient()
            )
            val events = client.chatStreamEvents(
                listOf(AiPayloadBuilder.ChatMessageInput("user", "看图", listOf("https://img.heybox.cn/1.jpg"))),
                requestUsage = true
            ).toList()

            assertEquals(2, server.requestCount)
            assertTrue(server.takeRequest().body.readUtf8().contains("image_url"))
            assertFalse(server.takeRequest().body.readUtf8().contains("image_url"))
            assertTrue(events.any { it is StreamEvent.Notice })
            assertEquals("纯文本降级成功", events.filterIsInstance<StreamEvent.ContentDelta>().joinToString("") { it.text })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testConnectionAndFetchModelsHandleHtmlResponsesGracefully() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("<html>login</html>"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("<html>login</html>"))
            val client = AiClient(
                baseUrl = server.url("/v1").toString(),
                apiKey = "",
                model = "",
                httpClient = OkHttpClient(),
                testHttpClient = OkHttpClient()
            )
            assertFalse(client.testConnection().success)
            val fetchRes = client.fetchModels()
            assertTrue(fetchRes.isFailure)
            assertTrue(fetchRes.exceptionOrNull()?.message.orEmpty().contains("网页"))
        } finally {
            server.shutdown()
        }
    }
}
