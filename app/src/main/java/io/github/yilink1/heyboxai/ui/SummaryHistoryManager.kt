package io.github.yilink1.heyboxai.ui

import android.content.Context
import android.util.Log
import io.github.yilink1.heyboxai.ai.AiClient
import io.github.yilink1.heyboxai.config.AiConfig
import io.github.yilink1.heyboxai.hook.ExtractedData
import io.github.yilink1.heyboxai.hook.SummaryScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 本地总结历史持久化管理器（Android 进程门面）。
 *
 * 所有磁盘读写统一经由单线程守护执行器 + 代际号（epoch）串行保护，
 * 消除「保存排队中遇清空/删除导致旧历史复活」及主线程 IO 阻塞。
 */
object SummaryHistoryManager {

    private const val TAG = "HeyboxAI_History"
    private const val DIR_NAME = "heybox_ai_history"
    private const val MAX_EPOCH_ENTRIES = 512

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "heybox-ai-history").apply { isDaemon = true }
    }
    private val ioDispatcher = ioExecutor.asCoroutineDispatcher()

    private val globalClearEpoch = AtomicLong(0L)
    private val linkDeleteEpochs = ConcurrentHashMap<String, AtomicLong>()

    private fun linkEpochFor(linkId: String): AtomicLong {
        if (linkDeleteEpochs.size > MAX_EPOCH_ENTRIES) {
            linkDeleteEpochs.clear()
        }
        return linkDeleteEpochs.computeIfAbsent(linkId) { AtomicLong(0L) }
    }

    data class CachedHistory(
        val linkId: String,
        val title: String,
        val scope: SummaryScope,
        val displayText: String,
        val timestamp: Long,
        val messages: List<AiClient.Message>,
        val messageReasonings: List<String> = emptyList()
    )

    private fun store(context: Context): FileHistoryStore {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        return FileHistoryStore(dir)
    }

    private fun FileHistoryStore.Record.toCachedHistory(
        fallbackScope: SummaryScope = SummaryScope.ALL_LOADED
    ): CachedHistory {
        val parsedScope = runCatching {
            SummaryScope.valueOf(scopeName)
        }.getOrDefault(fallbackScope)
        return CachedHistory(
            linkId = linkId,
            title = title,
            scope = parsedScope,
            displayText = displayText,
            timestamp = timestamp,
            messages = messages,
            messageReasonings = messageReasonings
        )
    }

    /**
     * 串行排队在历史专属 IO 执行器上读取，确保排在先前的 delete/clear 之后执行。
     */
    suspend fun loadHistorySuspend(
        context: Context,
        linkId: String,
        scope: SummaryScope
    ): CachedHistory? = withContext(ioDispatcher) {
        if (linkId.isBlank()) return@withContext null
        try {
            store(context).load(linkId, scope.name)?.toCachedHistory(scope)
        } catch (e: Throwable) {
            Log.w(TAG, "读取历史缓存异常: ${e.message}")
            null
        }
    }

    suspend fun listAllHistorySuspend(context: Context): List<CachedHistory> =
        withContext(ioDispatcher) {
            try {
                store(context).listAll().map { it.toCachedHistory() }
            } catch (e: Throwable) {
                Log.w(TAG, "列举历史缓存异常: ${e.message}")
                emptyList()
            }
        }

    suspend fun getHistoryStatsSuspend(context: Context): Pair<Int, Long> =
        withContext(ioDispatcher) {
            try {
                store(context).getStats()
            } catch (_: Throwable) {
                Pair(0, 0L)
            }
        }

    fun formatSize(bytes: Long): String = RelativeTimeFormatter.formatSize(bytes)

    fun saveHistoryAsync(
        context: Context,
        linkId: String,
        data: ExtractedData,
        scope: SummaryScope,
        displayText: String,
        messages: List<AiClient.Message>,
        messageReasonings: List<String> = emptyList()
    ) {
        if (linkId.isBlank() || messages.isEmpty()) return
        val appCtx = context.applicationContext
        val messagesSnapshot = messages.toList()
        val reasoningsSnapshot = messageReasonings.toList()
        val maxFiles = AiConfig.getMaxHistoryCount(appCtx)
        val title = data.title

        val capturedClearEpoch = globalClearEpoch.get()
        val capturedLinkEpoch = linkEpochFor(linkId).get()

        ioExecutor.execute {
            try {
                if (globalClearEpoch.get() != capturedClearEpoch ||
                    linkEpochFor(linkId).get() != capturedLinkEpoch
                ) {
                    return@execute
                }
                val saved = store(appCtx).save(
                    linkId = linkId,
                    title = title,
                    scopeName = scope.name,
                    displayText = displayText,
                    messages = messagesSnapshot,
                    messageReasonings = reasoningsSnapshot,
                    maxFiles = maxFiles
                )
                if (saved) {
                    Log.i(TAG, "帖子 [$linkId] 总结历史已安全保存至本地")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "保存历史缓存异常: ${e.message}")
            }
        }
    }

    fun deleteHistory(context: Context, linkId: String) {
        if (linkId.isBlank()) return
        linkEpochFor(linkId).incrementAndGet()
        val appCtx = context.applicationContext
        ioExecutor.execute {
            deleteHistoryInternal(appCtx, linkId)
        }
    }

    suspend fun deleteHistorySuspend(context: Context, linkId: String): Boolean {
        if (linkId.isBlank()) return false
        linkEpochFor(linkId).incrementAndGet()
        val appCtx = context.applicationContext
        return withContext(ioDispatcher) { deleteHistoryInternal(appCtx, linkId) }
    }

    private fun deleteHistoryInternal(context: Context, linkId: String): Boolean {
        return try {
            val deleted = store(context).delete(linkId)
            if (deleted) Log.i(TAG, "已清除帖子 [$linkId] 的本地历史记录")
            deleted
        } catch (e: Throwable) {
            Log.w(TAG, "删除历史缓存异常: ${e.message}")
            false
        }
    }

    suspend fun clearAllHistorySuspend(context: Context): Int {
        globalClearEpoch.incrementAndGet()
        linkDeleteEpochs.clear()
        val appCtx = context.applicationContext
        return withContext(ioDispatcher) {
            try {
                val count = store(appCtx).clearAll()
                Log.i(TAG, "已清空全部本地历史记录: $count 条")
                count
            } catch (e: Throwable) {
                Log.w(TAG, "清空历史缓存异常: ${e.message}")
                0
            }
        }
    }

    suspend fun trimToLimitSuspend(context: Context, limit: Int) {
        val appCtx = context.applicationContext
        withContext(ioDispatcher) {
            try {
                store(appCtx).trimOldHistory(limit)
            } catch (e: Throwable) {
                Log.w(TAG, "裁切历史记录异常: ${e.message}")
            }
        }
    }

    fun formatRelativeTime(timestamp: Long): String =
        RelativeTimeFormatter.format(timestamp)
}
