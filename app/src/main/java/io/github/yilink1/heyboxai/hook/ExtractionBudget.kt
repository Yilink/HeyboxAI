package io.github.yilink1.heyboxai.hook

/**
 * 纯 Kotlin 分页预算计算与完整性报告构建器（修复旧版 TOP_N 与 ALL_LOADED 虚报问题）。
 */
object ExtractionBudget {

    private const val PAGE_SIZE = 30
    private const val MAX_ALL_PAGES = 25
    private const val MAX_TOP_PAGES = 10

    data class BudgetPlan(
        val targetFloors: Int,
        val maxPages: Int,
        val paginationTimeoutMs: Long,
        val subFloorsLimit: Int,
        val enrichTimeoutMs: Long
    )

    fun plan(
        initialCount: Int,
        targetMaxFloors: Int,
        scope: SummaryScope
    ): BudgetPlan {
        return when (scope) {
            SummaryScope.MAIN_ONLY -> BudgetPlan(
                targetFloors = 0,
                maxPages = 0,
                paginationTimeoutMs = 0L,
                subFloorsLimit = 0,
                enrichTimeoutMs = 0L
            )
            SummaryScope.TOP_5, SummaryScope.TOP_10, SummaryScope.TOP_20,
            SummaryScope.TOP_50, SummaryScope.TOP_100 -> {
                // 多抓少量余量避免过滤水楼后有效条数不足，但不超过上限
                val desiredRaw = (scope.floorLimit + (scope.floorLimit / 5)).coerceAtMost(scope.floorLimit + 15)
                val needed = (desiredRaw - initialCount).coerceAtLeast(0)
                val pages = if (needed > 0) ((needed + PAGE_SIZE - 1) / PAGE_SIZE).coerceIn(1, MAX_TOP_PAGES) else 0
                val pagTimeout = (pages * 2500L + 3000L).coerceIn(4000L, 20000L)
                val enrichTimeout = (scope.floorLimit * 600L).coerceIn(8000L, 30000L)
                BudgetPlan(
                    targetFloors = desiredRaw,
                    maxPages = pages,
                    paginationTimeoutMs = pagTimeout,
                    subFloorsLimit = scope.floorLimit,
                    enrichTimeoutMs = enrichTimeout
                )
            }
            SummaryScope.ALL_LOADED -> {
                val configMaxFloors = targetMaxFloors.coerceAtLeast(PAGE_SIZE)
                val needed = (configMaxFloors - initialCount).coerceAtLeast(0)
                val pages = if (needed > 0) ((needed + PAGE_SIZE - 1) / PAGE_SIZE).coerceIn(1, MAX_ALL_PAGES) else 1
                val pagTimeout = (pages * 2500L + 4000L).coerceIn(6000L, 60000L)
                val subLimit = configMaxFloors.coerceIn(PAGE_SIZE, 300)
                BudgetPlan(
                    targetFloors = configMaxFloors,
                    maxPages = pages,
                    paginationTimeoutMs = pagTimeout,
                    subFloorsLimit = subLimit,
                    enrichTimeoutMs = pagTimeout.coerceAtLeast(20000L)
                )
            }
        }
    }
}

object CompletenessReportBuilder {

