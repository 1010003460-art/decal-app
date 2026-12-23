package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 美颜参数 / 五官几何 / 液化位移场测试。 */
class RetouchTest {

    private val w = 658.0
    private val h = 980.0
    private val ys = h / w

    /** 构造一张 478 点合成人脸：坐标按 FaceGeo 单位（横轴 u；纵向 yv = 像素Y / 图宽）给。 */
    private fun syntheticFace(): FloatArray {
        val a = FloatArray(478 * 3)
        fun put(i: Int, xv: Double, yv: Double) {
            a[i * 3] = xv.toFloat()
            a[i * 3 + 1] = (yv / ys).toFloat()
        }
        put(234, 0.30, 0.55); put(454, 0.70, 0.55)      // 颧区
        put(172, 0.33, 0.68); put(397, 0.67, 0.68)      // 下颌角
        put(10, 0.50, 0.40); put(152, 0.50, 0.75)       // 额顶 / 下巴
        put(33, 0.37, 0.52); put(133, 0.43, 0.52)       // 左眼
        put(263, 0.57, 0.52); put(362, 0.63, 0.52)      // 右眼
        put(98, 0.46, 0.58); put(327, 0.54, 0.58)       // 鼻翼
        put(61, 0.42, 0.65); put(291, 0.58, 0.65)       // 嘴角
        put(13, 0.50, 0.64); put(14, 0.50, 0.66)        // 上下唇
        put(70, 0.40, 0.46); put(63, 0.41, 0.455); put(105, 0.39, 0.465)   // 左眉
        put(300, 0.60, 0.46); put(293, 0.59, 0.455); put(334, 0.61, 0.465) // 右眉
        return a
    }

    /** FaceGeo 纵向坐标 → sampleOffset 的 v（按图高归一化）。 */
    private fun vOf(yv: Double) = (yv / ys).toFloat()

    private fun geo(): FaceGeo {
        val g = RetouchGeo.from(syntheticFace(), w, h)
        assertNotNull(g)
        return g
    }

    private fun offset(g: FaceGeo, p: RetouchParams, u: Double, yv: Double): FloatArray {
        val out = FloatArray(2)
        RetouchGeo.sampleOffset(g, p, u, vOf(yv).toDouble(), out)
        return out
    }

    // ------------------------------------------------------------ 参数

    @Test
    fun params_identity_and_presets() {
        assertTrue(RetouchParams().isIdentity)
        assertFalse(RetouchParams.NONE.hasTone)
        assertFalse(RetouchParams.NONE.hasShape)

        assertFalse(RetouchParams.ORIGINAL.isIdentity)
        assertTrue(RetouchParams.ORIGINAL.hasTone)
        assertFalse(RetouchParams.ORIGINAL.hasShape)

        assertTrue(RetouchParams.NATURAL.hasTone && RetouchParams.NATURAL.hasShape)
        assertTrue(RetouchParams.FINE.hasTone && RetouchParams.FINE.hasShape)
        for (p in listOf(RetouchParams.ORIGINAL, RetouchParams.NATURAL, RetouchParams.FINE)) {
            assertEquals(p, p.clamped(), "预设应都在 0..1 内")
            // 预设保持克制：不超过 0.6
            for (k in listOf("smooth", "whiten", "even", "faceSlim", "eyeSize", "noseSlim", "lipFull", "browLift")) {
                assertTrue(p.value(k) in 0f..0.6f, "$k=${p.value(k)}")
            }
        }
    }

    @Test
    fun params_with_clamps_and_ignores_unknown() {
        val p = RetouchParams()
        assertEquals(1f, p.with("smooth", 3f).smooth)
        assertEquals(0f, p.with("whiten", -1f).whiten)
        assertEquals(p, p.with("nope", 0.5f))
        val q = p.with("eyeSize", 0.4f).with("faceSlim", 0.2f)
        assertEquals(0.4f, q.eyeSize)
        assertEquals(0.2f, q.faceSlim)
        assertEquals(0f, q.value("nope"))
        assertEquals(q, RetouchParams(eyeSize = 0.4f, faceSlim = 0.2f))
    }

    // ------------------------------------------------------------ 几何

