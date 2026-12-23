package com.wancai.decal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.min

/** 统一配色与控件工厂：对应 output/ui-redesign.html 的 :root 变量与通用组件。 */
object UI {
    const val BG = 0xFF06070A.toInt()
    const val SURFACE = 0xFF101217.toInt()
    const val SURFACE2 = 0xFF161922.toInt()
    const val SURFACE3 = 0xFF1D212C.toInt()
    const val LINE = 0x14FFFFFF
    const val LINE_SOFT = 0x0EFFFFFF
    const val LINE_STRONG = 0x24FFFFFF
    const val TXT = 0xFFF4F6FA.toInt()
    const val DIM = 0xFF8E97A8.toInt()
    const val DIM2 = 0xFF5B6374.toInt()
    const val ACCENT = 0xFF31A8FF.toInt()
    const val ACCENT2 = 0xFF5FBBFF.toInt()
    const val ACCENT_INK = 0xFF03131F.toInt()
    const val CYAN = 0xFF5FE3F7.toInt()
    const val VIOLET = 0xFF8C7CFF.toInt()
    const val DANGER = 0xFFFF8E9C.toInt()
    const val GOLD = 0xFFFFC46E.toInt()
    const val GOLD_LIGHT = 0xFFFFE4AD.toInt()
}

fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpF(v: Float): Float = v * resources.displayMetrics.density

fun roundBg(bg: Int, stroke: Int? = null, strokeDp: Float = 1f, radiusDp: Float = 12f, ctx: Context): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = ctx.dpF(radiusDp)
        setColor(bg)
        if (stroke != null) setStroke(ctx.dp(strokeDp).coerceAtLeast(1), stroke)
    }

fun gradientBg(colors: IntArray, radiusDp: Float = 12f, ctx: Context, stroke: Int? = null): GradientDrawable =
    GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = ctx.dpF(radiusDp)
        if (stroke != null) setStroke(ctx.dp(1f).coerceAtLeast(1), stroke)
    }

fun Context.tv(text: String, sizeSp: Float, color: Int = UI.TXT, bold: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = false
    }

fun Context.vBox(padH: Int = 0, padV: Int = 0): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (padH > 0) setPadding(dp(padH.toFloat()), dp(padV.toFloat()), dp(padH.toFloat()), dp(padV.toFloat()))
    }

fun Context.hBox(): LinearLayout =
    LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

/** 矢量小图标（24×24 线性图标；直接照搬原型内联 SVG 的路径语义）。 */
class IconView(context: Context, var kind: String, var tint: Int = UI.TXT, var strokeDp: Float = 1.8f, var insetDp: Float = 0f) : View(context) {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val p = Path()

    init {
        setWillNotDraw(false)
    }

    fun setIcon(k: String, t: Int = tint) {
        kind = k; tint = t; invalidate()
    }

    fun setTintColor(t: Int) {
        tint = t; invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val inset = context.dpF(insetDp).coerceAtMost(min(width, height) * 0.42f)
        val s = ((min(width, height) - inset * 2f) / 24f).coerceAtLeast(0.01f)
        val ox = (width - 24f * s) / 2f
        val oy = (height - 24f * s) / 2f
        canvas.save()
        canvas.translate(ox, oy)
        canvas.scale(s, s)
        stroke.color = tint
        stroke.strokeWidth = strokeDp
        fill.color = tint
        drawKind(canvas)
        canvas.restore()
    }

