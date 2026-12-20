package com.wancai.decal.shared

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** 相对深度图（0..1，1 = 近）。模型输出，行主序，左上原点。 */
class DepthData(val values: FloatArray, val width: Int, val height: Int)

// ============================================================================
// 「贴花贴到曲面上要卷起来」—— 弧长重参数化
//
// 与 Warp.swift / test/warp_lut.py 同一套公式，逐行对应。
// 不判断「平面还是曲面」：二维平面拟合后的残差 / 深度跨度 是连续判据，
// 平面时 gate → 0 → 弧长积分退化成恒等，不需要任何 if。
// 唯一经验常数 gain = 0.7（按瓶身圆柱标定，见 Warp.swift 文件头）。
// ============================================================================
object Warp {

    /** 33×16：粗网格 + 硬件双线性 = 天然低通，不把深度模型的块状噪声搬进 LUT。 */
    const val cols = 33
    const val rows = 16

    /** 归一化残差梯度 → 表面斜率（经验常数）。 */
    const val gain = 0.7
    /** 高斯平滑 σ（以 LUT 列为单位）。 */
    const val sigma = 2.0
    /** 弯度低于此值按平面处理（gate 线性回 0）。 */
    const val flatGate = 0.02

    /**
     * 生成 rows×cols 的行主序 LUT：LUT[r][c] = 该点在贴花上的归一化弧长位置（0..1）。
     * 平面 / 无深度 / 退化时返回 null，调用方绑 2×1 恒等斜坡。
     */
    fun lut(
        depth: DepthData,
        hMat: Mat3,
        center: Pt,
        halfW: Double,
        halfH: Double,
        rot: Double,
        imgW: Double,
        imgH: Double,
    ): FloatArray? {
        if (depth.width <= 1 || depth.height <= 1 || imgW <= 0 || imgH <= 0 ||
            halfW <= 1e-6 || halfH <= 1e-6
        ) return null
        if (depth.values.size < depth.width * depth.height) return null

        val rad = rot * PI / 180.0
        val ca = cos(rad)
        val sa = sin(rad)
        val sx = depth.width.toDouble() / imgW
        val sy = depth.height.toDouble() / imgH

        // 1) 在贴花框内采一张深度场
        val n = rows * cols
        val raw = DoubleArray(n)
        var mn = Double.MAX_VALUE
        var mx = -Double.MAX_VALUE
        for (r in 0 until rows) {
            val ey = (2.0 * r / (rows - 1) - 1.0) * halfH
            for (c in 0 until cols) {
                val ex = (2.0 * c / (cols - 1) - 1.0) * halfW
                // shader 里 e = R(-rot)·d，这里反着来：d = R(rot)·e
                val ox = ca * ex - sa * ey
                val oy = sa * ex + ca * ey
                val p = hMat.map(center.x + ox, center.y + oy) ?: return null
                val v = sample(depth, (p.x * sx).toFloat(), (p.y * sy).toFloat())
                raw[r * cols + c] = v
                if (v < mn) mn = v
                if (v > mx) mx = v
            }
        }

        val span = max(mx - mn, 1e-6)
        // 深度一条横线上几乎不变（整块在远处的均匀墙面）时没有可用的形状信息
        if (span <= 0.004) return null

        // 2) 二维平滑：u 和 v 都要
        val k = gaussKernel(sigma)
        val sm = DoubleArray(n)
        for (r in 0 until rows) blur(sm, raw, r * cols, 1, cols, k)
        val tmp = sm.copyOf()
        for (c in 0 until cols) blur(sm, tmp, c, cols, rows, k)

        // 3) 二维平面拟合（最小二乘），残差才是「弯」
        val plane = fitPlane(sm) ?: return null

        val res = DoubleArray(n)
        var sq = 0.0
        for (r in 0 until rows) {
            val y = 2.0 * r / (rows - 1) - 1.0
            for (c in 0 until cols) {
                val x = 2.0 * c / (cols - 1) - 1.0
                val i = r * cols + c
                val e = (sm[i] - (plane[0] * x + plane[1] * y + plane[2])) / span
                res[i] = e
                sq += e * e
            }
        }
        val gate = min(1.0, sqrt(sq / res.size) / flatGate)
        if (gate < 1e-4) return null // 纯平面：连纹理都不用建

        // 4) 逐行积分弧长
        val du = 1.0 / (cols - 1)
        val out = FloatArray(n)
        val arc = DoubleArray(cols)
        val step = DoubleArray(cols)
        for (r in 0 until rows) {
            val base = r * cols
            for (c in 0 until cols) {
                val lo = if (c > 0) c - 1 else c
                val hi = if (c < cols - 1) c + 1 else c
                val g = (res[base + hi] - res[base + lo]) / ((hi - lo) * du)
                val gc = min(max(gain * gate * g, -3.0), 3.0)
                step[c] = sqrt(1.0 + gc * gc)
            }
            arc[0] = 0.0
            for (c in 1 until cols) arc[c] = arc[c - 1] + (step[c - 1] + step[c]) * 0.5 * du
            val total = max(arc[cols - 1], 1e-9)
            for (c in 0 until cols) out[base + c] = (arc[c] / total).toFloat()
        }
        return out
    }