    @Test
    fun geo_extracts_landmarks_and_rejects_bad_input() {
        val g = geo()
        assertTrue(abs(g.ys * w - h) < 1e-6, "ys 应为图高/图宽")
        assertEquals(0.40, g.faceW, 1e-4)
        assertEquals(0.35, g.faceH, 1e-4)
        assertEquals(0.40, g.eyeLX, 1e-4)
        assertEquals(0.60, g.eyeRX, 1e-4)
        assertEquals(0.50, g.chinX, 1e-4)

        assertNull(RetouchGeo.from(FloatArray(100), w, h))
        assertNull(RetouchGeo.from(FloatArray(478 * 3), w, h))
        assertNull(RetouchGeo.from(syntheticFace(), 0.0, h))
        assertNull(RetouchGeo.from(syntheticFace(), w, 0.0))
    }

    @Test
    fun face_box_pads_and_clamps() {
        val b = RetouchGeo.faceBox(syntheticFace(), pad = 0.25f)
        assertNotNull(b)
        assertTrue(b[0] < 0.30 && b[2] > 0.70)
        assertTrue(b[1] in 0f..1f && b[3] in 0f..1f)
        assertNull(RetouchGeo.faceBox(FloatArray(478 * 3), 0.25f))
        assertNull(RetouchGeo.faceBox(FloatArray(10), 0.25f))
    }

    // ------------------------------------------------------------ 位移场

    @Test
    fun zero_params_give_zero_offset() {
        val g = geo()
        for ((u, yv) in listOf(0.30 to 0.55, 0.40 to 0.52, 0.50 to 0.65, 0.10 to 0.10)) {
            val o = offset(g, RetouchParams.NONE, u, yv)
            assertTrue(abs(o[0]) == 0f && abs(o[1]) == 0f)
        }
    }

    @Test
    fun face_slim_pulls_cheeks_inward_symmetrically() {
        val g = geo()
        val p = RetouchParams(faceSlim = 0.5f)
        // 反向采样：左颊（正向位移 +x 向内）→ offset x 为负；右颊相反
        val l = offset(g, p, 0.30, 0.55)
        val r = offset(g, p, 0.70, 0.55)
        assertTrue(l[0] < -1e-4f, "左颊 offset=${l[0]}")
        assertTrue(r[0] > 1e-4f, "右颊 offset=${r[0]}")
        assertEquals(-l[0], r[0], 1e-5f, "左右应对称")
        // 下巴轻微上提：正向 dy<0 → offset y > 0
        val chin = offset(g, p, 0.50, 0.75)
        assertTrue(chin[1] > 1e-4f, "下巴 offsetY=${chin[1]}")
        // 远处不受影响
        val far = offset(g, p, 0.05, 0.10)
        assertTrue(abs(far[0]) < 1e-12f && abs(far[1]) < 1e-12f)
        // 强度单调：参数越大位移越大
        val strong = offset(g, RetouchParams(faceSlim = 1f), 0.30, 0.55)
        assertTrue(abs(strong[0]) > abs(l[0]) * 1.8f)
    }

    @Test
    fun eye_size_expands_radially_and_stays_finite_at_center() {
        val g = geo()
        val p = RetouchParams(eyeSize = 0.5f)
        // 眼心右侧：正向 dx>0（远离眼心）→ 反向 offset x < 0；左侧相反
        val rr = offset(g, p, 0.42, 0.52)
        val ll = offset(g, p, 0.38, 0.52)
        assertTrue(rr[0] < -1e-4f, "右半边 offset=${rr[0]}")
        assertTrue(ll[0] > 1e-4f, "左半边 offset=${ll[0]}")
        assertEquals(-rr[0], ll[0], 1e-5f)
        // 眼心处不除零、不出 NaN
        val c = offset(g, p, 0.40, 0.52)
        assertTrue(c[0].isFinite() && c[1].isFinite())
        assertTrue(abs(c[0]) < 1e-4f && abs(c[1]) < 1e-4f)
        // 右眼同样生效
        val er = offset(g, p, 0.62, 0.52)
        assertTrue(er[0] < -1e-4f)
    }

