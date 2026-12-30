package io.github.yilink1.heyboxai.ui

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 贴合小黑盒原生黑白灰极客风格 + 沉稳蓝点缀的统一语义调色板。
 */
internal class SheetPalette(val dark: Boolean) {
    val bg = if (dark) 0xFF16171A.toInt() else 0xFFFFFFFF.toInt()
    val surface = if (dark) 0xFF1E2024.toInt() else 0xFFFFFFFF.toInt()
    val itemBg = if (dark) 0xFF26282E.toInt() else 0xFFF5F6F8.toInt()

    val aiCardBg = if (dark) 0xFF202125.toInt() else 0xFFF5F6F8.toInt()
    val aiCardStroke = if (dark) 0xFF2B2D33.toInt() else 0xFFECEEF2.toInt()

    val reasoningStroke = if (dark) 0xFF3A3D44.toInt() else 0xFFD0D4DC.toInt()

    val userBubbleBg = if (dark) 0xFF233244.toInt() else 0xFFCBE7FF.toInt()
    val userBubbleText = if (dark) 0xFFD8E7F8.toInt() else 0xFF1A222C.toInt()

    val text = if (dark) 0xFFECECEE.toInt() else 0xFF1F1F1F.toInt()
    val text2 = if (dark) 0xFF8E9096.toInt() else 0xFF666666.toInt()
    val text3 = if (dark) 0xFF80838A.toInt() else 0xFF767A82.toInt()

    val linkBlue = if (dark) 0xFF6B9EE8.toInt() else 0xFF2B64B3.toInt()

    val selectedBg = if (dark) 0xFF253344.toInt() else 0xFFEBF3FC.toInt()
    val selectedStroke = if (dark) 0xFF3D5370.toInt() else 0xFFB8D7FA.toInt()
    val selectedText = if (dark) 0xFF89B9F8.toInt() else 0xFF2B64B3.toInt()

    val inputBg = if (dark) 0xFF202226.toInt() else 0xFFF5F6F8.toInt()
    val inputStroke = if (dark) 0xFF2D2F36.toInt() else 0xFFE5E7EB.toInt()

    val primaryBtnBg = if (dark) 0xFFECECEE.toInt() else 0xFF1F1F1F.toInt()
    val primaryBtnText = if (dark) 0xFF16171A.toInt() else 0xFFFFFFFF.toInt()

    val chipBg = if (dark) 0xFF202226.toInt() else 0xFFF5F6F8.toInt()
    val chipStroke = if (dark) 0xFF2E3037.toInt() else 0xFFE6E8EC.toInt()
    val chipText = if (dark) 0xFFD4D6DC.toInt() else 0xFF333333.toInt()

    val stroke = if (dark) 0xFF26282E.toInt() else 0xFFECEEF2.toInt()
    val handle = if (dark) 0xFF3A3D45.toInt() else 0xFFD4D7DF.toInt()
    val danger = if (dark) 0xFFE3706B.toInt() else 0xFFC53929.toInt()
    val codeBg = if (dark) 0xFF14161A.toInt() else 0xFFE8EBEF.toInt()
    val quoteBar = if (dark) 0xFF4A4D56.toInt() else 0xFFC4C8D0.toInt()
    val ripple = if (dark) 0x22FFFFFF else 0x10000000

    companion object {
        fun isNightMode(activity: Activity): Boolean =
            (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }
}

/**
 * 纯原生 Android View 组件工具箱（零 AppCompat 依赖，统一圆角、涟漪、弹窗骨架与键盘/安全区适配）。
 */
internal class SheetUiKit(
    val activity: Activity,
    val pal: SheetPalette
) {
    companion object {
        private const val TAG = "HeyboxAI_UiKit"
    }

    val tfMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
    fun dpF(v: Float): Float = v * activity.resources.displayMetrics.density

    fun disableForceDark(view: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            view.isForceDarkAllowed = false
        }
    }

    fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(strokeDp).coerceAtLeast(1), strokeColor)
        }

    fun roundedCorners(
        color: Int,
        tl: Int,
        tr: Int,
        br: Int,
        bl: Int,
        strokeColor: Int? = null
    ): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadii = floatArrayOf(
            dpF(tl.toFloat()), dpF(tl.toFloat()),
            dpF(tr.toFloat()), dpF(tr.toFloat()),
            dpF(br.toFloat()), dpF(br.toFloat()),
            dpF(bl.toFloat()), dpF(bl.toFloat())
        )
        if (strokeColor != null) setStroke(dp(1).coerceAtLeast(1), strokeColor)
    }

    fun applyRipple(view: View, radiusDp: Int) {
        val content = view.background
        view.background = RippleDrawable(
            ColorStateList.valueOf(pal.ripple),
            content,
            rounded(Color.WHITE, radiusDp)
        )
    }

    fun isBlurBehindActive(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return runCatching { activity.windowManager.isCrossWindowBlurEnabled }.getOrDefault(false)
    }

    fun maxDimAlpha(): Int = if (isBlurBehindActive()) 0x55 else 0x80

    fun applyBlurBehind(dialog: Dialog) {
        if (!isBlurBehindActive()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            dialog.window?.apply {
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                attributes?.let { lp ->
                    lp.blurBehindRadius = dp(20)
                    attributes = lp
                }
            }
        }
    }

    fun copyToClipboard(label: String, text: String): Boolean {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        return runCatching {
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            true
        }.getOrDefault(false)
    }

    fun textButton(label: String, color: Int, bold: Boolean = false, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            textSize = 13f
            setTextColor(color)
            if (bold) typeface = tfMedium
            gravity = Gravity.CENTER
            minWidth = dp(44)
            minHeight = dp(38)
            setPadding(dp(8), 0, dp(8), 0)
            applyRipple(this, 8)
            setOnClickListener { onClick() }
        }

    /**
     * 统一子弹窗骨架：完整处理 API 26~35 系统栏 + 键盘 inset，防 Activity 销毁泄漏。
     */
    fun showModalDialog(
        childDialogs: MutableList<Dialog>,
        widthFraction: Float = 0.88f,
        maxHeightFraction: Float = 0.86f,
        softInput: Boolean = false,
        onDismiss: (() -> Unit)? = null,
        buildContent: (dialog: Dialog, card: LinearLayout) -> Unit
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null

        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val outer = FrameLayout(activity).apply {
            setBackgroundColor(0x80000000.toInt())
            disableForceDark(this)
            setOnClickListener { d.dismiss() }
        }

        val card = object : LinearLayout(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = View.MeasureSpec.getSize(widthMeasureSpec)
                val wSpec = if (availW > 0) {
                    val targetW = (availW * widthFraction).toInt()
                        .coerceAtMost(dp(520))
                        .coerceAtLeast(dp(200).coerceAtMost(availW))
                    View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY)
                } else {
                    widthMeasureSpec
                }
                val availH = View.MeasureSpec.getSize(heightMeasureSpec)
                val hSpec = if (availH > 0) {
                    val maxH = (availH * maxHeightFraction).toInt()
                        .coerceAtLeast(dp(200).coerceAtMost(availH))
                    View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST)
                } else {
                    heightMeasureSpec
                }
                super.onMeasure(wSpec, hSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.surface, 16, pal.stroke)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        val cardLp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.CENTER
            topMargin = dp(12)
            bottomMargin = dp(12)
        }
        outer.addView(card, cardLp)

        outer.setOnApplyWindowInsetsListener { v, insets ->
            val top: Int
            val bottom: Int
            val left: Int
            val right: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                top = sys.top
                bottom = maxOf(sys.bottom, ime.bottom)
                left = sys.left
                right = sys.right
                v.setPadding(left, top, right, bottom)
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
                @Suppress("DEPRECATION")
                left = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                right = insets.systemWindowInsetRight
                v.setPadding(left, top, right, bottom)
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }

        buildContent(d, card)

        d.setContentView(outer)
        d.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setWindowAnimations(0)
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
            card.animate().cancel()
            childDialogs.remove(d)
            onDismiss?.invoke()
        }

        outer.alpha = 0f
        card.scaleX = 0.96f
        card.scaleY = 0.96f
        try {
            d.show()
        } catch (e: Throwable) {
            Log.e(TAG, "showModalDialog failed", e)
            childDialogs.remove(d)
            return null
        }

        outer.animate().alpha(1f).setDuration(150).start()
        card.animate().scaleX(1f).scaleY(1f).setDuration(170).setInterpolator(DecelerateInterpolator()).start()
        return d
    }
}

/**
 * 聊天面板与设置入口共用的极简矢量图标（纯 Canvas 绘制，仅保留实际使用的 6 种图形）。
 */
internal class GlyphDrawable(
    private val kind: Kind,
    private val color: Int
) : Drawable() {

    enum class Kind {
        ARROW_UP,
        STOP,
        CHECK,
        CHEVRON_RIGHT,
        CHEVRON_DOWN,
        CHEVRON_UP
    }

    private var alphaFactor: Int = 255
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    private fun applyPaintColor(baseColor: Int) {
        val combinedAlpha = (Color.alpha(baseColor) * alphaFactor) / 255
        paint.color = (baseColor and 0x00FFFFFF) or (combinedAlpha shl 24)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()).toFloat()
        if (s <= 0f) return
        val ox = b.left + (b.width() - s) * 0.5f
        val oy = b.top + (b.height() - s) * 0.5f
        fun px(f: Float) = ox + s * f
        fun py(f: Float) = oy + s * f

        val sw = (s * 0.088f).coerceAtLeast(1.8f)
        applyPaintColor(color)
        paint.strokeWidth = sw
        paint.style = Paint.Style.STROKE

        when (kind) {
            Kind.ARROW_UP -> {
                canvas.drawLine(px(0.50f), py(0.76f), px(0.50f), py(0.24f), paint)
                path.reset()
                path.moveTo(px(0.26f), py(0.46f))
                path.lineTo(px(0.50f), py(0.22f))
                path.lineTo(px(0.74f), py(0.46f))
                canvas.drawPath(path, paint)
            }

            Kind.STOP -> {
                paint.style = Paint.Style.FILL
                val r = s * 0.10f
                rect.set(px(0.28f), py(0.28f), px(0.72f), py(0.72f))
                canvas.drawRoundRect(rect, r, r, paint)
            }

            Kind.CHECK -> {
                path.reset()
                path.moveTo(px(0.20f), py(0.52f))
                path.lineTo(px(0.42f), py(0.74f))
                path.lineTo(px(0.80f), py(0.28f))
                canvas.drawPath(path, paint)
            }

            Kind.CHEVRON_RIGHT -> {
                path.reset()
                path.moveTo(px(0.38f), py(0.24f))
                path.lineTo(px(0.64f), py(0.50f))
                path.lineTo(px(0.38f), py(0.76f))
                canvas.drawPath(path, paint)
            }

            Kind.CHEVRON_DOWN -> {
                path.reset()
                path.moveTo(px(0.24f), py(0.38f))
                path.lineTo(px(0.50f), py(0.64f))
                path.lineTo(px(0.76f), py(0.38f))
                canvas.drawPath(path, paint)
            }

            Kind.CHEVRON_UP -> {
                path.reset()
                path.moveTo(px(0.24f), py(0.62f))
                path.lineTo(px(0.50f), py(0.36f))
                path.lineTo(px(0.76f), py(0.62f))
                canvas.drawPath(path, paint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        alphaFactor = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
