package com.wancai.decal

import android.graphics.Bitmap
import com.wancai.decal.shared.FaceGeo
import com.wancai.decal.shared.FaceProtect
import com.wancai.decal.shared.LipGeo
import com.wancai.decal.shared.RetouchGeo
import com.wancai.decal.shared.RetouchParams
import com.wancai.decal.shared.SkinTones
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 端侧人像美颜引擎（纯 CPU，后台线程调用；预览与导出共用同一套实现）。
 *
 * 处理链（顺序固定）：
 *   1. 五官液化：基于 FaceMesh 478 点的高斯位移场，双线性反向采样（只在人脸 ROI 内）
 *   2. 皮肤区域：5×5 双边保边磨皮 + YCbCr 匀肤/美白 + 肤色预设换色（只作用于皮肤掩码）
 *   3. 唇部区域：478 点外/内唇环多边形填充，把嘴唇换成指定纯色（3×3 超采样抗锯齿）
 *
 * 所有强度都乘以皮肤掩码（或高斯权重），由参数 0..1 线性控制；参数全 0 直接返回原图引用。
 */
object RetouchEngine {

    /** 预览处理分辨率上限（长边）：超过就缩小处理，保证拖滑杆时能在几百毫秒内出图。 */
    const val PREVIEW_MAX_SIDE = 1280

    fun apply(
        src: Bitmap,
        skin: SkinMask?,
        facePts: FloatArray?,
        params: RetouchParams,
        maxSide: Int,
    ): Bitmap {
        val p = params.clamped()
        if (p.isIdentity) return src
        if (src.width <= 0 || src.height <= 0) return src

        val srcW = src.width
        val srcH = src.height
        val longSide = max(srcW, srcH)
        val scale = if (longSide > maxSide) maxSide.toDouble() / longSide else 1.0
        val w = max(1, (srcW * scale).roundToInt())
        val h = max(1, (srcH * scale).roundToInt())

        val work = if (w != srcW || h != srcH) Bitmap.createScaledBitmap(src, w, h, true) else src
        val pix = IntArray(w * h)
        work.getPixels(pix, 0, w, 0, 0, w, h)
        if (work !== src) work.recycle()

        val geo: FaceGeo? = if (p.hasShape && facePts != null) RetouchGeo.from(facePts, srcW.toDouble(), srcH.toDouble()) else null

        // ---- 1. 五官液化 ----
        var cur = pix
        var changed = false
        if (geo != null) {
            val liquified = liquify(pix, w, h, geo, p, facePts)
            changed = changed || (liquified !== pix)
            cur = liquified
        }

        // ---- 2. 皮肤区域：磨皮 + 匀肤 + 美白 + 换肤色（眼球/眉毛/胡须/牙齿受保护）----
        if (p.hasTone && skin != null) {
            val zones = FaceProtect.Zones.from(facePts, w, h, geo, p)
            changed = tone(cur, w, h, skin, zones, p) || changed
        }

        // ---- 3. 唇部区域：纯色唇色 ----
        if (p.lipColor != 0 && p.lipColorStrength > 0f && facePts != null) {
            changed = lipColor(cur, w, h, facePts, geo, p) || changed
        }

        if (!changed) return src
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(cur, 0, w, 0, 0, w, h)
        return out
    }

    // ---------------------------------------------------------------- 五官液化

    private fun liquify(
        pix: IntArray, w: Int, h: Int, geo: FaceGeo, p: RetouchParams, facePts: FloatArray?,
    ): IntArray {
        val box = facePts?.let { RetouchGeo.faceBox(it, 0.45f) } ?: return pix
        val x0 = max(0, (box[0] * w).toInt() - 2)
        val y0 = max(0, (box[1] * h).toInt() - 2)
        val x1 = min(w - 1, (box[2] * w).toInt() + 2)
        val y1 = min(h - 1, (box[3] * h).toInt() + 2)
        if (x1 <= x0 || y1 <= y0) return pix

        val out = pix.copyOf()
        val off = FloatArray(2)
        for (y in y0..y1) {
            val v = ((y + 0.5) / h).toFloat()
            for (x in x0..x1) {
                val u = ((x + 0.5) / w).toFloat()
                RetouchGeo.sampleOffset(geo, p, u.toDouble(), v.toDouble(), off)
                val dx = off[0]
                val dy = off[1]
                if (dx == 0f && dy == 0f) continue
                if ((dx * w) * (dx * w) + (dy * h) * (dy * h) < 0.0025f) continue // 位移 < 0.05px 忽略
                val sx = (u + dx) * w - 0.5f
                val sy = (v + dy) * h - 0.5f
                if (sx < 0f || sy < 0f || sx > w - 1f || sy > h - 1f) continue
                out[y * w + x] = bilinear(pix, w, h, sx, sy)
            }
        }
        return out
    }