    @Test
    fun nose_slim_lip_full_and_brow_lift_directions() {
        val g = geo()
        // 瘦鼻：左鼻翼反向 offset x<0，右鼻翼 >0，对称
        val nose = RetouchParams(noseSlim = 0.6f)
        val nl = offset(g, nose, 0.46, 0.58)
        val nr = offset(g, nose, 0.54, 0.58)
        assertTrue(nl[0] < -1e-4f)
        assertTrue(nr[0] > 1e-4f)
        assertEquals(-nl[0], nr[0], 1e-5f)

        // 丰唇：嘴角向外（左嘴角正向 -x → 反向 offset x>0），上唇向上/下唇向下
        val lip = RetouchParams(lipFull = 0.6f)
        val ml = offset(g, lip, 0.42, 0.65)
        val mr = offset(g, lip, 0.58, 0.65)
        assertTrue(ml[0] > 1e-4f, "左嘴角 offset=${ml[0]}")
        assertTrue(mr[0] < -1e-4f, "右嘴角 offset=${mr[0]}")
        val top = offset(g, lip, 0.50, 0.64)
        val bot = offset(g, lip, 0.50, 0.66)
        assertTrue(top[1] > 1e-4f, "上唇 offsetY=${top[1]}")
        assertTrue(bot[1] < -1e-4f, "下唇 offsetY=${bot[1]}")

        // 提眉：正向向上（dy<0）→ 反向 offset y>0
        val brow = RetouchParams(browLift = 0.6f)
        val bl = offset(g, brow, 0.40, 0.46)
        val br = offset(g, brow, 0.60, 0.46)
        assertTrue(bl[1] > 1e-4f, "左眉 offsetY=${bl[1]}")
        assertTrue(br[1] > 1e-4f, "右眉 offsetY=${br[1]}")
    }

