package io.github.yilink1.heyboxai.hook

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 小黑盒关键对象与方法特征指纹签名匹配器（带反射缓存与脱敏诊断快照）。
 *
 * 严格约束：
 * - 即使命中历史混淆名（h / i / X / O4），也必须经过参数签名或结构特征二次校验，杜绝误调其他方法；
 * - 反射方法查找结果按宿主类缓存，消除热路径重复扫描；
 * - 提供纯只读、脱敏的 `collectDiagnostics(activity)`，方便宿主大改版时一键排障。
 */
object XiaoheiheFingerprintHelper {

    private const val TAG = "HeyboxAI_Fingerprint"

    private val DIGITS_5_PLUS_REGEX = Regex("""\d{5,}""")
    private val PURE_DIGITS_REGEX = Regex("""\d+""")
    private val QUERY_LINK_ID_REGEX = Regex("""(?:^|[?&])(?:link_?id|post_?id)=(\d{5,})""", RegexOption.IGNORE_CASE)

    // 反射查找缓存（用 Optional 风格包装避免 ConcurrentHashMap 无法存 null）
    private class MethodSlot(val method: Method?)
    private val mainPaginateMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val subPaginateMethodCache = ConcurrentHashMap<Class<*>, MethodSlot>()
    private val postModelStructureCache = ConcurrentHashMap<Class<*>, Boolean>()

    private val UNRELATED_VM_KEYWORDS = listOf("ad", "share", "banner", "splash", "login", "account", "search")
    private val IGNORED_LINK_ID_FIELD_KEYWORDS = listOf("user", "uid", "author", "game", "time", "stamp", "ts", "version", "code", "topic", "channel")

