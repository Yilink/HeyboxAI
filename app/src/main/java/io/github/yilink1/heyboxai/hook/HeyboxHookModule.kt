package io.github.yilink1.heyboxai.hook

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.yilink1.heyboxai.ui.AiSummaryBottomSheet
import io.github.yilink1.heyboxai.ui.ChatSessionController
import io.github.yilink1.heyboxai.ui.HeyboxSettingsDialog
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

class HeyboxHookModule : XposedModule() {

    companion object {
        const val TAG = "HeyboxAI"
        const val TARGET_PKG = "com.max.xiaoheihe"
        val TARGET_ACTIVITIES = setOf(
            "com.max.xiaoheihe.module.bbs.post.ui.activitys.v2.BasePostPageActivityV2",
            "com.max.xiaoheihe.module.bbs.post.ui.activitys.v2.WebNewsPostPageActivityV2",
            "com.max.xiaoheihe.module.bbs.post.ui.activitys.v2.PicturePostPageActivityV2",
            "com.max.xiaoheihe.module.bbs.post.ui.activitys.NormalPostPageActivity"
        )
        const val BTN_TAG = "heybox_ai_floating_btn"

        @Volatile
        private var pendingAutoOpenLinkId: String = ""

        @Volatile
        private var pendingAutoOpenExpireAt: Long = 0L

        @Volatile
        private var pendingAutoOpenSourceRef: WeakReference<Activity> = WeakReference(null)

        fun requestAutoOpenAiForLink(linkId: String, sourceActivity: Activity) {
            if (linkId.isBlank()) return
            pendingAutoOpenLinkId = linkId
            pendingAutoOpenSourceRef = WeakReference(sourceActivity)
            pendingAutoOpenExpireAt = System.currentTimeMillis() + 8_000L
        }

        fun clearPendingAutoOpenAi() {
            pendingAutoOpenLinkId = ""
            pendingAutoOpenExpireAt = 0L
            pendingAutoOpenSourceRef = WeakReference(null)
        }

        /**
         * 检查当前 Activity 是否有待自动打开的 AI 面板（不立即消费，避免被 NormalPostPageActivity 250ms 中转跳板提前吃掉）。
         */
        private fun peekPendingAutoOpenLinkId(act: Activity): String? {
            val targetId = pendingAutoOpenLinkId
            if (targetId.isBlank()) return null
            if (System.currentTimeMillis() > pendingAutoOpenExpireAt) {
                clearPendingAutoOpenAi()
                return null
            }
            if (pendingAutoOpenSourceRef.get() === act) return null
            return targetId
        }

        private data class ConfigRestoreState(
            val activityClassName: String,
            val linkId: String,
            val sourceRef: WeakReference<Activity>,
            val expireAtMs: Long
        )

        @Volatile
        private var pendingConfigRestore: ConfigRestoreState? = null

        private fun requestConfigRecreateRestore(sourceActivity: Activity, linkId: String) {
            pendingConfigRestore = ConfigRestoreState(
                activityClassName = sourceActivity.javaClass.name,
                linkId = linkId,
                sourceRef = WeakReference(sourceActivity),
                expireAtMs = System.currentTimeMillis() + 5_000L
            )
        }

        private fun consumeConfigRecreateRestore(act: Activity): ConfigRestoreState? {
            val state = pendingConfigRestore ?: return null
            if (System.currentTimeMillis() > state.expireAtMs) {
                pendingConfigRestore = null
                return null
            }
            if (state.sourceRef.get() === act) return null
            if (state.activityClassName != act.javaClass.name) return null
            pendingConfigRestore = null
            return state
        }

        private fun consumePendingAutoOpenLinkId(act: Activity): String? {
            val targetId = peekPendingAutoOpenLinkId(act) ?: return null
            clearPendingAutoOpenAi()
            return targetId
        }
    }

