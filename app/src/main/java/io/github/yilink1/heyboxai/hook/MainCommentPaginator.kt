package io.github.yilink1.heyboxai.hook

import android.app.Activity
import android.util.Log
import java.lang.reflect.Method

/**
 * 主评论静默串行分页加载器。
 *
 * 核心保证：
 * 1. 严格串行分页，使用 SnifferSuppression 隔离插件自身请求，防止污染排序缓存；
 * 2. 跟随宿主当前的 sort_filter 与 owner_only 参数；
 * 3. 每轮翻页前检查预算、Activity 存活状态与线程中断，避免退出后空跑；
 * 4. 空白游标 / 重复游标 / 空响应 / 403/429 均即时安全熔断。
 */
object MainCommentPaginator {

    private const val TAG = "HeyboxAI_MainPaginator"
    private const val PAGE_SIZE = 30

    enum class TerminationReason(val desc: String) {
        CLEAN_NO_MORE("服务端明确无更多主评论"),
        INITIAL_ALL_LOADED("初始数据即已包含全量主评论"),
        MAX_PAGES_REACHED("已达到预设最大分页深度"),
        TARGET_REACHED("已达到设定的抓取楼层上限"),
        BUDGET_TIMEOUT("分页总时间预算耗尽"),
        EMPTY_RESPONSE("服务端返回评论列表为空"),
        CURSOR_BLANK("服务端未返回有效后续游标"),
        CURSOR_DUPLICATE("检测到重复游标，触发安全熔断"),
        NETWORK_ERROR("网络请求或反序列化异常"),
        REPO_NOT_FOUND("未找到宿主数据仓库或分页方法"),
        CANCELLED("宿主页面已关闭或任务已取消")
    }

    data class PaginationResult(
        val mergedComments: List<Any>,
        val pagesFetched: Int,
        val newFloorsAdded: Int,
        val isCleanCompleted: Boolean,
        val terminationReason: TerminationReason,
        val totalCostMs: Long
    )

