package io.github.yilink1.heyboxai.hook

import android.util.Log
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.net.URLDecoder
import java.util.Locale

/**
 * 按请求粒度隔离的嗅探抑制器：
 * - 同步入口 Hook（如 LinkPostRepository.hookSortFilterTracker）使用 ThreadLocal 隔离当前调用线程，不误伤宿主切排序/只看楼主；
 * - 跨线程 OkHttp 响应嗅探按在途 URL 的 (link_id, page/lastval) 或楼中楼 comment_id 精确匹配，
 *   绝不误杀宿主第 1 页、切排序或其它帖子的正常请求。
 */
object SnifferSuppression {
    private val threadDepth = ThreadLocal<Int>()
    private val suppressedMainKeys = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val suppressedSubIds = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    private val LINK_ID_PARAM = Regex("""[?&]link_id=([^&]+)""", RegexOption.IGNORE_CASE)
    private val PAGE_PARAM = Regex("""[?&]page=([^&]+)""", RegexOption.IGNORE_CASE)
    private val CURSOR_PARAM = Regex("""[?&](?:lastval|last_val)=([^&]+)""", RegexOption.IGNORE_CASE)
    private val COMMENT_ID_PARAM = Regex("""[?&](?:comment_id|commentid|root_id)=([^&]+)""", RegexOption.IGNORE_CASE)

    fun isCurrentThreadSuppressed(): Boolean = (threadDepth.get() ?: 0) > 0

    fun isUrlSuppressed(url: String): Boolean {
        if (suppressedMainKeys.isEmpty() && suppressedSubIds.isEmpty()) return false
        val path = url.substringBefore('?').lowercase(Locale.ROOT)
        if (path.contains("comment/sub")) {
            val cid = COMMENT_ID_PARAM.find(url)?.groupValues?.getOrNull(1)?.let(::decodeParam).orEmpty()
            return cid.isNotBlank() && (suppressedSubIds[cid]?.get() ?: 0) > 0
        }
        val linkId = LINK_ID_PARAM.find(url)?.groupValues?.getOrNull(1)?.let(::decodeParam).orEmpty()
        if (linkId.isBlank()) return false
        val page = PAGE_PARAM.find(url)?.groupValues?.getOrNull(1)?.let(::decodeParam).orEmpty()
        val cursor = CURSOR_PARAM.find(url)?.groupValues?.getOrNull(1)?.let(::decodeParam).orEmpty()
        // 永不抑制第 1 页（切排序/只看楼主/刷新首屏）
        if ((page == "1" || page == "0" || page.isBlank()) && cursor.isBlank()) return false
        if (page.isNotBlank() && (suppressedMainKeys["$linkId|p:$page"]?.get() ?: 0) > 0) return true
        if (cursor.isNotBlank() && (suppressedMainKeys["$linkId|c:$cursor"]?.get() ?: 0) > 0) return true
        return false
    }

    fun <T> withMainPageSuppressed(linkId: String, page: String, cursor: String, block: () -> T): T {
        val keys = ArrayList<String>(2)
        if (linkId.isNotBlank() && page.isNotBlank()) keys.add("$linkId|p:$page")
        if (linkId.isNotBlank() && cursor.isNotBlank()) keys.add("$linkId|c:$cursor")
        keys.forEach { acquire(suppressedMainKeys, it) }
        return try {
            withCurrentThreadSuppressed(block)
        } finally {
            keys.forEach { release(suppressedMainKeys, it) }
        }
    }

    fun <T> withSubCommentSuppressed(commentId: String, block: () -> T): T {
        if (commentId.isNotBlank()) acquire(suppressedSubIds, commentId)
        return try {
            withCurrentThreadSuppressed(block)
        } finally {
            if (commentId.isNotBlank()) release(suppressedSubIds, commentId)
        }
    }

    private fun <T> withCurrentThreadSuppressed(block: () -> T): T {
        val prev = threadDepth.get() ?: 0
        threadDepth.set(prev + 1)
        return try {
            block()
        } finally {
            if (prev <= 0) threadDepth.remove() else threadDepth.set(prev)
        }
    }

