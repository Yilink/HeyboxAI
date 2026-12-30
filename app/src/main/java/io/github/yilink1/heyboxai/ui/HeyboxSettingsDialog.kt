package io.github.yilink1.heyboxai.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.yilink1.heyboxai.ai.AiClient
import io.github.yilink1.heyboxai.ai.AiUrlNormalizer
import io.github.yilink1.heyboxai.config.AiConfig
import io.github.yilink1.heyboxai.hook.HeyboxHookModule
import io.github.yilink1.heyboxai.hook.SummaryScope
import io.github.yilink1.heyboxai.hook.XiaoheiheFingerprintHelper
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.util.UUID

/**
 * 原生全屏 AI 模型服务设置中心（参照 Fluxdo M3 Expressive 视觉与交互规范，纯原生 View 实现）：
 * - M3E 分段卡片组（outer 20dp / inner 5dp / gap 3dp）、无分隔线无缝顶栏、sans-serif-medium 克制字重
 * - 多供应商列表（置顶分组）、配置/模型双 Tab 与底部胶囊导航、按模型家族分组的底部拉取面板
 * - 供小黑盒「设置 -> 通用设置」入口与帖子内 AI 面板共同复用
 */
class HeyboxSettingsDialog private constructor(
    private val activity: Activity,
    private val initialRoute: Route,
    private val currentLinkId: String,
    private val onCurrentHistoryCleared: (() -> Unit)?,
    private val onDismissCallback: (() -> Unit)?
) {
    sealed class Route {
        object Home : Route()
        object Providers : Route()
        data class ProviderEditor(
            val providerId: String? = null,
            val template: AiConfig.ProviderTemplate? = null,
            val initialTab: Int = 0
        ) : Route()
        object ModelConfig : Route()
        object History : Route()
        data class HistoryDetail(val item: SummaryHistoryManager.CachedHistory) : Route()
        object QuickPrompts : Route()
        object Advanced : Route()
    }

    companion object {
        private const val TAG = "HeyboxAI_Settings"
        private var activeDialogRef = WeakReference<Dialog>(null)
        private var activeOwnerRef = WeakReference<Activity>(null)
        private var activeInstanceRef = WeakReference<HeyboxSettingsDialog>(null)

        fun show(
            activity: Activity,
            initialRoute: Route = Route.Home,
            currentLinkId: String = "",
            onCurrentHistoryCleared: (() -> Unit)? = null,
            onDismiss: (() -> Unit)? = null
        ) {
            if (activity.isFinishing || activity.isDestroyed) return
            dismissCurrent()
            HeyboxSettingsDialog(
                activity = activity,
                initialRoute = initialRoute,
                currentLinkId = currentLinkId,
                onCurrentHistoryCleared = onCurrentHistoryCleared,
                onDismissCallback = onDismiss
            ).open()
        }

        fun isShowingFor(owner: Activity): Boolean =
            activeOwnerRef.get() === owner && activeDialogRef.get()?.isShowing == true

        /**
         * 宿主配置变更（小窗/分屏/旋屏/深浅色切换）通知：
         * 非深浅色变化保留设置窗口并刷新安全区；深浅色变化时关闭旧配色弹窗避免主题错位。
         */
        fun onActivityConfigChanged(owner: Activity) {
            if (activeOwnerRef.get() !== owner) return
            val instance = activeInstanceRef.get() ?: return
            if (!instance.isAlive()) return
            if (instance.pal.dark != AiSummaryBottomSheet.isNightMode(owner)) {
                dismissCurrent()
                return
            }
            instance.onHostConfigurationChanged()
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
            } catch (ignored: Throwable) {}
            activeDialogRef.clear()
            activeOwnerRef.clear()
            activeInstanceRef.clear()
        }

        private val MD_HEADER_REGEX = Regex("""(?m)^#{1,6}\s*""")
        private val MD_SYMBOL_REGEX = Regex("""[*_`>#]""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")

        private fun stripMarkdownSnippet(raw: String): String {
            if (raw.isBlank()) return ""
            val head = if (raw.length > 240) raw.substring(0, 240) else raw
            return MULTI_SPACE_REGEX.replace(
                MD_SYMBOL_REGEX.replace(MD_HEADER_REGEX.replace(head, ""), ""),
                " "
            ).trim()
        }

        private val FAMILY_ORDER = listOf(
            "GPT", "Claude", "Gemini", "DeepSeek", "Qwen", "GLM",
            "Kimi", "Doubao", "Grok", "Mistral", "Llama", "MiniMax", "Embedding", "Other"
        )

        private fun modelFamily(modelId: String): String {
            val id = modelId.lowercase()
            return when {
                id.contains("gpt") || Regex("(^|[^a-z])o[1-9]").containsMatchIn(id) -> "GPT"
                id.contains("claude") -> "Claude"
                id.contains("gemini") -> "Gemini"
                id.contains("deepseek") -> "DeepSeek"
                Regex("qwen|qwq|qvq").containsMatchIn(id) -> "Qwen"
                Regex("doubao|ark").containsMatchIn(id) -> "Doubao"
                id.contains("glm") || id.contains("zhipu") -> "GLM"
                id.contains("kimi") || id.contains("moonshot") -> "Kimi"
                id.contains("grok") || id.contains("xai") -> "Grok"
                id.contains("mistral") -> "Mistral"
                id.contains("llama") || id.contains("meta") -> "Llama"
                id.contains("minimax") -> "MiniMax"
                Regex("embed(?:ding)?").containsMatchIn(id) -> "Embedding"
                else -> "Other"
            }
        }
    }

    private class Palette(val dark: Boolean) {
        // 贴合小黑盒中性黑白灰视觉体系，搭配 M3 Expressive 现代留白与分段卡片工艺
        val surface = if (dark) 0xFF121316.toInt() else 0xFFFFFFFF.toInt()
        val surfaceLow = if (dark) 0xFF1B1C20.toInt() else 0xFFF5F6F8.toInt()
        val surfaceNav = if (dark) 0xFF16171B.toInt() else 0xFFFAFAFB.toInt()
        val surfaceHigh = if (dark) 0xFF24262C.toInt() else 0xFFECEEF2.toInt()
        val sheetBg = if (dark) 0xFF1A1B1F.toInt() else 0xFFFFFFFF.toInt()

        val primary = if (dark) 0xFFECECEE.toInt() else 0xFF1F2126.toInt()
        val onPrimary = if (dark) 0xFF141518.toInt() else 0xFFFFFFFF.toInt()
        val primarySoft = if (dark) 0x1FFFFFFF else 0x121F2126
        val primaryOutline = if (dark) 0x42FFFFFF else 0x331F2126

        val secondaryContainer = if (dark) 0xFF2A2D35.toInt() else 0xFFE8EAEE.toInt()
        val onSecondaryContainer = if (dark) 0xFFECECEE.toInt() else 0xFF1A1C20.toInt()

        val onSurface = if (dark) 0xFFECECEE.toInt() else 0xFF1A1C20.toInt()
        val onSurfaceVariant = if (dark) 0xFF9699A2.toInt() else 0xFF666A73.toInt()
        val outline = if (dark) 0xFF757882.toInt() else 0xFF8E929B.toInt()
        val chevron = if (dark) 0x669699A2 else 0x668E929B
        val outlineVariant = if (dark) 0xFF2E3038.toInt() else 0xFFDFE2E8.toInt()
        val hairline = if (dark) 0x1FFFFFFF else 0x12000000

        val error = if (dark) 0xFFF07F78.toInt() else 0xFFBA3B3B.toInt()
        val errorMuted = if (dark) 0xB8F07F78.toInt() else 0xB8BA3B3B.toInt()
        val errorSoft = if (dark) 0xFF311E1F.toInt() else 0xFFFBEAEA.toInt()
        val success = if (dark) 0xFF6BC288.toInt() else 0xFF2E7D32.toInt()
        val successSoft = if (dark) 0xFF1B2C22.toInt() else 0xFFEAF6EC.toInt()
        val warn = if (dark) 0xFFE2A75A.toInt() else 0xFFB36814.toInt()
        val warnSoft = if (dark) 0xFF2F261A.toInt() else 0xFFFFF4E3.toInt()

        val ripple = if (dark) 0x20FFFFFF else 0x12000000
        val dimOverlay = if (dark) 0xA8000000.toInt() else 0x73000000.toInt()
        val handle = if (dark) 0xFF3A3D47.toInt() else 0xFFD4D6DD.toInt()

        val avatarPairs: List<Pair<Int, Int>> = if (dark) {
            listOf(
                0xFF272A32.toInt() to 0xFFDADCE2.toInt(),
                0xFF2B2836.toInt() to 0xFFC5B8EB.toInt(),
                0xFF212E29.toInt() to 0xFF9ACBB3.toInt(),
                0xFF332A23.toInt() to 0xFFE0B892.toInt(),
                0xFF32252C.toInt() to 0xFFDEA3BC.toInt(),
                0xFF222E33.toInt() to 0xFF96C7D6.toInt()
            )
        } else {
            listOf(
                0xFFECEEF2.toInt() to 0xFF2F333D.toInt(),
                0xFFF1EEF8.toInt() to 0xFF5D4B94.toInt(),
                0xFFEAF3EE.toInt() to 0xFF2C6B4B.toInt(),
                0xFFF7EFE6.toInt() to 0xFF965E28.toInt(),
                0xFFF7ECF0.toInt() to 0xFF9E4467.toInt(),
                0xFFE9F2F5.toInt() to 0xFF28697A.toInt()
            )
        }
    }

    private val pal = Palette(AiSummaryBottomSheet.isNightMode(activity))
    private val sheetUi by lazy { SheetUiKit(activity, SheetPalette(pal.dark)) }
    private val markdownRenderer by lazy { MarkdownRenderer(sheetUi) }
    private val tfRegular: Typeface = Typeface.SANS_SERIF
    private val tfMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val errHandler = CoroutineExceptionHandler { _, t ->
        Log.w(TAG, "settings coroutine failed: ${t.message}")
    }
    private var routeJob: CompletableJob = SupervisorJob()
    private var routeScope: CoroutineScope = CoroutineScope(routeJob + Dispatchers.Main + errHandler)
    private var routeGeneration: Int = 0
    private val childDialogs = mutableListOf<Dialog>()
    private val routeStack = ArrayDeque<Route>()
    private lateinit var dialog: Dialog
    private lateinit var rootContainer: FrameLayout
    private lateinit var pageContainer: FrameLayout
    private var topInsetPx = 0
    private var navBottomInsetPx = 0
    private var bottomInsetPx = 0
    private var leftInsetPx = 0
    private var rightInsetPx = 0

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
    private fun dpF(v: Float): Float = v * activity.resources.displayMetrics.density

    private fun isAlive(): Boolean =
        !activity.isFinishing && !activity.isDestroyed && ::dialog.isInitialized && dialog.isShowing

    private fun rounded(
        color: Int,
        radiusDp: Float,
        strokeColor: Int? = null,
        strokeWidthDp: Float = 0.8f
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dpF(radiusDp)
        if (strokeColor != null) setStroke(dpF(strokeWidthDp).toInt().coerceAtLeast(1), strokeColor)
    }

    private fun roundedCorners(
        color: Int,
        tl: Float,
        tr: Float,
        br: Float,
        bl: Float,
        strokeColor: Int? = null,
        strokeWidthDp: Float = 0.8f
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadii = floatArrayOf(
            dpF(tl), dpF(tl), dpF(tr), dpF(tr),
            dpF(br), dpF(br), dpF(bl), dpF(bl)
        )
        if (strokeColor != null) setStroke(dpF(strokeWidthDp).toInt().coerceAtLeast(1), strokeColor)
    }

    private fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun View.withRipple(radiusDp: Float = 0f) {
        val content = background
        val mask = if (radiusDp > 0f) rounded(Color.WHITE, radiusDp) else ColorDrawable(Color.WHITE)
        background = RippleDrawable(ColorStateList.valueOf(pal.ripple), content, mask)
    }

    private fun View.withRippleCorners(tl: Float, tr: Float, br: Float, bl: Float) {
        val content = background
        val mask = roundedCorners(Color.WHITE, tl, tr, br, bl)
        background = RippleDrawable(ColorStateList.valueOf(pal.ripple), content, mask)
    }

    private fun showToast(msg: String) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }

    private fun copyToClipboard(label: String, text: String): Boolean {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        return runCatching {
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
    }

    private fun readClipboardText(): String {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return runCatching {
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0)?.coerceToText(activity)?.toString()?.trim().orEmpty()
            } else {
                ""
            }
        }.getOrDefault("")
    }

    private fun dismissChildDialogs() {
        childDialogs.toList().forEach { runCatching { if (it.isShowing) it.dismiss() } }
        childDialogs.clear()
    }

    private fun resetRouteScope() {
        routeGeneration++
        routeJob.cancel()
        routeJob = SupervisorJob()
        routeScope = CoroutineScope(routeJob + Dispatchers.Main + errHandler)
    }

    private fun isRouteAlive(gen: Int): Boolean = isAlive() && gen == routeGeneration

    private fun open() {
        AiConfig.ensureProvidersMigrated(activity)

        dialog = object : Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar) {
            @Deprecated("Deprecated in Java")
            override fun onBackPressed() {
                if (routeStack.size > 1) {
                    popRoute()
                } else {
                    dismiss()
                }
            }
        }
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)

        topInsetPx = resolveStatusBarHeight()
        navBottomInsetPx = resolveNavBarHeight()
        bottomInsetPx = navBottomInsetPx

        val root = FrameLayout(activity).apply {
            setBackgroundColor(pal.surface)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isForceDarkAllowed = false
            }
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootContainer = root
        pageContainer = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(pageContainer)

        root.setOnApplyWindowInsetsListener { _, insets ->
            val newTop: Int
            val newNavBottom: Int
            val newBottom: Int
            val newLeft: Int
            val newRight: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                newTop = sys.top
                newNavBottom = sys.bottom
                newBottom = maxOf(sys.bottom, ime.bottom)
                newLeft = sys.left
                newRight = sys.right
            } else {
                @Suppress("DEPRECATION")
                newTop = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                newBottom = insets.systemWindowInsetBottom
                newNavBottom = navBottomInsetPx
                @Suppress("DEPRECATION")
                newLeft = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                newRight = insets.systemWindowInsetRight
            }
            if (newTop != topInsetPx || newBottom != bottomInsetPx ||
                newLeft != leftInsetPx || newRight != rightInsetPx || newNavBottom != navBottomInsetPx
            ) {
                topInsetPx = newTop
                navBottomInsetPx = newNavBottom
                bottomInsetPx = newBottom
                leftInsetPx = newLeft
                rightInsetPx = newRight
                if (routeStack.isNotEmpty()) {
                    applyInsetsToCurrentPage()
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }

        dialog.setContentView(root)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(pal.surface))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                @Suppress("DEPRECATION")
                setDecorFitsSystemWindows(false)
            }
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            @Suppress("DEPRECATION")
            clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS)
            @Suppress("DEPRECATION")
            statusBarColor = pal.surface
            @Suppress("DEPRECATION")
            navigationBarColor = pal.surface
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val appearance = if (pal.dark) 0 else (
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    )
                insetsController?.setSystemBarsAppearance(
                    appearance,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            } else if (!pal.dark) {
                @Suppress("DEPRECATION")
                var flags = decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    @Suppress("DEPRECATION")
                    flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                }
                @Suppress("DEPRECATION")
                decorView.systemUiVisibility = flags
            }
        }

        dialog.setOnDismissListener {
            routeJob.cancel()
            dismissChildDialogs()
            if (activeDialogRef.get() == dialog) {
                activeDialogRef.clear()
                activeOwnerRef.clear()
                activeInstanceRef.clear()
            }
            onDismissCallback?.invoke()
        }

        activeDialogRef = WeakReference(dialog)
        activeOwnerRef = WeakReference(activity)
        activeInstanceRef = WeakReference(this)
        routeStack.clear()
        if (initialRoute !is Route.Home) {
            routeStack.addLast(Route.Home)
        }
        routeStack.addLast(initialRoute)
        renderCurrentRoute(animate = 0)
        try {
            dialog.show()
        } catch (e: Throwable) {
            Log.e(TAG, "settings dialog show failed", e)
            routeJob.cancel()
            activeDialogRef.clear()
            activeOwnerRef.clear()
            activeInstanceRef.clear()
        }
    }

    private fun onHostConfigurationChanged() {
        if (!isAlive()) return
        if (::rootContainer.isInitialized) {
            rootContainer.requestApplyInsets()
        }
    }

    private fun applyInsetsToCurrentPage() {
        val current = pageContainer.getChildAt(0) ?: return
        current.setPadding(leftInsetPx, topInsetPx, rightInsetPx, bottomInsetPx)
    }

    private fun pushRoute(route: Route) {
        routeStack.addLast(route)
        renderCurrentRoute(animate = 1)
    }

    private fun popRoute() {
        if (routeStack.size <= 1) {
            dialog.dismiss()
            return
        }
        routeStack.removeLast()
        renderCurrentRoute(animate = -1)
    }

    private fun refreshCurrentRoute() {
        renderCurrentRoute(animate = 0)
    }

    private fun renderCurrentRoute(animate: Int) {
        resetRouteScope()
        dismissChildDialogs()
        val route = routeStack.lastOrNull() ?: return
        val newView = when (route) {
            is Route.Home -> buildHomePage()
            is Route.Providers -> buildProvidersPage()
            is Route.ProviderEditor -> buildProviderEditorPage(route)
            is Route.ModelConfig -> buildModelConfigPage()
            is Route.History -> buildHistoryPage()
            is Route.HistoryDetail -> buildHistoryDetailPage(route.item)
            is Route.QuickPrompts -> buildQuickPromptsPage()
            is Route.Advanced -> buildAdvancedPage()
        }
        newView.setPadding(leftInsetPx, topInsetPx, rightInsetPx, bottomInsetPx)
        pageContainer.removeAllViews()
        pageContainer.addView(
            newView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        if (animate != 0) {
            val offset = dp(if (animate > 0) 20 else -20).toFloat()
            newView.translationX = offset
            newView.alpha = 0.4f
            newView.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(150)
                .setInterpolator(DecelerateInterpolator())
                .withLayer()
                .start()
        }
    }

    // ==================== M3 Expressive 通用组件 ====================

    /**
     * 无缝顶栏：与画布同底色、无生硬分隔线、左对齐 20sp 标题（对齐 Fluxdo 全部页面）。
     */
    private fun buildPageShell(
        title: String,
        onBack: () -> Unit = { popRoute() },
        rightActions: (LinearLayout.() -> Unit)? = null
    ): Pair<LinearLayout, FrameLayout> {
        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.surface)
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(pal.surface)
            setPadding(dp(4), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
        }

        val backBtn = ImageView(activity).apply {
            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.BACK, pal.primary))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            contentDescription = "返回"
            withRipple(24f)
            setOnClickListener { onBack() }
        }
        topBar.addView(backBtn)

        val titleTv = TextView(activity).apply {
            text = title
            textSize = 20f
            typeface = tfRegular
            setTextColor(pal.onSurface)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(titleTv)

        if (rightActions != null) {
            val actionsRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            actionsRow.rightActions()
            topBar.addView(actionsRow)
        }

        val bodyHost = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        page.addView(topBar)
        page.addView(bodyHost)
        return page to bodyHost
    }

    private fun buildTopIconBtn(
        kind: SettingsIconDrawable.Kind,
        tint: Int = pal.primary,
        desc: String,
        onClick: () -> Unit
    ): ImageView = ImageView(activity).apply {
        setImageDrawable(SettingsIconDrawable(kind, tint))
        setPadding(dp(11), dp(11), dp(11), dp(11))
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        contentDescription = desc
        withRipple(22f)
        setOnClickListener { onClick() }
    }

    /**
     * M3 Expressive SegmentedCardGroup：
     * 每条独立成块、组首/组尾 20dp 大圆角、相邻处 5dp 小圆角、块间 3dp 细缝，无传统 Divider。
     */
    private fun buildSegmentedGroup(
        items: List<View>,
        horizontalMarginDp: Int = 16
    ): LinearLayout {
        val group = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(horizontalMarginDp)
                rightMargin = dp(horizontalMarginDp)
            }
        }
        val count = items.size
        items.forEachIndexed { idx, child ->
            val topR = if (idx == 0) 16f else 4f
            val botR = if (idx == count - 1) 16f else 4f
            child.background = roundedCorners(pal.surfaceLow, topR, topR, botR, botR)
            child.withRippleCorners(topR, topR, botR, botR)
            child.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (idx > 0) topMargin = dp(3)
            }
            group.addView(child)
        }
        return group
    }

    private fun buildSegmentedEntry(
        icon: SettingsIconDrawable.Kind,
        title: String,
        subtitle: String? = null,
        subtitleTag: String? = null,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(dp(18), dp(14), dp(14), dp(14))
            setOnClickListener { onClick() }
        }
        row.addView(ImageView(activity).apply {
            setImageDrawable(SettingsIconDrawable(icon, pal.onSurfaceVariant))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                rightMargin = dp(16)
            }
        })
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(activity).apply {
            text = title
            textSize = 15.5f
            typeface = tfRegular
            setTextColor(pal.onSurface)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        })
        if (!subtitle.isNullOrBlank()) {
            col.addView(TextView(activity).apply {
                if (subtitleTag != null) tag = subtitleTag
                text = subtitle
                textSize = 12.5f
                typeface = tfRegular
                setTextColor(pal.onSurfaceVariant)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
        }
        row.addView(col)
        row.addView(ImageView(activity).apply {
            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHEVRON_RIGHT, pal.chevron))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                leftMargin = dp(8)
            }
        })
        return row
    }

    private fun buildSectionLabel(text: String, topMarginDp: Int = 6): TextView = TextView(activity).apply {
        this.text = text
        textSize = 12f
        typeface = tfMedium
        setTextColor(pal.onSurfaceVariant)
        letterSpacing = 0.03f
        setPadding(dp(4), dp(topMarginDp), dp(4), dp(8))
    }

    /**
     * M3 填充式带内联微标签输入框（对齐 Fluxdo 供应商配置页：直接铺在画布上，不套多余外框）。
     */
    private fun buildLabeledInputBox(
        label: String,
        hintText: String,
        initialText: String = "",
        singleLine: Boolean = true,
        inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT,
        trailingView: View? = null
    ): Pair<LinearLayout, EditText> {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(pal.surfaceHigh, 12f)
            setPadding(dp(16), dp(8), if (trailingView != null) dp(6) else dp(16), dp(10))
        }
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(activity).apply {
            text = label
            textSize = 11.5f
            typeface = tfRegular
            setTextColor(pal.onSurfaceVariant)
        })
        val et = EditText(activity).apply {
            hint = hintText
            setText(initialText)
            textSize = 15.5f
            setTextColor(pal.onSurface)
            setHintTextColor(pal.outline)
            setSingleLine(singleLine)
            inputType = inputTypeFlags
            // 必须在设置 inputType 之后设置 typeface，防止密码框被 Android 重置为等宽字体
            typeface = tfRegular
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            background = null
            setPadding(0, dp(3), 0, 0)
            includeFontPadding = false
        }
        col.addView(et)
        box.addView(col)
        if (trailingView != null) {
            box.addView(trailingView)
        }
        return box to et
    }

    private fun buildFilledPillBtn(
        label: String,
        onClick: () -> Unit
    ): TextView = TextView(activity).apply {
        text = label
        textSize = 14f
        typeface = tfMedium
        gravity = Gravity.CENTER
        setTextColor(pal.onPrimary)
        background = rounded(pal.primary, 20f)
        setPadding(dp(18), dp(8), dp(18), dp(8))
        withRipple(20f)
        setOnClickListener { onClick() }
    }

    private fun buildProviderAvatar(name: String, sizeDp: Int = 44): TextView {
        val idx = kotlin.math.abs(name.hashCode()) % pal.avatarPairs.size
        val (bgCol, fgCol) = pal.avatarPairs[idx]
        val initial = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
        return TextView(activity).apply {
            text = initial
            textSize = if (sizeDp >= 40) 16.5f else 13.5f
            typeface = tfMedium
            setTextColor(fgCol)
            gravity = Gravity.CENTER
            background = circle(bgCol)
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }
    }

    /**
     * 底部弹出 Sheet 脚手架（24dp 顶圆角 + 顶部小手柄，替代笨重的居中弹窗）。
     */
    private fun showBottomSheet(
        title: String? = null,
        maxHeightFraction: Float = 0.78f,
        softInput: Boolean = false,
        buildContent: (dialog: Dialog, contentHost: LinearLayout) -> Unit
    ) {
        if (!isAlive()) return
        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val outer = FrameLayout(activity).apply {
            setBackgroundColor(pal.dimOverlay)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isForceDarkAllowed = false
            }
            setOnClickListener { d.dismiss() }
        }

        val sheet = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availH = View.MeasureSpec.getSize(heightMeasureSpec)
                val clampedSpec = if (availH > 0) {
                    val maxH = (availH * maxHeightFraction).toInt().coerceAtLeast(dp(200))
                    View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
                } else {
                    heightMeasureSpec
                }
                super.onMeasure(widthMeasureSpec, clampedSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = roundedCorners(pal.sheetBg, 24f, 24f, 0f, 0f)
            setPadding(0, dp(10), 0, navBottomInsetPx + dp(14))
            setOnClickListener { }
        }

        // 顶部手柄
        sheet.addView(View(activity).apply {
            background = rounded(pal.handle, 2f)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(10)
            }
        })

        if (!title.isNullOrBlank()) {
            sheet.addView(TextView(activity).apply {
                text = title
                textSize = 17f
                typeface = tfMedium
                setTextColor(pal.onSurface)
                setPadding(dp(20), dp(4), dp(20), dp(12))
            })
        }

        val contentHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        sheet.addView(contentHost)
        buildContent(d, contentHost)

        outer.addView(
            sheet,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM
            }
        )

        outer.setOnApplyWindowInsetsListener { _, insets ->
            val bottomPad = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                maxOf(sys.bottom, ime.bottom)
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            sheet.setPadding(0, dp(10), 0, bottomPad + dp(14))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }

        d.setContentView(outer)
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                @Suppress("DEPRECATION")
                setDecorFitsSystemWindows(false)
            }
            if (softInput) {
                @Suppress("DEPRECATION")
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            }
        }
        childDialogs.add(d)
        d.setOnDismissListener {
            outer.animate().cancel()
            sheet.animate().cancel()
            childDialogs.remove(d)
        }
        outer.alpha = 0f
        sheet.translationY = dp(60).toFloat()
        try {
            d.show()
        } catch (e: Throwable) {
            Log.e(TAG, "showBottomSheet failed", e)
            childDialogs.remove(d)
            return
        }
        outer.animate().alpha(1f).setDuration(160).start()
        sheet.animate().translationY(0f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun showConfirmModal(
        title: String,
        message: String,
        confirmText: String,
        destructive: Boolean = false,
        onConfirm: () -> Unit
    ) {
        if (!isAlive()) return
        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val outer = FrameLayout(activity).apply {
            setBackgroundColor(pal.dimOverlay)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isForceDarkAllowed = false
            }
            setOnClickListener { d.dismiss() }
        }
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.sheetBg, 22f)
            setPadding(dp(22), dp(20), dp(22), dp(18))
            setOnClickListener { }
        }
        card.addView(TextView(activity).apply {
            text = title
            textSize = 18f
            typeface = tfMedium
            setTextColor(pal.onSurface)
        })
        card.addView(TextView(activity).apply {
            text = message
            textSize = 14f
            typeface = tfRegular
            setTextColor(pal.onSurfaceVariant)
            setLineSpacing(dpF(2f), 1f)
            setPadding(0, dp(10), 0, dp(20))
        })

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        btnRow.addView(TextView(activity).apply {
            text = "取消"
            textSize = 14f
            typeface = tfMedium
            setTextColor(pal.primary)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            withRipple(18f)
            setOnClickListener { d.dismiss() }
        })
        val destructiveTextColor = if (pal.dark) 0xFF141518.toInt() else Color.WHITE
        btnRow.addView(TextView(activity).apply {
            text = confirmText
            textSize = 14f
            typeface = tfMedium
            setTextColor(if (destructive) destructiveTextColor else pal.onPrimary)
            background = rounded(if (destructive) pal.error else pal.primary, 18f)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            withRipple(18f)
            setOnClickListener {
                d.dismiss()
                onConfirm()
            }
        })
        card.addView(btnRow)

        outer.addView(
            card,
            FrameLayout.LayoutParams((activity.resources.displayMetrics.widthPixels * 0.82).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            }
        )
        d.setContentView(outer)
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        childDialogs.add(d)
        d.setOnDismissListener { childDialogs.remove(d) }
        try {
            d.show()
        } catch (e: Throwable) {
            Log.e(TAG, "showConfirmModal failed", e)
            childDialogs.remove(d)
        }
    }

    // ==================== 页面 1：HeyboxAI 设置首页 ====================

    private fun buildHomePage(): View {
        val (page, body) = buildPageShell("HeyboxAI 设置", onBack = { dialog.dismiss() })

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(24))
        }

        val providers = AiConfig.getProviders(activity)
        val activeProvider = AiConfig.getActiveProvider(activity)
        val activeModel = AiConfig.getActiveModelId(activity)
        val enabledQuickCount = AiConfig.getQuickPrompts(activity).count { it.enabled }
        val customPrompt = AiConfig.isCustomSystemPrompt(activity)
        val gen = routeGeneration

        val entries = mutableListOf<View>()
        entries.add(
            buildSegmentedEntry(
                icon = SettingsIconDrawable.Kind.SERVER,
                title = "供应商",
                subtitle = if (providers.isNotEmpty()) "已配置 ${providers.size} 个" else "尚未配置，点击添加"
            ) { pushRoute(Route.Providers) }
        )
        val modelSub = when {
            activeModel.isNotBlank() && activeProvider != null -> "$activeModel · ${activeProvider.name}"
            activeModel.isNotBlank() -> activeModel
            else -> "未设置默认模型"
        }
        entries.add(
            buildSegmentedEntry(
                icon = SettingsIconDrawable.Kind.SLIDERS,
                title = "模型配置",
                subtitle = modelSub
            ) { pushRoute(Route.ModelConfig) }
        )
        val historyEntry = buildSegmentedEntry(
            icon = SettingsIconDrawable.Kind.HISTORY,
            title = "会话记录",
            subtitle = "正在读取本地统计...",
            subtitleTag = "home_history_sub"
        ) { pushRoute(Route.History) }
        entries.add(historyEntry)
        entries.add(
            buildSegmentedEntry(
                icon = SettingsIconDrawable.Kind.SPARKLE,
                title = "快捷词管理",
                subtitle = "已启用 $enabledQuickCount 项 · 管理帖子底部快捷提问"
            ) { pushRoute(Route.QuickPrompts) }
        )
        entries.add(
            buildSegmentedEntry(
                icon = SettingsIconDrawable.Kind.GEAR,
                title = "高级设置",
                subtitle = "系统提示词（${if (customPrompt) "已自定义" else "默认"}）、版本与关于"
            ) { pushRoute(Route.Advanced) }
        )

        content.addView(buildSegmentedGroup(entries))

        routeScope.launch {
            val (historyCount, historyBytes) = SummaryHistoryManager.getHistoryStatsSuspend(activity)
            if (!isRouteAlive(gen)) return@launch
            historyEntry.findViewWithTag<TextView>("home_history_sub")?.text =
                if (historyCount > 0) "$historyCount 条缓存 · ${SummaryHistoryManager.formatSize(historyBytes)}" else "暂无本地记录"
        }

        scroll.addView(content)
        body.addView(scroll)
        return page
    }

    // ==================== 页面 2：供应商列表（对齐 Fluxdo 图 7） ====================

    private fun buildProvidersPage(): View {
        val (page, body) = buildPageShell(
            title = "供应商",
            rightActions = {
                addView(buildTopIconBtn(SettingsIconDrawable.Kind.PLUS, pal.primary, "添加供应商") {
                    pushRoute(Route.ProviderEditor(providerId = null, template = null))
                })
            }
        )

        val providers = AiConfig.getProviders(activity)
        if (providers.isEmpty()) {
            val emptyHost = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(32), dp(24), dp(32), dp(48))
            }
            emptyHost.addView(ImageView(activity).apply {
                setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.SERVER, pal.outline))
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { bottomMargin = dp(14) }
            })
            emptyHost.addView(TextView(activity).apply {
                text = "尚未配置供应商"
                textSize = 16.5f
                typeface = tfMedium
                setTextColor(pal.onSurface)
                gravity = Gravity.CENTER
            })
            emptyHost.addView(TextView(activity).apply {
                text = "添加官方 API 或任意 OpenAI 兼容中转站后即可使用"
                textSize = 13f
                typeface = tfRegular
                setTextColor(pal.onSurfaceVariant)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(20))
            })
            emptyHost.addView(
                buildFilledPillBtn("添加供应商") {
                    pushRoute(Route.ProviderEditor(providerId = null, template = null))
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                }
            )
            body.addView(emptyHost)
            return page
        }

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))
        }

        val pinned = providers.filter { it.pinned }
        val others = providers.filterNot { it.pinned }

        if (pinned.isNotEmpty()) {
            content.addView(buildSectionLabel("置顶提供商", topMarginDp = 4))
            pinned.forEach { p -> content.addView(buildProviderCard(p)) }
        }
        if (others.isNotEmpty()) {
            content.addView(buildSectionLabel(if (pinned.isNotEmpty()) "普通提供商" else "全部提供商", topMarginDp = if (pinned.isNotEmpty()) 14 else 4))
            others.forEach { p -> content.addView(buildProviderCard(p)) }
        }

        scroll.addView(content)
        body.addView(scroll)
        return page
    }

    private fun buildProviderCard(p: AiConfig.ProviderProfile): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(pal.surfaceLow, 16f)
            setPadding(dp(16), dp(14), dp(10), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            withRipple(16f)
            setOnClickListener { pushRoute(Route.ProviderEditor(providerId = p.id)) }
        }

        card.addView(buildProviderAvatar(p.name, 44).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(14)
        })

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(TextView(activity).apply {
            text = p.name
            textSize = 15.5f
            typeface = tfMedium
            setTextColor(pal.onSurface)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        })

        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        metaRow.addView(TextView(activity).apply {
            text = "OpenAI"
            textSize = 10.5f
            typeface = tfMedium
            setTextColor(pal.onSurfaceVariant)
            background = rounded(Color.TRANSPARENT, 4f, pal.outlineVariant, 0.8f)
            setPadding(dp(6), dp(1), dp(6), dp(1))
        })
        metaRow.addView(TextView(activity).apply {
            text = "${p.models.size} 个模型"
            textSize = 12f
            typeface = tfRegular
            setTextColor(pal.onSurfaceVariant)
            setPadding(dp(8), 0, 0, 0)
        })
        if (p.apiKey.isBlank() && !AiUrlNormalizer.isLocalEndpoint(p.baseUrl)) {
            metaRow.addView(TextView(activity).apply {
                text = "未填 Key"
                textSize = 10.5f
                typeface = tfMedium
                setTextColor(pal.warn)
                background = rounded(pal.warnSoft, 4f)
                setPadding(dp(6), dp(1), dp(6), dp(1))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) }
            })
        }
        col.addView(metaRow)
        card.addView(col)

        card.addView(ImageView(activity).apply {
            setImageDrawable(
                SettingsIconDrawable(
                    if (p.pinned) SettingsIconDrawable.Kind.PIN_ON else SettingsIconDrawable.Kind.PIN_OFF,
                    if (p.pinned) pal.primary else pal.onSurfaceVariant
                )
            )
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            contentDescription = if (p.pinned) "取消置顶" else "置顶"
            withRipple(20f)
            setOnClickListener {
                AiConfig.toggleProviderPinned(activity, p.id)
                refreshCurrentRoute()
            }
        })

        card.addView(ImageView(activity).apply {
            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHEVRON_RIGHT, pal.chevron))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(2) }
        })

        return card
    }

    // ==================== 页面 3：添加/编辑供应商（对齐 Fluxdo 图 5 & 图 6） ====================

    private fun buildProviderEditorPage(route: Route.ProviderEditor): View {
        val existing = route.providerId?.let { id ->
            AiConfig.getProviders(activity).firstOrNull { it.id == id }
        }
        val isEditing = existing != null
        val draftId = existing?.id ?: UUID.randomUUID().toString()
        var draftName = existing?.name ?: route.template?.name ?: ""
        var draftUrl = existing?.baseUrl ?: route.template?.baseUrl ?: ""
        var draftKey = existing?.apiKey ?: ""
        val draftModels = (existing?.models ?: listOfNotNull(route.template?.defaultModel?.takeIf { it.isNotBlank() })).toMutableList()
        val draftPinned = existing?.pinned ?: false
        var activeTab = route.initialTab.coerceIn(0, 1)
        var testing = false

        var nameEtRef: EditText? = null
        var urlEtRef: EditText? = null
        var keyEtRef: EditText? = null

        fun syncFormDraft() {
            nameEtRef?.let { draftName = it.text.toString().trim() }
            urlEtRef?.let { draftUrl = it.text.toString().trim() }
            keyEtRef?.let { draftKey = it.text.toString().trim() }
        }

        // 测试反馈横幅（仅测试时展开）
        val testBanner = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
            visibility = View.GONE
        }
        val testBannerTv = TextView(activity).apply {
            textSize = 12.5f
            typeface = tfRegular
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        testBanner.addView(testBannerTv)
        testBanner.addView(ImageView(activity).apply {
            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CLOSE, pal.onSurfaceVariant))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener { testBanner.visibility = View.GONE }
        })

        fun showBanner(msg: String, state: Int) {
            testBanner.visibility = View.VISIBLE
            testBannerTv.text = msg
            when (state) {
                1 -> {
                    testBanner.background = rounded(pal.successSoft, 12f)
                    testBannerTv.setTextColor(pal.success)
                }
                -1 -> {
                    testBanner.background = rounded(pal.errorSoft, 12f)
                    testBannerTv.setTextColor(pal.error)
                }
                else -> {
                    testBanner.background = rounded(pal.surfaceLow, 12f)
                    testBannerTv.setTextColor(pal.primary)
                }
            }
        }

        fun runConnectionTest(modelId: String) {
            if (testing) return
            syncFormDraft()
            val needsKey = !AiUrlNormalizer.isLocalEndpoint(draftUrl)
            if (draftUrl.isBlank() || (needsKey && draftKey.isBlank())) {
                showToast(if (draftUrl.isBlank()) "请先填写 Base URL" else "请先填写 API Key")
                return
            }
            val gen = routeGeneration
            testing = true
            showBanner(if (modelId.isNotBlank()) "正在测试 $modelId ..." else "正在测试连通性 (/models)...", 0)
            routeScope.launch {
                val res = try {
                    withContext(Dispatchers.IO) {
                        AiClient(draftUrl, draftKey, modelId).testConnection()
                    }
                } finally {
                    testing = false
                }
                if (!isRouteAlive(gen)) return@launch
                if (res.success) {
                    showBanner("连接正常 · 响应延迟 ${res.latencyMs}ms", 1)
                } else {
                    showBanner("测试失败：${res.message}", -1)
                }
            }
        }

        fun persistDraft(showSuccessToast: Boolean = true): AiConfig.ProviderProfile? {
            syncFormDraft()
            if (draftName.isBlank()) {
                showToast("请填写名称")
                return null
            }
            if (draftUrl.isBlank()) {
                showToast("请填写 Base URL")
                return null
            }
            val saved = AiConfig.saveProvider(
                activity,
                AiConfig.ProviderProfile(
                    id = draftId,
                    name = draftName,
                    baseUrl = draftUrl,
                    apiKey = draftKey,
                    models = draftModels.toList(),
                    pinned = draftPinned
                )
            )
            if (showSuccessToast) showToast("已保存")
            return saved
        }

        val (page, body) = buildPageShell(
            title = if (isEditing) "编辑供应商" else "添加供应商",
            rightActions = {
                addView(buildTopIconBtn(SettingsIconDrawable.Kind.BOLT, pal.primary, "测试连接") {
                    syncFormDraft()
                    if (draftModels.size > 1) {
                        showBottomSheet(title = "选择要测试的模型") { sheetDialog, host ->
                            val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
                            val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                            for (m in draftModels) {
                                val row = LinearLayout(activity).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER_VERTICAL
                                    setPadding(dp(20), dp(13), dp(20), dp(13))
                                    withRipple(0f)
                                    setOnClickListener {
                                        sheetDialog.dismiss()
                                        runConnectionTest(m)
                                    }
                                }
                                row.addView(buildProviderAvatar(m, 28).apply {
                                    (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12)
                                })
                                row.addView(TextView(activity).apply {
                                    text = m
                                    textSize = 14.5f
                                    typeface = tfRegular
                                    setTextColor(pal.onSurface)
                                })
                                list.addView(row)
                            }
                            scroll.addView(list)
                            host.addView(scroll)
                        }
                    } else {
                        runConnectionTest(draftModels.firstOrNull().orEmpty())
                    }
                })
                addView(buildFilledPillBtn("保存") {
                    if (persistDraft(true) != null) {
                        popRoute()
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        leftMargin = dp(4)
                        rightMargin = dp(6)
                    }
                })
            }
        )

        val editorColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        editorColumn.addView(testBanner)

        val tabContentHost = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        editorColumn.addView(tabContentHost)

        // M3 Expressive 底部导航栏（72dp，64x32dp 胶囊指示器，无生硬顶线）
        val bottomNav = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(pal.surfaceNav)
            setPadding(dp(16), dp(10), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72))
        }

        lateinit var cfgPill: FrameLayout
        lateinit var cfgIcon: ImageView
        lateinit var cfgLabel: TextView
        lateinit var modPill: FrameLayout
        lateinit var modIcon: ImageView
        lateinit var modLabel: TextView

        fun makeNavItem(
            iconKind: SettingsIconDrawable.Kind,
            label: String,
            onClick: () -> Unit
        ): Triple<LinearLayout, FrameLayout, Pair<ImageView, TextView>> {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener { onClick() }
            }
            val pill = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(32))
            }
            val iv = ImageView(activity).apply {
                setImageDrawable(SettingsIconDrawable(iconKind, pal.onSurfaceVariant))
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20)).apply { gravity = Gravity.CENTER }
            }
            pill.addView(iv)
            val tv = TextView(activity).apply {
                text = label
                textSize = 12f
                typeface = tfMedium
                gravity = Gravity.CENTER
                setTextColor(pal.onSurfaceVariant)
                setPadding(0, dp(4), 0, 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            col.addView(pill)
            col.addView(tv)
            return Triple(col, pill, iv to tv)
        }

        fun updateNavStyles() {
            val isCfg = activeTab == 0
            cfgPill.background = if (isCfg) rounded(pal.secondaryContainer, 16f) else null
            cfgIcon.setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.GEAR, if (isCfg) pal.onSecondaryContainer else pal.onSurfaceVariant))
            cfgLabel.setTextColor(if (isCfg) pal.onSurface else pal.onSurfaceVariant)
            cfgLabel.typeface = if (isCfg) tfMedium else tfRegular

            val isMod = activeTab == 1
            modPill.background = if (isMod) rounded(pal.secondaryContainer, 16f) else null
            modIcon.setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.LAYERS, if (isMod) pal.onSecondaryContainer else pal.onSurfaceVariant))
            modLabel.text = if (draftModels.isNotEmpty()) "模型 (${draftModels.size})" else "模型"
            modLabel.setTextColor(if (isMod) pal.onSurface else pal.onSurfaceVariant)
            modLabel.typeface = if (isMod) tfMedium else tfRegular
        }

        lateinit var renderTab: () -> Unit

        fun buildConfigTab(): View {
            val scroll = ScrollView(activity).apply {
                isVerticalScrollBarEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
            }
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(28))
            }

            // 新建供应商时顶部给一行克制的预设快填胶囊，一键填入官方地址，也完全不打断直接填写中转站
            if (!isEditing) {
                val tplScroll = HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(14) }
                }
                val tplRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                for (tpl in AiConfig.PRESET_TEMPLATES) {
                    tplRow.addView(TextView(activity).apply {
                        text = tpl.name
                        textSize = 12.5f
                        typeface = tfMedium
                        setTextColor(pal.onSurfaceVariant)
                        background = rounded(pal.surfaceLow, 16f)
                        setPadding(dp(13), dp(6), dp(13), dp(6))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = dp(8) }
                        withRipple(16f)
                        setOnClickListener {
                            draftName = tpl.name
                            draftUrl = tpl.baseUrl
                            nameEtRef?.setText(tpl.name)
                            urlEtRef?.setText(tpl.baseUrl)
                            if (draftModels.isEmpty() && tpl.defaultModel.isNotBlank()) {
                                draftModels.add(tpl.defaultModel)
                                updateNavStyles()
                            }
                        }
                    })
                }
                tplScroll.addView(tplRow)
                content.addView(tplScroll)
            }

            // 1. 名称
            val (nameBox, nameEt) = buildLabeledInputBox("名称", "如 DeepSeek 官方 / 中转站", draftName)
            nameEtRef = nameEt
            nameBox.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
            content.addView(nameBox)

            // 2. Base URL + 实时请求预览
            val (urlBox, urlEt) = buildLabeledInputBox(
                "Base URL",
                "https://api.openai.com/v1",
                draftUrl,
                inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            )
            urlEtRef = urlEt
            content.addView(urlBox)

            val previewTv = TextView(activity).apply {
                textSize = 12f
                typeface = tfRegular
                setTextColor(pal.onSurfaceVariant)
                alpha = 0.78f
                setLineSpacing(dpF(2f), 1f)
                setPadding(dp(4), dp(6), dp(4), dp(14))
            }
            fun updatePreview(raw: String) {
                val resolved = AiClient.resolveChatEndpoint(raw)
                previewTv.text = if (resolved.isNotBlank()) {
                    "实际请求：$resolved（路径末尾加 # 可跳过自动补全）"
                } else {
                    "路径末尾加 # 可跳过自动补全 /chat/completions"
                }
            }
            updatePreview(draftUrl)
            urlEt.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { updatePreview(s?.toString().orEmpty()) }
            })
            content.addView(previewTv)

            // 3. API Key（右侧粘贴 + 眼睛显隐）
            var keyVisible = false
            lateinit var keyEtLocal: EditText
            val trailingRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            trailingRow.addView(TextView(activity).apply {
                text = "粘贴"
                textSize = 12.5f
                typeface = tfMedium
                setTextColor(pal.primary)
                setPadding(dp(8), dp(8), dp(6), dp(8))
                withRipple(12f)
                setOnClickListener {
                    val txt = readClipboardText()
                    if (txt.isNotBlank()) {
                        keyEtLocal.setText(txt)
                        keyEtLocal.setSelection(txt.length)
                        showToast("已粘贴 API Key")
                    } else {
                        showToast("剪贴板为空")
                    }
                }
            })
            val eyeBtn = ImageView(activity).apply {
                setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.EYE_OFF, pal.onSurfaceVariant))
                setPadding(dp(9), dp(9), dp(9), dp(9))
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                withRipple(20f)
                setOnClickListener {
                    keyVisible = !keyVisible
                    setImageDrawable(
                        SettingsIconDrawable(
                            if (keyVisible) SettingsIconDrawable.Kind.EYE_ON else SettingsIconDrawable.Kind.EYE_OFF,
                            pal.onSurfaceVariant
                        )
                    )
                    keyEtLocal.inputType = InputType.TYPE_CLASS_TEXT or (
                        if (keyVisible) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        else InputType.TYPE_TEXT_VARIATION_PASSWORD
                        )
                    keyEtLocal.typeface = tfRegular
                    keyEtLocal.setSelection(keyEtLocal.text.length)
                }
            }
            trailingRow.addView(eyeBtn)

            val (keyBox, keyEt) = buildLabeledInputBox(
                "API Key",
                "sk-...",
                draftKey,
                inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
                trailingView = trailingRow
            )
            keyEtLocal = keyEt
            keyEtRef = keyEt
            content.addView(keyBox)

            if (isEditing) {
                val deleteBtn = TextView(activity).apply {
                    text = "删除此供应商"
                    textSize = 14.5f
                    typeface = tfMedium
                    setTextColor(pal.error)
                    gravity = Gravity.CENTER
                    background = rounded(pal.errorSoft, 14f)
                    setPadding(dp(16), dp(13), dp(16), dp(13))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(24) }
                    withRipple(14f)
                    setOnClickListener {
                        showConfirmModal(
                            title = "删除供应商",
                            message = "确定要删除「${existing!!.name}」及其模型列表吗？",
                            confirmText = "删除",
                            destructive = true
                        ) {
                            AiConfig.deleteProvider(activity, draftId)
                            showToast("已删除供应商")
                            popRoute()
                        }
                    }
                }
                content.addView(deleteBtn)
            }

            scroll.addView(content)
            return scroll
        }

        fun showManualAddSheet(onAdded: () -> Unit) {
            showBottomSheet(title = "手动添加模型", softInput = true) { d, host ->
                val wrap = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), 0, dp(20), dp(4))
                }
                val (inputBox, et) = buildLabeledInputBox(
                    "模型 ID（支持换行或逗号批量添加）",
                    "如 deepseek-chat, gpt-4o-mini",
                    singleLine = false,
                    inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                )
                et.minLines = 2
                et.maxLines = 5
                wrap.addView(inputBox)

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(0, dp(16), 0, 0)
                }
                btnRow.addView(TextView(activity).apply {
                    text = "取消"
                    textSize = 14f
                    typeface = tfMedium
                    setTextColor(pal.onSurfaceVariant)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    withRipple(18f)
                    setOnClickListener { d.dismiss() }
                })
                btnRow.addView(buildFilledPillBtn("添加") {
                    val items = et.text.toString().split('\n', ',', '，').map { it.trim() }.filter { it.isNotBlank() }
                    if (items.isEmpty()) {
                        showToast("请输入模型名称")
                        return@buildFilledPillBtn
                    }
                    var added = 0
                    for (m in items) {
                        if (!draftModels.contains(m)) {
                            draftModels.add(m)
                            added++
                        }
                    }
                    d.dismiss()
                    if (added > 0) {
                        showToast("已添加 $added 个模型")
                        onAdded()
                    } else {
                        showToast("模型已在列表中")
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { leftMargin = dp(8) }
                })
                wrap.addView(btnRow)
                host.addView(wrap)
            }
        }

        fun showFetchedModelsBottomSheet(fetchedModels: List<String>, onUpdated: () -> Unit) {
            val selected = LinkedHashSet<String>(draftModels)
            val collapsedGroups = HashSet<String>()
            var searchKeyword = ""

            showBottomSheet(maxHeightFraction = 0.85f, softInput = true) { d, host ->
                val sheetBody = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (activity.resources.displayMetrics.heightPixels * 0.74).toInt()
                    )
                }

                // 顶部搜索栏（带搜索图标与全选切换）
                val searchRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = rounded(pal.surfaceHigh, 14f)
                    setPadding(dp(12), dp(6), dp(8), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        leftMargin = dp(16)
                        rightMargin = dp(16)
                        bottomMargin = dp(8)
                    }
                }
                searchRow.addView(ImageView(activity).apply {
                    setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.SEARCH, pal.onSurfaceVariant))
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) }
                })
                val searchEt = EditText(activity).apply {
                    hint = "搜索模型（共 ${fetchedModels.size} 个）..."
                    textSize = 14f
                    typeface = tfRegular
                    setTextColor(pal.onSurface)
                    setHintTextColor(pal.outline)
                    setSingleLine(true)
                    background = null
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                searchRow.addView(searchEt)

                val selectAllTv = TextView(activity).apply {
                    text = "全选"
                    textSize = 12.5f
                    typeface = tfMedium
                    setTextColor(pal.primary)
                    setPadding(dp(10), dp(6), dp(8), dp(6))
                    withRipple(10f)
                }
                searchRow.addView(selectAllTv)
                sheetBody.addView(searchRow)

                val scroll = ScrollView(activity).apply {
                    isVerticalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                }
                val listBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(4), dp(16), dp(12))
                }
                scroll.addView(listBox)
                sheetBody.addView(scroll)

                val confirmBar = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(10), dp(16), dp(4))
                }
                val countHintTv = TextView(activity).apply {
                    textSize = 13f
                    typeface = tfRegular
                    setTextColor(pal.onSurfaceVariant)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val doneBtn = buildFilledPillBtn("完成") {
                    draftModels.clear()
                    draftModels.addAll(selected)
                    d.dismiss()
                    onUpdated()
                }
                confirmBar.addView(countHintTv)
                confirmBar.addView(doneBtn)
                sheetBody.addView(confirmBar)

                fun filteredList(): List<String> =
                    if (searchKeyword.isBlank()) fetchedModels
                    else fetchedModels.filter { it.contains(searchKeyword, ignoreCase = true) }

                fun updateFooter() {
                    val f = filteredList()
                    val allChecked = f.isNotEmpty() && f.all { selected.contains(it) }
                    selectAllTv.text = if (allChecked) "取消全选" else "全选"
                    countHintTv.text = "已选 ${selected.size} 个模型"
                }

                fun renderGroups() {
                    listBox.removeAllViews()
                    val filtered = filteredList()
                    if (filtered.isEmpty()) {
                        listBox.addView(TextView(activity).apply {
                            text = "未匹配到模型"
                            textSize = 14f
                            typeface = tfRegular
                            setTextColor(pal.onSurfaceVariant)
                            gravity = Gravity.CENTER
                            setPadding(0, dp(40), 0, dp(40))
                        })
                        updateFooter()
                        return
                    }

                    // 按模型家族分组（对齐 Fluxdo _modelGroup）
                    val grouped = LinkedHashMap<String, MutableList<String>>()
                    for (m in filtered) {
                        val fam = modelFamily(m)
                        grouped.getOrPut(fam) { mutableListOf() }.add(m)
                    }
                    val sortedFamilies = grouped.keys.sortedBy {
                        val i = FAMILY_ORDER.indexOf(it)
                        if (i >= 0) i else FAMILY_ORDER.size
                    }

                    var renderedCount = 0
                    for (fam in sortedFamilies) {
                        val modelsInGroup = grouped[fam] ?: continue
                        val collapsed = collapsedGroups.contains(fam) && searchKeyword.isBlank()
                        val selectedInGroup = modelsInGroup.count { selected.contains(it) }

                        val gHeader = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(4), dp(10), dp(4), dp(6))
                            setOnClickListener {
                                if (collapsedGroups.contains(fam)) collapsedGroups.remove(fam) else collapsedGroups.add(fam)
                                renderGroups()
                            }
                        }
                        gHeader.addView(TextView(activity).apply {
                            text = "$fam (${modelsInGroup.size})"
                            textSize = 12.5f
                            typeface = tfMedium
                            setTextColor(pal.onSurfaceVariant)
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        if (selectedInGroup > 0) {
                            gHeader.addView(TextView(activity).apply {
                                text = "已选 $selectedInGroup"
                                textSize = 11.5f
                                typeface = tfMedium
                                setTextColor(pal.primary)
                                setPadding(0, 0, dp(6), 0)
                            })
                        }
                        gHeader.addView(ImageView(activity).apply {
                            setImageDrawable(
                                SettingsIconDrawable(
                                    if (collapsed) SettingsIconDrawable.Kind.CHEVRON_DOWN else SettingsIconDrawable.Kind.CHEVRON_UP,
                                    pal.outline
                                )
                            )
                            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
                        })
                        listBox.addView(gHeader)

                        if (collapsed) continue

                        for (m in modelsInGroup) {
                            if (renderedCount >= 180) break
                            renderedCount++
                            var checked = selected.contains(m)
                            val row = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                background = rounded(if (checked) pal.primarySoft else pal.surfaceLow, 12f)
                                setPadding(dp(12), dp(10), dp(12), dp(10))
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { bottomMargin = dp(6) }
                            }
                            val tv = TextView(activity).apply {
                                text = m
                                textSize = 13.5f
                                typeface = if (checked) tfMedium else tfRegular
                                setTextColor(if (checked) pal.primary else pal.onSurface)
                                setSingleLine(true)
                                ellipsize = TextUtils.TruncateAt.END
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            }
                            val cb = ImageView(activity).apply {
                                setImageDrawable(
                                    SettingsIconDrawable(
                                        if (checked) SettingsIconDrawable.Kind.CHECK_BOX_ON else SettingsIconDrawable.Kind.CHECK_BOX_OFF,
                                        if (checked) pal.primary else pal.outline,
                                        pal.onPrimary
                                    )
                                )
                                layoutParams = LinearLayout.LayoutParams(dp(19), dp(19)).apply { leftMargin = dp(10) }
                            }
                            row.addView(tv)
                            row.addView(cb)
                            row.setOnClickListener {
                                checked = !checked
                                if (checked) selected.add(m) else selected.remove(m)
                                row.background = rounded(if (checked) pal.primarySoft else pal.surfaceLow, 12f)
                                tv.setTextColor(if (checked) pal.primary else pal.onSurface)
                                tv.typeface = if (checked) tfMedium else tfRegular
                                cb.setImageDrawable(
                                    SettingsIconDrawable(
                                        if (checked) SettingsIconDrawable.Kind.CHECK_BOX_ON else SettingsIconDrawable.Kind.CHECK_BOX_OFF,
                                        if (checked) pal.primary else pal.outline,
                                        pal.onPrimary
                                    )
                                )
                                updateFooter()
                            }
                            listBox.addView(row)
                        }
                        if (renderedCount >= 180) {
                            listBox.addView(TextView(activity).apply {
                                text = "列表较长，请输入关键词快速定位其他模型"
                                textSize = 12f
                                setTextColor(pal.outline)
                                gravity = Gravity.CENTER
                                setPadding(0, dp(10), 0, dp(10))
                            })
                            break
                        }
                    }
                    updateFooter()
                }

                selectAllTv.setOnClickListener {
                    val f = filteredList()
                    val allChecked = f.isNotEmpty() && f.all { selected.contains(it) }
                    if (allChecked) selected.removeAll(f.toSet()) else selected.addAll(f)
                    renderGroups()
                }
                searchEt.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        searchKeyword = s?.toString()?.trim().orEmpty()
                        renderGroups()
                    }
                })

                renderGroups()
                host.addView(sheetBody)
            }
        }

        fun buildModelsTab(): View {
            val container = FrameLayout(activity)
            val activePid = AiConfig.getActiveProviderId(activity)
            val activeMid = AiConfig.getActiveModelId(activity)

            if (draftModels.isEmpty()) {
                val emptyBox = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    ).apply { bottomMargin = dp(48) }
                }
                emptyBox.addView(ImageView(activity).apply {
                    setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.LAYERS, pal.onSurfaceVariant))
                    layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { bottomMargin = dp(12) }
                })
                emptyBox.addView(TextView(activity).apply {
                    text = "手动添加模型"
                    textSize = 15.5f
                    typeface = tfMedium
                    setTextColor(pal.onSurface)
                    gravity = Gravity.CENTER
                })
                container.addView(emptyBox)
            } else {
                val scroll = ScrollView(activity).apply {
                    isVerticalScrollBarEnabled = false
                    overScrollMode = View.OVER_SCROLL_NEVER
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                val content = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(8), dp(16), dp(88))
                }
                draftModels.forEach { modelId ->
                    val isDefault = (activePid == draftId && activeMid == modelId)
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = rounded(pal.surfaceLow, 14f)
                        setPadding(dp(12), dp(12), dp(8), dp(12))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                        withRipple(14f)
                        setOnClickListener {
                            val saved = persistDraft(showSuccessToast = false) ?: return@setOnClickListener
                            AiConfig.setActiveModel(activity, saved.id, modelId)
                            showToast("已设为默认模型: $modelId")
                            renderTab()
                        }
                    }
                    card.addView(buildProviderAvatar(modelId, 32).apply {
                        (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12)
                    })
                    val col = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    col.addView(TextView(activity).apply {
                        text = modelId
                        textSize = 14f
                        typeface = tfMedium
                        setTextColor(if (isDefault) pal.primary else pal.onSurface)
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    if (isDefault) {
                        col.addView(TextView(activity).apply {
                            text = "当前默认模型"
                            textSize = 11.5f
                            typeface = tfRegular
                            setTextColor(pal.primary)
                            setPadding(0, dp(2), 0, 0)
                        })
                    }
                    card.addView(col)
                    card.addView(ImageView(activity).apply {
                        setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.TRASH, pal.errorMuted))
                        setPadding(dp(9), dp(9), dp(9), dp(9))
                        layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
                        contentDescription = "移除模型"
                        withRipple(19f)
                        setOnClickListener {
                            draftModels.remove(modelId)
                            updateNavStyles()
                            renderTab()
                        }
                    })
                    content.addView(card)
                }
                scroll.addView(content)
                container.addView(scroll)
            }

            // 底部悬浮双胶囊操作栏（对齐 Fluxdo 图 5：浅色磨砂胶囊托盘 + 柔蓝描边/浅蓝填充双按钮）
            val dock = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(pal.surfaceHigh, 999f)
                elevation = dpF(3f)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(14)
                }
            }

            var fetching = false
            val fetchPill = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = rounded(Color.TRANSPARENT, 999f, pal.primaryOutline, 1f)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                withRipple(999f)
            }
            fetchPill.addView(ImageView(activity).apply {
                setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CLOUD_DOWN, pal.primary))
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(7) }
            })
            val fetchTv = TextView(activity).apply {
                text = "获取模型"
                textSize = 14f
                typeface = tfMedium
                setTextColor(pal.primary)
            }
            fetchPill.addView(fetchTv)
            fetchPill.setOnClickListener {
                if (fetching) return@setOnClickListener
                syncFormDraft()
                val needsKey = !AiUrlNormalizer.isLocalEndpoint(draftUrl)
                if (draftUrl.isBlank() || (needsKey && draftKey.isBlank())) {
                    showToast(if (draftUrl.isBlank()) "请先在「配置」页填写 Base URL" else "请先在「配置」页填写 API Key")
                    return@setOnClickListener
                }
                val gen = routeGeneration
                fetching = true
                fetchTv.text = "获取中..."
                routeScope.launch {
                    val res = try {
                        withContext(Dispatchers.IO) { AiClient(draftUrl, draftKey, "").fetchModels() }
                    } finally {
                        fetching = false
                        fetchTv.text = "获取模型"
                    }
                    if (!isRouteAlive(gen)) return@launch
                    res.onSuccess { list ->
                        if (list.isEmpty()) {
                            showToast("未获取到模型，可点击「手动添加」")
                        } else {
                            showFetchedModelsBottomSheet(list) {
                                updateNavStyles()
                                renderTab()
                            }
                        }
                    }.onFailure { e ->
                        showToast("获取失败：${AiClient.friendlyError(e)}")
                    }
                }
            }

            val manualPill = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                background = rounded(pal.primarySoft, 999f)
                setPadding(dp(16), dp(10), dp(16), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) }
                withRipple(999f)
                setOnClickListener {
                    showManualAddSheet {
                        updateNavStyles()
                        renderTab()
                    }
                }
            }
            manualPill.addView(ImageView(activity).apply {
                setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.PLUS, pal.primary))
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { rightMargin = dp(6) }
            })
            manualPill.addView(TextView(activity).apply {
                text = "手动添加"
                textSize = 14f
                typeface = tfMedium
                setTextColor(pal.primary)
            })

            dock.addView(fetchPill)
            dock.addView(manualPill)
            container.addView(dock)
            return container
        }

        renderTab = {
            tabContentHost.removeAllViews()
            val v = if (activeTab == 0) buildConfigTab() else buildModelsTab()
            tabContentHost.addView(
                v,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            updateNavStyles()
        }

        val (cfgNav, cPill, cPair) = makeNavItem(SettingsIconDrawable.Kind.GEAR, "配置") {
            if (activeTab != 0) {
                activeTab = 0
                renderTab()
            }
        }
        cfgPill = cPill
        cfgIcon = cPair.first
        cfgLabel = cPair.second

        val (modNav, mPill, mPair) = makeNavItem(SettingsIconDrawable.Kind.LAYERS, "模型") {
            if (activeTab != 1) {
                syncFormDraft()
                activeTab = 1
                renderTab()
            }
        }
        modPill = mPill
        modIcon = mPair.first
        modLabel = mPair.second

        bottomNav.addView(cfgNav)
        bottomNav.addView(modNav)
        editorColumn.addView(bottomNav)

        renderTab()
        body.addView(editorColumn)
        return page
    }

    // ==================== 页面 4：模型配置（对齐 Fluxdo 图 4，精简仅保留默认聊天模型） ====================

    private fun buildModelConfigPage(): View {
        val (page, body) = buildPageShell("模型配置")

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(28))
        }

        val providers = AiConfig.getProviders(activity)
            .sortedWith(compareByDescending<AiConfig.ProviderProfile> { it.pinned })
        val activeProvider = AiConfig.getActiveProvider(activity)
        val activeModel = AiConfig.getActiveModelId(activity)

        val modelCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.surfaceLow, 16f, pal.hairline, 0.7f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        // 标题行
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        headerRow.addView(ImageView(activity).apply {
            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHAT, pal.onSurface))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(8) }
        })
        headerRow.addView(TextView(activity).apply {
            text = "默认聊天模型"
            textSize = 15f
            typeface = tfMedium
            setTextColor(pal.onSurface)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        val statusTv = TextView(activity).apply {
            textSize = 12f
            typeface = tfRegular
            setPadding(dp(2), dp(8), dp(2), 0)
            visibility = View.GONE
        }

        var testing = false
        val canTestActive = activeProvider != null &&
            (activeProvider.apiKey.isNotBlank() || AiUrlNormalizer.isLocalEndpoint(activeProvider.baseUrl))
        if (canTestActive && activeProvider != null) {
            val gen = routeGeneration
            headerRow.addView(ImageView(activity).apply {
                setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.BOLT, pal.primary))
                setPadding(dp(7), dp(7), dp(7), dp(7))
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
                contentDescription = "测试当前模型"
                withRipple(16f)
                setOnClickListener {
                    if (testing) return@setOnClickListener
                    testing = true
                    statusTv.visibility = View.VISIBLE
                    statusTv.setTextColor(pal.onSurfaceVariant)
                    statusTv.text = "正在测试 $activeModel ..."
                    routeScope.launch {
                        val res = try {
                            withContext(Dispatchers.IO) {
                                AiClient(activeProvider.baseUrl, activeProvider.apiKey, activeModel).testConnection()
                            }
                        } finally {
                            testing = false
                        }
                        if (!isRouteAlive(gen)) return@launch
                        if (res.success) {
                            statusTv.setTextColor(pal.success)
                            statusTv.text = "连接正常 · 响应延迟 ${res.latencyMs}ms"
                        } else {
                            statusTv.setTextColor(pal.error)
                            statusTv.text = "测试失败：${res.message}"
                        }
                    }
                }
            })
        }
        modelCard.addView(headerRow)

        // 内部模型选择槽（点击弹出底部模型选择 Sheet）
        val selectorRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(pal.surfaceHigh, 12f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            withRipple(12f)
            setOnClickListener {
                showModelPickerBottomSheet(providers, activeProvider?.id, activeModel)
            }
        }
        if (activeProvider != null && activeModel.isNotBlank()) {
            selectorRow.addView(buildProviderAvatar(activeProvider.name, 30).apply {
                (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10)
            })
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(activity).apply {
                text = activeModel
                textSize = 14.5f
                typeface = tfMedium
                setTextColor(pal.onSurface)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(activity).apply {
                text = activeProvider.name
                textSize = 12f
                typeface = tfRegular
                setTextColor(pal.onSurfaceVariant)
            })
            selectorRow.addView(col)
        } else {
            selectorRow.addView(TextView(activity).apply {
                text = "未设置"
                textSize = 14f
                typeface = tfRegular
                setTextColor(pal.onSurfaceVariant)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
        selectorRow.addView(ImageView(activity).apply {
            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHEVRON_RIGHT, pal.chevron))
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        })
        modelCard.addView(selectorRow)
        modelCard.addView(statusTv)
        content.addView(modelCard)

        // 功能与阅读开关分组（视觉理解、推理展示、过滤水楼、最大抓取楼层）
        content.addView(buildSectionLabel("功能与阅读", topMarginDp = 18))

        val switchItems = listOf(
            buildSwitchRow(
                title = "视觉理解（看图识帖）",
                subtitle = "附带主楼图片发送（最多 4 张），需当前模型支持视觉输入",
                checked = AiConfig.isVisionEnabled(activity)
            ) { on ->
                AiConfig.setVisionEnabled(activity, on)
            },
            buildSwitchRow(
                title = "展示推理思考过程",
                subtitle = "以轻量引用样式折叠展示推理模型的思考链",
                checked = AiConfig.isShowReasoningEnabled(activity)
            ) { on ->
                AiConfig.setShowReasoningEnabled(activity, on)
            },
            buildSwitchRow(
                title = "过滤无效水楼",
                subtitle = "折叠纯插眼、打卡回复，保留有赞、有图与楼主发言",
                checked = AiConfig.isFilterSpamEnabled(activity)
            ) { on ->
                AiConfig.setFilterSpamEnabled(activity, on)
            },
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setPadding(dp(18), dp(14), dp(14), dp(14))
                setOnClickListener { showDefaultScopeSheet() }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply {
                    text = "默认分析范围"
                    textSize = 15f
                    typeface = tfRegular
                    setTextColor(pal.onSurface)
                })
                col.addView(TextView(activity).apply {
                    text = "进入 AI 总结时的默认范围，面板中切换后会自动记住"
                    textSize = 12f
                    typeface = tfRegular
                    setTextColor(pal.onSurfaceVariant)
                    setPadding(0, dp(2), 0, 0)
                })
                addView(col)
                addView(TextView(activity).apply {
                    text = AiConfig.getDefaultSummaryScope(activity).label
                    textSize = 13.5f
                    typeface = tfMedium
                    setTextColor(pal.onSurface)
                    background = rounded(pal.surfaceHigh, 8f)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                })
                addView(ImageView(activity).apply {
                    setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHEVRON_RIGHT, pal.chevron))
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(4) }
                })
            },
            LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setPadding(dp(18), dp(14), dp(14), dp(14))
                setOnClickListener { showMaxFloorsSheet() }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply {
                    text = "全帖最大抓取楼层"
                    textSize = 15f
                    typeface = tfRegular
                    setTextColor(pal.onSurface)
                })
                col.addView(TextView(activity).apply {
                    text = "选择「全帖讨论」范围时的评论拉取上限"
                    textSize = 12f
                    typeface = tfRegular
                    setTextColor(pal.onSurfaceVariant)
                    setPadding(0, dp(2), 0, 0)
                })
                addView(col)
                addView(TextView(activity).apply {
                    text = "${AiConfig.getMaxFloors(activity)} 楼"
                    textSize = 13.5f
                    typeface = tfMedium
                    setTextColor(pal.onSurface)
                    background = rounded(pal.surfaceHigh, 8f)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                })
                addView(ImageView(activity).apply {
                    setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHEVRON_RIGHT, pal.chevron))
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { leftMargin = dp(4) }
                })
            }
        )
        content.addView(buildSegmentedGroup(switchItems, horizontalMarginDp = 0))

        scroll.addView(content)
        body.addView(scroll)
        return page
    }

    private fun buildToggleSwitch(initialChecked: Boolean, onToggle: (Boolean) -> Unit): FrameLayout {
        var checked = initialChecked
        val trackW = dp(44)
        val trackH = dp(26)
        val thumbSize = dp(20)
        val pad = dp(3)
        val onBg = pal.primary
        val offBg = pal.surfaceHigh
        val onThumbColor = pal.onPrimary
        val offThumbColor = if (pal.dark) 0xFF9699A2.toInt() else 0xFFFFFFFF.toInt()
        val maxShift = (trackW - thumbSize - pad * 2).toFloat()

        val thumbBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (checked) onThumbColor else offThumbColor)
        }
        val thumb = View(activity).apply {
            background = thumbBg
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isForceDarkAllowed = false
            }
            layoutParams = FrameLayout.LayoutParams(thumbSize, thumbSize, Gravity.CENTER_VERTICAL).apply {
                leftMargin = pad
            }
            translationX = if (checked) maxShift else 0f
        }
        val track = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(trackW, trackH)
            background = rounded(if (checked) onBg else offBg, 13f)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isForceDarkAllowed = false
            }
            addView(thumb)
        }
        track.setOnClickListener {
            checked = !checked
            track.background = rounded(if (checked) onBg else offBg, 13f)
            thumbBg.setColor(if (checked) onThumbColor else offThumbColor)
            thumb.animate().cancel()
            thumb.animate().translationX(if (checked) maxShift else 0f).setDuration(140).start()
            onToggle(checked)
        }
        return track
    }

    private fun buildSwitchRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(62)
            setPadding(dp(18), dp(13), dp(16), dp(13))
        }
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(12)
            }
        }
        col.addView(TextView(activity).apply {
            text = title
            textSize = 15f
            typeface = tfRegular
            setTextColor(pal.onSurface)
        })
        col.addView(TextView(activity).apply {
            text = subtitle
            textSize = 12f
            typeface = tfRegular
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(2), 0, 0)
        })
        row.addView(col)
        row.addView(buildToggleSwitch(checked, onToggle))
        return row
    }

    private fun showDefaultScopeSheet() {
        val options = SummaryScope.values().toList()
        val current = AiConfig.getDefaultSummaryScope(activity)
        showBottomSheet(title = "默认分析范围", maxHeightFraction = 0.6f) { d, host ->
            val items = options.map { opt ->
                val selected = opt == current
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(52)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    setOnClickListener {
                        AiConfig.setDefaultSummaryScope(activity, opt)
                        d.dismiss()
                        refreshCurrentRoute()
                    }
                    addView(TextView(activity).apply {
                        text = opt.label
                        textSize = 15f
                        typeface = if (selected) tfMedium else tfRegular
                        setTextColor(if (selected) pal.primary else pal.onSurface)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    if (selected) {
                        addView(ImageView(activity).apply {
                            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHECK, pal.primary))
                            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                        })
                    }
                }
            }
            host.addView(buildSegmentedGroup(items, horizontalMarginDp = 0))
        }
    }

    private fun showMaxFloorsSheet() {
        val options = listOf(100, 200, 300, 500)
        val current = AiConfig.getMaxFloors(activity)
        showBottomSheet(title = "全帖最大抓取楼层", maxHeightFraction = 0.5f) { d, host ->
            val items = options.map { opt ->
                val selected = opt == current
                LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(52)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    setOnClickListener {
                        AiConfig.setMaxFloors(activity, opt)
                        d.dismiss()
                        refreshCurrentRoute()
                    }
                    addView(TextView(activity).apply {
                        text = "$opt 楼"
                        textSize = 15f
                        typeface = if (selected) tfMedium else tfRegular
                        setTextColor(if (selected) pal.primary else pal.onSurface)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    if (selected) {
                        addView(ImageView(activity).apply {
                            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHECK, pal.primary))
                            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                        })
                    }
                }
            }
            host.addView(buildSegmentedGroup(items, horizontalMarginDp = 0))
        }
    }

    private fun showModelPickerBottomSheet(
        providers: List<AiConfig.ProviderProfile>,
        activeProviderId: String?,
        activeModelId: String?
    ) {
        showBottomSheet(title = "选择默认聊天模型", maxHeightFraction = 0.72f) { d, host ->
            val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false }
            val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

            var count = 0
            for (p in providers) {
                for (m in p.models) {
                    count++
                    val isCurrent = (p.id == activeProviderId && m == activeModelId)
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(20), dp(12), dp(20), dp(12))
                        withRipple(0f)
                        setOnClickListener {
                            AiConfig.setActiveModel(activity, p.id, m)
                            d.dismiss()
                            showToast("已切换默认模型: $m")
                            refreshCurrentRoute()
                        }
                    }
                    row.addView(buildProviderAvatar(p.name, 30).apply {
                        (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12)
                    })
                    val col = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    col.addView(TextView(activity).apply {
                        text = m
                        textSize = 14.5f
                        typeface = if (isCurrent) tfMedium else tfRegular
                        setTextColor(if (isCurrent) pal.primary else pal.onSurface)
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    col.addView(TextView(activity).apply {
                        text = p.name
                        textSize = 12f
                        typeface = tfRegular
                        setTextColor(pal.onSurfaceVariant)
                    })
                    row.addView(col)
                    if (isCurrent) {
                        row.addView(ImageView(activity).apply {
                            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHECK, pal.primary))
                            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                        })
                    }
                    list.addView(row)
                }
            }
            if (count == 0) {
                list.addView(TextView(activity).apply {
                    text = "暂无可用模型，请先在供应商中添加模型"
                    textSize = 14f
                    setTextColor(pal.onSurfaceVariant)
                    gravity = Gravity.CENTER
                    setPadding(dp(20), dp(28), dp(20), dp(28))
                })
            }
            scroll.addView(list)
            host.addView(scroll)
        }
    }

    // ==================== 页面 5：会话记录（对齐 Fluxdo 图 3） ====================

    private data class HistoryListItem(
        val record: SummaryHistoryManager.CachedHistory,
        val title: String,
        val snippet: String,
        val meta: String
    )

    private fun buildHistoryPage(): View {
        val (page, body) = buildPageShell(
            title = "会话记录",
            rightActions = {
                addView(buildTopIconBtn(SettingsIconDrawable.Kind.TRASH_ALL, pal.primary, "清空全部记录") {
                    showConfirmModal(
                        title = "清空全部会话",
                        message = "将删除所有本地保存的帖子总结与追问记录，此操作无法撤销。",
                        confirmText = "全部清空",
                        destructive = true
                    ) {
                        val gen = routeGeneration
                        routeScope.launch {
                            val n = SummaryHistoryManager.clearAllHistorySuspend(activity)
                            ChatSessionController.clearAllMemoryCache()
                            onCurrentHistoryCleared?.invoke()
                            if (!isRouteAlive(gen)) return@launch
                            showToast(if (n > 0) "已清空 $n 条会话" else "暂无记录")
                            refreshCurrentRoute()
                        }
                    }
                })
            }
        )

        // 顶部最大会话记录数卡片（作为 ListView Header，整体丝滑滚动）
        val headerWrap = FrameLayout(activity).apply {
            setPadding(dp(16), dp(4), dp(16), dp(10))
        }
        val maxRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(pal.surfaceLow, 14f)
            setPadding(dp(16), dp(12), dp(14), dp(12))
            withRipple(14f)
            setOnClickListener { showMaxHistorySheet() }
        }
        val maxCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        maxCol.addView(TextView(activity).apply {
            text = "最大会话记录数"
            textSize = 14.5f
            typeface = tfRegular
            setTextColor(pal.onSurface)
        })
        maxCol.addView(TextView(activity).apply {
            text = "超出上限时自动删除最旧的会话"
            textSize = 11.5f
            typeface = tfRegular
            setTextColor(pal.onSurfaceVariant)
            setPadding(0, dp(2), 0, 0)
        })
        maxRow.addView(maxCol)
        maxRow.addView(TextView(activity).apply {
            text = "${AiConfig.getMaxHistoryCount(activity)}"
            textSize = 14f
            typeface = tfMedium
            setTextColor(pal.onSurface)
            background = rounded(pal.surfaceHigh, 8f)
            setPadding(dp(12), dp(5), dp(12), dp(5))
        })
        headerWrap.addView(
            maxRow,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        val displayItems = mutableListOf<HistoryListItem>()
        val deletingIds = HashSet<String>()

        class RowHolder(
            val card: LinearLayout,
            val titleTv: TextView,
            val snippetTv: TextView,
            val metaTv: TextView,
            val deleteBtn: ImageView
        )

        lateinit var adapter: BaseAdapter
        adapter = object : BaseAdapter() {
            override fun getCount(): Int = displayItems.size
            override fun getItem(position: Int): Any = displayItems[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val root: FrameLayout
                val holder: RowHolder
                if (convertView != null) {
                    root = convertView as FrameLayout
                    holder = root.tag as RowHolder
                } else {
                    root = FrameLayout(activity).apply {
                        setPadding(dp(16), 0, dp(16), dp(8))
                    }
                    val card = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = rounded(pal.surfaceLow, 16f)
                        setPadding(dp(16), dp(14), dp(10), dp(14))
                        withRipple(16f)
                    }
                    val col = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            rightMargin = dp(8)
                        }
                    }
                    val titleTv = TextView(activity).apply {
                        textSize = 15f
                        typeface = tfMedium
                        setTextColor(pal.onSurface)
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    val snippetTv = TextView(activity).apply {
                        textSize = 13f
                        typeface = tfRegular
                        setTextColor(pal.onSurfaceVariant)
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(4), 0, 0)
                    }
                    val metaTv = TextView(activity).apply {
                        textSize = 11.5f
                        typeface = tfRegular
                        setTextColor(pal.outline)
                        setPadding(0, dp(5), 0, 0)
                    }
                    col.addView(titleTv)
                    col.addView(snippetTv)
                    col.addView(metaTv)
                    card.addView(col)

                    val deleteBtn = ImageView(activity).apply {
                        setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.TRASH, pal.errorMuted))
                        setPadding(dp(9), dp(9), dp(9), dp(9))
                        layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
                        contentDescription = "删除"
                        withRipple(19f)
                    }
                    card.addView(deleteBtn)
                    card.addView(ImageView(activity).apply {
                        setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHEVRON_RIGHT, pal.chevron))
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(2) }
                    })

                    root.addView(
                        card,
                        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    )
                    holder = RowHolder(card, titleTv, snippetTv, metaTv, deleteBtn)
                    root.tag = holder
                }

                val entry = displayItems[position]
                holder.titleTv.text = entry.title
                if (entry.snippet.isNotBlank()) {
                    holder.snippetTv.visibility = View.VISIBLE
                    holder.snippetTv.text = entry.snippet
                } else {
                    holder.snippetTv.visibility = View.GONE
                }
                holder.metaTv.text = entry.meta
                holder.card.setOnClickListener { pushRoute(Route.HistoryDetail(entry.record)) }
                holder.deleteBtn.setOnClickListener {
                    val linkId = entry.record.linkId
                    if (deletingIds.contains(linkId)) return@setOnClickListener
                    showConfirmModal(
                        title = "删除会话记录",
                        message = "确定要删除「${entry.title}」的本地对话记录吗？",
                        confirmText = "删除",
                        destructive = true
                    ) {
                        if (!deletingIds.add(linkId)) return@showConfirmModal
                        val gen = routeGeneration
                        routeScope.launch {
                            SummaryHistoryManager.deleteHistorySuspend(activity, linkId)
                            ChatSessionController.removeFromMemoryCache(linkId)
                            if (linkId == currentLinkId && currentLinkId.isNotBlank()) {
                                onCurrentHistoryCleared?.invoke()
                            }
                            deletingIds.remove(linkId)
                            if (!isRouteAlive(gen)) return@launch
                            displayItems.removeAll { it.record.linkId == linkId }
                            adapter.notifyDataSetChanged()
                            if (displayItems.isEmpty()) refreshCurrentRoute()
                        }
                    }
                }
                return root
            }
        }

        val listView = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            selector = ColorDrawable(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(0, 0, 0, dp(24))
            addHeaderView(headerWrap, null, false)
            this.adapter = adapter
        }

        val emptyFooter = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(80), dp(24), dp(24))
            visibility = View.GONE
        }
        emptyFooter.addView(ImageView(activity).apply {
            setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHAT, pal.outline))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { bottomMargin = dp(12) }
        })
        emptyFooter.addView(TextView(activity).apply {
            text = "暂无会话记录"
            textSize = 15f
            typeface = tfMedium
            setTextColor(pal.onSurfaceVariant)
            gravity = Gravity.CENTER
        })

        body.addView(
            listView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        body.addView(
            emptyFooter,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
            }
        )

        val gen = routeGeneration
        routeScope.launch {
            // 读取磁盘并预处理摘要全部在后台线程完成，ListView 仅按屏幕可视区域复用创建 ~8 张卡片，彻底消除掉帧
            val prepared = withContext(Dispatchers.Default) {
                val rawItems = SummaryHistoryManager.listAllHistorySuspend(activity)
                rawItems.map { item ->
                    val turns = item.messages.count { it.role == "assistant" }.coerceAtLeast(1)
                    val rawSummary = item.messages.lastOrNull { it.role == "assistant" }?.content
                        ?.takeIf { it.isNotBlank() }
                        ?: item.displayText
                    HistoryListItem(
                        record = item,
                        title = item.title.ifBlank { "帖子 #${item.linkId}" },
                        snippet = stripMarkdownSnippet(rawSummary),
                        meta = "$turns 轮对话 · ${item.scope.label} · ${SummaryHistoryManager.formatRelativeTime(item.timestamp)}"
                    )
                }
            }
            if (!isRouteAlive(gen)) return@launch
            displayItems.clear()
            displayItems.addAll(prepared)
            adapter.notifyDataSetChanged()
            emptyFooter.visibility = if (prepared.isEmpty()) View.VISIBLE else View.GONE
        }

        return page
    }

    private fun buildHistoryDetailPage(item: SummaryHistoryManager.CachedHistory): View {
        val canOpenPost = item.linkId.isNotBlank() && item.linkId.all { it.isDigit() }
        val (page, body) = buildPageShell(
            title = item.title.ifBlank { "帖子 #${item.linkId}" },
            rightActions = {
                if (canOpenPost) {
                    addView(TextView(activity).apply {
                        text = "原帖对话"
                        textSize = 13f
                        typeface = tfMedium
                        setTextColor(pal.primary)
                        gravity = Gravity.CENTER
                        background = rounded(pal.surfaceHigh, 14f)
                        setPadding(dp(12), dp(6), dp(12), dp(6))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = dp(4) }
                        withRipple(14f)
                        setOnClickListener {
                            if (item.linkId == currentLinkId && currentLinkId.isNotBlank()) {
                                dialog.dismiss()
                                return@setOnClickListener
                            }
                            try {
                                // 保留当前设置弹窗在后台，按系统返回键退出原帖后可直接回到此处；同时预约自动弹出该帖 AI 面板
                                HeyboxHookModule.requestAutoOpenAiForLink(item.linkId, activity)
                                val intent = Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse("https://c.xiaoheihe.cn/v3/bbs/app/api/web/share?link_id=${item.linkId}")
                                ).apply { setPackage(activity.packageName) }
                                activity.startActivity(intent)
                            } catch (_: Throwable) {
                                HeyboxHookModule.clearPendingAutoOpenAi()
                                showToast("无法打开该帖子")
                            }
                        }
                    })
                }
                addView(buildTopIconBtn(SettingsIconDrawable.Kind.TRASH, pal.errorMuted, "删除记录") {
                    showConfirmModal(
                        title = "删除该条记录",
                        message = "确定要删除本帖的本地 AI 对话记录吗？",
                        confirmText = "删除",
                        destructive = true
                    ) {
                        val gen = routeGeneration
                        routeScope.launch {
                            SummaryHistoryManager.deleteHistorySuspend(activity, item.linkId)
                            ChatSessionController.removeFromMemoryCache(item.linkId)
                            if (item.linkId == currentLinkId && currentLinkId.isNotBlank()) {
                                onCurrentHistoryCleared?.invoke()
                            }
                            if (isRouteAlive(gen)) popRoute()
                        }
                    }
                })
            }
        )

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val msgContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }

        val turns = item.messages.count { it.role == "assistant" }.coerceAtLeast(1)
        msgContainer.addView(TextView(activity).apply {
            text = "${item.scope.label} · $turns 轮对话 · ${SummaryHistoryManager.formatRelativeTime(item.timestamp)}"
            textSize = 12f
            typeface = tfRegular
            setTextColor(pal.onSurfaceVariant)
            setPadding(dp(4), dp(2), dp(4), dp(8))
        })

        scroll.addView(msgContainer)
        body.addView(scroll)

        // 延后到首帧挂载后再渲染 Markwon 富文本气泡，确保进场过渡动画不卡顿
        val gen = routeGeneration
        msgContainer.post {
            if (!isRouteAlive(gen)) return@post
            val chatViews = ChatMessageViews(sheetUi, markdownRenderer)
            val showReasoning = AiConfig.isShowReasoningEnabled(activity)
            val visibleIndices = item.messages.indices.filter { idx ->
                val m = item.messages[idx]
                m.role != "system" &&
                    !m.content.startsWith("以下是话题内容：") &&
                    m.content != "好的，我已经阅读了话题内容。请问你有什么问题？" &&
                    m.content.isNotBlank()
            }

            if (visibleIndices.isNotEmpty()) {
                for (idx in visibleIndices) {
                    val m = item.messages[idx]
                    if (m.role == "user") {
                        msgContainer.addView(chatViews.buildUserBubble(m.content))
                    } else {
                        msgContainer.addView(
                            chatViews.buildAssistantBubble(
                                answerMarkdown = m.content,
                                reasoning = item.messageReasonings.getOrNull(idx).orEmpty(),
                                showReasoning = showReasoning,
                                isWelcome = false,
                                onRegenerate = null
                            )
                        )
                    }
                }
            } else if (item.displayText.isNotBlank()) {
                msgContainer.addView(
                    chatViews.buildAssistantBubble(
                        answerMarkdown = item.displayText,
                        isWelcome = false,
                        onRegenerate = null
                    )
                )
            }
        }
        return page
    }

    private fun showMaxHistorySheet() {
        val options = listOf(20, 50, 100, 200)
        val current = AiConfig.getMaxHistoryCount(activity)
        showBottomSheet(title = "最大会话记录数") { d, host ->
            for (opt in options) {
                val selected = opt == current
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(14), dp(20), dp(14))
                    withRipple(0f)
                    setOnClickListener {
                        AiConfig.setMaxHistoryCount(activity, opt)
                        d.dismiss()
                        val gen = routeGeneration
                        routeScope.launch {
                            SummaryHistoryManager.trimToLimitSuspend(activity, opt)
                            if (isRouteAlive(gen)) refreshCurrentRoute()
                        }
                    }
                }
                row.addView(TextView(activity).apply {
                    text = "$opt 条"
                    textSize = 15f
                    typeface = if (selected) tfMedium else tfRegular
                    setTextColor(if (selected) pal.primary else pal.onSurface)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                if (selected) {
                    row.addView(ImageView(activity).apply {
                        setImageDrawable(SettingsIconDrawable(SettingsIconDrawable.Kind.CHECK, pal.primary))
                        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                    })
                }
                host.addView(row)
            }
        }
    }

    // ==================== 页面 6：快捷词管理（对齐 Fluxdo 图 2，仅保留文本） ====================

    private fun buildQuickPromptsPage(): View {
        val prompts = AiConfig.getQuickPrompts(activity).toMutableList()

        val (page, body) = buildPageShell(
            title = "快捷词管理",
            rightActions = {
                addView(buildTopIconBtn(SettingsIconDrawable.Kind.PLUS, pal.primary, "新增快捷词") {
                    showQuickPromptSheet(existing = null, index = -1, total = prompts.size) { created ->
                        prompts.add(created)
                        AiConfig.saveQuickPrompts(activity, prompts)
                        refreshCurrentRoute()
                    }
                })
                addView(buildTopIconBtn(SettingsIconDrawable.Kind.RESET, pal.onSurfaceVariant, "恢复默认") {
                    showConfirmModal(
                        title = "恢复默认快捷词",
                        message = "将重置为内置的 6 个快捷提问标签，自定义快捷词会被覆盖。",
                        confirmText = "恢复默认"
                    ) {
                        AiConfig.resetQuickPrompts(activity)
                        showToast("已恢复默认快捷词")
                        refreshCurrentRoute()
                    }
                })
            }
        )

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(28))
        }

        content.addView(buildSectionLabel("点击条目可编辑或调整顺序，图钉控制是否显示在底部栏", topMarginDp = 4))

        prompts.forEachIndexed { idx, qp ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(pal.surfaceLow, 16f)
                setPadding(dp(16), dp(13), dp(10), dp(13))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                withRipple(16f)
                setOnClickListener {
                    showQuickPromptSheet(
                        existing = qp,
                        index = idx,
                        total = prompts.size,
                        onMoveUp = if (idx > 0) {
                            {
                                val tmp = prompts[idx - 1]
                                prompts[idx - 1] = prompts[idx]
                                prompts[idx] = tmp
                                AiConfig.saveQuickPrompts(activity, prompts)
                                refreshCurrentRoute()
                            }
                        } else null,
                        onMoveDown = if (idx < prompts.lastIndex) {
                            {
                                val tmp = prompts[idx + 1]
                                prompts[idx + 1] = prompts[idx]
                                prompts[idx] = tmp
                                AiConfig.saveQuickPrompts(activity, prompts)
                                refreshCurrentRoute()
                            }
                        } else null,
                        onDelete = if (prompts.size > 1) {
                            {
                                prompts.removeAt(idx)
                                AiConfig.saveQuickPrompts(activity, prompts)
                                refreshCurrentRoute()
                            }
                        } else null
                    ) { updated ->
                        prompts[idx] = updated
                        AiConfig.saveQuickPrompts(activity, prompts)
                        refreshCurrentRoute()
                    }
                }
            }

            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(activity).apply {
                text = qp.label
                textSize = 15f
                typeface = tfMedium
                setTextColor(if (qp.enabled) pal.onSurface else pal.outline)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            })
            col.addView(TextView(activity).apply {
                text = qp.prompt
                textSize = 12f
                typeface = tfRegular
                setTextColor(pal.onSurfaceVariant)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
            })
            card.addView(col)

            card.addView(ImageView(activity).apply {
                setImageDrawable(
                    SettingsIconDrawable(
                        if (qp.enabled) SettingsIconDrawable.Kind.PIN_ON else SettingsIconDrawable.Kind.PIN_OFF,
                        if (qp.enabled) pal.primary else pal.onSurfaceVariant
                    )
                )
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                contentDescription = if (qp.enabled) "取消固定" else "固定到底部栏"
                withRipple(20f)
                setOnClickListener {
                    prompts[idx] = qp.copy(enabled = !qp.enabled)
                    AiConfig.saveQuickPrompts(activity, prompts)
                    refreshCurrentRoute()
                }
            })
            content.addView(card)
        }

        scroll.addView(content)
        body.addView(scroll)
        return page
    }

    private fun showQuickPromptSheet(
        existing: AiConfig.QuickPrompt?,
        index: Int,
        total: Int,
        onMoveUp: (() -> Unit)? = null,
        onMoveDown: (() -> Unit)? = null,
        onDelete: (() -> Unit)? = null,
        onSave: (AiConfig.QuickPrompt) -> Unit
    ) {
        showBottomSheet(title = if (existing == null) "新增快捷词" else "编辑快捷词", softInput = true) { d, host ->
            val wrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), 0, dp(20), dp(4))
            }

            val (labelBox, labelEt) = buildLabeledInputBox("按钮名称", "如 省流总结 / 找干货", existing?.label.orEmpty())
            labelBox.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            wrap.addView(labelBox)

            val (promptBox, promptEt) = buildLabeledInputBox(
                "发送给 AI 的提示词",
                "点击按钮后实际发送的提问内容...",
                existing?.prompt.orEmpty(),
                singleLine = false,
                inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            )
            promptEt.minLines = 3
            promptEt.maxLines = 6
            wrap.addView(promptBox)

            // 排序与删除轻量操作行
            if (existing != null && (onMoveUp != null || onMoveDown != null || onDelete != null)) {
                val toolRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(12), 0, 0)
                }
                if (onMoveUp != null) {
                    toolRow.addView(TextView(activity).apply {
                        text = "上移"
                        textSize = 13f
                        typeface = tfMedium
                        setTextColor(pal.primary)
                        background = rounded(pal.primarySoft, 12f)
                        setPadding(dp(12), dp(6), dp(12), dp(6))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = dp(8) }
                        withRipple(12f)
                        setOnClickListener { d.dismiss(); onMoveUp() }
                    })
                }
                if (onMoveDown != null) {
                    toolRow.addView(TextView(activity).apply {
                        text = "下移"
                        textSize = 13f
                        typeface = tfMedium
                        setTextColor(pal.primary)
                        background = rounded(pal.primarySoft, 12f)
                        setPadding(dp(12), dp(6), dp(12), dp(6))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { rightMargin = dp(8) }
                        withRipple(12f)
                        setOnClickListener { d.dismiss(); onMoveDown() }
                    })
                }
                toolRow.addView(View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
                })
                if (onDelete != null && index in 0 until total) {
                    toolRow.addView(TextView(activity).apply {
                        text = "删除"
                        textSize = 13f
                        typeface = tfMedium
                        setTextColor(pal.error)
                        background = rounded(pal.errorSoft, 12f)
                        setPadding(dp(12), dp(6), dp(12), dp(6))
                        withRipple(12f)
                        setOnClickListener { d.dismiss(); onDelete() }
                    })
                }
                wrap.addView(toolRow)
            }

            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(16), 0, 0)
            }
            btnRow.addView(TextView(activity).apply {
                text = "取消"
                textSize = 14f
                typeface = tfMedium
                setTextColor(pal.onSurfaceVariant)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                withRipple(18f)
                setOnClickListener { d.dismiss() }
            })
            btnRow.addView(buildFilledPillBtn("保存") {
                val l = labelEt.text.toString().trim()
                val p = promptEt.text.toString().trim()
                if (l.isBlank() || p.isBlank()) {
                    showToast("名称和提示词不能为空")
                    return@buildFilledPillBtn
                }
                d.dismiss()
                onSave(
                    AiConfig.QuickPrompt(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        label = l,
                        prompt = p,
                        enabled = existing?.enabled ?: true
                    )
                )
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(8) }
            })
            wrap.addView(btnRow)
            host.addView(wrap)
        }
    }

    // ==================== 页面 7：高级设置（系统提示词 + 关于） ====================

    private fun buildAdvancedPage(): View {
        val (page, body) = buildPageShell("高级设置")

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(28))
        }

        val cfg = AiConfig.load(activity)
        val isCustom = AiConfig.isCustomSystemPrompt(activity)

        val promptWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(18))
        }
        val promptHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        promptHeader.addView(TextView(activity).apply {
            text = "系统提示词"
            textSize = 12.5f
            typeface = tfMedium
            setTextColor(pal.onSurfaceVariant)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        promptHeader.addView(TextView(activity).apply {
            text = if (isCustom) "已自定义" else "默认"
            textSize = 11.5f
            typeface = tfMedium
            setTextColor(if (isCustom) pal.primary else pal.onSurfaceVariant)
        })
        promptWrap.addView(promptHeader)

        val (promptBox, promptEt) = buildLabeledInputBox(
            "对新会话生效",
            AiConfig.DEFAULT_SYSTEM_PROMPT,
            cfg.systemPrompt,
            singleLine = false,
            inputTypeFlags = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        )
        promptEt.minLines = 4
        promptEt.maxLines = 9
        promptEt.setLineSpacing(dpF(2f), 1f)
        promptWrap.addView(promptBox)

        val promptBtnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        promptBtnRow.addView(TextView(activity).apply {
            text = "恢复默认"
            textSize = 13.5f
            typeface = tfMedium
            setTextColor(pal.primary)
            background = rounded(pal.primarySoft, 18f)
            setPadding(dp(15), dp(8), dp(15), dp(8))
            withRipple(18f)
            setOnClickListener {
                AiConfig.resetSystemPrompt(activity)
                promptEt.setText(AiConfig.DEFAULT_SYSTEM_PROMPT)
                showToast("已恢复默认提示词")
                refreshCurrentRoute()
            }
        })
        promptBtnRow.addView(buildFilledPillBtn("保存提示词") {
            AiConfig.saveSystemPrompt(activity, promptEt.text.toString())
            showToast("系统提示词已保存")
            refreshCurrentRoute()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
        })
        promptWrap.addView(promptBtnRow)
        content.addView(promptWrap)

        // 关于分段卡片组
        content.addView(buildSectionLabel("关于", topMarginDp = 2).apply {
            setPadding(dp(20), dp(2), dp(20), dp(8))
        })

        fun infoItem(
            label: String,
            value: String,
            onClick: (() -> Unit)? = null,
            onLongClick: (() -> Unit)? = null
        ): LinearLayout {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(54)
                setPadding(dp(18), dp(13), dp(18), dp(13))
                if (onClick != null) setOnClickListener { onClick() }
                if (onLongClick != null) {
                    setOnLongClickListener {
                        onLongClick()
                        true
                    }
                }
                addView(TextView(activity).apply {
                    text = label
                    textSize = 15f
                    typeface = tfRegular
                    setTextColor(pal.onSurface)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(TextView(activity).apply {
                    text = value
                    textSize = 13.5f
                    typeface = tfRegular
                    setTextColor(pal.onSurfaceVariant)
                })
            }
        }

        content.addView(
            buildSegmentedGroup(
                listOf(
                    infoItem(
                        label = "当前版本",
                        value = "v${AiConfig.MODULE_VERSION}",
                        onLongClick = {
                            val report = XiaoheiheFingerprintHelper.collectDiagnostics(activity)
                            if (copyToClipboard("HeyboxAI Diagnostics", report)) {
                                showToast("已复制脱敏诊断报告")
                            } else {
                                showToast("复制失败")
                            }
                        }
                    ),
                    infoItem(
                        label = "开源仓库",
                        value = "Yilink/HeyboxAI",
                        onClick = {
                            try {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(AiConfig.REPO_URL)).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                activity.startActivity(intent)
                            } catch (_: Throwable) {
                                showToast("无法打开浏览器")
                            }
                        }
                    ),
                    infoItem("开源协议", "GPL-3.0")
                )
            )
        )

        scroll.addView(content)
        body.addView(scroll)
        return page
    }

    // ==================== 系统栏高度兜底 ====================

    private fun resolveStatusBarHeight(): Int {
        if (activity.isInMultiWindowMode) return 0
        val id = activity.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) activity.resources.getDimensionPixelSize(id) else dp(28)
    }

    private fun resolveNavBarHeight(): Int {
        if (activity.isInMultiWindowMode) return 0
        val id = activity.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (id > 0) activity.resources.getDimensionPixelSize(id) else 0
    }
}
