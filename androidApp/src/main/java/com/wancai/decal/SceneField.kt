package com.wancai.decal

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import com.wancai.decal.shared.DepthData
import com.wancai.decal.shared.FoldDetect
import com.wancai.decal.shared.GrayImage
import com.wancai.decal.shared.Homography
import com.wancai.decal.shared.Pt
import com.wancai.decal.shared.SurfaceLut
import com.wancai.decal.shared.Warp
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 底图「场景场」：底图识别一次并缓存，之后任意元素自由拖动/缩放/旋转时，
 * 按元素**当前位置**实时从场景场重算贴合参数（弧长形变、光影、轮廓、转角），
 * 不再把 LUT / 蒙版锁死在第一次的位置。
 *
 * 识别内容：深度（凹凸/褶皱/转角）、亮度与高频明暗（光影/缝隙/褶皱）、
 * 衣物与皮肤语义掩码（物体边界）、折角检测（转角线）。
 * 实时重算是纯 CPU 查表，拖动中降密度、松手精算。
 */
class SceneField(
    val base: Bitmap,
    val depth: DepthData?,
    val cloth: SkinMask?,
    val skin: SkinMask?,
) {
    val photoW: Int = base.width
    val photoH: Int = base.height

    /** 亮度场（含积分图）：光影/褶皱/缝隙的采样源。 */
    private val shade = buildShade(base)
    /** 折角检测（转角线），失败为 null，不影响基本贴合。 */
    val fold = depth?.let {
        try {
            val scale = 1280.0 / maxOf(photoW, photoH)
            val small = if (scale < 1.0) Bitmap.createScaledBitmap(base,
                (photoW * scale).roundToInt().coerceAtLeast(1), (photoH * scale).roundToInt().coerceAtLeast(1), true) else base
            val w = small.width; val h = small.height
            val px = IntArray(w * h)
            small.getPixels(px, 0, w, 0, 0, w, h)
            if (small !== base) small.recycle()
            val data = FloatArray(w * h)
            for (i in px.indices) {
                val c = px[i]
                data[i] = (0.299f * ((c ushr 16) and 0xFF) + 0.587f * ((c ushr 8) and 0xFF) +
                    0.114f * (c and 0xFF))
            }
            FoldDetect.auto(it, GrayImage(data, w, h), photoW.toDouble(), photoH.toDouble()).detection
        } catch (e: Exception) {
            Log.w("Decal", "scene fold detect failed", e)
            null
        }
    }

    class Shade(
        val lum: FloatArray, val gw: Int, val gh: Int,
        val integral: DoubleArray, val anchor: Float,
    )

    /** 一次贴合的实时结果（按当前 quad 派生，不随元素位置锁死）。 */
    class Fit(
        val lut: SurfaceLut,
        val dark: Bitmap,
        val light: Bitmap,
        val occ: Bitmap,
    )

    private fun buildShade(bmp: Bitmap): Shade? {
        if (bmp.isRecycled || bmp.width <= 0) return null
        val gw = 384
        val gh = (gw.toDouble() * bmp.height / bmp.width).toInt().coerceIn(8, 1024)
        val small = try { Bitmap.createScaledBitmap(bmp, gw, gh, true) } catch (e: Exception) { null } ?: return null
        val px = IntArray(gw * gh)
        small.getPixels(px, 0, gw, 0, 0, gw, gh)
        if (small !== bmp) small.recycle()
        val lum = FloatArray(gw * gh)
        for (i in px.indices) {
            val c = px[i]
            lum[i] = (0.2126f * ((c ushr 16) and 0xFF) + 0.7152f * ((c ushr 8) and 0xFF) +
                0.0722f * (c and 0xFF)) / 255f
        }
        val w1 = gw + 1
        val integ = DoubleArray(w1 * (gh + 1))
        for (y in 0 until gh) {
            var row = 0.0
            for (x in 0 until gw) {
                row += lum[y * gw + x]
                integ[(y + 1) * w1 + (x + 1)] = integ[y * w1 + (x + 1)] + row
            }
        }
        val sorted = lum.copyOf().also { it.sort() }
        val anchor = sorted[(sorted.size * 0.9).toInt().coerceIn(0, sorted.size - 1)].coerceAtLeast(0.05f)
        return Shade(lum, gw, gh, integ, anchor)
    }

    private fun sampleLum(s: Shade, sx: Float, sy: Float): Float {
        val fx = sx.coerceIn(0f, s.gw - 1.001f)
        val fy = sy.coerceIn(0f, s.gh - 1.001f)
        val x0 = fx.toInt(); val y0 = fy.toInt()
        val tx = fx - x0; val ty = fy - y0
        val x1 = (x0 + 1).coerceAtMost(s.gw - 1); val y1 = (y0 + 1).coerceAtMost(s.gh - 1)
        val a = s.lum[y0 * s.gw + x0] * (1 - tx) + s.lum[y0 * s.gw + x1] * tx
        val b = s.lum[y1 * s.gw + x0] * (1 - tx) + s.lum[y1 * s.gw + x1] * tx
        return a * (1 - ty) + b * ty
    }

    private fun boxMean(s: Shade, sx: Float, sy: Float, r: Int): Float {
        val x0 = (sx - r).toInt().coerceIn(0, s.gw - 1)
        val x1 = (sx + r).toInt().coerceIn(x0, s.gw - 1)
        val y0 = (sy - r).toInt().coerceIn(0, s.gh - 1)
        val y1 = (sy + r).toInt().coerceIn(y0, s.gh - 1)
        val w = s.gw + 1
        val sum = s.integral[(y1 + 1) * w + (x1 + 1)] - s.integral[y0 * w + (x1 + 1)] -
            s.integral[(y1 + 1) * w + x0] + s.integral[y0 * w + x0]
        return (sum / ((x1 - x0 + 1) * (y1 - y0 + 1))).toFloat()
    }

    /**
     * 按元素当前在**底图像素坐标系**里的四角 photoQuad（TL,TR,BR,BL）实时重算贴合。
     * @param fast 拖动中=true（低密度保证跟手），松手/导出=false（精算）
     */
    fun fit(photoQuad: List<Pt>, fast: Boolean): Fit? {
        if (photoQuad.size != 4) return null
        val h = Homography.solve(photoQuad) ?: return null
        val cols = if (fast) 17 else 33
        val rows = if (fast) 9 else 16
        val w2d = depth?.let {
            try {
                Warp.lut2D(it, h, Pt(0.5, 0.5), 0.5, 0.5, 0.0, photoW.toDouble(), photoH.toDouble(), cols, rows)
            } catch (e: Exception) {
                Log.w("Decal", "scene warp failed", e)
                null
            }
        }
        // 轮廓：有衣物/皮肤语义时取并集，贴花不溢出人物主体；两者都无（建筑/静物）则全保留
        val hasSem = cloth != null || skin != null
        fun occAt(px: Double, py: Double): Float {
            if (!hasSem) return 1f
            val u = (px / photoW).toFloat()
            val v = (py / photoH).toFloat()
            return maxOf(cloth?.sample(u, v) ?: 0f, skin?.sample(u, v) ?: 0f)
        }

        val rgba = FloatArray(cols * rows * 4)
        var occSum = 0f
        for (r in 0 until rows) {
            val t = r.toDouble() / (rows - 1)
            for (c in 0 until cols) {
                val s = c.toDouble() / (cols - 1)
                val i = r * cols + c
                val p = h.map(s, t) ?: photoQuad[0]
                val occ = occAt(p.x, p.y)
                occSum += occ
                rgba[i * 4] = w2d?.u?.get(i) ?: s.toFloat()
                rgba[i * 4 + 1] = w2d?.v?.get(i) ?: t.toFloat()
                rgba[i * 4 + 2] = occ
                rgba[i * 4 + 3] = 0f
            }
        }
        val cov = (occSum / (cols * rows)).toDouble()
        val lut = SurfaceLut(cols, rows, rgba, cov.coerceAtLeast(0.01))

        // 光影蒙版：按当前 quad 映射到底图亮度场，保留高频褶皱/缝隙明暗
        val sh = shade
        val mw = if (fast) 128 else 384
        val mh = (mw.toDouble() * photoH / photoW).roundToInt().coerceIn(16, 1024)
        val dark = IntArray(mw * mh)
        val light = IntArray(mw * mh)
        if (sh != null) {
            val rad = (sh.gw / 20).coerceAtLeast(4)
            for (j in 0 until mh) {
                val t = (j + 0.5) / mh
                for (i in 0 until mw) {
                    val s = (i + 0.5) / mw
                    val p = h.map(s, t) ?: continue
                    val sx = p.x.toFloat() * sh.gw / photoW - 0.5f
                    val sy = p.y.toFloat() * sh.gh / photoH - 0.5f
                    val lum = sampleLum(sh, sx, sy)
                    val mean = boxMean(sh, sx, sy, rad).coerceAtLeast(0.03f)
                    val hf = (lum / mean).coerceIn(0.42f, 1.55f)
                    val low = (mean / sh.anchor).toDouble().coerceIn(0.15, 1.6).pow(0.6).toFloat().coerceIn(0.42f, 1.2f)
                    val factor = (low * hf).coerceIn(0.32f, 1.45f)
                    if (factor < 1f) dark[j * mw + i] = Color.argb(((1f - factor) * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
                    else light[j * mw + i] = Color.argb(((factor - 1f) * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
                }
            }
        }
        val darkB = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888).apply { setPixels(dark, 0, mw, 0, 0, mw, mh) }
        val lightB = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888).apply { setPixels(light, 0, mw, 0, 0, mw, mh) }

        // 高分辨率轮廓蒙版：按当前 quad 反查底图语义掩码
        val os = if (fast) 96 else 256
        val occPx = IntArray(os * os)
        if (hasSem) {
            for (j in 0 until os) {
                val t = (j + 0.5) / os
                for (i in 0 until os) {
                    val s = (i + 0.5) / os
                    val p = h.map(s, t) ?: continue
                    occPx[j * os + i] = Color.argb((occAt(p.x, p.y) * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
                }
            }
        } else {
            for (i in occPx.indices) occPx[i] = Color.WHITE
        }
        val occB = Bitmap.createBitmap(os, os, Bitmap.Config.ARGB_8888).apply { setPixels(occPx, 0, os, 0, 0, os, os) }
        return Fit(lut, darkB, lightB, occB)
    }

    companion object {
        /** 底图识别一次：深度 + 衣物/皮肤语义 + 亮度场（后台线程调用）。 */
        fun analyze(bmp: Bitmap, depthModel: DepthModel, skinSeg: SkinSegmenter): SceneField {
            val depth = try { depthModel.infer(bmp) } catch (e: Exception) {
                Log.w("Decal", "scene depth failed", e); null
            }
            val skinPair = try { skinSeg.skinAndClothes(bmp) } catch (e: Exception) {
                Log.w("Decal", "scene seg failed", e); null to null
            }
            Log.i("Decal", "scene ready ${bmp.width}x${bmp.height} depth=${depth?.width}x${depth?.height} cloth=${skinPair.second != null} skin=${skinPair.first != null}")
            return SceneField(bmp, depth, skinPair.second, skinPair.first)
        }
    }
}