    private fun acquire(map: java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>, key: String) {
        map.compute(key) { _, cur ->
            if (cur == null) java.util.concurrent.atomic.AtomicInteger(1) else cur.apply { incrementAndGet() }
        }
    }

    private fun release(map: java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>, key: String) {
        map.computeIfPresent(key) { _, cur ->
            if (cur.decrementAndGet() <= 0) null else cur
        }
    }

    private fun decodeParam(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).trim()
}

/**
 * 纯 Kotlin 有界同步 LRU Map（替代 android.util.LruCache，兼顾进程内存上限与 JVM 单元测试）。
 */
internal class BoundedLruMap<K, V>(private val maxEntries: Int) {
    private val backing = object : LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: K): V? = backing[key]

    @Synchronized
    fun put(key: K, value: V): V? = backing.put(key, value)

    @Synchronized
    fun remove(key: K): V? = backing.remove(key)

    @Synchronized
    fun getOrPut(key: K, factory: () -> V): V {
        val existing = backing[key]
        if (existing != null) return existing
        val created = factory()
        backing[key] = created
        return created
    }

    @Synchronized
    fun snapshotValues(): List<V> = backing.values.toList()

    @Synchronized
    fun size(): Int = backing.size

    @Synchronized
    fun clear() = backing.clear()
}

/**
 * 小黑盒帖子与评论的内存数据仓库（跨版本免疫，纯 Gson 解析，无 org.json "null" 坑）。
 */
object HeyboxDataRepository {

    private const val TAG = "HeyboxAI_Repo"
    private const val MAX_POSTS_CACHED = 40
    private const val MAX_COMMENTS_PER_POST = 600
    private const val MAX_SUB_REPLIES_PER_FLOOR = 150
    private const val MAX_IMAGES_PER_ITEM = 12

    data class CachedPost(
        val linkId: String,
        val title: String,
        val content: String,
        val author: String,
        val totalComments: Int = 0,
        val pageUrl: String = "",
        val imageUrls: List<String> = emptyList()
    )

    data class CachedComment(
        val commentId: String,
        val floorNo: Int,
        val author: String,
        val content: String,
        val likeCount: Int,
        val isOp: Boolean,
        val hasMedia: Boolean,
        val imageUrls: List<String> = emptyList(),
        val subReplies: MutableList<CachedSubReply> = ArrayList()
    )

    data class CachedSubReply(
        val subIndex: Int,
        val replyId: String,
        val author: String,
        val content: String,
        val isOp: Boolean,
        val replyTo: String = "",
        val hasMedia: Boolean = false,
        val imageUrls: List<String> = emptyList()
    )

    private val postCache = BoundedLruMap<String, CachedPost>(MAX_POSTS_CACHED)
    private val commentsCache = BoundedLruMap<String, LinkedHashMap<String, CachedComment>>(MAX_POSTS_CACHED)
    private val sortFilterCache = BoundedLruMap<String, String>(MAX_POSTS_CACHED)
    private val ownerOnlyCache = BoundedLruMap<String, String>(MAX_POSTS_CACHED)

    private val LINK_ID_REGEX = Regex("""(?:^|[?&])link_id=(\d+)""")
    private val COMMENT_ID_REGEX = Regex("""(?:^|[?&])(?:root_)?comment_?id=(\d+)""")
    private val SORT_FILTER_REGEX = Regex("""(?:^|[?&])sort_filter=([^&]*)""")
    private val OWNER_ONLY_REGEX = Regex("""(?:^|[?&])owner_only=([^&]*)""")
    private val PAGE_REGEX = Regex("""(?:^|[?&])page=([^&]*)""")
    private val DIGITS_REGEX = Regex("""\d+""")

    @Volatile
    var lastActiveLinkId: String = ""