    private fun dot(c: Canvas, x: Float, y: Float, r: Float) = c.drawCircle(x, y, r, fill)
    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        p.reset(); p.moveTo(x1, y1); p.lineTo(x2, y2); c.drawPath(p, stroke)
    }
    private fun circle(c: Canvas, x: Float, y: Float, r: Float, filled: Boolean = false) =
        c.drawCircle(x, y, r, if (filled) fill else stroke)

    private fun drawKind(c: Canvas) {
        when (kind) {
            "back" -> { p.reset(); p.moveTo(14.5f, 5f); p.lineTo(8f, 12f); p.lineTo(14.5f, 19f); c.drawPath(p, stroke) }
            "undo" -> {
                p.reset(); p.moveTo(8f, 7f); p.lineTo(4f, 11f); p.lineTo(8f, 15f); c.drawPath(p, stroke)
                p.reset(); p.moveTo(4.5f, 11f); p.lineTo(14f, 11f)
                p.cubicTo(17.8f, 11f, 19f, 13.2f, 19f, 16f)
                p.cubicTo(19f, 18.8f, 17.8f, 21f, 14f, 21f); p.lineTo(12f, 21f); c.drawPath(p, stroke)
            }
            "redo" -> {
                p.reset(); p.moveTo(16f, 7f); p.lineTo(20f, 11f); p.lineTo(16f, 15f); c.drawPath(p, stroke)
                p.reset(); p.moveTo(19.5f, 11f); p.lineTo(10f, 11f)
                p.cubicTo(6.2f, 11f, 5f, 13.2f, 5f, 16f)
                p.cubicTo(5f, 18.8f, 6.2f, 21f, 10f, 21f); p.lineTo(12f, 21f); c.drawPath(p, stroke)
            }
            "eye" -> {
                p.reset(); p.moveTo(2.5f, 12f)
                p.cubicTo(6f, 5.8f, 18f, 5.8f, 21.5f, 12f)
                p.cubicTo(18f, 18.2f, 6f, 18.2f, 2.5f, 12f); c.drawPath(p, stroke)
                circle(c, 12f, 12f, 2.8f)
            }
            "eyeOff" -> {
                line(c, 4f, 4f, 20f, 20f)
                p.reset(); p.moveTo(9.9f, 5.9f); p.cubicTo(10.6f, 5.7f, 11.3f, 5.5f, 12f, 5.5f)
                p.cubicTo(18f, 5.5f, 21.5f, 12f, 21.5f, 12f)
                p.cubicTo(20.6f, 13.4f, 19.4f, 14.8f, 18.1f, 15.8f); c.drawPath(p, stroke)
                p.reset(); p.moveTo(6.1f, 7.8f); p.cubicTo(4f, 9f, 3.1f, 10.5f, 2.5f, 12f)
                p.cubicTo(6f, 18.5f, 18f, 18.5f, 21f, 13f); c.drawPath(p, stroke)
            }
            "more" -> { dot(c, 5.5f, 12f, 1.7f); dot(c, 12f, 12f, 1.7f); dot(c, 18.5f, 12f, 1.7f) }
            "layers" -> {
                p.reset(); p.moveTo(12f, 3.5f); p.lineTo(21f, 8.2f); p.lineTo(12f, 12.9f); p.lineTo(3f, 8.2f); p.close(); c.drawPath(p, stroke)
                p.reset(); p.moveTo(3.5f, 12.4f); p.lineTo(12f, 16.8f); p.lineTo(20.5f, 12.4f); c.drawPath(p, stroke)
                p.reset(); p.moveTo(3.5f, 16.3f); p.lineTo(12f, 20.7f); p.lineTo(20.5f, 16.3f); c.drawPath(p, stroke)
            }
            "adjust" -> {
                line(c, 4f, 7f, 13f, 7f); line(c, 17f, 7f, 20f, 7f)
                line(c, 4f, 12f, 7f, 12f); line(c, 11f, 12f, 20f, 12f)
                line(c, 4f, 17f, 15f, 17f); line(c, 19f, 17f, 20f, 17f)
                circle(c, 15f, 7f, 2f); circle(c, 9f, 12f, 2f); circle(c, 17f, 17f, 2f)
            }
            "effects" -> {
                p.reset(); p.moveTo(12f, 3.5f)
                p.cubicTo(12.8f, 8.1f, 14.9f, 10.2f, 19.5f, 11f)
                p.cubicTo(14.9f, 11.8f, 12.8f, 13.9f, 12f, 18.5f)
                p.cubicTo(11.2f, 13.9f, 9.1f, 11.8f, 4.5f, 11f)
                p.cubicTo(9.1f, 10.2f, 11.2f, 8.1f, 12f, 3.5f); p.close(); c.drawPath(p, stroke)
                p.reset(); p.moveTo(19f, 16.5f)
                p.cubicTo(19.3f, 18.1f, 20f, 18.8f, 21.6f, 19.1f)
                p.cubicTo(20f, 19.4f, 19.3f, 20.1f, 19f, 21.7f)
                p.cubicTo(18.7f, 20.1f, 18f, 19.4f, 16.4f, 19.1f)
                p.cubicTo(18f, 18.8f, 18.7f, 18.1f, 19f, 16.5f); p.close(); c.drawPath(p, stroke)
            }
            "text" -> {
                p.reset(); p.moveTo(5f, 6.5f); p.lineTo(5f, 5f); p.lineTo(19f, 5f); p.lineTo(19f, 6.5f); c.drawPath(p, stroke)
                line(c, 12f, 5f, 12f, 19f); line(c, 9f, 19f, 15f, 19f)
            }
            "check" -> { p.reset(); p.moveTo(5f, 12.5f); p.lineTo(9.4f, 16.9f); p.lineTo(19f, 7.4f); c.drawPath(p, stroke) }
            "plus" -> { line(c, 12f, 5f, 12f, 19f); line(c, 5f, 12f, 19f, 12f) }
            "minus" -> line(c, 5f, 12f, 19f, 12f)
            "folder" -> {
                p.reset(); p.moveTo(3f, 7.5f); p.lineTo(3f, 6.2f)
                p.quadTo(3f, 4.8f, 4.5f, 4.8f); p.lineTo(8.7f, 4.8f); p.lineTo(10.7f, 7.2f)
                p.lineTo(18.5f, 7.2f); p.quadTo(20f, 7.2f, 20f, 8.8f); p.lineTo(20f, 17.5f)
                p.quadTo(20f, 19f, 18.5f, 19f); p.lineTo(5f, 19f); p.quadTo(3.5f, 19f, 3.5f, 17.5f); p.close()
                c.drawPath(p, stroke)
            }
            "folderFill" -> {
                p.reset(); p.moveTo(3f, 7.5f); p.lineTo(3f, 6.2f)
                p.quadTo(3f, 4.8f, 4.5f, 4.8f); p.lineTo(8.7f, 4.8f); p.lineTo(10.7f, 7.2f)
                p.lineTo(18.5f, 7.2f); p.quadTo(20f, 7.2f, 20f, 8.8f); p.lineTo(20f, 17.5f)
                p.quadTo(20f, 19f, 18.5f, 19f); p.lineTo(5f, 19f); p.quadTo(3.5f, 19f, 3.5f, 17.5f); p.close()
                c.drawPath(p, fill)
            }
            "twist" -> {
                p.reset(); p.moveTo(7f, 9f); p.lineTo(12f, 15f); p.lineTo(17f, 9f); p.close()
                c.drawPath(p, fill)
            }
            "grip" -> {
                for (y in listOf(6f, 12f, 18f)) { dot(c, 9f, y, 1.5f); dot(c, 15f, y, 1.5f) }
            }
            "download" -> {
                line(c, 12f, 4f, 12f, 15f)
                p.reset(); p.moveTo(7.5f, 10.5f); p.lineTo(12f, 15f); p.lineTo(16.5f, 10.5f); c.drawPath(p, stroke)
                p.reset(); p.moveTo(5f, 19f); p.lineTo(19f, 19f); c.drawPath(p, stroke)
            }
            "lock" -> {
                val r = RectF(5.5f, 10.5f, 18.5f, 19.5f)
                c.drawRoundRect(r, 2.4f, 2.4f, stroke)
                p.reset(); p.moveTo(8.5f, 10.5f); p.lineTo(8.5f, 8f)
                p.cubicTo(8.5f, 5.5f, 10f, 4.5f, 12f, 4.5f)
                p.cubicTo(14f, 4.5f, 15.5f, 5.5f, 15.5f, 8f); p.lineTo(15.5f, 10.5f); c.drawPath(p, stroke)
            }
            "swap" -> {
                line(c, 4f, 8f, 18f, 8f)
                p.reset(); p.moveTo(15f, 5f); p.lineTo(18f, 8f); p.lineTo(15f, 11f); c.drawPath(p, stroke)
                line(c, 20f, 16f, 6f, 16f)
                p.reset(); p.moveTo(9f, 13f); p.lineTo(6f, 16f); p.lineTo(9f, 19f); c.drawPath(p, stroke)
            }
            "crown" -> {
                p.reset(); p.moveTo(4f, 18f); p.lineTo(5.5f, 8f); p.lineTo(9.5f, 12f); p.lineTo(12f, 6f)
                p.lineTo(14.5f, 12f); p.lineTo(18.5f, 8f); p.lineTo(20f, 18f); p.close(); c.drawPath(p, fill)
            }
            "chevron" -> { p.reset(); p.moveTo(9f, 6f); p.lineTo(15f, 12f); p.lineTo(9f, 18f); c.drawPath(p, stroke) }
            "down" -> { p.reset(); p.moveTo(6f, 9f); p.lineTo(12f, 15f); p.lineTo(18f, 9f); c.drawPath(p, stroke) }
            "blend" -> { circle(c, 9f, 12f, 6f); circle(c, 15f, 12f, 6f) }
            "occl" -> {
                p.reset(); p.moveTo(4f, 15f); p.lineTo(4f, 9f); p.lineTo(12f, 5f); p.lineTo(20f, 9f)
                p.lineTo(20f, 15f); p.lineTo(12f, 19f); p.close(); c.drawPath(p, stroke)
                p.reset(); p.moveTo(4f, 9f); p.lineTo(12f, 13f); p.lineTo(20f, 9f); c.drawPath(p, stroke)
                line(c, 12f, 13f, 12f, 19f)
            }
            "depth" -> {
                p.reset(); p.moveTo(3f, 8f); p.lineTo(4.5f, 20f); p.lineTo(19.5f, 20f); p.lineTo(21f, 8f); c.drawPath(p, stroke)
                p.reset(); p.moveTo(8f, 8f); p.lineTo(8f, 6f)
                p.cubicTo(8f, 3.5f, 10f, 2.5f, 12f, 2.5f); p.cubicTo(14f, 2.5f, 16f, 3.5f, 16f, 6f); p.lineTo(16f, 8f); c.drawPath(p, stroke)
                line(c, 12f, 12f, 12f, 16f); line(c, 10f, 14f, 14f, 14f)
            }
            "black" -> {
                circle(c, 12f, 12f, 8.5f); line(c, 12f, 3.5f, 12f, 20.5f)
                p.reset(); p.moveTo(12f, 3.5f); p.arcTo(RectF(3.5f, 3.5f, 20.5f, 20.5f), -90f, 180f, true); p.close(); c.drawPath(p, fill)
            }
            "fit" -> {
                p.reset(); p.moveTo(4f, 19f); p.lineTo(13f, 4.5f); p.lineTo(20f, 19f); p.close(); c.drawPath(p, stroke)
                line(c, 10f, 4.5f, 16f, 19f); line(c, 12f, 10f, 17f, 10f)
            }
            "image" -> {
                val r = RectF(3.5f, 4.5f, 20.5f, 19.5f)
                c.drawRoundRect(r, 3f, 3f, stroke)
                circle(c, 8.5f, 9.5f, 1.5f, true)
                p.reset(); p.moveTo(4f, 17f); p.lineTo(9.5f, 12.5f); p.lineTo(13.5f, 16f); p.lineTo(16.5f, 13f); p.lineTo(20f, 16.5f); c.drawPath(p, stroke)
            }
            "shape" -> {
                p.reset(); p.moveTo(6f, 5f); p.lineTo(18f, 5f); p.quadTo(20f, 5f, 20f, 7f); p.lineTo(20f, 17f)
                p.quadTo(20f, 19f, 18f, 19f); p.lineTo(6f, 19f); p.quadTo(4f, 19f, 4f, 17f); p.lineTo(4f, 7f); p.quadTo(4f, 5f, 6f, 5f); p.close(); c.drawPath(p, stroke)
            }
            "sticker" -> {
                p.reset(); p.moveTo(4f, 7f); p.quadTo(4f, 4.5f, 6.5f, 4.5f); p.lineTo(17.5f, 4.5f)
                p.quadTo(20f, 4.5f, 20f, 7f); p.lineTo(20f, 17f); p.quadTo(20f, 19.5f, 17.5f, 19.5f)
                p.lineTo(6.5f, 19.5f); p.quadTo(4f, 19.5f, 4f, 17f); p.close(); c.drawPath(p, stroke)
                line(c, 8f, 10f, 16f, 10f); line(c, 8f, 14f, 13f, 14f)
            }
            "trash" -> {
                line(c, 4f, 7f, 20f, 7f); line(c, 9f, 7f, 9f, 4.5f); line(c, 15f, 7f, 15f, 4.5f)
                line(c, 9f, 4.5f, 15f, 4.5f)
                p.reset(); p.moveTo(6f, 7f); p.lineTo(7f, 19.5f); p.lineTo(17f, 19.5f); p.lineTo(18f, 7f); c.drawPath(p, stroke)
                line(c, 10f, 10.5f, 10f, 16f); line(c, 14f, 10.5f, 14f, 16f)
            }
            "dup" -> {
                c.drawRoundRect(RectF(8f, 8f, 20f, 20f), 2.5f, 2.5f, stroke)
                p.reset(); p.moveTo(16f, 5.5f); p.lineTo(6.5f, 5.5f); p.quadTo(4.5f, 5.5f, 4.5f, 7.5f)
                p.lineTo(4.5f, 16f); c.drawPath(p, stroke)
            }
            "reset" -> {
                p.reset(); p.moveTo(20f, 12f); p.cubicTo(20f, 7.6f, 16.4f, 4f, 12f, 4f)
                p.cubicTo(7.6f, 4f, 4f, 7.6f, 4f, 12f); p.cubicTo(4f, 16.4f, 7.6f, 20f, 12f, 20f)
                p.cubicTo(15.1f, 20f, 17.8f, 18.3f, 19.1f, 15.7f); c.drawPath(p, stroke)
                p.reset(); p.moveTo(20f, 4f); p.lineTo(20f, 8f); p.lineTo(16f, 8f); c.drawPath(p, stroke)
            }
            "arrowLeft" -> { p.reset(); p.moveTo(15f, 5f); p.lineTo(8f, 12f); p.lineTo(15f, 19f); c.drawPath(p, stroke) }
            "info" -> {
                circle(c, 12f, 12f, 8.5f)
                line(c, 12f, 11f, 12f, 16.5f)
                dot(c, 12f, 7.6f, 1.1f)
            }
            "user" -> {
                circle(c, 12f, 8f, 3.6f)
                p.reset(); p.moveTo(4.5f, 20f); p.cubicTo(4.5f, 15.2f, 18f, 15.2f, 19.5f, 20f); c.drawPath(p, stroke)
            }
            "newProject" -> {
                c.drawRoundRect(RectF(3.5f, 3.5f, 20.5f, 20.5f), 3f, 3f, stroke)
                line(c, 12f, 8f, 12f, 16f); line(c, 8f, 12f, 16f, 12f)
            }
            "compare" -> {
                circle(c, 12f, 12f, 8.5f); line(c, 12f, 3.5f, 12f, 20.5f)
                p.reset(); p.moveTo(12f, 3.5f); p.arcTo(RectF(3.5f, 3.5f, 20.5f, 20.5f), -90f, 180f, true); p.close(); c.drawPath(p, fill)
            }
            "checkCircle" -> {
                circle(c, 12f, 12f, 8.5f)
                p.reset(); p.moveTo(8f, 12.2f); p.lineTo(11f, 15.2f); p.lineTo(16.2f, 9.2f); c.drawPath(p, stroke)
            }
            "star" -> {
                p.reset(); p.moveTo(12f, 3.5f); p.lineTo(14.8f, 9.2f); p.lineTo(21f, 10.1f); p.lineTo(16.5f, 14.5f)
                p.lineTo(17.6f, 20.7f); p.lineTo(12f, 17.7f); p.lineTo(6.4f, 20.7f); p.lineTo(7.5f, 14.5f)
                p.lineTo(3f, 10.1f); p.lineTo(9.2f, 9.2f); p.close(); c.drawPath(p, fill)
            }
            else -> { circle(c, 12f, 12f, 7f) }
        }
    }
}

