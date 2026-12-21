package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FoldTest {
    // 正方形框（0..200），折线在 x=100 竖着穿过
    private val quad = listOf(Pt(10.0, 10.0), Pt(190.0, 10.0), Pt(190.0, 190.0), Pt(10.0, 190.0))
    private val seg = listOf(Pt(100.0, 10.0), Pt(100.0, 190.0))
    // 深度平面 z = c0*(x/W-0.5) + c1*(y/H-0.5) + c2：左 +0.4x+0.5，右 -0.4x+0.5，
    // 在折线上连续（都是 0.5），两侧斜率相反像一对墙角
    private val cLeft = doubleArrayOf(0.4, 0.0, 0.5)
    private val cRight = doubleArrayOf(-0.4, 0.0, 0.5)

    @Test
    fun splitBuildsPlaneDrivenPair() {
        val g = FoldGeom.split(quad, seg, cLeft, cRight, 200.0, 200.0)
        assertNotNull(g)
        assertEquals(0.5, g.u0, 1e-9)

        // 折线上两侧 uv 必须相等且 u==u0（不会撕图）
        for (i in 0..20) {
            val t = i / 20.0
            val p = Pt(100.0, 10.0 + 180.0 * t)
            val l = g.leftInv.map(p)
            val r = g.rightInv.map(p)
            assertNotNull(l); assertNotNull(r)
            assertTrue(abs(l.x - r.x) < 1e-6, "u seam mismatch at t=$t: ${l.x} vs ${r.x}")
            assertTrue(abs(l.y - r.y) < 1e-6, "v seam mismatch at t=$t: ${l.y} vs ${r.y}")
            assertTrue(abs(l.x - g.u0) < 1e-6, "crease u != u0: ${l.x}")
        }
        // 折线两端 v 归一到 0 与 1
        val vTop = g.leftInv.map(seg[0])!!.y
        val vBot = g.leftInv.map(seg[1])!!.y
        assertTrue(abs(vTop) < 1e-6 && abs(vBot - 1.0) < 1e-6, "v endpoints $vTop $vBot")

        // 左右参考中点分别落在 u=0 与 u=1
        val uLeft = g.leftInv.map(Pt(10.0, 100.0))!!.x
        val uRight = g.rightInv.map(Pt(190.0, 100.0))!!.x
        assertTrue(abs(uLeft) < 1e-6, "uLeft=$uLeft")
        assertTrue(abs(uRight - 1.0) < 1e-6, "uRight=$uRight")

        // uv ↔ 图像 往返：两侧内部点
        val probes = listOf(Pt(50.0, 100.0), Pt(60.0, 60.0), Pt(150.0, 100.0), Pt(140.0, 60.0))
        for (p in probes) {
            val uv = g.imageToUv(p)
            assertNotNull(uv)
            val back = g.uvToImage(uv.x, uv.y)
            assertNotNull(back)
            assertTrue(hypot(back.x - p.x, back.y - p.y) < 1e-6, "roundtrip $p -> $back")
        }

        val data = g.shaderData()
        assertEquals(16, data.size)
        assertEquals(1f, data[0])
        assertEquals(g.u0.toFloat(), data[10])
        // 右侧逆矩阵按列主序放进 [1..9]
        val m = g.rightInv.m
        val expect = doubleArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8])
        for (i in 0 until 9) {
            assertTrue(abs(data[1 + i] - expect[i].toFloat()) < 1e-6, "shaderData[${1 + i}]")
        }
    }

    @Test
    fun horizontalFoldFallsBackToNull() {
        // 横穿左右两边的线（不穿上下边）
        assertNull(
            FoldGeom.split(
                quad, listOf(Pt(10.0, 100.0), Pt(190.0, 100.0)),
                cLeft, cRight, 200.0, 200.0,
            )
        )
    }

    @Test
    fun detectorAcceptsSyntheticCreaseAndRejectsFlat() {
        val w = 200
        val h = 200
        val dw = 100
        val dh = 100
        val depthVals = FloatArray(dw * dh)
        for (yy in 0 until dh) for (xx in 0 until dw) {
            val u = (xx + 0.5) / dw - 0.5
            // 两个平面在 u=0（x=100）连续相交：左 +0.4u+0.5，右 -0.4u+0.5
            val z = if (u < 0) 0.5 + 0.4 * u else 0.5 - 0.4 * u
            depthVals[yy * dw + xx] = z.toFloat()
        }
        val depth = DepthData(depthVals, dw, dh)
        val grayVals = FloatArray(w * h) { i ->
            if ((i % w) < 100) 0f else 255f
        }
        val gray = GrayImage(grayVals, w, h)
        val q = listOf(Pt(10.0, 10.0), Pt(190.0, 10.0), Pt(190.0, 190.0), Pt(10.0, 190.0))

        val r = FoldDetect.detect(depth, gray, w.toDouble(), h.toDouble(), q)
        assertNotNull(r.detection, "synthetic crease rejected: ${r.message}")
        val d = r.detection
        val sx = (d.snapped.first.x + d.snapped.second.x) / 2.0
        assertTrue(abs(sx - 100.0) < 3.0, "snapped line x=$sx")
        assertTrue(d.score >= 8.0)
        assertTrue(d.purity >= 0.90)
        // 平面分侧定序：c1 是左平面（左斜率 +0.4），c2 是右平面（右斜率 -0.4）
        assertTrue(abs(d.c1[0] - 0.4) < 0.05 && abs(d.c2[0] + 0.4) < 0.05, "c1=${d.c1[0]} c2=${d.c2[0]}")

        // 检测结果直接喂 split：折线两侧应分别对应左右平面（c1=左、c2=右）
        val g = FoldGeom.split(
            q, listOf(d.snapped.first, d.snapped.second), d.c1, d.c2, w.toDouble(), h.toDouble(),
        )
        assertNotNull(g, "split rejected detected crease")
        val gap = kotlin.math.abs(g.u0 - 0.5)
        assertTrue(gap < 0.03, "u0=${g.u0}")

        // 纯平面深度必须拒绝
        val flatVals = FloatArray(dw * dh) { yy ->
            val xx = yy % dw
            (0.5 + 0.15 * ((xx + 0.5) / dw - 0.5)).toFloat()
        }
        val r2 = FoldDetect.detect(DepthData(flatVals, dw, dh), gray, w.toDouble(), h.toDouble(), q)
        assertNull(r2.detection, "flat should reject: ${r2.message}")
    }
}
