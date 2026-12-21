package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** 灰度图（0..255，FloatArray 行主序，左上原点）。用于吸附折线的图像梯度。 */
class GrayImage(val data: FloatArray, val width: Int, val height: Int)

/** 折角识别结果：fit=深度拟合线，snapped=边缘吸附后的线，均裁在贴花框内。 */
class FoldDetection(
    val quad: List<Pt>,
    val fit: Pair<Pt, Pt>,
    val snapped: Pair<Pt, Pt>,
    val cov2: Double,
    val ratio: Double,
    val lenf: Double,
    val pmin: Double,
    val cont: Double,
    val purity: Double,
    val score: Double,
    val tau: Double,
    val rng: Double,
    val c1: DoubleArray,
    val c2: DoubleArray,
)

class FoldAttempt(val detection: FoldDetection?, val message: String)

/**
 * 自动折角识别（test/fold_proto 的 Kotlin 移植，同口径同阈值）：
 *   1) 框内深度点 → 单平面 RANSAC → 去掉内点再 RANSAC → 交替重拟合（双平面）
 *   2) 两平面相减得交线（化到图像像素，裁到框内）
 *   3) 沿交线法向在图像 Sobel 梯度上搜索角度 ±20°、偏移 ±25px 的最佳吸附线
 *   4) 七项判据：cov2 / ratio / lenf / pmin + 连续性 cont / 侧纯度 purity / 吸附得分 score
 */
object FoldDetect {
    private const val MIN_COV2 = 0.50
    private const val MIN_RATIO = 0.35
    private const val MIN_LENF = 0.30
    private const val MIN_PMIN = 0.20
    private const val MAX_CONT = 0.15
    private const val MIN_SCORE = 8.0
    private const val MIN_PURITY = 0.90
    private const val RANSAC_ITERS = 800
    private const val RANSAC_ROUNDS = 12
    private const val TAU_FRAC = 0.015
    private const val CONT_DELTA = 3.0

