package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 自动透视贴合的单平面估计结果：
 *   quad      贴花框在图像像素里的四角（TL,TR,BR,BL）——该四边形是平面上一个「欧氏矩形」的透视投影
 *   normal    相机系平面法线（q = ((x-cx)/f, (y-cy)/f, 1)，n·q>0）
 *   tiltDeg   法线与视线夹角（0 = 正对画面）
 *   cov       RANSAC 内点 / 框内有效深度点
 *   centerIn  画面中心 20% 窗口内属于该平面的比例
 *   rms       内点残差 std / 深度跨度
 */
class PlaneFitResult(
    val quad: List<Pt>,
    val normal: DoubleArray,
    val tiltDeg: Double,
    val cov: Double,
    val centerIn: Double,
    val rms: Double,
)

class PlaneAttempt(val fit: PlaneFitResult?, val message: String)

/** 街景「地面/主平面」自动贴合结果（云台水平、地平线允许入画）。 */
class GroundAttempt(val fit: PlaneFitResult?, val message: String)

/**
 * 贴花「自动按画面 3D 透视贴合」：
 *   1) 对框内深度（深度模型输出 = 相对逆深度，平面上线性）做单平面 RANSAC + 重拟合，得平面
 *      d = c0*ux + c1*vy + c2，法线 n = normalize(c0*f/W, c1*f/H, c2)（与 FoldGeom 同口径，f=0.8W）
 *   2) 判据：覆盖 cov、中心窗口 centerIn、残差 rms、倾角 tilt、画面四角 n·q>0.1（地平线不入画）
 *   3) 在平面坐标 (U,V)（U=ud·q/(n·q) 向右、V=vd·q/(n·q) 向上）里取内点 1%~99% 分位的外接矩形，
 *      投影回图像得透视梯形；若角点出画则绕中心等比内缩到画面内
 *   不满足判据返回 null（调用方保留默认整图框/单应，行为不变）。
 */
object PlaneFit {
    private const val RANSAC_ITERS = 1000
    /** RANSAC 迭代只在 ≤16k 抽样点上算（内点/重拟合仍用全量）→ 手机/模拟器都是几十 ms 级。 */
    private const val RANSAC_CAP = 16384
    /** 内点容差 = 3% 深度跨度：真机模型在平面上的残差实测 ~2–3% 平面深度（玻璃幕墙 0.05~0.08 / 2.6）。 */
    private const val TAU_FRAC = 0.03
    private const val MIN_VALID = 200
    private const val MIN_COV = 0.45
    private const val MIN_CENTER = 0.45
    /** 画面中心像素相对平面值的宽容差（×平面中心深度）：墙上的浅起伏/拟合残差放过，前景物体（差几个数量级）必拒。 */
    private const val CENTER_REL = 0.10
    private const val MAX_RMS = 0.05
    private const val MIN_TILT_DEG = 2.0
    private const val MAX_TILT_DEG = 60.0
    private const val MARGIN = 0.03

