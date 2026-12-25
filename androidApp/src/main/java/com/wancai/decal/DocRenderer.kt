package com.wancai.decal

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.wancai.decal.shared.Bg
import com.wancai.decal.shared.BgKind
import com.wancai.decal.shared.DecalDoc
import com.wancai.decal.shared.Layer
import com.wancai.decal.shared.LayerKind
import com.wancai.decal.shared.SurfaceLut
import com.wancai.decal.shared.TextSpec
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** 图片资源提供者：由控制器实现（按图层取位图 / 照片 / 去黑状态 / 曲面贴合 LUT）。 */
interface LayerAssets {
    fun photoBitmap(): Bitmap?
    fun bitmapFor(layer: Layer): Bitmap?
    /** 曲面贴合 LUT（人体/人脸/衣物）：非空时走网格分片绘制，让贴花随表面卷曲。 */
    fun surfaceLut(layer: Layer): SurfaceLut? = null
    /** LUT 上的取样子矩形 [u0,v0,u1,v1]（0..1）：等比适配后只取贴合框中间一块时用；null = 整张 LUT。 */
    fun surfaceRect(layer: Layer): FloatArray? = null
    /** 高分辨率轮廓掩码（alpha 通道，目标空间铺满图层框）：衣物贴合时替代 LUT 网格的粗 occ；null = 用 LUT 自带 occ。 */
    fun surfaceOcc(layer: Layer): Bitmap? = null
    /** 乘性光照图（光照 × 布纹 × 布色温，白=1 不变）：用 MODULATE 叠到贴花，alpha 不受影响。 */
    fun surfaceModulate(layer: Layer): Bitmap? = null
    /** 是否柔化贴花自带的深色描边（不改原文件，只在贴合渲染时用处理过的副本）。 */
    fun softOutline(layer: Layer): Boolean = false
    /** 文字是否正在输入中（输入时按普通平面显示，避免边打字边扭曲；导出恒为 false）。 */
    fun isTextEditing(layer: Layer): Boolean = false
    /** 高光图（底布色温 alpha，SCREEN）；null = 不做。 */
    fun surfaceHighlight(layer: Layer): Bitmap? = null
}

/**
 * 文档 → Canvas 的统一绘制（预览与导出共用同一套绘制，保证所见即所得）。
 * 图层四角按 4 点透视矩阵映射到目标画布矩形；背景支持场景照片 / 单色 / 透明棋盘格。
 */
object DocRenderer {

    private val photoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun blendModeOf(i: Int): BlendMode = when (i.coerceIn(0, 26)) {
        2 -> BlendMode.DARKEN
        3, 5 -> BlendMode.MULTIPLY
        4 -> BlendMode.COLOR_BURN
        7, 11 -> BlendMode.LIGHTEN
        8, 10, 22 -> BlendMode.SCREEN
        9 -> BlendMode.COLOR_DODGE
        12, 16 -> BlendMode.OVERLAY
        13 -> BlendMode.SOFT_LIGHT
        14, 15, 17, 18 -> BlendMode.HARD_LIGHT
        19, 21 -> BlendMode.DIFFERENCE
        20 -> BlendMode.EXCLUSION
        23 -> BlendMode.HUE
        24 -> BlendMode.SATURATION
        25 -> BlendMode.COLOR
        26 -> BlendMode.LUMINOSITY
        else -> BlendMode.SRC_OVER
    }