    // ---------------------------------------------------------------- 内部

    private fun sample(d: DepthData, x: Float, y: Float): Double {
        val fx = min(max(x, 0f), d.width - 1.001f)
        val fy = min(max(y, 0f), d.height - 1.001f)
        val x0 = fx.toInt()
        val y0 = fy.toInt()
        val tx = (fx - x0).toDouble()
        val ty = (fy - y0).toDouble()
        val x1 = min(x0 + 1, d.width - 1)
        val y1 = min(y0 + 1, d.height - 1)
        val v00 = d.values[y0 * d.width + x0].toDouble()
        val v01 = d.values[y0 * d.width + x1].toDouble()
        val v10 = d.values[y1 * d.width + x0].toDouble()
        val v11 = d.values[y1 * d.width + x1].toDouble()
        val a = v00 * (1 - tx) + v01 * tx
        val b = v10 * (1 - tx) + v11 * tx
        return a * (1 - ty) + b * ty
    }

    /** 3σ 截断；test/warp_lut.py 用同一截断，两边不能各截各的。 */
    private fun gaussKernel(sigma: Double): DoubleArray {
        val n = max(1, (sigma * 3).roundToInt())
        val k = DoubleArray(n * 2 + 1) { i ->
            val x = (i - n).toDouble()
            exp(-x * x / (2 * sigma * sigma))
        }
        val s = k.sum()
        for (i in k.indices) k[i] /= s
        return k
    }

    /** 一维卷积写回 out（对 src 的 [start, start + stride*len) 序列）。 */
    private fun blur(out: DoubleArray, src: DoubleArray, start: Int, stride: Int, len: Int, k: DoubleArray) {
        val half = k.size / 2
        for (i in 0 until len) {
            var acc = 0.0
            for (j in k.indices) {
                val idx = min(max(i + j - half, 0), len - 1)
                acc += src[start + idx * stride] * k[j]
            }
            out[start + i * stride] = acc
        }
    }

    /** d ≈ a·x + b·y + c 的最小二乘（正规方程 3×3，克拉默法则）。退化返回 null。 */
    private fun fitPlane(v: DoubleArray): DoubleArray? {
        var sxx = 0.0; var sxy = 0.0; var syy = 0.0
        var sx = 0.0; var sy = 0.0; var n = 0.0
        var sxd = 0.0; var syd = 0.0; var sd = 0.0
        for (r in 0 until rows) {
            val y = 2.0 * r / (rows - 1) - 1.0
            for (c in 0 until cols) {
                val x = 2.0 * c / (cols - 1) - 1.0
                val d = v[r * cols + c]
                sxx += x * x; sxy += x * y; syy += y * y
                sx += x; sy += y; n += 1
                sxd += x * d; syd += y * d; sd += d
            }
        }
        val m = arrayOf(
            doubleArrayOf(sxx, sxy, sx),
            doubleArrayOf(sxy, syy, sy),
            doubleArrayOf(sx, sy, n),
        )
        val rhs = doubleArrayOf(sxd, syd, sd)
        val det = det3(m)
        if (abs(det) <= 1e-9) return null
        return DoubleArray(3) { col ->
            val a = arrayOf(m[0].copyOf(), m[1].copyOf(), m[2].copyOf())
            for (i in 0 until 3) a[i][col] = rhs[i]
            det3(a) / det
        }
    }

    private fun det3(m: Array<DoubleArray>): Double =
        m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) -
            m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
            m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])
}