    fun detect(depth: DepthData, imgW: Double, imgH: Double, quad: List<Pt>): PlaneAttempt {
        val dw = depth.width
        val dh = depth.height
        if (dw <= 1 || dh <= 1 || imgW <= 0 || imgH <= 0 || quad.size != 4) {
            return PlaneAttempt(null, "bad-size")
        }
        if (depth.values.size < dw * dh) return PlaneAttempt(null, "bad-data")

        // ---- 1) 采样框内有效深度点 ----
        val qd = quad.map { Pt(it.x * dw / imgW, it.y * dh / imgH) }
        val cap = dw * dh
        val xs = DoubleArray(cap)
        val ys = DoubleArray(cap)
        val zs = DoubleArray(cap)
        var n = 0
        for (yy in 0 until dh) {
            val cy = yy + 0.5
            val yImg = cy * imgH / dh
            for (xx in 0 until dw) {
                val cx = xx + 0.5
                if (!QuadGeom.inside(cx, cy, qd)) continue
                val z = depth.values[yy * dw + xx].toDouble()
                if (z <= 1e-3) continue
                xs[n] = cx * imgW / dw
                ys[n] = yImg
                zs[n] = z
                n++
            }
        }
        if (n < MIN_VALID) return PlaneAttempt(null, "few-valid n=$n")

        val ux = DoubleArray(n) { xs[it] / imgW - 0.5 }
        val vy = DoubleArray(n) { ys[it] / imgH - 0.5 }
        val sorted = zs.copyOf(n).also { it.sort() }
        val rng = max(percentile(sorted, 0.95) - percentile(sorted, 0.05), 1e-6)
        val tau = max(TAU_FRAC * rng, 0.006)

        // ---- 2) 单平面 RANSAC + 重拟合（迭代用抽样子集，判据/重拟合用全量） ----
        val step = if (n > RANSAC_CAP) (n + RANSAC_CAP - 1) / RANSAC_CAP else 1
        val ns = (n + step - 1) / step
        val c = if (step == 1) {
            ransacPlane(ux, vy, zs, n, tau)
        } else {
            ransacPlane(
                DoubleArray(ns) { ux[it * step] },
                DoubleArray(ns) { vy[it * step] },
                DoubleArray(ns) { zs[it * step] }, ns, tau,
            )
        } ?: return PlaneAttempt(null, "ransac-fail n=$n")
        var c0 = c[0]; var c1 = c[1]; var c2 = c[2]
        var nIn = 0
        var sq = 0.0
        val inlier = BooleanArray(n)
        repeat(4) {
            nIn = 0; sq = 0.0
            for (i in 0 until n) {
                val r = zs[i] - (c0 * ux[i] + c1 * vy[i] + c2)
                if (abs(r) < tau) {
                    inlier[i] = true; nIn++
                } else inlier[i] = false
            }
            if (nIn >= 6) {
                val re = fitPlane(ux, vy, zs, inlier, n) ?: return PlaneAttempt(null, "refit-fail")
                c0 = re[0]; c1 = re[1]; c2 = re[2]
            }
        }
        nIn = 0; sq = 0.0
        for (i in 0 until n) {
            val r = zs[i] - (c0 * ux[i] + c1 * vy[i] + c2)
            if (abs(r) < tau) { inlier[i] = true; nIn++; sq += r * r } else inlier[i] = false
        }
        if (nIn < 50) return PlaneAttempt(null, "inliers=$nIn/$n")
        val cov = nIn.toDouble() / n
        val rms = sqrt(sq / nIn) / rng

        // 中心窗口（20%）内点比例 + 画面中心像素本身在平面上（避免落在前景物体/背景上）
        var cinTot = 0
        var cinIn = 0
        for (i in 0 until n) {
            if (xs[i] > imgW * 0.4 && xs[i] < imgW * 0.6 && ys[i] > imgH * 0.4 && ys[i] < imgH * 0.6) {
                cinTot++
                if (inlier[i]) cinIn++
            }
        }
        val centerIn = cinIn.toDouble() / max(cinTot, 1)
        val zc = sampleDepth(depth, imgW, imgH, imgW * 0.5, imgH * 0.5)
        val centerRes = abs(zc - c2)
        val centerTol = max(tau, CENTER_REL * abs(c2))

        // ---- 3) 法线与位姿 ----
        val f = FoldGeom.FOCAL_RATIO * imgW
        val nv = DoubleArray(3) { 0.0 }
        nv[0] = c0 * f / imgW; nv[1] = c1 * f / imgH; nv[2] = c2
        val nlen = sqrt(nv[0] * nv[0] + nv[1] * nv[1] + nv[2] * nv[2])
        if (nlen < 1e-12) return PlaneAttempt(null, "degenerate-normal")
        nv[0] /= nlen; nv[1] /= nlen; nv[2] /= nlen
        if (nv[2] < 0) { nv[0] = -nv[0]; nv[1] = -nv[1]; nv[2] = -nv[2] }
        val tilt = Math.toDegrees(acos(nv[2].coerceIn(-1.0, 1.0)))

        val msg = "n=(%.3f,%.3f,%.3f) tilt=%.1f cov=%.2f centerIn=%.2f rms=%.3f (nIn=$nIn/$n cRes=%.4f tau=%.3f cTol=%.3f)".format(
            nv[0], nv[1], nv[2], tilt, cov, centerIn, rms, centerRes, tau, centerTol
        )
        if (tilt < MIN_TILT_DEG) return PlaneAttempt(null, "flat | $msg")
        if (tilt > MAX_TILT_DEG) return PlaneAttempt(null, "too-oblique | $msg")
        if (cov < MIN_COV) return PlaneAttempt(null, "low-cov | $msg")
        if (centerIn < MIN_CENTER || centerRes > centerTol) return PlaneAttempt(null, "center-off-plane | $msg")
        if (rms > MAX_RMS) return PlaneAttempt(null, "curved | $msg")

        val cx = imgW * 0.5
        val cy = imgH * 0.5
        // 画面四角 n·q > 0.1：地平线不能进画面（否则平面坐标发散）
        val cornersPx = listOf(Pt(0.0, 0.0), Pt(imgW, 0.0), Pt(imgW, imgH), Pt(0.0, imgH))
        for (p in cornersPx) {
            if (dot(nv, qOf(p, cx, cy, f)) <= 0.1) return PlaneAttempt(null, "horizon | $msg")
        }

        // 平面内正交基：vd = 画面上方向投影到平面，ud = n × vd（向右）
        val eUp = doubleArrayOf(0.0, -1.0, 0.0)
        val vd = doubleArrayOf(
            eUp[0] - nv[0] * dot(nv, eUp),
            eUp[1] - nv[1] * dot(nv, eUp),
            eUp[2] - nv[2] * dot(nv, eUp),
        )
        val vlen = sqrt(dot(vd, vd))
        if (vlen < 1e-6) return PlaneAttempt(null, "degenerate-basis | $msg")
        scale(vd, 1.0 / vlen)
        val ud = cross(nv, vd)
        val ulen = sqrt(dot(ud, ud))
        if (ulen < 1e-6) return PlaneAttempt(null, "degenerate-basis | $msg")
        scale(ud, 1.0 / ulen)

        // ---- 4) 内点平面坐标 (U,V) 的 1%~99% 外接矩形 ----
        val us = DoubleArray(nIn)
        val vs = DoubleArray(nIn)
        var k = 0
        for (i in 0 until n) {
            if (!inlier[i]) continue
            val qq = qOf(Pt(xs[i], ys[i]), cx, cy, f)
            val den = dot(nv, qq)
            if (den <= 1e-4) continue
            us[k] = dot(ud, qq) / den
            vs[k] = dot(vd, qq) / den
            k++
        }
        if (k < 50) return PlaneAttempt(null, "few-uv | $msg")
        val su = us.copyOf(k).also { it.sort() }
        val sv = vs.copyOf(k).also { it.sort() }
        val ulo = percentile(su, 0.01); val uhi = percentile(su, 0.99)
        val vlo = percentile(sv, 0.01); val vhi = percentile(sv, 0.99)
        val uc = 0.5 * (ulo + uhi); val vc = 0.5 * (vlo + vhi)
        val hu = 0.5 * (uhi - ulo); val hv = 0.5 * (vhi - vlo)
        if (hu < 1e-6 || hv < 1e-6) return PlaneAttempt(null, "degenerate-rect | $msg")

        fun proj(s: Double): List<Pt>? {
            val uv = doubleArrayOf(uc - s * hu, uc + s * hu, uc + s * hu, uc - s * hu,
                vc + s * hv, vc + s * hv, vc - s * hv, vc - s * hv) // TL,TR,BR,BL
            val out = ArrayList<Pt>(4)
            for (i in 0 until 4) {
                val u = uv[i]; val v = uv[4 + i]
                val qx = u * ud[0] + v * vd[0] + nv[0]
                val qy = u * ud[1] + v * vd[1] + nv[1]
                val qz = u * ud[2] + v * vd[2] + nv[2]
                if (qz <= 0.05) return null
                out.add(Pt(cx + f * qx / qz, cy + f * qy / qz))
            }
            return out
        }

        fun inside(pq: List<Pt>?): Boolean {
            if (pq == null) return false
            for (p in pq) {
                if (p.x < imgW * MARGIN || p.x > imgW * (1.0 - MARGIN) ||
                    p.y < imgH * MARGIN || p.y > imgH * (1.0 - MARGIN)
                ) return false
            }
            return true
        }

        val raw = proj(1.0)
        var quad: List<Pt>? = null
        if (inside(raw)) {
            quad = raw
        } else {
            var lo = 1e-4
            var hi = 1.0
            repeat(40) {
                val mid = 0.5 * (lo + hi)
                if (inside(proj(mid))) lo = mid else hi = mid
            }
            if (inside(proj(lo))) quad = proj(lo)
        }
        if (quad == null) return PlaneAttempt(null, "out-of-frame | $msg")
        // 退化/自交保护
        if (Homography.solve(quad) == null) return PlaneAttempt(null, "bad-quad | $msg")
        if (quad[0].x >= quad[1].x || quad[3].x >= quad[2].x ||
            quad[0].y >= quad[3].y || quad[1].y >= quad[2].y
        ) return PlaneAttempt(null, "bad-order | $msg")
        val area = polygonArea(quad)
        if (area < 0.05 * imgW * imgH) return PlaneAttempt(null, "small-quad | $msg")

        return PlaneAttempt(PlaneFitResult(quad, nv, tilt, cov, centerIn, rms), msg)
    }

