package io.github.yilink1.heyboxai.ai

import com.google.gson.JsonParser
import java.net.URI
import java.util.Locale

/**
 * 纯 Kotlin URL 规范化器：支持 `#` 尾缀跳过自动拼接 `/chat/completions`、大小写不敏感协议与后缀处理、以及查询参数保留（如 Azure `?api-version=`）。
 */
object AiUrlNormalizer {

    private val SCHEME_PREFIX_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")

    private fun ensureScheme(raw: String): String {
        val url = raw.trim()
        if (url.isBlank()) return ""
        val hasHttp = url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
        if (hasHttp) return url
        // 拒绝 ftp:// 等非 HTTP 协议，避免拼成 https://ftp://...
        if (SCHEME_PREFIX_REGEX.containsMatchIn(url)) return ""
        return "https://$url"
    }

    private fun hasValidHost(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        return !parsed.host.isNullOrBlank()
    }

    private fun stripTrailingEndpointPath(path: String): String {
        var p = path.trimEnd('/')
        val lower = p.lowercase(Locale.ROOT)
        when {
            lower.endsWith("/chat/completions") -> p = p.dropLast("/chat/completions".length).trimEnd('/')
            lower.endsWith("/models") -> p = p.dropLast("/models".length).trimEnd('/')
        }
        return p
    }

    private fun appendEndpoint(rawBaseUrl: String, suffix: String, preserveExactOnHash: Boolean): String {
        val trimmed = rawBaseUrl.trim()
        if (trimmed.isBlank()) return ""
        val hasHash = trimmed.endsWith("#")
        val withoutHash = if (hasHash) trimmed.dropLast(1).trim() else trimmed
        val url = ensureScheme(withoutHash)
        if (url.isBlank() || !hasValidHost(url)) return ""
        if (hasHash && preserveExactOnHash) {
            return url
        }
        val qIdx = url.indexOf('?')
        val pathPart = if (qIdx >= 0) url.substring(0, qIdx) else url
        val queryPart = if (qIdx >= 0) url.substring(qIdx) else ""
        val cleanPath = stripTrailingEndpointPath(pathPart)
        if (cleanPath.isBlank() || !hasValidHost(cleanPath)) return ""
        return "$cleanPath$suffix$queryPart"
    }

    /**
     * 解析聊天补全请求地址；路径末尾带 `#` 时按原样使用（不自动补全 `/chat/completions`）。
     */
    fun resolveChatEndpoint(rawBaseUrl: String): String =
        appendEndpoint(rawBaseUrl, "/chat/completions", preserveExactOnHash = true)

    /**
     * 解析模型列表请求地址（`/models`）。
     */
    fun resolveModelsEndpoint(rawBaseUrl: String): String =
        appendEndpoint(rawBaseUrl, "/models", preserveExactOnHash = false)

    /**
     * 判断接口地址是否指向本机或局域网服务（如 Ollama / LM Studio / vLLM），此类服务允许免填 API Key。
     */
    fun isLocalEndpoint(rawBaseUrl: String): Boolean {
        val trimmed = rawBaseUrl.trim().removeSuffix("#").trim()
        val url = ensureScheme(trimmed)
        if (url.isBlank()) return false
        val host = runCatching { URI(url).host }.getOrNull()
            ?.trim('[', ']')
            ?.lowercase(Locale.ROOT)
            ?: return false
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "0.0.0.0" || host.endsWith(".local")) {
            return true
        }
        if (host.startsWith("10.") || host.startsWith("192.168.")) return true
        if (host.startsWith("172.")) {
            val second = host.substringAfter("172.").substringBefore('.').toIntOrNull()
            if (second != null && second in 16..31) return true
        }
        return false
    }
}

/**
 * 纯 Kotlin 错误文案格式化器：把底层网络/HTTP/API JSON 错误翻译为清晰中文提示。
 */
object AiErrorFormatter {

    fun friendlyError(e: Throwable): String {
        val msg = e.message.orEmpty()
        return when {
            e is java.net.SocketTimeoutException -> "连接超时，请检查网络或代理"
            e is java.net.UnknownHostException -> "无法解析接口域名，请检查网址与网络"
            e is javax.net.ssl.SSLException -> "安全连接失败，请检查系统时间或代理证书"
            e is java.net.ConnectException -> "无法连接到服务器，请检查接口地址"
            e is IllegalArgumentException -> {
                if (msg.isNotBlank() && msg.any { it.code > 127 }) msg
                else "接口地址或 API Key 格式不正确"
            }
            e is java.io.InterruptedIOException ||
                msg.equals("canceled", ignoreCase = true) ||
                msg.equals("socket closed", ignoreCase = true) ||
                msg.contains("stream was reset: CANCEL", ignoreCase = true) -> "连接已中断"
            else -> msg.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        }
    }

    fun extractErrorDetail(body: String?): String {
        if (body.isNullOrBlank()) return ""
        return try {
            val parsed = JsonParser.parseString(body)
            if (!parsed.isJsonObject) return ""
            val obj = parsed.asJsonObject
            val err = obj.get("error")
            val extracted = when {
                err != null && err.isJsonObject -> {
                    val eo = err.asJsonObject
                    safeString(eo.get("message"))
                        ?: safeString(eo.get("msg"))
                        ?: safeString(eo.get("detail"))
                        ?: safeString(eo.get("type"))
                        ?: safeString(eo.get("code"))
                }
                err != null && err.isJsonPrimitive -> safeString(err)
                else -> {
                    safeString(obj.get("message"))
                        ?: safeString(obj.get("msg"))
                        ?: safeString(obj.get("detail"))
                }
            }
            extracted?.trim()?.take(160).orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun describeHttpError(code: Int, body: String?): String {
        val base = when (code) {
            400 -> "请求被服务商拒绝，可能是上下文过长或参数不兼容"
            401 -> "API Key 无效或未授权"
            402 -> "账户余额不足"
            403 -> "无权访问此模型或服务受限"
            404 -> "模型名称不存在或接口地址错误"
            413 -> "内容过长，请缩小分析范围"
            422 -> "请求参数不被模型接受，请检查模型配置"
            429 -> "请求过于频繁或额度已用尽"
            in 500..599 -> "AI 服务端暂时异常"
            else -> "API 请求失败"
        }
        val detail = extractErrorDetail(body)
        return if (detail.isNotEmpty()) "$base ($code)：$detail" else "$base ($code)"
    }

    private fun safeString(elem: com.google.gson.JsonElement?): String? {
        if (elem == null || elem.isJsonNull || !elem.isJsonPrimitive) return null
        return runCatching { elem.asString }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
