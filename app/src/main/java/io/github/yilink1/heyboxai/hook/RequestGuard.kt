package io.github.yilink1.heyboxai.hook

import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 对宿主发起的批量请求做节流和熔断：
 * - 请求之间加随机间隔，避免短时间内的整齐突发；
 * - 连续失败或遇到 403/429 立即熔断，本轮不再向服务端发任何请求，不做紧循环重试。
 */
object RequestGuard {

    private val HTTP_STATUS_REGEX = Regex("""(?i)\bHTTP(?:/[\d.]+)?\s+(\d{3})\b""")
    private val CODE_GETTERS = listOf("code", "getCode", "statusCode", "getStatusCode")

    /** 尽力从异常链中取出 HTTP 状态码（Retrofit HttpException.code() / ApiException.getCode() 或 "HTTP 403" 消息） */
    fun httpCode(t: Throwable?): Int? {
        var cur = t
        var depth = 0
        while (cur != null && depth < 6) {
            for (methodName in CODE_GETTERS) {
                try {
                    val m = cur.javaClass.methods.firstOrNull {
                        it.name == methodName &&
                            it.parameterCount == 0 &&
                            (it.returnType == Int::class.javaPrimitiveType || it.returnType == Integer::class.java)
                    }
                    (m?.invoke(cur) as? Int)?.let { if (it in 100..599) return it }
                } catch (_: Throwable) {
                }
            }
            val msg = cur.message
            if (!msg.isNullOrBlank()) {
                val parsed = HTTP_STATUS_REGEX.find(msg)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (parsed != null && parsed in 100..599) return parsed
            }
            cur = cur.cause
            depth++
        }
        return null
    }

    fun isRateLimitOrBlocked(t: Throwable?): Boolean = httpCode(t).let { it == 403 || it == 429 }

    /**
     * 随机抖动休眠。返回 true 表示正常睡完，false 表示线程被中断。
     */
    fun sleepJitter(minMs: Long, maxMs: Long): Boolean {
        val lo = minMs.coerceAtLeast(0L)
        val hi = maxMs.coerceAtLeast(lo)
        val delay = if (hi == lo) {
            lo
        } else {
            val bound = if (hi == Long.MAX_VALUE) hi else hi + 1L
            ThreadLocalRandom.current().nextLong(lo, bound)
        }
        if (delay <= 0L) return !Thread.currentThread().isInterrupted
        return try {
            Thread.sleep(delay)
            true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    class Breaker(private val maxConsecutiveFailures: Int = 3) {
        private val failures = AtomicInteger(0)
        private val trippedFlag = AtomicBoolean(false)

        val tripped: Boolean get() = trippedFlag.get()

        fun onSuccess() {
            failures.set(0)
        }

        /** 返回是否已熔断 */
        fun onFailure(t: Throwable?): Boolean {
            if (isRateLimitOrBlocked(t) || failures.incrementAndGet() >= maxConsecutiveFailures) {
                trippedFlag.set(true)
            }
            return tripped
        }
    }
}
