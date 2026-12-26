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
    /** 高频明暗场（亮度 ÷ 局部均值），只算一次：明暗蒙版、高光色温、凹凸位移都读它。 */
    private val hfField: FloatArray? = shade?.let { s ->
        val r = (s.gw / 20).coerceAtLeast(4)
        val a = FloatArray(s.gw * s.gh)
        for (y in 0 until s.gh) for (x in 0 until s.gw) {
            val mean = boxMean(s, x.toFloat(), y.toFloat(), r).coerceAtLeast(0.03f)
            a[y * s.gw + x] = (s.lum[y * s.gw + x] / mean).coerceIn(0.42f, 1.55f)
        }
        a
    }
    /** 平滑后的高频明暗（去掉布纹/噪点毛刺，只留褶皱尺度的坡度，供凹凸位移用）。 */
    private val hfSmooth: FloatArray? = hfField?.let { a ->
        val s = shade ?: return@let a
        boxBlurF(a, s.gw, s.gh, 5)
    }
    /**
     * 折边/翻折的「前景遮挡带」：底图里强明暗边 + 暗侧（领口翻折、门襟、深褶压痕），
     * 在这些位置把贴花 alpha 削掉一部分，露出底图，形成「前层布压在图案前面」的层次。
     * 只由底图真实明暗算，不生成像素；强度随表面融合滑杆。
     */
    private val foldCut: FloatArray? = shade?.let { s ->
        val lumS = boxBlurF(s.lum, s.gw, s.gh, 1)
        val a = FloatArray(s.gw * s.gh)
        val hf = hfField
        for (y in 1 until s.gh - 1) for (x in 1 until s.gw - 1) {
            val gx = lumS[y * s.gw + x + 1] - lumS[y * s.gw + x - 1]
            val gy = lumS[(y + 1) * s.gw + x] - lumS[(y - 1) * s.gw + x]
            val g = kotlin.math.sqrt(gx * gx + gy * gy)
            val dark = hf?.get(y * s.gw + x) ?: 1f
            val edge = ((g - 0.022f) / 0.075f).coerceIn(0f, 1f)
            val shadeSide = ((0.98f - dark) / 0.30f).coerceIn(0f, 1f)
            a[y * s.gw + x] = edge * shadeSide
        }
        boxBlurF(a, s.gw, s.gh, 2)
    }

    private fun sampleField(a: FloatArray, sx: Float, sy: Float): Float {
        val s = shade ?: return 0f
        val fx = sx.coerceIn(0f, s.gw - 1.001f)
        val fy = sy.coerceIn(0f, s.gh - 1.001f)
        val x0 = fx.toInt(); val y0 = fy.toInt()
        val tx = fx - x0; val ty = fy - y0
        val x1 = (x0 + 1).coerceAtMost(s.gw - 1); val y1 = (y0 + 1).coerceAtMost(s.gh - 1)
        val v = a[y0 * s.gw + x0] * (1 - tx) + a[y0 * s.gw + x1] * tx
        val w = a[y1 * s.gw + x0] * (1 - tx) + a[y1 * s.gw + x1] * tx
        return v * (1 - ty) + w * ty
    }

    /** 可分离盒式模糊（浮点数组版，边界夹取）。 */
    private fun boxBlurF(src: FloatArray, gw: Int, gh: Int, r: Int): FloatArray {
        val tmp = FloatArray(gw * gh)
        val out = FloatArray(gw * gh)
        val w = (2 * r + 1)
        for (y in 0 until gh) {
            var sum = 0f
            for (x in -r..r) sum += src[y * gw + x.coerceIn(0, gw - 1)]
            for (x in 0 until gw) {
                tmp[y * gw + x] = sum / w
                sum += src[y * gw + (x + r + 1).coerceIn(0, gw - 1)] - src[y * gw + (x - r).coerceIn(0, gw - 1)]
            }
        }
        for (x in 0 until gw) {
            var sum = 0f
            for (y in -r..r) sum += tmp[y.coerceIn(0, gh - 1) * gw + x]
            for (y in 0 until gh) {
                out[y * gw + x] = sum / w
                sum += tmp[(y + r + 1).coerceIn(0, gh - 1) * gw + x] - tmp[(y - r).coerceIn(0, gh - 1) * gw + x]
            }
        }
        return out
    }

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
        /** 乘性光照图（RGB：光照 × 布纹 × 布色温，白=1 不变）：MODULATE 叠到贴花，alpha 不受影响。 */
        val mod: Bitmap,
        /** 高光图（底布色温 alpha）：亮脊处补回超过 1 的高光，MODULATE 只能压暗不能提亮。 */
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
        // 用中位数而非 90 分位：90 分位几乎总大于局部均值，乘性光照会把贴花整体压暗 20~40%，
        // 看着像半透明；中位数让明暗围绕 1 上下对称，褶皱对比保留、整体不透明度不变。
        val anchor = sorted[(sorted.size * 0.5).toInt().coerceIn(0, sorted.size - 1)].coerceAtLeast(0.05f)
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

    private fun sampleHf(sx: Float, sy: Float): Float {
        val a = hfSmooth ?: return 1f
        val s = shade ?: return 1f
        val fx = sx.coerceIn(0f, s.gw - 1.001f)
        val fy = sy.coerceIn(0f, s.gh - 1.001f)
        val x0 = fx.toInt(); val y0 = fy.toInt()
        val tx = fx - x0; val ty = fy - y0
        val x1 = (x0 + 1).coerceAtMost(s.gw - 1); val y1 = (y0 + 1).coerceAtMost(s.gh - 1)
        val v = a[y0 * s.gw + x0] * (1 - tx) + a[y0 * s.gw + x1] * tx
        val w = a[y1 * s.gw + x0] * (1 - tx) + a[y1 * s.gw + x1] * tx
        return v * (1 - ty) + w * ty
    }

    /**
     * 按元素当前在**底图像素坐标系**里的四角 photoQuad（TL,TR,BR,BL）实时重算贴合。
     * @param fast 拖动中=true（低密度保证跟手），松手/导出=false（精算）
     */
    fun fit(photoQuad: List<Pt>, fast: Boolean, shadeStrength: Float, clip: Boolean = true): Fit? {
        if (photoQuad.size != 4) return null
        val h = Homography.solve(photoQuad) ?: return null
        val cols = if (fast) 17 else 65
        val rows = if (fast) 9 else 33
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
            if (!clip || !hasSem) return 1f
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

        // ---- 褶皱折线畸变：强褶皱带内沿法向把网格朝暗沟压 4~5% ----
        // 旧版全局软推 1.6% 肉眼几乎看不出；现在只对强褶皱带（梯度够大）生效，
        // 让 MAX 的直笔画穿过门襟/斜褶时真的被折弯、收窄，像画在折起的布上。
        val shift = hfSmooth?.let { _ ->
            val grid = shade ?: return@let null
            val out = FloatArray(cols * rows * 2)
            val eps = 0.010f
            fun hAt(ss: Float, tt: Float): Float {
                val q = h.map(ss.toDouble(), tt.toDouble()) ?: return 1f
                return sampleHf(q.x.toFloat() * grid.gw / photoW - 0.5f, q.y.toFloat() * grid.gh / photoH - 0.5f)
            }
            for (r in 0 until rows) {
                val t = r.toFloat() / (rows - 1)
                for (c in 0 until cols) {
                    val s = c.toFloat() / (cols - 1)
                    val gs = (hAt(s + eps, t) - hAt(s - eps, t)) / (2 * eps)
                    val gt = (hAt(s, t + eps) - hAt(s, t - eps)) / (2 * eps)
                    val gl = kotlin.math.sqrt(gs * gs + gt * gt)
                    // 只压「强褶皱带」：坡度弱的平面不动
                    val band = ((gl - 0.25f) / 0.85f).coerceIn(0f, 1f)
                    // 四边不归零（保留 35% 弯曲），否则贴花底边笔直穿过褶皱最露馅；
                    // 位移用「平滑梯度 /(1+g²)」而非单位方向：导数有界，不会把相邻网格挤成尖角/断裂。
                    val edge = (minOf(s, 1 - s, t, 1 - t) / 0.08f).coerceIn(0f, 1f)
                    val fade = 0.35f + 0.65f * edge
                    val amp = 0.055f * (0.35f + 0.65f * band) * fade / (1f + gl * gl)
                    val i = (r * cols + c) * 2
                    out[i] = (-amp * gs)
                    out[i + 1] = (-amp * gt)
                }
            }
            // 两次 3×3 平滑：相邻顶点位移差必须平缓，否则分片四边形翻转会撕裂成锯齿
            var cur = out
            repeat(2) {
                val sm = FloatArray(cur.size)
                for (r in 0 until rows) for (c in 0 until cols) {
                    var ax = 0f; var ay = 0f; var n = 0f
                    for (dr in -1..1) for (dc in -1..1) {
                        val rr = (r + dr).coerceIn(0, rows - 1); val cc = (c + dc).coerceIn(0, cols - 1)
                        val j = (rr * cols + cc) * 2
                        ax += cur[j]; ay += cur[j + 1]; n += 1f
                    }
                    sm[(r * cols + c) * 2] = ax / n
                    sm[(r * cols + c) * 2 + 1] = ay / n
                }
                cur = sm
            }
            cur
        }
        val lut = SurfaceLut(cols, rows, rgba, cov.coerceAtLeast(0.01), shift)

        // 乘性光照图：墨色 × 底图光照 × 布纹 × 布色温（一次性合成，用 MODULATE 叠到贴花）
        // 关键：MODULATE 的 alpha = src_a × dst_a，不会在贴花透明处留下矩形/横缝；
        // 暗沟里青色仍是青色只是按比例变暗，同时带到底布织纹与暖色高光。
        val sh = shade
        val mw = if (fast) 128 else 384
        val mh = (mw.toDouble() * photoH / photoW).roundToInt().coerceIn(16, 1024)
        val modPx = IntArray(mw * mh) { Color.WHITE }
        val lightPx = IntArray(mw * mh)
        if (sh != null) {
            // 光泽对齐：局部均值窗口缩小到 ~3% 图宽，保住丝缎亮条/暗沟的锐度；
            // 直接以底图真实亮度相对 anchor 算光照，亮条穿过 MAX 时和穿过黄布一样锐。
            val rad = (sh.gw / 36).coerceAtLeast(3)
            val radFine = 2
            val fc = foldCut
            for (j in 0 until mh) {
                val t = (j + 0.5) / mh
                for (i in 0 until mw) {
                    val s = (i + 0.5) / mw
                    val p = h.map(s, t) ?: continue
                    val sx = p.x.toFloat() * sh.gw / photoW - 0.5f
                    val sy = p.y.toFloat() * sh.gh / photoH - 0.5f
                    val lum = sampleLum(sh, sx, sy)
                    val mean = boxMean(sh, sx, sy, rad).coerceAtLeast(0.03f)
                    val hf = (lum / mean).coerceIn(0.30f, 1.85f)
                    val low = (mean / sh.anchor).toDouble().coerceIn(0.12, 1.8).pow(0.7).toFloat().coerceIn(0.35f, 1.35f)
                    // 高频明暗增益 0.9（原 1.85）：增益过高会把底图纹理几乎原样乘到贴花上，看着像半透明透出底图
                    val f0 = (1f + (low * hf - 1f) * 0.9f).coerceIn(0.14f, 1.75f)
                    // 表面融合滑杆：0 → 1.0（纯贴花），1 → 全强度
                    // 下限 0.45：暗处仍留足贴花自身颜色，避免压到接近全黑而看成「透出底图」
                    val factor = (1f + (f0 - 1f) * shadeStrength).coerceIn(0.45f, 1.75f)
                    // 折边投影：前层布压在图案上的那条边下面投一道贴边暗影（不只是把 alpha 削掉）
                    val foldShadow = if (clip && fc != null) 1f - sampleField(fc, sx, sy) * 0.32f * shadeStrength else 1f
                    // 布纹/细褶皱高频残差（2px 局部均值）
                    val fine = boxMean(sh, sx, sy, radFine).coerceAtLeast(0.03f)
                    val grain = (1f + ((lum / fine - 1f) * 0.55f).coerceIn(-0.30f, 0.30f) * shadeStrength)
                    // 布色温：亮处微微带底布颜色，暗处保持墨色本相
                    val bc = base.getPixel(p.x.toInt().coerceIn(0, photoW - 1), p.y.toInt().coerceIn(0, photoH - 1))
                    val cr = ((bc ushr 16) and 0xFF).toFloat(); val cg = ((bc ushr 8) and 0xFF).toFloat(); val cb = (bc and 0xFF).toFloat()
                    val cm = maxOf(cr, cg, cb, 30f)
                    // 超过 1 的高光单独进 SCREEN（底布色温），MODULATE 只负责压暗
                    if (factor > 1f) {
                        lightPx[j * mw + i] = Color.argb(
                            ((factor - 1f) * 0.7f * 255f).toInt().coerceIn(0, 90),
                            (cr / cm * 255f).toInt().coerceIn(0, 255),
                            (cg / cm * 255f).toInt().coerceIn(0, 255),
                            (cb / cm * 255f).toInt().coerceIn(0, 255),
                        )
                    }
                    val tw = (maxOf(factor - 1f, 0f) * 0.55f).coerceIn(0f, 0.25f)
                    val m0 = factor * grain * foldShadow
                    val br = (m0 * (1f + (cr / cm - 1f) * tw)).coerceIn(0.45f, 1f)
                    val bg = (m0 * (1f + (cg / cm - 1f) * tw)).coerceIn(0.45f, 1f)
                    val bb = (m0 * (1f + (cb / cm - 1f) * tw)).coerceIn(0.45f, 1f)
                    modPx[j * mw + i] = Color.rgb((br * 255f).toInt(), (bg * 255f).toInt(), (bb * 255f).toInt())
                }
            }
        }
        val modB = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888).apply { setPixels(modPx, 0, mw, 0, 0, mw, mh) }
        val lightB = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888).apply { setPixels(lightPx, 0, mw, 0, 0, mw, mh) }

        // 高分辨率轮廓蒙版：语义掩码 × 折边前景遮挡（领口/门襟/深褶压在图案前）
        val os = if (fast) 96 else 256
        val occPx = IntArray(os * os) { Color.WHITE }
        val fc = foldCut
        val shd = shade
        if (hasSem || (fc != null && shd != null)) {
            for (j in 0 until os) {
                val t = (j + 0.5) / os
                for (i in 0 until os) {
                    val s = (i + 0.5) / os
                    val p = h.map(s, t) ?: continue
                    var occ = occAt(p.x, p.y)
                    if (clip && fc != null && shd != null) {
                        val sx = p.x.toFloat() * shd.gw / photoW - 0.5f
                        val sy = p.y.toFloat() * shd.gh / photoH - 0.5f
                        // 投影已压暗，这里只做轻微削 alpha 露底（避免把图案抠出大洞）
                        // 遮挡裁切由「遮挡」开关独立控制，不跟表面融合强度变弱
                        val cut = sampleField(fc, sx, sy) * 0.18f
                        occ *= (1f - cut.coerceIn(0f, 0.18f))
                    }
                    occPx[j * os + i] = Color.argb((occ * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
                }
            }
        }
        val occB = Bitmap.createBitmap(os, os, Bitmap.Config.ARGB_8888).apply { setPixels(occPx, 0, os, 0, 0, os, os) }
        return Fit(lut, modB, lightB, occB)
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
