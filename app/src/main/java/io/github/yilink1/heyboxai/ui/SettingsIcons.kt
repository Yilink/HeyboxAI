package io.github.yilink1.heyboxai.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * 统一矢量线性图标集（纯 Canvas 绘制，无字体/Emoji 差异，零额外资源体积）。
 */
internal class SettingsIconDrawable(
    private val kind: Kind,
    private val color: Int,
    private val innerColor: Int = Color.WHITE
) : Drawable() {

    enum class Kind {
        BACK,
        CHEVRON_RIGHT,
        CHEVRON_DOWN,
        CHEVRON_UP,
        SERVER,
        SLIDERS,
        HISTORY,
        BOLT,
        SPARKLE,
        GEAR,
        LAYERS,
        PLUS,
        PIN_ON,
        PIN_OFF,
        TRASH,
        TRASH_ALL,
        EYE_ON,
        EYE_OFF,
        CLOUD_DOWN,
        CHECK,
        CHECK_BOX_ON,
        CHECK_BOX_OFF,
        CLOSE,
        COPY,
        RESET,
        SEARCH,
        CHAT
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

        val sw = (s * 0.076f).coerceAtLeast(1.5f)
        applyPaintColor(color)
        paint.strokeWidth = sw
        paint.style = Paint.Style.STROKE

        when (kind) {
            Kind.BACK -> {
                canvas.drawLine(px(0.24f), py(0.50f), px(0.78f), py(0.50f), paint)
                path.reset()
                path.moveTo(px(0.46f), py(0.26f))
                path.lineTo(px(0.22f), py(0.50f))
                path.lineTo(px(0.46f), py(0.74f))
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

            Kind.SERVER -> {
                // 极简云服务轮廓（Lucide Cloud 几何比例）
                path.reset()
                path.moveTo(px(0.32f), py(0.74f))
                path.lineTo(px(0.70f), py(0.74f))
                path.cubicTo(px(0.82f), py(0.74f), px(0.87f), py(0.64f), px(0.85f), py(0.54f))
                path.cubicTo(px(0.84f), py(0.45f), px(0.76f), py(0.40f), px(0.68f), py(0.41f))
                path.cubicTo(px(0.66f), py(0.27f), px(0.54f), py(0.20f), px(0.42f), py(0.24f))
                path.cubicTo(px(0.32f), py(0.27f), px(0.27f), py(0.36f), px(0.27f), py(0.45f))
                path.cubicTo(px(0.18f), py(0.46f), px(0.13f), py(0.54f), px(0.15f), py(0.63f))
                path.cubicTo(px(0.17f), py(0.70f), px(0.24f), py(0.74f), px(0.32f), py(0.74f))
                path.close()
                canvas.drawPath(path, paint)
            }

            Kind.SLIDERS -> {
                // 镂空圆环滑块（线条止于圆环边缘，干净利落）
                val r = s * 0.085f
                // 行 1：滑块在左 0.36
                canvas.drawLine(px(0.16f), py(0.27f), px(0.36f) - r, py(0.27f), paint)
                canvas.drawLine(px(0.36f) + r, py(0.27f), px(0.84f), py(0.27f), paint)
                canvas.drawCircle(px(0.36f), py(0.27f), r, paint)
                // 行 2：滑块在右 0.66
                canvas.drawLine(px(0.16f), py(0.50f), px(0.66f) - r, py(0.50f), paint)
                canvas.drawLine(px(0.66f) + r, py(0.50f), px(0.84f), py(0.50f), paint)
                canvas.drawCircle(px(0.66f), py(0.50f), r, paint)
                // 行 3：滑块在中左 0.42
                canvas.drawLine(px(0.16f), py(0.73f), px(0.42f) - r, py(0.73f), paint)
                canvas.drawLine(px(0.42f) + r, py(0.73f), px(0.84f), py(0.73f), paint)
                canvas.drawCircle(px(0.42f), py(0.73f), r, paint)
            }

            Kind.HISTORY -> {
                // 精准 Lucide History：起点 -148° 顺时针扫 304°，箭头严丝合缝贴合起点
                rect.set(px(0.18f), py(0.18f), px(0.82f), py(0.82f))
                canvas.drawArc(rect, -148f, 304f, false, paint)
                path.reset()
                path.moveTo(px(0.21f), py(0.18f))
                path.lineTo(px(0.21f), py(0.34f))
                path.lineTo(px(0.37f), py(0.34f))
                canvas.drawPath(path, paint)
                // 表针
                path.reset()
                path.moveTo(px(0.50f), py(0.33f))
                path.lineTo(px(0.50f), py(0.52f))
                path.lineTo(px(0.63f), py(0.60f))
                canvas.drawPath(path, paint)
            }

            Kind.BOLT -> {
                path.reset()
                path.moveTo(px(0.55f), py(0.15f))
                path.lineTo(px(0.24f), py(0.54f))
                path.lineTo(px(0.49f), py(0.54f))
                path.lineTo(px(0.45f), py(0.85f))
                path.lineTo(px(0.76f), py(0.46f))
                path.lineTo(px(0.51f), py(0.46f))
                path.close()
                canvas.drawPath(path, paint)
            }

            Kind.SPARKLE -> {
                // 四角星芒 + 右上小星点（AI 快捷指令）
                path.reset()
                path.moveTo(px(0.45f), py(0.16f))
                path.quadTo(px(0.47f), py(0.48f), px(0.76f), py(0.50f))
                path.quadTo(px(0.47f), py(0.52f), px(0.45f), py(0.84f))
                path.quadTo(px(0.43f), py(0.52f), px(0.14f), py(0.50f))
                path.quadTo(px(0.43f), py(0.48f), px(0.45f), py(0.16f))
                path.close()
                canvas.drawPath(path, paint)
                // 右上辅助小十字星
                canvas.drawLine(px(0.77f), py(0.17f), px(0.77f), py(0.31f), paint)
                canvas.drawLine(px(0.70f), py(0.24f), px(0.84f), py(0.24f), paint)
            }

            Kind.GEAR -> {
                // 连续六齿圆角齿轮外轮廓 + 中心孔（替代旧版太阳刺样式）
                val cx = px(0.50f)
                val cy = py(0.50f)
                val rOuter = s * 0.36f
                val rInner = s * 0.27f
                path.reset()
                val teeth = 6
                val step = 360.0 / teeth
                for (i in 0 until teeth) {
                    val base = i * step - 90.0
                    val a1 = Math.toRadians(base - 14.0)
                    val a2 = Math.toRadians(base + 14.0)
                    val a3 = Math.toRadians(base + 23.0)
                    val a4 = Math.toRadians(base + step - 23.0)
                    val p1x = cx + (rOuter * Math.cos(a1)).toFloat()
                    val p1y = cy + (rOuter * Math.sin(a1)).toFloat()
                    val p2x = cx + (rOuter * Math.cos(a2)).toFloat()
                    val p2y = cy + (rOuter * Math.sin(a2)).toFloat()
                    val p3x = cx + (rInner * Math.cos(a3)).toFloat()
                    val p3y = cy + (rInner * Math.sin(a3)).toFloat()
                    val p4x = cx + (rInner * Math.cos(a4)).toFloat()
                    val p4y = cy + (rInner * Math.sin(a4)).toFloat()
                    if (i == 0) path.moveTo(p1x, p1y) else path.lineTo(p1x, p1y)
                    path.lineTo(p2x, p2y)
                    path.lineTo(p3x, p3y)
                    path.lineTo(p4x, p4y)
                }
                path.close()
                canvas.drawPath(path, paint)
                canvas.drawCircle(cx, cy, s * 0.12f, paint)
            }

            Kind.LAYERS -> {
                path.reset()
                path.moveTo(px(0.50f), py(0.16f))
                path.lineTo(px(0.84f), py(0.36f))
                path.lineTo(px(0.50f), py(0.56f))
                path.lineTo(px(0.16f), py(0.36f))
                path.close()
                canvas.drawPath(path, paint)

                path.reset()
                path.moveTo(px(0.18f), py(0.56f))
                path.lineTo(px(0.50f), py(0.74f))
                path.lineTo(px(0.82f), py(0.56f))
                canvas.drawPath(path, paint)

                path.reset()
                path.moveTo(px(0.22f), py(0.70f))
                path.lineTo(px(0.50f), py(0.86f))
                path.lineTo(px(0.78f), py(0.70f))
                canvas.drawPath(path, paint)
            }

            Kind.PLUS -> {
                canvas.drawLine(px(0.22f), py(0.50f), px(0.78f), py(0.50f), paint)
                canvas.drawLine(px(0.50f), py(0.22f), px(0.50f), py(0.78f), paint)
            }

            Kind.PIN_ON, Kind.PIN_OFF -> {
                path.reset()
                path.moveTo(px(0.34f), py(0.20f))
                path.lineTo(px(0.66f), py(0.20f))
                path.lineTo(px(0.61f), py(0.46f))
                path.lineTo(px(0.74f), py(0.58f))
                path.lineTo(px(0.26f), py(0.58f))
                path.lineTo(px(0.39f), py(0.46f))
                path.close()
                if (kind == Kind.PIN_ON) {
                    paint.style = Paint.Style.FILL_AND_STROKE
                }
                canvas.drawPath(path, paint)
                paint.style = Paint.Style.STROKE
                canvas.drawLine(px(0.50f), py(0.58f), px(0.50f), py(0.84f), paint)
            }

            Kind.TRASH -> {
                canvas.drawLine(px(0.20f), py(0.28f), px(0.80f), py(0.28f), paint)
                path.reset()
                path.moveTo(px(0.38f), py(0.28f))
                path.lineTo(px(0.38f), py(0.18f))
                path.lineTo(px(0.62f), py(0.18f))
                path.lineTo(px(0.62f), py(0.28f))
                canvas.drawPath(path, paint)

                path.reset()
                path.moveTo(px(0.28f), py(0.28f))
                path.lineTo(px(0.32f), py(0.82f))
                path.lineTo(px(0.68f), py(0.82f))
                path.lineTo(px(0.72f), py(0.28f))
                canvas.drawPath(path, paint)

                canvas.drawLine(px(0.43f), py(0.42f), px(0.43f), py(0.68f), paint)
                canvas.drawLine(px(0.57f), py(0.42f), px(0.57f), py(0.68f), paint)
            }

            Kind.TRASH_ALL -> {
                canvas.drawLine(px(0.16f), py(0.28f), px(0.64f), py(0.28f), paint)
                path.reset()
                path.moveTo(px(0.30f), py(0.28f))
                path.lineTo(px(0.30f), py(0.19f))
                path.lineTo(px(0.50f), py(0.19f))
                path.lineTo(px(0.50f), py(0.28f))
                canvas.drawPath(path, paint)

                path.reset()
                path.moveTo(px(0.22f), py(0.28f))
                path.lineTo(px(0.25f), py(0.80f))
                path.lineTo(px(0.55f), py(0.80f))
                path.lineTo(px(0.58f), py(0.28f))
                canvas.drawPath(path, paint)

                canvas.drawLine(px(0.68f), py(0.44f), px(0.86f), py(0.44f), paint)
                canvas.drawLine(px(0.68f), py(0.58f), px(0.84f), py(0.58f), paint)
                canvas.drawLine(px(0.68f), py(0.72f), px(0.80f), py(0.72f), paint)
            }

            Kind.EYE_ON, Kind.EYE_OFF -> {
                path.reset()
                path.moveTo(px(0.14f), py(0.50f))
                path.quadTo(px(0.50f), py(0.18f), px(0.86f), py(0.50f))
                path.quadTo(px(0.50f), py(0.82f), px(0.14f), py(0.50f))
                canvas.drawPath(path, paint)
                canvas.drawCircle(px(0.50f), py(0.50f), s * 0.11f, paint)
                if (kind == Kind.EYE_OFF) {
                    canvas.drawLine(px(0.20f), py(0.20f), px(0.80f), py(0.80f), paint)
                }
            }

            Kind.CLOUD_DOWN -> {
                path.reset()
                path.moveTo(px(0.28f), py(0.66f))
                path.cubicTo(px(0.14f), py(0.66f), px(0.14f), py(0.44f), px(0.28f), py(0.42f))
                path.cubicTo(px(0.31f), py(0.22f), px(0.64f), py(0.20f), px(0.70f), py(0.39f))
                path.cubicTo(px(0.86f), py(0.40f), px(0.86f), py(0.66f), px(0.72f), py(0.66f))
                canvas.drawPath(path, paint)
                canvas.drawLine(px(0.50f), py(0.46f), px(0.50f), py(0.80f), paint)
                path.reset()
                path.moveTo(px(0.39f), py(0.69f))
                path.lineTo(px(0.50f), py(0.80f))
                path.lineTo(px(0.61f), py(0.69f))
                canvas.drawPath(path, paint)
            }

            Kind.CHECK -> {
                path.reset()
                path.moveTo(px(0.22f), py(0.52f))
                path.lineTo(px(0.42f), py(0.72f))
                path.lineTo(px(0.78f), py(0.30f))
                canvas.drawPath(path, paint)
            }

            Kind.CHECK_BOX_ON, Kind.CHECK_BOX_OFF -> {
                rect.set(px(0.14f), py(0.14f), px(0.86f), py(0.86f))
                val r = s * 0.18f
                if (kind == Kind.CHECK_BOX_ON) {
                    paint.style = Paint.Style.FILL
                    canvas.drawRoundRect(rect, r, r, paint)
                    paint.style = Paint.Style.STROKE
                    paint.color = innerColor
                    paint.strokeWidth = sw * 1.15f
                    path.reset()
                    path.moveTo(px(0.30f), py(0.51f))
                    path.lineTo(px(0.45f), py(0.66f))
                    path.lineTo(px(0.72f), py(0.35f))
                    canvas.drawPath(path, paint)
                } else {
                    canvas.drawRoundRect(rect, r, r, paint)
                }
            }

            Kind.CLOSE -> {
                canvas.drawLine(px(0.26f), py(0.26f), px(0.74f), py(0.74f), paint)
                canvas.drawLine(px(0.26f), py(0.74f), px(0.74f), py(0.26f), paint)
            }

            Kind.COPY -> {
                val r = s * 0.08f
                rect.set(px(0.34f), py(0.34f), px(0.82f), py(0.82f))
                canvas.drawRoundRect(rect, r, r, paint)
                path.reset()
                path.moveTo(px(0.66f), py(0.34f))
                path.lineTo(px(0.66f), py(0.20f))
                path.lineTo(px(0.20f), py(0.20f))
                path.lineTo(px(0.20f), py(0.66f))
                path.lineTo(px(0.34f), py(0.66f))
                canvas.drawPath(path, paint)
            }

            Kind.RESET -> {
                // 精准 Lucide rotate-ccw：起点 -145° 顺时针扫 300°，左上 90° 箭头严丝合缝贴合起点
                rect.set(px(0.20f), py(0.20f), px(0.80f), py(0.80f))
                canvas.drawArc(rect, -145f, 300f, false, paint)
                path.reset()
                path.moveTo(px(0.23f), py(0.18f))
                path.lineTo(px(0.23f), py(0.34f))
                path.lineTo(px(0.39f), py(0.34f))
                canvas.drawPath(path, paint)
            }

            Kind.SEARCH -> {
                canvas.drawCircle(px(0.45f), py(0.45f), s * 0.25f, paint)
                canvas.drawLine(px(0.64f), py(0.64f), px(0.84f), py(0.84f), paint)
            }

            Kind.CHAT -> {
                val r = s * 0.12f
                rect.set(px(0.16f), py(0.18f), px(0.84f), py(0.72f))
                canvas.drawRoundRect(rect, r, r, paint)
                canvas.drawLine(px(0.30f), py(0.38f), px(0.70f), py(0.38f), paint)
                canvas.drawLine(px(0.30f), py(0.54f), px(0.58f), py(0.54f), paint)
                path.reset()
                path.moveTo(px(0.28f), py(0.72f))
                path.lineTo(px(0.24f), py(0.84f))
                path.lineTo(px(0.42f), py(0.72f))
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
