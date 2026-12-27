package io.github.yilink1.heyboxai.hook

import android.os.Looper
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * 跨 ClassLoader 挂起函数反射调用桥接器。
 *
 * 缓存宿主 EmptyCoroutineContext 与 COROUTINE_SUSPENDED 句柄，统一处理主线程保护、
 * 跨 ClassLoader CoroutineContext 构造、InvocationTargetException 拆包与超时控制。
 */
object SuspendBridge {

    private const val TAG = "HeyboxAI_SuspendBridge"
    private val emptyContextCache = WeakHashMap<ClassLoader, Any>()
    private val suspendedTokenCache = WeakHashMap<ClassLoader, Any>()
    private val cacheLock = Any()

    fun invokeSuspend(
        target: Any,
        method: Method,
        args: Array<Any?>,
        classLoader: ClassLoader,
        timeoutMs: Long
    ): Any? {
        val isMainThread = runCatching { Looper.myLooper() == Looper.getMainLooper() }.getOrDefault(false)
        check(!isMainThread) { "禁止在主线程阻塞调用挂起函数 ${method.name}" }

        val paramTypes = method.parameterTypes
        val lastParamIdx = paramTypes.size - 1
        require(lastParamIdx >= 0) { "方法 ${method.name} 没有参数" }
        require(args.size == lastParamIdx) {
            "方法 ${method.name} 入参数量不匹配: expected=$lastParamIdx, actual=${args.size}"
        }

        val continuationClass = paramTypes[lastParamIdx]
        require(continuationClass.isInterface) {
            "方法 ${method.name} 末尾参数 ${continuationClass.name} 不是接口，无法代理 Continuation"
        }

        val coroutineContext = resolveHostEmptyCoroutineContext(classLoader, continuationClass)

        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Any?>()
        val errorRef = AtomicReference<Throwable?>()

        val proxyContinuation = Proxy.newProxyInstance(
            classLoader,
            arrayOf(continuationClass)
        ) { proxy, proxyMethod, methodArgs ->
            when (proxyMethod.name) {
                "getContext" -> coroutineContext
                "resumeWith" -> {
                    val resultObj = methodArgs?.getOrNull(0)
                    try {
                        val failureEx = extractKotlinResultFailure(resultObj)
                        if (failureEx != null) {
                            errorRef.set(failureEx)
                        } else {
                            resultRef.set(resultObj)
                        }
                    } catch (t: Throwable) {
                        errorRef.set(t)
                    } finally {
                        latch.countDown()
                    }
                    null
                }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === methodArgs?.getOrNull(0)
                "toString" -> "ProxyContinuation@${Integer.toHexString(System.identityHashCode(proxy))}"
                else -> null
            }
        }

        val fullArgs = Array(args.size + 1) { i ->
            if (i < args.size) args[i] else proxyContinuation
        }

        if (!method.isAccessible) {
            method.isAccessible = true
        }

        val invokeReturn = try {
            method.invoke(target, *fullArgs)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }

        if (!isCoroutineSuspended(invokeReturn, classLoader)) {
            return invokeReturn
        }

        val completed = latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        if (!completed) {
            throw TimeoutException("挂起函数 ${method.name} 调用超时 (${timeoutMs}ms)")
        }

        errorRef.get()?.let { throw it }
        return resultRef.get()
    }

    /**
     * 从宿主 ClassLoader 获取 EmptyCoroutineContext；失败时从 continuation.getContext() 返回类型构造动态代理，
     * 抗 Kotlin stdlib 重定位/混淆且绝不混入模块自身的 EmptyCoroutineContext。
     */
    private fun resolveHostEmptyCoroutineContext(
        classLoader: ClassLoader,
        continuationClass: Class<*>
    ): Any {
        synchronized(cacheLock) {
            emptyContextCache[classLoader]?.let { return it }
        }

        val resolved = runCatching {
            val emptyCtxClass = classLoader.loadClass("kotlin.coroutines.EmptyCoroutineContext")
            emptyCtxClass.getField("INSTANCE").get(null)
        }.getOrNull() ?: run {
            val contextClass = runCatching {
                continuationClass.getMethod("getContext").returnType
            }.getOrNull()?.takeIf { it.isInterface }
                ?: classLoader.loadClass("kotlin.coroutines.CoroutineContext")
            Proxy.newProxyInstance(classLoader, arrayOf(contextClass)) { proxy, ctxMethod, ctxArgs ->
                when (ctxMethod.name) {
                    "get" -> null
                    "fold" -> ctxArgs?.getOrNull(0)
                    "plus" -> ctxArgs?.getOrNull(0) ?: proxy
                    "minusKey" -> proxy
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === ctxArgs?.getOrNull(0)
                    "toString" -> "ProxyEmptyCoroutineContext"
                    else -> null
                }
            }
        }

        synchronized(cacheLock) {
            emptyContextCache[classLoader] = resolved
        }
        return resolved
    }

    private fun isCoroutineSuspended(value: Any?, classLoader: ClassLoader): Boolean {
        if (value == null) return false
        val hostToken = synchronized(cacheLock) {
            suspendedTokenCache[classLoader] ?: runCatching {
                val intrinsics = classLoader.loadClass("kotlin.coroutines.intrinsics.IntrinsicsKt")
                intrinsics.getMethod("getCOROUTINE_SUSPENDED").invoke(null)
            }.getOrNull()?.also { suspendedTokenCache[classLoader] = it }
        }
        if (hostToken != null && value === hostToken) return true
        return (value as? Enum<*>)?.name == "COROUTINE_SUSPENDED"
    }

    private fun extractKotlinResultFailure(resultObj: Any?): Throwable? {
        if (resultObj == null) return null
        val clazz = resultObj.javaClass
        val name = clazz.name
        val looksLikeFailure = name == "kotlin.Result\$Failure" ||
            (name.startsWith("kotlin.Result") && name.endsWith("\$Failure")) ||
            (clazz.declaredFields.size == 1 &&
                Throwable::class.java.isAssignableFrom(clazz.declaredFields[0].type))
        if (!looksLikeFailure) return null

        val exceptionField = clazz.declaredFields.firstOrNull {
            Throwable::class.java.isAssignableFrom(it.type)
        }
        exceptionField?.isAccessible = true
        return exceptionField?.get(resultObj) as? Throwable
            ?: RuntimeException("Kotlin Result.Failure: $resultObj")
    }
}
