package io.github.yilink1.heyboxai.hook

import java.util.Locale

/**
 * 纯 Kotlin 评论清洗、水楼过滤与排序管线（网络缓存路径与反射路径统一复用）。
 */
object CommentFilterPipeline {

    private val NON_WORD_REGEX = Regex("""[^\p{L}\p{N}]+""")
    private val MENTION_PREFIX_REGEX = Regex("""^\s*@\S+\s*""")
    private val CY_TAG_REGEX = Regex("""(?i)(?:^|[\s\[\(（【])cy(?:$|[\s\]\)）】])""")
    private val MARK_WORD_REGEX = Regex("""(?i)(?:^|[^a-z])(?:mark|mk)(?:$|[^a-z])""")

    private val RAW_SPAM_WORDS = setOf("+1", "+ 1", "分母+1", "分母 +1")

    private val CLEAN_SPAM_WORDS = setOf(
        "cy", "插眼", "mark", "mk", "1", "滴滴", "打卡", "占坑", "分母", "抽奖",
        "分母来了", "分母1", "分母加一", "来了", "纯表情", "前排", "第一", "坐等",
        "蹲", "蹲一个", "蹲蹲", "插个眼", "插", "眼睛", "mark一下", "先mark", "先插眼", "dd"
    )

    private val REPEATED_FILLER_CHARS = setOf('啊', '呃', '嗯', '哦', '噢', '哈', '呵', '嘿', '哇', 'a', 'e', 'o', 'h')

    private val QUESTION_KEYWORDS = listOf("?", "？", "怎么", "如何", "为什么", "求", "请问", "什么", "哪个", "哪里", "谁")

    /**
     * 判断宿主当前的 sort_filter 是否为按楼层正序。
     * 热门（hot / 0 / 默认）或倒序（time_desc）必须保留原始顺序，不能按楼层号重排。
     */
    fun shouldSortAscendingByFloor(sortFilter: String): Boolean {
        val sf = sortFilter.trim().lowercase(Locale.ROOT)
        return sf == "time_aes" || sf == "time_asc" || sf == "asc" || sf == "floor_asc"
    }

    fun isSpamFloor(floor: ProcessedFloor): Boolean {
        if (floor.subReplies.isNotEmpty()) return false
        if (floor.likeCount > 0) return false
        if (floor.hasMedia || floor.imageUrls.isNotEmpty()) return false
        if (floor.isOp) return false

        val trimmed = floor.text.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.contains("http://") || trimmed.contains("https://")) return false

        // 剥离前导 @提及 后再判定，避免 "@楼主 cy" 绕过水楼过滤，同时保留有实质内容的 @回复
        val withoutMention = MENTION_PREFIX_REGEX.replace(trimmed, "").trim()
        if (withoutMention.isEmpty()) return false

        val rawLower = withoutMention.lowercase(Locale.ROOT)
        if (RAW_SPAM_WORDS.contains(rawLower)) return true

        val cleanText = NON_WORD_REGEX.replace(withoutMention, "").lowercase(Locale.ROOT)
        if (cleanText.isEmpty()) return true
        if (CLEAN_SPAM_WORDS.contains(cleanText)) return true

        // 仅折叠 2~3 字的无意义单字符叠字语气词（如“啊啊”“嗯嗯”），绝不误杀单字回答“是/好/买/值/不/A”
        if (cleanText.length in 2..3 && cleanText.toSet().size == 1 && REPEATED_FILLER_CHARS.contains(cleanText[0])) {
            return true
        }
        return false
    }

    fun isSpamSubReply(sub: ProcessedSubReply): Boolean {
        if (sub.isOp) return false
        if (sub.hasMedia || sub.imageUrls.isNotEmpty() || sub.text.contains("[含图片]")) return false
        val raw = sub.text.trim()
        if (raw.isEmpty()) return true
        if (raw.contains("http://") || raw.contains("https://")) return false
        if (raw.length > 15) return false
        if (QUESTION_KEYWORDS.any { raw.contains(it) }) return false

        val withoutMention = MENTION_PREFIX_REGEX.replace(raw, "").trim()
        if (withoutMention.isEmpty()) return false

        val rawLower = withoutMention.lowercase(Locale.ROOT)
        if (RAW_SPAM_WORDS.contains(rawLower)) return true

        val clean = NON_WORD_REGEX.replace(withoutMention, "").lowercase(Locale.ROOT)
        if (clean.isEmpty()) return true
        if (CLEAN_SPAM_WORDS.contains(clean)) return true

        val isStandaloneCyOrMark = withoutMention.contains("[Cy]", ignoreCase = true) ||
            CY_TAG_REGEX.containsMatchIn(withoutMention) ||
            MARK_WORD_REGEX.containsMatchIn(withoutMention) ||
            clean.contains("插眼") ||
            clean.contains("打卡")

        if (isStandaloneCyOrMark) {
            val stripped = clean
                .replace("cy", "")
                .replace("插眼", "")
                .replace("mark", "")
                .replace("mk", "")
                .replace("打卡", "")
            if (stripped.length <= 6) return true
        }

        if (clean.length in 2..3 && clean.toSet().size == 1 && REPEATED_FILLER_CHARS.contains(clean[0])) {
            return true
        }
        return false
    }

    /**
     * 统一执行排序与水楼过滤（先过滤楼中楼再判定主楼，保证网络路径与反射路径行为 100% 一致）。
     */
    fun processFloors(
        floors: List<ProcessedFloor>,
        filterSpam: Boolean = true,
        preserveOrder: Boolean = true
    ): ProcessedFloorsResult {
        val ordered = if (preserveOrder) {
            floors
        } else {
            floors.sortedBy { it.originalFloorNo }
        }

        var spamCount = 0
        val finalList = if (filterSpam) {
            val kept = ArrayList<ProcessedFloor>(ordered.size)
            for (f in ordered) {
                val keptSubs = ArrayList<ProcessedSubReply>(f.subReplies.size)
                var subIdx = 1
                var droppedSubsInFloor = 0
                for (sub in f.subReplies) {
                    if (isSpamSubReply(sub)) {
                        droppedSubsInFloor++
                    } else {
                        keptSubs.add(sub.copy(subIndex = subIdx++))
                    }
                }
                val filteredFloor = f.copy(subReplies = keptSubs)
                if (isSpamFloor(filteredFloor)) {
                    spamCount += 1 + droppedSubsInFloor
                } else {
                    spamCount += droppedSubsInFloor
                    kept.add(filteredFloor)
                }
            }
            kept
        } else {
            ordered
        }

        val formatted = finalList.map { it.toPromptString() }
        val totalSub = finalList.sumOf { it.subReplies.size }
        return ProcessedFloorsResult(finalList, formatted, totalSub, spamCount)
    }
}
