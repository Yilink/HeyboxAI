package io.github.yilink1.heyboxai.hook

import android.app.Activity
import android.util.Log
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 折叠楼中楼受控并发补齐组件。
 *
 * 复用 [HostPostReflector] 缓存反射句柄，采用有界 LRU + TTL 缓存与弱引用 Activity 防泄漏。
 */
object SubCommentEnricher {

    private const val TAG = "HeyboxAI_Enricher"
    private const val MAX_CONCURRENCY = 4
    private const val MAX_REQUESTS_PER_RUN = 400
    private const val MAX_PAGES_PER_FLOOR = 10
    private const val MAX_CACHE_ENTRIES = 200
    private const val CACHE_TTL_MS = 5L * 60L * 1000L

    private data class CacheEntry(
        val replies: List<EnrichedReply>,
        val savedAtMs: Long
    )

    private val floorCache = BoundedLruMap<String, CacheEntry>(MAX_CACHE_ENTRIES)

    private val workerExecutor = Executors.newFixedThreadPool(MAX_CONCURRENCY) { r ->
        Thread(r, "heybox-ai-enrich").apply { isDaemon = true }
    }

    data class EnrichedReply(
        val commentId: String,
        val author: String,
        val text: String,
        val isLinkOwner: Boolean = false,
        val replyTo: String = "",
        val hasMedia: Boolean = false,
        val imageUrls: List<String> = emptyList()
    )

    data class EnrichmentResult(
        val floorsWithFoldedReplies: Int,
        val floorsSuccessfullyEnriched: Int,
        val totalRepliesAdded: Int,
        val isFullyCompleted: Boolean
    )

    private data class FloorTarget(
        val commentId: String,
        val initialReplies: List<EnrichedReply>
    )

    private data class FloorFetchOutcome(
        val replies: List<EnrichedReply>,
        val completedCleanly: Boolean,
        val hitBudgetLimit: Boolean
    )

    private fun getCachedFloor(commentId: String): List<EnrichedReply>? {
        val entry = floorCache.get(commentId) ?: return null
        if (System.currentTimeMillis() - entry.savedAtMs > CACHE_TTL_MS) {
            floorCache.remove(commentId)
            return null
        }
        return entry.replies
    }