    // ---------------------------------------------------------------- 地面/主平面（地平线入画）

    private const val G_Y0 = 0.42
    private const val G_MIN_COV = 0.35
    private const val G_MAX_RMS = 0.06
    private const val G_MIN_TILT = 15.0
    private const val G_MAX_TILT = 88.5
    /** 地平线在画面里的倾斜上限：tan(20°)。 */
    private const val G_MAX_ROLL = 0.364
    private const val G_MIN_AREA = 0.06
    private const val G_MIN_BOT = 0.82
    /** 平面内点块上沿与地平线（深度=0）的距离范围（×图高）：接地平线的地面贴近 0；人像胸像等近景主体远离（>0.3）。 */
    private const val G_GAP_LO = -0.06
    private const val G_GAP_HI = 0.24

    /**
     * 街景/桌面这类「地平线入画、主平面不全占画面」的自动透视贴合（PlaneFit 拒绝后调用）。
     * 与 PlaneFit 的差别：不要求中心窗口在平面上、允许地平线入画；只认深度朝下递增（c1>0）的朝下面，
     * 并要求水平消失线贴近内点块上沿（人像毛衣/胸口这类「贴图下方、梯度向下」的近景平面会被 gap 拒掉）。
     * 取最大内点连通块的图像轮廓四角（透视梯形）当贴花框；任何门禁失败返回 null。
     */
    fun detectGround(depth: DepthData, imgW: Double, imgH: Double): GroundAttempt {
        val dw = depth.width
        val dh = depth.height
        if (dw <= 1 || dh <= 1 || imgW <= 0 || imgH <= 0) return GroundAttempt(null, "bad-size")
        if (depth.values.size < dw * dh) return GroundAttempt(null, "bad-data")
        val y0 = (G_Y0 * dh).toInt().coerceIn(1, dh - 8)
        val cap = dw * dh
        val xs = DoubleArray(cap)
        val ys = DoubleArray(cap)
        val zs = DoubleArray(cap)
        var n = 0
        for (yy in y0 until dh) {
            val cy = yy + 0.5
            val yImg = cy * imgH / dh
            for (xx in 0 until dw) {
                val z = depth.values[yy * dw + xx].toDouble()
                if (z <= 1e-3) continue
                xs[n] = (xx + 0.5) * imgW / dw
                ys[n] = yImg
                zs[n] = z
                n++
            }
        }
        if (n < MIN_VALID) return GroundAttempt(null, "few-valid n=$n")
        val ux = DoubleArray(n) { xs[it] / imgW - 0.5 }
        val vy = DoubleArray(n) { ys[it] / imgH - 0.5 }
        val sorted = zs.copyOf(n).also { it.sort() }
        val rng = max(percentile(sorted, 0.95) - percentile(sorted, 0.05), 1e-6)
        val tau = max(TAU_FRAC * rng, 0.006)

        val step = if (n > RANSAC_CAP) (n + RANSAC_CAP - 1) / RANSAC_CAP else 1
        val ns = (n + step - 1) / step
        val c = if (step == 1) {
            ransacPlane(ux, vy, zs, n, tau)
        } else {
            ransacPlane(
                DoubleArray(ns) { ux[it * step] },
                DoubleArray(ns) { vy[it * step] },
                DoubleArray(ns) { zs[it * step] }, ns, tau,
            )
        } ?: return GroundAttempt(null, "ransac-fail n=$n")
        var c0 = c[0]
        var c1 = c[1]
        var c2 = c[2]
        val inlier = BooleanArray(n)
        repeat(4) {
            var cnt = 0
            for (i in 0 until n) {
                val r = zs[i] - (c0 * ux[i] + c1 * vy[i] + c2)
                if (abs(r) < tau) { inlier[i] = true; cnt++ } else inlier[i] = false
            }
            if (cnt >= 6) {
                val re = fitPlane(ux, vy, zs, inlier, n) ?: return GroundAttempt(null, "refit-fail")
                c0 = re[0]; c1 = re[1]; c2 = re[2]
            }
        }
        var nIn = 0
        var sq = 0.0
        for (i in 0 until n) {
            val r = zs[i] - (c0 * ux[i] + c1 * vy[i] + c2)
            if (abs(r) < tau) { inlier[i] = true; nIn++; sq += r * r } else inlier[i] = false
        }
        if (nIn < 50) return GroundAttempt(null, "inliers=$nIn/$n")
        val cov = nIn.toDouble() / n
        val rms = sqrt(sq / nIn) / rng

        val f = FoldGeom.FOCAL_RATIO * imgW
        val nv = doubleArrayOf(c0 * f / imgW, c1 * f / imgH, c2)
        val nlen = sqrt(dot(nv, nv))
        if (nlen < 1e-12) return GroundAttempt(null, "degenerate-normal")
        scale(nv, 1.0 / nlen)
        if (nv[2] < 0) scale(nv, -1.0)
        val tilt = Math.toDegrees(acos(nv[2].coerceIn(-1.0, 1.0)))
        val msg = "n=(%.3f,%.3f,%.3f) tilt=%.1f cov=%.2f rms=%.3f (nIn=$nIn/$n)".format(
            nv[0], nv[1], nv[2], tilt, cov, rms
        )
        // 地面：深度朝下递增（近处在下）→ c1>0；正对相机的墙/瓶子/桌面正对都不满足
        if (c1 <= 1e-9) return GroundAttempt(null, "not-ground | $msg")
        if (tilt < G_MIN_TILT || tilt > G_MAX_TILT) return GroundAttempt(null, "tilt | $msg")
        if (cov < G_MIN_COV) return GroundAttempt(null, "low-cov | $msg")
        if (rms > G_MAX_RMS) return GroundAttempt(null, "curved | $msg")
        // 地平线（d=0）在画面里的倾斜：地面应大致水平（相机滚转 ≤20°）
        if (abs(c0 * imgH / (c1 * imgW)) > G_MAX_ROLL) return GroundAttempt(null, "rolled-horizon | $msg")
        val yhNorm = 0.5 - c2 / c1

        // 内点掩码（下半部 → 最大 4 连通块）
        val mask = BooleanArray(cap)
        var cinIn = 0
        var cinTot = 0
        for (yy in y0 until dh) {
            val vyi = (yy + 0.5) / dh - 0.5
            val inCenterY = abs((yy + 0.5) / dh - 0.5) <= 0.1
            for (xx in 0 until dw) {
                val inCenter = inCenterY && abs((xx + 0.5) / dw - 0.5) <= 0.1
                if (inCenter) cinTot++
                val z = depth.values[yy * dw + xx].toDouble()
                if (z <= 1e-3) continue
                val uxi = (xx + 0.5) / dw - 0.5
                if (abs(z - (c0 * uxi + c1 * vyi + c2)) < tau) {
                    mask[yy * dw + xx] = true
                    if (inCenter) cinIn++
                }
            }
        }
        val best = IntArray(cap)
        var bestN = 0
        val q = IntArray(cap)
        for (idx in 0 until cap) {
            if (!mask[idx]) continue
            mask[idx] = false
            var qh = 0
            var qt = 0
            q[qt++] = idx
            while (qh < qt) {
                val p = q[qh++]
                val px = p % dw
                val py = p / dw
                if (px > 0) {
                    val j = p - 1
                    if (mask[j]) { mask[j] = false; q[qt++] = j }
                }
                if (px < dw - 1) {
                    val j = p + 1
                    if (mask[j]) { mask[j] = false; q[qt++] = j }
                }
                if (py > y0) {
                    val j = p - dw
                    if (mask[j]) { mask[j] = false; q[qt++] = j }
                }
                if (py < dh - 1) {
                    val j = p + dw
                    if (mask[j]) { mask[j] = false; q[qt++] = j }
                }
            }
            if (qt > bestN) {
                bestN = qt
                q.copyInto(best, 0, 0, qt)
            }
        }
        if (bestN == 0) return GroundAttempt(null, "no-comp | $msg")
        val areaFrac = bestN.toDouble() / cap
        if (areaFrac < G_MIN_AREA) return GroundAttempt(null, "small-comp | $msg")
        var minY = dh - 1
        var maxY = 0
        var sTL = Double.MAX_VALUE
        var sTR = Double.MAX_VALUE
        var sBR = Double.MAX_VALUE
        var sBL = Double.MAX_VALUE
        var iTL = 0; var iTR = 0; var iBR = 0; var iBL = 0
        for (k in 0 until bestN) {
            val p = best[k]
            val px = p % dw
            val py = p / dw
            if (py < minY) minY = py
            if (py > maxY) maxY = py
            val X = (px + 0.5) / dw
            val Y = (py + 0.5) / dh
            val a = X + Y
            if (a < sTL) { sTL = a; iTL = p }
            val b = -X + Y
            if (b < sTR) { sTR = b; iTR = p }
            val cc = -X - Y
            if (cc < sBR) { sBR = cc; iBR = p }
            val dd = X - Y
            if (dd < sBL) { sBL = dd; iBL = p }
        }
        val topNorm = minY.toDouble() / dh
        val botNorm = (maxY + 1.0) / dh
        if (botNorm < G_MIN_BOT) return GroundAttempt(null, "not-to-bottom | $msg")
        val gap = topNorm - yhNorm
        if (gap < G_GAP_LO || gap > G_GAP_HI) {
            return GroundAttempt(null, "horizon-far gap=%.2f yh=%.2f | $msg".format(gap, yhNorm))
        }
        fun refine(idx: Int): Pt {
            val cxp = (idx % dw + 0.5) / dw
            val cyp = (idx / dw + 0.5) / dh
            var sx = 0.0
            var sy = 0.0
            var cnt = 0
            for (k in 0 until bestN) {
                val p = best[k]
                val X = (p % dw + 0.5) / dw
                val Y = (p / dw + 0.5) / dh
                if (abs(X - cxp) <= 0.02 && abs(Y - cyp) <= 0.02) {
                    sx += X; sy += Y; cnt++
                }
            }
            return Pt(sx / cnt * imgW, sy / cnt * imgH)
        }
        val tl = refine(iTL)
        val tr = refine(iTR)
        val br = refine(iBR)
        val bl = refine(iBL)
        val quad = listOf(tl, tr, br, bl)
        val area = polygonArea(quad)
        if (area < G_MIN_AREA * imgW * imgH) return GroundAttempt(null, "small-quad | $msg")
        fun cr(o: Pt, a: Pt, b: Pt): Double = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
        val cs = doubleArrayOf(cr(tl, tr, br), cr(tr, br, bl), cr(br, bl, tl), cr(bl, tl, tr))
        val sgn = if (cs[0] > 0) 1.0 else -1.0
        for (v in cs) if (v * sgn <= 0) return GroundAttempt(null, "bad-quad | $msg")
        if (tl.x >= tr.x || bl.x >= br.x || tl.y >= bl.y || tr.y >= br.y || bl.y < 0.86 * imgH || br.y < 0.86 * imgH) {
            return GroundAttempt(null, "bad-order | $msg")
        }
        val centerIn = if (cinTot > 0) cinIn.toDouble() / cinTot else 0.0
        return GroundAttempt(
            PlaneFitResult(quad, nv, tilt, cov, centerIn, rms),
            "ground n=(%.3f,%.3f,%.3f) tilt=%.1f cov=%.2f rms=%.3f area=%.2f gap=%.2f yh=%.2f quad=(%.1f,%.1f)(%.1f,%.1f)(%.1f,%.1f)(%.1f,%.1f)".format(
                nv[0], nv[1], nv[2], tilt, cov, rms, areaFrac, gap, yhNorm,
                tl.x, tl.y, tr.x, tr.y, br.x, br.y, bl.x, bl.y,
            ),
        )
    }