fun Context.icon(kind: String, tint: Int = UI.TXT, strokeDp: Float = 1.8f): IconView =
    IconView(this, kind, tint, strokeDp)

/** 圆角图标按钮。 */
fun Context.iconButton(kind: String, sizeDp: Float = 36f, tint: Int = 0xFFDDE5F0.toInt(), strokeDp: Float = 1.8f, onClick: () -> Unit): IconView {
    val v = IconView(this, kind, tint, strokeDp, insetDp = sizeDp * 0.2f)
    v.layoutParams = ViewGroup.LayoutParams(dp(sizeDp), dp(sizeDp))
    v.isClickable = true
    v.isFocusable = true
    v.setOnClickListener { onClick() }
    return v
}

/** 自定义开关（38×22dp，对应原型 .switch）。 */
class SwitchView(context: Context, checked: Boolean = false, var onChange: ((Boolean) -> Unit)? = null) : View(context) {
    var checked: Boolean = checked
        set(v) { field = v; invalidate() }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = context.dpF(1f); color = 0x14FFFFFF
    }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }

    init {
        isClickable = true
        isFocusable = true
        layoutParams = ViewGroup.LayoutParams(context.dp(38f), context.dp(22f))
        setOnClickListener {
            this@SwitchView.checked = !this@SwitchView.checked
            onChange?.invoke(this@SwitchView.checked)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(context.dp(38f), context.dp(22f))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val r = h / 2f
        track.color = if (checked) 0xE631A8FF.toInt() else 0x1CFFFFFF
        canvas.drawRoundRect(RectF(0f, 0f, w, h), r, r, track)
        canvas.drawRoundRect(RectF(0.5f, 0.5f, w - 0.5f, h - 0.5f), r, r, stroke)
        val tr = h * 0.36f
        val tx = if (checked) w - h / 2f else h / 2f
        thumb.setShadowLayer(context.dpF(2f), 0f, context.dpF(1f), 0x88000000.toInt())
        canvas.drawCircle(tx, h / 2f, tr, thumb)
        thumb.clearShadowLayer()
    }
}

