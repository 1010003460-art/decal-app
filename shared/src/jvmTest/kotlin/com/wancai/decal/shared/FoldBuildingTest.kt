package com.wancai.decal.shared

import java.awt.image.BufferedImage
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 用离线原型的真实建筑图数据校验 Kotlin 移植与 Python 同口径。
 * building.bin / building.png 不入库；本地存在时才跑（CI 无文件自动跳过）。
 */
class FoldBuildingTest {
    private fun find(rel: String): File? {
        val cands = listOf(File("../$rel"), File(rel), File("../../$rel"))
        return cands.firstOrNull { it.exists() }
    }

    private fun loadDepth(f: File): DepthData {
        DataInputStream(FileInputStream(f)).use { ins ->
            val w = ins.readInt()
            val h = ins.readInt()
            val v = FloatArray(w * h) { ins.readFloat() }
            return DepthData(v, w, h)
        }
    }

    private fun loadGray(f: File): GrayImage {
        val im: BufferedImage = ImageIO.read(f)
        val w = im.width
        val h = im.height
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val c = im.getRGB(x, y)
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            out[y * w + x] = (0.299 * r + 0.587 * g + 0.114 * b).toFloat()
        }
        return GrayImage(out, w, h)
    }

    @Test
    fun buildingCreaseMatchesOfflinePrototype() {
        val bin = find("test/fold_proto/building.bin") ?: return
        val png = find("test/building.png") ?: return
        val depth = loadDepth(bin)
        val gray = loadGray(png)
        val W = gray.width.toDouble()
        val H = gray.height.toDouble()
        val t0 = System.currentTimeMillis()

        val q1 = listOf(Pt(630.0, 270.0), Pt(795.0, 290.0), Pt(805.0, 395.0), Pt(640.0, 390.0))
        val r1 = FoldDetect.detect(depth, gray, W, H, q1)
        assertNotNull(r1.detection, "Q1 rejected: ${r1.message}")
        val d1 = r1.detection
        val l = QuadGeom.lineThrough(Pt(677.0, 176.0), Pt(743.0, 403.0))!!
        val e1 = QuadGeom.distPointLine(d1.snapped.first, l)
        val e2 = QuadGeom.distPointLine(d1.snapped.second, l)
        assertTrue(e1 < 12.0 && e2 < 12.0, "snap far from GT: $e1,$e2 | ${r1.message}")

        // 平面驱动双单应：与 test/fold_proto/golden_fold.py / fold_plane.py 同口径对照
        val geom = FoldGeom.split(q1, listOf(d1.snapped.first, d1.snapped.second), d1.c1, d1.c2, W, H)
        assertNotNull(geom, "FoldGeom.split rejected Q1")
        val uvLeft = geom.imageToUv(Pt(700.0, 390.0))
        val uvRight = geom.imageToUv(Pt(760.0, 360.0))
        assertNotNull(uvLeft)
        assertNotNull(uvRight)
        // 黄金值来自 test/fold_proto/fold_consistent.py（同吸附线、同 f=0.8W、同一只化口径，容差 2e-3 吸收吸附亚像素差）
        assertTrue(kotlin.math.abs(geom.u0 - 0.565931) < 2e-3, "u0=${geom.u0}")
        assertTrue(kotlin.math.abs(uvLeft.x - 0.340482) < 2e-3 && kotlin.math.abs(uvLeft.y - 0.635294) < 2e-3,
            "uvLeft=$uvLeft")
        assertTrue(kotlin.math.abs(uvRight.x - 0.700388) < 2e-3 && kotlin.math.abs(uvRight.y - 0.585144) < 2e-3,
            "uvRight=$uvRight")
        // 折线上左右 uv 一致、u==u0
        val mid = Pt((geom.top.x + geom.bottom.x) / 2, (geom.top.y + geom.bottom.y) / 2)
        val ml = geom.leftInv.map(mid)!!
        val mr = geom.rightInv.map(mid)!!
        assertTrue(kotlin.math.abs(ml.x - mr.x) < 1e-4 && kotlin.math.abs(ml.y - mr.y) < 1e-4, "seam $ml vs $mr")
        assertTrue(kotlin.math.abs(ml.x - geom.u0) < 1e-4, "seam u=${ml.x} u0=${geom.u0}")
        // 往返
        for (p in listOf(Pt(700.0, 390.0), Pt(760.0, 360.0), Pt(720.0, 400.0), Pt(780.0, 350.0))) {
            val uv = geom.imageToUv(p)!!
            val back = geom.uvToImage(uv.x, uv.y)!!
            assertTrue(kotlin.math.hypot(back.x - p.x, back.y - p.y) < 1e-6, "roundtrip $p -> $back")
        }
        println(
            "FoldGeom u0=%.4f uvL=(%.4f,%.4f) uvR=(%.4f,%.4f)".format(
                geom.u0, uvLeft.x, uvLeft.y, uvRight.x, uvRight.y
            )
        )

        val q2 = listOf(Pt(590.0, 300.0), Pt(810.0, 300.0), Pt(820.0, 400.0), Pt(600.0, 400.0))
        val r2 = FoldDetect.detect(depth, gray, W, H, q2)
        assertNotNull(r2.detection, "Q2 rejected: ${r2.message}")

        val flat = listOf(Pt(625.0, 300.0), Pt(695.0, 310.0), Pt(700.0, 380.0), Pt(630.0, 380.0))
        val r3 = FoldDetect.detect(depth, gray, W, H, flat)
        assertNull(r3.detection, "flat accepted: ${r3.message}")

        println("FoldBuildingTest ms=${System.currentTimeMillis() - t0} q1:${r1.message} q2:${r2.message} flat:${r3.message}")
    }

    /** 整图自动判断链：building 自动找到白立方体竖棱（真折角），bottle 不误判。 */
    @Test
    fun autoFoldFindsCubeCrease() {
        val bin = find("test/fold_proto/building.bin") ?: return
        val png = find("test/building.png") ?: return
        val depth = loadDepth(bin)
        val gray = loadGray(png)
        val W = gray.width.toDouble()
        val H = gray.height.toDouble()
        val t0 = System.currentTimeMillis()
        val r = FoldDetect.auto(depth, gray, W, H)
        val d = r.detection
        println("auto building ms=${System.currentTimeMillis() - t0} msg=${r.message} quad=${d?.quad} seg=${d?.snapped}")
        assertNotNull(d, "auto fold rejected: ${r.message}")
        val geom = FoldGeom.split(d.quad, listOf(d.snapped.first, d.snapped.second), d.c1, d.c2, W, H)
        assertNotNull(geom, "FoldGeom rejected auto quad ${d.quad}")
        val l = QuadGeom.lineThrough(Pt(677.0, 176.0), Pt(743.0, 403.0))!!
        val e1 = QuadGeom.distPointLine(d.snapped.first, l)
        val e2 = QuadGeom.distPointLine(d.snapped.second, l)
        assertTrue(e1 < 20.0 && e2 < 20.0, "snap not on cube crease: $e1,$e2 seg=${d.snapped}")
        // 框中心应在竖棱中点附近（默认贴花居中断痕）
        val cx = d.quad.sumOf { it.x } / 4
        val cy = d.quad.sumOf { it.y } / 4
        assertTrue(kotlin.math.abs(cx - 710.0) < 40.0 && kotlin.math.abs(cy - 337.0) < 40.0, "quad not centered on crease: ($cx,$cy)")

        val bbin = find("test/fold_proto/bottle.bin")
        val bpng = find("test/bottle.png")
        if (bbin != null && bpng != null) {
            val tb = System.currentTimeMillis()
            val rb = FoldDetect.auto(loadDepth(bbin), loadGray(bpng), 476.0, 644.0)
            println("auto bottle ms=${System.currentTimeMillis() - tb} msg=${rb.message} det=${rb.detection}")
            assertNull(rb.detection, "bottle false fold: ${rb.message}")
        }
    }

    /**
     * 视觉折角（台阶式凸出体）：wall_crop 的白墙左竖边处深度二面角只有 ~5°，深度双平面认不出，
     * 必须靠「强竖边 + 右侧竖缝/横缝消失点整流」走折角双单应；人脸/圆瓶无线族网格不能误判。
     */
    @Test
    fun autoFoldFindsStepWallEdge() {
        val bin = find("test/fold_proto/wall_crop.bin") ?: return
        val png = find("test/wall_crop.png") ?: return
        val depth = loadDepth(bin)
        val gray = loadGray(png)
        val W = gray.width.toDouble()
        val H = gray.height.toDouble()
        val t0 = System.currentTimeMillis()
        val r = FoldDetect.auto(depth, gray, W, H)
        val d = r.detection
        println("auto wall_crop ms=${System.currentTimeMillis() - t0} msg=${r.message} seg=${d?.snapped}")
        assertNotNull(d, "auto fold rejected: ${r.message}")
        assertNotNull(d.vp, "visual fold must carry FoldVp: ${r.message}")
        assertTrue(d.vp!!.sideRight, "white wall is the right side of the edge")
        // 吸附线落在白墙左竖边 x = -0.0927*y + 228.71（±6px）
        for (p in listOf(d.snapped.first, d.snapped.second)) {
            val ex = -0.0927 * p.y + 228.71
            assertTrue(kotlin.math.abs(p.x - ex) < 6.0, "snap not on wall edge: $p expect x=$ex")
        }
        val cx = d.quad.sumOf { it.x } / 4
        assertTrue(kotlin.math.abs(cx - 209.5) < 10.0, "quad not centered on edge: $cx")
        val geom = FoldGeom.split(d.quad, listOf(d.snapped.first, d.snapped.second), d.c1, d.c2, W, H, vp = d.vp)
        assertNotNull(geom, "FoldGeom rejected step-wall quad ${d.quad}")
        assertTrue(kotlin.math.abs(geom.u0 - 0.5) < 0.03, "u0=${geom.u0}")
        // 折线上两侧 uv 重合且 u==u0
        val mid = Pt(0.5 * (geom.top.x + geom.bottom.x), 0.5 * (geom.top.y + geom.bottom.y))
        val ml = geom.leftInv.map(mid)!!
        val mr = geom.rightInv.map(mid)!!
        assertTrue(kotlin.math.abs(ml.x - mr.x) < 1e-4 && kotlin.math.abs(ml.y - mr.y) < 1e-4, "seam $ml vs $mr")
        assertTrue(kotlin.math.abs(ml.x - geom.u0) < 1e-4, "seam u=${ml.x} u0=${geom.u0}")
        // 贴花框四角往返：两侧中点 uv 必须落在各自一侧（左 <u0，右 >u0）
        for (p in listOf(Pt(170.0, 200.0), Pt(250.0, 200.0), Pt(250.0, 250.0), Pt(170.0, 250.0))) {
            val uv = geom.imageToUv(p)!!
            assertTrue((p.x < 209.0) == (uv.x < geom.u0), "side mismatch $p -> $uv u0=${geom.u0}")
            val back = geom.uvToImage(uv.x, uv.y)!!
            assertTrue(kotlin.math.hypot(back.x - p.x, back.y - p.y) < 1e-6, "roundtrip $p -> $back")
        }

        // 人脸（竖图）没有完整的竖/横线族网格 → 不许触发视觉折角
        val fbin = find("test/fold_proto/face.bin")
        val fpng = find("test/face.png")
        if (fbin != null && fpng != null) {
            val fg = loadGray(fpng)
            val rf = FoldDetect.auto(loadDepth(fbin), fg, fg.width.toDouble(), fg.height.toDouble())
            println("auto face msg=${rf.message} det=${rf.detection}")
            assertNull(rf.detection, "face false fold: ${rf.message}")
        }
    }

    /** 地面主平面（GroundFit）：现有素材全是近景主体/立面，不能误判成地面；无素材的 CI 自动跳过。 */
    @Test
    fun groundFitRejectsPortraitBottleAndFacade() {
        val cases = listOf(
            Triple("test/fold_proto/face.bin", "test/face.png", "face"),
            Triple("test/fold_proto/bottle.bin", "test/bottle.png", "bottle"),
            Triple("test/fold_proto/building.bin", "test/building.png", "building"),
        )
        var ran = 0
        for ((bin, png, label) in cases) {
            val fb = find(bin) ?: continue
            val fp = find(png) ?: continue
            val g = loadGray(fp)
            val r = PlaneFit.detectGround(loadDepth(fb), g.width.toDouble(), g.height.toDouble())
            println("ground $label -> ${r.fit != null} ${r.message}")
            assertNull(r.fit, "$label false ground fit: ${r.message}")
            ran++
        }
        if (ran == 0) return
    }
}
