package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomographyTest {

    private fun assertClose(expected: Double, actual: Double, eps: Double = 1e-9, msg: String = "") {
        assertTrue(abs(expected - actual) <= eps, "$msg expected=$expected actual=$actual")
    }

    @Test
    fun mapsCornersOntoQuad() {
        val q = listOf(Pt(120.0, 80.0), Pt(980.0, 140.0), Pt(1050.0, 760.0), Pt(60.0, 700.0))
        val h = Homography.solve(q)
        assertNotNull(h)
        val unit = listOf(Pt(0.0, 0.0), Pt(1.0, 0.0), Pt(1.0, 1.0), Pt(0.0, 1.0))
        for (i in 0 until 4) {
            val p = h.map(unit[i])
            assertNotNull(p)
            assertClose(q[i].x, p.x, 1e-9, "corner $i x")
            assertClose(q[i].y, p.y, 1e-9, "corner $i y")
        }
    }

    @Test
    fun inverseRoundTrips() {
        val q = listOf(Pt(120.0, 80.0), Pt(980.0, 140.0), Pt(1050.0, 760.0), Pt(60.0, 700.0))
        val h = Homography.solve(q)!!
        val inv = h.inverse
        assertNotNull(inv)
        val inner = Pt(0.37, 0.61)
        val img = h.map(inner)!!
        val back = inv.map(img)!!
        assertClose(inner.x, back.x, 1e-9)
        assertClose(inner.y, back.y, 1e-9)
    }

    @Test
    fun degenerateQuadReturnsNull() {
        // 四个目标点全在一条直线上 → 单应退化
        val q = listOf(Pt(0.0, 0.0), Pt(100.0, 0.0), Pt(200.0, 0.0), Pt(300.0, 0.0))
        assertNull(Homography.solve(q))
    }

    @Test
    fun identityQuadGivesIdentityMapping() {
        val q = listOf(Pt(0.0, 0.0), Pt(1.0, 0.0), Pt(1.0, 1.0), Pt(0.0, 1.0))
        val h = Homography.solve(q)!!
        val p = h.map(0.25, 0.75)!!
        assertClose(0.25, p.x, 1e-9)
        assertClose(0.75, p.y, 1e-9)
    }

    @Test
    fun decalHalfKeepsLongestEdgeAtHu() {
        // 3:1 贴花放在 1:1 平面上：长边就是 hu，短边按比例缩
        val (a, b) = Homography.decalHalf(hu = 0.30, jacU = 1.0, jacV = 1.0, decalAspect = 340.0 / 1024.0)
        assertClose(0.30, a, 1e-12)
        assertClose(0.30 * (340.0 / 1024.0), b, 1e-12)

        // 上限 0.46：超了等比缩
        val (a2, b2) = Homography.decalHalf(hu = 0.90, jacU = 1.0, jacV = 1.0, decalAspect = 340.0 / 1024.0)
        assertClose(0.46, a2, 1e-12)
        assertClose(0.46 * (340.0 / 1024.0), b2, 1e-12)
    }
}
