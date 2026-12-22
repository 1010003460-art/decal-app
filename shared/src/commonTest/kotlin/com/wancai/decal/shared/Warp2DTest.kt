package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

/** 深度 B 路径双向弧长 LUT（Warp.lut2D）单测：与 test/warp_lut.py 2D 校验同口径。 */
class Warp2DTest {

    private val imgW = 640.0
    private val imgH = 640.0
    private val quad = listOf(Pt(0.0, 0.0), Pt(imgW, 0.0), Pt(imgW, imgH), Pt(0.0, imgH))

    private fun depth(w: Int, h: Int, f: (Double, Double) -> Double): DepthData {
        val v = FloatArray(w * h)
        for (y in 0 until h) {
            val ny = 2.0 * y / (h - 1) - 1.0
            for (x in 0 until w) {
                val nx = 2.0 * x / (w - 1) - 1.0
                v[y * w + x] = minOf(maxOf(f(nx, ny), 0.0), 1.0).toFloat()
            }
        }
        return DepthData(v, w, h)
    }

    private fun lut(d: DepthData, half: Double = 0.4): Lut2D? {
        val h = Homography.solve(quad) ?: return null
        return Warp.lut2D(d, h, Pt(0.5, 0.5), half, half, 0.0, imgW, imgH)
    }

    private fun slopeU(l: Lut2D, r: Int, c: Int): Double =
        (l.u[r * l.cols + c + 1] - l.u[r * l.cols + c - 1]) / 2.0 * (l.cols - 1)

    private fun slopeV(l: Lut2D, r: Int, c: Int): Double =
        (l.v[(r + 1) * l.cols + c] - l.v[(r - 1) * l.cols + c]) / 2.0 * (l.rows - 1)

    private fun checkIdentity(l: Lut2D, tol: Double = 2e-3) {
        for (r in 0 until l.rows) {
            for (c in 0 until l.cols) {
                val u = l.u[r * l.cols + c].toDouble()
                val v = l.v[r * l.cols + c].toDouble()
                assertTrue(abs(u - c.toDouble() / (l.cols - 1)) < tol, "u[$r,$c]=$u")
                assertTrue(abs(v - r.toDouble() / (l.rows - 1)) < tol, "v[$r,$c]=$v")
            }
        }
    }

    @Test
    fun planeIsIdentity() {
        val l = lut(depth(128, 128) { x, y -> 0.55 + 0.20 * x + 0.10 * y })
        if (l != null) checkIdentity(l)
    }

    @Test
    fun noisePlaneStillIdentity() {
        fun noise(x: Double, y: Double): Double {
            val v = sin(x * 127.1 + y * 311.7) * 43758.5453
            return (v - kotlin.math.floor(v)) - 0.5
        }
        val l = lut(depth(128, 128) { x, y -> 0.55 + 0.20 * x + 0.10 * y + noise(x, y) * 0.008 })
        if (l != null) checkIdentity(l, tol=6e-3)
    }

    @Test
    fun xCylinderShapesUOnly() {
        val l = lut(depth(128, 128) { x, _ -> 0.80 - 0.35 * x * x })
        assertTrue(l != null, "x 圆柱应生成 LUT")
        val lut = l!!
        val r = lut.rows / 2
        val mid = slopeU(lut, r, lut.cols / 2)
        val left = slopeU(lut, r, 3)
        val right = slopeU(lut, r, lut.cols - 4)
        assertTrue(mid < 0.95, "中心 du'/du < 0.95: $mid")
        assertTrue(minOf(left, right) > mid * 1.3, "两侧 > 中心×1.3: L=$left R=$right mid=$mid")

        // 与 y 无关 → v' 恒等，u 每行相同
        for (rr in 0 until lut.rows) {
            for (c in 0 until lut.cols) {
                val v = lut.v[rr * lut.cols + c].toDouble()
                assertTrue(abs(v - rr.toDouble() / (lut.rows - 1)) < 2e-3, "v[$rr,$c]=$v")
                assertTrue(abs(lut.u[rr * lut.cols + c] - lut.u[r * lut.cols + c]) < 1e-4, "u 行间不一致")
            }
        }
        // 每行严格单调
        for (rr in 0 until lut.rows) {
            for (c in 1 until lut.cols) {
                assertTrue(lut.u[rr * lut.cols + c] >= lut.u[rr * lut.cols + c - 1] - 1e-6f)
            }
        }
    }

    @Test
    fun yCylinderShapesVOnly() {
        val l = lut(depth(128, 128) { _, y -> 0.80 - 0.35 * y * y })
        assertTrue(l != null, "y 圆柱应生成 LUT")
        val lut = l!!
        val c = lut.cols / 2
        val mid = slopeV(lut, lut.rows / 2, c)
        val top = slopeV(lut, 3, c)
        val bot = slopeV(lut, lut.rows - 4, c)
        assertTrue(mid < 0.95, "中心 dv'/dv < 0.95: $mid")
        assertTrue(minOf(top, bot) > mid * 1.3, "两侧 > 中心×1.3: T=$top B=$bot mid=$mid")

        for (r in 0 until lut.rows) {
            for (cc in 0 until lut.cols) {
                val u = lut.u[r * lut.cols + cc].toDouble()
                assertTrue(abs(u - cc.toDouble() / (lut.cols - 1)) < 2e-3, "u[$r,$cc]=$u")
            }
        }
    }

    @Test
    fun extremeInputsDoNotCrash() {
        lut(DepthData(floatArrayOf(0.1f, 0.9f, 0.2f, 0.8f), 2, 2))
        assertTrue(lut(depth(32, 32) { _, _ -> 0.5 }) == null)
        val h = Homography.solve(quad)!!
        Warp.lut2D(depth(32, 32) { x, _ -> 0.5 + 0.4 * x }, h, Pt(3.0, 3.0), 0.4, 0.4, 0.0, imgW, imgH)
    }
}