    fun detect(depth: DepthData, gray: GrayImage, imgW: Double, imgH: Double, quad: List<Pt>): FoldAttempt {
        val dw = depth.width
        val dh = depth.height
        if (dw <= 1 || dh <= 1 || imgW <= 0 || imgH <= 0 || quad.size != 4) {
            return FoldAttempt(null, "bad-size")
        }
        if (depth.values.size < dw * dh || gray.data.size < gray.width * gray.height) {
            return FoldAttempt(null, "bad-data")
        }
        val qd = quad.map { Pt(it.x * dw / imgW, it.y * dh / imgH) }
        val cap = dw * dh
        val xs = DoubleArray(cap)
        val ys = DoubleArray(cap)
        val zs = DoubleArray(cap)
        var n = 0
        var nQuad = 0
        for (yy in 0 until dh) {
            val cy = yy + 0.5
            val yImg = cy * imgH / dh
            for (xx in 0 until dw) {
                val cx = xx + 0.5
                if (!QuadGeom.inside(cx, cy, qd)) continue
                nQuad++
                val z = depth.values[yy * dw + xx].toDouble()
                if (z <= 1e-3) continue
                xs[n] = cx * imgW / dw
                ys[n] = yImg
                zs[n] = z
                n++
            }
        }
        if (n < 50) return FoldAttempt(null, "few-valid n=$n nquad=$nQuad")

        val sorted = zs.copyOf(n).also { it.sort() }
        val rng = max(percentile(sorted, 0.95) - percentile(sorted, 0.05), 1e-6)
        val tau = max(TAU_FRAC * rng, 0.006)
        val ux = DoubleArray(n) { xs[it] / imgW - 0.5 }
        val vy = DoubleArray(n) { ys[it] / imgH - 0.5 }

        val two = twoPlaneRobust(ux, vy, zs, n, tau)
            ?: return FoldAttempt(null, "no-two-plane n=$n")
        var c1 = two.c1
        var c2 = two.c2
        val cov2 = (two.n1 + two.n2).toDouble() / n
        val pmin = min(two.n1, two.n2).toDouble() / max(1, two.n1 + two.n2)

        val A = c1[0] - c2[0]
        val B = c1[1] - c2[1]
        val C = c1[2] - c2[2]
        val aImg = A / imgW
        val bImg = B / imgH
        val cImg = C - 0.5 * A - 0.5 * B
        val ratio = hypot(A, B) / max(hypot(c1[0], c1[1]) + hypot(c2[0], c2[1]), 1e-9)

        val line = QuadGeom.lineFromCoeffs(aImg, bImg, cImg)
            ?: return FoldAttempt(null, "degenerate-line")
        val fit = QuadGeom.clipLine(line, quad)
            ?: return FoldAttempt(null, "no-line cov2=%.2f ratio=%.2f".format(cov2, ratio))
        var qdiag = 0.0
        for (i in 0 until 4) for (j in i + 1 until 4) {
            qdiag = max(qdiag, hypot(quad[i].x - quad[j].x, quad[i].y - quad[j].y))
        }
        val fitLen = hypot(fit.first.x - fit.second.x, fit.first.y - fit.second.y)
        val lenf = fitLen / max(qdiag, 1e-9)

        // 图像梯度 → 吸附到真实边缘
        val (gx, gy) = gradient(gray)
        val snap = snap(gx, gy, gray.width, gray.height, imgW, imgH, fit, quad, 20, 25)
            ?: return FoldAttempt(
                null,
                "snap-fail cov2=%.2f ratio=%.2f lenf=%.2f".format(cov2, ratio, lenf)
            )
        val cont = continuityRel(depth, imgW, imgH, quad, snap.seg, c1, c2, rng)
            ?: return FoldAttempt(
                null,
                "cont-fail cov2=%.2f ratio=%.2f lenf=%.2f score=%.1f".format(cov2, ratio, lenf, snap.score)
            )
        val purity = sidePurity(depth, imgW, imgH, qd, c1, c2, tau, snap.seg)

        // 约定 c1 = 左平面、c2 = 右平面（供 FoldGeom.split 直接使用）：
        // 取吸附线左侧的框内点，哪套平面残差小就是左侧墙。
        val (la, lb, lc) = lineCoeffs(snap.seg)
        val lmx = 0.5 * (quad[0].x + quad[3].x)
        val lmy = 0.5 * (quad[0].y + quad[3].y)
        val leftSign = if (la * lmx + lb * lmy + lc >= 0) 1.0 else -1.0
        var rLeft1 = 0.0
        var rLeft2 = 0.0
        for (i in 0 until n) {
            if ((la * xs[i] + lb * ys[i] + lc) * leftSign <= 0) continue
            val ux = xs[i] / imgW - 0.5
            val vy = ys[i] / imgH - 0.5
            rLeft1 += abs(zs[i] - planeAt(c1, ux, vy))
            rLeft2 += abs(zs[i] - planeAt(c2, ux, vy))
        }
        if (rLeft2 < rLeft1) {
            val tmp = c1
            c1 = c2
            c2 = tmp
        }

        val bad = ArrayList<String>()
        if (cov2 < MIN_COV2) bad.add("cov2=%.2f".format(cov2))
        if (ratio < MIN_RATIO) bad.add("ratio=%.2f".format(ratio))
        if (lenf < MIN_LENF) bad.add("lenf=%.2f".format(lenf))
        if (pmin < MIN_PMIN) bad.add("pmin=%.2f".format(pmin))
        if (cont > MAX_CONT) bad.add("cont=%.3f".format(cont))
        if (purity < MIN_PURITY) bad.add("purity=%.2f".format(purity))
        if (snap.score < MIN_SCORE) bad.add("score=%.1f".format(snap.score))
        val m = "cov2=%.2f ratio=%.2f lenf=%.2f pmin=%.2f cont=%.3f pur=%.2f score=%.1f".format(
            cov2, ratio, lenf, pmin, cont, purity, snap.score
        )
        if (bad.isNotEmpty()) return FoldAttempt(null, bad.joinToString(",") + " | $m")
        return FoldAttempt(
            FoldDetection(
                quad = quad, fit = fit, snapped = snap.seg,
                cov2 = cov2, ratio = ratio, lenf = lenf, pmin = pmin,
                cont = cont, purity = purity, score = snap.score,
                tau = tau, rng = rng, c1 = c1, c2 = c2,
            ),
            "ok | $m",
        )
    }

    // ---------------------------------------------------------------- 统计 / 梯度 / 吸附

    private class Snap(val seg: Pair<Pt, Pt>, val score: Double, val da: Int, val off: Int)

