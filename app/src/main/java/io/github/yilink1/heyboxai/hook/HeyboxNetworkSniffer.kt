package io.github.yilink1.heyboxai.hook

import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 通用 OkHttp 响应数据嗅探器（跨版本免疫）。
 *
 * 性能优化与安全边界：
 * - 缓存所有反射 Method 句柄，避免在宿主每条 HTTP 响应热路径上反复枚举 Class.getMethods()；
 * - 仅嗅探 GET + 2xx + JSON 响应的目标帖子/评论接口，排除点赞/分享/回复等写操作；
 * - 插件自身发起的分页/楼中楼请求通过 SnifferSuppression 跳过，避免重复回灌。
 */
object HeyboxNetworkSniffer {

    private const val TAG = "HeyboxAI_Sniffer"
    private const val MAX_PEEK_BYTES = 2L * 1024L * 1024L

    private class ResponseAccessors(
        val request: Method?,
        val code: Method?,
        val header: Method?,
        val peekBody: Method?
    )

    private class RequestAccessors(
        val url: Method?,
        val method: Method?
    )

    private val responseCache = ConcurrentHashMap<Class<*>, ResponseAccessors>()
    private val requestCache = ConcurrentHashMap<Class<*>, RequestAccessors>()
    private val bodyStringCache = ConcurrentHashMap<Class<*>, Method>()

    private val MUTATION_PATH_SEGMENTS = setOf(
        "like", "praise", "share", "report", "collect", "delete", "remove", "reply", "create", "post_comment"
    )

    fun install(module: XposedModule, classLoader: ClassLoader) {
        try {
            val realCallClass = runCatching {
                classLoader.loadClass("okhttp3.internal.connection.RealCall")
            }.getOrNull() ?: runCatching {
                classLoader.loadClass("okhttp3.RealCall")
            }.getOrNull() ?: run {
                Log.w(TAG, "未找到 okhttp3 RealCall 类")
                return
            }

            val targetMethod = findResponseMethod(realCallClass)
            if (targetMethod == null) {
                Log.w(TAG, "未在 RealCall 中找到返回 Response 的方法")
                return
            }

            module.hook(targetMethod)
                .setPriority(XposedInterface.PRIORITY_LOWEST)
                .intercept { chain ->
                    val response = chain.proceed()
                    try {
                        inspectResponse(response)
                    } catch (t: Throwable) {
                        Log.w(TAG, "嗅探 Response 异常: ${t.message}")
                    }
                    response
                }

            Log.i(TAG, "成功注入 OkHttp 网络层嗅探器: ${realCallClass.name}.${targetMethod.name}")
        } catch (e: Throwable) {
            Log.e(TAG, "安装网络嗅探器失败", e)
        }
    }

    private fun findResponseMethod(clazz: Class<*>): Method? {
        val methods = clazz.declaredMethods
        for (m in methods) {
            if (m.name.contains("getResponseWithInterceptorChain") && m.parameterCount == 0) {
                m.isAccessible = true
                return m
            }
        }
        for (m in methods) {
            if (m.name == "execute" && m.parameterCount == 0) {
                m.isAccessible = true
                Log.w(TAG, "未找到 getResponseWithInterceptorChain，降级 Hook execute()（异步请求可能无法捕获）")
                return m
            }
        }
        return null
    }

    private fun getResponseAccessors(rClass: Class<*>): ResponseAccessors =
        responseCache.computeIfAbsent(rClass) { cls ->
            val methods = cls.methods
            ResponseAccessors(
                request = methods.firstOrNull { it.name == "request" && it.parameterCount == 0 },
                code = methods.firstOrNull { it.name == "code" && it.parameterCount == 0 },
                header = methods.firstOrNull {
                    it.name == "header" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
                },
                peekBody = methods.firstOrNull {
                    it.name == "peekBody" && it.parameterCount == 1 && it.parameterTypes[0] == java.lang.Long.TYPE
                }
            )
        }

    private fun getRequestAccessors(reqClass: Class<*>): RequestAccessors =
        requestCache.computeIfAbsent(reqClass) { cls ->
            val methods = cls.methods
            RequestAccessors(
                url = methods.firstOrNull { it.name == "url" && it.parameterCount == 0 },
                method = methods.firstOrNull { it.name == "method" && it.parameterCount == 0 }
            )
        }

    internal fun isTargetUrl(urlStr: String): Boolean {
        val path = urlStr.substringBefore('?').lowercase(Locale.ROOT)
        val segments = path.split('/')
        if (segments.any { it in MUTATION_PATH_SEGMENTS }) return false
        return path.contains("api/link/post") ||
            path.contains("bbs/app/link/tree") ||
            path.contains("bbs/app/api/news") ||
            path.contains("bbs/app/link/detail") ||
            path.contains("comment/sub")
    }

    private fun inspectResponse(response: Any?) {
        if (response == null) return
        val rAcc = getResponseAccessors(response.javaClass)

        val requestObj = rAcc.request?.invoke(response) ?: return
        val reqAcc = getRequestAccessors(requestObj.javaClass)

        val httpMethod = reqAcc.method?.invoke(requestObj) as? String
        if (httpMethod != null && !httpMethod.equals("GET", ignoreCase = true)) return

        val urlStr = reqAcc.url?.invoke(requestObj)?.toString() ?: return
        if (!isTargetUrl(urlStr)) return
        if (SnifferSuppression.isUrlSuppressed(urlStr)) return

        val statusCode = rAcc.code?.invoke(response) as? Int
        if (statusCode != null && statusCode !in 200..299) return

        val contentType = rAcc.header?.invoke(response, "Content-Type") as? String
        if (!contentType.isNullOrBlank()) {
            val ctLower = contentType.lowercase(Locale.ROOT)
            val looksJson = ctLower.contains("json") || ctLower.contains("text/plain")
            if (!looksJson) return
        }

        val peekBodyMethod = rAcc.peekBody ?: return
        val peekedBody = peekBodyMethod.invoke(response, MAX_PEEK_BYTES) ?: return
        var stringMethod = bodyStringCache[peekedBody.javaClass]
        if (stringMethod == null) {
            stringMethod = peekedBody.javaClass.methods.firstOrNull { it.name == "string" && it.parameterCount == 0 }
                ?: return
            bodyStringCache[peekedBody.javaClass] = stringMethod
        }
        val jsonText = stringMethod.invoke(peekedBody) as? String
        if (!jsonText.isNullOrBlank()) {
            HeyboxDataRepository.onNetworkResponse(urlStr, jsonText)
        }
    }
}
