package io.github.yilink1.heyboxai.hook

import android.util.Log
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 宿主内存对象反射提取适配器（集中封装所有 LinkPostModel / Comment / Media 反射访问）。
 *
 * 缓存每个类的 0 参公开 Method 映射，避免在 500 楼遍历热路径上反复调用 `Class.getMethods()` 产生大量数组分配。
 */
internal object HostPostReflector {

    private const val TAG = "HeyboxAI_Reflector"
    private val DIGITS_REGEX = Regex("""\d+""")

    private val zeroArgMethodsCache = ConcurrentHashMap<Class<*>, Map<String, Method>>()
    private val zeroArgMethodsLowerCache = ConcurrentHashMap<Class<*>, Map<String, Method>>()

    private val LIKE_GETTERS = arrayOf("getPraise_num", "getLike_num", "getPraise", "getLikes", "getLike", "getScore")
    private val MEDIA_GETTERS = arrayOf("getImgs", "getImages", "getPic", "getPics", "getMedia", "getImg_list")
    private val OWNER_GETTERS = arrayOf("is_link_owner", "isLinkOwner", "getIs_link_owner", "isOwner")
    private val URL_GETTERS = arrayOf(
        "getOrigin_url", "getOriginUrl", "getUrl", "getImg_url", "getImgUrl",
        "getImg", "getThumb_url", "getThumbUrl", "getThumb", "getSrc"
    )
    private val REPLY_USER_GETTERS = arrayOf("getReply_user", "getReplyUser", "getReply_to_user", "getReplyToUser", "getTo_user", "getToUser")
    private val REPLY_NAME_GETTERS = arrayOf("getReply_user_name", "getReplyUserName", "getReply_to", "getReplyTo")

    data class ReflectedPostBody(
        val title: String,
        val bodyText: String,
        val pageUrl: String,
        val imageUrls: List<String>
    )

    private fun zeroArgMethods(clazz: Class<*>): Map<String, Method> =
        zeroArgMethodsCache.computeIfAbsent(clazz) { cls ->
            val map = HashMap<String, Method>()
            for (m in cls.methods) {
                if (m.parameterCount == 0 && !map.containsKey(m.name)) {
                    map[m.name] = m
                }
            }
            map
        }

    private fun zeroArgMethodsLower(clazz: Class<*>): Map<String, Method> =
        zeroArgMethodsLowerCache.computeIfAbsent(clazz) { cls ->
            val map = HashMap<String, Method>()
            for ((name, m) in zeroArgMethods(cls)) {
                val lower = name.lowercase(Locale.ROOT)
                if (!map.containsKey(lower)) map[lower] = m
            }
            map
        }

    fun invokeZeroArg(target: Any?, methodName: String): Any? {
        if (target == null) return null
        val m = zeroArgMethods(target.javaClass)[methodName] ?: return null
        return runCatching { m.invoke(target) }.getOrNull()
    }