    private class TwoPlane(val c1: DoubleArray, val c2: DoubleArray, val n1: Int, val n2: Int)

    private fun percentile(sorted: DoubleArray, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val idx = p * (sorted.size - 1)
        val i = idx.toInt().coerceIn(0, sorted.size - 1)
        val j = min(i + 1, sorted.size - 1)
        val f = idx - i
        return sorted[i] * (1.0 - f) + sorted[j] * f
    }

    /** 与 snap.py 的 gradient 同口径：中心差分（不除 2）。 */
    private fun gradient(gray: GrayImage): Pair<FloatArray, FloatArray> {
        val w = gray.width
        val h = gray.height
        val gx = FloatArray(w * h)
        val gy = FloatArray(w * h)
        val d = gray.data
        for (y in 0 until h) {
            val base = y * w
            for (x in 1 until w - 1) gx[base + x] = d[base + x + 1] - d[base + x - 1]
        }
        for (y in 1 until h - 1) {
            val b0 = (y - 1) * w
            val b1 = y * w
            val b2 = (y + 1) * w
            for (x in 0 until w) gy[b1 + x] = d[b2 + x] - d[b0 + x]
        }
        return Pair(gx, gy)
    }

    private fun snap(
        gx: FloatArray, gy: FloatArray, gw: Int, gh: Int,
        imgW: Double, imgH: Double,
        seg: Pair<Pt, Pt>, quad: List<Pt>, angleSpan: Int, offSpan: Int,
    ): Snap? {
        val p1 = seg.first
        val p2 = seg.second
        val cx = 0.5 * (p1.x + p2.x)
        val cy = 0.5 * (p1.y + p2.y)
        val base = atan2(p2.y - p1.y, p2.x - p1.x)
        val L = hypot(p2.x - p1.x, p2.y - p1.y)
        if (L < 1e-6) return null
        val nt = max(8, L.roundToInt())
        val ts = DoubleArray(nt) { -0.42 * L + 0.84 * L * it / (nt - 1) }
        var bestScore = -1.0
        var bestDa = 0
        var bestOff = 0
        var bestNx = 0.0
        var bestNy = 0.0
        for (da in -angleSpan..angleSpan) {
            val th = base + Math.toRadians(da.toDouble())
            val ex = cos(th)
            val ey = sin(th)
            val nx = -ey
            val ny = ex
            for (off in -offSpan..offSpan step 2) {
                var sum = 0.0
                for (t in ts) {
                    val x = cx + t * ex + nx * off
                    val y = cy + t * ey + ny * off
                    val s = sampleGrad(gx, gy, gw, gh, imgW, imgH, x, y, nx, ny)
                    sum += min(s, 60.0)
                }
                val score = sum / nt
                if (score > bestScore) {
                    bestScore = score
                    bestDa = da
                    bestOff = off
                    bestNx = nx
                    bestNy = ny
                }
            }
        }
        if (bestScore < 0) return null
        val px = cx + bestNx * bestOff
        val py = cy + bestNy * bestOff
        val l = Line(bestNx, bestNy, -(bestNx * px + bestNy * py))
        val q = QuadGeom.clipLine(l, quad) ?: return null
        return Snap(q, bestScore, bestDa, bestOff)
    }

    private fun sampleGrad(
        gx: FloatArray, gy: FloatArray, gw: Int, gh: Int,
        imgW: Double, imgH: Double, x: Double, y: Double, nx: Double, ny: Double,
    ): Double {
        val fx = (x * gw / imgW).coerceIn(0.0, gw - 1.001)
        val fy = (y * gh / imgH).coerceIn(0.0, gh - 1.001)
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val tx = fx - x0
        val ty = fy - y0
        val i00 = y0 * gw + x0
        val i10 = i00 + 1
        val i01 = i00 + gw
        val i11 = i01 + 1
        val a = (gx[i00] * (1 - tx) + gx[i10] * tx) * (1 - ty) + (gx[i01] * (1 - tx) + gx[i11] * tx) * ty
        val b = (gy[i00] * (1 - tx) + gy[i10] * tx) * (1 - ty) + (gy[i01] * (1 - tx) + gy[i11] * tx) * ty
        return abs(a * nx + b * ny)
    }

    // ---------------------------------------------------------------- 判据

