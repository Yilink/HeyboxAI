package io.github.yilink1.heyboxai.hook

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.yilink1.heyboxai.config.AiConfig
import io.github.yilink1.heyboxai.ui.GlyphDrawable
import io.github.yilink1.heyboxai.ui.HeyboxSettingsDialog
import io.github.yilink1.heyboxai.ui.SheetPalette
import java.lang.ref.WeakReference

/**
 * 在小黑盒「设置 → 通用设置」(GeneralSettingsActivity) 顶部注入原生风格「HeyboxAI 设置」入口卡片。
 *
 * 生命周期由 [HeyboxHookModule] 统一去重分发，避免对 Activity 基类重复挂钩；
 * 使用稳定的 dp 规范 + WRAP_CONTENT + minimumHeight，兼容高分屏与大字体缩放，并关闭 OEM Force Dark。
 */
object GeneralSettingsEntryHook {

    private const val TAG = "HeyboxAI_SettingsEntry"
    const val TARGET_ACTIVITY = "com.max.xiaoheihe.module.account.GeneralSettingsActivity"
    private const val ENTRY_TAG = "heybox_ai_general_settings_entry"
    private const val HINT_TAG = "heybox_ai_entry_hint"

    @Volatile
    private var pendingRestoreSourceRef: WeakReference<Activity> = WeakReference(null)

    @Volatile
    private var pendingRestoreExpireAt: Long = 0L

    fun onActivityResumed(activity: Activity) {
        try {
            injectOrRefreshEntry(activity, forceRebuild = false)
            if (consumeConfigRestore(activity) && !activity.isFinishing && !activity.isDestroyed && !HeyboxSettingsDialog.isShowingFor(activity)) {
                activity.window?.decorView?.postDelayed({
                    if (!activity.isFinishing && !activity.isDestroyed && !HeyboxSettingsDialog.isShowingFor(activity)) {
                        HeyboxSettingsDialog.show(activity) {
                            val decor = activity.window?.decorView as? ViewGroup
                            val card = decor?.findViewWithTag<View>(ENTRY_TAG)
                            if (card != null) refreshModelHint(activity, card)
                        }
                    }
                }, 180L)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "onResume 注入通用设置入口异常: ${e.message}")
        }
    }

    fun onActivityConfigChanged(activity: Activity) {
        try {
            HeyboxSettingsDialog.onActivityConfigChanged(activity)
            injectOrRefreshEntry(activity, forceRebuild = true)
        } catch (_: Throwable) {}
    }

    fun onActivityDestroyed(activity: Activity) {
        try {
            if (activity.isChangingConfigurations && HeyboxSettingsDialog.isShowingFor(activity)) {
                pendingRestoreSourceRef = WeakReference(activity)
                pendingRestoreExpireAt = System.currentTimeMillis() + 5_000L
            }
            HeyboxSettingsDialog.dismissForActivity(activity)
        } catch (_: Throwable) {}
    }

    private fun consumeConfigRestore(activity: Activity): Boolean {
        val expireAt = pendingRestoreExpireAt
        if (expireAt == 0L) return false
        if (System.currentTimeMillis() > expireAt) {
            pendingRestoreExpireAt = 0L
            pendingRestoreSourceRef = WeakReference(null)
            return false
        }
        if (pendingRestoreSourceRef.get() === activity) return false
        pendingRestoreExpireAt = 0L
        pendingRestoreSourceRef = WeakReference(null)
        return true
    }

    private fun injectOrRefreshEntry(activity: Activity, forceRebuild: Boolean) {
        if (activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.decorView as? ViewGroup ?: return

        val existing = decor.findViewWithTag<View>(ENTRY_TAG)
        if (existing != null) {
            if (!forceRebuild) {
                refreshModelHint(activity, existing)
                return
            }
            (existing.parent as? ViewGroup)?.removeView(existing)
        }

        decor.post {
            try {
                if (activity.isFinishing || activity.isDestroyed) return@post
                if (decor.findViewWithTag<View>(ENTRY_TAG) != null) return@post

                val container = findSettingsCardContainer(decor) ?: run {
                    Log.w(TAG, "未在 GeneralSettingsActivity 中找到设置卡片容器")
                    return@post
                }

                val density = activity.resources.displayMetrics.density
                fun dp(v: Int) = (v * density).toInt()
                val dark = SheetPalette.isNightMode(activity)
                val pal = SheetPalette(dark)

                val cardBgColor = if (dark) 0xFF101113.toInt() else 0xFFFFFFFF.toInt()
                val titleColor = if (dark) 0xFFECECEE.toInt() else 0xFF14191E.toInt()
                val hintColor = if (dark) 0xFF8C9096.toInt() else 0xFF8C9196.toInt()
                val chevronColor = if (dark) 0xFFD0D2D6.toInt() else 0xFFB8BCC2.toInt()
                val radiusPx = dp(10).toFloat()

                val cardBg = GradientDrawable().apply {
                    setColor(cardBgColor)
                    cornerRadius = radiusPx
                }
                val mask = GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = radiusPx
                }

                val entryCard = LinearLayout(activity).apply {
                    tag = ENTRY_TAG
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(48)
                    setPadding(dp(14), dp(10), dp(12), dp(10))
                    background = RippleDrawable(ColorStateList.valueOf(pal.ripple), cardBg, mask)
                    isClickable = true
                    isFocusable = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        isForceDarkAllowed = false
                    }
                    setOnClickListener {
                        HeyboxSettingsDialog.show(activity) {
                            refreshModelHint(activity, this)
                        }
                    }
                }

                // 仅从宿主自有类（com.max.*）所在的原生 CardView 采样字体与字号，绝不误采其他 Xposed 模块注入的卡片
                val sampleCard = (0 until container.childCount)
                    .map { container.getChildAt(it) }
                    .firstOrNull { isCardView(it) && containsHostClass(it) }
                val sampleTitleTv = findFirstVisibleTextView(sampleCard)
                val hostTypeface = sampleTitleTv?.typeface ?: Typeface.DEFAULT

                entryCard.addView(TextView(activity).apply {
                    text = "HeyboxAI 设置"
                    if (sampleTitleTv != null && sampleTitleTv.textSize > 0f) {
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, sampleTitleTv.textSize)
                    } else {
                        textSize = 14f
                    }
                    typeface = hostTypeface
                    setTextColor(titleColor)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = dp(8)
                    }
                })

