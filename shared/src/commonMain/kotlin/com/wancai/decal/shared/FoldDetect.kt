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
    /** 视觉折角（图像消失点整流）附带的信息；深度折角为 null。 */
    val vp: FoldVp? = null,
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
    /** RANSAC 打分抽样上限：覆盖 34k 点的大框时迭代成本降到 1/8，内点比例估计误差 <1%。 */
    private const val RANSAC_CAP = 4096
    /** 粗搜只需要拿到折痕方向/位置，迭代减到 200 省掉大半耗时（门禁仍用 RANSAC_ITERS）。 */
    private const val RANSAC_ITERS_COARSE = 200
    /** 自动折角的居中框门禁：候选框只有 0~1 个，400 次已能稳定复现（800 是整图大框的口径）。 */
    private const val RANSAC_ITERS_GATE = 400
    private const val RANSAC_ROUNDS = 12
    private const val TAU_FRAC = 0.015
    private const val CONT_DELTA = 3.0
    private const val AUTO_COLS = 4
    private const val AUTO_ROWS = 3
    private const val AUTO_TILE_W = 0.42
    private const val AUTO_TILE_H = 0.52
    private const val AUTO_BOX_W = 0.30
    private const val AUTO_BOX_H = 0.32
    private const val AUTO_MARGIN = 0.04

    /**
     * 自动折角（整图无用户框）：粗网格找候选折痕 → 按图像梯度给候选排序 → 以折痕中点居中取框
     * 走 detect 七项门禁 → 折痕端点必须落在有效深度上（排除把折线外推到天空/无效区的假折痕）。
     * 取图像边缘最强的通过者（命中即停，省掉对其余候选的全量门禁）。
     * 不通过返回 null，调用方退回单平面自动贴合 / 默认整图框。
     */
    fun auto(depth: DepthData, gray: GrayImage, imgW: Double, imgH: Double): FoldAttempt {
        val dw = depth.width
        val dh = depth.height
        if (dw <= 1 || dh <= 1 || imgW <= 0 || imgH <= 0) return FoldAttempt(null, "bad-size")
        if (depth.values.size < dw * dh || gray.data.size < gray.width * gray.height) {
            return FoldAttempt(null, "bad-data")
        }
        val tileW = imgW * AUTO_TILE_W
        val tileH = imgH * AUTO_TILE_H
        val spanW = imgW * (1.0 - 2 * AUTO_MARGIN - AUTO_TILE_W)
        val spanH = imgH * (1.0 - 2 * AUTO_MARGIN - AUTO_TILE_H)
        val grad = gradient(gray)
        val gx = grad.first
        val gy = grad.second
        val cands = ArrayList<Cand>()
        for (j in 0 until AUTO_ROWS) {
            for (i in 0 until AUTO_COLS) {
                val x0 = imgW * AUTO_MARGIN + spanW * i / (AUTO_COLS - 1)
                val y0 = imgH * AUTO_MARGIN + spanH * j / (AUTO_ROWS - 1)
                // 粗搜只为拿折痕方向/位置：stride=3 采样 + 200 次迭代，门禁仍走全量
                val bf = fitBox(depth, imgW, imgH, rect(x0, y0, x0 + tileW, y0 + tileH), 3, RANSAC_ITERS_COARSE).fit
                    ?: continue
                // 粗拟合本身已经远达不到门禁的明显垃圾，不必再花全量门禁
                if (bf.cov2 < MIN_COV2 * 0.8 || bf.ratio < MIN_RATIO * 0.8 ||
                    bf.pmin < MIN_PMIN * 0.8 || bf.lenf < MIN_LENF
                ) continue
                val fx = bf.fit.second.x - bf.fit.first.x
                val fy = bf.fit.second.y - bf.fit.first.y
                val len = hypot(fx, fy)
                if (len < 0.3 * min(tileW, tileH)) continue
                // FoldGeom 只支持纵向折痕（穿过框上下边）：横向/大斜线直接不要，省掉门禁全量计算
                if (abs(fx) > 0.45 * abs(fy)) continue
                val mx = 0.5 * (bf.fit.first.x + bf.fit.second.x)
                val my = 0.5 * (bf.fit.first.y + bf.fit.second.y)
                val ex = fx / len
                val ey = fy / len
                // 居中框上下沿处的深度必须在有效表面上（粗线已经伸进天空的假折痕直接不要）
                if (!lineValidDepth(depth, imgW, imgH, mx, my, ex, ey, imgH * AUTO_BOX_H * 0.5)) continue
                if (cands.any { abs(it.mid.x - mx) < 0.08 * imgW && abs(it.mid.y - my) < 0.08 * imgH }) continue
                val nx = -ey
                val ny = ex
                var sum = 0.0
                for (k in 0 until 13) {
                    val s = (-0.42 + 0.84 * k / 12.0) * len
                    sum += min(sampleGrad(gx, gy, gray.width, gray.height, imgW, imgH, mx + s * ex, my + s * ey, nx, ny), 60.0)
                }
                cands.add(Cand(Pt(mx, my), sum / 13))
            }
        }
        if (cands.isEmpty()) return visualOr(depth, gray, imgW, imgH, grad, "auto no candidates")
        cands.sortByDescending { it.edge }
        val boxW = imgW * AUTO_BOX_W
        val boxH = imgH * AUTO_BOX_H
        var note = "auto none"
        for (c in cands) {
            val cx = c.mid.x.coerceIn(imgW * AUTO_MARGIN + boxW * 0.5, imgW * (1 - AUTO_MARGIN) - boxW * 0.5)
            val cy = c.mid.y.coerceIn(imgH * AUTO_MARGIN + boxH * 0.5, imgH * (1 - AUTO_MARGIN) - boxH * 0.5)
            val quad = rect(cx - boxW * 0.5, cy - boxH * 0.5, cx + boxW * 0.5, cy + boxH * 0.5)
            val r = detect(depth, gray, imgW, imgH, quad, grad, RANSAC_ITERS_GATE)
            val det = r.detection
            if (det == null) { note = r.message; continue }
            if (!onValidDepth(depth, imgW, imgH, det.snapped)) { note = "sky-crease | ${r.message}"; continue }
            return FoldAttempt(det, "auto ok(edge=%.1f among %d) | %s".format(c.edge, cands.size, r.message))
        }
        return visualOr(depth, gray, imgW, imgH, grad, "auto none ($note)")
    }

    private class Cand(val mid: Pt, val edge: Double)

    /** 沿折痕方向在 ±halfLen 内取 5 点，深度都要有效（不在天空/无效区）。 */
    private fun lineValidDepth(
        depth: DepthData, imgW: Double, imgH: Double,
        mx: Double, my: Double, ex: Double, ey: Double, halfLen: Double,
    ): Boolean {
        val dw = depth.width
        val dh = depth.height
        for (k in 0..4) {
            val s = (-1.0 + 0.5 * k) * halfLen
            val ix = (mx + s * ex) * dw / imgW
            val iy = (my + s * ey) * dh / imgH
            if (ix < 0 || iy < 0 || ix >= dw || iy >= dh) continue
            if (depth.values[iy.toInt() * dw + ix.toInt()] <= 1e-3f) return false
        }
        return true
    }

    fun detect(depth: DepthData, gray: GrayImage, imgW: Double, imgH: Double, quad: List<Pt>): FoldAttempt =
        detect(depth, gray, imgW, imgH, quad, null, RANSAC_ITERS)

    private fun detect(
        depth: DepthData, gray: GrayImage, imgW: Double, imgH: Double, quad: List<Pt>,
        grad: Pair<FloatArray, FloatArray>?, iters: Int,
    ): FoldAttempt {
        val dw = depth.width
        val dh = depth.height
        if (dw <= 1 || dh <= 1 || imgW <= 0 || imgH <= 0 || quad.size != 4) {
            return FoldAttempt(null, "bad-size")
        }
        if (depth.values.size < dw * dh || gray.data.size < gray.width * gray.height) {
            return FoldAttempt(null, "bad-data")
        }
        val ba = fitBox(depth, imgW, imgH, quad, 1, iters)
        val bf = ba.fit ?: return FoldAttempt(null, ba.message)
        var c1 = bf.c1
        var c2 = bf.c2
        val xs = bf.xs
        val ys = bf.ys
        val zs = bf.zs
        val n = bf.n
        val rng = bf.rng
        val tau = bf.tau
        val cov2 = bf.cov2
        val pmin = bf.pmin
        val ratio = bf.ratio
        val fit = bf.fit
        val lenf = bf.lenf
        val qd = quad.map { Pt(it.x * dw / imgW, it.y * dh / imgH) }

        // 图像梯度 → 吸附到真实边缘
        val (gx, gy) = grad ?: gradient(gray)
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

    // ---------------------------------------------------------------- 框内双平面拟合（门禁与粗搜共用）

    private class BoxFit(
        val xs: DoubleArray, val ys: DoubleArray, val zs: DoubleArray, val n: Int,
        val rng: Double, val tau: Double,
        val c1: DoubleArray, val c2: DoubleArray,
        val cov2: Double, val pmin: Double, val ratio: Double,
        val fit: Pair<Pt, Pt>, val lenf: Double,
    )

    private class BoxAttempt(val fit: BoxFit?, val message: String)

    private fun rect(x0: Double, y0: Double, x1: Double, y1: Double): List<Pt> =
        listOf(Pt(x0, y0), Pt(x1, y0), Pt(x1, y1), Pt(x0, y1))

    private fun fitBox(
        depth: DepthData, imgW: Double, imgH: Double, quad: List<Pt>, stride: Int, iters: Int,
    ): BoxAttempt {
        val dw = depth.width
        val dh = depth.height
        val qd = quad.map { Pt(it.x * dw / imgW, it.y * dh / imgH) }
        val sx = (dw + stride - 1) / stride
        val sy = (dh + stride - 1) / stride
        val xs = DoubleArray(sx * sy)
        val ys = DoubleArray(sx * sy)
        val zs = DoubleArray(sx * sy)
        var n = 0
        var nQuad = 0
        var yy = 0
        while (yy < dh) {
            val cy = yy + 0.5
            val yImg = cy * imgH / dh
            var xx = 0
            while (xx < dw) {
                val cx = xx + 0.5
                if (QuadGeom.inside(cx, cy, qd)) {
                    nQuad++
                    val z = depth.values[yy * dw + xx].toDouble()
                    if (z > 1e-3) {
                        xs[n] = cx * imgW / dw
                        ys[n] = yImg
                        zs[n] = z
                        n++
                    }
                }
                xx += stride
            }
            yy += stride
        }
        if (n < 50) return BoxAttempt(null, "few-valid n=$n nquad=$nQuad")

        val sorted = zs.copyOf(n).also { it.sort() }
        val rng = max(percentile(sorted, 0.95) - percentile(sorted, 0.05), 1e-6)
        val tau = max(TAU_FRAC * rng, 0.006)
        val ux = DoubleArray(n) { xs[it] / imgW - 0.5 }
        val vy = DoubleArray(n) { ys[it] / imgH - 0.5 }

        val two = twoPlaneRobust(ux, vy, zs, n, tau, iters)
            ?: return BoxAttempt(null, "no-two-plane n=$n")
        val c1 = two.c1
        val c2 = two.c2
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
            ?: return BoxAttempt(null, "degenerate-line")
        val fit = QuadGeom.clipLine(line, quad)
            ?: return BoxAttempt(null, "no-line cov2=%.2f ratio=%.2f".format(cov2, ratio))
        var qdiag = 0.0
        for (i in 0 until 4) for (j in i + 1 until 4) {
            qdiag = max(qdiag, hypot(quad[i].x - quad[j].x, quad[i].y - quad[j].y))
        }
        val fitLen = hypot(fit.first.x - fit.second.x, fit.first.y - fit.second.y)
        val lenf = fitLen / max(qdiag, 1e-9)
        return BoxAttempt(BoxFit(xs, ys, zs, n, rng, tau, c1, c2, cov2, pmin, ratio, fit, lenf), "")
    }

    /** 折痕上等距 5 点都要有有效深度（两平面在折线处真实存在，不是外推到天空的假线）。 */
    private fun onValidDepth(depth: DepthData, imgW: Double, imgH: Double, seg: Pair<Pt, Pt>): Boolean {
        val dw = depth.width
        val dh = depth.height
        for (k in 0..4) {
            val t = k / 4.0
            val x = seg.first.x + t * (seg.second.x - seg.first.x)
            val y = seg.first.y + t * (seg.second.y - seg.first.y)
            val ix = (x * dw / imgW - 0.5).toInt().coerceIn(0, dw - 1)
            val iy = (y * dh / imgH - 0.5).toInt().coerceIn(0, dh - 1)
            if (depth.values[iy * dw + ix] <= 1e-3f) return false
        }
        return true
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

    /**
     * 抽样 RANSAC 单平面，返回拟合系数。
     * 内层循环在紧凑数组上顺序访问（免 subset 间接寻址）→ 调试包 ART 下明显更快。
     */
    private fun ransac(
        x: DoubleArray, y: DoubleArray, z: DoubleArray,
        subset: IntArray, count: Int, tau: Double, rng: Lcg, iters: Int,
    ): DoubleArray? {
        if (count < 3) return null
        val sx = DoubleArray(count) { x[subset[it]] }
        val sy = DoubleArray(count) { y[subset[it]] }
        val sz = DoubleArray(count) { z[subset[it]] }
        var bestCount = 0
        val best = DoubleArray(3)
        for (iter in 0 until iters) {
            val a = rng.nextInt(count)
            var b = rng.nextInt(count)
            var guard = 0
            while (b == a && guard++ < 8) b = rng.nextInt(count)
            var c = rng.nextInt(count)
            guard = 0
            while ((c == a || c == b) && guard++ < 8) c = rng.nextInt(count)
            if (a == b || b == c || a == c) continue
            val pl = solve3(
                sx[a], sy[a], 1.0, sx[b], sy[b], 1.0, sx[c], sy[c], 1.0,
                sz[a], sz[b], sz[c],
            ) ?: continue
            val pa = pl[0]
            val pb = pl[1]
            val pc = pl[2]
            var k = 0
            for (i in 0 until count) {
                val d = sz[i] - pa * sx[i] - pb * sy[i] - pc
                if (d > -tau && d < tau) k++
            }
            if (k > bestCount) {
                bestCount = k
                best[0] = pa; best[1] = pb; best[2] = pc
            }
        }
        if (bestCount < 3) return null
        val idx = IntArray(bestCount)
        var kk = 0
        val pa = best[0]
        val pb = best[1]
        val pc = best[2]
        for (i in 0 until count) {
            val d = sz[i] - pa * sx[i] - pb * sy[i] - pc
            if (d > -tau && d < tau && kk < bestCount) idx[kk++] = subset[i]
        }
        return fitPlane(x, y, z, idx, kk)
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

    /** 从 src[0..count) 伪随机不放回抽 ≤cap 个下标。 */
    private fun sample(src: IntArray, count: Int, cap: Int, rng: Lcg): IntArray {
        if (count <= cap) return src.copyOf(count)
        val perm = IntArray(count) { it }
        for (i in 0 until cap) {
            val j = i + rng.nextInt(count - i)
            val t = perm[i]; perm[i] = perm[j]; perm[j] = t
        }
        return IntArray(cap) { src[perm[it]] }
    }

    private fun twoPlaneRobust(x: DoubleArray, y: DoubleArray, z: DoubleArray, n: Int, tau: Double, iters: Int): TwoPlane? {
        val rng = Lcg(12345L)
        // RANSAC 打分只在 ≤RANSAC_CAP 抽样点上跑（每迭代 O(cap) 而不是 O(n)），
        // 交互重拟合与 cov2/pmin 仍用全量点 → 真机/模拟器快一个量级，精度不变。
        // 抽样用伪随机不放回（不能用等步长：深度图有块状结构，等步长会周期性对齐到同一块）。
        val sub1 = sample(IntArray(n) { it }, n, RANSAC_CAP, rng)
        var c1 = ransac(x, y, z, sub1, sub1.size, tau, rng, iters) ?: return null
        // 第一平面内点在全量点上判（不是只标抽样点），rest 才不含残留的平面1点
        var restN = 0
        val rest = IntArray(n)
        for (i in 0 until n) {
            if (abs(z[i] - planeAt(c1, x[i], y[i])) >= tau) rest[restN++] = i
        }
        if (restN < 5) return null
        val sub2 = sample(rest, restN, RANSAC_CAP, rng)
        var c2 = ransac(x, y, z, sub2, sub2.size, tau, rng, iters) ?: return null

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

    // ================================================================ 视觉折角（台阶式凸出体）
    // 深度双平面在「台阶式遮挡」处会失效：白墙/玻璃这种凸出体，深度模型常把两面抹成近似同一平面
    // （wall_crop 两侧深度二面角仅 4.8°、竖边处深度连续无台阶），但图像上是一条强竖边 + 两侧完全不同的
    // 线族透视（白墙近正对、玻璃幕墙斜拍）。做法：
    //   1) 强竖边（|gx|>1.3|gy| 列能量 + 最长持续段）做候选
    //   2) 吸附到真实边缘，框内折线两侧各拟合深度平面（给背景侧法线 + 覆盖度门槛）
    //   3) 两侧各自向图像边缘扩展，用「竖缝族 + 横缝族」两组线各求消失点 → 平面法线（只认收敛良好者）；
    //      有图像法线的一侧覆盖深度法线
    //   4) 两侧最终法线二面角 10°~75° 才算折角 → FoldGeom.split 双单应
    // 只在前面的深度折角（真棱线）没找到时启用；bottle/face 无完整两族缝线 → 不触发。

    private const val VIS_MIN_EDGE_SCORE = 9.0
    private const val VIS_MIN_RUN_FRAC = 0.18
    private const val VIS_MIN_TILT = 2.0
    private const val VIS_MAX_TILT = 65.0
    private const val VIS_MIN_DIHEDRAL = 10.0
    private const val VIS_MAX_DIHEDRAL = 75.0
    private const val VIS_MIN_SIDE_COV = 0.25
    private const val SEAM_WIN = 7.0
    private const val SEAM_MIN_GRAD = 6.0
    private const val VP_THR = 2.5
    private const val VP_MIN_INL = 3
    private const val VP_MAX_RMS = 1.5

    private class EdgeCand(val x: Double, val score: Double, val y0: Double, val y1: Double)
    private class Seam(val pos: Double, val slope: Double)
    private class Vp(val x: Double, val y: Double, val rms: Double, val inl: Int, val total: Int)
    private class VisNormal(val n: DoubleArray, val info: String, val vv: Vp, val vh: Vp) {
        /** 选哪一侧做图像法线侧时用：内点多、残差小者优先。 */
        val quality: Double get() = (vv.inl + vh.inl) - (vv.rms + vh.rms)
    }
    private class SidePlane(val c: DoubleArray, val cov: Double, val n: Int)

    private fun visualOr(
        depth: DepthData, gray: GrayImage, imgW: Double, imgH: Double,
        grad: Pair<FloatArray, FloatArray>, depthMsg: String,
    ): FoldAttempt {
        val v = visualAuto(depth, gray, imgW, imgH, grad.first, grad.second)
        if (v.detection != null) return v
        return FoldAttempt(null, "$depthMsg; ${v.message}")
    }

    private fun visualAuto(
        depth: DepthData, gray: GrayImage, imgW: Double, imgH: Double,
        gx: FloatArray, gy: FloatArray,
    ): FoldAttempt {
        val gw = gray.width
        val gh = gray.height
        val sx = imgW / gw
        val sy = imgH / gh
        val cands = edgeRuns(gx, gy, gw, gh)
        if (cands.isEmpty()) return FoldAttempt(null, "visual no-edge")
        val boxW = 0.30 * gw
        val boxH = 0.32 * gh
        val margin = 0.04
        var note = "visual none"
        for (c in cands) {
            val midY = 0.5 * (c.y0 + c.y1)
            val cx = c.x.coerceIn(gw * margin + boxW * 0.5, gw * (1 - margin) - boxW * 0.5)
            val cy = midY.coerceIn(gh * margin + boxH * 0.5, gh * (1 - margin) - boxH * 0.5)
            val bx0 = cx - boxW * 0.5
            val bx1 = cx + boxW * 0.5
            val by0 = cy - boxH * 0.5
            val by1 = cy + boxH * 0.5
            val quad = rect(bx0 * sx, by0 * sy, bx1 * sx, by1 * sy)
            val xImg = c.x * sx
            val fit = Pair(Pt(xImg, by0 * sy), Pt(xImg, by1 * sy))
            val sn = snap(gx, gy, gw, gh, imgW, imgH, fit, quad, 5, 10)
            if (sn == null) { note = "snap-fail"; continue }
            val splitX = 0.5 * (sn.seg.first.x + sn.seg.second.x)
            val splitG = splitX / sx
            val sp = sidePlanes(depth, imgW, imgH, quad, splitX)
            if (sp == null) { note = "side-depth-fail"; continue }
            val pL = sp[0]
            val pR = sp[1]
            if (pL == null || pR == null) { note = "side-depth-few"; continue }
            if (pL.cov < VIS_MIN_SIDE_COV || pR.cov < VIS_MIN_SIDE_COV) {
                note = "side-cov %.2f/%.2f".format(pL.cov, pR.cov)
                continue
            }
            val nLimg = normalFromGrid(
                gx, gy, gw, gh,
                max(2, (bx0 - 0.45 * gw).toInt()), (splitG - 4.0).toInt(), by0.toInt(), by1.toInt(),
            )
            val nRimg = normalFromGrid(
                gx, gy, gw, gh,
                min(gw - 2, (splitG + 4.0).toInt()), min(gw - 2, (splitG + 0.45 * gw).toInt()), by0.toInt(), by1.toInt(),
            )
            if (nLimg == null && nRimg == null) { note = "no-vp"; continue }
            // 只整流一侧（凸出体一侧通常才有完整线族）。两侧都成时取质量高的一侧，另一侧退回深度法线。
            var useL = nLimg
            var useR = nRimg
            if (useL != null && useR != null) {
                if (useR.quality >= useL.quality) useL = null else useR = null
            }
            val dL = unitFromC(pL.c, imgW, imgH)
            val dR = unitFromC(pR.c, imgW, imgH)
            val uL = useL?.n ?: dL
            val uR = useR?.n ?: dR
            val dih = Math.toDegrees(kotlin.math.acos(abs(dot3(uL, uR)).coerceIn(0.0, 1.0)))
            if (dih < VIS_MIN_DIHEDRAL || dih > VIS_MAX_DIHEDRAL) { note = "dih %.1f".format(dih); continue }
            val cL = if (useL != null) cFromNormal(useL.n, gw, gh) else pL.c
            val cR = if (useR != null) cFromNormal(useR.n, gw, gh) else pR.c
            val imgSide = useR ?: useL!!
            val foldVp = FoldVp(
                sideRight = useR != null,
                nImg = imgSide.n,
                qv = rayOf(imgSide.vv, gw, gh),
                qh = rayOf(imgSide.vh, gw, gh),
            )
            val geom = FoldGeom.split(quad, listOf(sn.seg.first, sn.seg.second), cL, cR, imgW, imgH, vp = foldVp)
            if (geom == null) { note = "FoldGeom-null"; continue }
            var qdiag = 0.0
            for (i in 0 until 4) for (j in i + 1 until 4) {
                qdiag = max(qdiag, hypot(quad[i].x - quad[j].x, quad[i].y - quad[j].y))
            }
            val lenf = hypot(sn.seg.first.x - sn.seg.second.x, sn.seg.first.y - sn.seg.second.y) / max(qdiag, 1e-9)
            val A = cL[0] - cR[0]
            val B = cL[1] - cR[1]
            val ratio = hypot(A, B) / max(hypot(cL[0], cL[1]) + hypot(cR[0], cR[1]), 1e-9)
            val cov2 = (pL.cov * pL.n + pR.cov * pR.n) / (pL.n + pR.n)
            val det = FoldDetection(
                quad = quad, fit = fit, snapped = sn.seg,
                cov2 = cov2, ratio = ratio, lenf = lenf, pmin = min(pL.cov, pR.cov),
                cont = Double.NaN, purity = Double.NaN, score = c.score,
                tau = 0.0, rng = 0.0, c1 = cL, c2 = cR, vp = foldVp,
            )
            val m = "edge=%.1f dih=%.1f cov=%.2f/%.2f lenf=%.2f%s%s".format(
                c.score, dih, pL.cov, pR.cov, lenf,
                if (useL != null) " | L img ${useL.info}" else " | L depth",
                if (useR != null) " | R img ${useR.info}" else " | R depth",
            )
            return FoldAttempt(det, "visual ok(x=%.1f) | %s".format(splitX, m))
        }
        return FoldAttempt(null, "visual none ($note)")
    }

    /** 竖向强边候选：列能量按全图高平均，取 |gx|>1.3|gy| 的平滑列最长持续段 ≥0.22 图高；间距 <5% 宽去重，按强度降序。 */
    private fun edgeRuns(gx: FloatArray, gy: FloatArray, gw: Int, gh: Int): List<EdgeCand> {
        val map = FloatArray(gw * gh)
        for (y in 1 until gh - 1) {
            val b = y * gw
            for (x in 0 until gw) {
                val ax = abs(gx[b + x])
                val ay = abs(gy[b + x])
                if (ax > 1.3f * ay) map[b + x] = min(ax, 50f)
            }
        }
        val raw = ArrayList<EdgeCand>()
        for (x in (0.05 * gw).toInt() until (0.95 * gw).toInt()) {
            var sum = 0.0
            for (y in 0 until gh) sum += map[y * gw + x]
            val score = sum / gh
            if (score < VIS_MIN_EDGE_SCORE) continue
            var bestLen = 0
            var bestSt = 0
            var bestEn = 0
            var st = -1
            for (y in 0..gh) {
                val on = if (y < gh) {
                    val a = if (y > 0) map[y * gw + x] else 0f
                    val b = map[y * gw + x]
                    val c = if (y + 1 < gh) map[(y + 1) * gw + x] else 0f
                    (a + b + c) / 3f > 5.5f
                } else false
                if (on && st < 0) st = y
                if (!on && st >= 0) {
                    val len = y - st
                    if (len > bestLen) { bestLen = len; bestSt = st; bestEn = y }
                    st = -1
                }
            }
            if (bestLen.toDouble() / gh < VIS_MIN_RUN_FRAC) continue
            raw.add(EdgeCand(x + 0.5, score, bestSt.toDouble(), bestEn.toDouble()))
        }
        raw.sortByDescending { it.score }
        val kept = ArrayList<EdgeCand>()
        for (c in raw) if (kept.none { abs(c.x - it.x) <= 0.05 * gw }) kept.add(c)
        return kept
    }

    /** 竖缝跟踪：x 为横向、y 为沿向；返回 x = pos + slope*(y-yc)。只用 |gx|>1.3|gy| 的像素。 */
    private fun vSeams(gx: FloatArray, gy: FloatArray, gw: Int, gh: Int, x0: Int, x1: Int, y0: Int, y1: Int): List<Seam> {
        val ny = y1 - y0
        val prof = DoubleArray(x1 - x0)
        for (i in prof.indices) {
            val x = x0 + i
            var s = 0.0
            for (y in y0 until y1) {
                val ax = abs(gx[y * gw + x])
                val ay = abs(gy[y * gw + x])
                if (ax > 1.3f * ay) s += ax
            }
            prof[i] = s / ny
        }
        val out = ArrayList<Seam>()
        val yc = 0.5 * (y0 + y1 - 1)
        for (p in peaks(prof, x0, 2.2)) {
            val px = DoubleArray(ny)
            val py = DoubleArray(ny)
            var cnt = 0
            var xcur = p.first
            for (y in y0 until y1) {
                val a = max(0, (xcur - SEAM_WIN).roundToInt())
                val b = min(gw, (xcur + SEAM_WIN).roundToInt() + 1)
                var mx = 0.0
                for (x in a until b) {
                    val ax = abs(gx[y * gw + x])
                    val ay = abs(gy[y * gw + x])
                    if (ax > 1.3f * ay && ax > mx) mx = ax.toDouble()
                }
                if (mx < SEAM_MIN_GRAD) continue
                var sw = 0.0
                var sxw = 0.0
                for (x in a until b) {
                    val ax = abs(gx[y * gw + x])
                    val ay = abs(gy[y * gw + x])
                    val e = if (ax > 1.3f * ay) ax.toDouble() else 0.0
                    val w = max(e - 4.0, 0.0)
                    if (w > 0) { sw += w; sxw += w * x }
                }
                if (sw <= 0.0) continue
                val xc = sxw / sw
                px[cnt] = xc
                py[cnt] = y.toDouble()
                cnt++
                xcur = xc
            }
            if (cnt < 15) continue
            val ok = BooleanArray(cnt) { true }
            var k = 0.0
            var c0 = p.first
            for (round in 0 until 3) {
                var nOk = 0
                for (i in 0 until cnt) if (ok[i]) nOk++
                if (nOk < 8) break
                val fit = fitLine(px, py, ok, cnt) ?: break
                k = fit[0]; c0 = fit[1]
                val res = DoubleArray(nOk)
                var j = 0
                for (i in 0 until cnt) if (ok[i]) res[j++] = abs(px[i] - (k * py[i] + c0))
                val thr = max(1.0, 2.2 * medianOf(res, res.size))
                for (i in 0 until cnt) ok[i] = abs(px[i] - (k * py[i] + c0)) < thr
            }
            var nOk = 0
            var minY = Double.MAX_VALUE
            var maxY = -Double.MAX_VALUE
            for (i in 0 until cnt) if (ok[i]) {
                nOk++
                if (py[i] < minY) minY = py[i]
                if (py[i] > maxY) maxY = py[i]
            }
            if (nOk < 8) continue
            val xc = k * yc + c0
            if (nOk.toDouble() / cnt >= 0.55 && abs(k) <= 0.3 && maxY - minY >= 0.5 * (y1 - y0) &&
                xc >= x0 - 2 && xc <= x1 + 2
            ) out.add(Seam(xc, k))
        }
        return mergeSeams(out)
    }

    /** 横缝跟踪：y 为横向、x 为沿向；返回 y = pos + slope*(x-xc)。只用 |gy|>1.3|gx| 的像素。 */
    private fun hSeams(gx: FloatArray, gy: FloatArray, gw: Int, gh: Int, x0: Int, x1: Int, y0: Int, y1: Int): List<Seam> {
        val nx = x1 - x0
        val prof = DoubleArray(y1 - y0)
        for (i in prof.indices) {
            val y = y0 + i
            var s = 0.0
            for (x in x0 until x1) {
                val ax = abs(gx[y * gw + x])
                val ay = abs(gy[y * gw + x])
                if (ay > 1.3f * ax) s += ay
            }
            prof[i] = s / nx
        }
        val out = ArrayList<Seam>()
        val xc0 = 0.5 * (x0 + x1 - 1)
        for (p in peaks(prof, y0, 2.2)) {
            val py = DoubleArray(nx)
            val pxArr = DoubleArray(nx)
            var cnt = 0
            var ycur = p.first
            for (x in x0 until x1) {
                val a = max(0, (ycur - SEAM_WIN).roundToInt())
                val b = min(gh, (ycur + SEAM_WIN).roundToInt() + 1)
                var mx = 0.0
                for (y in a until b) {
                    val ax = abs(gx[y * gw + x])
                    val ay = abs(gy[y * gw + x])
                    if (ay > 1.3f * ax && ay > mx) mx = ay.toDouble()
                }
                if (mx < SEAM_MIN_GRAD) continue
                var sw = 0.0
                var syw = 0.0
                for (y in a until b) {
                    val ax = abs(gx[y * gw + x])
                    val ay = abs(gy[y * gw + x])
                    val e = if (ay > 1.3f * ax) ay.toDouble() else 0.0
                    val w = max(e - 4.0, 0.0)
                    if (w > 0) { sw += w; syw += w * y }
                }
                if (sw <= 0.0) continue
                val yc = syw / sw
                py[cnt] = yc
                pxArr[cnt] = x.toDouble()
                cnt++
                ycur = yc
            }
            if (cnt < 15) continue
            val ok = BooleanArray(cnt) { true }
            var m = 0.0
            var c0 = p.first
            for (round in 0 until 3) {
                var nOk = 0
                for (i in 0 until cnt) if (ok[i]) nOk++
                if (nOk < 8) break
                val fit = fitLine(py, pxArr, ok, cnt) ?: break
                m = fit[0]; c0 = fit[1]
                val res = DoubleArray(nOk)
                var j = 0
                for (i in 0 until cnt) if (ok[i]) res[j++] = abs(py[i] - (m * pxArr[i] + c0))
                val thr = max(1.0, 2.2 * medianOf(res, res.size))
                for (i in 0 until cnt) ok[i] = abs(py[i] - (m * pxArr[i] + c0)) < thr
            }
            var nOk = 0
            var minX = Double.MAX_VALUE
            var maxX = -Double.MAX_VALUE
            for (i in 0 until cnt) if (ok[i]) {
                nOk++
                if (pxArr[i] < minX) minX = pxArr[i]
                if (pxArr[i] > maxX) maxX = pxArr[i]
            }
            if (nOk < 8) continue
            val yc = m * xc0 + c0
            if (nOk.toDouble() / cnt >= 0.55 && abs(m) <= 0.3 && maxX - minX >= 0.45 * nx &&
                yc >= y0 - 2 && yc <= y1 + 2
            ) out.add(Seam(yc, m))
        }
        return mergeSeams(out)
    }

    /** 剖面峰值（抛物线插值）+ 间距 9px 非极大抑制，按强度降序。 */
    private fun peaks(prof: DoubleArray, lo: Int, minScore: Double): List<Pair<Double, Double>> {
        val cand = ArrayList<Pair<Double, Double>>()
        for (i in 3 until prof.size - 3) {
            if (prof[i] > prof[i - 1] && prof[i] >= prof[i + 1] && prof[i] > minScore) {
                val a = prof[i - 1]
                val b = prof[i]
                val c = prof[i + 1]
                val d = 0.5 * (a - c) / (a - 2 * b + c + 1e-9)
                cand.add(Pair(lo + i + d, prof[i]))
            }
        }
        cand.sortByDescending { it.second }
        val kept = ArrayList<Pair<Double, Double>>()
        for (p in cand) if (kept.all { abs(p.first - it.first) > 9.0 }) kept.add(p)
        return kept
    }

    private fun medianOf(v: DoubleArray, n: Int): Double {
        if (n <= 0) return 0.0
        val s = v.copyOf(n)
        s.sort()
        return if (n % 2 == 1) s[n / 2] else 0.5 * (s[n / 2 - 1] + s[n / 2])
    }

    /** 最小二乘 a = k*b + c（按 ok 掩码）。 */
    private fun fitLine(aArr: DoubleArray, bArr: DoubleArray, ok: BooleanArray, cnt: Int): DoubleArray? {
        var n = 0.0
        var sb = 0.0
        var sa = 0.0
        var sbb = 0.0
        var sba = 0.0
        for (i in 0 until cnt) if (ok[i]) {
            n += 1.0; sb += bArr[i]; sa += aArr[i]; sbb += bArr[i] * bArr[i]; sba += bArr[i] * aArr[i]
        }
        val den = n * sbb - sb * sb
        if (abs(den) < 1e-9) return null
        val k = (n * sba - sb * sa) / den
        return doubleArrayOf(k, (sa - k * sb) / n)
    }

    private fun mergeSeams(lines: List<Seam>): List<Seam> {
        val out = ArrayList<Seam>()
        for (l in lines) if (out.none { abs(l.pos - it.pos) < 3.0 && abs(l.slope - it.slope) < 0.05 }) out.add(l)
        return out
    }

    /** 两线交会 + 一致集重估：vertical 时线为 x = pos + slope*(y-center)，否则 y = pos + slope*(x-center)。 */
    private fun vpRansac(seams: List<Seam>, center: Double, vertical: Boolean): Vp? {
        val n = seams.size
        if (n < VP_MIN_INL) return null
        val a = DoubleArray(n)
        val b = DoubleArray(n)
        val r = DoubleArray(n)
        for (i in 0 until n) {
            if (vertical) {
                a[i] = 1.0; b[i] = -seams[i].slope; r[i] = seams[i].pos - seams[i].slope * center
            } else {
                a[i] = seams[i].slope; b[i] = -1.0; r[i] = seams[i].slope * center - seams[i].pos
            }
        }
        var bestCnt = -1
        var bestInl: BooleanArray? = null
        for (i in 0 until n) for (j in i + 1 until n) {
            val det = a[i] * b[j] - a[j] * b[i]
            if (abs(det) < 0.01) continue
            val vx = (r[i] * b[j] - r[j] * b[i]) / det
            val vy = (a[i] * r[j] - a[j] * r[i]) / det
            val inl = BooleanArray(n)
            var cnt = 0
            for (k in 0 until n) if (abs(a[k] * vx + b[k] * vy - r[k]) < VP_THR) { inl[k] = true; cnt++ }
            if (cnt > bestCnt) { bestCnt = cnt; bestInl = inl }
        }
        val firstInl = bestInl ?: return null
        if (bestCnt < VP_MIN_INL) return null
        var inl: BooleanArray = firstInl
        var vx = 0.0
        var vy = 0.0
        for (pass in 0..3) {
            var s00 = 0.0
            var s01 = 0.0
            var s11 = 0.0
            var t0 = 0.0
            var t1 = 0.0
            for (k in 0 until n) if (inl[k]) {
                s00 += a[k] * a[k]; s01 += a[k] * b[k]; s11 += b[k] * b[k]
                t0 += a[k] * r[k]; t1 += b[k] * r[k]
            }
            val det = s00 * s11 - s01 * s01
            if (abs(det) < 1e-12) return null
            vx = (t0 * s11 - t1 * s01) / det
            vy = (s00 * t1 - s01 * t0) / det
            if (pass == 3) break
            val ni = BooleanArray(n)
            var cnt = 0
            for (k in 0 until n) if (abs(a[k] * vx + b[k] * vy - r[k]) < VP_THR) { ni[k] = true; cnt++ }
            if (cnt < VP_MIN_INL) return null
            inl = ni
        }
        var cnt = 0
        var ss = 0.0
        for (k in 0 until n) if (inl[k]) {
            cnt++
            val res = abs(a[k] * vx + b[k] * vy - r[k])
            ss += res * res
        }
        return Vp(vx, vy, kotlin.math.sqrt(ss / max(1, cnt)), cnt, n)
    }

    /**
     * 区域内两族缝线的消失点 → 相机系平面法线（同 FoldGeom 内参 f=0.8×宽、主点居中）。
     * 两族都要求：≥3 条拟合线收敛（残差 <2.5px）、VP 重估残差 rms<1.5px、VP 离中心 <25 图宽、倾角 2°~65°。
     */
    private fun normalFromGrid(
        gx: FloatArray, gy: FloatArray, gw: Int, gh: Int,
        rx0: Int, rx1: Int, ry0: Int, ry1: Int,
    ): VisNormal? {
        val x0 = rx0.coerceIn(1, gw - 1)
        val x1 = rx1.coerceIn(1, gw - 1)
        val y0 = ry0.coerceIn(1, gh - 1)
        val y1 = ry1.coerceIn(1, gh - 1)
        if (x1 - x0 < 24 || y1 - y0 < 24) return null
        val vs = vSeams(gx, gy, gw, gh, x0, x1, y0, y1)
        val hs = hSeams(gx, gy, gw, gh, x0, x1, y0, y1)
        val yc = 0.5 * (y0 + y1 - 1)
        val xc = 0.5 * (x0 + x1 - 1)
        val vv = vpRansac(vs, yc, true) ?: return null
        val vh = vpRansac(hs, xc, false) ?: return null
        if (vv.rms > VP_MAX_RMS || vh.rms > VP_MAX_RMS) return null
        val f = FoldGeom.FOCAL_RATIO * gw
        val cx = gw * 0.5
        val cy = gh * 0.5
        if (hypot(vv.x - cx, vv.y - cy) > 25 * gw || hypot(vh.x - cx, vh.y - cy) > 25 * gw) return null
        val rv = doubleArrayOf((vv.x - cx) / f, (vv.y - cy) / f, 1.0)
        val rh = doubleArrayOf((vh.x - cx) / f, (vh.y - cy) / f, 1.0)
        val nx = rv[1] * rh[2] - rv[2] * rh[1]
        val ny = rv[2] * rh[0] - rv[0] * rh[2]
        val nz = rv[0] * rh[1] - rv[1] * rh[0]
        val len = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
        if (len < 1e-9) return null
        val s = if (nz < 0) -1.0 / len else 1.0 / len
        val n = doubleArrayOf(nx * s, ny * s, nz * s)
        val tilt = Math.toDegrees(kotlin.math.acos(n[2].coerceIn(-1.0, 1.0)))
        if (tilt < VIS_MIN_TILT || tilt > VIS_MAX_TILT) return null
        return VisNormal(
            n,
            "V(%.1f,%.1f rms%.2f %d/%d) H(%.1f,%.1f rms%.2f %d/%d) tilt=%.1f".format(
                vv.x, vv.y, vv.rms, vv.inl, vv.total, vh.x, vh.y, vh.rms, vh.inl, vh.total, tilt
            ),
            vv, vh,
        )
    }

    /** 框内折线两侧各拟合深度平面（给背景侧法线 + 覆盖度门槛）。 */
    private fun sidePlanes(
        depth: DepthData, imgW: Double, imgH: Double, quad: List<Pt>, splitX: Double,
    ): Array<SidePlane?>? {
        val dw = depth.width
        val dh = depth.height
        var qx0 = Double.MAX_VALUE
        var qy0 = Double.MAX_VALUE
        var qx1 = -Double.MAX_VALUE
        var qy1 = -Double.MAX_VALUE
        for (p in quad) {
            qx0 = min(qx0, p.x); qx1 = max(qx1, p.x); qy0 = min(qy0, p.y); qy1 = max(qy1, p.y)
        }
        val dx0 = (qx0 * dw / imgW).toInt().coerceIn(0, dw - 1)
        val dx1 = (qx1 * dw / imgW).toInt().coerceIn(0, dw - 1)
        val dy0 = (qy0 * dh / imgH).toInt().coerceIn(0, dh - 1)
        val dy1 = (qy1 * dh / imgH).toInt().coerceIn(0, dh - 1)
        val cap = (dx1 - dx0 + 1) * (dy1 - dy0 + 1)
        val gap = 0.006 * imgW
        val lu = DoubleArray(cap); val lv = DoubleArray(cap); val lz = DoubleArray(cap)
        val ru = DoubleArray(cap); val rv = DoubleArray(cap); val rz = DoubleArray(cap)
        var nl = 0
        var nr = 0
        for (yy in dy0..dy1) {
            val py = (yy + 0.5) * imgH / dh
            for (xx in dx0..dx1) {
                val px = (xx + 0.5) * imgW / dw
                val z = depth.values[yy * dw + xx].toDouble()
                if (z <= 1e-3) continue
                if (px < splitX - gap) {
                    lu[nl] = px / imgW - 0.5; lv[nl] = py / imgH - 0.5; lz[nl] = z; nl++
                } else if (px > splitX + gap) {
                    ru[nr] = px / imgW - 0.5; rv[nr] = py / imgH - 0.5; rz[nr] = z; nr++
                }
            }
        }
        if (nl < 40 || nr < 40) return null
        return arrayOf(fitSidePlane(lu, lv, lz, nl, 11L), fitSidePlane(ru, rv, rz, nr, 29L))
    }

    private fun fitSidePlane(u: DoubleArray, v: DoubleArray, z: DoubleArray, n: Int, seed: Long): SidePlane? {
        if (n < 40) return null
        val sorted = z.copyOf(n).also { it.sort() }
        val rng = max(percentile(sorted, 0.95) - percentile(sorted, 0.05), 1e-6)
        val tau = max(0.015 * rng, 0.006)
        val lcg = Lcg(seed)
        val sub = sample(IntArray(n) { it }, n, RANSAC_CAP, lcg)
        var c = ransac(u, v, z, sub, sub.size, tau, lcg, 300) ?: return null
        val idx = IntArray(n)
        var k = 0
        for (round in 0 until 4) {
            k = 0
            for (i in 0 until n) if (abs(z[i] - planeAt(c, u[i], v[i])) < tau) idx[k++] = i
            if (k < 40) return null
            c = fitPlane(u, v, z, idx, k) ?: return null
        }
        return SidePlane(c, k.toDouble() / n, n)
    }

    /** 深度平面系数 → 相机系单位法线（同 FoldGeom 的 normalRow 口径，z 朝外）。 */
    private fun unitFromC(c: DoubleArray, imgW: Double, imgH: Double): DoubleArray {
        val f = FoldGeom.FOCAL_RATIO * imgW
        val v = doubleArrayOf(c[0] * f / imgW, c[1] * f / imgH, c[2])
        val l = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        if (l < 1e-12) return doubleArrayOf(0.0, 0.0, 1.0)
        val s = if (v[2] < 0) -1.0 / l else 1.0 / l
        return doubleArrayOf(v[0] * s, v[1] * s, v[2] * s)
    }

    /** 消失点（灰度坐标）→ 相机系单位方向（与 normalFromGrid 同口径：f=0.8·gw、主点居中）。 */
    private fun rayOf(v: Vp, gw: Int, gh: Int): DoubleArray {
        val f = FoldGeom.FOCAL_RATIO * gw
        val x = (v.x - gw * 0.5) / f
        val y = (v.y - gh * 0.5) / f
        val l = kotlin.math.sqrt(x * x + y * y + 1.0)
        return doubleArrayOf(x / l, y / l, 1.0 / l)
    }

    /** 相机系单位法线 → FoldGeom 平面系数（z = c0*u + c1*v + c2，u/v 为图像归一化坐标）。 */
    private fun cFromNormal(n: DoubleArray, gw: Int, gh: Int): DoubleArray =
        doubleArrayOf(
            n[0] / FoldGeom.FOCAL_RATIO,
            n[1] * (gh.toDouble() / gw) / FoldGeom.FOCAL_RATIO,
            n[2],
        )

    private fun dot3(a: DoubleArray, b: DoubleArray): Double = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
}
