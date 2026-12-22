package com.wancai.decal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 文字贴花样式：用户写文字，可设字号/粗体、填充（单色或渐变）、
 * 文字描边（无 / 单色 / 渐变，带宽度）。iOS 的 TextDecalStyle 字段同义。
 */
class TextDecalStyle(
    var text: String = "贴花",
    var fontSize: Float = 110f,
    var bold: Boolean = true,
    var fillMode: Int = FILL_GRADIENT,
    var fillColor: Int = 0xFFFFD166.toInt(),
    var fillColor2: Int = 0xFFFF5E7E.toInt(),
    var fillAngle: Float = 90f,
    var strokeMode: Int = STROKE_SOLID,
    var strokeColor: Int = 0xFFFFFFFF.toInt(),
    var strokeColor2: Int = 0xFF7BEAFF.toInt(),
    var strokeAngle: Float = 90f,
    var strokeWidth: Float = 6f,
) {
    fun copy(): TextDecalStyle = TextDecalStyle(
        text, fontSize, bold, fillMode, fillColor, fillColor2, fillAngle,
        strokeMode, strokeColor, strokeColor2, strokeAngle, strokeWidth,
    )

    companion object {
        const val FILL_SOLID = 0
        const val FILL_GRADIENT = 1
        const val STROKE_NONE = 0
        const val STROKE_SOLID = 1
        const val STROKE_GRADIENT = 2
    }
}

/**
 * 文字 → 透明底贴花位图（上到下 ARGB）。
 * 渲染顺序：先按「中心描边 ×2 宽度」画描边，再把填充盖在上面 → 可见外描边 ≈ strokeWidth。
 * 渐变方向：0° 左→右，90° 上→下；按整块文字的外接框铺渐变（不是每行各自渐变）。
 * 画布按 2 倍分辨率渲染（缩小后仍清晰），超长文字自动缩字号/换行避免超纹理上限。
 */
object TextDecal {
    private const val PAD_LOGICAL = 16f
    private const val MAX_W_FULL = 1800f
    private const val MAX_H_FULL = 3000f
    private const val MAX_W_PREVIEW = 900f
    private const val MAX_H_PREVIEW = 640f

    private class Layout(
        val lines: List<String>,
        val textSize: Float,
        val typeface: Typeface,
        val fm: Paint.FontMetrics,
        val lineH: Float,
        val contentW: Float,
        val contentH: Float,
        val pad: Float,
        val w: Int,
        val h: Int,
    )

    fun render(style: TextDecalStyle, preview: Boolean = false): Bitmap? {
        val text = style.text.trim()
        if (text.isEmpty()) return null
        val scale = if (preview) 1.0f else 2.0f
        val maxW = if (preview) MAX_W_PREVIEW else MAX_W_FULL
        val maxH = if (preview) MAX_H_PREVIEW else MAX_H_FULL
        val typeface = Typeface.create(
            Typeface.DEFAULT,
            if (style.bold) Typeface.BOLD else Typeface.NORMAL,
        )
        val strokePx = if (style.strokeMode == TextDecalStyle.STROKE_NONE) 0f
        else style.strokeWidth.coerceIn(0f, 30f) * scale
        val pad = PAD_LOGICAL * scale + strokePx
        val maxContentW = max(1f, maxW - 2f * pad)

        var fontPx = style.fontSize.coerceIn(24f, 240f) * scale
        var lay: Layout? = null
        for (attempt in 0 until 7) {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = fontPx
                this.typeface = typeface
            }
            val lines = wrapLines(text, paint, maxContentW)
            val fm = paint.fontMetrics
            val lineH = max(1f, fm.descent - fm.ascent)
            var maxLineW = 1f
            for (line in lines) maxLineW = max(maxLineW, paint.measureText(line))
            maxLineW = minOf(maxLineW, maxContentW)
            val contentW = ceil(maxLineW)
            val contentH = ceil(lineH * lines.size)
            val w = ceil(contentW + 2f * pad).toInt().coerceAtLeast(1)
            val h = ceil(contentH + 2f * pad).toInt().coerceAtLeast(1)
            lay = Layout(lines, fontPx, typeface, fm, lineH, contentW, contentH, pad, w, h)
            if (h <= maxH.toInt() && w <= maxW.toInt() + 2) break
            fontPx *= 0.82f
        }
        val l = lay ?: return null
        if (l.w <= 0 || l.h <= 0 || l.w > 4096 || l.h > 4096) return null

        val bmp = Bitmap.createBitmap(l.w, l.h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val content = RectF(l.pad, l.pad, l.pad + l.contentW, l.pad + l.contentH)
        val base = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = l.textSize
            this.typeface = l.typeface
        }
        val strokePaint = if (strokePx > 0.05f) {
            Paint(base).apply {
                this.style = Paint.Style.STROKE
                strokeWidth = strokePx * 2f
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                if (style.strokeMode == TextDecalStyle.STROKE_GRADIENT) {
                    shader = gradient(content, style.strokeColor, style.strokeColor2, style.strokeAngle)
                } else {
                    color = style.strokeColor
                }
            }
        } else null
        val fillPaint = Paint(base).apply {
            this.style = Paint.Style.FILL
            if (style.fillMode == TextDecalStyle.FILL_GRADIENT) {
                shader = gradient(content, style.fillColor, style.fillColor2, style.fillAngle)
            } else {
                color = style.fillColor
            }
        }

        val firstBaseline = l.pad - l.fm.ascent
        // 先全部描边，再全部填充：多行行距很紧时上一行的填充不会被下一行描边压住
        if (strokePaint != null) {
            for ((i, line) in l.lines.withIndex()) {
                if (line.isNotEmpty()) {
                    canvas.drawText(line, l.pad, firstBaseline + i * l.lineH, strokePaint)
                }
            }
        }
        for ((i, line) in l.lines.withIndex()) {
            if (line.isNotEmpty()) {
                canvas.drawText(line, l.pad, firstBaseline + i * l.lineH, fillPaint)
            }
        }
        return bmp
    }

    private fun wrapLines(text: String, paint: Paint, maxW: Float): List<String> {
        val out = ArrayList<String>()
        for (para in text.split('\n')) {
            if (para.isEmpty()) {
                out.add("")
                continue
            }
            var rest = para
            while (rest.isNotEmpty()) {
                var n = paint.breakText(rest, true, maxW, null)
                if (n <= 0) n = 1
                if (n < rest.length && rest[n - 1].isHighSurrogate()) n -= 1
                if (n <= 0) n = 1
                out.add(rest.substring(0, n))
                rest = rest.substring(n)
            }
        }
        if (out.isEmpty()) out.add(text)
        return out
    }

    private fun gradient(rect: RectF, c1: Int, c2: Int, angleDeg: Float): LinearGradient {
        val a = Math.toRadians(angleDeg.toDouble())
        val dx = cos(a).toFloat()
        val dy = sin(a).toFloat()
        var ext = abs(rect.width() * dx) + abs(rect.height() * dy)
        if (ext < 1e-3f) ext = 1f
        val cx = rect.centerX()
        val cy = rect.centerY()
        val hx = dx * ext * 0.5f
        val hy = dy * ext * 0.5f
        return LinearGradient(
            cx - hx, cy - hy, cx + hx, cy + hy,
            intArrayOf(c1, c2), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
    }
}