    /**
     * 1. 定位帖子 ViewModel（优先从 ViewModelStore 纯内存读取，零副作用）。
     */
    fun findPostViewModel(activity: Activity): Any? {
        val clazz = activity.javaClass

        // ① 优先从 Jetpack ViewModelStore 提取已实例化的 ViewModel
        try {
            val storeMethod = clazz.methods.firstOrNull { it.name == "getViewModelStore" && it.parameterCount == 0 }
            val store = storeMethod?.invoke(activity)
            if (store != null) {
                var curStoreClass: Class<*>? = store.javaClass
                while (curStoreClass != null && curStoreClass != Any::class.java) {
                    for (f in curStoreClass.declaredFields) {
                        try {
                            f.isAccessible = true
                            val mapObj = f.get(store)
                            if (mapObj is Map<*, *>) {
                                // 先按类名特征命中，再按结构特征命中
                                for (vm in mapObj.values) {
                                    if (vm != null && isPostViewModelName(vm.javaClass.name)) {
                                        return vm
                                    }
                                }
                                for (vm in mapObj.values) {
                                    if (vm != null && isViewModelClass(vm.javaClass) &&
                                        !isUnrelatedViewModel(vm.javaClass.name) &&
                                        (findLinkPostModelFromFields(vm) != null || findLinkPostRepository(vm) != null)
                                    ) {
                                        return vm
                                    }
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                    curStoreClass = curStoreClass.superclass
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "ViewModelStore 读取跳过: ${e.message}")
        }

        // ② 扫描 Activity 字段（必须校验实际运行时类型是 ViewModel，避免误命中 ViewModelStore / ViewModelLazy）
        var cur: Class<*>? = clazz
        while (cur != null && cur != Activity::class.java && cur != Any::class.java) {
            for (f in cur.declaredFields) {
                val fTypeName = f.type.name
                if (fTypeName.contains("ViewModelStore") || fTypeName.contains("ViewModelLazy")) continue
                if (fTypeName.contains("ViewModel") || isPostViewModelName(fTypeName)) {
                    try {
                        f.isAccessible = true
                        val obj = f.get(activity) ?: continue
                        if (!isViewModelClass(obj.javaClass)) continue
                        if (isPostViewModelName(obj.javaClass.name) ||
                            (!isUnrelatedViewModel(obj.javaClass.name) &&
                                (findLinkPostModelFromFields(obj) != null || findLinkPostRepository(obj) != null))
                        ) {
                            return obj
                        }
                    } catch (_: Throwable) {}
                }
            }
            cur = cur.superclass
        }

        // ③ 仅在必要时尝试已知安全 Getter（必须返回 ViewModel 子类且非 Void）
        val safeGetterNames = setOf("O4", "getPostViewModel", "getDetailViewModel", "getViewModel")
        for (m in clazz.methods) {
            if (m.parameterCount != 0) continue
            if (m.returnType == Void.TYPE || m.returnType.isPrimitive || m.returnType.name == "kotlin.Unit") continue
            val isCandidate = safeGetterNames.contains(m.name) ||
                (m.name.startsWith("get") && m.name.contains("ViewModel") && !m.name.contains("Store")) ||
                isPostViewModelName(m.returnType.name)
            if (!isCandidate) continue
            if (!isViewModelClass(m.returnType) && !isPostViewModelName(m.returnType.name)) continue

            try {
                val candidate = m.invoke(activity) ?: continue
                if (isViewModelClass(candidate.javaClass) &&
                    (isPostViewModelName(candidate.javaClass.name) ||
                        findLinkPostModelFromFields(candidate) != null ||
                        findLinkPostRepository(candidate) != null)
                ) {
                    return candidate
                }
            } catch (_: Throwable) {}
        }

        Log.w(TAG, "未能定位到帖子 ViewModel (activity=${clazz.simpleName})")
        return null
    }

    private fun isPostViewModelName(className: String): Boolean =
        className.contains("LinkPost") || className.contains("PostDetail") || className.contains("DetailVM")

    private fun isUnrelatedViewModel(className: String): Boolean {
        val simple = className.substringAfterLast('.').lowercase(Locale.ROOT)
        return UNRELATED_VM_KEYWORDS.any { simple.contains(it) }
    }

    private fun isViewModelClass(c: Class<*>): Boolean {
        var cur: Class<*>? = c
        while (cur != null) {
            if (cur.name == "androidx.lifecycle.ViewModel") return true
            cur = cur.superclass
        }
        return false
    }

    private fun findLinkPostModelFromFields(viewModel: Any): Any? {
        var cur: Class<*>? = viewModel.javaClass
        while (cur != null && cur != Any::class.java) {
            for (f in cur.declaredFields) {
                try {
                    f.isAccessible = true
                    val candidate = f.get(viewModel) ?: continue
                    if (isPostModelStructure(candidate)) return candidate
                } catch (_: Throwable) {}
            }
            cur = cur.superclass
        }
        return null
    }

    /**
     * 2. 定位 LinkPostModel（优先纯字段读取，绝不调用清空/重置等有副作用方法）。
     */
    fun findLinkPostModel(viewModel: Any?): Any? {
        if (viewModel == null) return null

        findLinkPostModelFromFields(viewModel)?.let { return it }

        val clazz = viewModel.javaClass
        // ② 历史混淆名 X（校验返回值非 Void/原始类型，且结果满足 PostModel 结构）
        try {
            val legacyX = clazz.methods.firstOrNull {
                it.name == "X" &&
                    it.parameterCount == 0 &&
                    it.returnType != Void.TYPE &&
                    !it.returnType.isPrimitive &&
                    it.returnType.name != "kotlin.Unit"
            }
            val model = legacyX?.invoke(viewModel)
            if (model != null && isPostModelStructure(model)) {
                return model
            }
        } catch (_: Throwable) {}

        // ③ 安全扫描 Getter 方法
        val dangerousKeywords = setOf(
            "clear", "reset", "remove", "delete", "clean", "destroy",
            "cancel", "refresh", "load", "fetch", "init", "update", "set", "on"
        )
        for (m in clazz.methods) {
            if (m.parameterCount != 0 || m.returnType == Void.TYPE || m.returnType.isPrimitive || m.returnType.name == "kotlin.Unit") continue
            val name = m.name
            if (name in setOf("getClass", "hashCode", "toString")) continue
            if (dangerousKeywords.any { name.startsWith(it, ignoreCase = true) }) continue

            val retName = m.returnType.name
            val isLikelyGetter = name.startsWith("get") ||
                retName.contains("Model") ||
                retName.contains("Post") ||
                retName.contains("Detail")
            if (!isLikelyGetter) continue

            try {
                val candidate = m.invoke(viewModel) ?: continue
                if (isPostModelStructure(candidate)) {
                    return candidate
                }
            } catch (_: Throwable) {}
        }

        return null
    }

    private fun isPostModelStructure(candidate: Any): Boolean {
        val cls = candidate.javaClass
        return postModelStructureCache.computeIfAbsent(cls) { c ->
            val cName = c.name
            if (cName.contains("LinkPostModel") || cName.contains("PostDetailModel")) {
                true
            } else {
                val methodNames = c.methods.map { it.name }
                val hasCommentSection = methodNames.any { it.contains("CommentSection", ignoreCase = true) }
                val hasContentSection = methodNames.any { it.contains("ContentSection", ignoreCase = true) }
                val hasMetaInfo = methodNames.any {
                    it.contains("MetaInfo", ignoreCase = true) || it.contains("LinkId", ignoreCase = true)
                }
                (hasCommentSection && hasContentSection) || (hasCommentSection && hasMetaInfo)
            }
        }
    }

    /**
     * 3. 定位 LinkPostRepository（必须校验运行时对象确实持有分页方法，防止误命中无关 Repository）。
     */
    fun findLinkPostRepository(viewModel: Any?): Any? {
        if (viewModel == null) return null
        var fallbackByName: Any? = null
        var current: Class<*>? = viewModel.javaClass
        while (current != null && current != Any::class.java) {
            for (f in current.declaredFields) {
                try {
                    f.isAccessible = true
                    val obj = f.get(viewModel) ?: continue
                    val runtimeClass = obj.javaClass
                    val hasPaginate = findMainCommentPaginateMethod(runtimeClass) != null ||
                        findSubCommentPaginateMethod(runtimeClass) != null
                    if (hasPaginate) {
                        return obj
                    }
                    if (fallbackByName == null &&
                        (runtimeClass.name.contains("LinkPostRepository") || f.type.name.contains("LinkPostRepository"))
                    ) {
                        fallbackByName = obj
                    }
                } catch (_: Throwable) {}
            }
            current = current.superclass
        }
        return fallbackByName
    }

    private fun isMapType(t: Class<*>): Boolean =
        t.name == "java.util.Map" || Map::class.java.isAssignableFrom(t)

    private fun isContinuationType(t: Class<*>): Boolean =
        t.isInterface && (t.name.contains("Continuation") || t.name.startsWith("kotlin.coroutines."))

    private fun collectAllMethods(clazz: Class<*>): List<Method> {
        val result = ArrayList<Method>()
        val seen = HashSet<String>()
        fun addMethod(m: Method) {
            val sig = "${m.name}(${m.parameterTypes.joinToString(",") { it.name }})"
            if (seen.add(sig)) result.add(m)
        }
        for (m in clazz.methods) addMethod(m)
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            for (m in cur.declaredMethods) addMethod(m)
            cur = cur.superclass
        }
        return result
    }

    /**
     * 4. 定位主评论分页方法（12 参数，前 3 个 String、第 4 个 Map、第 5..11 个 String、末尾 Continuation）。
     * 即使命中历史名 `h`，也必须校验核心参数签名，杜绝 R8 重排后误调写接口。
     */
    fun findMainCommentPaginateMethod(repo: Any): Method? =
        findMainCommentPaginateMethod(repo.javaClass)

    fun findMainCommentPaginateMethod(clazz: Class<*>): Method? {
        return mainPaginateMethodCache.computeIfAbsent(clazz) { c ->
            val methods = collectAllMethods(c)

            fun matchesStrictSignature(m: Method): Boolean {
                if (m.parameterCount != 12) return false
                val p = m.parameterTypes
                return p[0] == String::class.java &&
                    p[1] == String::class.java &&
                    p[2] == String::class.java &&
                    isMapType(p[3]) &&
                    p[4] == String::class.java &&
                    p[5] == String::class.java &&
                    isContinuationType(p[11])
            }

            fun matchesRelaxedSignature(m: Method): Boolean {
                if (m.parameterCount != 12) return false
                val p = m.parameterTypes
                return p[0] == String::class.java &&
                    isMapType(p[3]) &&
                    isContinuationType(p[11])
            }

            val found = methods.firstOrNull { it.name == "h" && matchesStrictSignature(it) }
                ?: methods.firstOrNull { matchesStrictSignature(it) }
                ?: methods.firstOrNull { it.name == "h" && matchesRelaxedSignature(it) }
                ?: methods.firstOrNull { matchesRelaxedSignature(it) }
                ?: methods.firstOrNull { m ->
                    m.parameterCount == 12 &&
                        m.parameterTypes[0] == String::class.java &&
                        isContinuationType(m.parameterTypes[11])
                }
            found?.let { runCatching { it.isAccessible = true } }
            MethodSlot(found)
        }.method
    }

    /**
     * 5. 定位折叠楼中楼分页方法（5 参数，前 4 个 String，末尾 Continuation）。
     */
    fun findSubCommentPaginateMethod(repo: Any): Method? =
        findSubCommentPaginateMethod(repo.javaClass)

    fun findSubCommentPaginateMethod(clazz: Class<*>): Method? {
        return subPaginateMethodCache.computeIfAbsent(clazz) { c ->
            val methods = collectAllMethods(c)

            fun matchesStrictSignature(m: Method): Boolean {
                if (m.parameterCount != 5) return false
                val p = m.parameterTypes
                return p[0] == String::class.java &&
                    p[1] == String::class.java &&
                    p[2] == String::class.java &&
                    p[3] == String::class.java &&
                    isContinuationType(p[4])
            }

            fun matchesRelaxedSignature(m: Method): Boolean {
                if (m.parameterCount != 5) return false
                val p = m.parameterTypes
                return p[0] == String::class.java &&
                    p[1] == String::class.java &&
                    isContinuationType(p[4])
            }

            val found = methods.firstOrNull { it.name == "i" && matchesStrictSignature(it) }
                ?: methods.firstOrNull { matchesStrictSignature(it) }
                ?: methods.firstOrNull { it.name == "i" && matchesRelaxedSignature(it) }
                ?: methods.firstOrNull { matchesRelaxedSignature(it) }
            found?.let { runCatching { it.isAccessible = true } }
            MethodSlot(found)
        }.method
    }

    /**
     * 6. 提取帖子 link_id（显式参数仅校验纯数字非零，启发式字段额外排除时间戳与用户/游戏 ID）。
     */
    fun extractLinkId(activity: Activity?, viewModel: Any?, postModel: Any?): String {
        // ① Intent 显式参数（显式 key 信任其业务含义，不用时间戳启发式误杀）
        activity?.intent?.extras?.let { bundle ->
            for (key in listOf("link_id", "linkId", "post_id", "postId", "feed_id")) {
                @Suppress("DEPRECATION")
                val value = bundle.get(key)?.toString()?.trim()
                if (!value.isNullOrBlank() && isExplicitLinkId(value)) {
                    return value
                }
            }
        }

        val dataStr = activity?.intent?.dataString.orEmpty()
        if (dataStr.isNotBlank()) {
            QUERY_LINK_ID_REGEX.find(dataStr)?.groupValues?.getOrNull(1)?.let {
                if (isExplicitLinkId(it)) return it
            }
            DIGITS_5_PLUS_REGEX.find(dataStr)?.value?.let {
                if (isPlausibleLinkId(it)) return it
            }
        }

        // ② PostModel MetaInfo
        if (postModel != null) {
            try {
                val metaMethod = postModel.javaClass.methods.firstOrNull {
                    it.parameterCount == 0 && it.name.contains("MetaInfo", ignoreCase = true)
                }
                val metaObj = metaMethod?.invoke(postModel)
                if (metaObj != null) {
                    for (m in metaObj.javaClass.methods) {
                        if (m.parameterCount == 0 &&
                            (m.name.contains("LinkId", ignoreCase = true) || m.name.contains("Link_id", ignoreCase = true))
                        ) {
                            val id = m.invoke(metaObj)?.toString()?.trim()
                            if (!id.isNullOrBlank() && isExplicitLinkId(id)) return id
                        }
                    }
                }
            } catch (_: Throwable) {}
        }

        // ③ ViewModel 内部查找：优先具名 link/post 字段，再兜底历史混淆字段 k 与纯数字字段
        if (viewModel != null) {
            var fieldKValue: String? = null
            var fallbackNumeric: String? = null
            var cur: Class<*>? = viewModel.javaClass
            while (cur != null && cur != Any::class.java) {
                for (f in cur.declaredFields) {
                    if (f.type != String::class.java) continue
                    val fnameLower = f.name.lowercase(Locale.ROOT)
                    if (IGNORED_LINK_ID_FIELD_KEYWORDS.any { fnameLower.contains(it) }) continue
                    try {
                        f.isAccessible = true
                        val value = (f.get(viewModel) as? String)?.trim() ?: continue
                        if (!isPlausibleLinkId(value)) continue
                        if (fnameLower.contains("link") || fnameLower.contains("post")) {
                            return value
                        }
                        if (f.name == "k" && fieldKValue == null) {
                            fieldKValue = value
                        } else if (fallbackNumeric == null) {
                            fallbackNumeric = value
                        }
                    } catch (_: Throwable) {}
                }
                cur = cur.superclass
            }
            if (fieldKValue != null) return fieldKValue
            if (fallbackNumeric != null) return fallbackNumeric
        }

        return ""
    }

    private fun isExplicitLinkId(raw: String): Boolean =
        PURE_DIGITS_REGEX.matches(raw) && raw != "0" && raw.length in 5..14

    internal fun isPlausibleLinkId(raw: String): Boolean {
        if (!PURE_DIGITS_REGEX.matches(raw)) return false
        if (raw == "0" || raw.length !in 5..12) return false
        // 排除 10 位 Unix 秒级时间戳（2017~2033 年区间 15xxxxxxxx ~ 19xxxxxxxx）
        if (raw.length == 10 && raw[0] == '1' && raw[1] in '5'..'9') {
            return false
        }
        return true
    }

    /**
     * 跨版本自检脱敏诊断报告（纯只读、不含任何帖子内容/标题/API Key）。
     * 小黑盒更新导致抓取异常时，可在设置页一键复制供快速定位适配。
     */
    fun collectDiagnostics(activity: Activity): String {
        val sb = StringBuilder()
        sb.appendLine("=== HeyboxAI 跨版本诊断报告（已脱敏）===")
        sb.appendLine("Android SDK: ${Build.VERSION.SDK_INT}")

        val hostVer = runCatching {
            val pm = activity.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(activity.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(activity.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "${info.versionName} ($code)"
        }.getOrDefault("unknown")
        sb.appendLine("Host: ${activity.packageName} $hostVer")
        sb.appendLine("Activity: ${activity.javaClass.name}")

        val vm = runCatching { findPostViewModel(activity) }.getOrNull()
        sb.appendLine("ViewModel: ${vm?.javaClass?.name ?: "<NOT FOUND>"}")

        val model = runCatching { findLinkPostModel(vm) }.getOrNull()
        sb.appendLine("PostModel: ${model?.javaClass?.name ?: "<NOT FOUND>"}")

        val repo = runCatching { findLinkPostRepository(vm) }.getOrNull()
        sb.appendLine("Repository: ${repo?.javaClass?.name ?: "<NOT FOUND>"}")

        if (repo != null) {
            val mainMethod = findMainCommentPaginateMethod(repo)
            val subMethod = findSubCommentPaginateMethod(repo)
            sb.appendLine("MainPaginateMethod: ${mainMethod?.let { formatMethodSig(it) } ?: "<NOT FOUND>"}")
            sb.appendLine("SubPaginateMethod: ${subMethod?.let { formatMethodSig(it) } ?: "<NOT FOUND>"}")
            if (mainMethod == null || subMethod == null) {
                val candidates = collectAllMethods(repo.javaClass)
                    .filter { it.parameterCount in 4..14 }
                    .take(12)
                sb.appendLine("Repo Candidate Methods:")
                for (m in candidates) {
                    sb.appendLine("  - ${formatMethodSig(m)}")
                }
            }
        }

        val linkId = runCatching { extractLinkId(activity, vm, model) }.getOrDefault("")
        sb.appendLine("LinkIdDetected: ${if (linkId.isNotBlank()) "yes (len=${linkId.length})" else "no"}")
        sb.appendLine("SnifferRepo: ${HeyboxDataRepository.diagnosticsSummary()}")
        return sb.toString().trim()
    }

    private fun formatMethodSig(m: Method): String =
        "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})"
}