                val modelHintTv = TextView(activity).apply {
                    tag = HINT_TAG
                    textSize = 12.5f
                    typeface = hostTypeface
                    setTextColor(hintColor)
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    maxWidth = dp(155)
                }
                entryCard.addView(modelHintTv)

                entryCard.addView(ImageView(activity).apply {
                    setImageDrawable(GlyphDrawable(GlyphDrawable.Kind.CHEVRON_RIGHT, chevronColor))
                    layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply { leftMargin = dp(4) }
                })

                refreshModelHint(activity, entryCard)

                // 若顶部第 0 位已是 BetterHeybox 卡片则紧跟其后插入，否则置顶
                val insertIndex = if (container.childCount > 0 && containsText(container.getChildAt(0), "BetterHeybox")) {
                    1
                } else {
                    0
                }

                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = dp(12)
                    rightMargin = dp(12)
                    topMargin = if (insertIndex == 0) dp(10) else dp(8)
                    bottomMargin = 0
                }

                container.addView(entryCard, insertIndex, lp)
                Log.i(TAG, "已在 GeneralSettingsActivity index=$insertIndex 注入 HeyboxAI 设置入口")
            } catch (e: Throwable) {
                Log.w(TAG, "注入通用设置入口失败: ${e.message}")
            }
        }
    }

    private fun refreshModelHint(activity: Activity, entryCard: View) {
        val hintTv = entryCard.findViewWithTag<TextView>(HINT_TAG) ?: return
        val active = AiConfig.getActiveProvider(activity)
        val model = AiConfig.getActiveModelId(activity)
        hintTv.text = when {
            active == null && AiConfig.load(activity).apiKey.isBlank() -> "未配置"
            model.isNotBlank() -> model
            active != null -> active.name
            else -> ""
        }
    }

    private fun findSettingsCardContainer(root: ViewGroup): LinearLayout? {
        var directCardContainer: LinearLayout? = null
        var fallbackScrollContainer: LinearLayout? = null

        fun scan(v: View) {
            if (directCardContainer != null) return
            if (v is LinearLayout && v.orientation == LinearLayout.VERTICAL && v.childCount >= 1) {
                for (i in 0 until v.childCount) {
                    if (isCardView(v.getChildAt(i))) {
                        directCardContainer = v
                        return
                    }
                }
            }
            if (fallbackScrollContainer == null && (v is ScrollView || v.javaClass.name.contains("NestedScrollView"))) {
                val first = (v as? ViewGroup)?.getChildAt(0)
                if (first is LinearLayout && first.orientation == LinearLayout.VERTICAL && first.childCount >= 1) {
                    fallbackScrollContainer = first
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    scan(v.getChildAt(i))
                    if (directCardContainer != null) return
                }
            }
        }

        scan(root)
        return directCardContainer ?: fallbackScrollContainer
    }

    private fun isCardView(view: View): Boolean {
        var c: Class<*>? = view.javaClass
        while (c != null && c != Any::class.java) {
            if (c.name.endsWith(".CardView")) return true
            c = c.superclass
        }
        return false
    }

    private fun containsHostClass(view: View): Boolean {
        if (view.javaClass.name.startsWith("com.max.")) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsHostClass(view.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun findFirstVisibleTextView(view: View?): TextView? {
        if (view == null || view.visibility != View.VISIBLE) return null
        if (view is TextView && !view.text.isNullOrBlank()) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findFirstVisibleTextView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun containsText(view: View, keyword: String): Boolean {
        if (view is TextView && view.text?.toString()?.contains(keyword, ignoreCase = true) == true) {
            return true
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsText(view.getChildAt(i), keyword)) return true
            }
        }
        return false
    }
}