/** 参数行：图标 + 标签 + 滑杆 + 数值（点数值复位）。 */
class SliderRow(
    context: Context,
    label: String,
    val minV: Int,
    val maxV: Int,
    value: Int,
    val fmt: (Int) -> String,
    var onChange: ((Int) -> Unit)? = null,
    var onStart: (() -> Unit)? = null,
    var onEnd: (() -> Unit)? = null,
    var onReset: (() -> Unit)? = null,
    icon: String? = null,
    labelWidthDp: Float = 62f,
) : LinearLayout(context) {
    private val valueTv: TextView
    private val seek: SeekBar
    var value: Int = value
        private set

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(34f)
        if (icon != null) {
            val iv = IconView(context, icon, 0xFF71809A.toInt(), 1.7f)
            addView(iv, LayoutParams(context.dp(18f), context.dp(18f)).apply { rightMargin = context.dp(6f) })
        }
        val lab = context.tv(label, 12f, 0xFF9AA4B6.toInt())
        addView(lab, LayoutParams(context.dp(labelWidthDp), ViewGroup.LayoutParams.WRAP_CONTENT))
        seek = SeekBar(context).apply {
            this.max = maxV - minV
            progress = (value - minV).coerceIn(0, maxV - minV)
            progressTintList = android.content.res.ColorStateList.valueOf(UI.ACCENT)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x26FFFFFF)
            thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            splitTrack = false
            // 左右留出拇指半径，避免 0% / 100% 两端的圆形滑块被裁掉一半
            setPadding(context.dp(12f), 0, context.dp(12f), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    this@SliderRow.value = (minV + p).coerceIn(minV, maxV)
                    valueTv.text = fmt(this@SliderRow.value)
                    onChange?.invoke(this@SliderRow.value)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { onStart?.invoke() }
                override fun onStopTrackingTouch(sb: SeekBar?) { onEnd?.invoke() }
            })
        }
        addView(seek, LayoutParams(0, context.dp(32f), 1f))
        valueTv = context.tv(fmt(value), 11.5f, 0xFFEDF2F9.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { onReset?.invoke() }
        }
        addView(valueTv, LayoutParams(context.dp(46f), LayoutParams.WRAP_CONTENT).apply { leftMargin = context.dp(4f) })
    }

    /** 外部同步（拖动元素时刷新滑杆，不再触发回调）。 */
    fun setValue(v: Int) {
        val c = v.coerceIn(minV, maxV)
        value = c
        seek.progress = c - minV
        valueTv.text = fmt(c)
    }
}