    fun build(
        scope: SummaryScope,
        paginationResult: MainCommentPaginator.PaginationResult?,
        enrichmentResult: SubCommentEnricher.EnrichmentResult?,
        finalFloorCount: Int
    ): CompletenessReport {
        if (scope == SummaryScope.MAIN_ONLY) {
            return CompletenessReport(
                isMainCommentsFull = false,
                mainPagesFetched = 0,
                mainFloorsCount = 0,
                mainTerminationReason = MainCommentPaginator.TerminationReason.INITIAL_ALL_LOADED,
                isSubCommentsFull = true,
                subFloorsEnriched = 0,
                subFloorsTargeted = 0,
                subRepliesAdded = 0,
                isOverallComplete = false,
                statusBadgeText = "[仅看主楼]",
                summaryDescription = "仅提取主楼图文，不抓取评论"
            )
        }

        val reason = paginationResult?.terminationReason
            ?: if (scope == SummaryScope.ALL_LOADED) {
                MainCommentPaginator.TerminationReason.REPO_NOT_FOUND
            } else {
                MainCommentPaginator.TerminationReason.INITIAL_ALL_LOADED
            }
        val pagesFetched = paginationResult?.pagesFetched ?: 0
        val isSubFull = enrichmentResult?.isFullyCompleted ?: true
        val subEnriched = enrichmentResult?.floorsSuccessfullyEnriched ?: 0
        val subTargeted = enrichmentResult?.floorsWithFoldedReplies ?: 0
        val subAdded = enrichmentResult?.totalRepliesAdded ?: 0

        if (scope != SummaryScope.ALL_LOADED) {
            val reachedTarget = finalFloorCount >= scope.floorLimit
            val serverExhausted = paginationResult?.isCleanCompleted == true
            val isMainSatisfied = reachedTarget || serverExhausted
            val isOverall = isMainSatisfied && isSubFull
            val desc = when {
                isOverall -> "已获取${scope.label}（共 $finalFloorCount 楼）及折叠楼中楼回复"
                !isMainSatisfied -> "当前已获取 $finalFloorCount 楼（${reason.desc}）"
                else -> "已获取${scope.label}（共 $finalFloorCount 楼），部分折叠楼中楼未完全展开"
            }
            return CompletenessReport(
                isMainCommentsFull = isMainSatisfied,
                mainPagesFetched = pagesFetched,
                mainFloorsCount = finalFloorCount,
                mainTerminationReason = reason,
                isSubCommentsFull = isSubFull,
                subFloorsEnriched = subEnriched,
                subFloorsTargeted = subTargeted,
                subRepliesAdded = subAdded,
                isOverallComplete = isOverall,
                statusBadgeText = "[${scope.label}]",
                summaryDescription = desc
            )
        }

        val isMainFull = paginationResult?.isCleanCompleted == true
        val isOverallFull = isMainFull && isSubFull

        val badge = when {
            isOverallFull -> "[全帖完整]"
            reason == MainCommentPaginator.TerminationReason.TARGET_REACHED -> "[已达设定楼层上限]"
            reason == MainCommentPaginator.TerminationReason.MAX_PAGES_REACHED -> "[部分覆盖 - 达分页上限]"
            reason == MainCommentPaginator.TerminationReason.BUDGET_TIMEOUT -> "[部分覆盖 - 分页超时]"
            reason == MainCommentPaginator.TerminationReason.CURSOR_BLANK -> "[部分覆盖 - 游标中断]"
            reason == MainCommentPaginator.TerminationReason.CURSOR_DUPLICATE -> "[部分覆盖 - 游标熔断]"
            reason == MainCommentPaginator.TerminationReason.NETWORK_ERROR -> "[部分覆盖 - 网络中断]"
            reason == MainCommentPaginator.TerminationReason.CANCELLED -> "[已取消]"
            !isMainFull -> "[部分覆盖]"
            !isSubFull -> "[部分覆盖 - 楼中楼未全展开]"
            else -> "[部分覆盖]"
        }

        val desc = when {
            isOverallFull -> "已完整覆盖全帖讨论与折叠楼中楼回复"
            reason == MainCommentPaginator.TerminationReason.TARGET_REACHED ->
                "已按设定上限获取 $finalFloorCount 楼，更多楼层未纳入分析"
            reason == MainCommentPaginator.TerminationReason.MAX_PAGES_REACHED ->
                "已补充至 $finalFloorCount 楼（达单次分页上限，尚有后续未加载楼层）"
            reason == MainCommentPaginator.TerminationReason.BUDGET_TIMEOUT ->
                "已补充至 $finalFloorCount 楼（主评论分页时间预算耗尽）"
            isMainFull && !isSubFull ->
                "主楼层已全部获取，部分折叠楼中楼因超时未完全展开"
            !isMainFull ->
                "已获取 $finalFloorCount 楼（${reason.desc}）"
            else ->
                "已获取当前可用讨论数据"
        }

        return CompletenessReport(
            isMainCommentsFull = isMainFull,
            mainPagesFetched = pagesFetched,
            mainFloorsCount = finalFloorCount,
            mainTerminationReason = reason,
            isSubCommentsFull = isSubFull,
            subFloorsEnriched = subEnriched,
            subFloorsTargeted = subTargeted,
            subRepliesAdded = subAdded,
            isOverallComplete = isOverallFull,
            statusBadgeText = badge,
            summaryDescription = desc
        )
    }
}
