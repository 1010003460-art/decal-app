package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** 图像平面直线 a*x + b*y + c = 0。 */
data class Line(val a: Double, val b: Double, val c: Double)

/** 平面四边形辅助（与 test/fold_proto/proto.py 同口径）。 */
object QuadGeom {
    fun inside(px: Double, py: Double, quad: List<Pt>): Boolean {
        if (quad.size != 4) return false
        var area = 0.0
        for (i in 0 until 4) {
            val p = quad[i]
            val q = quad[(i + 1) % 4]
            area += p.x * q.y - q.x * p.y
        }
        val sign = if (area > 0) 1.0 else -1.0
        for (i in 0 until 4) {
            val p = quad[i]
            val q = quad[(i + 1) % 4]
            val side = (q.x - p.x) * (py - p.y) - (q.y - p.y) * (px - p.x)
            if (sign * side < 0) return false
        }
        return true
    }

    fun lineThrough(p: Pt, q: Pt): Line? {
        val a = p.y - q.y
        val b = q.x - p.x
        val n = hypot(a, b)
        if (n < 1e-12) return null
        return Line(a / n, b / n, (p.x * q.y - q.x * p.y) / n)
    }

    fun lineFromCoeffs(a: Double, b: Double, c: Double): Line? {
        val n = hypot(a, b)
        if (n < 1e-12) return null
        return Line(a / n, b / n, c / n)
    }

    /** 直线与线段 pq 的交点（含端点），不相交返回 null。 */
    fun lineSegment(l: Line, p: Pt, q: Pt): Pt? {
        val s1 = l.a * p.x + l.b * p.y + l.c
        val s2 = l.a * q.x + l.b * q.y + l.c
        if (abs(s1) < 1e-9) return p
        if (abs(s2) < 1e-9) return q
        if (s1 * s2 < 0) {
            val t = s1 / (s1 - s2)
            return Pt(p.x + t * (q.x - p.x), p.y + t * (q.y - p.y))
        }
        return null
    }

    /** 直线裁到四边形内的线段（最长的那段），退化返回 null。 */
    fun clipLine(l: Line, quad: List<Pt>): Pair<Pt, Pt>? {
        if (quad.size != 4) return null
        val pts = ArrayList<Pt>(4)
        for (i in 0 until 4) {
            val p = quad[i]
            val q = quad[(i + 1) % 4]
            val t = lineSegment(l, p, q) ?: continue
            if (pts.none { hypot(it.x - t.x, it.y - t.y) < 1e-6 }) pts.add(t)
        }
        if (pts.size < 2) return null
        var best = 0.0
        var bp = pts[0]
        var bq = pts[1]
        for (i in pts.indices) for (j in i + 1 until pts.size) {
            val d = hypot(pts[i].x - pts[j].x, pts[i].y - pts[j].y)
            if (d > best) {
                best = d; bp = pts[i]; bq = pts[j]
            }
        }
        return if (best > 1e-9) Pair(bp, bq) else null
    }

    fun distPointLine(p: Pt, l: Line): Double = abs(l.a * p.x + l.b * p.y + l.c)

    fun fractionOn(p: Pt, a: Pt, b: Pt): Double? {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val t = if (abs(dx) >= abs(dy)) {
            if (abs(dx) < 1e-12) return null
            (p.x - a.x) / dx
        } else {
            if (abs(dy) < 1e-12) return null
            (p.y - a.y) / dy
        }
        return if (t in -1e-4..1.0001) t.coerceIn(0.0, 1.0) else null
    }
}

/**
 * 折角几何（平面驱动）：深度图给出左右墙面各自平面（z = c0*u + c1*v + c2），
 * 把吸附后的折线当作两平面的交线，按真实平面法线算出左右各一套「图像像素 ↔ 贴花 uv」单应。
 *
 * 与旧做法（用用户框四角解两个子框单应，再用 1D 重映射强行拼 V）的区别：
 * 两半的透视方向都由墙面的深度平面决定，而不是由用户随手拖的四角决定。
 * 两侧的 u、v 在折线上天然同值（u==u0 分界；v 由三维折线上的投影位置按端点归一），
 * 所以文字跨折痕不会撕开，也不需要 k / h(t) 之类的重映射。
 *
 * 推导（与 test/fold_proto/fold_plane.py 同口径）：
 *   q = ((x-cx)/f, (y-cy)/f, 1)，f = focalRatio * imgW；
 *   平面在相机系 n·q = 1（n 由深度系数方向归一）；折线在相机系 lq；折线方向 d = n × lq。
 *   S = lq·q / (n·q) = lq·X（折线上为 0）     → u = u0 + a_u * S
 *   T = d·q / (n·q)  = d·X（端点 A→0, B→1）  → v = (T - TA)/(TB - TA)
 * 折线只穿上下两边的才折；横折/切角返回 null，调用方按单平面处理。
 */
