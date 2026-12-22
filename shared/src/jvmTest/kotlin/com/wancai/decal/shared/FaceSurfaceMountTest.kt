package com.wancai.decal.shared

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 「披挂式」轮廓裁剪 / 下颌深度续接 / 下颌接触阴影 / 自适应网格的数学性质测试。
 * 用真实人脸 fixture 的 x/y 拓扑（嵌入，不会自交），深度用合成图便于断言。
 */
class FaceSurfaceMountTest {

    private val imgW = 658.0
    private val imgH = 980.0
    private val ident = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))

    private fun find(rel: String): File? =
        listOf(File("../$rel"), File(rel), File("../../$rel")).firstOrNull { it.exists() }

    private fun fixturePts(): FloatArray? {
        val f = find("test/fixtures/face_surface_input.bin") ?: return null
        val b = f.readBytes()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.size / 4) { bb.getFloat() }
    }

    private fun lut(
        pts: FloatArray, cx: Double, cy: Double, halfW: Double, halfH: Double, depth: DepthData? = null,
    ): SurfaceLut? =
        FaceSurface.lut(listOf(FaceLandmarks(pts)), ident, Pt(cx, cy), halfW, halfH, 0.0, imgW, imgH, depth)

    private fun flat(pts: FloatArray): FloatArray = pts.copyOf().also {
        for (i in 0 until it.size / 3) it[i * 3 + 2] = 0f
    }

    @Test
    fun clipsAboveAndBesideContourKeepsBelowJaw() {
        val pts = fixturePts() ?: return
        val l = lut(pts, 329.0, 365.0, 200.0, 215.0) ?: error("cover failed")
        val rows = l.rows
        val cols = l.cols
        val c = cols / 2
        val rMid = rows / 2
        // 上方（y=150 < 额头 204）裁掉
        assertEquals(0.0, l.occ(0, c).toDouble(), 1e-6, "上方应裁掉")
        assertEquals(0.0, l.contact(0, c).toDouble(), 1e-6, "裁掉区不应有阴影")
        // 脸内正常
        assertTrue(l.occ(rMid, c) > 0.9, "脸内应可见 occ=${l.occ(rMid, c)}")
        // 左右两侧（x=129 / 529 在脸轮廓外）裁掉
        assertEquals(0.0, l.occ(rMid, 0).toDouble(), 1e-6, "左侧应裁掉")
        assertEquals(0.0, l.occ(rMid, cols - 1).toDouble(), 1e-6, "右侧应裁掉")
        // 下颌以下（y=580 > 下巴 560）保留；无深度时平着垂下（occ=1）
        assertTrue(l.occ(rows - 1, c) > 0.99, "下颌以下应续接 occ=${l.occ(rows - 1, c)}")
        assertTrue(l.contact(rows - 1, c) > 0.05, "下颌以下应有阴影 ${l.contact(rows - 1, c)}")
        // 脸列范围外、下颌以下也裁掉（不是整条横带往下挂）
        assertEquals(0.0, l.occ(rows - 1, 0).toDouble(), 1e-6, "脸侧列下方应裁掉")
    }

    @Test
    fun depthBackgroundBelowJawIsClipped() {
        val pts = fixturePts() ?: return
        // 合成深度 64×64：默认 1（前景）；左下角（x<0.5, y>0.5625 → 图像 y>551, x<329）为 0（背景）
        val dw = 64
        val dh = 64
        val dv = FloatArray(dw * dh) { i ->
            val x = i % dw
            val y = i / dw
            if (x < 32 && y >= 36) 0f else 1f
        }
        val l = lut(flat(pts), 329.0, 490.0, 100.0, 100.0, DepthData(dv, dw, dh)) ?: error("cover failed")
        val rows = l.rows
        val cols = l.cols
        // 下颌下方 y=560（底排 590 已超出 36px 阴影带）；左半 x<329 是背景 → 裁掉；右半 x>329 是前景 → 保留
        val rB = rows - 15
        assertEquals(0.0, l.occ(rB, 25).toDouble(), 1e-6, "下颌背景应裁掉")
        assertTrue(l.occ(rB, 75) > 0.99, "下颌前景应保留 occ=${l.occ(rB, 75)}")
        assertEquals(0.0, l.contact(rB, 25).toDouble(), 1e-6, "裁掉区阴影=0")
        assertTrue(l.contact(rB, 75) > 0.02, "保留区应有下颌阴影 ${l.contact(rB, 75)}")
    }

    @Test
    fun jawShadowDecaysBelowChin() {
        val pts = fixturePts() ?: return
        val l = lut(flat(pts), 329.0, 490.0, 100.0, 100.0) ?: error("cover failed")
        val c = l.cols / 2
        val rows = l.rows
        // 网格 y = 390..590 步长 2（格 r 覆盖 [390+2r, 392+2r]）：下颌 ~560 → 格 85 跨下颌线（AA 半覆盖）
        val first = 86
        val last = rows - 1
        assertTrue(l.contact(first, c) > 0.5, "紧贴下巴阴影应强 ${l.contact(first, c)}")
        val bottom = l.contact(last, c).toDouble()
        assertTrue(bottom in 0.01..0.1, "底部阴影应衰减 $bottom")
        for (r in first + 1..last) {
            assertTrue(
                l.contact(r, c) <= l.contact(r - 1, c) + 1e-4,
                "下颌阴影应向下单调衰减 r=$r ${l.contact(r - 1, c)} -> ${l.contact(r, c)}",
            )
        }
        assertTrue(l.contact(85, c) in 0.05..0.69, "跨界格应是半覆盖过渡 ${l.contact(85, c)}")
        assertTrue(l.contact(84, c) < 0.05, "下巴上方不应有下颌阴影 ${l.contact(84, c)}")
    }

    @Test
    fun belowJawKeepsSkinAndClipsClothes() {
        val pts = fixturePts() ?: return
        // 合成照片：y < 575 为肤色 (210,160,130)，y ≥ 575 为蓝衣 (60,90,140)
        val w = imgW.toInt()
        val h = imgH.toInt()
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            val cloth = y >= 575
            val r = if (cloth) 60 else 210
            val g = if (cloth) 90 else 160
            val b = if (cloth) 140 else 130
            var o = y * w * 4
            for (x in 0 until w) {
                rgba[o] = r.toByte(); rgba[o + 1] = g.toByte(); rgba[o + 2] = b.toByte(); rgba[o + 3] = 255.toByte()
                o += 4
            }
        }
        val photo = PhotoRgba(rgba, w, h)
        // 框 y 390..590 步长 2（格 r 覆盖 [390+2r, 392+2r]）；下巴 ~560 → 格 85
        val l = FaceSurface.lut(
            listOf(FaceLandmarks(flat(pts))), ident, Pt(329.0, 490.0), 100.0, 100.0, 0.0, imgW, imgH,
            null, photo,
        ) ?: error("cover failed")
        val c = l.cols / 2
        // 下颌以下、仍是皮肤（y≈566）保留
        assertTrue(l.occ(88, c) > 0.9, "下颌皮肤应保留 occ=${l.occ(88, c)}")
        // 衣领以下蓝衣（y≈580）裁掉
        assertEquals(0.0, l.occ(95, c).toDouble(), 1e-3, "衣服应裁掉 occ=${l.occ(95, c)}")
        // 衣服区阴影/贴花不出现：底行 occ=0
        assertEquals(0.0, l.occ(l.rows - 1, c).toDouble(), 1e-3, "底行衣服应裁掉")
    }

    @Test
    fun warmYellowClothesAreClipped() {
        val pts = fixturePts() ?: return
        // 合成照片：肤色 (210,160,130)，y ≥ 575 为黄衣 (240,200,100)——黄衣也过基础皮肤判据
        val w = imgW.toInt()
        val h = imgH.toInt()
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            val cloth = y >= 575
            val r = if (cloth) 240 else 210
            val g = if (cloth) 200 else 160
            val b = if (cloth) 100 else 130
            var o = y * w * 4
            for (x in 0 until w) {
                rgba[o] = r.toByte(); rgba[o + 1] = g.toByte(); rgba[o + 2] = b.toByte(); rgba[o + 3] = 255.toByte()
                o += 4
            }
        }
        val photo = PhotoRgba(rgba, w, h)
        val l = FaceSurface.lut(
            listOf(FaceLandmarks(flat(pts))), ident, Pt(329.0, 490.0), 100.0, 100.0, 0.0, imgW, imgH,
            null, photo,
        ) ?: error("cover failed")
        val c = l.cols / 2
        assertTrue(l.occ(88, c) > 0.9, "下颌皮肤应保留 occ=${l.occ(88, c)}")
        assertEquals(0.0, l.occ(95, c).toDouble(), 1e-3, "黄衣应裁掉 occ=${l.occ(95, c)}")
        assertEquals(0.0, l.occ(l.rows - 1, c).toDouble(), 1e-3, "底行黄衣应裁掉")
    }

    @Test
    fun beigeClothesAreClippedByEdge() {
        val pts = fixturePts() ?: return
        // 合成照片：肤色 (210,160,130)，y ≥ 578 为米色衣 (230,205,185)——米色衣也满足基础判据与脸部参考限幅
        val w = imgW.toInt()
        val h = imgH.toInt()
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            val cloth = y >= 578
            val r = if (cloth) 230 else 210
            val g = if (cloth) 205 else 160
            val b = if (cloth) 185 else 130
            var o = y * w * 4
            for (x in 0 until w) {
                rgba[o] = r.toByte(); rgba[o + 1] = g.toByte(); rgba[o + 2] = b.toByte(); rgba[o + 3] = 255.toByte()
                o += 4
            }
        }
        val photo = PhotoRgba(rgba, w, h)
        val l = FaceSurface.lut(
            listOf(FaceLandmarks(flat(pts))), ident, Pt(329.0, 490.0), 100.0, 100.0, 0.0, imgW, imgH,
            null, photo,
        ) ?: error("cover failed")
        val c = l.cols / 2
        assertTrue(l.occ(88, c) > 0.9, "下颌皮肤应保留 occ=${l.occ(88, c)}")
        assertEquals(0.0, l.occ(95, c).toDouble(), 1e-3, "米色衣应被边界阻断裁掉 occ=${l.occ(95, c)}")
        assertEquals(0.0, l.occ(l.rows - 1, c).toDouble(), 1e-3, "底行米色衣应裁掉")
    }

    @Test
    fun collarSkinEdgeIsAntiAliased() {
        val pts = fixturePts() ?: return
        // 合成照片：y < 578 肤色，y ≥ 578 蓝衣（衣领）；框 y 390..590 步长 2
        val w = imgW.toInt()
        val h = imgH.toInt()
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            val cloth = y >= 578
            val r = if (cloth) 60 else 210
            val g = if (cloth) 90 else 160
            val b = if (cloth) 140 else 130
            var o = y * w * 4
            for (x in 0 until w) {
                rgba[o] = r.toByte(); rgba[o + 1] = g.toByte(); rgba[o + 2] = b.toByte(); rgba[o + 3] = 255.toByte()
                o += 4
            }
        }
        val photo = PhotoRgba(rgba, w, h)
        val l = FaceSurface.lut(
            listOf(FaceLandmarks(flat(pts))), ident, Pt(329.0, 490.0), 100.0, 100.0, 0.0, imgW, imgH,
            null, photo,
        ) ?: error("cover failed")
        val c = 50
        // 衣领边界前一行（格 93，y≈576·578）应是半覆盖过渡，而不是 0/1 硬台阶
        assertTrue(l.occ(92, c) > 0.99, "皮肤末行应满覆盖 ${l.occ(92, c)}")
        assertTrue(l.occ(93, c) in 0.2f..0.8f, "衣领边界格应半透明过渡 ${l.occ(93, c)}")
        assertEquals(0.0, l.occ(94, c).toDouble(), 1e-3, "衣领以下应裁掉 ${l.occ(94, c)}")
    }

    @Test
    fun smallHoleInNeckSkinIsFilled() {
        val pts = fixturePts() ?: return
        // 肤色照片，衣领 y ≥ 578 为蓝衣，颈部中央 (323..329, 566..572) 有一小块蓝点（约 3×3 格）
        val w = imgW.toInt()
        val h = imgH.toInt()
        val rgba = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val cloth = y >= 578 || (x in 323 until 329 && y in 566 until 572)
                val r = if (cloth) 60 else 210
                val g = if (cloth) 90 else 160
                val b = if (cloth) 140 else 130
                val o = (y * w + x) * 4
                rgba[o] = r.toByte(); rgba[o + 1] = g.toByte(); rgba[o + 2] = b.toByte(); rgba[o + 3] = 255.toByte()
            }
        }
        val photo = PhotoRgba(rgba, w, h)
        val l = FaceSurface.lut(
            listOf(FaceLandmarks(flat(pts))), ident, Pt(329.0, 490.0), 100.0, 100.0, 0.0, imgW, imgH,
            null, photo,
        ) ?: error("cover failed")
        // 小洞（8 格 ≤ holeMaxCells=12）应回填：洞中心与四周都满覆盖
        assertTrue(l.occ(89, 48) > 0.9, "颈中小洞应回填 occ=${l.occ(89, 48)}")
        assertTrue(l.occ(88, 47) > 0.9, "小洞左上角应回填 occ=${l.occ(88, 47)}")
        // 回填只对小块生效，衣领仍被裁掉
        assertEquals(0.0, l.occ(95, 48).toDouble(), 1e-3, "衣领仍应裁掉 ${l.occ(95, 48)}")
    }

    @Test
    fun facialFeaturesGetReliefWarpAndShadow() {
        val pts = fixturePts() ?: return
        // 框 x 210..450, y 260..480（步长 2）：覆盖眉/眼/鼻/上唇
        val l = lut(pts, 330.0, 370.0, 120.0, 110.0) ?: error("cover failed")
        // 五官细节 z 进入弧长：鼻梁行（y=380，r=60）u 局灶斜率偏离 1（平面=0；无五官细节时更平）
        var maxDev = 0.0
        for (c in 1 until l.cols - 1) {
            val slope = (l.u(60, c + 1).toDouble() - l.u(60, c - 1)) / 2.0 * (l.cols - 1)
            val dev = kotlin.math.abs(slope - 1.0)
            if (dev > maxDev) maxDev = dev
        }
        assertTrue(maxDev > 0.3, "鼻梁行 u 斜率应有局部起伏 maxDev=$maxDev")
        // 五官阴影：眉→眼窝、鼻底有投影；鼻梁顶（朝上）不应发黑
        assertTrue(l.contact(29, 28) > 0.2, "左眼窝应有眉骨投影 ${l.contact(29, 28)}")
        assertTrue(l.contact(94, 64) > 0.25, "鼻底下方应有投影 ${l.contact(94, 64)}")
        assertTrue(l.contact(60, 64) < 0.05, "鼻梁不应发黑 ${l.contact(60, 64)}")
        // 平面 z 对照：无起伏 → u 恒等、眼窝/鼻底无投影阴影
        val f = lut(flat(pts), 330.0, 370.0, 120.0, 110.0) ?: error("cover failed")
        for (c in 1 until f.cols - 1) {
            assertEquals(c.toDouble() / (f.cols - 1), f.u(60, c).toDouble(), 3e-3, "平面 u[$c]")
        }
        assertEquals(0.0, f.contact(29, 28).toDouble(), 1e-4, "平面眼窝无投影")
        assertEquals(0.0, f.contact(94, 64).toDouble(), 1e-4, "平面鼻底无投影")
    }

    @Test
    fun adaptiveGridScalesWithBoxAndBudget() {
        val pts = fixturePts() ?: return
        // 400×300：cell = sqrt(120000/24000)=2.236 → 180×135
        val l = lut(flat(pts), 329.0, 490.0, 200.0, 150.0) ?: error("cover failed")
        assertEquals(180, l.cols)
        assertEquals(135, l.rows)
        assertTrue(l.cols * l.rows <= 25000, "${l.cols}x${l.rows}")
        // 60×40：小框 2px/格 → 31×21
        val s = lut(flat(pts), 329.0, 490.0, 30.0, 20.0) ?: error("cover failed")
        assertEquals(31, s.cols)
        assertEquals(21, s.rows)
        // 超大框：dim 上限兜底
        val b = lut(flat(pts), 329.0, 490.0, 2000.0, 1500.0) ?: error("cover failed")
        assertTrue(b.cols <= FaceSurface.maxCols && b.rows <= FaceSurface.maxRows, "${b.cols}x${b.rows}")
    }
}
