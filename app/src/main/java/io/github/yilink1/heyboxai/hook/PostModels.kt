package io.github.yilink1.heyboxai.hook

/**
 * 帖子提取与范围裁剪核心数据模型（纯 Kotlin，零 Android 依赖）。
 */
enum class SummaryScope(val label: String, val floorLimit: Int) {
    MAIN_ONLY("仅看主楼", 0),
    TOP_5("前 5 楼", 5),
    TOP_10("前 10 楼", 10),
    TOP_20("前 20 楼", 20),
    TOP_50("前 50 楼", 50),
    TOP_100("前 100 楼", 100),
    ALL_LOADED("全帖讨论", -1)
}

data class CompletenessReport(
    val isMainCommentsFull: Boolean,
    val mainPagesFetched: Int,
    val mainFloorsCount: Int,
    val mainTerminationReason: MainCommentPaginator.TerminationReason,
    val isSubCommentsFull: Boolean,
    val subFloorsEnriched: Int,
    val subFloorsTargeted: Int,
    val subRepliesAdded: Int,
    val isOverallComplete: Boolean,
    val statusBadgeText: String,
    val summaryDescription: String
)

data class ProcessedSubReply(
    val subIndex: Int,
    val commentId: String,
    val author: String,
    val text: String,
    val isOp: Boolean = false,
    val replyTo: String = "",
    val hasMedia: Boolean = false,
    val imageUrls: List<String> = emptyList()
)

data class ProcessedFloor(
    val originalFloorNo: Int,
    val commentId: String,
    val author: String,
    val text: String,
    val likeCount: Int = 0,
    val isOp: Boolean = false,
    val hasMedia: Boolean = false,
    val imageUrls: List<String> = emptyList(),
    val subReplies: List<ProcessedSubReply> = emptyList()
) {
    fun toPromptString(): String = PostPromptFormatter.formatFloor(this)
}

data class ProcessedFloorsResult(
    val floors: List<ProcessedFloor>,
    val formatted: List<String>,
    val totalSub: Int,
    val spamCount: Int
)

data class WebViewContent(
    val url: String = "",
    val title: String = "",
    val text: String = ""
)

data class ExtractedData(
    val linkId: String = "",
    val title: String,
    val mainPostBody: String,
    val formattedFloors: List<String>,
    val totalMainCommentCount: Int,
    val totalSubCommentCount: Int,
    val postTotalComments: Int = 0,
    val processedFloors: List<ProcessedFloor> = emptyList(),
    val paginationResult: MainCommentPaginator.PaginationResult? = null,
    val enrichmentResult: SubCommentEnricher.EnrichmentResult? = null,
    val completenessReport: CompletenessReport? = null,
    val extractedScope: SummaryScope = SummaryScope.ALL_LOADED,
    val baseComments: List<Any> = emptyList(),
    val linkPostModel: Any? = null,
    val pageUrl: String = "",
    val postImageUrls: List<String> = emptyList(),
    val filteredSpamCount: Int = 0
) {
    val hasCompleteBody: Boolean
        get() {
            val marker = "【完整正文攻略】:\n"
            val idx = mainPostBody.indexOf(marker)
            if (idx < 0) return false
            val bodyAfterMarker = mainPostBody.substring(idx + marker.length).trim()
            return bodyAfterMarker.length >= 12
        }

    fun buildPrompt(scope: SummaryScope): String =
        PostPromptFormatter.buildPrompt(mainPostBody, formattedFloors, scope)

    /**
     * 仅收集主楼正文中的图片 URL（去重保序并限额，不附带评论区配图以避免表情包/水图消耗 Token）。
     */
    fun collectImageUrls(
        @Suppress("UNUSED_PARAMETER") scope: SummaryScope = SummaryScope.MAIN_ONLY,
        maxCount: Int = 4
    ): List<String> {
        if (maxCount <= 0) return emptyList()
        val urls = LinkedHashSet<String>()
        for (u in postImageUrls) {
            if (urls.size >= maxCount) break
            if (u.isNotBlank()) urls.add(u)
        }
        return urls.toList()
    }

    val mainCommentCount: Int get() = totalMainCommentCount
    val subCommentCount: Int get() = totalSubCommentCount
}