    private fun continuityRel(
        depth: DepthData, imgW: Double, imgH: Double, quad: List<Pt>,
        seg: Pair<Pt, Pt>, c1: DoubleArray, c2: DoubleArray, rng: Double,
    ): Double? {
        val x1 = seg.first.x
        val y1 = seg.first.y

        val x2 = seg.second.x
        val y2 = seg.second.y
        val L = hypot(x2 - x1, y2 - y1)
        if (L < 1e-6) return null
        val ex = (x2 - x1) / L
        val ey = (y2 - y1) / L
        val nx = -ey
        val ny = ex
        val s1 = c1[0] * nx / imgW + c1[1] * ny / imgH
        val s2 = c2[0] * nx / imgW + c2[1] * ny / imgH
        val mx = 0.5 * (x1 + x2)
        val my = 0.5 * (y1 + y2)
        val misfits = ArrayList<Double>(31)
        for (i in 0 until 31) {
            val t = -0.35 * L + 0.7 * L * i / 30.0
            val px = mx + t * ex
            val py = my + t * ey
            val xp = px + nx * CONT_DELTA
            val yp = py + ny * CONT_DELTA
            val xm = px - nx * CONT_DELTA
            val ym = py - ny * CONT_DELTA
            if (!QuadGeom.inside(xp, yp, quad) || !QuadGeom.inside(xm, ym, quad)) continue
            val zp = sampleDepth(depth, imgW, imgH, xp, yp)
            val zm = sampleDepth(depth, imgW, imgH, xm, ym)
            val d = (zp - zm) - CONT_DELTA * (s1 + s2)
            misfits.add(abs(d))
        }
        if (misfits.size < 3) return null
        misfits.sort()
        val med = if (misfits.size % 2 == 1) misfits[misfits.size / 2]
        else 0.5 * (misfits[misfits.size / 2 - 1] + misfits[misfits.size / 2])
        return med / rng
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

    private fun sidePurity(
        depth: DepthData, imgW: Double, imgH: Double, qd: List<Pt>,
        c1: DoubleArray, c2: DoubleArray, tau: Double, seg: Pair<Pt, Pt>,
    ): Double {
        val dw = depth.width
        val dh = depth.height
        val (a, b, c) = lineCoeffs(seg)
        var p1 = 0
        var p2 = 0
        var tot = 0
        for (yy in 0 until dh) {
            val cy = yy + 0.5
            for (xx in 0 until dw) {
                val cx = xx + 0.5
                if (!QuadGeom.inside(cx, cy, qd)) continue
                val z = depth.values[yy * dw + xx].toDouble()
                if (z <= 1e-3) continue
                val X = cx * imgW / dw
                val Y = cy * imgH / dh
                val ux = X / imgW - 0.5
                val vy = Y / imgH - 0.5
                val r1 = abs(z - (c1[0] * ux + c1[1] * vy + c1[2]))
                val r2 = abs(z - (c2[0] * ux + c2[1] * vy + c2[2]))
                val l1 = r1 <= r2 && r1 < tau
                val l2 = r2 < r1 && r2 < tau
                if (!l1 && !l2) continue
                val s = a * X + b * Y + c
                tot++
                if ((l1 && s >= 0) || (l2 && s < 0)) p1++
                if ((l1 && s < 0) || (l2 && s >= 0)) p2++
            }
        }
        return max(p1, p2).toDouble() / max(tot, 1)
    }

    // ---------------------------------------------------------------- 双平面 RANSAC

    private class Lcg(seed: Long) {
        private var s = seed
        fun nextInt(bound: Int): Int {
            s = s * 6364136223846793005L + 1442695040888963407L
            return ((s ushr 33) % bound).toInt()
        }
    }

    private fun planeAt(c: DoubleArray, x: Double, y: Double): Double = c[0] * x + c[1] * y + c[2]

    /** 抽样 RANSAC 单平面；返回 (系数, 全点内点掩码) 。 */
    private fun ransac(
        x: DoubleArray, y: DoubleArray, z: DoubleArray,
        subset: IntArray, count: Int, tau: Double, rng: Lcg,
    ): Pair<DoubleArray, BooleanArray>? {
        if (count < 3) return null
        val n = x.size
        val bestIdx = IntArray(count)
        var bestCount = 0
        val cur = IntArray(count)
        for (iter in 0 until RANSAC_ITERS) {
            val a = subset[rng.nextInt(count)]
            var b = subset[rng.nextInt(count)]
            var guard = 0
            while (b == a && guard++ < 8) b = subset[rng.nextInt(count)]
            var c = subset[rng.nextInt(count)]
            guard = 0
            while ((c == a || c == b) && guard++ < 8) c = subset[rng.nextInt(count)]
            if (a == b || b == c || a == c) continue
            val pl = solve3(
                x[a], y[a], 1.0, x[b], y[b], 1.0, x[c], y[c], 1.0,
                z[a], z[b], z[c],
            ) ?: continue
            var k = 0
            for (j in 0 until count) {
                val i = subset[j]
                if (abs(z[i] - planeAt(pl, x[i], y[i])) < tau) cur[k++] = i
            }
            if (k > bestCount) {
                bestCount = k
                for (j in 0 until k) bestIdx[j] = cur[j]
            }
        }
        if (bestCount < 3) return null
        val c = fitPlane(x, y, z, bestIdx, bestCount) ?: return null
        val mask = BooleanArray(n)
        for (j in 0 until bestCount) mask[bestIdx[j]] = true
        return Pair(c, mask)
    }

    private fun fitPlane(x: DoubleArray, y: DoubleArray, z: DoubleArray, idx: IntArray, count: Int): DoubleArray? {
        var sxx = 0.0; var sxy = 0.0; var syy = 0.0
        var sx = 0.0; var sy = 0.0; var nn = 0.0
        var sxz = 0.0; var syz = 0.0; var sz = 0.0
        for (j in 0 until count) {
            val i = idx[j]
            val xi = x[i]; val yi = y[i]; val zi = z[i]
            sxx += xi * xi; sxy += xi * yi; syy += yi * yi
            sx += xi; sy += yi; nn += 1.0
            sxz += xi * zi; syz += yi * zi; sz += zi
        }
        return solve3(
            sxx, sxy, sx,
            sxy, syy, sy,
            sx, sy, nn,
            sxz, syz, sz,
        )
    }

    /** 3×3 线性方程组（行主序 + 右端），克莱姆法则；退化返回 null。 */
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

    private fun twoPlaneRobust(x: DoubleArray, y: DoubleArray, z: DoubleArray, n: Int, tau: Double): TwoPlane? {
        val rng = Lcg(12345L)
        val all = IntArray(n) { it }
        val first = ransac(x, y, z, all, n, tau, rng) ?: return null
        var c1 = first.first
        val m1 = first.second
        var restN = 0
        val rest = IntArray(n)
        for (i in 0 until n) if (!m1[i]) rest[restN++] = i
        if (restN < 5) return null
        val second = ransac(x, y, z, rest, restN, tau, rng) ?: return null
        var c2 = second.first

        val l1 = IntArray(n)
        val l2 = IntArray(n)
        var n1 = 0
        var n2 = 0
        for (round in 0 until RANSAC_ROUNDS) {
            n1 = 0
            n2 = 0
            for (i in 0 until n) {
                val r1 = abs(z[i] - planeAt(c1, x[i], y[i]))
                val r2 = abs(z[i] - planeAt(c2, x[i], y[i]))
                if (r1 <= r2 && r1 < tau) l1[n1++] = i
                else if (r2 < r1 && r2 < tau) l2[n2++] = i
            }
            if (n1 < 5 || n2 < 5) return null
            c1 = fitPlane(x, y, z, l1, n1) ?: return null
            c2 = fitPlane(x, y, z, l2, n2) ?: return null
        }
        n1 = 0
        n2 = 0
        for (i in 0 until n) {
            val r1 = abs(z[i] - planeAt(c1, x[i], y[i]))
            val r2 = abs(z[i] - planeAt(c2, x[i], y[i]))
            if (r1 <= r2 && r1 < tau) n1++
            else if (r2 < r1 && r2 < tau) n2++
        }
        if (n1 < 5 || n2 < 5) return null
        return TwoPlane(c1, c2, n1, n2)
    }

    private fun lineCoeffs(seg: Pair<Pt, Pt>): Triple<Double, Double, Double> {
        val x1 = seg.first.x
        val y1 = seg.first.y
        val x2 = seg.second.x
        val y2 = seg.second.y
        return Triple(y1 - y2, x2 - x1, x1 * y2 - x2 * y1)
    }
}

