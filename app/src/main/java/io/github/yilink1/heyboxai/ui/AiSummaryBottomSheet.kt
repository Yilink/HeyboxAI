package io.github.yilink1.heyboxai.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.yilink1.heyboxai.ai.AiClient
import io.github.yilink1.heyboxai.config.AiConfig
import io.github.yilink1.heyboxai.hook.ExtractedData
import io.github.yilink1.heyboxai.hook.SummaryScope
import java.lang.ref.WeakReference

/**
 * 帖子页 AI 总结与多轮对话底部弹窗（纯原生 View 窗口与手势协调器）。
 *
 * 职责严格收敛为窗口生命周期、进退场/拖拽手势、安全区适配与顶/底栏 UI 组装；
 * 业务逻辑、流式渲染与弹窗选择器分别托管于 [ChatSessionController]、[ChatMessageViews]、[SheetPickers] 与 [HeyboxSettingsDialog]。
 */
class AiSummaryBottomSheet(
    private val activity: Activity,
    private val linkId: String,
    data: ExtractedData
) {

    companion object {
        private const val TAG = "HeyboxAI_Sheet"

        private var activeDialogRef = WeakReference<Dialog>(null)
        private var activeOwnerRef = WeakReference<Activity>(null)
        private var activeSheetRef = WeakReference<AiSummaryBottomSheet>(null)
        private var lastShowElapsedMs = 0L

        fun isNightMode(activity: Activity): Boolean = SheetPalette.isNightMode(activity)

        fun isShowingFor(owner: Activity): Boolean =
            activeOwnerRef.get() === owner && activeDialogRef.get()?.isShowing == true

        /**
         * 若指定 Activity 当前正展示 AI 面板，返回其绑定的 linkId（可能为空串）；未展示返回 null。
         */
        fun getShowingLinkIdFor(owner: Activity): String? {
            if (!isShowingFor(owner)) return null
            return activeSheetRef.get()?.linkId
        }

        /**
         * 宿主配置变更（小窗/分屏/尺寸变化/旋屏/深浅色切换）通知：
         * - 小窗、分屏、旋屏等非深浅色变化：保留弹窗并动态刷新留白与安全区，不再强制关闭；
         * - 深浅色模式变化：若当前未在生成，关闭旧配色弹窗避免主题错位；若正在生成则保留直至结束。
         */
        fun onActivityConfigChanged(owner: Activity) {
            if (activeOwnerRef.get() !== owner) return
            val sheet = activeSheetRef.get() ?: return
            if (!sheet.isSheetUiAlive()) return
            val nightChanged = sheet.pal.dark != isNightMode(owner)
            if (nightChanged && !sheet.isGenerating()) {
                dismissCurrent()
                return
            }
            sheet.onHostConfigurationChanged()
        }

        fun dismissForActivity(owner: Activity) {
            if (activeOwnerRef.get() === owner) {
                dismissCurrent()
            }
        }

        fun dismissCurrent() {
            try {
                val old = activeDialogRef.get()
                if (old != null && old.isShowing) {
                    old.dismiss()
                }
            } catch (_: Throwable) {}
            activeDialogRef.clear()
            activeOwnerRef.clear()
            activeSheetRef.clear()
        }
    }

    private val initialData: ExtractedData = data
    private val pal = SheetPalette(isNightMode(activity))
    private val ui = SheetUiKit(activity, pal)
    private val markdown = MarkdownRenderer(ui)
    private val messageViews = ChatMessageViews(ui, markdown)
    private val sessionHost = object : ChatSessionController.HostCallbacks {
        override fun getUiPostView(): View = statusTv
        override fun isUiAlive(): Boolean = isSheetUiAlive()
        override fun onGeneratingChanged(generating: Boolean) = handleGeneratingChanged(generating)
        override fun onStatusChanged(text: String, isError: Boolean) = handleStatusChanged(text, isError)
        override fun onScopeRestored(scope: SummaryScope) = handleScopeRestored(scope)
        override fun onConfigRefreshed(config: AiConfig.ConfigData) = handleConfigRefreshed(config)
        override fun onRebuildMessages(
            messages: List<AiClient.Message>,
            reasonings: List<String>,
            welcomeText: String?,
            showReasoning: Boolean
        ) = handleRebuildMessages(messages, reasonings, welcomeText, showReasoning)
        override fun onAppendUserBubble(displayText: String) = handleAppendUserBubble(displayText)
        override fun onCreateStreamingBubble(): ChatMessageViews.StreamingBubbleHandle =
            messageViews.createStreamingHandle(messageContainer)
        override fun onFollowScrollBottom() = handleFollowScrollBottom()
        override fun onRestoreUserInput(text: String) = handleRestoreUserInput(text)
        override fun onNeedApiKey() = handleNeedApiKey()
    }
    private lateinit var controller: ChatSessionController

    private fun isGenerating(): Boolean = ::controller.isInitialized && controller.generating

    private val dialog = object : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onBackPressed() {
            dismissSheet()
        }
    }

    private val childDialogs = mutableListOf<Dialog>()
    private var dismissing = false
    private var dimFraction = 0f
    private var dimAnimator: ValueAnimator? = null
    private var activeVelocityTracker: VelocityTracker? = null
    private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
    private var headerDividerVisible = false
    private var lastTopSystemInset = 0

    private fun hasVisibleChildDialog(): Boolean =
        childDialogs.any { it.isShowing } || HeyboxSettingsDialog.isShowingFor(activity)

    private lateinit var rootView: FrameLayout
    private lateinit var sheetView: LinearLayout
    private lateinit var messageContainer: LinearLayout
    private lateinit var statusTv: TextView
    private lateinit var inputEt: EditText
    private lateinit var sendBtn: ImageView
    private lateinit var headerDivider: View
    private lateinit var scopeBtn: TextView
    private lateinit var modelSubtitleTv: TextView
    private lateinit var quickChipScroll: HorizontalScrollView
    private lateinit var chipContainer: LinearLayout
    private lateinit var scrollView: ScrollView

    private val sendArrowDrawable by lazy { GlyphDrawable(GlyphDrawable.Kind.ARROW_UP, pal.primaryBtnText) }
    private val sendStopDrawable by lazy { GlyphDrawable(GlyphDrawable.Kind.STOP, pal.primaryBtnText) }

    fun show(bypassThrottle: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!bypassThrottle && now - lastShowElapsedMs < 450L) return
        if (activity.isFinishing || activity.isDestroyed) return

        dismissCurrent()

        controller = ChatSessionController.acquire(activity, linkId, initialData)
        val root = createView()
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setWindowAnimations(0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                @Suppress("DEPRECATION")
                setDecorFitsSystemWindows(false)
            }
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            ui.applyBlurBehind(dialog)
        }

        dialog.setOnDismissListener {
            if (activeDialogRef.get() == dialog) {
                activeDialogRef.clear()
                activeOwnerRef.clear()
                activeSheetRef.clear()
            }
            preDrawListener?.let { listener ->
                if (::sheetView.isInitialized) {
                    sheetView.viewTreeObserver.removeOnPreDrawListener(listener)
                }
            }
            preDrawListener = null
            dimAnimator?.cancel()
            dimAnimator = null
            activeVelocityTracker?.recycle()
            activeVelocityTracker = null
            if (::sheetView.isInitialized) sheetView.animate().cancel()
            if (::headerDivider.isInitialized) headerDivider.animate().cancel()

            childDialogs.toList().forEach { runCatching { it.dismiss() } }
            childDialogs.clear()
            if (activity.isFinishing || activity.isDestroyed) {
                HeyboxSettingsDialog.dismissForActivity(activity)
            }
            if (::controller.isInitialized) {
                controller.detachHost(sessionHost)
            }
        }

        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                sheetView.viewTreeObserver.removeOnPreDrawListener(this)
                preDrawListener = null
                sheetView.translationY = sheetView.height.toFloat()
                setDimFraction(0f)
                sheetView.animate()
                    .translationY(0f)
                    .setDuration(240)
                    .setInterpolator(DecelerateInterpolator(1.6f))
                    .start()
                animateDimFraction(0f, 1f, 240L)
                return true
            }
        }
        preDrawListener = listener
        sheetView.viewTreeObserver.addOnPreDrawListener(listener)

        try {
            dialog.show()
            lastShowElapsedMs = SystemClock.elapsedRealtime()
            activeDialogRef = WeakReference(dialog)
            activeOwnerRef = WeakReference(activity)
            activeSheetRef = WeakReference(this)
            controller.attachHost(sessionHost)
            controller.loadSessionIntoView()
        } catch (e: Throwable) {
            Log.e(TAG, "dialog.show failed", e)
            preDrawListener?.let { l ->
                if (::sheetView.isInitialized) sheetView.viewTreeObserver.removeOnPreDrawListener(l)
            }
            preDrawListener = null
            if (::controller.isInitialized) {
                controller.detachHost(sessionHost)
            }
            activeDialogRef.clear()
            activeOwnerRef.clear()
            activeSheetRef.clear()
        }
    }

    /**
     * 直接按目标透明度构造 ARGB 背景色，避免 ColorDrawable.getAlpha()/setAlpha() 乘法导致的帧跳闪烁。
     */
    private fun setDimFraction(fraction: Float) {
        dimFraction = fraction.coerceIn(0f, 1f)
        if (!::rootView.isInitialized) return
        val alpha = (ui.maxDimAlpha() * dimFraction).toInt().coerceIn(0, 255)
        rootView.setBackgroundColor(Color.argb(alpha, 0, 0, 0))
    }

    private fun animateDimFraction(from: Float, to: Float, duration: Long) {
        dimAnimator?.cancel()
        dimAnimator = ValueAnimator.ofFloat(from.coerceIn(0f, 1f), to.coerceIn(0f, 1f)).apply {
            this.duration = duration
            addUpdateListener { setDimFraction(it.animatedValue as Float) }
            start()
        }
    }

    private fun dismissSheet() {
        if (dismissing) return
        if (!::sheetView.isInitialized || !dialog.isShowing) {
            runCatching { dialog.dismiss() }
            return
        }
        dismissing = true
        animateDimFraction(dimFraction, 0f, 190L)
        sheetView.animate().cancel()
        sheetView.animate()
            .translationY(sheetView.height.toFloat())
            .setDuration(190L)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction { runCatching { dialog.dismiss() } }
            .start()
    }

    private fun scrollToBottom() {
        if (!::scrollView.isInitialized) return
        scrollView.post {
            val child = scrollView.getChildAt(0) ?: return@post
            val y = (child.height + scrollView.paddingTop + scrollView.paddingBottom - scrollView.height).coerceAtLeast(0)
            scrollView.scrollTo(0, y)
        }
    }

    private fun updateSendButtonState() {
        if (!::sendBtn.isInitialized || !::inputEt.isInitialized) return
        val active = controller.generating || !inputEt.text.isNullOrBlank()
        sendBtn.alpha = if (active) 1f else 0.35f
        sendBtn.isEnabled = active
        sendBtn.isClickable = active
    }

    private fun refreshHeaderBadges() {
        val cfg = controller.config
        if (::scopeBtn.isInitialized) {
            scopeBtn.text = "${controller.currentScope.label} ▾"
        }
        if (::modelSubtitleTv.isInitialized) {
            val m = cfg.model.ifBlank { "选择模型" }
            modelSubtitleTv.text = "$m ▾"
        }
    }

    private fun rebuildQuickChips() {
        if (!::chipContainer.isInitialized) return
        chipContainer.removeAllViews()
        val enabled = AiConfig.getQuickPrompts(activity).filter { it.enabled }
        quickChipScroll.visibility = if (enabled.isEmpty()) View.GONE else View.VISIBLE
        for (qp in enabled) {
            val chip = TextView(activity).apply {
                text = qp.label
                textSize = 12f
                setTextColor(pal.chipText)
                gravity = Gravity.CENTER
                setSingleLine(true)
                background = ui.rounded(pal.chipBg, 16, pal.chipStroke)
                setPadding(ui.dp(12), 0, ui.dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ui.dp(32)
                ).apply { rightMargin = ui.dp(8) }
                ui.applyRipple(this, 16)
                setOnClickListener {
                    if (dismissing || controller.generating) return@setOnClickListener
                    controller.sendMessage(qp.prompt, display = qp.label, userTyped = false)
                }
            }
            chipContainer.addView(chip)
        }
    }

    private fun handleSendClick() {
        if (dismissing) return
        if (controller.generating) {
            controller.stopTask()
            return
        }
        val q = inputEt.text.toString().trim()
        if (q.isBlank()) return
        inputEt.setText("")
        controller.sendMessage(q, userTyped = true)
    }

    private fun openSettingsDialog(initialRoute: HeyboxSettingsDialog.Route = HeyboxSettingsDialog.Route.Home) {
        if (dismissing || hasVisibleChildDialog()) return
        HeyboxSettingsDialog.show(
            activity = activity,
            initialRoute = initialRoute,
            currentLinkId = linkId,
            onCurrentHistoryCleared = {
                controller.invalidateTask()
                controller.resetScopeToDefault()
                controller.showWelcomeState()
            },
            onDismiss = {
                if (!isSheetUiAlive()) return@show
                controller.refreshConfig()
                refreshHeaderBadges()
                rebuildQuickChips()
            }
        )
    }

    // ==================== ChatSessionController 回调处理 ====================

    private fun isSheetUiAlive(): Boolean =
        !activity.isFinishing && !activity.isDestroyed && dialog.isShowing && !dismissing

    private fun handleGeneratingChanged(generating: Boolean) {
        if (!::sendBtn.isInitialized) return
        sendBtn.setImageDrawable(if (generating) sendStopDrawable else sendArrowDrawable)
        sendBtn.contentDescription = if (generating) "停止生成" else "发送"
        if (::quickChipScroll.isInitialized) {
            quickChipScroll.alpha = if (generating) 0.45f else 1f
        }
        updateSendButtonState()
    }

    private fun handleStatusChanged(text: String, isError: Boolean) {
        if (!::statusTv.isInitialized) return
        statusTv.setTextColor(if (isError) pal.danger else pal.text3)
        statusTv.maxLines = when {
            isError -> 3
            text.contains("上限") || text.contains("仅抓到") -> 2
            else -> 1
        }
        statusTv.text = text
        statusTv.setOnClickListener(
            if (isError && text.length > 24) {
                View.OnClickListener {
                    Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
                }
            } else {
                null
            }
        )
    }

    private fun handleScopeRestored(scope: SummaryScope) {
        if (::scopeBtn.isInitialized) scopeBtn.text = "${scope.label} ▾"
    }

    private fun handleConfigRefreshed(config: AiConfig.ConfigData) {
        refreshHeaderBadges()
        if (config.visionEnabled && !controller.generating && controller.currentSession.messages.isEmpty()) {
            // 同步欢迎文案中的看图提示状态
            refreshHeaderBadges()
        }
    }

    private fun handleRebuildMessages(
        messages: List<AiClient.Message>,
        reasonings: List<String>,
        welcomeText: String?,
        showReasoning: Boolean
    ) {
        if (!::messageContainer.isInitialized) return
        messageViews.hideLatestRegenerateButton()
        messageContainer.removeAllViews()
        if (messages.isEmpty() && welcomeText != null) {
            messageContainer.addView(
                messageViews.buildAssistantBubble(
                    answerMarkdown = welcomeText,
                    isWelcome = true
                )
            )
        } else {
            val lastAssistantIdx = messages.indexOfLast { it.role == "assistant" }
            for (i in messages.indices) {
                val m = messages[i]
                if (m.role == "user") {
                    messageContainer.addView(messageViews.buildUserBubble(m.content))
                } else {
                    val canRegenerate = i == lastAssistantIdx && i > 0 && messages[i - 1].role == "user"
                    val onRegen: (() -> Unit)? = if (canRegenerate) {
                        { controller.regenerateLast() }
                    } else {
                        null
                    }
                    messageContainer.addView(
                        messageViews.buildAssistantBubble(
                            answerMarkdown = m.content,
                            reasoning = reasonings.getOrNull(i).orEmpty(),
                            showReasoning = showReasoning,
                            isWelcome = false,
                            onRegenerate = onRegen
                        )
                    )
                }
            }
        }
        scrollToBottom()
    }

    private fun handleAppendUserBubble(displayText: String) {
        if (!::messageContainer.isInitialized) return
        messageViews.hideLatestRegenerateButton()
        messageContainer.addView(messageViews.buildUserBubble(displayText))
        scrollToBottom()
    }

    private fun handleFollowScrollBottom() {
        if (!::scrollView.isInitialized) return
        val child = scrollView.getChildAt(0) ?: return
        val range = child.height + scrollView.paddingTop + scrollView.paddingBottom - scrollView.height
        if (range - scrollView.scrollY < ui.dp(120)) {
            scrollToBottom()
        }
    }

    private fun handleRestoreUserInput(text: String) {
        if (::inputEt.isInitialized && inputEt.text.isNullOrEmpty()) {
            inputEt.setText(text)
            inputEt.setSelection(text.length)
        }
    }

    private fun handleNeedApiKey() {
        Toast.makeText(activity, "首次使用请先添加供应商并填写 API Key", Toast.LENGTH_SHORT).show()
        openSettingsDialog(HeyboxSettingsDialog.Route.Providers)
    }

    private fun computeDefaultTopMargin(containerHeightPx: Int = 0): Int {
        val isLandscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape || activity.isInMultiWindowMode) {
            // 横屏与小窗/分屏模式下空间紧凑，收紧顶部留白避免小窗有效阅读区过窄
            return ui.dp(12)
        }
        val refHeight = containerHeightPx.takeIf { it > 0 }
            ?: activity.resources.displayMetrics.heightPixels
        // 还原原版 10% 屏高顶部留白
        return (refHeight * 0.10).toInt()
    }

    private fun updateSheetTopMargin(topSysInset: Int = lastTopSystemInset) {
        if (!::sheetView.isInitialized || !::rootView.isInitialized) return
        val lp = sheetView.layoutParams as? FrameLayout.LayoutParams ?: return
        val desiredTop = maxOf(computeDefaultTopMargin(rootView.height), topSysInset + ui.dp(8))
        if (lp.topMargin != desiredTop) {
            lp.topMargin = desiredTop
            sheetView.layoutParams = lp
        }
    }

    private fun onHostConfigurationChanged() {
        if (!isSheetUiAlive() || !::rootView.isInitialized || !::sheetView.isInitialized) return
        if (activity.isInMultiWindowMode) {
            lastTopSystemInset = 0
        }
        updateSheetTopMargin()
        rootView.requestApplyInsets()
        childDialogs.toList().forEach { d ->
            if (d.isShowing) {
                runCatching { d.window?.decorView?.requestApplyInsets() }
            }
        }
    }

    // ==================== 视图构建 ====================

    private fun createView(): View {
        val outerContainer = FrameLayout(activity).apply {
            setBackgroundColor(Color.TRANSPARENT)
            ui.disableForceDark(this)
            setOnClickListener { dismissSheet() }
        }
        rootView = outerContainer

        val sheetLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.roundedCorners(pal.bg, 20, 20, 0, 0)
            setPadding(0, ui.dp(4), 0, ui.dp(10))
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        sheetView = sheetLayout

        val sheetLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ).apply {
            gravity = Gravity.BOTTOM
            topMargin = computeDefaultTopMargin()
        }
        outerContainer.addView(sheetLayout, sheetLp)

        // 窗口尺寸改变（小窗缩放、分屏切换、旋屏）时动态更新顶部留白
        outerContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val hChanged = (bottom - top) != (oldBottom - oldTop)
            val wChanged = (right - left) != (oldRight - oldLeft)
            if (hChanged || wChanged) {
                outerContainer.post { updateSheetTopMargin() }
            }
        }

        // 统一 API 26-35 安全区与软键盘适配（显式消费 insets 防止 API 30-34 双重键盘留白）
        outerContainer.setOnApplyWindowInsetsListener { _, insets ->
            val topSys: Int
            val bottomInset: Int
            val leftSys: Int
            val rightSys: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                topSys = sys.top
                bottomInset = maxOf(sys.bottom, ime.bottom)
                leftSys = sys.left
                rightSys = sys.right
                lastTopSystemInset = topSys
                updateSheetTopMargin(topSys)
                sheetLayout.setPadding(leftSys, ui.dp(4), rightSys, ui.dp(10) + bottomInset)
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                topSys = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottomInset = insets.systemWindowInsetBottom
                @Suppress("DEPRECATION")
                leftSys = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                rightSys = insets.systemWindowInsetRight
                lastTopSystemInset = topSys
                updateSheetTopMargin(topSys)
                sheetLayout.setPadding(leftSys, ui.dp(4), rightSys, ui.dp(10) + bottomInset)
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }

        // 顶部下拉手柄（48dp 触控区 + VelocityTracker 轻扫关闭 + ACTION_CANCEL 回弹）
        sheetLayout.addView(buildDragHandle(sheetLayout))

        // 顶部主栏
        sheetLayout.addView(buildHeaderBar())

        // 滚动渐显分隔线（布尔状态防抖，避免每像素重启渐变动画）
        headerDivider = View(activity).apply {
            setBackgroundColor(pal.stroke)
            alpha = 0f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        }
        sheetLayout.addView(headerDivider)

        // 中部消息滚动区（键盘弹出导致高度收缩时自动保持贴底）
        scrollView = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                bottomMargin = ui.dp(6)
            }
        }
        messageContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(8))
        }
        scrollView.addView(messageContainer)
        scrollView.setOnScrollChangeListener { _, _, y, _, _ ->
            val shouldShow = y > 0
            if (shouldShow != headerDividerVisible) {
                headerDividerVisible = shouldShow
                headerDivider.animate().cancel()
                headerDivider.animate().alpha(if (shouldShow) 1f else 0f).setDuration(120).start()
            }
        }
        scrollView.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if ((bottom - top) < (oldBottom - oldTop)) {
                scrollToBottom()
            }
        }
        sheetLayout.addView(scrollView)

        // 状态栏（常规单行，错误时允许最多 3 行并支持点击查看完整错误）
        statusTv = TextView(activity).apply {
            text = "就绪 · ${controller.currentScope.label}"
            textSize = 11.5f
            setTextColor(pal.text3)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = ui.dp(16)
                rightMargin = ui.dp(16)
                bottomMargin = ui.dp(6)
            }
        }
        sheetLayout.addView(statusTv)

        // 快捷指令横滑栏
        quickChipScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(ui.dp(16), 0, ui.dp(16), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = ui.dp(8) }
        }
        chipContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        rebuildQuickChips()
        quickChipScroll.addView(chipContainer)
        sheetLayout.addView(quickChipScroll)

        // 底部追问输入栏
        sheetLayout.addView(buildInputBar())

        return outerContainer
    }

    private fun buildDragHandle(sheetLayout: LinearLayout): View {
        var startY = 0f
        var isDragging = false
        val dragThreshold = ui.dp(88)
        val flingVelocityThreshold = ui.dp(650).toFloat()

        fun addRawMovement(tracker: VelocityTracker?, event: MotionEvent) {
            if (tracker == null) return
            val screenEvent = MotionEvent.obtain(event)
            screenEvent.offsetLocation(event.rawX - event.x, event.rawY - event.y)
            tracker.addMovement(screenEvent)
            screenEvent.recycle()
        }

        val handleContainer = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(24)).apply {
                topMargin = ui.dp(4)
                bottomMargin = ui.dp(4)
            }
            contentDescription = "下拉关闭 AI 面板"
            setOnClickListener { dismissSheet() }
            setOnTouchListener { v, event ->
                if (dismissing) return@setOnTouchListener true
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        sheetLayout.animate().cancel()
                        dimAnimator?.cancel()
                        startY = event.rawY
                        isDragging = true
                        activeVelocityTracker?.recycle()
                        activeVelocityTracker = VelocityTracker.obtain()
                        addRawMovement(activeVelocityTracker, event)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (isDragging) {
                            addRawMovement(activeVelocityTracker, event)
                            val dy = (event.rawY - startY).coerceAtLeast(0f)
                            sheetLayout.translationY = dy
                            val progress = (dy / sheetLayout.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            setDimFraction(1f - progress)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (isDragging) {
                            isDragging = false
                            addRawMovement(activeVelocityTracker, event)
                            activeVelocityTracker?.computeCurrentVelocity(1000)
                            val vy = activeVelocityTracker?.yVelocity ?: 0f
                            activeVelocityTracker?.recycle()
                            activeVelocityTracker = null

                            val dy = event.rawY - startY
                            if (dy < ui.dp(6) && dy > -ui.dp(6)) {
                                v.performClick()
                            } else if (dy > dragThreshold || vy > flingVelocityThreshold) {
                                dismissSheet()
                            } else {
                                sheetLayout.animate().translationY(0f).setDuration(150).start()
                                animateDimFraction(dimFraction, 1f, 150L)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        isDragging = false
                        activeVelocityTracker?.recycle()
                        activeVelocityTracker = null
                        sheetLayout.animate().translationY(0f).setDuration(150).start()
                        animateDimFraction(dimFraction, 1f, 150L)
                        true
                    }
                    else -> false
                }
            }
        }
        handleContainer.addView(View(activity).apply {
            layoutParams = FrameLayout.LayoutParams(ui.dp(36), ui.dp(4), Gravity.CENTER)
            background = ui.rounded(pal.handle, 2)
        })
        return handleContainer
    }

    private fun buildHeaderBar(): View {
        // 还原最初紧凑单行顶栏：左侧「AI 总结 + 范围胶囊 + 模型胶囊」，右侧「清空 + 设置」（无额外快捷开关行）
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = ui.dp(16)
                rightMargin = ui.dp(8)
                topMargin = ui.dp(2)
                bottomMargin = ui.dp(8)
            }
        }

        val leftBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        leftBox.addView(TextView(activity).apply {
            text = "AI 总结"
            setSingleLine(true)
            textSize = 17f
            setTextColor(pal.text)
            paint.isFakeBoldText = true
        })

        scopeBtn = TextView(activity).apply {
            text = "${controller.currentScope.label} ▾"
            textSize = 12f
            setTextColor(pal.text)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            background = ui.rounded(pal.chipBg, 8, pal.chipStroke)
            setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = ui.dp(8) }
            setSingleLine(true)
            ui.applyRipple(this, 8)
            setOnClickListener {
                if (dismissing || hasVisibleChildDialog()) return@setOnClickListener
                SheetPickers.showScopeSelectionDialog(
                    ui = ui,
                    childDialogs = childDialogs,
                    currentScope = controller.currentScope,
                    postTotalComments = controller.currentData.postTotalComments
                ) { chosen ->
                    controller.selectScope(chosen)
                    refreshHeaderBadges()
                }
            }
        }
        leftBox.addView(scopeBtn)

        modelSubtitleTv = TextView(activity).apply {
            text = "${controller.config.model.ifBlank { "选择模型" }} ▾"
            textSize = 12f
            setTextColor(pal.text2)
            paint.isFakeBoldText = true
            gravity = Gravity.CENTER
            background = ui.rounded(pal.chipBg, 8, pal.chipStroke)
            setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = ui.dp(6) }
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = ui.dp(120)
            ui.applyRipple(this, 8)
            setOnClickListener {
                if (dismissing || hasVisibleChildDialog()) return@setOnClickListener
                SheetPickers.showQuickModelSwitchDialog(
                    ui = ui,
                    childDialogs = childDialogs,
                    currentModel = controller.config.model,
                    onModelSwitched = { providerName, model ->
                        controller.refreshConfig()
                        refreshHeaderBadges()
                        Toast.makeText(activity, "已切换: $model ($providerName)", Toast.LENGTH_SHORT).show()
                    },
                    onOpenSettings = { openSettingsDialog(HeyboxSettingsDialog.Route.Providers) }
                )
            }
        }
        leftBox.addView(modelSubtitleTv)
        titleRow.addView(leftBox)

        val actionGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        actionGroup.addView(ui.textButton("清空", pal.text2) {
            if (dismissing || hasVisibleChildDialog()) return@textButton
            SheetPickers.showClearConfirmDialog(ui, childDialogs) {
                controller.clearSession()
                Toast.makeText(activity, "已清空本帖会话与本地记录", Toast.LENGTH_SHORT).show()
            }
        })
        actionGroup.addView(ui.textButton("设置", pal.text2) { openSettingsDialog() })
        titleRow.addView(actionGroup)

        return titleRow
    }

    private fun buildInputBar(): View {
        val inputBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = ui.dp(16)
                rightMargin = ui.dp(16)
                bottomMargin = ui.dp(4)
            }
        }

        inputEt = EditText(activity).apply {
            hint = "针对本帖内容提问..."
            textSize = 13.5f
            setTextColor(pal.text)
            setHintTextColor(pal.text3)
            background = ui.rounded(pal.inputBg, 19, pal.inputStroke)
            setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8))
            gravity = Gravity.CENTER_VERTICAL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_NONE or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            maxLines = 4
            maxHeight = ui.dp(96)
            minimumHeight = ui.dp(38)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        inputBar.addView(inputEt)

        sendBtn = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9))
            background = ui.rounded(pal.primaryBtnBg, 18)
            ui.applyRipple(this, 18)
            layoutParams = LinearLayout.LayoutParams(ui.dp(36), ui.dp(36)).apply {
                leftMargin = ui.dp(8)
                bottomMargin = ui.dp(1)
            }
            setImageDrawable(sendArrowDrawable)
            contentDescription = "发送"
            setOnClickListener { handleSendClick() }
        }
        inputEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { updateSendButtonState() }
        })
        updateSendButtonState()
        inputBar.addView(sendBtn)
        return inputBar
    }
}