/** 分段选择控件（.seg）。 */
class SegmentedView(
    context: Context,
    options: List<Pair<String, String>>,
    var selected: String,
    var onSelect: ((String) -> Unit)? = null,
    private val compact: Boolean = false,
) : LinearLayout(context) {
    private val buttons = LinkedHashMap<String, TextView>()
    private val opts = options

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(2f), context.dp(2f), context.dp(2f), context.dp(2f))
        background = roundBg(0x0DFFFFFF, 0x12FFFFFF, 1f, 10f, context)
        for ((valKey, title) in options) {
            val tv = context.tv(title, if (compact) 10.5f else 11.5f, UI.DIM).apply {
                gravity = Gravity.CENTER
                setPadding(context.dp(if (compact) 7f else 10f), context.dp(4f), context.dp(if (compact) 7f else 10f), context.dp(4f))
                isClickable = true
                setOnClickListener {
                    if (selected != valKey) {
                        selected = valKey
                        paint()
                        onSelect?.invoke(valKey)
                    }
                }
            }
            buttons[valKey] = tv
            addView(tv)
        }
        paint()
    }

    fun select(v: String, notify: Boolean = false) {
        if (selected == v) return
        selected = v; paint()
        if (notify) onSelect?.invoke(v)
    }

    private fun paint() {
        for ((k, tv) in buttons) {
            val on = k == selected
            tv.setTextColor(if (on) 0xFFA9DCFF.toInt() else UI.DIM)
            tv.background = if (on) roundBg(0x3331A8FF, 0x6131A8FF, 1f, 7f, context) else null
            tv.setTypeface(tv.typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }
}

fun Context.segmented(options: List<Pair<String, String>>, selected: String, compact: Boolean = false, onSelect: (String) -> Unit): SegmentedView =
    SegmentedView(this, options, selected, onSelect, compact)

/** 列表行右侧的值胶囊。 */
fun Context.valueChip(text: String, color: Int = 0xFF9BD8FF.toInt()): TextView =
    tv(text, 11f, color, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(9f), dp(3f), dp(9f), dp(3f))
        background = roundBg(0x1A31A8FF, 0x3831A8FF, 1f, 8f, this@valueChip)
    }