/**
 * 纯 Kotlin Prompt 排版与截断器（支持 UTF-16 代理对安全截断，避免切坏 Emoji / 罕见字）。
 */
object PostPromptFormatter {

    const val MAX_COMMENT_CHARS = 600
    const val MAX_MAIN_BODY_CHARS = 18_000

    fun clip(text: String, maxChars: Int = MAX_COMMENT_CHARS): String {
        if (text.length <= maxChars) return text
        var cut = maxChars
        if (cut > 0 && Character.isHighSurrogate(text[cut - 1])) {
            cut--
        }
        return text.substring(0, cut) + "…(已截断)"
    }

    fun formatFloor(floor: ProcessedFloor): String {
        val sb = StringBuilder()
        val likeStr = if (floor.likeCount > 0) " (赞 ${floor.likeCount})" else ""
        val opStr = if (floor.isOp) " [楼主]" else ""
        val mediaStr = if (floor.hasMedia) " [含图片]" else ""
        sb.append("#${floor.originalFloorNo} @${floor.author}$opStr$likeStr$mediaStr:\n")
            .append(clip(floor.text))
            .append("\n\n")
        for (sub in floor.subReplies) {
            val subOpStr = if (sub.isOp) " [楼主]" else ""
            val replyToStr = if (sub.replyTo.isNotBlank()) " 回复 @${sub.replyTo}" else ""
            val subMediaStr = if (sub.hasMedia && !sub.text.contains("[含图片]")) " [含图片]" else ""
            sb.append("#${floor.originalFloorNo}-${sub.subIndex} @${sub.author}$subOpStr$replyToStr$subMediaStr:\n")
                .append(clip(sub.text))
                .append("\n\n")
        }
        return sb.toString()
    }

    fun formatPostMainBody(title: String, body: String, pageUrl: String = ""): String {
        val sb = StringBuilder()
        val cleanTitle = title.trim()
        val cleanUrl = pageUrl.trim()
        val cleanBody = body.trim()

        if (cleanTitle.isNotBlank()) {
            sb.append("【帖子标题】: ").append(cleanTitle).append("\n\n")
        }
        if (cleanUrl.isNotBlank()) {
            sb.append("【文章网页来源】: ").append(cleanUrl).append("\n\n")
        }
        if (cleanBody.isNotBlank()) {
            val truncatedBody = if (cleanBody.length > MAX_MAIN_BODY_CHARS) {
                var cut = MAX_MAIN_BODY_CHARS
                if (Character.isHighSurrogate(cleanBody[cut - 1])) cut--
                cleanBody.substring(0, cut) + "\n\n(正文过长，后续内容已截断)"
            } else {
                cleanBody
            }
            sb.append("【完整正文攻略】:\n").append(truncatedBody)
        } else if (cleanUrl.isNotBlank()) {
            sb.append("【说明】: 本帖为外部网页外链转帖，未能抓取到网页正文，请主要参考标题与评论区讨论。")
        }
        return sb.toString().trim()
    }

    fun buildPrompt(mainPostBody: String, formattedFloors: List<String>, scope: SummaryScope): String {
        val sb = StringBuilder()
        if (mainPostBody.isNotBlank()) {
            sb.append(mainPostBody).append("\n\n")
        }
        when (scope) {
            SummaryScope.MAIN_ONLY -> Unit
            SummaryScope.TOP_5, SummaryScope.TOP_10, SummaryScope.TOP_20,
            SummaryScope.TOP_50, SummaryScope.TOP_100 -> {
                val count = formattedFloors.size.coerceAtMost(scope.floorLimit)
                for (i in 0 until count) {
                    sb.append(formattedFloors[i])
                }
            }
            SummaryScope.ALL_LOADED -> {
                for (floorStr in formattedFloors) {
                    sb.append(floorStr)
                }
            }
        }
        return sb.toString().trim()
    }
}
