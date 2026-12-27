package io.github.yilink1.heyboxai.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommentFilterAndBudgetTest {

    @Test
    fun spamFilterPreservesValidShortAnswersConsensusAndNormalEnglishWords() {
        val validSingleChars = listOf("是", "好", "买", "值", "不", "A", "666")
        for (txt in validSingleChars) {
            val floor = ProcessedFloor(1, "c_$txt", "玩家", txt)
            assertFalse("Should NOT filter valid reply: $txt", CommentFilterPipeline.isSpamFloor(floor))
        }

        val validEnglishSubs = listOf("benchmark 跑分更高", "market 价格跌了", "cypher 技能加强", "spicy 味道不错")
        for (txt in validEnglishSubs) {
            val sub = ProcessedSubReply(1, "s_$txt", "玩家", txt)
            assertFalse(
                "Should NOT false-positive English word: $txt",
                CommentFilterPipeline.isSpamSubReply(sub)
            )
        }

        // 多名用户发表相同短共识回复不应被误杀
        val consensusFloor = ProcessedFloor(
            originalFloorNo = 1,
            commentId = "c1",
            author = "楼主",
            text = "这两款显卡选哪个？",
            subReplies = listOf(
                ProcessedSubReply(1, "s1", "玩家A", "确实好用"),
                ProcessedSubReply(2, "s2", "玩家B", "确实好用"),
                ProcessedSubReply(3, "s3", "玩家C", "别买")
            )
        )
        val processed = CommentFilterPipeline.processFloors(listOf(consensusFloor), filterSpam = true)
        assertEquals(3, processed.floors[0].subReplies.size)
    }

    @Test
    fun spamFilterCatchesPlusOneMentionCyAndMkSubReplies() {
        val plusOne = ProcessedFloor(1, "c1", "路人", "+1")
        val fenmu = ProcessedFloor(2, "c2", "路人", "分母+1")
        val filler = ProcessedFloor(3, "c3", "路人", "啊啊")
        val mentionCy = ProcessedFloor(4, "c4", "路人", "@楼主 cy")
        assertTrue(CommentFilterPipeline.isSpamFloor(plusOne))
        assertTrue(CommentFilterPipeline.isSpamFloor(fenmu))
        assertTrue(CommentFilterPipeline.isSpamFloor(filler))
        assertTrue(CommentFilterPipeline.isSpamFloor(mentionCy))

        assertTrue(CommentFilterPipeline.isSpamSubReply(ProcessedSubReply(1, "s_mk", "路人", "先mk一下")))

        // 白名单保护：有点赞或有图的 "+1" 绝对保留
        assertFalse(CommentFilterPipeline.isSpamFloor(plusOne.copy(likeCount = 2)))
        assertFalse(CommentFilterPipeline.isSpamFloor(plusOne.copy(hasMedia = true)))

        // 关键回归：主楼是 "cy"，楼中楼也只有一条 "cy" -> 先过滤楼中楼后再判主楼，整层应被清除
        val cyFloorWithCySub = ProcessedFloor(
            originalFloorNo = 10,
            commentId = "c10",
            author = "路人A",
            text = "cy",
            subReplies = listOf(ProcessedSubReply(1, "s10", "路人B", "[Cy] 蹲"))
        )
        val realFloor = ProcessedFloor(
            originalFloorNo = 5,
            commentId = "c5",
            author = "大佬",
            text = "实测帧率稳 120 帧，性价比很高"
        )
        val res = CommentFilterPipeline.processFloors(
            floors = listOf(cyFloorWithCySub, realFloor),
            filterSpam = true,
            preserveOrder = true
        )
        assertEquals(1, res.floors.size)
        assertEquals("c5", res.floors[0].commentId)
        assertEquals(2, res.spamCount)
    }

    @Test
    fun extractionBudgetCalculatesExpectedPlansForAllScopes() {
        val mainOnly = ExtractionBudget.plan(initialCount = 10, targetMaxFloors = 500, scope = SummaryScope.MAIN_ONLY)
        assertEquals(0, mainOnly.maxPages)
        assertEquals(0, mainOnly.targetFloors)

        val top20Empty = ExtractionBudget.plan(initialCount = 0, targetMaxFloors = 500, scope = SummaryScope.TOP_20)
        assertEquals(24, top20Empty.targetFloors)
        assertEquals(1, top20Empty.maxPages)
        assertEquals(20, top20Empty.subFloorsLimit)

        val top20Enough = ExtractionBudget.plan(initialCount = 30, targetMaxFloors = 500, scope = SummaryScope.TOP_20)
        assertEquals(0, top20Enough.maxPages)

        val allLoaded = ExtractionBudget.plan(initialCount = 30, targetMaxFloors = 120, scope = SummaryScope.ALL_LOADED)
        assertEquals(120, allLoaded.targetFloors)
        assertEquals(3, allLoaded.maxPages)
    }

    @Test
    fun processFloorsPreservesHotSortOrderInsteadOfReorderingByFloorNo() {
        val f88 = ProcessedFloor(88, "c88", "热评1", "这条是高赞热评", likeCount = 500)
        val f3 = ProcessedFloor(3, "c3", "热评2", "这条是次热评", likeCount = 120)
        val f42 = ProcessedFloor(42, "c42", "热评3", "第三条热评", likeCount = 80)

        assertFalse(CommentFilterPipeline.shouldSortAscendingByFloor("hot"))
        assertFalse(CommentFilterPipeline.shouldSortAscendingByFloor("time_desc"))
        assertTrue(CommentFilterPipeline.shouldSortAscendingByFloor("time_aes"))

        val hotOrder = CommentFilterPipeline.processFloors(listOf(f88, f3, f42), filterSpam = true, preserveOrder = true)
        assertEquals(listOf(88, 3, 42), hotOrder.floors.map { it.originalFloorNo })

        val ascOrder = CommentFilterPipeline.processFloors(listOf(f88, f3, f42), filterSpam = true, preserveOrder = false)
        assertEquals(listOf(3, 42, 88), ascOrder.floors.map { it.originalFloorNo })
    }

    @Test
    fun promptFormatterClipsSafelyOnSurrogatePairBoundary() {
        val prefix = "a".repeat(599)
        val emoji = "\uD83D\uDE00" // 2 UTF-16 code units
        val input = prefix + emoji + "tail"
        val clipped = PostPromptFormatter.clip(input, maxChars = 600)
        assertFalse(clipped.contains('\uD83D'))
        assertTrue(clipped.endsWith("…(已截断)"))
    }

    @Test
    fun extractedDataCollectsUniqueMainPostImagesOnlyAndRespectsCap() {
        val data = ExtractedData(
            linkId = "12345",
            title = "装机单求助",
            mainPostBody = PostPromptFormatter.formatPostMainBody("装机单求助", "帮看下这套配置合理吗"),
            formattedFloors = listOf("#1", "#2"),
            totalMainCommentCount = 2,
            totalSubCommentCount = 1,
            postImageUrls = listOf(
                "https://img.example/post1.jpg",
                "https://img.example/post2.jpg",
                "https://img.example/post1.jpg", // dup
                "https://img.example/post3.jpg",
                "https://img.example/post4.jpg",
                "https://img.example/post5.jpg"
            ),
            processedFloors = listOf(
                ProcessedFloor(
                    originalFloorNo = 1,
                    commentId = "c1",
                    author = "A",
                    text = "看图",
                    hasMedia = true,
                    imageUrls = listOf("https://img.example/c1.jpg"),
                    subReplies = listOf(
                        ProcessedSubReply(1, "s1", "B", "附图", hasMedia = true, imageUrls = listOf("https://img.example/s1.jpg"))
                    )
                )
            )
        )

        assertEquals(
            listOf(
                "https://img.example/post1.jpg",
                "https://img.example/post2.jpg",
                "https://img.example/post3.jpg",
                "https://img.example/post4.jpg"
            ),
            data.collectImageUrls(SummaryScope.ALL_LOADED)
        )
        assertEquals(
            listOf("https://img.example/post1.jpg", "https://img.example/post2.jpg"),
            data.collectImageUrls(SummaryScope.MAIN_ONLY, maxCount = 2)
        )
    }

    @Test
    fun completenessReportNeverFalselyClaimsFullOnFailure() {
        val failedPag = MainCommentPaginator.PaginationResult(
            mergedComments = emptyList(),
            pagesFetched = 0,
            newFloorsAdded = 0,
            isCleanCompleted = false,
            terminationReason = MainCommentPaginator.TerminationReason.NETWORK_ERROR,
            totalCostMs = 50L
        )
        val partialSub = SubCommentEnricher.EnrichmentResult(
            floorsWithFoldedReplies = 3,
            floorsSuccessfullyEnriched = 1,
            totalRepliesAdded = 5,
            isFullyCompleted = false
        )

        val topReport = CompletenessReportBuilder.build(SummaryScope.TOP_20, failedPag, partialSub, finalFloorCount = 5)
        assertFalse(topReport.isMainCommentsFull)
        assertFalse(topReport.isOverallComplete)
        assertEquals(0, topReport.mainPagesFetched)
        assertEquals(MainCommentPaginator.TerminationReason.NETWORK_ERROR, topReport.mainTerminationReason)

        val allReport = CompletenessReportBuilder.build(SummaryScope.ALL_LOADED, failedPag, partialSub, finalFloorCount = 5)
        assertFalse(allReport.isMainCommentsFull)
        assertFalse(allReport.summaryDescription.contains("主楼层已全部获取"))
    }
}