    private fun logI(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun logW(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    fun cleanHtml(html: String): String = HtmlCleaner.cleanHtml(html)

    fun cleanCommentHtml(raw: String): String = HtmlCleaner.cleanCommentHtml(raw)

    /**
     * 清空全部内存缓存（用于单元测试隔离或内存回收）。
     */
    fun clearAll() {
        postCache.clear()
        commentsCache.clear()
        sortFilterCache.clear()
        ownerOnlyCache.clear()
        lastActiveLinkId = ""
    }

    /**
     * 收到 OkHttp 响应数据时的统一分发处理。
     */
    fun onNetworkResponse(url: String, jsonStr: String) {
        try {
            if (url.contains("comment/sub")) {
                parseSubComments(url, jsonStr)
            } else if (url.contains("link/post") ||
                url.contains("link/tree") ||
                url.contains("api/news") ||
                url.contains("link/detail")
            ) {
                parsePostAndComments(url, jsonStr)
            }
        } catch (t: Throwable) {
            logW("解析网络数据异常: ${t.message}")
        }
    }

    // ==================== Gson 安全取值辅助（杜绝 org.json 的 "null" 字符串陷阱） ====================

    private fun JsonObject.str(key: String): String {
        val elem = get(key) ?: return ""
        if (elem.isJsonNull || !elem.isJsonPrimitive) return ""
        return runCatching { elem.asString.trim() }.getOrDefault("")
    }

    private fun JsonObject.obj(key: String): JsonObject? {
        val elem = get(key) ?: return null
        return if (elem.isJsonObject) elem.asJsonObject else null
    }

    private fun JsonObject.arr(key: String): JsonArray? {
        val elem = get(key) ?: return null
        return if (elem.isJsonArray) elem.asJsonArray else null
    }

    private fun JsonObject.intVal(vararg keys: String, default: Int = 0): Int {
        for (key in keys) {
            val elem = get(key) ?: continue
            if (elem.isJsonNull || !elem.isJsonPrimitive) continue
            val prim = elem.asJsonPrimitive
            if (prim.isNumber) {
                val n = runCatching { prim.asInt }.getOrNull()
                if (n != null && n > 0) return n
            } else if (prim.isString) {
                val s = prim.asString
                val digits = DIGITS_REGEX.find(s)?.value?.toIntOrNull()
                if (digits != null && digits > 0) return digits
            }
        }
        return default
    }

    private fun JsonObject.boolFlag(key: String): Boolean {
        val elem = get(key) ?: return false
        if (elem.isJsonNull || !elem.isJsonPrimitive) return false
        val prim = elem.asJsonPrimitive
        return when {
            prim.isBoolean -> prim.asBoolean
            prim.isNumber -> runCatching { prim.asInt == 1 }.getOrDefault(false)
            prim.isString -> prim.asString.equals("true", ignoreCase = true) || prim.asString == "1"
            else -> false
        }
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun collectUrlsFromElement(elem: JsonElement?, out: LinkedHashSet<String>) {
        if (elem == null || elem.isJsonNull || out.size >= MAX_IMAGES_PER_ITEM) return
        when {
            elem.isJsonPrimitive -> {
                val s = runCatching { elem.asString.trim() }.getOrDefault("")
                if (isHttpUrl(s)) out.add(s)
            }
            elem.isJsonArray -> {
                for (item in elem.asJsonArray) {
                    if (out.size >= MAX_IMAGES_PER_ITEM) break
                    collectUrlsFromElement(item, out)
                }
            }
            elem.isJsonObject -> {
                val o = elem.asJsonObject
                val directUrl = o.str("origin_url")
                    .ifBlank { o.str("url") }
                    .ifBlank { o.str("img_url") }
                    .ifBlank { o.str("image") }
                    .ifBlank { o.str("img") }
                    .ifBlank { o.str("src") }
                    .ifBlank { o.str("thumb_url") }
                    .ifBlank { o.str("thumb") }
                if (isHttpUrl(directUrl)) {
                    out.add(directUrl)
                }
            }
        }
    }

    private fun extractImageUrlsFromObject(obj: JsonObject, rawTexts: List<String> = emptyList()): List<String> {
        val urls = LinkedHashSet<String>()
        for (raw in rawTexts) {
            if (urls.size >= MAX_IMAGES_PER_ITEM) break
            for (u in HtmlCleaner.extractImgTagUrls(raw)) {
                if (urls.size >= MAX_IMAGES_PER_ITEM) break
                urls.add(u)
            }
        }
        val mediaKeys = listOf("imgs", "images", "img_list", "pics", "pic", "media", "thumbs", "thumb", "cover")
        for (key in mediaKeys) {
            if (urls.size >= MAX_IMAGES_PER_ITEM) break
            collectUrlsFromElement(obj.get(key), urls)
        }
        return urls.toList()
    }

    private fun extractContentAndImagesFromJson(linkObj: JsonObject): Pair<String, List<String>> {
        val sb = StringBuilder()
        val images = LinkedHashSet<String>()
        val rawContent = linkObj.get("content")

        if (rawContent != null && !rawContent.isJsonNull) {
            when {
                rawContent.isJsonArray -> appendContentArray(rawContent.asJsonArray, sb, images)
                rawContent.isJsonPrimitive -> {
                    val str = runCatching { rawContent.asString.trim() }.getOrDefault("")
                    if (str.startsWith("[") && str.endsWith("]")) {
                        val parsedArr = runCatching { JsonParser.parseString(str) }.getOrNull()
                        if (parsedArr != null && parsedArr.isJsonArray) {
                            appendContentArray(parsedArr.asJsonArray, sb, images)
                        } else {
                            images.addAll(HtmlCleaner.extractImgTagUrls(str))
                            sb.append(cleanHtml(str))
                        }
                    } else if (str.isNotBlank()) {
                        images.addAll(HtmlCleaner.extractImgTagUrls(str))
                        sb.append(cleanHtml(str))
                    }
                }
                rawContent.isJsonObject -> {
                    val co = rawContent.asJsonObject
                    val rawText = co.str("text")
                        .ifBlank { co.str("html") }
                        .ifBlank { co.str("content") }
                        .ifBlank { co.str("desc") }
                    if (rawText.isNotBlank()) {
                        images.addAll(HtmlCleaner.extractImgTagUrls(rawText))
                        sb.append(cleanHtml(rawText))
                    }
                    collectUrlsFromElement(co, images)
                }
            }
        }

        if (sb.isBlank()) {
            for (key in listOf("text", "feed_content", "description", "summary", "rich_text", "article")) {
                val fallbackVal = linkObj.str(key)
                if (fallbackVal.isNotBlank()) {
                    images.addAll(HtmlCleaner.extractImgTagUrls(fallbackVal))
                    sb.append(cleanHtml(fallbackVal))
                    break
                }
            }
        }

        for (u in extractImageUrlsFromObject(linkObj)) {
            if (images.size >= MAX_IMAGES_PER_ITEM) break
            images.add(u)
        }
        return Pair(sb.toString().trim(), images.take(MAX_IMAGES_PER_ITEM))
    }

    private fun appendContentArray(arr: JsonArray, sb: StringBuilder, images: LinkedHashSet<String>) {
        for (item in arr) {
            if (item == null || item.isJsonNull) continue
            when {
                item.isJsonObject -> {
                    val o = item.asJsonObject
                    val type = o.str("type").lowercase(Locale.ROOT)
                    if (type == "img" || type == "image" || o.has("url") || o.has("origin_url") || o.has("img")) {
                        collectUrlsFromElement(o, images)
                    }
                    val rawText = o.str("text")
                        .ifBlank { o.str("html") }
                        .ifBlank { o.str("content") }
                        .ifBlank { o.str("desc") }
                        .ifBlank { o.str("description") }
                    if (rawText.isNotBlank()) {
                        images.addAll(HtmlCleaner.extractImgTagUrls(rawText))
                        val cleaned = cleanHtml(rawText)
                        if (cleaned.isNotBlank()) {
                            sb.append(cleaned).append("\n\n")
                        }
                    }
                }
                item.isJsonPrimitive -> {
                    val s = runCatching { item.asString }.getOrDefault("")
                    if (s.isNotBlank()) {
                        images.addAll(HtmlCleaner.extractImgTagUrls(s))
                        val cleaned = cleanHtml(s)
                        if (cleaned.isNotBlank()) {
                            sb.append(cleaned).append("\n\n")
                        }
                    }
                }
            }
        }
    }

    private fun decodeQueryParam(raw: String): String =
        runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw).trim()

    private fun isFirstPageUrl(url: String): Boolean {
        val pageVal = PAGE_REGEX.find(url)?.groupValues?.getOrNull(1)?.trim()
        return pageVal.isNullOrBlank() || pageVal == "0" || pageVal == "1"
    }

    private fun parsePostAndComments(url: String, jsonStr: String) {
        val parsedRoot = JsonParser.parseString(jsonStr)
        if (!parsedRoot.isJsonObject) return
        val root = parsedRoot.asJsonObject
        val result = root.obj("result") ?: root.obj("data") ?: root

        // 1. 提取 link_id
        var linkId = result.str("link_id")
        if (linkId.isBlank()) {
            linkId = result.obj("link")?.str("link_id").orEmpty()
        }
        if (linkId.isBlank()) {
            linkId = LINK_ID_REGEX.find(url)?.groupValues?.getOrNull(1).orEmpty()
        }
        if (linkId.isNotBlank()) {
            lastActiveLinkId = linkId
            // 仅在宿主首页/第一页请求时同步排序与只看楼主状态，避免分页响应覆盖排序；
            // 排序变更时主动清空该帖旧排序评论缓存，避免不同排序楼层混排。
            if (isFirstPageUrl(url)) {
                val sfMatch = SORT_FILTER_REGEX.find(url)
                if (sfMatch != null) {
                    val decoded = decodeQueryParam(sfMatch.groupValues[1])
                    recordSortFilter(linkId, decoded.ifBlank { "0" })
                }
                val ownerMatch = OWNER_ONLY_REGEX.find(url)
                if (ownerMatch != null) {
                    val decodedOwner = decodeQueryParam(ownerMatch.groupValues[1])
                    recordOwnerOnly(linkId, decodedOwner.ifBlank { "0" })
                }
            }
        }

        // 2. 提取正文与图片
        val linkObj = result.obj("link") ?: result
        val title = linkObj.str("title").ifBlank { result.str("title") }
        val (contentPrimary, imagesPrimary) = extractContentAndImagesFromJson(linkObj)
        val (contentFallback, imagesFallback) = if (contentPrimary.isBlank() && linkObj !== result) {
            extractContentAndImagesFromJson(result)
        } else {
            Pair("", emptyList())
        }
        val content = contentPrimary.ifBlank { contentFallback }
        val postImages = (imagesPrimary + imagesFallback).distinct().take(MAX_IMAGES_PER_ITEM)

        val userObj = linkObj.obj("user") ?: result.obj("user")
        val author = userObj?.str("username").orEmpty()
        val linkStatsObj = linkObj.obj("stats") ?: result.obj("stats")
        val totalComments = linkStatsObj?.intVal("comment_num", "comments_num", "comment_cnt", "comment_count", "reply_num")
            ?.takeIf { it > 0 }
            ?: linkObj.intVal("comments_num", "reply_num", "comment_num", "comment_cnt", "comment_count")
                .takeIf { it > 0 }
            ?: result.intVal("comments_num", "reply_num", "comment_num", "comment_cnt", "comment_count")

        val pageUrl = PostPromptFormatter.sanitizePageUrl(
            linkObj.str("web_url")
                .ifBlank { linkObj.str("page_url") }
                .ifBlank { linkObj.str("source_url") }
                .ifBlank { linkObj.str("url") }
                .ifBlank { linkObj.str("link_url") }
                .ifBlank { result.str("web_url") }
                .ifBlank { result.str("page_url") }
                .ifBlank { result.str("url") }
        )

        if (linkId.isNotBlank() && (title.isNotBlank() || content.isNotBlank() || pageUrl.isNotBlank() || postImages.isNotEmpty() || totalComments > 0)) {
            val cachedPost = synchronized(postCache) {
                val existing = postCache.get(linkId)
                val mergedContent = when {
                    content.isBlank() -> existing?.content.orEmpty()
                    existing != null && existing.content.length > content.length -> existing.content
                    else -> content
                }
                val mergedImages = ((existing?.imageUrls.orEmpty()) + postImages)
                    .distinct()
                    .take(MAX_IMAGES_PER_ITEM)
                CachedPost(
                    linkId = linkId,
                    title = title.ifBlank { existing?.title.orEmpty() },
                    content = mergedContent,
                    author = author.ifBlank { existing?.author.orEmpty() },
                    totalComments = if (totalComments > 0) totalComments else (existing?.totalComments ?: 0),
                    pageUrl = pageUrl.ifBlank { existing?.pageUrl.orEmpty() },
                    imageUrls = mergedImages
                ).also { postCache.put(linkId, it) }
            }
            logI("已缓存帖子正文: linkId=$linkId, title=${cachedPost.title}, totalComments=${cachedPost.totalComments}, len=${cachedPost.content.length}, imgs=${cachedPost.imageUrls.size}")
        }

        // 3. 提取主评论列表（同时兼容扁平结构与小黑盒 link/tree 的 comment 数组包裹结构）
        val commentsArray = result.arr("comments")
            ?: result.arr("comment_list")
            ?: result.arr("tree")
        if (commentsArray != null && linkId.isNotBlank()) {
            val map = commentsCache.getOrPut(linkId) { LinkedHashMap() }
            for (elem in commentsArray) {
                if (elem == null || !elem.isJsonObject) continue
                val containerObj = elem.asJsonObject
                val wrappedCommentArr = containerObj.arr("comment")
                val mainObj: JsonObject
                val embeddedPreviewSubs: List<CachedSubReply>

                if (wrappedCommentArr != null && wrappedCommentArr.size() > 0 && wrappedCommentArr[0].isJsonObject) {
                    mainObj = wrappedCommentArr[0].asJsonObject
                    val previewList = mutableListOf<CachedSubReply>()
                    for (j in 1 until wrappedCommentArr.size()) {
                        val subElem = wrappedCommentArr[j]
                        if (subElem != null && subElem.isJsonObject) {
                            parseSingleSubReply(subElem.asJsonObject, j)?.let { previewList.add(it) }
                        }
                    }
                    embeddedPreviewSubs = previewList
                } else {
                    mainObj = containerObj
                    val subArr = containerObj.arr("sub_comments") ?: containerObj.arr("reply_list")
                    embeddedPreviewSubs = if (subArr != null) parseSubReplyArray(subArr) else emptyList()
                }

                val cId = mainObj.str("comment_id")
                    .ifBlank { mainObj.str("commentid") }
                    .ifBlank { mainObj.str("id") }
                    .ifBlank { containerObj.str("comment_id") }
                    .ifBlank { containerObj.str("commentid") }
                if (cId.isBlank()) continue

                val parsedFloorNo = mainObj.intVal("floor_num", "floor")
                    .takeIf { it > 0 }
                    ?: containerObj.intVal("floor_num", "floor")
                val rawText = mainObj.str("text").ifBlank { mainObj.str("content") }
                val cText = cleanCommentHtml(rawText)
                val cAuthor = mainObj.obj("user")?.str("username").orEmpty()
                val isOp = mainObj.boolFlag("is_link_owner")
                val likeCount = mainObj.intVal("praise_num", "likes", "score", "like_num")
                val commentImages = extractImageUrlsFromObject(mainObj, listOf(rawText))
                val hasMedia = commentImages.isNotEmpty() || hasNonEmptyMediaField(mainObj)

                synchronized(map) {
                    val existing = map[cId]
                    if (existing != null || map.size < MAX_COMMENTS_PER_POST) {
                        val floorNo = if (parsedFloorNo > 0) parsedFloorNo else (existing?.floorNo ?: (map.size + 1))
                        val mergedImages = ((existing?.imageUrls.orEmpty()) + commentImages)
                            .distinct()
                            .take(MAX_IMAGES_PER_ITEM)
                        val mergedSubs = ArrayList<CachedSubReply>((existing?.subReplies?.size ?: 0) + embeddedPreviewSubs.size)
                        if (existing != null) {
                            mergeSubRepliesInto(mergedSubs, existing.subReplies)
                        }
                        mergeSubRepliesInto(mergedSubs, embeddedPreviewSubs)

                        map[cId] = CachedComment(
                            commentId = cId,
                            floorNo = floorNo,
                            author = cAuthor.ifBlank { existing?.author.orEmpty() },
                            content = cText.ifBlank { existing?.content.orEmpty() },
                            likeCount = maxOf(likeCount, existing?.likeCount ?: 0),
                            isOp = isOp || (existing?.isOp == true),
                            hasMedia = hasMedia || mergedImages.isNotEmpty() || (existing?.hasMedia == true),
                            imageUrls = mergedImages,
                            subReplies = mergedSubs
                        )
                    }
                }
            }
            logI("已缓存评论列表: linkId=$linkId, 当前总楼层=${synchronized(map) { map.size }}")
        }
    }

    private fun hasNonEmptyMediaField(obj: JsonObject): Boolean {
        val keys = listOf("imgs", "images", "img_list", "pics", "pic", "media")
        for (key in keys) {
            val elem = obj.get(key) ?: continue
            if (elem.isJsonNull) continue
            if (elem.isJsonArray && elem.asJsonArray.size() > 0) return true
            if (elem.isJsonObject && elem.asJsonObject.size() > 0) return true
            if (elem.isJsonPrimitive && runCatching { elem.asString.isNotBlank() }.getOrDefault(false)) return true
        }
        return false
    }

    private fun parseSingleSubReply(sObj: JsonObject, index: Int): CachedSubReply? {
        val sId = sObj.str("comment_id").ifBlank { sObj.str("commentid") }.ifBlank { sObj.str("id") }
        val rawText = sObj.str("text").ifBlank { sObj.str("content") }
        val sText = cleanCommentHtml(rawText)
        val sAuthor = sObj.obj("user")?.str("username").orEmpty()
        val sOp = sObj.boolFlag("is_link_owner")
        val rUser = sObj.obj("reply_user") ?: sObj.obj("reply_to_user") ?: sObj.obj("to_user")
        val replyToFromObj = rUser?.let { it.str("username").ifBlank { it.str("name") } }.orEmpty()
        val replyTo = replyToFromObj
            .ifBlank { sObj.str("reply_user_name") }
            .ifBlank { sObj.str("reply_to") }
        val images = extractImageUrlsFromObject(sObj, listOf(rawText))
        val hasMedia = images.isNotEmpty() || hasNonEmptyMediaField(sObj)

        if (sId.isBlank() && sText.isBlank() && !hasMedia) return null
        return CachedSubReply(
            subIndex = index,
            replyId = sId,
            author = sAuthor,
            content = sText,
            isOp = sOp,
            replyTo = replyTo,
            hasMedia = hasMedia,
            imageUrls = images
        )
    }

    private fun parseSubReplyArray(subArray: JsonArray): List<CachedSubReply> {
        val list = mutableListOf<CachedSubReply>()
        for (j in 0 until subArray.size()) {
            val elem = subArray[j]
            if (elem != null && elem.isJsonObject) {
                parseSingleSubReply(elem.asJsonObject, list.size + 1)?.let { list.add(it) }
            }
        }
        return list
    }

    private fun mergeSubRepliesInto(target: MutableList<CachedSubReply>, incoming: List<CachedSubReply>) {
        if (incoming.isEmpty() || target.size >= MAX_SUB_REPLIES_PER_FLOOR) return
        val existingIds = HashSet<String>(target.size)
        val existingFallbackKeys = HashSet<String>(target.size)
        for (item in target) {
            if (item.replyId.isNotBlank()) {
                existingIds.add(item.replyId)
            } else {
                existingFallbackKeys.add("${item.author}\u0000${item.content}")
            }
        }
        val toAdd = ArrayList<CachedSubReply>()
        var nextIdx = target.size + 1
        for (item in incoming) {
            if (target.size + toAdd.size >= MAX_SUB_REPLIES_PER_FLOOR) break
            val isDup = if (item.replyId.isNotBlank()) {
                !existingIds.add(item.replyId)
            } else {
                !existingFallbackKeys.add("${item.author}\u0000${item.content}")
            }
            if (!isDup) {
                toAdd.add(item.copy(subIndex = nextIdx++))
            }
        }
        if (toAdd.isNotEmpty()) {
            target.addAll(toAdd)
        }
    }

    private fun parseSubComments(url: String, jsonStr: String) {
        val parsedRoot = JsonParser.parseString(jsonStr)
        if (!parsedRoot.isJsonObject) return
        val root = parsedRoot.asJsonObject
        val result = root.obj("result") ?: root.obj("data") ?: root
        val subArray = result.arr("sub_comments") ?: result.arr("comments") ?: return

        val rootCommentId = result.str("comment_id")
            .ifBlank { result.str("commentid") }
            .ifBlank { result.str("root_comment_id") }
            .ifBlank { COMMENT_ID_REGEX.find(url)?.groupValues?.getOrNull(1).orEmpty() }
        if (rootCommentId.isBlank()) return

        val linkId = result.str("link_id")
            .ifBlank { LINK_ID_REGEX.find(url)?.groupValues?.getOrNull(1).orEmpty() }
            .ifBlank { lastActiveLinkId }

        val incoming = parseSubReplyArray(subArray)
        if (incoming.isEmpty()) return

        // 在同一把 map 锁下查找并合并，彻底避免与 parsePostAndComments 的覆盖写丢失更新竞态
        val primaryMap = if (linkId.isNotBlank()) commentsCache.get(linkId) else null
        if (primaryMap != null && mergeSubRepliesIntoMap(primaryMap, rootCommentId, incoming)) {
            return
        }
        for (map in commentsCache.snapshotValues()) {
            if (map !== primaryMap && mergeSubRepliesIntoMap(map, rootCommentId, incoming)) {
                return
            }
        }
    }

    private fun mergeSubRepliesIntoMap(
        map: LinkedHashMap<String, CachedComment>,
        rootCommentId: String,
        incoming: List<CachedSubReply>
    ): Boolean {
        synchronized(map) {
            val targetComment = map[rootCommentId] ?: return false
            mergeSubRepliesInto(targetComment.subReplies, incoming)
            logI("已补齐楼中楼: rootId=$rootCommentId, 楼中楼数=${targetComment.subReplies.size}")
            return true
        }
    }

    fun getPost(linkId: String): CachedPost? =
        if (linkId.isBlank()) null else postCache.get(linkId)

    fun getComments(linkId: String): List<CachedComment> {
        if (linkId.isBlank()) return emptyList()
        val map = commentsCache.get(linkId) ?: return emptyList()
        return synchronized(map) {
            map.values.map { c -> c.copy(subReplies = ArrayList(c.subReplies)) }
        }
    }

    /** 记录宿主当前帖子使用的评论排序参数；若发生切换，清空旧排序下的评论缓存避免混排 */
    fun recordSortFilter(linkId: String, sortFilter: String) {
        if (linkId.isBlank()) return
        val normalized = sortFilter.trim().ifBlank { "0" }
        val prev = sortFilterCache.get(linkId)
        sortFilterCache.put(linkId, normalized)
        if (prev != null && prev != normalized) {
            commentsCache.remove(linkId)
            logI("帖子 [$linkId] 排序切换 ($prev -> $normalized)，已清空旧排序评论缓存")
        } else {
            logI("记录帖子排序: linkId=$linkId, sortFilter=$normalized")
        }
    }

    fun getSortFilter(linkId: String): String {
        if (linkId.isBlank()) return "0"
        return sortFilterCache.get(linkId)?.takeIf { it.isNotBlank() } ?: "0"
    }

    /** 记录宿主当前帖子“只看楼主”状态；切换时同样清空旧评论缓存 */
    fun recordOwnerOnly(linkId: String, ownerOnly: String) {
        if (linkId.isBlank()) return
        val normalized = if (ownerOnly.trim() == "1" || ownerOnly.equals("true", ignoreCase = true)) "1" else "0"
        val prev = ownerOnlyCache.get(linkId)
        ownerOnlyCache.put(linkId, normalized)
        if (prev != null && prev != normalized) {
            commentsCache.remove(linkId)
            logI("帖子 [$linkId] 只看楼主切换 ($prev -> $normalized)，已清空旧评论缓存")
        }
    }

    fun getOwnerOnly(linkId: String): String {
        if (linkId.isBlank()) return "0"
        return ownerOnlyCache.get(linkId)?.takeIf { it.isNotBlank() } ?: "0"
    }

    /** 诊断信息摘要（不含任何帖子敏感内容） */
    fun diagnosticsSummary(): String =
        "posts=${postCache.size()}, commentBuckets=${commentsCache.size()}, lastLinkId=${if (lastActiveLinkId.isNotBlank()) "yes(len=${lastActiveLinkId.length})" else "<empty>"}"
}