    fun enrichFoldedSubComments(
        activity: Activity,
        mainFloors: List<Any>,
        maxFloors: Int = 20,
        timeoutMs: Long = 3500L,
        isCancelled: () -> Boolean = { false }
    ): Pair<Map<String, List<EnrichedReply>>, EnrichmentResult> {
        if (isCancelled() || Thread.currentThread().isInterrupted || activity.isFinishing || activity.isDestroyed) {
            return Pair(emptyMap(), EnrichmentResult(0, 0, 0, false))
        }
        val classLoader = activity.classLoader
        val enrichedMap = ConcurrentHashMap<String, List<EnrichedReply>>()

        val viewModel = XiaoheiheFingerprintHelper.findPostViewModel(activity)
        val repo = if (viewModel != null) XiaoheiheFingerprintHelper.findLinkPostRepository(viewModel) else null
        val subMethod = repo?.let { XiaoheiheFingerprintHelper.findSubCommentPaginateMethod(it) }

        if (repo == null || subMethod == null) {
            Log.w(TAG, "未找到宿主 Repository 或楼中楼抓取方法，跳过楼中楼补齐")
            return Pair(emptyMap(), EnrichmentResult(0, 0, 0, false))
        }

        val targetFloors = mutableListOf<FloorTarget>()
        var totalFoldedFloorsFound = 0

        for (floorObj in mainFloors) {
            val commentList = HostPostReflector.getCommentList(floorObj) ?: continue
            if (commentList.isEmpty()) continue

            val mainComment = commentList[0] ?: continue
            val commentId = HostPostReflector.getCommentId(mainComment)
            if (commentId.isBlank()) continue

            val initialReplies = mutableListOf<EnrichedReply>()
            var rawPreviewCount = 0
            for (i in 1 until commentList.size) {
                val r = commentList[i] ?: continue
                rawPreviewCount++
                val rId = HostPostReflector.getCommentId(r)
                if (rId.isBlank()) continue
                val rAuthor = HostPostReflector.getCommentAuthor(r)
                val rawText = HostPostReflector.getCommentRawText(r)
                val rText = HtmlCleaner.cleanCommentHtml(rawText)
                val rReplyTo = HostPostReflector.getCommentReplyTo(r)
                val rImages = HostPostReflector.extractCommentImageUrls(r, rawText)
                val hasMedia = rImages.isNotEmpty() || HostPostReflector.hasCommentMedia(r)
                val effectiveText = when {
                    rText.isNotBlank() -> rText
                    hasMedia -> "[含图片]"
                    else -> ""
                }
                if (effectiveText.isNotBlank()) {
                    initialReplies.add(
                        EnrichedReply(
                            commentId = rId,
                            author = rAuthor,
                            text = effectiveText,
                            isLinkOwner = HostPostReflector.isCommentLinkOwner(r),
                            replyTo = rReplyTo,
                            hasMedia = hasMedia,
                            imageUrls = rImages
                        )
                    )
                }
            }

            val declaredTotal = getFloorDeclaredReplyCount(floorObj, mainComment)
            val hasMore = isHasMoreSubComments(floorObj)
            val originalTotal = getOriginalSubCommentCnt(floorObj).coerceAtLeast(declaredTotal)

            val needsEnrichment = hasMore ||
                (originalTotal > rawPreviewCount) ||
                (originalTotal == 0 && rawPreviewCount >= 2)

            if (needsEnrichment) {
                totalFoldedFloorsFound++
                if (targetFloors.size < maxFloors) {
                    targetFloors.add(FloorTarget(commentId, initialReplies))
                } else if (initialReplies.isNotEmpty()) {
                    enrichedMap[commentId] = initialReplies
                }
            } else if (initialReplies.isNotEmpty()) {
                enrichedMap[commentId] = initialReplies
            }
        }

        if (targetFloors.isEmpty()) {
            val allCovered = totalFoldedFloorsFound == 0
            return Pair(
                HashMap(enrichedMap),
                EnrichmentResult(
                    floorsWithFoldedReplies = totalFoldedFloorsFound,
                    floorsSuccessfullyEnriched = 0,
                    totalRepliesAdded = 0,
                    isFullyCompleted = allCovered
                )
            )
        }

        Log.i(TAG, "发现 $totalFoldedFloorsFound 个折叠楼层，本轮计划补齐 ${targetFloors.size} 个...")

        val activityRef = WeakReference(activity)
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(1000L)
        val latch = CountDownLatch(targetFloors.size)
        val guard = RequestGuard.Breaker(3)
        val requestBudget = AtomicInteger(MAX_REQUESTS_PER_RUN)
        val abandoned = AtomicBoolean(false)
        val successfullyEnrichedCount = AtomicInteger(0)
        val totalAddedCount = AtomicInteger(0)
        val futures = ArrayList<Future<*>>(targetFloors.size)

        for (target in targetFloors) {
            val future = workerExecutor.submit {
                try {
                    val act = activityRef.get()
                    if (act == null || abandoned.get() || isCancelled() || guard.tripped || act.isFinishing || act.isDestroyed) {
                        enrichedMap[target.commentId] = target.initialReplies
                        return@submit
                    }

                    val cached = getCachedFloor(target.commentId)
                    if (cached != null) {
                        enrichedMap[target.commentId] = cached
                        successfullyEnrichedCount.incrementAndGet()
                        totalAddedCount.addAndGet((cached.size - target.initialReplies.size).coerceAtLeast(0))
                        return@submit
                    }

                    val outcome = fetchFloorSubCommentsWithPaging(
                        activityRef = activityRef,
                        repo = repo,
                        subMethod = subMethod,
                        classLoader = classLoader,
                        floorCommentId = target.commentId,
                        initialReplies = target.initialReplies,
                        maxPages = MAX_PAGES_PER_FLOOR,
                        deadline = deadline,
                        guard = guard,
                        requestBudget = requestBudget,
                        abandoned = abandoned,
                        isCancelled = isCancelled
                    )

                    enrichedMap[target.commentId] = outcome.replies

                    if (outcome.completedCleanly && !outcome.hitBudgetLimit && !guard.tripped && !abandoned.get() && !isCancelled()) {
                        floorCache.put(target.commentId, CacheEntry(outcome.replies, System.currentTimeMillis()))
                        successfullyEnrichedCount.incrementAndGet()
                    }
                    val added = (outcome.replies.size - target.initialReplies.size).coerceAtLeast(0)
                    totalAddedCount.addAndGet(added)
                } catch (e: Throwable) {
                    if (e is InterruptedException) {
                        Thread.currentThread().interrupt()
                    } else {
                        Log.w(TAG, "楼层 ${target.commentId} 补齐异常，降级保留初始预览: ${e.message}")
                    }
                    enrichedMap[target.commentId] = target.initialReplies
                } finally {
                    latch.countDown()
                }
            }
            futures.add(future)
        }

        val remainingAwait = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
        val completedInTime = try {
            latch.await(remainingAwait, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            abandoned.set(true)
            Thread.currentThread().interrupt()
            false
        }
        if (!completedInTime || isCancelled()) {
            abandoned.set(true)
            futures.forEach { it.cancel(true) }
        }
        if (guard.tripped) {
            Log.w(TAG, "楼中楼补齐触发熔断，剩余楼层保留预览")
        }

        val enrichedSnapshot = HashMap<String, List<EnrichedReply>>(enrichedMap.size)
        for ((k, v) in enrichedMap) {
            enrichedSnapshot[k] = v
        }
        val finalSuccess = successfullyEnrichedCount.get()
        val finalAdded = totalAddedCount.get()
        val isFullyCompleted = completedInTime &&
            !abandoned.get() &&
            !isCancelled() &&
            !guard.tripped &&
            (totalFoldedFloorsFound == targetFloors.size) &&
            (finalSuccess == targetFloors.size)

        Log.i(TAG, "楼中楼补齐结束: 完成=$finalSuccess/$totalFoldedFloorsFound, 新增=$finalAdded, 全量=$isFullyCompleted")

        return Pair(
            enrichedSnapshot,
            EnrichmentResult(
                floorsWithFoldedReplies = totalFoldedFloorsFound,
                floorsSuccessfullyEnriched = finalSuccess,
                totalRepliesAdded = finalAdded,
                isFullyCompleted = isFullyCompleted
            )
        )
    }

    private fun fetchFloorSubCommentsWithPaging(
        activityRef: WeakReference<Activity>,
        repo: Any,
        subMethod: Method,
        classLoader: ClassLoader,
        floorCommentId: String,
        initialReplies: List<EnrichedReply>,
        maxPages: Int,
        deadline: Long,
        guard: RequestGuard.Breaker,
        requestBudget: AtomicInteger,
        abandoned: AtomicBoolean,
        isCancelled: () -> Boolean
    ): FloorFetchOutcome {
        val replyMap = LinkedHashMap<String, EnrichedReply>(initialReplies.size + 16)
        for (r in initialReplies) {
            replyMap[r.commentId] = r
        }

        val visitedCursors = HashSet<String>()
        var cursor = ""
        var page = 1
        var completedCleanly = false
        var hitBudgetLimit = false

        while (page <= maxPages) {
            val act = activityRef.get()
            if (act == null || guard.tripped || abandoned.get() || isCancelled() || act.isFinishing || act.isDestroyed || Thread.currentThread().isInterrupted) {
                break
            }
            val remainingMs = deadline - System.currentTimeMillis()
            if (remainingMs <= 300L) break
            if (requestBudget.decrementAndGet() < 0) {
                hitBudgetLimit = true
                Log.w(TAG, "本轮请求总数已达安全上限，停止继续补齐")
                break
            }

            if (!RequestGuard.sleepJitter(80L, 200L)) break
            val actAfterSleep = activityRef.get()
            if (actAfterSleep == null || guard.tripped || abandoned.get() || isCancelled() || actAfterSleep.isFinishing || actAfterSleep.isDestroyed) {
                break
            }

            val singleTimeout = (deadline - System.currentTimeMillis()).coerceIn(500L, 5000L)
            var failure: Throwable? = null
            val subCommentsObj = try {
                SnifferSuppression.withSubCommentSuppressed(floorCommentId) {
                    SuspendBridge.invokeSuspend(
                        target = repo,
                        method = subMethod,
                        args = arrayOf(floorCommentId, cursor, "", "0"),
                        classLoader = classLoader,
                        timeoutMs = singleTimeout
                    )
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (t: Throwable) {
                failure = t
                null
            }
            if (abandoned.get() || isCancelled() || Thread.currentThread().isInterrupted) {
                break
            }
            if (subCommentsObj == null) {
                guard.onFailure(failure)
                break
            }
            guard.onSuccess()

            val hasMore = HostPostReflector.invokeZeroArg(subCommentsObj, "getHas_more")?.toString().orEmpty()
            val nextLastVal = HostPostReflector.invokeZeroArg(subCommentsObj, "getLastval")?.toString()?.trim().orEmpty()
            val list = HostPostReflector.invokeZeroArg(subCommentsObj, "getComments") as? List<*> ?: emptyList<Any>()
            val isHasMoreTrue = hasMore == "1" || hasMore.equals("true", ignoreCase = true)

            if (list.isEmpty()) {
                // 仅当翻过至少一页且服务端明确无更多时视为正常结束，避免首屏字段改名/异常空包污染缓存
                completedCleanly = !isHasMoreTrue && (page > 1 || initialReplies.isEmpty())
                break
            }

            for (item in list) {
                if (item == null) continue
                val rId = HostPostReflector.getCommentId(item)
                if (rId.isBlank()) continue
                val rAuthor = HostPostReflector.getCommentAuthor(item)
                val rawText = HostPostReflector.getCommentRawText(item)
                val cleanedText = HtmlCleaner.cleanCommentHtml(rawText)
                val rImages = HostPostReflector.extractCommentImageUrls(item, rawText)
                val hasMedia = rImages.isNotEmpty() || HostPostReflector.hasCommentMedia(item)
                val rText = when {
                    cleanedText.isNotBlank() -> cleanedText
                    hasMedia -> "[含图片]"
                    else -> ""
                }
                if (rText.isBlank()) continue
                val rReplyTo = HostPostReflector.getCommentReplyTo(item)
                replyMap[rId] = EnrichedReply(
                    commentId = rId,
                    author = rAuthor,
                    text = rText,
                    isLinkOwner = HostPostReflector.isCommentLinkOwner(item),
                    replyTo = rReplyTo,
                    hasMedia = hasMedia,
                    imageUrls = rImages
                )
            }

            if (!isHasMoreTrue) {
                completedCleanly = true
                break
            }
            if (nextLastVal.isBlank() || nextLastVal == cursor || !visitedCursors.add(nextLastVal)) {
                break
            }
            cursor = nextLastVal
            page++
        }

        return FloorFetchOutcome(
            replies = replyMap.values.toList(),
            completedCleanly = completedCleanly,
            hitBudgetLimit = hitBudgetLimit
        )
    }

    private fun isHasMoreSubComments(commentsObj: Any): Boolean =
        HostPostReflector.invokeZeroArg(commentsObj, "isHasMoreSubComments") as? Boolean ?: false

    private fun getOriginalSubCommentCnt(commentsObj: Any): Int =
        HostPostReflector.invokeZeroArg(commentsObj, "getOriginalSubCommentCnt") as? Int ?: 0

    private fun getFloorDeclaredReplyCount(commentsObj: Any, mainComment: Any?): Int {
        for (m in commentsObj.javaClass.methods) {
            val name = m.name.lowercase(Locale.ROOT)
            if (m.parameterCount == 0 && (name.contains("replycnt") || name.contains("replycount") || name.contains("subcommentcnt") || name.contains("subcommentcount") || name.contains("totalsub"))) {
                val res = runCatching { m.invoke(commentsObj) }.getOrNull()
                if (res is Number && res.toInt() > 0) return res.toInt()
            }
        }
        if (mainComment != null) {
            for (m in mainComment.javaClass.methods) {
                val name = m.name.lowercase(Locale.ROOT)
                if (m.parameterCount == 0 && (name.contains("replynum") || name.contains("replycount") || name.contains("subcommentcount") || name.contains("subcommentnum") || name.contains("replycnt") || name.contains("commentcount"))) {
                    val res = runCatching { m.invoke(mainComment) }.getOrNull()
                    if (res is Number && res.toInt() > 0) return res.toInt()
                }
            }
        }
        return 0
    }
}