class FoldGeom(
    val u0: Double,
    val left: Mat3,
    val right: Mat3,
    val leftInv: Mat3,
    val rightInv: Mat3,
    val top: Pt,
    val bottom: Pt,
) {
    /** 图像像素 → 贴花框 uv（与 shader 同口径；拖贴花/算锚点用）。 */
    fun imageToUv(p: Pt): Pt? {
        val l = leftInv.map(p) ?: return null
        return if (l.x <= u0) l else rightInv.map(p)
    }

    /** 贴花框 uv → 图像像素（画贴花手柄框用）。 */
    fun uvToImage(u: Double, v: Double): Pt? =
        if (u <= u0) left.map(u, v) else right.map(u, v)

    /**
     * 供新增纹理槽 5（16×1 R32F，与弧长 LUT 同格式）：
     *   [0] flag=1
     *   [1..9] 右侧逆矩阵的列主序（恰好塞进 mat3 构造器）
     *   [10] u0（折线在贴花 uv 的横向分界；左侧 u<=u0，右侧 u>u0）
     *   [11..15] 0
     */
    fun shaderData(): FloatArray {
        val m = rightInv.m
        val out = FloatArray(16)
        out[0] = 1f
        out[1] = m[0].toFloat(); out[2] = m[3].toFloat(); out[3] = m[6].toFloat()
        out[4] = m[1].toFloat(); out[5] = m[4].toFloat(); out[6] = m[7].toFloat()
        out[7] = m[2].toFloat(); out[8] = m[5].toFloat(); out[9] = m[8].toFloat()
        out[10] = u0.toFloat()
        return out
    }

    companion object {
        /** 经验内参：f = 0.8 * 图像宽（与 test/fold_proto/fold_plane.py 同口径）。 */
        const val FOCAL_RATIO = 0.8

        /**
         * @param corners 贴花框四角 TL,TR,BR,BL（图像像素）
         * @param seg     折线在框内的两个端点（图像像素；顺序任意）
         * @param cLeft   左侧深度平面系数（FoldDetect 已按吸附线分成 c1=左、c2=右）
         * @param cRight  右侧深度平面系数
         */
        fun split(
            corners: List<Pt>, seg: List<Pt>,
            cLeft: DoubleArray, cRight: DoubleArray,
            imgW: Double, imgH: Double,
            focalRatio: Double = FOCAL_RATIO,
        ): FoldGeom? {
            if (corners.size != 4 || seg.size != 2) return null
            if (cLeft.size < 3 || cRight.size < 3 || imgW <= 0 || imgH <= 0) return null
            val line = QuadGeom.lineThrough(seg[0], seg[1]) ?: return null
            val top = QuadGeom.lineSegment(line, corners[0], corners[1]) ?: return null
            val bot = QuadGeom.lineSegment(line, corners[3], corners[2]) ?: return null
            val uTop = QuadGeom.fractionOn(top, corners[0], corners[1]) ?: return null
            val uBot = QuadGeom.fractionOn(bot, corners[3], corners[2]) ?: return null
            if (uTop !in 0.02..0.98 || uBot !in 0.02..0.98) return null
            val u0 = 0.5 * (uTop + uBot)

            val f = focalRatio * imgW
            val cx = imgW * 0.5
            val cy = imgH * 0.5
            val lq = doubleArrayOf(line.a * f, line.b * f, line.c + line.a * cx + line.b * cy)

            val nL0 = normalRow(cLeft, f, imgW, imgH) ?: return null
            val nR0 = normalRow(cRight, f, imgW, imgH) ?: return null

            // 深度平面交出的折线（fit 线）与图像吸附线通常不重合；若直接用吸附线当交线，
            // 两侧的 3D 折线方向会分叉，v 在折痕处对不上（Q1 实测 v 差 0.03，文字会撕裂）。
            // 做法：法线只保留垂直于「两平面交线方向投影到 lq 视平面」的分量（掰 7~8°），
            // 并把两平面钉到同一条过吸附线中点的三维直线上 → 两平面交线严格投影即吸附线，
            // 左右 u==u0、v 处处相等。
            val lqLen = len(lq)
            if (lqLen < 1e-12) return null
            val cDir = cross(nL0, nR0)
            val kProj = dot(cDir, lq) / (lqLen * lqLen)
            val dStar = doubleArrayOf(
                cDir[0] - kProj * lq[0], cDir[1] - kProj * lq[1], cDir[2] - kProj * lq[2],
            )
            if (len(dStar) < 0.2) return null
            normalize(dStar)

            fun alignToCrease(n0: DoubleArray): DoubleArray? {
                val t = dot(n0, dStar)
                val v = doubleArrayOf(n0[0] - t * dStar[0], n0[1] - t * dStar[1], n0[2] - t * dStar[2])
                if (len(v) < 1e-6) return null
                normalize(v)
                return v
            }
            var nL = alignToCrease(nL0) ?: return null
            var nR = alignToCrease(nR0) ?: return null

            val midPt = Pt(0.5 * (seg[0].x + seg[1].x), 0.5 * (seg[0].y + seg[1].y))
            val qM = qPix(midPt, cx, cy, f)
            val nqML = dot(nL0, qM)
            val nqMR = dot(nR0, qM)
            if (abs(nqML) < 1e-9 || abs(nqMR) < 1e-9) return null
            // X0 = 两平面在吸附线中点处的三维点之中点（落在 lq 视平面内）
            val X0 = doubleArrayOf(
                0.5 * (qM[0] / nqML + qM[0] / nqMR),
                0.5 * (qM[1] / nqML + qM[1] / nqMR),
                0.5 * (qM[2] / nqML + qM[2] / nqMR),
            )
            val ckL = dot(nL, X0)
            val ckR = dot(nR, X0)
            if (abs(ckL) < 1e-9 || abs(ckR) < 1e-9) return null
            nL = scaleRow(nL, 1.0 / ckL)
            nR = scaleRow(nR, 1.0 / ckR)

            val dL = cross(nL, lq)
            val dR = cross(nR, lq)
            normalize(dL)
            normalize(dR)
            if (len(dL) < 0.5 || len(dR) < 0.5) return null  // 退化：法线与折线视线共面

            val PL = Pt(0.5 * (corners[0].x + corners[3].x), 0.5 * (corners[0].y + corners[3].y))
            val PR = Pt(0.5 * (corners[1].x + corners[2].x), 0.5 * (corners[1].y + corners[2].y))
            val qA = qPix(seg[0], cx, cy, f)
            val qB = qPix(seg[1], cx, cy, f)
            val qPL = qPix(PL, cx, cy, f)
            val qPR = qPix(PR, cx, cy, f)

            val nqPL = dot(nL, qPL)
            val nqPR = dot(nR, qPR)
            if (abs(nqPL) < 1e-9 || abs(nqPR) < 1e-9) return null
            val SL = dot(lq, qPL) / nqPL
            val SR = dot(lq, qPR) / nqPR
            if (abs(SL) < 1e-9 || abs(SR) < 1e-9) return null
            if (SL * SR >= 0) return null   // 左右中点必须在折线两侧（平面归属反了/线不对）
            val aUL = -u0 / SL
            val aUR = (1.0 - u0) / SR

            val nqA_L = dot(nL, qA)
            val nqB_L = dot(nL, qB)
            val nqA_R = dot(nR, qA)
            val nqB_R = dot(nR, qB)
            if (abs(nqA_L) < 1e-9 || abs(nqB_L) < 1e-9 || abs(nqA_R) < 1e-9 || abs(nqB_R) < 1e-9) return null
            val tAL = dot(dL, qA) / nqA_L
            val tBL = dot(dL, qB) / nqB_L
            val tAR = dot(dR, qA) / nqA_R
            val tBR = dot(dR, qB) / nqB_R
            if (abs(tBL - tAL) < 1e-9 || abs(tBR - tAR) < 1e-9) return null

            val rnL = rowPix(nL, cx, cy, f)
            val rnR = rowPix(nR, cx, cy, f)
            val rl = rowPix(lq, cx, cy, f)
            val rdL = rowPix(dL, cx, cy, f)
            val rdR = rowPix(dR, cx, cy, f)

            // 按平面公式拼出的是「图像像素 → uv」(= leftInv/rightInv)；取逆得「uv → 图像像素」
            val HL = matFromRows(
                addRows(scaleRow(rnL, u0), scaleRow(rl, aUL)),
                scaleRow(subRows(rdL, scaleRow(rnL, tAL)), 1.0 / (tBL - tAL)),
                rnL,
            )
            val HR = matFromRows(
                addRows(scaleRow(rnR, u0), scaleRow(rl, aUR)),
                scaleRow(subRows(rdR, scaleRow(rnR, tAR)), 1.0 / (tBR - tAR)),
                rnR,
            )
            val left = HL.inverse ?: return null
            val right = HR.inverse ?: return null
            val li = HL
            val ri = HR
            val g = FoldGeom(u0, left, right, li, ri, top, bot)

            // 折线上两侧 uv 必须重合且 u==u0（推导上恒等，这里防退化/噪声）
            val mid = Pt(0.5 * (top.x + bot.x), 0.5 * (top.y + bot.y))
            val ul = li.map(mid) ?: return null
            val ur = ri.map(mid) ?: return null
            if (abs(ul.x - ur.x) > 1e-3 || abs(ul.y - ur.y) > 1e-3) return null
            if (abs(ul.x - u0) > 1e-3) return null
            // 左/右参考中点必须分别落在 u<u0 / u>u0
            val plUV = g.imageToUv(PL) ?: return null
            val prUV = g.imageToUv(PR) ?: return null
            if (plUV.x > u0 || prUV.x <= u0) return null
            return g
        }

        private fun normalRow(c: DoubleArray, f: Double, w: Double, h: Double): DoubleArray? {
            val v = doubleArrayOf(c[0] * f / w, c[1] * f / h, c[2])
            val n = len(v)
            if (n < 1e-12) return null
            v[0] /= n; v[1] /= n; v[2] /= n
            return v
        }

        private fun rowPix(v: DoubleArray, cx: Double, cy: Double, f: Double): DoubleArray =
            doubleArrayOf(v[0] / f, v[1] / f, v[2] - (v[0] * cx + v[1] * cy) / f)

        private fun qPix(p: Pt, cx: Double, cy: Double, f: Double): DoubleArray =
            doubleArrayOf((p.x - cx) / f, (p.y - cy) / f, 1.0)

        private fun dot(a: DoubleArray, b: DoubleArray): Double =
            a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

        private fun cross(a: DoubleArray, b: DoubleArray): DoubleArray = doubleArrayOf(
            a[1] * b[2] - a[2] * b[1],
            a[2] * b[0] - a[0] * b[2],
            a[0] * b[1] - a[1] * b[0],
        )

        private fun len(a: DoubleArray): Double = kotlin.math.sqrt(dot(a, a))

        private fun normalize(a: DoubleArray) {
            val n = len(a)
            if (n > 1e-12) { a[0] /= n; a[1] /= n; a[2] /= n }
        }

        private fun scaleRow(a: DoubleArray, s: Double): DoubleArray =
            doubleArrayOf(a[0] * s, a[1] * s, a[2] * s)

        private fun addRows(a: DoubleArray, b: DoubleArray): DoubleArray =
            doubleArrayOf(a[0] + b[0], a[1] + b[1], a[2] + b[2])

        private fun subRows(a: DoubleArray, b: DoubleArray): DoubleArray =
            doubleArrayOf(a[0] - b[0], a[1] - b[1], a[2] - b[2])

        private fun matFromRows(r0: DoubleArray, r1: DoubleArray, r2: DoubleArray): Mat3 =
            Mat3(doubleArrayOf(r0[0], r0[1], r0[2], r1[0], r1[1], r1[2], r2[0], r2[1], r2[2]))
    }
}
