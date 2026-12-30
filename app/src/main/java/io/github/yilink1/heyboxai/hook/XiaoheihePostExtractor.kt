package io.github.yilink1.heyboxai.hook

import android.app.Activity
import android.util.Log
import io.github.yilink1.heyboxai.config.AiConfig

/**
 * 小黑盒帖子提取统一门面。
 *
 * 编排策略：
 * - [extractBasePost]：优先读取网络嗅探层纯 JSON 缓存，不足部分由内存反射补齐；统一走 [CommentFilterPipeline]；
 * - [enrichPostData]：按范围执行主评论静默分页与折叠楼中楼补齐；当反射分页失败或结果比网络缓存更少时，
 *   绝不静默覆盖已有更丰富的网络缓存数据。
 */
object XiaoheihePostExtractor {

    private const val TAG = "HeyboxAI_Extractor"

    fun formatPostMainBody(title: String, body: String, pageUrl: String = ""): String =
        PostPromptFormatter.formatPostMainBody(title, body, pageUrl)

    suspend fun extractWebViewContent(activity: Activity): WebViewContent? =
        WebViewContentExtractor.extract(activity)

    fun extractBasePost(
        activity: Activity,
        filterSpam: Boolean = AiConfig.isFilterSpamEnabled(activity)
    ): ExtractedData {
        var extractedLinkId = XiaoheiheFingerprintHelper.extractLinkId(activity, null, null)
        if (extractedLinkId.isBlank()) {
            extractedLinkId = HeyboxDataRepository.lastActiveLinkId
        }

        val sortFilter = HeyboxDataRepository.getSortFilter(extractedLinkId)
        val preserveOrder = !CommentFilterPipeline.shouldSortAscendingByFloor(sortFilter)

        // 1. 优先从跨版本网络层数据仓库提取
        if (extractedLinkId.isNotBlank()) {
            val netPost = HeyboxDataRepository.getPost(extractedLinkId)
            val netComments = HeyboxDataRepository.getComments(extractedLinkId)

            if (netPost != null || netComments.isNotEmpty()) {
                var title = netPost?.title.orEmpty()
                var bodyText = netPost?.content.orEmpty()
                var pageUrl = PostPromptFormatter.sanitizePageUrl(netPost?.pageUrl.orEmpty())
                val postImages = LinkedHashSet<String>(netPost?.imageUrls.orEmpty())

                // 同步定位宿主 ViewModel/PostModel，为后续深度分页做准备并补齐缺失正文
                var hostModel: Any? = null
                val modelComments = mutableListOf<Any>()
                try {
                    val vm = XiaoheiheFingerprintHelper.findPostViewModel(activity)
                    hostModel = XiaoheiheFingerprintHelper.findLinkPostModel(vm)
                    if (hostModel != null) {
                        HostPostReflector.extractPostComments(hostModel, modelComments)
                        if (bodyText.isBlank() || title.isBlank() || pageUrl.isBlank() || postImages.isEmpty()) {
                            val reflected = HostPostReflector.extractPostBody(hostModel)
                            if (title.isBlank()) title = reflected.title
                            if (bodyText.isBlank()) bodyText = reflected.bodyText
                            if (pageUrl.isBlank()) pageUrl = PostPromptFormatter.sanitizePageUrl(reflected.pageUrl)
                            postImages.addAll(reflected.imageUrls)
                        }
                    }
                } catch (_: Throwable) {}

                // 仅当正文仍缺失时再读取当前页面 WebView 元信息（避免每次无谓遍历 View 树）
                if (bodyText.isBlank() || title.isBlank() || pageUrl.isBlank()) {
                    val webView = WebViewContentExtractor.findWebView(activity.window?.decorView)
                    if (pageUrl.isBlank()) pageUrl = PostPromptFormatter.sanitizePageUrl(webView?.url.orEmpty())
                    if (title.isBlank()) title = PostPromptFormatter.sanitizeWebTitle(webView?.title.orEmpty())
                }

                val rawFloors = netComments.map { c ->
                    ProcessedFloor(
                        originalFloorNo = c.floorNo,
                        commentId = c.commentId,
                        author = c.author,
                        text = if (c.content.isNotBlank()) c.content else if (c.hasMedia) "[含图片]" else "",
                        likeCount = c.likeCount,
                        isOp = c.isOp,
                        hasMedia = c.hasMedia,
                        imageUrls = c.imageUrls,
                        subReplies = c.subReplies.map { s ->
                            ProcessedSubReply(
                                subIndex = s.subIndex,
                                commentId = s.replyId,
                                author = s.author,
                                text = if (s.content.isNotBlank()) s.content else if (s.hasMedia) "[含图片]" else "",
                                isOp = s.isOp,
                                replyTo = s.replyTo,
                                hasMedia = s.hasMedia,
                                imageUrls = s.imageUrls
                            )
                        }
                    )
                }

                val processed = CommentFilterPipeline.processFloors(
                    floors = rawFloors,
                    filterSpam = filterSpam,
                    preserveOrder = preserveOrder
                )
                val formattedMainPostBody = PostPromptFormatter.formatPostMainBody(title, bodyText, pageUrl)

                Log.i(TAG, "extractBasePost(网络层): linkId=$extractedLinkId, bodyLen=${formattedMainPostBody.length}, floors=${processed.floors.size}, imgs=${postImages.size}")
                return ExtractedData(
                    linkId = extractedLinkId,
                    title = title,
                    mainPostBody = formattedMainPostBody,
                    formattedFloors = processed.formatted,
                    totalMainCommentCount = processed.floors.size,
                    totalSubCommentCount = processed.totalSub,
                    postTotalComments = netPost?.totalComments?.takeIf { it > 0 }
                        ?: HostPostReflector.extractTotalCommentCount(hostModel),
                    processedFloors = processed.floors,
                    extractedScope = SummaryScope.ALL_LOADED,
                    baseComments = modelComments,
                    linkPostModel = hostModel,
                    pageUrl = pageUrl,
                    postImageUrls = postImages.take(12),
                    filteredSpamCount = processed.spamCount
                )
            }
        }

        // 2. 次级兜底方案：纯内存反射 ViewModel / PostModel
        var extractedTitle = ""
        var extractedBodyText = ""
        var fallbackPageUrl = ""
        val postImages = LinkedHashSet<String>()
        var linkPostModel: Any? = null
        val modelComments = mutableListOf<Any>()

        try {
            val viewModel = XiaoheiheFingerprintHelper.findPostViewModel(activity)
            if (viewModel != null) {
                linkPostModel = XiaoheiheFingerprintHelper.findLinkPostModel(viewModel)
                if (linkPostModel != null) {
                    val reflected = HostPostReflector.extractPostBody(linkPostModel)
                    extractedTitle = reflected.title
                    extractedBodyText = reflected.bodyText
                    fallbackPageUrl = PostPromptFormatter.sanitizePageUrl(reflected.pageUrl)
                    postImages.addAll(reflected.imageUrls)
                    HostPostReflector.extractPostComments(linkPostModel, modelComments)
                    if (extractedLinkId.isBlank()) {
                        extractedLinkId = XiaoheiheFingerprintHelper.extractLinkId(activity, viewModel, linkPostModel)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "反射提取帖子基础数据异常", e)
        }

        if (extractedBodyText.isBlank() || extractedTitle.isBlank() || fallbackPageUrl.isBlank()) {
            val webView = WebViewContentExtractor.findWebView(activity.window?.decorView)
            if (extractedTitle.isBlank()) extractedTitle = PostPromptFormatter.sanitizeWebTitle(webView?.title.orEmpty())
            if (fallbackPageUrl.isBlank()) fallbackPageUrl = PostPromptFormatter.sanitizePageUrl(webView?.url.orEmpty())
        }

        if (extractedLinkId.isBlank()) {
            extractedLinkId = XiaoheiheFingerprintHelper.extractLinkId(activity, null, linkPostModel)
        }
        if (extractedLinkId.isBlank() && extractedTitle.isNotBlank()) {
            extractedLinkId = "post_${extractedTitle.hashCode() and 0x7fffffff}"
        }

        val effectiveSortFilter = HeyboxDataRepository.getSortFilter(extractedLinkId)
        val effectivePreserveOrder = !CommentFilterPipeline.shouldSortAscendingByFloor(effectiveSortFilter)

        val parsedFloors = modelComments.mapIndexedNotNull { idx, obj ->
            HostPostReflector.parseFloorComment(obj, idx + 1, emptyMap())
        }
        val processed = CommentFilterPipeline.processFloors(
            floors = parsedFloors,
            filterSpam = filterSpam,
            preserveOrder = effectivePreserveOrder
        )

        val formattedMainPostBody = PostPromptFormatter.formatPostMainBody(
            title = extractedTitle,
            body = extractedBodyText,
            pageUrl = fallbackPageUrl
        )

        return ExtractedData(
            linkId = extractedLinkId,
            title = extractedTitle,
            mainPostBody = formattedMainPostBody,
            formattedFloors = processed.formatted,
            totalMainCommentCount = processed.floors.size,
            totalSubCommentCount = processed.totalSub,
            postTotalComments = HostPostReflector.extractTotalCommentCount(linkPostModel),
            processedFloors = processed.floors,
            extractedScope = SummaryScope.ALL_LOADED,
            baseComments = modelComments,
            linkPostModel = linkPostModel,
            pageUrl = fallbackPageUrl,
            postImageUrls = postImages.take(12),
            filteredSpamCount = processed.spamCount
        )
    }

    /**
     * 异步深度增强拉取：在后台线程受控补齐分页与折叠楼中楼数据。
     */
    fun enrichPostData(
        activity: Activity,
        baseData: ExtractedData,
        scope: SummaryScope = SummaryScope.ALL_LOADED,
        targetMaxFloors: Int = 500,
        filterSpam: Boolean = AiConfig.isFilterSpamEnabled(activity),
        isCancelled: () -> Boolean = { false }
    ): ExtractedData {
        if (scope == SummaryScope.MAIN_ONLY) {
            return baseData.copy(
                completenessReport = CompletenessReportBuilder.build(scope, null, null, 0),
                extractedScope = scope
            )
        }
        if (isCancelled() || Thread.currentThread().isInterrupted) {
            return baseData
        }

        val baseComments = baseData.baseComments
        val linkPostModel = baseData.linkPostModel ?: runCatching {
            val vm = XiaoheiheFingerprintHelper.findPostViewModel(activity)
            XiaoheiheFingerprintHelper.findLinkPostModel(vm)
        }.getOrNull()

        val sortFilter = HeyboxDataRepository.getSortFilter(baseData.linkId)
        val preserveOrder = !CommentFilterPipeline.shouldSortAscendingByFloor(sortFilter)

        val plan = ExtractionBudget.plan(baseComments.size, targetMaxFloors, scope)
        var paginationResult: MainCommentPaginator.PaginationResult? = null
        val paginatedRaw: List<Any> = if (plan.maxPages > 0 && linkPostModel != null) {
            val result = MainCommentPaginator.paginateMainComments(
                activity = activity,
                linkPostModel = linkPostModel,
                initialComments = baseComments,
                targetFloors = plan.targetFloors,
                maxPages = plan.maxPages,
                totalTimeoutMs = plan.paginationTimeoutMs,
                isCancelled = isCancelled
            )
            paginationResult = result
            result.mergedComments
        } else {
            baseComments
        }

        val cancelledAfterPagination = isCancelled() ||
            Thread.currentThread().isInterrupted ||
            paginationResult?.terminationReason == MainCommentPaginator.TerminationReason.CANCELLED
        if (cancelledAfterPagination) {
            return baseData
        }

        val floorsToEnrich = if (scope == SummaryScope.ALL_LOADED || !preserveOrder) {
            paginatedRaw
        } else {
            paginatedRaw.take(plan.targetFloors)
        }

        val (enrichedSubMap, enrichmentResult) = if (floorsToEnrich.isNotEmpty()) {
            SubCommentEnricher.enrichFoldedSubComments(
                activity = activity,
                mainFloors = floorsToEnrich,
                maxFloors = plan.subFloorsLimit,
                timeoutMs = plan.enrichTimeoutMs,
                isCancelled = isCancelled
            )
        } else {
            Pair(emptyMap(), SubCommentEnricher.EnrichmentResult(0, 0, 0, true))
        }

        val parsedFloors = floorsToEnrich.mapIndexedNotNull { idx, obj ->
            HostPostReflector.parseFloorComment(obj, idx + 1, enrichedSubMap)
        }
        val processed = CommentFilterPipeline.processFloors(
            floors = parsedFloors,
            filterSpam = filterSpam,
            preserveOrder = preserveOrder
        )

        val slicedFloors = if (scope == SummaryScope.ALL_LOADED) {
            processed.floors
        } else {
            processed.floors.take(scope.floorLimit)
        }

        // 若反射/分页结果不如网络嗅探层已有缓存丰富（任何非完整分页结束或 linkPostModel 缺失），绝不静默丢楼
        val existingEffectiveCount = if (scope == SummaryScope.ALL_LOADED) {
            baseData.processedFloors.size
        } else {
            baseData.processedFloors.size.coerceAtMost(scope.floorLimit)
        }
        val keepExistingNetworkFloors = baseData.processedFloors.isNotEmpty() && (
            slicedFloors.isEmpty() ||
                (existingEffectiveCount > slicedFloors.size && paginationResult?.isCleanCompleted != true)
            )

        if (keepExistingNetworkFloors) {
            // 保留网络层更丰富主楼的同时，将本轮已补齐的楼中楼回复合并进去，避免白抓
            val merged = if (enrichedSubMap.isNotEmpty()) {
                val updatedFloors = baseData.processedFloors.map { floor ->
                    val enriched = if (floor.commentId.isNotBlank()) enrichedSubMap[floor.commentId] else null
                    if (!enriched.isNullOrEmpty() && enriched.size > floor.subReplies.size) {
                        floor.copy(
                            subReplies = enriched.mapIndexed { idx, reply ->
                                ProcessedSubReply(
                                    subIndex = idx + 1,
                                    commentId = reply.commentId,
                                    author = reply.author,
                                    text = reply.text,
                                    isOp = reply.isLinkOwner,
                                    replyTo = reply.replyTo,
                                    hasMedia = reply.hasMedia,
                                    imageUrls = reply.imageUrls
                                )
                            }
                        )
                    } else {
                        floor
                    }
                }
                CommentFilterPipeline.processFloors(
                    floors = updatedFloors,
                    filterSpam = filterSpam,
                    preserveOrder = true
                )
            } else {
                null
            }

            val finalFloors = merged?.floors ?: baseData.processedFloors
            val effectiveCount = if (scope == SummaryScope.ALL_LOADED) {
                finalFloors.size
            } else {
                finalFloors.size.coerceAtMost(scope.floorLimit)
            }
            val report = CompletenessReportBuilder.build(
                scope = scope,
                paginationResult = paginationResult,
                enrichmentResult = enrichmentResult,
                finalFloorCount = effectiveCount
            )
            return baseData.copy(
                formattedFloors = merged?.formatted ?: baseData.formattedFloors,
                totalMainCommentCount = merged?.floors?.size ?: baseData.totalMainCommentCount,
                totalSubCommentCount = merged?.totalSub ?: baseData.totalSubCommentCount,
                processedFloors = finalFloors,
                paginationResult = paginationResult,
                enrichmentResult = enrichmentResult,
                completenessReport = report,
                extractedScope = scope,
                baseComments = if (paginatedRaw.size > baseComments.size) paginatedRaw else baseComments,
                linkPostModel = linkPostModel,
                filteredSpamCount = merged?.spamCount ?: baseData.filteredSpamCount
            )
        }

        val finalFormatted = slicedFloors.map { it.toPromptString() }
        val finalSubCount = slicedFloors.sumOf { it.subReplies.size }
        val report = CompletenessReportBuilder.build(
            scope = scope,
            paginationResult = paginationResult,
            enrichmentResult = enrichmentResult,
            finalFloorCount = slicedFloors.size
        )

        return baseData.copy(
            formattedFloors = finalFormatted,
            totalMainCommentCount = slicedFloors.size,
            totalSubCommentCount = finalSubCount,
            processedFloors = slicedFloors,
            paginationResult = paginationResult,
            enrichmentResult = enrichmentResult,
            completenessReport = report,
            extractedScope = scope,
            baseComments = if (paginatedRaw.size > baseComments.size) paginatedRaw else baseComments,
            linkPostModel = linkPostModel,
            filteredSpamCount = processed.spamCount
        )
    }
}
