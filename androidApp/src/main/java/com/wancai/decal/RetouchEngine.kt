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
 *   3. 唇部区域：478 点外/内唇环多边形，口红按「相对色度平移 + 亮度比例缩放」半透明染色，
 *      目标色混入唇周肤色基调，5px 柔边羽化融入皮肤，保留全部唇纹与明暗层次；
 *      极端正侧面唇环自交时退回色度引导的软唇区，避免错位多边形戳出尖角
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
            changed = lipColor(cur, w, h, facePts, geo, skin, p) || changed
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
                        // 整体色度先按预设收敛（色卡颜色准确），再把被抹掉的局部血色与明暗起伏加回来
                        val yRoom = if (tonePreset.yShift >= 0f) 1f - Y / 255f else Y / 255f
                        val baseY = Y + tonePreset.yShift * k * yRoom.coerceIn(0f, 1f)
                        val effCb = (refCb + tonePreset.dCb + tonePreset.cb) * 0.5f
                        val effCr = (refCr + tonePreset.dCr + tonePreset.cr) * 0.5f
                        val baseCb = Cb + (effCb - Cb) * k
                        val baseCr = Cr + (effCr - Cr) * k
                        Y = baseY + (Y - refY) * k * 0.45f
                        Cb = baseCb + (Cb - refCb) * k * 0.55f
                        Cr = baseCr + (Cr - refCr) * k * 0.55f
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
     * 半透明口红：不再把唇部色度收敛到目标纯色，而是按「相对平移」叠加，让口红融进唇部皮肤：
     *   - 目标色先混入唇周肤色基调（16%），同一色号在不同肤色上呈色不同
     *   - 亮度按 yRatio 比例缩放，色度按 dCb/dCr 平移，100% 保留原唇血色、唇纹与高光
     *   - 6×6 超采样 ±2.5px 柔边 + smoothstep，唇缘薄、中央厚，自然过渡进皮肤
     *   - 内唇环扣口腔，张嘴不染牙齿
     */
    private fun lipColor(
        pix: IntArray, w: Int, h: Int, facePts: FloatArray, geo: FaceGeo?,
        skin: SkinMask?, p: RetouchParams,
    ): Boolean {
        val outer = LipGeo.polygon(facePts, w, h, geo, p, false) ?: return false
        // 极端正侧面唇环自交/翻转：改用色度引导的软唇区，避免多边形戳出尖角
        if (LipGeo.unreliable(outer)) return lipColorChroma(pix, w, h, facePts, skin, p)
        val inner = LipGeo.polygon(facePts, w, h, geo, p, true)
        var bx0 = w.toFloat(); var by0 = h.toFloat(); var bx1 = -1f; var by1 = -1f
        var cx = 0f; var cy = 0f
        val nv = outer.size / 2
        var i = 0
        while (i < outer.size) {
            val x = outer[i]; val y = outer[i + 1]
            if (x < bx0) bx0 = x; if (x > bx1) bx1 = x
            if (y < by0) by0 = y; if (y > by1) by1 = y
            cx += x; cy += y
            i += 2
        }
        cx /= nv; cy /= nv
        val pad = 8
        val x0 = max(0, bx0.toInt() - pad); val y0 = max(0, by0.toInt() - pad)
        val x1 = min(w - 1, bx1.toInt() + pad); val y1 = min(h - 1, by1.toInt() + pad)
        if (x1 <= x0 || y1 <= y0) return false

        // 唇周皮肤环带（外唇沿唇心方向外扩），用来取这个人的肤色基调
        val ringPush = max(5f, (bx1 - bx0) * 0.07f)
        val skinPoly = FloatArray(outer.size)
        i = 0
        while (i < outer.size) {
            val dx = outer[i] - cx; val dy = outer[i + 1] - cy
            val len = sqrt(dx * dx + dy * dy)
            val s = if (len > 0.01f) ringPush / len else 0f
            skinPoly[i] = outer[i] + dx * s
            skinPoly[i + 1] = outer[i + 1] + dy * s
            i += 2
        }

        val tr = (p.lipColor ushr 16 and 0xFF).toFloat()
        val tg = (p.lipColor ushr 8 and 0xFF).toFloat()
        val tb = (p.lipColor and 0xFF).toFloat()
        var tY = 0.299f * tr + 0.587f * tg + 0.114f * tb
        var tCb = -0.168736f * tr - 0.331264f * tg + 0.5f * tb + 128f
        var tCr = 0.5f * tr - 0.418688f * tg - 0.081312f * tb + 128f
        val kMax = p.lipColorStrength.coerceIn(0f, 1f)
        val bw = x1 - x0 + 1
        val alpha = FloatArray(bw * (y1 - y0 + 1))

        var sumLY = 0f; var sumLCb = 0f; var sumLCr = 0f; var sumLA = 0f
        var sumSY = 0f; var sumSCb = 0f; var sumSCr = 0f; var sumSA = 0f
        val nearX0 = bx0.toInt() - 3; val nearX1 = bx1.toInt() + 3
        val nearY0 = by0.toInt() - 3; val nearY1 = by1.toInt() + 3

        // 6×6 超采样（±2.5px）：唇内求软覆盖率，唇外环带求肤色基调
        for (y in y0..y1) {
            for (x in x0..x1) {
                var a = 0f
                if (x >= nearX0 && x <= nearX1 && y >= nearY0 && y <= nearY1) {
                    var hits = 0
                    for (sy in 0 until 6) {
                        val py = y - 2.5f + (sy + 0.5f) * (5f / 6f)
                        for (sx in 0 until 6) {
                            val px = x - 2.5f + (sx + 0.5f) * (5f / 6f)
                            if (LipGeo.inside(outer, px, py) && (inner == null || !LipGeo.inside(inner, px, py))) hits++
                        }
                    }
                    a = hits / 36f
                    alpha[(y - y0) * bw + (x - x0)] = a
                }
                val c = pix[y * w + x]
                val r = (c ushr 16 and 0xFF).toFloat()
                val g = (c ushr 8 and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val yc = 0.299f * r + 0.587f * g + 0.114f * b
                val cb = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                val cr = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
                if (a > 0f) {
                    sumLY += a * yc; sumLCb += a * cb; sumLCr += a * cr; sumLA += a
                } else if (LipGeo.inside(skinPoly, x + 0.5f, y + 0.5f)) {
                    val sw = FaceProtect.chromaWeight(yc, cb, cr)
                    if (sw > 0.01f) {
                        sumSY += sw * yc; sumSCb += sw * cb; sumSCr += sw * cr; sumSA += sw
                    }
                }
            }
        }
        if (sumLA <= 0f) return false
        val refY = sumLY / sumLA
        val refCb = sumLCb / sumLA
        val refCr = sumLCr / sumLA
        if (sumSA > 1f) {
            val skinY = sumSY / sumSA
            val skinCb = sumSCb / sumSA
            val skinCr = sumSCr / sumSA
            // 同一支口红带上个人肤色基调，不浮在皮肤表面
            tY = tY * 0.90f + skinY * 0.10f
            tCb = tCb * 0.84f + skinCb * 0.16f
            tCr = tCr * 0.84f + skinCr * 0.16f
        }
        val dCb = (tCb - refCb).coerceIn(-50f, 50f)
        val dCr = (tCr - refCr).coerceIn(-50f, 70f)
        val yRatio = (tY / max(refY, 30f)).coerceIn(0.55f, 1.60f)

        val out = pix.copyOf()
        for (y in y0..y1) {
            for (x in x0..x1) {
                val cov = alpha[(y - y0) * bw + (x - x0)]
                if (cov <= 0f) continue
                val sm = cov * cov * (3f - 2f * cov) // 唇缘薄、中央厚
                val k = kMax * sm
                val c = pix[y * w + x]
                val r = (c ushr 16 and 0xFF).toFloat()
                val g = (c ushr 8 and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val y0c = 0.299f * r + 0.587f * g + 0.114f * b
                val cb0 = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                val cr0 = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
                // 相对缩放 + 平移：保留 100% 原唇明暗、唇纹与血色变化
                val Y = y0c * (1f + (yRatio - 1f) * k)
                val Cb = cb0 + dCb * k
                val Cr = cr0 + dCr * k
                out[y * w + x] = (0xFF shl 24) or
                    ((Y + 1.402f * (Cr - 128f)).roundToInt().coerceIn(0, 255) shl 16) or
                    ((Y - 0.344136f * (Cb - 128f) - 0.714136f * (Cr - 128f)).roundToInt().coerceIn(0, 255) shl 8) or
                    (Y + 1.772f * (Cb - 128f)).roundToInt().coerceIn(0, 255)
            }
        }
        System.arraycopy(out, 0, pix, 0, out.size)
        return true
    }

    /**
     * 极端正侧面（约 >80°）唇环自交时的兜底：不信任错位多边形，
     * 在关键点估计的嘴部窗口内，用「比唇周皮肤更红更暗 + 皮肤掩码」找真实唇区，
     * 再按相对色度平移上色，形状完全由唇部自身色度决定，不会戳出尖角。
     */
    private fun lipColorChroma(
        pix: IntArray, w: Int, h: Int, facePts: FloatArray, skin: SkinMask?, p: RetouchParams,
    ): Boolean {
        if (skin == null) return false
        val ids = LipGeo.OUTER + LipGeo.INNER
        val xs = FloatArray(ids.size)
        val ys = FloatArray(ids.size)
        for (i in ids.indices) {
            xs[i] = facePts[ids[i] * 3] * w
            ys[i] = facePts[ids[i] * 3 + 1] * h
        }
        xs.sort(); ys.sort()
        val q = ids.size / 10
        val bx0 = xs[q]; val bx1 = xs[ids.size - 1 - q]
        val by0 = ys[q]; val by1 = ys[ids.size - 1 - q]
        val cx = (bx0 + bx1) * 0.5f
        val cy = (by0 + by1) * 0.5f
        val rx = max(10f, (bx1 - bx0) * 0.62f)
        val ry = max(8f, (by1 - by0) * 0.82f)
        val x0 = max(0, (cx - rx * 1.7f).toInt())
        val y0 = max(0, (cy - ry * 1.7f).toInt())
        val x1 = min(w - 1, (cx + rx * 1.7f).toInt())
        val y1 = min(h - 1, (cy + ry * 1.7f).toInt())
        if (x1 <= x0 || y1 <= y0) return false

        // 先用窗口外环带（椭圆 1.05~1.7 倍）估计唇周肤色基调
        var sY = 0f; var sCb = 0f; var sCr = 0f; var sA = 0f
        for (y in y0..y1) {
            for (x in x0..x1) {
                val u = (x + 0.5f - cx) / rx
                val v = (y + 0.5f - cy) / ry
                val r2 = u * u + v * v
                if (r2 < 1.05f || r2 > 2.9f) continue
                val sm = skin.sample((x + 0.5f) / w, (y + 0.5f) / h)
                if (sm < 0.5f) continue
                val c = pix[y * w + x]
                val r = (c ushr 16 and 0xFF).toFloat()
                val g = (c ushr 8 and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val yc = 0.299f * r + 0.587f * g + 0.114f * b
                val cb = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                val cr = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
                val cw = FaceProtect.chromaWeight(yc, cb, cr)
                if (cw <= 0.01f) continue
                sY += cw * yc; sCb += cw * cb; sCr += cw * cr; sA += cw
            }
        }
        if (sA <= 1f) return false
        val skinY = sY / sA; val skinCb = sCb / sA; val skinCr = sCr / sA

        val tr = (p.lipColor ushr 16 and 0xFF).toFloat()
        val tg = (p.lipColor ushr 8 and 0xFF).toFloat()
        val tb = (p.lipColor and 0xFF).toFloat()
        var tY = 0.299f * tr + 0.587f * tg + 0.114f * tb
        var tCb = -0.168736f * tr - 0.331264f * tg + 0.5f * tb + 128f
        var tCr = 0.5f * tr - 0.418688f * tg - 0.081312f * tb + 128f
        tY = tY * 0.90f + skinY * 0.10f
        tCb = tCb * 0.84f + skinCb * 0.16f
        tCr = tCr * 0.84f + skinCr * 0.16f
        val dY = (tY - skinY).coerceIn(-35f, 35f)
        val dCb = (tCb - skinCb).coerceIn(-50f, 50f)
        val dCr = (tCr - skinCr).coerceIn(-50f, 70f)
        val kMax = p.lipColorStrength.coerceIn(0f, 1f)

        val out = pix.copyOf()
        var any = false
        for (y in y0..y1) {
            for (x in x0..x1) {
                val u = (x + 0.5f - cx) / rx
                val v = (y + 0.5f - cy) / ry
                val r2 = u * u + v * v
                if (r2 > 1.45f) continue
                val sm = skin.sample((x + 0.5f) / w, (y + 0.5f) / h)
                if (sm < 0.25f) continue
                val c = pix[y * w + x]
                val r = (c ushr 16 and 0xFF).toFloat()
                val g = (c ushr 8 and 0xFF).toFloat()
                val b = (c and 0xFF).toFloat()
                val yc = 0.299f * r + 0.587f * g + 0.114f * b
                val cb = -0.168736f * r - 0.331264f * g + 0.5f * b + 128f
                val cr = 0.5f * r - 0.418688f * g - 0.081312f * b + 128f
                val redness = (cr - skinCr) - 0.12f * (cb - skinCb)
                val darkness = skinY - yc
                val chroma = smoothstep(2f, 14f, redness) * smoothstep(0f, 18f, darkness)
                val space = smoothstep(1.45f, 0.40f, r2)
                val k = kMax * chroma * space * sm
                if (k <= 0.001f) continue
                any = true
                val Y = yc + dY * 0.35f * k
                val Cb = cb + dCb * 0.75f * k
                val Cr = cr + dCr * 0.75f * k
                out[y * w + x] = (0xFF shl 24) or
                    ((Y + 1.402f * (Cr - 128f)).roundToInt().coerceIn(0, 255) shl 16) or
                    ((Y - 0.344136f * (Cb - 128f) - 0.714136f * (Cr - 128f)).roundToInt().coerceIn(0, 255) shl 8) or
                    (Y + 1.772f * (Cb - 128f)).roundToInt().coerceIn(0, 255)
            }
        }
        if (!any) return false
        System.arraycopy(out, 0, pix, 0, out.size)
        return true
    }

    private fun smoothstep(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
