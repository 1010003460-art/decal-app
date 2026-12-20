package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.hypot

/** 图像坐标点（左上原点，图像像素）。与 Swift 侧 CGPoint 的用法一一对应。 */
data class Pt(val x: Double, val y: Double)

/**
 * 3×3 行主序矩阵：m[0..2] 是第一行。
 *
 * 与 Homography.swift / decal.html 的数组布局逐元素一致（Web 版 JS 也是行主序）。
 * 不要把下标按列理解 —— simd 才是列主序。
 */
class Mat3(val m: DoubleArray) {

    fun map(x: Double, y: Double): Pt? {
        val w = m[6] * x + m[7] * y + m[8]
        if (abs(w) < 1e-12) return null
        return Pt(
            (m[0] * x + m[1] * y + m[2]) / w,
            (m[3] * x + m[4] * y + m[5]) / w,
        )
    }

    fun map(p: Pt): Pt? = map(p.x, p.y)

    val inverse: Mat3?
        get() {
            val a = m[0]; val b = m[1]; val c = m[2]
            val d = m[3]; val e = m[4]; val f = m[5]
            val g = m[6]; val h = m[7]; val i = m[8]
            val A = e * i - f * h
            val B = f * g - d * i
            val C = d * h - e * g
            val det = a * A + b * B + c * C
            if (abs(det) < 1e-12) return null
            return Mat3(
                doubleArrayOf(
                    A / det, (c * h - b * i) / det, (b * f - c * e) / det,
                    B / det, (a * i - c * g) / det, (c * d - a * f) / det,
                    C / det, (b * g - a * h) / det, (a * e - b * d) / det,
                )
            )
        }

    /** 几何（贴花 uv 单位）→ 屏幕/像素空间：增量方向。 */
    fun applyDelta(du: Double, dv: Double): Pt {
        val w = m[6] * du + m[7] * dv + m[8]
        return Pt((m[0] * du + m[1] * dv) / w, (m[3] * du + m[4] * dv) / w)
    }
}

object Homography {
    /**
     * 单位方 (0,0)(1,0)(1,1)(0,1) → 四个图像像素点。
     * 8 未知数 + h8=1，8×8 高斯消元；退化时返回 null。
     */
    fun solve(q: List<Pt>): Mat3? {
        if (q.size != 4) return null
        val src = listOf(Pt(0.0, 0.0), Pt(1.0, 0.0), Pt(1.0, 1.0), Pt(0.0, 1.0))

        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val x = src[i].x; val y = src[i].y
            val u = q[i].x; val v = q[i].y
            a[i * 2] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
            a[i * 2 + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
        }

        for (col in 0 until 8) {
            var piv = col
            for (r in (col + 1) until 8) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            if (abs(a[piv][col]) < 1e-12) return null
            if (piv != col) {
                val t = a[piv]; a[piv] = a[col]; a[col] = t
            }
            val dv = a[col][col]
            for (c in col..8) a[col][c] /= dv
            for (r in 0 until 8) {
                if (r == col) continue
                val f = a[r][col]
                if (f == 0.0) continue
                for (c in col..8) a[r][c] -= f * a[col][c]
            }
        }

        val h = DoubleArray(9)
        for (i in 0 until 8) h[i] = a[i][8]
        h[8] = 1.0
        return Mat3(h)
    }

    /** 两个方向上的局部缩放（锚点处雅可比），用于还原贴花自身宽高比。 */
    fun jacobian(h: Mat3, cx: Double, cy: Double): Pair<Double, Double> {
        val e = 1e-3
        val p0 = h.map(cx, cy) ?: return Pair(1.0, 1.0)
        val p1 = h.map(cx + e, cy) ?: return Pair(1.0, 1.0)
        val p2 = h.map(cx, cy + e) ?: return Pair(1.0, 1.0)
        val ju = maxOf(1e-6, hypot(p1.x - p0.x, p1.y - p0.y) / e)
        val jv = maxOf(1e-6, hypot(p2.x - p0.x, p2.y - p0.y) / e)
        return Pair(ju, jv)
    }

    /**
     * uv 单位下的贴花半宽/半高。用雅可比还原贴花图自身宽高比。
     * hu 的语义是「较长那条边的一半」；上限 0.46 防止贴花超出平面。
     * 与 Swift Editor.decalHalf() 同公式。
     */
    fun decalHalf(hu: Double, jacU: Double, jacV: Double, decalAspect: Double, maxHu: Double = 0.46): Pair<Double, Double> {
        val ratio = (jacU / jacV) * decalAspect   // b / a
        var a = hu
        var b = hu * ratio
        if (ratio > 1) {          // 长边在 b 上
            b = hu
            a = hu / ratio
        }
        val mx = maxOf(a, b)
        if (mx > maxHu) {
            val f = maxHu / mx
            a *= f
            b *= f
        }
        return Pair(a, b)
    }
}