    /** 让位图按 cover 方式铺满目标矩形（居中裁切）。 */
    fun drawPhotoCover(canvas: Canvas, rect: RectF, bmp: Bitmap, paint: Paint = photoPaint) {
        val bw = bmp.width.toFloat(); val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f || rect.width() <= 0f || rect.height() <= 0f) return
        val scale = maxOf(rect.width() / bw, rect.height() / bh)
        val sw = rect.width() / scale
        val sh = rect.height() / scale
        val sx = (bw - sw) / 2f
        val sy = (bh - sh) / 2f
        val src = Rect((sx).toInt(), (sy).toInt(), (sx + sw).toInt().coerceAtLeast((sx).toInt() + 1), (sy + sh).toInt().coerceAtLeast((sy).toInt() + 1))
        canvas.drawBitmap(bmp, src, rect, paint)
    }

    /** 预览：深色工作区 + 画布背景（照片 / 单色 / 透明棋盘格 / 透明外框）。 */
    fun drawPreviewBackdrop(
        canvas: Canvas, rect: RectF, bg: Bg?, assets: LayerAssets,
        grayscale: Boolean = false, grid: Boolean = false, density: Float = 1f,
    ) {
        // 工作区底
        canvas.drawColor(0xFF0A0C11.toInt())
        canvas.save()
        canvas.clipRect(rect)
        when {
            bg == null -> drawChecker(canvas, rect, density)
            bg.kind == BgKind.SOLID -> canvas.drawColor(bg.color.toInt())
            else -> {
                val bmp = assets.photoBitmap()
                if (bmp != null) {
                    val p = Paint(photoPaint)
                    if (grayscale) {
                        val cm = android.graphics.ColorMatrix()
                        cm.setSaturation(0.12f)
                        // 稍微提亮，贴近原型的深度预览灰度观感
                        val bright = android.graphics.ColorMatrix()
                        bright.setScale(1.06f, 1.06f, 1.06f, 1f)
                        cm.postConcat(bright)
                        p.colorFilter = android.graphics.ColorMatrixColorFilter(cm)
                    }
                    drawPhotoCover(canvas, rect, bmp, p)
                } else {
                    drawSceneFallback(canvas, rect)
                }
            }
        }
        canvas.restore()
        if (grid) drawGrid(canvas, rect, density)
        // 画布外框
        val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1f * density; color = 0x26FFFFFF
        }
        canvas.drawRect(rect, bp)
    }

    /** 导出：只画背景（solid / scene 照片），透明背景留空。 */
    fun drawExportBackdrop(canvas: Canvas, w: Int, h: Int, bg: Bg?, assets: LayerAssets, opaque: Boolean) {
        val rect = RectF(0f, 0f, w.toFloat(), h.toFloat())
        when {
            bg == null -> if (opaque) canvas.drawColor(Color.WHITE)
            bg.kind == BgKind.SOLID -> canvas.drawColor(bg.color.toInt())
            else -> {
                val bmp = assets.photoBitmap()
                if (bmp != null) drawPhotoCover(canvas, rect, bmp)
                else if (opaque) drawSceneFallback(canvas, rect)
                // PNG 且无照片：保留透明底
            }
        }
    }

    /**
     * 内置场景插画（无照片时的场景背景，对应原型 SVG：墙面 / 踢脚线 / 地面 / 窗光 / 墙画）。
     * 按 rect 等比铺满，保持与照片 cover 类似的观感。
     */
    fun drawSceneFallback(canvas: Canvas, rect: RectF) {
        val w = rect.width(); val h = rect.height()
        if (w <= 0f || h <= 0f) return
        // 以 393×520 的原型画幅为基准等比 cover
        val s = maxOf(w / 393f, h / 520f)
        val ox = rect.left + (w - 393f * s) / 2f
        val oy = rect.top + (h - 520f * s) / 2f
        canvas.save()
        canvas.clipRect(rect)
        canvas.translate(ox, oy)
        canvas.scale(s, s)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // 墙面
        p.shader = LinearGradient(0f, 0f, 393f, 520f, intArrayOf(0xFF3C4250.toInt(), 0xFF272C38.toInt(), 0xFF151820.toInt()), null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, 393f, 402f, p)
        p.shader = null
        // 右侧暗柱
        p.color = 0x8C0C0E14.toInt()
        canvas.drawRect(316f, 0f, 393f, 402f, p)
        p.color = 0x59000000
        canvas.drawRect(310f, 0f, 316f, 402f, p)
        // 踢脚线
        p.color = 0xBF0D0F14.toInt()
        canvas.drawRect(0f, 392f, 393f, 402f, p)
        // 地面
        p.shader = LinearGradient(0f, 402f, 0f, 520f, intArrayOf(0xFF2A2521.toInt(), 0xFF100F12.toInt()), null, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 402f, 393f, 520f, p)
        p.shader = null
        p.style = Paint.Style.STROKE; p.strokeWidth = 1f
        p.color = 0x0DFFFFFF
        canvas.drawLine(0f, 442f, 393f, 432f, p)
        canvas.drawLine(0f, 478f, 393f, 462f, p)
        p.style = Paint.Style.FILL
        // 窗光
        p.shader = RadialGradient(104f, 118f, 180f, intArrayOf(0x80FFE3B8.toInt(), 0x1FFFD9A8, 0x00FFD9A8.toInt()), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawOval(RectF(104f - 236f, 118f - 184f, 104f + 236f, 118f + 184f), p)
        p.shader = null
        // 斜射光束
        val beam = Path().apply { moveTo(42f, 0f); lineTo(150f, 0f); lineTo(246f, 402f); lineTo(92f, 402f); close() }
        p.color = 0x0EFFE2B8
        canvas.drawPath(beam, p)
        // 墙上小画框
        p.color = 0x801A1E27.toInt()
        canvas.drawRoundRect(RectF(48f, 92f, 122f, 188f), 2f, 2f, p)
        p.color = 0x80252B37.toInt()
        canvas.drawRect(56f, 100f, 114f, 180f, p)
        p.color = 0x8039404F.toInt()
        val pic = Path().apply {
            moveTo(56f, 162f); lineTo(78f, 132f); lineTo(96f, 152f); lineTo(108f, 138f); lineTo(114f, 180f); lineTo(56f, 180f); close()
        }
        canvas.drawPath(pic, p)
        // 底部柔和渐暗，让前景元素更突出
        p.shader = LinearGradient(0f, 300f, 0f, 520f, 0x00000000, 0x66000000, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 300f, 393f, 520f, p)
        p.shader = null
        // 暗角
        p.shader = RadialGradient(196.5f, 250f, 320f, intArrayOf(0x00000000, 0x3D000000), floatArrayOf(0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, 393f, 520f, p)
        p.shader = null
        canvas.restore()
    }

    private fun drawChecker(canvas: Canvas, rect: RectF, density: Float) {
        val cell = 10f * density
        val a = Paint().apply { color = 0xFF161922.toInt() }
        val b = Paint().apply { color = 0xFF1E232D.toInt() }
        canvas.drawRect(rect, a)
        var y = rect.top; var row = 0
        while (y < rect.bottom) {
            var x = rect.left; var col = 0
            while (x < rect.right) {
                if ((row + col) % 2 == 1) canvas.drawRect(x, y, min(x + cell, rect.right), min(y + cell, rect.bottom), b)
                x += cell; col++
            }
            y += cell; row++
        }
    }

    private fun drawGrid(canvas: Canvas, rect: RectF, density: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x14FFFFFF; strokeWidth = 1f }
        val step = 24f * density
        var x = rect.left + step
        while (x < rect.right) { canvas.drawLine(x, rect.top, x, rect.bottom, p); x += step }
        var y = rect.top + step
        while (y < rect.bottom) { canvas.drawLine(rect.left, y, rect.right, y, p); y += step }
    }

    /** 在 rect 内按图层顺序绘制所有可见元素。 */
    fun drawDoc(canvas: Canvas, doc: DecalDoc, projectW: Int, projectH: Int, rect: RectF, assets: LayerAssets, preview: Boolean) {
        if (projectW <= 0 || projectH <= 0) return
        val sx = rect.width() / projectW
        val sy = rect.height() / projectH
        canvas.save()
        canvas.clipRect(rect)
        for (l in doc.renderOrder()) {
            if (l.quad.size != 4) continue
            val bw = l.bw.toFloat().coerceAtLeast(1f)
            val bh = l.bh.toFloat().coerceAtLeast(1f)
            val src = floatArrayOf(0f, 0f, bw, 0f, bw, bh, 0f, bh)
            val dst = floatArrayOf(
                rect.left + l.quad[0].x.toFloat() * sx, rect.top + l.quad[0].y.toFloat() * sy,
                rect.left + l.quad[1].x.toFloat() * sx, rect.top + l.quad[1].y.toFloat() * sy,
                rect.left + l.quad[2].x.toFloat() * sx, rect.top + l.quad[2].y.toFloat() * sy,
                rect.left + l.quad[3].x.toFloat() * sx, rect.top + l.quad[3].y.toFloat() * sy,
            )
            val m = Matrix()
            if (!m.setPolyToPoly(src, 0, dst, 0, 4)) continue
            val lut = assets.surfaceLut(l)
            canvas.save()
            if (lut != null && (l.kind == LayerKind.IMAGE ||
                        (l.kind == LayerKind.TEXT && !assets.isTextEditing(l)))
            ) {
                canvas.concat(m)
                drawSurfaceLutLayer(canvas, l, bw, bh, lut, assets, preview)
            } else {
                canvas.concat(m)
                drawLayerLocal(canvas, l, bw, bh, assets, preview)
            }
            canvas.restore()
        }
        canvas.restore()
    }

    private fun applyBlend(p: Paint, layer: Layer) {
        p.blendMode = blendModeOf(layer.blend)
    }

    private fun drawLayerLocal(canvas: Canvas, l: Layer, bw: Float, bh: Float, assets: LayerAssets, preview: Boolean) {
        val corner = when (l.kind) {
            LayerKind.BADGE -> bh * 0.5f
            LayerKind.IMAGE -> min(bw, bh) * 0.06f
            LayerKind.SHAPE -> min(bw, bh) * 0.18f
            else -> min(bw, bh) * 0.19f
        }
        // 接触阴影（本地坐标 0..bw × 0..bh，向下偏移）
        if (l.contact > 0.0) {
            val a = (l.contact * 0.62).toFloat().coerceIn(0f, 1f)
            val sh = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb((a * 255).toInt(), 4, 6, 10); style = Paint.Style.FILL }
            val spread = bh * 0.06f + 3f
            val dy = bh * 0.07f
            canvas.drawRoundRect(RectF(-spread, -spread + dy, bw + spread, bh + spread + dy), corner + spread, corner + spread, sh)
            val sh2 = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb((a * 190).toInt(), 4, 6, 10); style = Paint.Style.FILL }
            canvas.drawRoundRect(RectF(0f, bh * 0.08f, bw, bh + bh * 0.08f), corner, corner, sh2)
        }

        canvas.save()

        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { applyBlend(this, l) }
        when (l.kind) {
            LayerKind.IMAGE -> drawImageLayer(canvas, l, bw, bh, corner, assets, bodyPaint)
            LayerKind.FOLDER -> {}
            LayerKind.TEXT -> drawTextLayer(canvas, l, bw, bh, bodyPaint)
            else -> {
                if (l.textApplied) {
                    drawTextLayer(canvas, l, bw, bh, bodyPaint)
                } else if (l.kind == LayerKind.STICKER && l.src != null && assets.bitmapFor(l) != null) {
                    drawImageLayer(canvas, l, bw, bh, corner, assets, bodyPaint)
                } else {
                    drawShapeArt(canvas, l, bw, bh, corner, bodyPaint)
                }
            }
        }
        canvas.restore()

        // 表面融合渐变（在元素之上，按 shade 决定压暗强度）
        if (l.shade < 0.999) {
            val k = (1.0 - l.shade).coerceIn(0.0, 1.0).toFloat() * 0.85f
            if (k > 0.005f) {
                val sh = Paint(Paint.ANTI_ALIAS_FLAG).apply { applyBlend(this, l) }
                val maxA = (k * 0.90f * 255).toInt().coerceIn(0, 255)
                sh.shader = LinearGradient(0f, 0f, bw, bh, intArrayOf(Color.argb(0, 5, 6, 10), Color.argb(maxA, 5, 6, 10)), null, Shader.TileMode.CLAMP)
                val p = Path()
                p.addRoundRect(RectF(0f, 0f, bw, bh), corner, corner, Path.Direction.CW)
                canvas.drawPath(p, sh)
            }
        }
    }

    // ---- 曲面贴合 LUT 网格分片（目标网格 → 查 LUT 得源四边形 → setPolyToPoly）----
    // 离线验证 test/mesh_tile_check.py：12×12 网格 MAE 2.24/255、p95 3.39/255（对 golden 人脸 LUT）。
    // occ / contact 用 LUT 原生分辨率的小位图在目标空间一次性合成，轮廓精度不受分片网格限制。
    private const val MESH_PREVIEW = 24
    private const val MESH_EXPORT = 32
    private var lutBitmaps: Pair<SurfaceLut, Pair<Bitmap, Bitmap>>? = null

    private fun sampleLut(lut: SurfaceLut, s: Float, t: Float): FloatArray {
        val gx = (s.coerceIn(0f, 1f) * (lut.cols - 1)).toDouble()
        val gy = (t.coerceIn(0f, 1f) * (lut.rows - 1)).toDouble()
        val x0 = gx.toInt().coerceIn(0, lut.cols - 1)
        val y0 = gy.toInt().coerceIn(0, lut.rows - 1)
        val x1 = (x0 + 1).coerceAtMost(lut.cols - 1)
        val y1 = (y0 + 1).coerceAtMost(lut.rows - 1)
        val fx = (gx - x0).toFloat()
        val fy = (gy - y0).toFloat()
        val out = FloatArray(4)
        for (ch in 0..3) {
            val a = lut.rgba[(y0 * lut.cols + x0) * 4 + ch] * (1 - fx) +
                lut.rgba[(y0 * lut.cols + x1) * 4 + ch] * fx
            val b = lut.rgba[(y1 * lut.cols + x0) * 4 + ch] * (1 - fx) +
                lut.rgba[(y1 * lut.cols + x1) * 4 + ch] * fx
            out[ch] = a * (1 - fy) + b * fy
        }
        return out
    }

    private fun lutBitmaps(lut: SurfaceLut): Pair<Bitmap, Bitmap> {
        lutBitmaps?.let { if (it.first === lut) return it.second }
        val occ = Bitmap.createBitmap(lut.cols, lut.rows, Bitmap.Config.ARGB_8888)
        val sh = Bitmap.createBitmap(lut.cols, lut.rows, Bitmap.Config.ARGB_8888)
        val px = IntArray(lut.cols * lut.rows)
        val sx = IntArray(lut.cols * lut.rows)
        val cols = lut.cols; val rows = lut.rows
        for (i in px.indices) {
            val c = (lut.rgba[i * 4 + 3] * 255f).toInt().coerceIn(0, 255)
            // 阴影强度 c → 贴花不透明度乘 (1-c)，等效在底图上压暗
            sx[i] = Color.argb((255 - c).coerceIn(0, 255), 0, 0, 0)
            // occ 做一次 3×3 平滑，把轮廓边缘的方格台阶磨成抗锯齿过渡
            val cx = i % cols; val cy = i / cols
            var sum = 0f; var cnt = 0
            for (dy in -1..1) {
                val yy = (cy + dy).coerceIn(0, rows - 1)
                for (dx in -1..1) {
                    val xx = (cx + dx).coerceIn(0, cols - 1)
                    sum += lut.rgba[(yy * cols + xx) * 4 + 2]; cnt++
                }
            }
            val o = ((sum / cnt) * 255f).toInt().coerceIn(0, 255)
            px[i] = Color.argb(o, 255, 255, 255)
        }
        occ.setPixels(px, 0, lut.cols, 0, 0, lut.cols, lut.rows)
        sh.setPixels(sx, 0, lut.cols, 0, 0, lut.cols, lut.rows)
        val pair = occ to sh
        lutBitmaps = lut to pair
        return pair
    }

    // 文字层贴合用的透明位图缓存（按图层 id + 文字规格 + 框尺寸；文字内容是活数据，改字即失效重渲）
    private class TextBmpEntry(val spec: TextSpec?, val w: Float, val h: Float, val bmp: Bitmap)
    private val textBmps = HashMap<String, TextBmpEntry>()

    private fun textBitmap(l: Layer, bw: Float, bh: Float): Bitmap? {
        val key = l.id
        val hit = textBmps[key]
        if (hit != null && hit.spec == l.text && hit.w == bw && hit.h == bh) return hit.bmp
        // 2× 超采样，放大文字时笔画不糊；字号公式按传入尺寸等比缩放，视觉大小不变
        val tw = (bw * 2f).roundToInt().coerceIn(32, 2048)
        val th = (bh * 2f).roundToInt().coerceIn(32, 2048)
        val b = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        drawTextLayer(c, l, tw.toFloat(), th.toFloat(), p)
        // 裁掉文字四周的透明留白并铺满图层框：让 24×24 贴合网格全部作用在笔画上，
        // 文字跨过更多褶皱，弯曲/明暗/布纹才和贴花一样明显（仍可随时改字）。
        val px = IntArray(tw * th)
        b.getPixels(px, 0, tw, 0, 0, tw, th)
        var x0 = tw; var y0 = th; var x1 = -1; var y1 = -1
        for (y in 0 until th) for (x in 0 until tw) {
            if (((px[y * tw + x] ushr 24) and 0xFF) > 24) {
                if (x < x0) x0 = x; if (x > x1) x1 = x
                if (y < y0) y0 = y; if (y > y1) y1 = y
            }
        }
        val filled = if (x1 > x0 && y1 > y0) {
            val cw = x1 - x0 + 1; val ch = y1 - y0 + 1
            val pad = (maxOf(cw, ch) * 0.06f).toInt().coerceAtLeast(2)
            val sx = (x0 - pad).coerceAtLeast(0); val sy = (y0 - pad).coerceAtLeast(0)
            val sw = (cw + pad * 2).coerceAtMost(tw - sx); val sh = (ch + pad * 2).coerceAtMost(th - sy)
            val src = Bitmap.createBitmap(b, sx, sy, sw, sh)
            val out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val scale = min(tw.toFloat() / sw, th.toFloat() / sh)
            val dw = sw * scale; val dh = sh * scale
            val oc = Canvas(out)
            oc.drawBitmap(src, Rect(0, 0, sw, sh),
                RectF((tw - dw) / 2f, (th - dh) / 2f, (tw + dw) / 2f, (th + dh) / 2f), p)
            if (src !== b) src.recycle()
            out
        } else b
        if (textBmps.size > 6) textBmps.clear()
        textBmps[key] = TextBmpEntry(l.text, bw, bh, filled)
        return filled
    }

    // 描边弱化副本缓存（按源位图身份；只改副本，不碰用户原图）
    private var softSrc: Bitmap? = null
    private var softOut: Bitmap? = null

    /** 把贴花自带的深色外描边向主体色靠拢并降 alpha，去掉「贴纸描边」感；不改原位图。 */
    private fun softenedOutline(src: Bitmap): Bitmap {
        if (softSrc === src && softOut != null) return softOut!!
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        // 主体色 = 非透明像素里亮度最高的那批（描边比主体暗）
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0; var mainN = 0
        for (c in px) {
            val a = (c ushr 24) and 0xFF
            if (a < 128) continue
            val lum = 0.2126 * ((c ushr 16) and 0xFF) + 0.7152 * ((c ushr 8) and 0xFF) + 0.0722 * (c and 0xFF)
            if (lum > 150) {
                sumR += (c ushr 16) and 0xFF; sumG += (c ushr 8) and 0xFF; sumB += c and 0xFF; mainN++
            }
        }
        if (mainN == 0) { softSrc = src; softOut = src; return src }
        val mr = (sumR / mainN).toFloat(); val mg = (sumG / mainN).toFloat(); val mb = (sumB / mainN).toFloat()
        val mainLum = 0.2126f * mr + 0.7152f * mg + 0.0722f * mb
        for (i in px.indices) {
            val c = px[i]
            val a = (c ushr 24) and 0xFF
            if (a < 128) continue
            val r = ((c ushr 16) and 0xFF).toFloat()
            val g = ((c ushr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()
            val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
            // 比主体暗 25% 以上视为描边：色向主体靠 80%，alpha 降到 45%，像印上去的深墨边而非贴纸边
            val t = ((mainLum * 0.75f - lum) / (mainLum * 0.55f)).coerceIn(0f, 1f)
            if (t <= 0f) continue
            val nr = r + (mr - r) * 0.80f * t
            val ng = g + (mg - g) * 0.80f * t
            val nb = b + (mb - b) * 0.80f * t
            val na = (a * (1f - 0.55f * t)).toInt().coerceIn(0, 255)
            px[i] = (na shl 24) or ((nr.toInt().coerceIn(0, 255)) shl 16) or ((ng.toInt().coerceIn(0, 255)) shl 8) or nb.toInt().coerceIn(0, 255)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, w, 0, 0, w, h) }
        softSrc = src; softOut = out
        return out
    }

    private fun drawSurfaceLutLayer(
        canvas: Canvas, l: Layer, bw: Float, bh: Float,
        lut: SurfaceLut, assets: LayerAssets, preview: Boolean,
    ) {
        val raw = (if (l.kind == LayerKind.TEXT) textBitmap(l, bw, bh) else assets.bitmapFor(l)) ?: return
        val bmp = if (assets.softOutline(l)) softenedOutline(raw) else raw
        val (occMask, shadowMask) = lutBitmaps(lut)
        val sr = assets.surfaceRect(l) ?: floatArrayOf(0f, 0f, 1f, 1f)
        val n = if (preview) MESH_PREVIEW else MESH_EXPORT
        val src4 = FloatArray(8)
        val dst4 = FloatArray(8)
        val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { applyBlend(this, l) }
        val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        // ---- 凹凸位移：LUT 带的位移场按双线性插值，把目标网格点沿褶皱坡度推出去 ----
        val shf = lut.shift
        val shiftK = l.shade.coerceIn(0.0, 1.0).toFloat()
        fun shifted(s: Float, t: Float): Pair<Float, Float> {
            if (shf == null || shiftK <= 0.001f) return s to t
            val fx = s.coerceIn(0f, 1f) * (lut.cols - 1)
            val fy = t.coerceIn(0f, 1f) * (lut.rows - 1)
            val x0 = fx.toInt().coerceIn(0, lut.cols - 2); val y0 = fy.toInt().coerceIn(0, lut.rows - 2)
            val tx = fx - x0; val ty = fy - y0
            val i00 = (y0 * lut.cols + x0) * 2; val i10 = i00 + 2
            val i01 = ((y0 + 1) * lut.cols + x0) * 2; val i11 = i01 + 2
            val dx = (shf[i00] * (1 - tx) + shf[i10] * tx) * (1 - ty) + (shf[i01] * (1 - tx) + shf[i11] * tx) * ty
            val dy = (shf[i00 + 1] * (1 - tx) + shf[i10 + 1] * tx) * (1 - ty) + (shf[i01 + 1] * (1 - tx) + shf[i11 + 1] * tx) * ty
            return (s + dx * shiftK) to (t + dy * shiftK)
        }
        val pad = 2f
        val ex = 0.03f * bw; val ey = 0.03f * bh
        val sc = canvas.saveLayer(RectF(-pad - ex, -pad - ey, bw + pad + ex, bh + pad + ey), layerPaint)
        try {
            for (j in 0 until n) {
                val t0 = j.toFloat() / n; val t1 = (j + 1).toFloat() / n
                for (i in 0 until n) {
                    val s0 = i.toFloat() / n; val s1 = (i + 1).toFloat() / n
                    fun lx(s: Float) = sr[0] + s * (sr[2] - sr[0])
                    fun ly(t: Float) = sr[1] + t * (sr[3] - sr[1])
                    val p00 = sampleLut(lut, lx(s0), ly(t0))
                    val p10 = sampleLut(lut, lx(s1), ly(t0))
                    val p11 = sampleLut(lut, lx(s1), ly(t1))
                    val p01 = sampleLut(lut, lx(s0), ly(t1))
                    if (p00[2] + p10[2] + p11[2] + p01[2] < 0.02f) continue
                    src4[0] = p00[0] * bmp.width; src4[1] = p00[1] * bmp.height
                    src4[2] = p10[0] * bmp.width; src4[3] = p10[1] * bmp.height
                    src4[4] = p11[0] * bmp.width; src4[5] = p11[1] * bmp.height
                    src4[6] = p01[0] * bmp.width; src4[7] = p01[1] * bmp.height
                    val d00 = shifted(s0, t0); val d10 = shifted(s1, t0)
                    val d11 = shifted(s1, t1); val d01 = shifted(s0, t1)
                    dst4[0] = d00.first * bw; dst4[1] = d00.second * bh
                    dst4[2] = d10.first * bw; dst4[3] = d10.second * bh
                    dst4[4] = d11.first * bw; dst4[5] = d11.second * bh
                    dst4[6] = d01.first * bw; dst4[7] = d01.second * bh
                    val tileM = Matrix()
                    if (!tileM.setPolyToPoly(src4, 0, dst4, 0, 4)) continue
                    canvas.save()
                    // 位移后 tile 是任意四边形：按四边形裁剪并向外扩 0.8px，
                    // 让相邻片轻微重叠、压掉抗锯齿细缝，且不会像外接矩形那样盖掉邻片
                    val mx = (dst4[0] + dst4[2] + dst4[4] + dst4[6]) / 4f
                    val my = (dst4[1] + dst4[3] + dst4[5] + dst4[7]) / 4f
                    fun expX(x: Float, y: Float): Float {
                        val d = kotlin.math.hypot(x - mx, y - my)
                        return x + (x - mx) / (d + 0.001f) * 0.8f
                    }
                    fun expY(x: Float, y: Float): Float {
                        val d = kotlin.math.hypot(x - mx, y - my)
                        return y + (y - my) / (d + 0.001f) * 0.8f
                    }
                    val tilePath = Path()
                    tilePath.moveTo(expX(dst4[0], dst4[1]), expY(dst4[0], dst4[1]))
                    tilePath.lineTo(expX(dst4[2], dst4[3]), expY(dst4[2], dst4[3]))
                    tilePath.lineTo(expX(dst4[4], dst4[5]), expY(dst4[4], dst4[5]))
                    tilePath.lineTo(expX(dst4[6], dst4[7]), expY(dst4[6], dst4[7]))
                    tilePath.close()
                    canvas.clipPath(tilePath)
                    canvas.concat(tileM)
                    canvas.drawBitmap(bmp, 0f, 0f, cellPaint)
                    canvas.restore()
                }
            }
            val lcol = lut.cols - 1; val lrow = lut.rows - 1
            val srcRect = Rect(
                (sr[0] * lcol).roundToInt().coerceIn(0, lcol),
                (sr[1] * lrow).roundToInt().coerceIn(0, lrow),
                ((sr[2] * lcol).roundToInt() + 1).coerceIn(1, lut.cols),
                ((sr[3] * lrow).roundToInt() + 1).coerceIn(1, lut.rows),
            )
            val dstRect = RectF(0f, 0f, bw, bh)
            // 乘性光照：墨色 × 底图光照 × 布纹 × 布色温（MODULATE 保住贴花自身的透明边界，无矩形光斑）
            assets.surfaceModulate(l)?.let { m ->
                canvas.drawBitmap(m, null, dstRect, Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    blendMode = BlendMode.MODULATE
                })
            }
            assets.surfaceHighlight(l)?.let { hi ->
                canvas.drawBitmap(hi, null, dstRect, Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    blendMode = BlendMode.SCREEN
                })
            }
            // 轮廓/物体遮挡：按当前位置从场景场重算的高分辨率蒙版
            val customOcc = assets.surfaceOcc(l)
            if (customOcc != null) canvas.drawBitmap(customOcc, null, dstRect, maskPaint)
            else canvas.drawBitmap(occMask, srcRect, dstRect, maskPaint)
            canvas.drawBitmap(shadowMask, srcRect, dstRect, maskPaint)
        } finally {
            canvas.restoreToCount(sc)
        }
    }

    private fun drawImageLayer(canvas: Canvas, l: Layer, bw: Float, bh: Float, corner: Float, assets: LayerAssets, paint: Paint) {
        val bmp = assets.bitmapFor(l)
        val path = Path().apply { addRoundRect(RectF(0f, 0f, bw, bh), corner, corner, Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(path)
        if (bmp != null) {
            val scale = maxOf(bw / bmp.width, bh / bmp.height)
            val sw = bw / scale; val sh = bh / scale
            val sx = (bmp.width - sw) / 2f; val sy = (bmp.height - sh) / 2f
            val src = Rect(sx.toInt(), sy.toInt(), (sx + sw).toInt().coerceAtLeast(sx.toInt() + 1), (sy + sh).toInt().coerceAtLeast(sy.toInt() + 1))
            canvas.drawBitmap(bmp, src, RectF(0f, 0f, bw, bh), paint)
        } else {
            // 占位：渐变底 + 图片图标 + 名称
            paint.shader = LinearGradient(0f, 0f, bw, bh, 0xFF2B3B55.toInt(), 0xFF16202E.toInt(), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, bw, bh, paint)
            paint.shader = null
            val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt(); textAlign = Paint.Align.CENTER }
            tp.textSize = min(bw, bh) * 0.14f
            tp.typeface = Typeface.DEFAULT_BOLD
            canvas.drawText(l.name, bw / 2f, bh / 2f + tp.textSize * 0.35f, tp)
        }
        canvas.restore()
        if (l.kind != LayerKind.IMAGE) {
            // 自定义贴图：细描边保留贴纸感
        }
    }

    private fun drawShapeArt(canvas: Canvas, l: Layer, bw: Float, bh: Float, corner: Float, paint: Paint) {
        val rect = RectF(0f, 0f, bw, bh)
        val isBadge = l.kind == LayerKind.BADGE
        val isShape = l.kind == LayerKind.SHAPE
        val colors = when {
            isBadge -> intArrayOf(0xFF6FE9FF.toInt(), 0xFF2E9DF2.toInt(), 0xFF1557B8.toInt())
            isShape -> intArrayOf(0xFFA091FF.toInt(), 0xFF6E8CFF.toInt(), 0xFF2CB7FF.toInt())
            else -> intArrayOf(0xFFFF9A3D.toInt(), 0xFFFF5A5F.toInt(), 0xFFD9338F.toInt())
        }
        paint.shader = LinearGradient(0f, 0f, bw, bh, colors, null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(rect, corner, corner, paint)
        paint.shader = null

        // 内部装饰
        val deco = Paint(Paint.ANTI_ALIAS_FLAG).apply { applyBlend(this, l) }
        val inset = when {
            isBadge -> bh * 0.10f
            isShape -> bh * 0.12f
            else -> bh * 0.13f
        }
        val r2 = (corner - inset).coerceAtLeast(2f)
        deco.style = Paint.Style.STROKE
        deco.strokeWidth = (min(bw, bh) * 0.016f).coerceAtLeast(1.2f)
        deco.color = 0x70FFFFFF
        deco.pathEffect = android.graphics.DashPathEffect(floatArrayOf(4f, 3.4f), 0f)
        canvas.drawRoundRect(RectF(inset * 0.65f, inset, bw - inset * 0.65f, bh - inset), r2, r2, deco)
        deco.pathEffect = null
        if (isShape) {
            deco.style = Paint.Style.FILL
            deco.color = 0x29FFFFFF
            val tri = Path().apply {
                moveTo(bw * 0.18f, 0f); lineTo(bw * 0.40f, 0f); lineTo(bw * 0.16f, bh); lineTo(bw * 0.0f, bh); close()
            }
            canvas.save(); canvas.clipPath(Path().apply { addRoundRect(rect, corner, corner, Path.Direction.CW) })
            canvas.drawPath(tri, deco); canvas.restore()
        } else if (!isBadge) {
            // 左上两个小圆点（贴纸装饰）
            deco.style = Paint.Style.FILL
            deco.color = 0xCCFFFFFF.toInt()
            canvas.drawCircle(bw * 0.085f, bh * 0.18f, bh * 0.032f, deco)
            deco.color = 0x66FFFFFF
            canvas.drawCircle(bw * 0.12f, bh * 0.18f, bh * 0.032f, deco)
        } else {
            deco.style = Paint.Style.FILL
            deco.color = 0xC7FFFFFF.toInt()
            canvas.drawCircle(bw * 0.16f, bh * 0.24f, min(bw, bh) * 0.04f, deco)
        }

        // 标题文字
        val spec = l.text ?: when {
            isBadge -> TextSpec(text = "NEW", fontSize = 80.0, fillGradient = false, fillColor = 0xFFFFFFFFL, strokeMode = 0)
            isShape -> TextSpec(text = "色块", fontSize = 80.0, fillGradient = false, fillColor = 0xFFFFFFFFL, strokeMode = 0)
            else -> TextSpec(text = "小图", fontSize = 80.0, fillGradient = false, fillColor = 0xFFFFFFFFL, strokeMode = 0)
        }
        drawTextSpec(canvas, spec, bw, bh, paint, l.blend, titleBox = !isShape)
        if (!isBadge && !isShape) {
            val cap = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                applyBlend(this, l); color = 0xDBFFFFFF.toInt(); textAlign = Paint.Align.CENTER
                textSize = (bh * 0.10f).coerceAtLeast(5f); typeface = Typeface.DEFAULT_BOLD
            }
            canvas.drawText("XIU GE XIAO TU", bw / 2f, bh * 0.80f, cap)
        }
    }

    private fun drawTextLayer(canvas: Canvas, l: Layer, bw: Float, bh: Float, paint: Paint) {
        val spec = l.text ?: TextSpec(
            text = when (l.kind) {
                LayerKind.TEXT -> "新文字"
                LayerKind.BADGE -> "NEW"
                else -> "小图"
            },
            fontSize = 80.0, fillGradient = false, fillColor = 0xFFFFFFFFL, strokeMode = if (l.kind == LayerKind.TEXT) 1 else 0,
            strokeWidth = 6.0, strokeColor = 0xFF111827,
        )
        drawTextSpec(canvas, spec, bw, bh, paint, l.blend, titleBox = false)
    }

    /**
     * 按 TextSpec 画文字（方向、字号、粗体、单色/渐变填充、无/单色/渐变描边）。
     * 字号公式与原型一致：22 + size/200*28，再按框高/宽缩放。
     */
    fun drawTextSpec(canvas: Canvas, spec: TextSpec, bw: Float, bh: Float, basePaint: Paint, blend: Int, titleBox: Boolean) {
        val txt = spec.text.trim()
        if (txt.isEmpty()) return
        val k = if (titleBox) min(bw / 190f, bh / 84f) else min(bw / 190f, bh / 84f)
        var fontPx = (22f + (spec.fontSize.toFloat() / 200f) * 28f) * k.coerceAtLeast(0.45f)
        val fill = Paint(basePaint).apply {
            blendMode = blendModeOf(blend)
            textAlign = Paint.Align.CENTER
            textSize = fontPx
            typeface = if (spec.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            letterSpacing = 0.02f
            style = Paint.Style.FILL
        }
        // 超宽自动缩字号
        val maxW = bw * 0.88f
        val w0 = fill.measureText(txt)
        if (w0 > maxW && w0 > 0f) {
            val f = (maxW / w0).coerceIn(0.35f, 1f)
            fontPx *= f
            fill.textSize = fontPx
        }
        val cy = if (titleBox) bh * 0.48f else bh * 0.52f
        val fm = fill.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f

        // 渐变 helper（角度：90 = 自上而下，按原型渐变方向）
        fun shaderFor(c1: Long, c2: Long, angle: Double): Shader {
            val r = Math.toRadians(angle - 90.0)
            val dx = cos(r).toFloat(); val dy = sin(r).toFloat()
            val len = (kotlin.math.abs(dx) * bw + kotlin.math.abs(dy) * bh) * 0.5f
            return LinearGradient(bw / 2f - dx * len, bh / 2f - dy * len, bw / 2f + dx * len, bh / 2f + dy * len,
                c1.toInt(), c2.toInt(), Shader.TileMode.CLAMP)
        }

        val bgFull = titleBox
        if (spec.strokeMode != 0) {
            val sp = Paint(fill).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
            sp.strokeWidth = (spec.strokeWidth * 0.22f * k).toFloat().coerceAtLeast(0.6f)
            if (spec.strokeMode == 2) sp.shader = shaderFor(spec.strokeColor, spec.strokeColor2, spec.strokeAngle)
            else sp.color = spec.strokeColor.toInt()
            canvas.drawText(txt, bw / 2f, baseline, sp)
        }
        if (spec.fillGradient) fill.shader = shaderFor(spec.fillColor, spec.fillColor2, spec.fillAngle)
        else fill.color = spec.fillColor.toInt()
        canvas.drawText(txt, bw / 2f, baseline, fill)
        if (bgFull) { /* keep title centered */ }
    }

    /** 无位图时的图层占位色（图层面板缩略图/列表小图标用）。 */
    fun layerAccent(l: Layer): Int = when (l.kind) {
        LayerKind.STICKER -> 0xFFFF8A5B.toInt()
        LayerKind.TEXT -> 0xFF5FE3F7.toInt()
        LayerKind.BADGE -> 0xFF31A8FF.toInt()
        LayerKind.SHAPE -> 0xFF8C7CFF.toInt()
        LayerKind.IMAGE -> 0xFF53C08A.toInt()
        LayerKind.FOLDER -> 0xFFFFC46E.toInt()
    }
}