fun Context.miniButton(text: String, onClick: () -> Unit): TextView =
    tv(text, 10.5f, 0xFFDDE6F2.toInt(), bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
        background = roundBg(0x1AFFFFFF, 0x1FFFFFFF, 1f, 9f, this@miniButton)
        isClickable = true
        setOnClickListener { onClick() }
    }

fun Context.primaryButton(text: String, onClick: () -> Unit): TextView =
    tv(text, 12.5f, UI.ACCENT_INK, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
        background = gradientBg(intArrayOf(0xFF54BCFF.toInt(), 0xFF2593EC.toInt()), 11f, this@primaryButton)
        isClickable = true
        setOnClickListener { onClick() }
    }

fun Context.ghostButton(text: String, onClick: () -> Unit): TextView =
    tv(text, 12f, 0xFFDCE4F0.toInt()).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
        background = roundBg(Color.TRANSPARENT, 0x1FFFFFFF, 1f, 11f, this@ghostButton)
        isClickable = true
        setOnClickListener { onClick() }
    }

/** 文本对（主标题 + 副标题）。 */
fun Context.titleSub(title: String, sub: String, titleSize: Float = 14f, subSize: Float = 10.5f): LinearLayout {
    val box = vBox()
    box.addView(tv(title, titleSize, UI.TXT, bold = true))
    box.addView(tv(sub, subSize, 0xFF6E7789.toInt()), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
    return box
}

/** 带圆角底色的小块（用于行图标/缩略图）。 */
fun Context.iconBadge(kind: String, bg: Int = 0x1F31A8FF, tint: Int = 0xFF9BD8FF.toInt(), sizeDp: Float = 26f): FrameLayout {
    val box = FrameLayout(this)
    box.background = roundBg(bg, null, 0f, 9f, this)
    val iv = IconView(this, kind, tint, 1.7f)
    box.addView(iv, FrameLayout.LayoutParams(dp(sizeDp * 0.62f), dp(sizeDp * 0.62f), Gravity.CENTER))
    box.layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    return box
}


/** 有最大高度限制的 ScrollView（底部弹窗内滚动区，避免把浮层撑得过高）。 */
class MaxScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
    init {
        isFillViewport = false
        overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        isVerticalScrollBarEnabled = true
        scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val hs = MeasureSpec.makeMeasureSpec(maxHeightPx.coerceAtLeast(1), MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, hs)
    }
}