    private fun bilinear(pix: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        val xi = x.toInt()
        val yi = y.toInt()
        val x1 = min(xi + 1, w - 1)
        val y1 = min(yi + 1, h - 1)
        val fx = x - xi
        val fy = y - yi
        val c00 = pix[yi * w + xi]
        val c10 = pix[yi * w + x1]
        val c01 = pix[y1 * w + xi]
        val c11 = pix[y1 * w + x1]
        val w00 = (1f - fx) * (1f - fy)
        val w10 = fx * (1f - fy)
        val w01 = (1f - fx) * fy
        val w11 = fx * fy
        val r = ((c00 ushr 16 and 0xFF) * w00 + (c10 ushr 16 and 0xFF) * w10 + (c01 ushr 16 and 0xFF) * w01 + (c11 ushr 16 and 0xFF) * w11).roundToInt()
        val g = ((c00 ushr 8 and 0xFF) * w00 + (c10 ushr 8 and 0xFF) * w10 + (c01 ushr 8 and 0xFF) * w01 + (c11 ushr 8 and 0xFF) * w11).roundToInt()
        val b = ((c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 + (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11).roundToInt()
        return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }

    // ---------------------------------------------------------------- 磨皮 + 匀肤 + 美白

    private fun tone(
        pix: IntArray, w: Int, h: Int, skin: SkinMask, zones: FaceProtect.Zones?, p: RetouchParams,
    ): Boolean {
        // 皮肤包围盒（在 256 掩码上扫，映射回工作分辨率）
        var mx0 = skin.w; var my0 = skin.h; var mx1 = -1; var my1 = -1
        for (my in 0 until skin.h) {
            for (mx in 0 until skin.w) {
                if ((skin.alpha[my * skin.w + mx].toInt() and 0xFF) >= 24) {
                    if (mx < mx0) mx0 = mx
                    if (mx > mx1) mx1 = mx
                    if (my < my0) my0 = my
                    if (my > my1) my1 = my
                }
            }
        }
        if (mx1 < 0) return false
        val x0 = max(0, (mx0.toFloat() / skin.w * w).toInt() - 2)
        val y0 = max(0, (my0.toFloat() / skin.h * h).toInt() - 2)
        val x1 = min(w - 1, ((mx1 + 1).toFloat() / skin.w * w).toInt() + 2)
        val y1 = min(h - 1, ((my1 + 1).toFloat() / skin.h * h).toInt() + 2)

        // 皮肤参考色（YCbCr 均值），供匀肤收敛用
        var sumY = 0.0; var sumCb = 0.0; var sumCr = 0.0; var cnt = 0
        for (y in y0..y1 step 2) {
            val v = (y + 0.5f) / h
            for (x in x0..x1 step 2) {
                val u = (x + 0.5f) / w
                if (skin.sample(u, v) < 0.5f) continue
                val c = pix[y * w + x]
                val r = (c ushr 16 and 0xFF).toFloat()
                val g = (c ushr 8 and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val yy = 0.299f * r + 0.587f * g + 0.114f * b
                val cbv = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                val crv = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
                val wgt = FaceProtect.chromaWeight(yy, cbv, crv)
                if (wgt < 0.3f) continue
                sumY += yy * wgt
                sumCb += cbv * wgt
                sumCr += crv * wgt
                cnt++
            }
        }
        if (cnt == 0) return false
        val refY = (sumY / cnt).toFloat()
        val refCb = (sumCb / cnt).toFloat()
        val refCr = (sumCr / cnt).toFloat()

        val smoothK = p.smooth
        val whitenK = p.whiten
        val evenK = p.even
        val tonePreset = SkinTones.of(p.skinTone)
        val toneK = if (tonePreset != null) p.skinToneStrength * 0.90f else 0f
        val out = pix.copyOf()

        for (y in y0..y1) {
            val v = (y + 0.5f) / h
            for (x in x0..x1) {
                val u = (x + 0.5f) / w
                val m0 = skin.sample(u, v)
                if (m0 < 0.02f) continue
                var c = pix[y * w + x]
                var r = (c ushr 16 and 0xFF).toFloat()
                var g = (c ushr 8 and 0xFF).toFloat()
                var b = (c and 0xFF).toFloat()
                // 五官几何 + 肤色色度双保护：眼球/眉毛/胡子/牙齿不参与任何肤色处理
                val yRaw = 0.299f * r + 0.587f * g + 0.114f * b
                val cbRaw = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                val crRaw = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
                val m = m0 * FaceProtect.chromaWeight(yRaw, cbRaw, crRaw) *
                    (zones?.keep(u, v, x.toFloat(), y.toFloat()) ?: 1f)
                if (m < 0.01f) continue

                // ---- 双边磨皮 5×5（保边：色彩差越大权重越小，眉毛/发际/轮廓自然不被糊）----
                if (smoothK > 0f) {
                    var wsum = 0f
                    var sr = 0f; var sg = 0f; var sb = 0f
                    val y0n = max(0, y - 2); val y1n = min(h - 1, y + 2)
                    val x0n = max(0, x - 2); val x1n = min(w - 1, x + 2)
                    for (yy in y0n..y1n) {
                        val dy2 = (yy - y).toFloat() * (yy - y)
                        for (xx in x0n..x1n) {
                            val c2 = pix[yy * w + xx]
                            val cr = (c2 ushr 16 and 0xFF).toFloat()
                            val cg = (c2 ushr 8 and 0xFF).toFloat()
                            val cb = (c2 and 0xFF).toFloat()
                            val dx2 = (xx - x).toFloat() * (xx - x)
                            val dr = cr - r; val dg = cg - g; val db = cb - b
                            val colorD2 = dr * dr + dg * dg + db * db
                            // σs = 1.6px，σr = 26（0..255 空间）
                            val wgt = exp(-(dx2 + dy2) / (2f * 1.6f * 1.6f) - colorD2 / (2f * 26f * 26f))
                            wsum += wgt
                            sr += cr * wgt; sg += cg * wgt; sb += cb * wgt
                        }
                    }
                    if (wsum > 1e-6f) {
                        val k = smoothK * m * 0.86f
                        r += (sr / wsum - r) * k
                        g += (sg / wsum - g) * k
                        b += (sb / wsum - b) * k
                    }
                }

                // ---- 匀肤 + 美白 + 换肤色（YCbCr，保留 Y 明暗层次）----
                if (whitenK > 0f || evenK > 0f || toneK > 0f) {
                    var Y = 0.299f * r + 0.587f * g + 0.114f * b
                    var Cb = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                    var Cr = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
                    if (whitenK > 0f) {
                        // 凉白不炸高光：越亮的地方提得越少
                        Y += whitenK * 42f * m * (1f - Y / 255f).coerceIn(0f, 1f)
                    }
                    if (evenK > 0f) {
                        val keep = 1f - evenK * 0.40f * m
                        Cb = refCb + (Cb - refCb) * keep
                        Cr = refCr + (Cr - refCr) * keep
                    }
                    if (tonePreset != null && toneK > 0f) {
                        val k = toneK * m
                        Cb += (tonePreset.cb - Cb) * k
                        Cr += (tonePreset.cr - Cr) * k
                        // 提亮按高光余量收敛，压暗按中间调收敛，避免高光过曝/暗部死黑
                        val yRoom = if (tonePreset.yShift >= 0f) 1f - Y / 255f else Y / 255f
                        Y += tonePreset.yShift * k * yRoom.coerceIn(0f, 1f)
                    }
                    r = Y + 1.402f * (Cr - 128f)
                    g = Y - 0.344136f * (Cb - 128f) - 0.714136f * (Cr - 128f)
                    b = Y + 1.772f * (Cb - 128f)
                }

                out[y * w + x] = (0xFF shl 24) or
                    (r.roundToInt().coerceIn(0, 255) shl 16) or
                    (g.roundToInt().coerceIn(0, 255) shl 8) or
                    b.roundToInt().coerceIn(0, 255)
            }
        }
        System.arraycopy(out, 0, pix, 0, out.size)
        return true
    }

    // ---------------------------------------------------------------- 纯色唇色

    /**
     * 纯色唇色：478 点外唇环填色、内唇环扣口腔，4×4 超采样（3px 范围）柔化边缘。
     * 在 YCbCr 空间换色度、保留原唇 70% 明暗起伏（唇纹/唇峰/高光不被抹平），
     * 避免直接 RGB 覆盖产生的「贴纸感」。
     */
    private fun lipColor(
        pix: IntArray, w: Int, h: Int, facePts: FloatArray, geo: FaceGeo?, p: RetouchParams,
    ): Boolean {
        val outer = LipGeo.polygon(facePts, w, h, geo, p, false) ?: return false
        val inner = LipGeo.polygon(facePts, w, h, geo, p, true)
        var bx0 = w.toFloat(); var by0 = h.toFloat(); var bx1 = -1f; var by1 = -1f
        var i = 0
        while (i < outer.size) {
            val x = outer[i]; val y = outer[i + 1]
            if (x < bx0) bx0 = x; if (x > bx1) bx1 = x
            if (y < by0) by0 = y; if (y > by1) by1 = y
            i += 2
        }
        val x0 = max(0, bx0.toInt() - 2); val y0 = max(0, by0.toInt() - 2)
        val x1 = min(w - 1, bx1.toInt() + 2); val y1 = min(h - 1, by1.toInt() + 2)
        if (x1 <= x0 || y1 <= y0) return false

        val tr = (p.lipColor ushr 16 and 0xFF).toFloat()
        val tg = (p.lipColor ushr 8 and 0xFF).toFloat()
        val tb = (p.lipColor and 0xFF).toFloat()
        val tY = 0.299f * tr + 0.587f * tg + 0.114f * tb
        val tCb = -0.168736f * tr - 0.331264f * tg + 0.5f * tb + 128f
        val tCr = 0.5f * tr - 0.418688f * tg - 0.081312f * tb + 128f
        val kMax = p.lipColorStrength.coerceIn(0f, 1f)
        val bw = x1 - x0 + 1
        val alpha = FloatArray(bw * (y1 - y0 + 1))

        // 先求每像素软覆盖率与唇部参考亮度，保住自然明暗层次
        var sumAY = 0f
        var sumA = 0f
        for (y in y0..y1) {
            for (x in x0..x1) {
                var hits = 0
                for (sy in 0 until 4) {
                    val py = y - 1.25f + (sy + 0.5f) * 0.625f
                    for (sx in 0 until 4) {
                        val px = x - 1.25f + (sx + 0.5f) * 0.625f
                        if (LipGeo.inside(outer, px, py) && (inner == null || !LipGeo.inside(inner, px, py))) hits++
                    }
                }
                if (hits == 0) continue
                val a = hits / 16f
                alpha[(y - y0) * bw + (x - x0)] = a
                val c = pix[y * w + x]
                sumAY += a * (0.299f * (c ushr 16 and 0xFF) + 0.587f * (c ushr 8 and 0xFF) + 0.114f * (c and 0xFF))
                sumA += a
            }
        }
        if (sumA <= 0f) return false
        val refY = sumAY / sumA

        val out = pix.copyOf()
        for (y in y0..y1) {
            for (x in x0..x1) {
                val a = alpha[(y - y0) * bw + (x - x0)]
                if (a <= 0f) continue
                val k = kMax * a
                val c = pix[y * w + x]
                val r = (c ushr 16 and 0xFF).toFloat()
                val g = (c ushr 8 and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val y0c = 0.299f * r + 0.587f * g + 0.114f * b
                val cb0 = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                val cr0 = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
                // 目标亮度叠加原唇明暗起伏（70%），色度以目标色为主并留 8% 原色差
                val targetY = tY + (y0c - refY) * 0.70f
                val Y = y0c + (targetY - y0c) * k
                val Cb = cb0 + (tCb - cb0) * k * 0.92f
                val Cr = cr0 + (tCr - cr0) * k * 0.92f
                out[y * w + x] = (0xFF shl 24) or
                    ((Y + 1.402f * (Cr - 128f)).roundToInt().coerceIn(0, 255) shl 16) or
                    ((Y - 0.344136f * (Cb - 128f) - 0.714136f * (Cr - 128f)).roundToInt().coerceIn(0, 255) shl 8) or
                    (Y + 1.772f * (Cb - 128f)).roundToInt().coerceIn(0, 255)
            }
        }
        System.arraycopy(out, 0, pix, 0, out.size)
        return true
    }
}