    fun getFieldOrMethod(target: Any?, name: String): Any? {
        if (target == null) return null
        zeroArgMethods(target.javaClass)[name]?.let { m ->
            return runCatching { m.invoke(target) }.getOrNull()
        }
        return try {
            var cur: Class<*>? = target.javaClass
            while (cur != null && cur != Any::class.java) {
                val f = cur.declaredFields.firstOrNull { it.name == name }
                if (f != null) {
                    f.isAccessible = true
                    return f.get(target)
                }
                cur = cur.superclass
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun extractPostBody(model: Any): ReflectedPostBody {
        var postTitle = ""
        val bodySb = StringBuilder()
        var pageUrl = ""
        val images = LinkedHashSet<String>()

        try {
            val postSection = invokeZeroArg(model, "getPostContentSection")
                ?: return ReflectedPostBody("", "", "", emptyList())
            val contentObj = invokeZeroArg(postSection, "getContent")
                ?: return ReflectedPostBody("", "", "", emptyList())

            postTitle = (invokeZeroArg(contentObj, "getTitle") as? String)?.trim().orEmpty()
            if (postTitle.isBlank()) {
                postTitle = findStringProperty(contentObj, listOf("title", "postTitle")).orEmpty()
            }

            var paragraphs: List<*>? = null
            for (mName in listOf("getContentModelList", "getImageTextContentModels")) {
                val list = invokeZeroArg(contentObj, mName) as? List<*>
                if (!list.isNullOrEmpty()) {
                    paragraphs = list
                    break
                }
            }

            if (!paragraphs.isNullOrEmpty()) {
                for (p in paragraphs) {
                    if (p != null) {
                        collectReflectiveUrls(p, images)
                        val text = extractTextFromParagraph(p, images)
                        if (!text.isNullOrBlank()) {
                            bodySb.append(text).append("\n\n")
                        }
                    }
                }
            }

            if (bodySb.isBlank()) {
                for (target in listOf(contentObj, postSection)) {
                    for (mName in listOf("getHtml", "getContent", "getRawContent", "getArticle", "getBody", "getDesc", "getText")) {
                        val res = invokeZeroArg(target, mName)
                        if (res is String && res.isNotBlank()) {
                            images.addAll(HtmlCleaner.extractImgTagUrls(res))
                            val cleaned = HtmlCleaner.cleanHtml(res)
                            if (cleaned.isNotBlank()) {
                                bodySb.append(cleaned).append("\n\n")
                                break
                            }
                        }
                    }
                    if (bodySb.isNotBlank()) break
                }
            }

            // 收集主楼媒体字段图片 URL
            for (target in listOf(contentObj, postSection, model)) {
                for (imgUrl in extractCommentImageUrls(target)) {
                    if (images.size >= 12) break
                    images.add(imgUrl)
                }
            }

            pageUrl = findStringProperty(contentObj, listOf("pageUrl", "url", "link", "webUrl", "sourceUrl"))
                ?: findStringProperty(model, listOf("pageUrl", "url", "link", "webUrl", "sourceUrl"))
                ?: ""
        } catch (e: Throwable) {
            Log.e(TAG, "Error in extractPostBody", e)
        }

        return ReflectedPostBody(
            title = postTitle,
            bodyText = bodySb.toString().trim(),
            pageUrl = PostPromptFormatter.sanitizePageUrl(pageUrl),
            imageUrls = images.take(12)
        )
    }

    private fun extractTextFromParagraph(p: Any, imagesOut: LinkedHashSet<String>): String? {
        for (mName in listOf("getText", "getHtml", "getContent", "getRawText", "getDesc", "getDescription", "getTitle")) {
            val res = invokeZeroArg(p, mName)
            if (res is String && res.isNotBlank()) {
                imagesOut.addAll(HtmlCleaner.extractImgTagUrls(res))
                val cleaned = HtmlCleaner.cleanHtml(res)
                if (cleaned.isNotBlank()) return cleaned
            }
        }
        var cur: Class<*>? = p.javaClass
        while (cur != null && cur != Any::class.java) {
            for (fName in listOf("text", "html", "content", "desc", "description")) {
                try {
                    val f = cur.declaredFields.firstOrNull { it.name == fName }
                    if (f != null) {
                        f.isAccessible = true
                        val res = f.get(p)
                        if (res is String && res.isNotBlank()) {
                            imagesOut.addAll(HtmlCleaner.extractImgTagUrls(res))
                            val cleaned = HtmlCleaner.cleanHtml(res)
                            if (cleaned.isNotBlank()) return cleaned
                        }
                    }
                } catch (_: Throwable) {}
            }
            cur = cur.superclass
        }
        return null
    }

    fun findStringProperty(target: Any, names: List<String>): String? {
        val lowerMap = zeroArgMethodsLower(target.javaClass)
        for (name in names) {
            val getterKey = ("get$name").lowercase(Locale.ROOT)
            val m = lowerMap[getterKey]
            if (m != null) {
                val res = (runCatching { m.invoke(target) }.getOrNull() as? String)?.trim()
                if (!res.isNullOrBlank()) return res
            }
            var cur: Class<*>? = target.javaClass
            while (cur != null && cur != Any::class.java) {
                val f = cur.declaredFields.firstOrNull { it.name.equals(name, ignoreCase = true) }
                if (f != null) {
                    try {
                        f.isAccessible = true
                        val res = (f.get(target) as? String)?.trim()
                        if (!res.isNullOrBlank()) return res
                    } catch (_: Throwable) {}
                }
                cur = cur.superclass
            }
        }
        return null
    }

    fun extractTotalCommentCount(model: Any?): Int {
        if (model == null) return 0
        try {
            val interactStats = invokeZeroArg(model, "getInteractStats")
                ?: invokeZeroArg(model, "getStats")
            val commentSection = invokeZeroArg(model, "getCommentSection")
            val targets = listOfNotNull(interactStats, commentSection, model)
            for (t in targets) {
                for ((lowerName, m) in zeroArgMethodsLower(t.javaClass)) {
                    if (lowerName.contains("commentcnt") || lowerName.contains("commentcount") ||
                        lowerName.contains("commentnum") || lowerName.contains("replynum") ||
                        lowerName.contains("totalcomment")
                    ) {
                        val v = runCatching { m.invoke(t) }.getOrNull()
                        if (v is Number && v.toInt() > 0) return v.toInt()
                    }
                }
            }
        } catch (_: Throwable) {}
        return 0
    }

    fun extractPostComments(model: Any, outList: MutableList<Any>) {
        try {
            val commentSection = invokeZeroArg(model, "getCommentSection") ?: return
            val comments = invokeZeroArg(commentSection, "getPostComments") as? List<*> ?: return
            for (c in comments) {
                if (c != null) outList.add(c)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Error in extractPostComments", e)
        }
    }

    fun parseFloorComment(
        commentsObj: Any,
        fallbackFloor: Int,
        enrichedMap: Map<String, List<SubCommentEnricher.EnrichedReply>>
    ): ProcessedFloor? {
        return try {
            val commentList = getCommentList(commentsObj) ?: return null
            if (commentList.isEmpty()) return null

            val main = commentList[0] ?: return null
            val floorCommentId = getCommentId(main)
            val user = getCommentAuthor(main)
            val rawText = getCommentRawText(main)
            val text = HtmlCleaner.cleanCommentHtml(rawText)
            val originalFloorNo = getCommentFloorNumber(main, fallbackFloor)
            val likeCount = getCommentLikeCount(main)
            val isOp = isCommentLinkOwner(main)
            val mainImages = extractCommentImageUrls(main, rawText)
            val hasMedia = mainImages.isNotEmpty() || hasCommentMedia(main)

            val subReplies = mutableListOf<ProcessedSubReply>()
            val enrichedList = if (floorCommentId.isNotBlank()) enrichedMap[floorCommentId] else null
            if (!enrichedList.isNullOrEmpty()) {
                for ((idx, reply) in enrichedList.withIndex()) {
                    subReplies.add(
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
                    )
                }
            } else {
                var subIdx = 1
                for (i in 1 until commentList.size) {
                    val reply = commentList[i] ?: continue
                    val replyUser = getCommentAuthor(reply)
                    val replyRawText = getCommentRawText(reply)
                    val replyText = HtmlCleaner.cleanCommentHtml(replyRawText)
                    val replyId = getCommentId(reply)
                    val replyIsOp = isCommentLinkOwner(reply)
                    val replyTo = getCommentReplyTo(reply)
                    val replyImages = extractCommentImageUrls(reply, replyRawText)
                    val replyHasMedia = replyImages.isNotEmpty() || hasCommentMedia(reply)
                    val effectiveText = when {
                        replyText.isNotBlank() -> replyText
                        replyHasMedia -> "[含图片]"
                        else -> ""
                    }
                    if (effectiveText.isNotBlank()) {
                        subReplies.add(
                            ProcessedSubReply(
                                subIndex = subIdx++,
                                commentId = replyId,
                                author = replyUser,
                                text = effectiveText,
                                isOp = replyIsOp,
                                replyTo = replyTo,
                                hasMedia = replyHasMedia,
                                imageUrls = replyImages
                            )
                        )
                    }
                }
            }

            ProcessedFloor(
                originalFloorNo = originalFloorNo,
                commentId = floorCommentId,
                author = user,
                text = if (text.isNotBlank()) text else if (hasMedia) "[含图片]" else "",
                likeCount = likeCount,
                isOp = isOp,
                hasMedia = hasMedia,
                imageUrls = mainImages,
                subReplies = subReplies
            )
        } catch (e: Throwable) {
            Log.e(TAG, "Error parsing comment obj", e)
            null
        }
    }

    fun getCommentList(commentsObj: Any?): List<*>? =
        invokeZeroArg(commentsObj, "getComment") as? List<*>

    fun getCommentId(obj: Any?): String {
        if (obj == null) return ""
        val direct = invokeZeroArg(obj, "getCommentid")?.toString()?.trim()
        if (!direct.isNullOrBlank()) return direct
        val commentList = getCommentList(obj)
        if (!commentList.isNullOrEmpty()) {
            val id = invokeZeroArg(commentList[0], "getCommentid")?.toString()?.trim()
            if (!id.isNullOrBlank()) return id
        }
        return ""
    }

    private fun getCommentFloorNumber(comment: Any, fallbackIndex: Int): Int {
        val res = invokeZeroArg(comment, "getFloor_num")?.toString().orEmpty()
        val digits = DIGITS_REGEX.find(res)?.value?.toIntOrNull()
        return if (digits != null && digits > 0) digits else fallbackIndex
    }

    private fun getCommentLikeCount(comment: Any?): Int {
        if (comment == null) return 0
        val methods = zeroArgMethods(comment.javaClass)
        var best = 0
        for (name in LIKE_GETTERS) {
            val m = methods[name] ?: continue
            val res = runCatching { m.invoke(comment) }.getOrNull()
            val parsed = when (res) {
                is Number -> res.toInt()
                is String -> res.trim().toIntOrNull() ?: 0
                else -> 0
            }
            if (parsed > best) best = parsed
        }
        return best
    }

    fun hasCommentMedia(comment: Any?): Boolean {
        if (comment == null) return false
        val methods = zeroArgMethods(comment.javaClass)
        for (name in MEDIA_GETTERS) {
            val m = methods[name] ?: continue
            val res = runCatching { m.invoke(comment) }.getOrNull()
            if (res is Collection<*> && res.isNotEmpty()) return true
            if (res is Array<*> && res.isNotEmpty()) return true
            if (res is String && res.isNotBlank()) return true
        }
        return false
    }

    fun isCommentLinkOwner(comment: Any?): Boolean {
        if (comment == null) return false
        val methods = zeroArgMethods(comment.javaClass)
        for (name in OWNER_GETTERS) {
            val m = methods[name] ?: continue
            val res = runCatching { m.invoke(comment) }.getOrNull()
            if (res == true || res == "1" || res == 1) return true
        }
        return false
    }

    fun getCommentAuthor(comment: Any?): String {
        if (comment == null) return "用户"
        val userObj = invokeZeroArg(comment, "getUser") ?: return "用户"
        return invokeZeroArg(userObj, "getUsername")?.toString()?.takeIf { it.isNotBlank() } ?: "用户"
    }

    fun getCommentRawText(comment: Any?): String {
        if (comment == null) return ""
        return invokeZeroArg(comment, "getText")?.toString() ?: ""
    }

    fun getCommentReplyTo(comment: Any?): String {
        if (comment == null) return ""
        val methods = zeroArgMethods(comment.javaClass)
        for (name in REPLY_USER_GETTERS) {
            val m = methods[name] ?: continue
            val uObj = runCatching { m.invoke(comment) }.getOrNull() ?: continue
            val uName = invokeZeroArg(uObj, "getUsername")?.toString()
                ?: invokeZeroArg(uObj, "getName")?.toString()
            if (!uName.isNullOrBlank()) return uName
        }
        for (name in REPLY_NAME_GETTERS) {
            val m = methods[name] ?: continue
            val res = runCatching { m.invoke(comment) }.getOrNull()?.toString()
            if (!res.isNullOrBlank()) return res
        }
        return ""
    }

    fun extractCommentImageUrls(comment: Any?, rawText: String = ""): List<String> {
        val urls = LinkedHashSet<String>()
        if (rawText.isNotBlank()) {
            urls.addAll(HtmlCleaner.extractImgTagUrls(rawText))
        }
        if (comment == null) return urls.toList()
        val methods = zeroArgMethods(comment.javaClass)
        for (name in MEDIA_GETTERS) {
            val m = methods[name] ?: continue
            val res = runCatching { m.invoke(comment) }.getOrNull() ?: continue
            collectReflectiveUrls(res, urls)
        }
        return urls.take(8)
    }

    fun collectReflectiveUrls(value: Any?, out: LinkedHashSet<String>) {
        if (value == null || out.size >= 8) return
        when (value) {
            is String -> {
                val s = value.trim()
                if (s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true)) {
                    out.add(s)
                }
            }
            is Collection<*> -> {
                for (item in value) {
                    if (out.size >= 8) break
                    collectReflectiveUrls(item, out)
                }
            }
            is Array<*> -> {
                for (item in value) {
                    if (out.size >= 8) break
                    collectReflectiveUrls(item, out)
                }
            }
            else -> {
                val methods = zeroArgMethods(value.javaClass)
                for (g in URL_GETTERS) {
                    val m = methods[g] ?: continue
                    val u = (runCatching { m.invoke(value) }.getOrNull() as? String)?.trim()
                    if (!u.isNullOrBlank() && (u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true))) {
                        out.add(u)
                        return
                    }
                }
            }
        }
    }
}