    private class AiButtonBinding(
        val btnRef: WeakReference<TextView>,
        val linkId: String,
        val isDark: Boolean,
        val density: Float,
        var pulseAnim: ObjectAnimator? = null,
        var running: Boolean = false
    )

    private val installed = AtomicBoolean(false)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val hiddenButtonActivities = Collections.synchronizedMap(WeakHashMap<Activity, Boolean>())
    private val activeMenuDialogs = Collections.synchronizedMap(WeakHashMap<Activity, WeakReference<Dialog>>())
    private val activityButtons = Collections.synchronizedMap(WeakHashMap<Activity, AiButtonBinding>())

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        super.onPackageReady(param)

        if (param.packageName != TARGET_PKG) return
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val procName = runCatching { android.app.Application.getProcessName() }.getOrNull()
            if (!procName.isNullOrBlank() && procName != TARGET_PKG) return
        }
        if (!installed.compareAndSet(false, true)) return

        Log.i(TAG, "Xiaoheihe package ready, injecting hooks...")
        val classLoader = param.classLoader

        // 0. 安装跨版本稳定的 OkHttp 网络层数据嗅探器
        HeyboxNetworkSniffer.install(this, classLoader)

        // 0.5 监听宿主评论分页请求参数，记录当前帖子排序方式与只看楼主状态
        hookSortFilterTracker(classLoader)

        // 1. 安装 ViewPager 测量异常防护盾
        protectViewPager(classLoader)

        // 1.5 订阅 AI 后台生成状态变化，同步驱动顶栏 AI 按钮的运行呼吸提示
        ChatSessionController.setGeneratingStateListener { sessionKey, ownerActivity, isGenerating ->
            mainHandler.post {
                updateAiButtonsRunningState(sessionKey, ownerActivity, isGenerating)
            }
        }

        // 2. 统一去重注册帖子 Activity 与通用设置页生命周期 Hook（避免对同一基类方法重复挂钩）
        val postActivityClasses = TARGET_ACTIVITIES.mapNotNull { name ->
            runCatching { classLoader.loadClass(name) }
                .onFailure { Log.w(TAG, "跳过未找到的帖子 Activity: $name (${it.message})") }
                .getOrNull()
        }
        val settingsActivityClass = runCatching {
            classLoader.loadClass(GeneralSettingsEntryHook.TARGET_ACTIVITY)
        }.onFailure {
            Log.w(TAG, "跳过通用设置页入口 Hook: ${it.message}")
        }.getOrNull()

        val allLifecycleClasses = if (settingsActivityClass != null) {
            postActivityClasses + settingsActivityClass
        } else {
            postActivityClasses
        }

        val hookedOnResume = HashSet<Method>()
        val hookedOnConfig = HashSet<Method>()
        val hookedOnDestroy = HashSet<Method>()

        for (activityClass in allLifecycleClasses) {
            findMethodInHierarchy(activityClass, "onResume")?.let { m ->
                if (hookedOnResume.add(m)) {
                    hook(m)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .intercept { chain ->
                            val result = chain.proceed()
                            val act = chain.thisObject as? Activity
                            if (act != null) {
                                when {
                                    act.javaClass.name == GeneralSettingsEntryHook.TARGET_ACTIVITY -> {
                                        mainHandler.post { GeneralSettingsEntryHook.onActivityResumed(act) }
                                    }
                                    isTargetPostActivity(act, postActivityClasses) -> {
                                        mainHandler.post {
                                            try {
                                                if (hiddenButtonActivities[act] != true) {
                                                    injectAiButton(act)
                                                }
                                                val configRestore = consumeConfigRecreateRestore(act)
                                                if (configRestore != null) {
                                                    mainHandler.postDelayed({
                                                        if (!act.isFinishing && !act.isDestroyed && !AiSummaryBottomSheet.isShowingFor(act)) {
                                                            onAiButtonClicked(
                                                                act,
                                                                overrideLinkId = configRestore.linkId,
                                                                bypassThrottle = true
                                                            )
                                                        }
                                                    }, 180L)
                                                } else if (peekPendingAutoOpenLinkId(act) != null) {
                                                    mainHandler.postDelayed({
                                                        if (!act.isFinishing && !act.isDestroyed && act.hasWindowFocus()) {
                                                            val targetId = consumePendingAutoOpenLinkId(act)
                                                            if (targetId != null) {
                                                                onAiButtonClicked(act, overrideLinkId = targetId)
                                                            }
                                                        }
                                                    }, 380L)
                                                }
                                            } catch (e: Throwable) {
                                                Log.e(TAG, "onResume 注入 AI 按钮异常", e)
                                            }
                                        }
                                    }
                                }
                            }
                            result
                        }
                    Log.i(TAG, "Successfully hooked ${m.declaringClass.simpleName}.onResume")
                }
            }

            findMethodInHierarchy(activityClass, "onConfigurationChanged", Configuration::class.java)?.let { m ->
                if (hookedOnConfig.add(m)) {
                    hook(m)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .intercept { chain ->
                            val result = chain.proceed()
                            val act = chain.thisObject as? Activity
                            if (act != null) {
                                when {
                                    act.javaClass.name == GeneralSettingsEntryHook.TARGET_ACTIVITY -> {
                                        mainHandler.post { GeneralSettingsEntryHook.onActivityConfigChanged(act) }
                                    }
                                    isTargetPostActivity(act, postActivityClasses) -> {
                                        mainHandler.post {
                                            try {
                                                dismissButtonMenu(act)
                                                HeyboxSettingsDialog.onActivityConfigChanged(act)
                                                AiSummaryBottomSheet.onActivityConfigChanged(act)
                                                detachAiButtonBinding(act)
                                                val decorView = act.window?.decorView as? ViewGroup
                                                decorView?.findViewWithTag<View>(BTN_TAG)?.let { btn ->
                                                    (btn.parent as? ViewGroup)?.removeView(btn)
                                                }
                                                if (hiddenButtonActivities[act] != true) {
                                                    injectAiButton(act)
                                                }
                                            } catch (_: Throwable) {}
                                        }
                                    }
                                }
                            }
                            result
                        }
                }
            }

            findMethodInHierarchy(activityClass, "onDestroy")?.let { m ->
                if (hookedOnDestroy.add(m)) {
                    hook(m)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .intercept { chain ->
                            val act = chain.thisObject as? Activity
                            if (act != null) {
                                when {
                                    act.javaClass.name == GeneralSettingsEntryHook.TARGET_ACTIVITY -> {
                                        GeneralSettingsEntryHook.onActivityDestroyed(act)
                                    }
                                    isTargetPostActivity(act, postActivityClasses) -> {
                                        try {
                                            val isConfigRecreate = act.isChangingConfigurations
                                            if (isConfigRecreate) {
                                                val showingLinkId = AiSummaryBottomSheet.getShowingLinkIdFor(act)
                                                if (showingLinkId != null) {
                                                    requestConfigRecreateRestore(act, showingLinkId)
                                                }
                                            }
                                            dismissButtonMenu(act)
                                            HeyboxSettingsDialog.dismissForActivity(act)
                                            AiSummaryBottomSheet.dismissForActivity(act)
                                            if (!isConfigRecreate) {
                                                ChatSessionController.onPostActivityDestroyed(act)
                                            }
                                            detachAiButtonBinding(act)
                                            hiddenButtonActivities.remove(act)
                                        } catch (_: Throwable) {}
                                    }
                                }
                            }
                            chain.proceed()
                        }
                }
            }
        }
    }

    private fun isTargetPostActivity(activity: Activity, targetClasses: List<Class<*>>): Boolean {
        val cls = activity.javaClass
        if (TARGET_ACTIVITIES.contains(cls.name)) return true
        return targetClasses.any { it.isAssignableFrom(cls) }
    }

    private fun findMethodInHierarchy(clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            try {
                val m = cur.getDeclaredMethod(name, *paramTypes)
                m.isAccessible = true
                return m
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            }
        }
        return null
    }

    /**
     * 监听宿主 LinkPostRepository 主评论分页入口，在宿主加载第 1 页或切换排序/只看楼主时同步状态。
     */
    private fun hookSortFilterTracker(classLoader: ClassLoader) {
        try {
            val repoClass = classLoader.loadClass("com.max.feature.community.repository.LinkPostRepository")
            val method = XiaoheiheFingerprintHelper.findMainCommentPaginateMethod(repoClass) ?: run {
                Log.w(TAG, "未找到 LinkPostRepository 分页方法，跳过排序同步 Hook")
                return
            }
            hook(method)
                .setPriority(XposedInterface.PRIORITY_LOWEST)
                .intercept { chain ->
                    if (!SnifferSuppression.isCurrentThreadSuppressed()) {
                        try {
                            val args = chain.args
                            if (args.size >= 7) {
                                val linkId = args[0] as? String
                                val page = args[1] as? String
                                val sortFilter = args[5] as? String
                                val ownerOnly = args[6] as? String
                                val isFirstPage = page == "1" || page == "0" || page.isNullOrBlank()
                                if (!linkId.isNullOrBlank() && isFirstPage) {
                                    if (sortFilter != null) {
                                        HeyboxDataRepository.recordSortFilter(linkId, sortFilter)
                                    }
                                    if (ownerOnly != null) {
                                        HeyboxDataRepository.recordOwnerOnly(linkId, ownerOnly)
                                    }
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                    chain.proceed()
                }
            Log.i(TAG, "成功安装评论排序监听: ${repoClass.simpleName}.${method.name}")
        } catch (e: Throwable) {
            Log.w(TAG, "安装评论排序监听跳过: ${e.message}")
        }
    }

    /**
     * 针对小黑盒自身 SlideViewPager 在焦点改变重新测量时抛出 IllegalStateException 的防护盾。
     */
    private fun protectViewPager(classLoader: ClassLoader) {
        try {
            val viewPagerClass = classLoader.loadClass("androidx.viewpager.widget.ViewPager")
            val pagerAdapterClass = runCatching {
                classLoader.loadClass("androidx.viewpager.widget.PagerAdapter")
            }.getOrNull()
            val adapterField = runCatching { viewPagerClass.getDeclaredField("mAdapter") }.getOrNull()
                ?: viewPagerClass.declaredFields.firstOrNull { f ->
                    pagerAdapterClass != null && pagerAdapterClass.isAssignableFrom(f.type)
                }
            adapterField?.isAccessible = true

            val setMeasuredDim = View::class.java.getDeclaredMethod("setMeasuredDimension", Integer.TYPE, Integer.TYPE).apply {
                isAccessible = true
            }
            val onMeasureMethod = viewPagerClass.getDeclaredMethod("onMeasure", Integer.TYPE, Integer.TYPE)

            hook(onMeasureMethod)
                .setPriority(XposedInterface.PRIORITY_HIGHEST)
                .intercept { chain ->
                    try {
                        chain.proceed()
                    } catch (e: Throwable) {
                        if (e is IllegalStateException && e.message?.contains("PagerAdapter changed the adapter's contents") == true) {
                            Log.w(TAG, "捕获并拦截 ViewPager 测量崩溃: ${e.message}")
                            val pager = chain.thisObject as? View
                            if (pager != null) {
                                // 使用安全默认测量尺寸兜底，并在下一帧通知 adapter 刷新，避免在 onMeasure 内重入
                                try {
                                    val wSpec = chain.args[0] as Int
                                    val hSpec = chain.args[1] as Int
                                    setMeasuredDim.invoke(pager, View.getDefaultSize(0, wSpec), View.getDefaultSize(0, hSpec))
                                    val adapter = adapterField?.get(pager)
                                    if (adapter != null) {
                                        pager.post {
                                            runCatching {
                                                adapter.javaClass.getMethod("notifyDataSetChanged").invoke(adapter)
                                            }
                                        }
                                    }
                                } catch (_: Throwable) {}
                            }
                            null
                        } else {
                            throw e
                        }
                    }
                }
            Log.i(TAG, "成功安装 ViewPager 崩溃防护盾")
        } catch (e: Throwable) {
            Log.w(TAG, "安装 ViewPager 防护盾跳过: ${e.message}")
        }
    }

    private fun injectAiButton(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val decorView = activity.window?.decorView as? ViewGroup ?: return
        if (decorView.findViewWithTag<View>(BTN_TAG) != null) {
            activityButtons[activity]?.let { binding ->
                applyAiButtonVisualState(binding, ChatSessionController.isGeneratingFor(binding.linkId, activity))
            }
            return
        }

        decorView.post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            if (hiddenButtonActivities[activity] == true) return@post
            if (decorView.findViewWithTag<View>(BTN_TAG) != null) return@post

            val density = activity.resources.displayMetrics.density
            fun dp(v: Int) = (v * density).toInt()

            val isDark = AiSummaryBottomSheet.isNightMode(activity)
            val btnW = dp(38)
            val btnH = dp(28)

            val btnBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor(if (isDark) "#25272B" else "#F2F3F5"))
            }

            val aiBtn = TextView(activity).apply {
                tag = BTN_TAG
                text = "AI"
                textSize = 13f
                setTextColor(Color.parseColor(if (isDark) "#ECECEE" else "#1F1F1F"))
                gravity = Gravity.CENTER
                paint.isFakeBoldText = true
                background = btnBg
                isClickable = true
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    isForceDarkAllowed = false
                }
                contentDescription = "打开 AI 帖子总结"
            }

            aiBtn.setOnClickListener { onAiButtonClicked(activity) }
            aiBtn.setOnLongClickListener {
                showButtonMenu(activity, decorView)
                true
            }

            // 优先挂载到帖子页自身 TitleBar 的右侧按钮容器，原生跟随 SmartSwipe 侧滑与小窗缩放，绝不覆盖作者主页搜索按钮
            val titleRightContainer = findPostTitleBarRightContainer(decorView)
            if (titleRightContainer != null) {
                val lp = LinearLayout.LayoutParams(btnW, btnH).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    marginEnd = dp(2)
                }
                titleRightContainer.addView(aiBtn, 0, lp)
                bindAiButtonRunningState(activity, aiBtn, isDark, density)
                return@post
            }

            val lp = FrameLayout.LayoutParams(btnW, btnH).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            decorView.addView(aiBtn, lp)
            bindAiButtonRunningState(activity, aiBtn, isDark, density)

            positionAiButtonNextToShare(activity, decorView, aiBtn, btnW, btnH)

            decorView.postDelayed({
                if (aiBtn.parent != null && !activity.isFinishing && !activity.isDestroyed) {
                    positionAiButtonNextToShare(activity, decorView, aiBtn, btnW, btnH)
                }
            }, 150)

            decorView.postDelayed({
                if (aiBtn.parent != null && !activity.isFinishing && !activity.isDestroyed) {
                    positionAiButtonNextToShare(activity, decorView, aiBtn, btnW, btnH)
                }
            }, 450)
        }
    }

    /**
     * 定位帖子页自身（排除 SmartSwipeWrapper 侧滑作者主页抽屉）顶栏 TitleBar 的右侧按钮容器（button_right）。
     */
    private fun bindAiButtonRunningState(activity: Activity, aiBtn: TextView, isDark: Boolean, density: Float) {
        detachAiButtonBinding(activity)
        val linkId = runCatching { XiaoheiheFingerprintHelper.extractLinkId(activity, null, null) }.getOrDefault("")
        ChatSessionController.rebindActivityIfActive(linkId, activity)
        val binding = AiButtonBinding(WeakReference(aiBtn), linkId, isDark, density)
        activityButtons[activity] = binding
        val isRunning = ChatSessionController.isGeneratingFor(linkId, activity)
        applyAiButtonVisualState(binding, isRunning)
    }

    private fun detachAiButtonBinding(activity: Activity) {
        val old = activityButtons.remove(activity) ?: return
        old.pulseAnim?.cancel()
        old.pulseAnim = null
        old.btnRef.get()?.alpha = 1f
    }

    private fun updateAiButtonsRunningState(sessionKey: String, ownerActivity: Activity?, isGenerating: Boolean) {
        val snapshot = synchronized(activityButtons) { activityButtons.entries.toList() }
        for ((act, binding) in snapshot) {
            if (act.isFinishing || act.isDestroyed) continue
            val matched = (ownerActivity != null && ownerActivity === act) ||
                (binding.linkId.isNotBlank() && binding.linkId == sessionKey)
            if (matched) {
                applyAiButtonVisualState(binding, isGenerating)
            }
        }
    }

    private fun applyAiButtonVisualState(binding: AiButtonBinding, running: Boolean) {
        val btn = binding.btnRef.get() ?: return
        if (binding.running == running && (!running || binding.pulseAnim != null)) return
        binding.running = running
        val radiusPx = 14f * binding.density
        val strokePx = (1f * binding.density).toInt().coerceAtLeast(1)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            if (running) {
                setColor(if (binding.isDark) 0xFF253344.toInt() else 0xFFEBF3FC.toInt())
                setStroke(strokePx, if (binding.isDark) 0xFF3D5370.toInt() else 0xFFB8D7FA.toInt())
            } else {
                setColor(Color.parseColor(if (binding.isDark) "#25272B" else "#F2F3F5"))
            }
        }
        btn.background = bg
        btn.setTextColor(
            if (running) {
                if (binding.isDark) 0xFF89B9F8.toInt() else 0xFF2B64B3.toInt()
            } else {
                Color.parseColor(if (binding.isDark) "#ECECEE" else "#1F1F1F")
            }
        )
        btn.contentDescription = if (running) "AI 正在后台生成，点击查看进度" else "打开 AI 帖子总结"

        binding.pulseAnim?.cancel()
        binding.pulseAnim = null
        if (running) {
            binding.pulseAnim = ObjectAnimator.ofFloat(btn, View.ALPHA, 1f, 0.52f).apply {
                duration = 750L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                start()
            }
        } else {
            btn.alpha = 1f
        }
    }

    private fun findPostTitleBarRightContainer(decorView: ViewGroup): LinearLayout? {
        val searchRoot = findPostPageContentRoot(decorView) ?: decorView
        val titleBar = findFirstVisibleTitleBar(searchRoot) ?: return null
        return findRightActionContainerInTitleBar(titleBar)
    }

    private fun findPostPageContentRoot(decorView: ViewGroup): ViewGroup? {
        val swipeWrapper = findViewByClassNameContains(decorView, "SmartSwipeWrapper") as? ViewGroup ?: return null
        var fallbackCandidate: ViewGroup? = null
        for (i in 0 until swipeWrapper.childCount) {
            val child = swipeWrapper.getChildAt(i) as? ViewGroup ?: continue
            val entryName = runCatching {
                if (child.id != View.NO_ID) child.resources.getResourceEntryName(child.id) else ""
            }.getOrDefault("")
            // 作者主页侧滑抽屉为 base_fragment_container，帖子正文页容器为 root
            if (entryName == "base_fragment_container") continue
            if (entryName == "root") return child
            if (findViewByClassNameContains(child, "SlideViewPager") != null ||
                findViewByClassNameContains(child, "BottomEditorBar") != null
            ) {
                return child
            }
            if (child.visibility == View.VISIBLE && fallbackCandidate == null) {
                fallbackCandidate = child
            }
        }
        return fallbackCandidate
    }

    private fun findViewByClassNameContains(root: View, keyword: String): View? {
        if (root.javaClass.name.contains(keyword)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findViewByClassNameContains(root.getChildAt(i), keyword)?.let { return it }
            }
        }
        return null
    }

    private fun findFirstVisibleTitleBar(root: View): ViewGroup? {
        if (root.visibility != View.VISIBLE) return null
        if (root is ViewGroup && root.javaClass.name.endsWith(".TitleBar")) {
            return root
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findFirstVisibleTitleBar(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun findRightActionContainerInTitleBar(titleBar: ViewGroup): LinearLayout? {
        var fallback: LinearLayout? = null
        fun scan(v: View): LinearLayout? {
            if (v.visibility != View.VISIBLE) return null
            if (v is LinearLayout && v.orientation == LinearLayout.HORIZONTAL) {
                val entryName = runCatching {
                    if (v.id != View.NO_ID) v.resources.getResourceEntryName(v.id) else ""
                }.getOrDefault("")
                if (entryName == "button_right") return v
                val lp = v.layoutParams
                if (lp is android.widget.RelativeLayout.LayoutParams &&
                    (lp.rules[android.widget.RelativeLayout.ALIGN_PARENT_RIGHT] != 0 ||
                        lp.rules[android.widget.RelativeLayout.ALIGN_PARENT_END] != 0)
                ) {
                    fallback = v
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    scan(v.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
        return scan(titleBar) ?: fallback
    }

    /**
     * 动态寻找顶栏右上角分享按钮，使用窗口相对坐标定位（兼容分屏与小窗模式）。
     */
    private fun positionAiButtonNextToShare(activity: Activity, decorView: ViewGroup, aiBtn: TextView, btnW: Int, btnH: Int) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val windowW = decorView.width.takeIf { it > 0 } ?: activity.resources.displayMetrics.widthPixels
        val topInset = getTopWindowInset(activity, decorView)

        val shareBtn = findTopRightActionButton(decorView, windowW, topInset)
        if (shareBtn != null) {
            val loc = IntArray(2)
            shareBtn.getLocationInWindow(loc)
            val shareX = loc[0]
            val shareY = loc[1]
            val shareH = shareBtn.height.takeIf { it > 0 } ?: dp(40)

            aiBtn.x = (shareX - btnW - dp(8)).toFloat().coerceAtLeast(dp(8).toFloat())
            aiBtn.y = (shareY + (shareH - btnH) / 2).toFloat().coerceAtLeast(topInset.toFloat())
        } else {
            val fallbackShareLeft = windowW - dp(12) - dp(40)
            aiBtn.x = (fallbackShareLeft - btnW - dp(8)).toFloat().coerceAtLeast(dp(8).toFloat())
            aiBtn.y = (topInset + (dp(48) - btnH) / 2).toFloat()
        }
    }

    private fun findTopRightActionButton(decorView: ViewGroup, windowW: Int, topInset: Int): View? {
        val density = decorView.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val topBarTop = topInset
        val topBarBottom = topInset + dp(56)
        val rightThreshold = windowW - dp(64)
        var bestView: View? = null
        var maxRight = -1
        val loc = IntArray(2)

        fun scan(v: View) {
            if (v.visibility != View.VISIBLE || v.tag == BTN_TAG) return
            v.getLocationInWindow(loc)
            val vx = loc[0]
            val vy = loc[1]
            val vw = v.width
            val vh = v.height
            val vRight = vx + vw
            val vBottom = vy + vh

            if (vx in rightThreshold..windowW && vRight <= windowW &&
                vy in topBarTop..topBarBottom && vBottom <= topBarBottom + dp(6) &&
                vw in dp(18)..dp(56) && vh in dp(18)..dp(56)
            ) {
                if (vRight > maxRight) {
                    maxRight = vRight
                    bestView = v
                }
            }

            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    scan(v.getChildAt(i))
                }
            }
        }

        scan(decorView)
        return bestView
    }

    private fun dismissButtonMenu(activity: Activity) {
        val ref = activeMenuDialogs.remove(activity)
        try {
            ref?.get()?.let { if (it.isShowing) it.dismiss() }
        } catch (_: Throwable) {}
    }

    private fun showButtonMenu(activity: Activity, decorView: ViewGroup) {
        if (activity.isFinishing || activity.isDestroyed) return
        dismissButtonMenu(activity)

        val density = activity.resources.displayMetrics.density
        fun bdp(v: Int) = (v * density).toInt()

        val isDark = AiSummaryBottomSheet.isNightMode(activity)
        val surfaceColor = if (isDark) 0xFF1E2024.toInt() else Color.WHITE
        val textColor = if (isDark) 0xFFECECEE.toInt() else 0xFF1A1A1A.toInt()
        val text2Color = if (isDark) 0xFF8E9096.toInt() else 0xFF8E8E93.toInt()

        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val outer = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#80000000"))
            setOnClickListener { d.dismiss() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(surfaceColor)
                cornerRadius = bdp(16).toFloat()
            }
            setPadding(bdp(16), bdp(12), bdp(16), bdp(8))
            isClickable = true
        }
        outer.addView(
            card,
            FrameLayout.LayoutParams(
                (activity.resources.displayMetrics.widthPixels * 0.72).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER }
        )

        card.addView(TextView(activity).apply {
            text = "临时隐藏悬浮按钮 (重新进帖恢复)"
            textSize = 15f
            setTextColor(textColor)
            setPadding(bdp(8), bdp(12), bdp(8), bdp(12))
            setOnClickListener {
                d.dismiss()
                hiddenButtonActivities[activity] = true
                detachAiButtonBinding(activity)
                decorView.findViewWithTag<View>(BTN_TAG)?.let { btn ->
                    (btn.parent as? ViewGroup)?.removeView(btn)
                }
            }
        })

        card.addView(TextView(activity).apply {
            text = "取消"
            textSize = 13f
            setTextColor(text2Color)
            gravity = Gravity.CENTER
            setPadding(0, bdp(8), 0, bdp(4))
            setOnClickListener { d.dismiss() }
        })

        d.setOnDismissListener { activeMenuDialogs.remove(activity) }
        d.setContentView(outer)
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        activeMenuDialogs[activity] = WeakReference(d)
        d.show()
    }

    private fun getTopWindowInset(activity: Activity, decorView: ViewGroup): Int {
        if (activity.isInMultiWindowMode) return 0
        val rootInsets = decorView.rootWindowInsets
        if (rootInsets != null) {
            return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                rootInsets.getInsets(android.view.WindowInsets.Type.statusBars()).top
            } else {
                @Suppress("DEPRECATION")
                rootInsets.systemWindowInsetTop
            }
        }
        val resourceId = activity.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resourceId > 0) {
            activity.resources.getDimensionPixelSize(resourceId)
        } else {
            (activity.resources.displayMetrics.density * 32).toInt()
        }
    }

    private fun onAiButtonClicked(
        activity: Activity,
        overrideLinkId: String = "",
        bypassThrottle: Boolean = false
    ) {
        try {
            val extracted = XiaoheihePostExtractor.extractBasePost(activity)
            val linkId = overrideLinkId.ifBlank {
                extracted.linkId.ifBlank { HeyboxDataRepository.lastActiveLinkId }
            }
            val baseData = if (extracted.linkId.isBlank() && linkId.isNotBlank()) {
                extracted.copy(linkId = linkId)
            } else {
                extracted
            }
            AiSummaryBottomSheet(activity, linkId, baseData).show(bypassThrottle = bypassThrottle)
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to launch AI summary dialog", e)
            Toast.makeText(activity, "AI 总结启动失败，请稍后重试", Toast.LENGTH_SHORT).show()
        }
    }
}
