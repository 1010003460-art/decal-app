package com.wancai.decal.shared

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * FaceSurface（A 方案真 3D LUT）数学性质测试。
 * 用真实人脸 fixture 的 x/y 拓扑（有效嵌入，不会自交），z 由测试改写：
 * 平面 / 横向抛物柱面 / 受控唇点。fixture 在库里，CI 可跑。
 */
class FaceSurfaceTest {

    private val imgW = 658.0
    private val imgH = 980.0
    private val ident = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
    private val cx = 329.0
    private val cy = 490.0
    private val halfW = 60.0
    private val halfH = 50.0

    private fun find(rel: String): File? =
        listOf(File("../$rel"), File(rel), File("../../$rel")).firstOrNull { it.exists() }

    private fun fixturePts(): FloatArray? {
        val f = find("test/fixtures/face_surface_input.bin") ?: return null
        val b = f.readBytes()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.size / 4) { bb.getFloat() }
    }

    private fun lut(pts: FloatArray): SurfaceLut? =
        FaceSurface.lut(listOf(FaceLandmarks(pts)), ident, Pt(cx, cy), halfW, halfH, 0.0, imgW, imgH)

    private fun flat(pts: FloatArray): FloatArray = pts.copyOf().also {
        for (i in 0 until it.size / 3) it[i * 3 + 2] = 0f
    }

    private fun withZ(pts: FloatArray, z: (Double, Double) -> Double): FloatArray = pts.copyOf().also {
        for (i in 0 until it.size / 3) {
            it[i * 3 + 2] = z(it[i * 3].toDouble(), it[i * 3 + 1].toDouble()).toFloat()
        }
    }

    @Test
    fun flatFacingSurfaceIsIdentity() {
        val pts = fixturePts() ?: return
        val l = lut(flat(pts)) ?: error("flat face should cover box")
        assertTrue(l.usable, "coverage=${l.coverage}")
        for (r in 0 until l.rows) {
            for (c in 0 until l.cols) {
                assertEquals(c.toDouble() / (l.cols - 1), l.u(r, c).toDouble(), 3e-3, "u[$r,$c]")
                assertEquals(r.toDouble() / (l.rows - 1), l.v(r, c).toDouble(), 3e-3, "v[$r,$c]")
            }
        }
    }

    @Test
    fun horizontalCurvatureCompressesCenterAlongUOnly() {
        // 横向抛物柱面 z = 0.1·((x-0.5)/0.1)²：框边缘斜率 ≈1.8、中心 0 → 中心压扁、两侧拉伸
        val base = fixturePts() ?: return
        val l = lut(withZ(base) { x, _ -> 0.1 * ((x - 0.5) / 0.1).pow(2) })
        assertNotNull(l)
        val r = l.rows / 2
        fun slopeU(c: Int): Double =
            (l.u(r, c + 1).toDouble() - l.u(r, c - 1).toDouble()) / 2.0 * (l.cols - 1)

        val mid = slopeU(l.cols / 2)
        val left = slopeU(3)
        val right = slopeU(l.cols - 4)
        assertTrue(mid < 0.95, "中心 u' 斜率应 <1（压缩）: $mid")
        assertTrue(maxOf(left, right) > mid * 1.2, "两侧应更陡: L=$left R=$right mid=$mid")

        // 柱面与 y 无关 → v' 接近恒等（允许三角网在 y 向的插值误差）
        for (rr in 0 until l.rows) {
            for (c in 0 until l.cols) {
                assertEquals(rr.toDouble() / (l.rows - 1), l.v(rr, c).toDouble(), 2e-2, "v[$rr,$c]")
            }
        }
        // 单调
        for (rr in 0 until l.rows) {
            for (c in 1 until l.cols) {
                assertTrue(l.u(rr, c) >= l.u(rr, c - 1) - 1e-6f, "u 非单调 r=$rr c=$c")
            }
        }
    }

    @Test
    fun lipContactShadowFollowsThickness() {
        val base = fixturePts() ?: return
        val pts = flat(base)
        val m = FaceSurface.outerLower.size
        // 外唇下缘 y=490px（0.5H），内唇 y=470px → 厚 20px，带宽 0.7×20=14px；x 从 0.42W..0.58W
        for (i in 0 until m) {
            val x = 0.42 + 0.16 * i / (m - 1)
            val o = FaceSurface.outerLower[i] * 3
            pts[o] = x.toFloat()
            pts[o + 1] = 0.5f
            val q = FaceSurface.innerLower[i] * 3
            pts[q] = x.toFloat()
            pts[q + 1] = (0.5 - 20.0 / imgH).toFloat()
        }
        val l = lut(pts) ?: error("cover failed")
        val c = l.cols / 2 // x = 329
        val cell = 2.0 * halfH / (l.rows - 1)
        var anyShadow = false
        for (r in 0 until l.rows) {
            val y = cy - halfH + cell * r
            // 3×3 子采样：格 r 在 y ∈ [y, y+cell] 内平均，逐子点求期望
            var exp = 0.0
            for (iy in 0 until FaceSurface.shadowSub) {
                val ys = y + (iy + 0.5) / FaceSurface.shadowSub * cell
                val t = (ys - 490.0) / 14.0
                if (t > 0 && t < 1) exp += 0.7 * (1 - t).pow(1.5) / FaceSurface.shadowSub
            }
            val got = l.contact(r, c).toDouble()
            assertEquals(exp, got, 5e-3, "contact r=$r y=$y exp=$exp got=$got")
            if (exp > 0.05) anyShadow = true
        }
        assertTrue(anyShadow, "唇下应有阴影格")
        // 嘴角外（x < 外唇最小 x）无阴影
        for (r in 0 until l.rows) assertEquals(0.0, l.contact(r, 0).toDouble(), 1e-6, "r=$r")
    }

    @Test
    fun emptyOrTooShortInputsReturnNull() {
        assertTrue(FaceSurface.lut(emptyList(), ident, Pt(cx, cy), halfW, halfH, 0.0, imgW, imgH) == null)
        assertTrue(FaceSurface.lut(listOf(FaceLandmarks(FloatArray(30))), ident, Pt(cx, cy), halfW, halfH, 0.0, imgW, imgH) == null)
    }
}
