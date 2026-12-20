package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertTrue

/** 与 test/WarpCheck.swift 同一组用例、同一口径。 */
class WarpTest {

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

    private fun lut(d: DepthData, half: Double = 0.4): FloatArray? {
        val h = Homography.solve(quad) ?: return null
        return Warp.lut(d, h, Pt(0.5, 0.5), half, half, 0.0, imgW, imgH)
    }

    /** LUT 中间那一列的斜率（dt/du）。1.0 = 不扭曲。 */
    private fun midSlope(l: FloatArray): Double {
        val c = Warp.cols / 2
        val r = Warp.rows / 2
        val i = r * Warp.cols + c
        return (l[i + 1] - l[i - 1]) / 2.0 * (Warp.cols - 1)
    }

    private fun sideSlope(l: FloatArray, nearRight: Boolean): Double {
        val c = if (nearRight) Warp.cols - 4 else 3
        val r = Warp.rows / 2
        val i = r * Warp.cols + c
        return (l[i + 1] - l[i - 1]) / 2.0 * (Warp.cols - 1)
    }

    private fun check(name: String, ok: Boolean, detail: String = "") {
        assertTrue(ok, name + if (detail.isEmpty()) "" else " [$detail]")
    }

    @Test
    fun planeNoDistortion() {
        val plane = depth(128, 128) { x, y -> 0.55 + 0.20 * x + 0.10 * y }
        val l = lut(plane)
        if (l != null) {
            val mid = midSlope(l)
            val side = sideSlope(l, false)
            check("平面不扭", abs(mid - 1) < 0.002 && abs(side - 1) < 0.002, "mid=$mid side=$side")
        }
        // null 也可以：上层绑恒等斜坡
    }

    @Test
    fun cylinderWarpsAsExpected() {
        val cyl = depth(128, 128) { x, _ -> 0.80 - 0.35 * x * x }
        val l = lut(cyl)
        check("圆柱生成 LUT", l != null)
        val lut = l!!
        val mid = midSlope(lut)
        val left = sideSlope(lut, false)
        val right = sideSlope(lut, true)
        check("中心 dt/du < 0.95", mid < 0.95, mid.toString())
        check("两侧 > 中心 × 1.3", minOf(left, right) > mid * 1.3, "L=$left R=$right mid=$mid")

        var mono = true
        for (r in 0 until Warp.rows) {
            for (c in 1 until Warp.cols) {
                if (lut[r * Warp.cols + c] < lut[r * Warp.cols + c - 1] - 1e-6) mono = false
            }
        }
        check("每行严格单调", mono)

        var vdiff = 0.0
        for (c in 0 until Warp.cols) {
            vdiff = maxOf(vdiff, abs(lut[c].toDouble() - lut[(Warp.rows - 1) * Warp.cols + c].toDouble()))
        }
        check("上下两行一致 <0.01", vdiff < 0.01, vdiff.toString())
    }

    @Test
    fun planeWithNoiseStillPlane() {
        fun noise(x: Double, y: Double): Double {
            val v = sin(x * 127.1 + y * 311.7) * 43758.5453
            return (v - kotlin.math.floor(v)) - 0.5
        }
        val noisy = depth(128, 128) { x, y -> 0.55 + 0.20 * x + 0.10 * y + noise(x, y) * 0.008 }
        val l = lut(noisy)
        if (l != null) {
            val mid = midSlope(l)
            check("平面+噪声仍判平面", abs(mid - 1) < 0.005, "mid=$mid")
        }
    }

    @Test
    fun extremeInputsDoNotCrash() {
        // 2×2 深度图
        lut(DepthData(floatArrayOf(0.1f, 0.9f, 0.2f, 0.8f), 2, 2))
        // 常数深度 → nil
        check("常数深度返回 nil", lut(depth(32, 32) { _, _ -> 0.5 }) == null)
        // 贴花框完全在照片外
        val out = depth(32, 32) { x, _ -> 0.5 + 0.4 * x }
        Warp.lut(out, Homography.solve(quad)!!, Pt(3.0, 3.0), 0.4, 0.4, 0.0, imgW, imgH)
    }
}