    fun paginateMainComments(
        activity: Activity,
        linkPostModel: Any?,
        initialComments: List<Any>,
        targetFloors: Int = 100,
        maxPages: Int = 6,
        totalTimeoutMs: Long = 6500L,
        isCancelled: () -> Boolean = { false }
    ): PaginationResult {
        val startTime = System.currentTimeMillis()
        val deadline = startTime + totalTimeoutMs

        // 1. 初始化有序去重映射（缺少 commentId 的楼层用占位键保留，绝不静默丢失）
        val commentMap = LinkedHashMap<String, Any>(initialComments.size + 32)
        for ((idx, item) in initialComments.withIndex()) {
            val id = HostPostReflector.getCommentId(item).ifBlank { "__initial_$idx" }
            commentMap[id] = item
        }
        val initialCount = commentMap.size

        if (activity.isFinishing || activity.isDestroyed || isCancelled() || Thread.currentThread().isInterrupted) {
            return PaginationResult(
                mergedComments = commentMap.values.toList(),
                pagesFetched = 0,
                newFloorsAdded = 0,
                isCleanCompleted = false,
                terminationReason = TerminationReason.CANCELLED,
                totalCostMs = System.currentTimeMillis() - startTime
            )
        }

        if (maxPages <= 0) {
            return PaginationResult(
                mergedComments = commentMap.values.toList(),
                pagesFetched = 0,
                newFloorsAdded = 0,
                isCleanCompleted = false,
                terminationReason = TerminationReason.TARGET_REACHED,
                totalCostMs = System.currentTimeMillis() - startTime
            )
        }

        // 2. 检查初始模型状态
        val viewModel = XiaoheiheFingerprintHelper.findPostViewModel(activity)
        if (viewModel == null || linkPostModel == null) {
            Log.w(TAG, "ViewModel 或 PostModel 为空，跳过主评论分页")
            return PaginationResult(
                mergedComments = commentMap.values.toList(),
                pagesFetched = 0,
                newFloorsAdded = 0,
                isCleanCompleted = false,
                terminationReason = TerminationReason.REPO_NOT_FOUND,
                totalCostMs = System.currentTimeMillis() - startTime
            )
        }

        val linkId = XiaoheiheFingerprintHelper.extractLinkId(activity, viewModel, linkPostModel)
        if (linkId.isBlank()) {
            Log.w(TAG, "未能提取目标帖子 link_id，跳过主评论分页")
            return PaginationResult(
                mergedComments = commentMap.values.toList(),
                pagesFetched = 0,
                newFloorsAdded = 0,
                isCleanCompleted = false,
                terminationReason = TerminationReason.REPO_NOT_FOUND,
                totalCostMs = System.currentTimeMillis() - startTime
            )
        }

        // 3. 检查分页状态
        val commentSection = HostPostReflector.getFieldOrMethod(linkPostModel, "getCommentSection")
        val commentConfig = if (commentSection != null) HostPostReflector.getFieldOrMethod(commentSection, "getCommentConfig") else null

        val initialHasMore = if (commentConfig != null) {
            HostPostReflector.getFieldOrMethod(commentConfig, "getHasMoreFloors") as? Boolean ?: false
        } else {
            false
        }
        val initialLastVal = if (commentConfig != null) {
            HostPostReflector.getFieldOrMethod(commentConfig, "getLastReqPageVal")?.toString()?.trim().orEmpty()
        } else {
            ""
        }

        if (!initialHasMore) {
            Log.i(TAG, "帖子 [$linkId] 初始 hasMoreFloors == false，无后续主评论")
            return PaginationResult(
                mergedComments = commentMap.values.toList(),
                pagesFetched = 0,
                newFloorsAdded = 0,
                isCleanCompleted = true,
                terminationReason = TerminationReason.INITIAL_ALL_LOADED,
                totalCostMs = System.currentTimeMillis() - startTime
            )
        }

        if (initialCount >= targetFloors) {
            return PaginationResult(
                mergedComments = commentMap.values.toList(),
                pagesFetched = 0,
                newFloorsAdded = 0,
                isCleanCompleted = false,
                terminationReason = TerminationReason.TARGET_REACHED,
                totalCostMs = System.currentTimeMillis() - startTime
            )
        }

        if (initialLastVal.isBlank()) {
            Log.w(TAG, "帖子 [$linkId] hasMoreFloors 为 true 但 lastReqPageVal 为空，触发熔断")
            return PaginationResult(
                mergedComments = commentMap.values.toList(),
                pagesFetched = 0,
                newFloorsAdded = 0,
                isCleanCompleted = false,
                terminationReason = TerminationReason.CURSOR_BLANK,
                totalCostMs = System.currentTimeMillis() - startTime
            )
        }

        // 4. 定位 LinkPostRepository 与分页方法
        val repo = XiaoheiheFingerprintHelper.findLinkPostRepository(viewModel)
        val paginateMethod = repo?.let { XiaoheiheFingerprintHelper.findMainCommentPaginateMethod(it) }

        if (repo == null || paginateMethod == null) {
            if (repo != null) {
                val sigs = repo.javaClass.methods
                    .filter { it.parameterCount in 10..14 }
                    .joinToString("; ") { m -> "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})" }
                Log.w(TAG, "未匹配到主评论分页方法，repo=${repo.javaClass.name} 候选: $sigs")
            } else {
                Log.w(TAG, "未能找到 LinkPostRepository")
            }
            return PaginationResult(
                mergedComments = commentMap.values.toList(),
                pagesFetched = 0,
                newFloorsAdded = 0,
                isCleanCompleted = false,
                terminationReason = TerminationReason.REPO_NOT_FOUND,
                totalCostMs = System.currentTimeMillis() - startTime
            )
        }

        // 5. 串行分页循环（根据当前已加载楼层估算起始页码，避免已下滑多页后仍从 page=2 起算）
        val classLoader = activity.classLoader
        val visitedCursors = HashSet<String>()
        visitedCursors.add(initialLastVal)

        val startPageIndex = ((initialCount + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1) + 1
        var currentCursor = initialLastVal
        var pagesFetched = 0
        var terminationReason = TerminationReason.MAX_PAGES_REACHED
        var cleanCompleted = false

        val sortFilter = HeyboxDataRepository.getSortFilter(linkId)
        val ownerOnly = HeyboxDataRepository.getOwnerOnly(linkId)
        Log.i(TAG, "开始静默分页: linkId=$linkId, 预算=${totalTimeoutMs}ms, 初始=$initialCount, startPage=$startPageIndex, sort=$sortFilter, ownerOnly=$ownerOnly")

        for (step in 0 until maxPages) {
            if (activity.isFinishing || activity.isDestroyed || isCancelled() || Thread.currentThread().isInterrupted) {
                terminationReason = TerminationReason.CANCELLED
                break
            }

            val remainingBudget = deadline - System.currentTimeMillis()
            if (remainingBudget <= 400L) {
                Log.w(TAG, "分页前剩余预算不足 (${remainingBudget}ms <= 400ms)，触发预算熔断")
                terminationReason = TerminationReason.BUDGET_TIMEOUT
                break
            }

            val pageIndex = startPageIndex + step
            val singleRequestTimeout = remainingBudget.coerceAtMost(8000L)

            val args = arrayOf<Any?>(
                linkId,                     // 0: link_id
                pageIndex.toString(),       // 1: page
                currentCursor,              // 2: last_val
                emptyMap<String, String>(), // 3: extra map
                "",                         // 4: h_src
                sortFilter,                 // 5: sort_filter
                ownerOnly,                  // 6: owner_only
                "0",                        // 7: hide_cy
                "0",                        // 8: check_commented
                "0",                        // 9: is_first
                PAGE_SIZE.toString()        // 10: limit
            )

            var resultModel: Any? = null
            var requestError: Throwable? = null
            val pageFetchStart = System.currentTimeMillis()

            try {
                resultModel = invokePaginateSuppressed(repo, paginateMethod, args, classLoader, singleRequestTimeout)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                terminationReason = TerminationReason.CANCELLED
                break
            } catch (t: Throwable) {
                requestError = t
            }

            if (isCancelled() || Thread.currentThread().isInterrupted) {
                terminationReason = TerminationReason.CANCELLED
                break
            }

            // 偶发失败重试一次：先检查预算与取消状态，再抖动休眠；403/429 不重试直接熔断
            if ((requestError != null || resultModel == null) && !RequestGuard.isRateLimitOrBlocked(requestError)) {
                val budgetBeforeRetry = deadline - System.currentTimeMillis()
                if (budgetBeforeRetry > 2000L && !activity.isFinishing && !activity.isDestroyed && !isCancelled() && !Thread.currentThread().isInterrupted) {
                    if (RequestGuard.sleepJitter(400L, 800L)) {
                        val retryBudget = deadline - System.currentTimeMillis()
                        if (retryBudget > 1200L && !activity.isFinishing && !activity.isDestroyed && !isCancelled() && !Thread.currentThread().isInterrupted) {
                            try {
                                requestError = null
                                resultModel = invokePaginateSuppressed(
                                    repo,
                                    paginateMethod,
                                    args,
                                    classLoader,
                                    retryBudget.coerceAtMost(8000L)
                                )
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                terminationReason = TerminationReason.CANCELLED
                                break
                            } catch (t: Throwable) {
                                requestError = t
                            }
                        } else if (isCancelled() || Thread.currentThread().isInterrupted) {
                            terminationReason = TerminationReason.CANCELLED
                            break
                        }
                    } else {
                        terminationReason = TerminationReason.CANCELLED
                        break
                    }
                }
            }

            if (isCancelled() || Thread.currentThread().isInterrupted) {
                terminationReason = TerminationReason.CANCELLED
                break
            }

            val pageCost = System.currentTimeMillis() - pageFetchStart
            if (requestError != null || resultModel == null) {
                Log.w(TAG, "第 $pageIndex 页网络请求失败 (耗时 ${pageCost}ms): ${requestError?.message}")
                terminationReason = TerminationReason.NETWORK_ERROR
                break
            }

            pagesFetched++

            val pSection = HostPostReflector.getFieldOrMethod(resultModel, "getCommentSection")
            val pConfig = if (pSection != null) HostPostReflector.getFieldOrMethod(pSection, "getCommentConfig") else null
            val nextHasMore = if (pConfig != null) {
                HostPostReflector.getFieldOrMethod(pConfig, "getHasMoreFloors") as? Boolean ?: false
            } else {
                false
            }
            val nextCursor = if (pConfig != null) {
                HostPostReflector.getFieldOrMethod(pConfig, "getLastReqPageVal")?.toString()?.trim().orEmpty()
            } else {
                ""
            }
            val pageComments = if (pSection != null) {
                HostPostReflector.getFieldOrMethod(pSection, "getPostComments") as? List<*> ?: emptyList<Any>()
            } else {
                emptyList<Any>()
            }

            if (pageComments.isEmpty()) {
                if (!nextHasMore) {
                    Log.i(TAG, "第 $pageIndex 页为空且 hasMore=false，主评论已全部拉完")
                    terminationReason = TerminationReason.CLEAN_NO_MORE
                    cleanCompleted = true
                } else {
                    Log.i(TAG, "第 $pageIndex 页返回空列表，停止后续分页")
                    terminationReason = TerminationReason.EMPTY_RESPONSE
                }
                break
            }

            var newlyAddedThisPage = 0
            for ((idx, c) in pageComments.withIndex()) {
                if (c != null) {
                    val cId = HostPostReflector.getCommentId(c).ifBlank { "__p${pageIndex}_$idx" }
                    if (!commentMap.containsKey(cId)) {
                        commentMap[cId] = c
                        newlyAddedThisPage++
                    }
                }
            }

            Log.i(TAG, "第 $pageIndex 页获取成功: ${pageCost}ms, 返回=${pageComments.size}, 新增=$newlyAddedThisPage, 累计=${commentMap.size}/$targetFloors, hasMore=$nextHasMore")

            if (commentMap.size >= targetFloors) {
                terminationReason = if (nextHasMore) TerminationReason.TARGET_REACHED else TerminationReason.CLEAN_NO_MORE
                cleanCompleted = !nextHasMore
                break
            }

            if (!nextHasMore) {
                terminationReason = TerminationReason.CLEAN_NO_MORE
                cleanCompleted = true
                break
            }

            if (nextCursor.isBlank()) {
                Log.w(TAG, "第 $pageIndex 页返回 hasMore=true 但 nextCursor 为空，触发安全熔断")
                terminationReason = TerminationReason.CURSOR_BLANK
                break
            }

            if (!visitedCursors.add(nextCursor)) {
                Log.w(TAG, "第 $pageIndex 页返回重复游标 [$nextCursor]，触发死循环熔断")
                terminationReason = TerminationReason.CURSOR_DUPLICATE
                break
            }

            currentCursor = nextCursor
        }

        val totalCost = System.currentTimeMillis() - startTime
        val totalNewAdded = (commentMap.size - initialCount).coerceAtLeast(0)
        Log.i(TAG, "主评论分页结束: ${totalCost}ms, 翻页=$pagesFetched, 新增=$totalNewAdded, 总数=${commentMap.size}, 状态=${terminationReason.desc}")

        return PaginationResult(
            mergedComments = commentMap.values.toList(),
            pagesFetched = pagesFetched,
            newFloorsAdded = totalNewAdded,
            isCleanCompleted = cleanCompleted,
            terminationReason = terminationReason,
            totalCostMs = totalCost
        )
    }

    private fun invokePaginateSuppressed(
        repo: Any,
        method: Method,
        args: Array<Any?>,
        classLoader: ClassLoader,
        timeoutMs: Long
    ): Any? {
        val linkId = args.getOrNull(0) as? String ?: ""
        val page = args.getOrNull(1) as? String ?: ""
        val cursor = args.getOrNull(2) as? String ?: ""
        return SnifferSuppression.withMainPageSuppressed(linkId, page, cursor) {
            SuspendBridge.invokeSuspend(
                target = repo,
                method = method,
                args = args,
                classLoader = classLoader,
                timeoutMs = timeoutMs
            )
        }
    }
}