    // ---------------------------------------------------------------- 数学小工具（与 FoldDetect 同口径）

    private fun qOf(p: Pt, cx: Double, cy: Double, f: Double): DoubleArray =
        doubleArrayOf((p.x - cx) / f, (p.y - cy) / f, 1.0)

    private fun dot(a: DoubleArray, b: DoubleArray): Double = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun cross(a: DoubleArray, b: DoubleArray): DoubleArray = doubleArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0],
    )

    private fun scale(a: DoubleArray, s: Double) { a[0] *= s; a[1] *= s; a[2] *= s }

    private fun percentile(sorted: DoubleArray, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = p * (sorted.size - 1)
        val i = idx.toInt().coerceIn(0, sorted.size - 1)
        val j = min(i + 1, sorted.size - 1)
        val f = idx - i
        return sorted[i] * (1.0 - f) + sorted[j] * f
    }

    private fun polygonArea(p: List<Pt>): Double {
        var a = 0.0
        for (i in p.indices) {
            val q = p[(i + 1) % p.size]
            a += p[i].x * q.y - q.x * p[i].y
        }
        return abs(a) * 0.5
    }

    private fun sampleDepth(d: DepthData, imgW: Double, imgH: Double, x: Double, y: Double): Double {
        val dw = d.width
        val dh = d.height
        val fx = (x * dw / imgW - 0.5).coerceIn(0.0, dw - 1.001)
        val fy = (y * dh / imgH - 0.5).coerceIn(0.0, dh - 1.001)
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val tx = fx - x0
        val ty = fy - y0
        val i00 = y0 * dw + x0
        val v = d.values
        val a = v[i00].toDouble() * (1 - tx) + v[i00 + 1].toDouble() * tx
        val b = v[i00 + dw].toDouble() * (1 - tx) + v[i00 + dw + 1].toDouble() * tx
        return a * (1 - ty) + b * ty
    }

    // ponytail: 单平面 RANSAC 自带随机源，不与 FoldDetect 的私有双平面工具耦合；N 上限 ~200k、600 次迭代在手机上是几十 ms 级
    private fun ransacPlane(x: DoubleArray, y: DoubleArray, z: DoubleArray, n: Int, tau: Double): DoubleArray? {
        var seed = 0x9E3779B97F4A7C15uL
        fun next(bound: Int): Int {
            seed = seed * 6364136223846793005uL + 1442695040888963407uL
            return ((seed shr 33) % bound.toULong()).toInt()
        }
        var bestCount = 0
        var best = DoubleArray(3)
        val cur = DoubleArray(3)
        for (iter in 0 until RANSAC_ITERS) {
            val a = next(n)
            var b = next(n); var guard = 0
            while (b == a && guard++ < 8) b = next(n)
            var c = next(n); guard = 0
            while ((c == a || c == b) && guard++ < 8) c = next(n)
            if (a == b || b == c || a == c) continue
            val pl = solve3(
                x[a], y[a], 1.0, x[b], y[b], 1.0, x[c], y[c], 1.0,
                z[a], z[b], z[c],
            ) ?: continue
            var cnt = 0
            for (i in 0 until n) {
                if (abs(z[i] - (pl[0] * x[i] + pl[1] * y[i] + pl[2])) < tau) cnt++
            }
            if (cnt > bestCount) {
                bestCount = cnt
                cur[0] = pl[0]; cur[1] = pl[1]; cur[2] = pl[2]
                best = cur.copyOf()
            }
        }
        return if (bestCount >= 6) best else null
    }

    private fun fitPlane(x: DoubleArray, y: DoubleArray, z: DoubleArray, mask: BooleanArray, n: Int): DoubleArray? {
        var sxx = 0.0; var sxy = 0.0; var syy = 0.0
        var sx = 0.0; var sy = 0.0; var cnt = 0.0
        var sxz = 0.0; var syz = 0.0; var sz = 0.0
        for (i in 0 until n) {
            if (!mask[i]) continue
            val xi = x[i]; val yi = y[i]; val zi = z[i]
            sxx += xi * xi; sxy += xi * yi; syy += yi * yi
            sx += xi; sy += yi; cnt += 1.0
            sxz += xi * zi; syz += yi * zi; sz += zi
        }
        return solve3(sxx, sxy, sx, sxy, syy, sy, sx, sy, cnt, sxz, syz, sz)
    }

    private fun solve3(
        m00: Double, m01: Double, m02: Double,
        m10: Double, m11: Double, m12: Double,
        m20: Double, m21: Double, m22: Double,
        r0: Double, r1: Double, r2: Double,
    ): DoubleArray? {
        val det = det3(m00, m01, m02, m10, m11, m12, m20, m21, m22)
        if (abs(det) < 1e-12) return null
        val a = det3(r0, m01, m02, r1, m11, m12, r2, m21, m22) / det
        val b = det3(m00, r0, m02, m10, r1, m12, m20, r2, m22) / det
        val c = det3(m00, m01, r0, m10, m11, r1, m20, m21, r2) / det
        return doubleArrayOf(a, b, c)
    }

    private fun det3(
        a00: Double, a01: Double, a02: Double,
        a10: Double, a11: Double, a12: Double,
        a20: Double, a21: Double, a22: Double,
    ): Double = a00 * (a11 * a22 - a12 * a21) -
        a01 * (a10 * a22 - a12 * a20) +
        a02 * (a10 * a21 - a11 * a20)
}