    @Test
    fun displacement_field_grid_matches_sample_offset() {
        val g = geo()
        val p = RetouchParams.FINE
        val cols = 8
        val rows = 6
        val f = RetouchGeo.displacementField(g, p, cols, rows)
        assertEquals(cols * rows * 4, f.size)
        val tmp = FloatArray(2)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val u = (c + 0.5) / cols
                val v = (r + 0.5) / rows
                RetouchGeo.sampleOffset(g, p, u, v, tmp)
                val o = (r * cols + c) * 4
                assertEquals(tmp[0], f[o], 1e-6f)
                assertEquals(tmp[1], f[o + 1], 1e-6f)
                assertEquals(0f, f[o + 2])
                assertEquals(1f, f[o + 3])
            }
        }
        val zero = RetouchGeo.displacementField(g, RetouchParams.NONE, 4, 3)
        assertTrue(zero.all { it == 0f || it == 1f })
    }

    @Test
    fun doc_snapshot_restores_retouch_and_reset_clears_it() {
        val doc = DecalDoc()
        assertTrue(doc.retouch.isIdentity)
        val snap = doc.snapshot()
        doc.retouch = RetouchParams.FINE
        assertFalse(doc.snapshot().retouch.isIdentity)
        doc.restore(snap)
        assertTrue(doc.retouch.isIdentity, "撤销应还原美颜参数")
        doc.retouch = RetouchParams(whiten = 0.3f, eyeSize = 0.2f)
        doc.resetAll()
        assertTrue(doc.retouch.isIdentity, "重置全部应清空美颜")
    }

    // ------------------------------------------------------------ 换肤色 / 换唇色

    @Test
    fun skin_tone_params_and_presets() {
        assertEquals(7, SkinTones.ALL.size)
        assertNull(SkinTones.of(0), "原肤不参与换色计算")
        for (t in SkinTones.ALL) {
            if (t.id == 0) continue
            assertNotNull(SkinTones.of(t.id)) // 1..6 都有算法参数
        }
        val p = RetouchParams().withSkinTone(5)
        assertEquals(5, p.skinTone)
        assertTrue(p.skinToneStrength > 0f, "选肤色时自动启用强度")
        assertTrue(p.hasColor && p.hasTone && !p.isIdentity)
        assertEquals(p.skinToneStrength, p.value("skinToneStrength"))
        assertEquals(0.4f, p.with("skinToneStrength", 0.4f).skinToneStrength)
        assertTrue(p.withSkinTone(0).isIdentity, "选原肤应清零肤色参数")
        assertTrue(RetouchParams(skinTone = 3, skinToneStrength = 0f).isIdentity)
        assertEquals(1f, RetouchParams(skinTone = 2, skinToneStrength = 3f).clamped().skinToneStrength)
    }

    @Test
    fun lip_color_params_and_snapshot() {
        val red = 0xFFD02D3A.toInt()
        val p = RetouchParams().withLipColor(red)
        assertEquals(red, p.lipColor)
        assertTrue(p.lipColorStrength > 0f, "选唇色时自动启用强度")
        assertTrue(p.hasColor && p.hasTone && !p.isIdentity)
        assertEquals(p.lipColorStrength, p.value("lipColorStrength"))
        assertEquals(0.5f, p.with("lipColorStrength", 0.5f).lipColorStrength)
        assertTrue(p.withLipColor(0).isIdentity, "选原唇应清零唇色参数")
        assertTrue(RetouchParams(lipColor = red, lipColorStrength = 0f).isIdentity)

        val doc = DecalDoc()
        doc.retouch = p
        val snap = doc.snapshot()
        doc.retouch = RetouchParams.NONE
        doc.restore(snap)
        assertEquals(red, doc.retouch.lipColor)
    }

    @Test
    fun lip_geo_polygon_marks_mouth_and_follows_lip_full() {
        val pts = syntheticFace()
        // 外唇环围成矩形 [0.44,0.62]×[0.63,0.67]（FaceGeo 单位），内唇环为中间细缝
        putRing(pts, LipGeo.OUTER, 0.44, 0.62, 0.63, 0.67, ys)
        putRing(pts, LipGeo.INNER, 0.47, 0.59, 0.648, 0.652, ys)
        val wPx = 658; val hPx = 980
        val outer = LipGeo.polygon(pts, wPx, hPx, null, null, false)
        val inner = LipGeo.polygon(pts, wPx, hPx, null, null, true)
        assertNotNull(outer); assertNotNull(inner)
        val cx = (0.53 * wPx).toFloat(); val cy = (0.64 * hPx / ys).toFloat()
        assertTrue(LipGeo.inside(outer, cx, cy), "上唇在外唇环内")
        assertFalse(LipGeo.inside(inner, cx, cy), "上唇不在内唇环（口腔）内")
        assertFalse(LipGeo.inside(outer, (0.1 * wPx).toFloat(), (0.1 * hPx / ys).toFloat()), "远处不应被涂色")

        val g = geo()
        val moved = LipGeo.polygon(pts, wPx, hPx, g, RetouchParams(lipFull = 1f), false)
        assertNotNull(moved)
        var maxDelta = 0f
        for (i in outer.indices) maxDelta = maxOf(maxDelta, abs(moved[i] - outer[i]))
        assertTrue(maxDelta > 0.5f, "丰唇时唇色多边形应跟随位移，maxDelta=$maxDelta")
    }

    @Test
    fun face_protect_chroma_weight_excludes_eyes_teeth_and_beard() {
        fun ycbcr(r: Float, g: Float, b: Float): Triple<Float, Float, Float> = Triple(
            0.299f * r + 0.587f * g + 0.114f * b,
            -0.168736f * r - 0.331264f * g + 0.5f * b + 128f,
            0.5f * r - 0.418688f * g - 0.081312f * b + 128f,
        )
        val fair = ycbcr(230f, 190f, 170f)
        val tan = ycbcr(170f, 120f, 90f)
        val eyeWhite = ycbcr(240f, 240f, 240f)
        val tooth = ycbcr(235f, 230f, 220f)
        val beard = ycbcr(60f, 50f, 45f)
        val skinFair = FaceProtect.chromaWeight(fair.first, fair.second, fair.third)
        val skinTan = FaceProtect.chromaWeight(tan.first, tan.second, tan.third)
        assertTrue(skinFair > 0.95f && skinTan > 0.95f, "正常肤色权重应接近 1：$skinFair $skinTan")
        assertTrue(FaceProtect.chromaWeight(eyeWhite.first, eyeWhite.second, eyeWhite.third) < 0.05f, "眼白应排除")
        assertTrue(FaceProtect.chromaWeight(tooth.first, tooth.second, tooth.third) < 0.15f, "牙齿应排除")
        assertTrue(FaceProtect.chromaWeight(beard.first, beard.second, beard.third) < 0.05f, "胡须应排除")
    }

    @Test
    fun face_protect_zones_exclude_eyes_brows_and_lips() {
        val pts = syntheticFace()
        putRing(pts, LipGeo.OUTER, 0.44, 0.62, 0.63, 0.67, ys)
        putRing(pts, LipGeo.INNER, 0.47, 0.59, 0.648, 0.652, ys)
        // 补齐眼/眉几何用的轮廓点
        for (i in intArrayOf(7, 163, 144, 145, 153, 154, 155)) putLip(pts, i, 0.40, 0.52, ys)
        for (i in intArrayOf(249, 390, 373, 374, 380, 381, 382)) putLip(pts, i, 0.60, 0.52, ys)
        for (i in intArrayOf(66, 107, 108)) putLip(pts, i, 0.40, 0.46, ys)
        for (i in intArrayOf(296, 299, 298)) putLip(pts, i, 0.60, 0.46, ys)
        val wPx = 658; val hPx = 980
        val zones = FaceProtect.Zones.from(pts, wPx, hPx, geo(), RetouchParams.NONE)
        assertNotNull(zones)
        fun at(u: Double, yv: Double): Float =
            zones.keep(u.toFloat(), (yv / ys).toFloat(),
                (u * wPx).toFloat(), (yv * wPx).toFloat())
        assertTrue(at(0.40, 0.52) < 0.05f, "左眼应排除")
        assertTrue(at(0.60, 0.52) < 0.05f, "右眼应排除")
        assertTrue(at(0.40, 0.46) < 0.05f, "左眉应排除")
        assertTrue(at(0.60, 0.46) < 0.05f, "右眉应排除")
        assertTrue(at(0.53, 0.65) < 0.05f, "嘴唇应排除")
        assertTrue(at(0.50, 0.58) > 0.95f, "鼻梁皮肤不应被排除")
    }

    @Test
    fun lip_geo_detects_self_intersecting_profile_ring() {
        val pts = syntheticFace()
        putRing(pts, LipGeo.OUTER, 0.44, 0.62, 0.63, 0.67, ys)
        val ok = LipGeo.polygon(pts, 658, 980, null, null, false)
        assertNotNull(ok)
        assertFalse(LipGeo.unreliable(ok), "正常闭合唇环不应判为自交")
        // 极端正侧面唇环压缩翻转后出现边自交
        val bow = floatArrayOf(
            0f, 0f, 100f, 100f, 100f, 0f, 0f, 100f,
            10f, 10f, 90f, 90f, 90f, 10f, 10f, 90f,
        )
        assertTrue(LipGeo.unreliable(bow), "自交唇环应判为不可靠")
        val hull = LipGeo.convexHull(bow)
        assertEquals(4, hull.size / 2, "凸包应还原为外接矩形")
        assertFalse(LipGeo.unreliable(hull), "凸包不应自交")
        assertTrue(LipGeo.inside(hull, 50f, 50f))
    }
}

private fun putLip(pts: FloatArray, idx: Int, x: Double, y: Double, ys: Double) {
    pts[idx * 3] = x.toFloat()
    pts[idx * 3 + 1] = (y / ys).toFloat()
}

/** 把 20 个轮廓点均匀铺在矩形周长上（闭合环，供射线法测试）。 */
private fun putRing(
    pts: FloatArray, ids: IntArray, x0: Double, x1: Double, y0: Double, y1: Double, ys: Double,
) {
    val n = ids.size
    for (k in 0 until n) {
        val s = 4.0 * k / n
        val (x, y) = when {
            s < 1.0 -> Pair(x0 + (x1 - x0) * s, y0)
            s < 2.0 -> Pair(x1, y0 + (y1 - y0) * (s - 1.0))
            s < 3.0 -> Pair(x1 - (x1 - x0) * (s - 2.0), y1)
            else -> Pair(x0, y1 - (y1 - y0) * (s - 3.0))
        }
        pts[ids[k] * 3] = x.toFloat()
        pts[ids[k] * 3 + 1] = (y / ys).toFloat()
    }
}
