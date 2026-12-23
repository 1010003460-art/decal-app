package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 文档模型 / 文件夹 / 撤销 / 预设 / 布局 / 几何的工具测试（对应界面原型全部交互规则）。 */
class DecalDocTest {

    private fun newDoc(): DecalDoc = DecalDoc()

    @Test
    fun seed_scene_has_badge_over_sticker() {
        val d = newDoc()
        assertEquals(2, d.layers.size)
        assertEquals("徽标", d.layers[0].name)
        assertEquals("贴花", d.layers[1].name)
        assertEquals(LayerKind.BADGE, d.layers[0].kind)
        assertEquals(LayerKind.STICKER, d.layers[1].kind)
        assertEquals(d.layers[1].id, d.activeId)
        assertTrue(d.selected)
        assertEquals(BgKind.SCENE, d.bg?.kind)
        assertEquals(listOf("徽标", "贴花"), d.visibleElements().map { it.name })
        assertEquals(listOf("贴花", "徽标"), d.renderOrder().map { it.name })
    }

    @Test
    fun reset_all_leaves_empty_canvas() {
        val d = newDoc()
        d.resetAll(1080.0, 1920.0)
        assertTrue(d.layers.isEmpty())
        assertNull(d.activeId)
        assertFalse(d.selected)
        assertEquals(BgKind.SCENE, d.bg?.kind)
        assertTrue(d.retouch.isIdentity)
    }

    @Test
    fun folder_create_rename_group_and_nesting() {
        val d = newDoc()
        val sticker = d.layers.first { it.kind == LayerKind.STICKER }.id
        val badge = d.layers.first { it.kind == LayerKind.BADGE }.id

        val f1 = d.addFolder()
        assertEquals("文件夹", d.byId(f1)?.name)
        assertTrue(d.byId(f1)!!.isFolder)
        assertFalse(d.selected)

        assertTrue(d.rename(f1, "前景"))
        assertFalse(d.rename(f1, "   ")) // 空名拒绝
        assertEquals("前景", d.byId(f1)?.name)

        // 拖进文件夹：parent 指向文件夹且展开
        assertTrue(d.dragMove(sticker, f1, into = true))
        assertEquals(f1, d.byId(sticker)?.parent)
        assertEquals(f1, d.activeId)
        // 再拖徽标进去
        assertTrue(d.dragMove(badge, f1, into = true))
        assertEquals(f1, d.byId(badge)?.parent)
        assertEquals(2, d.layers.count { it.parent == f1 })

        // 编组文件夹 → 嵌套文件夹
        val f2 = d.group(f1)
        assertNotNull(f2)
        assertEquals(f2, d.byId(f1)?.parent)
        assertEquals(f1, d.byId(sticker)?.parent)
        assertEquals(f1, d.byId(badge)?.parent)

        // 不能把自己/自身子孙拖进自身
        assertFalse(d.dragMove(f2, f1, into = true))
        assertFalse(d.dragMove(f1, sticker, into = false))

        // 不能拖到非文件夹的 into
        assertFalse(d.dragMove(sticker, badge, into = true))

        // 折叠保存
        d.toggleCollapsed(f1)
        assertTrue(d.byId(f1)!!.collapsed)
        d.toggleCollapsed(f1)
        assertFalse(d.byId(f1)!!.collapsed)
    }

    @Test
    fun folder_hide_inherits_to_descendants_and_restores() {
        val d = newDoc()
        val sticker = d.layers.first { it.kind == LayerKind.STICKER }.id
        val badge = d.layers.first { it.kind == LayerKind.BADGE }.id
        val f = d.addFolder()
        d.dragMove(sticker, f, into = true)
        d.dragMove(badge, f, into = true)
        assertEquals(2, d.visibleElements().size)

        d.toggleVisible(f)
        assertEquals(0, d.visibleElements().size)
        // 子级自身 visible 仍是 true（继承隐藏）
        assertTrue(d.byId(sticker)!!.visible)

        d.toggleVisible(f)
        assertEquals(2, d.visibleElements().size)

        // 隐藏一个子元素只少一个
        d.toggleVisible(sticker)
        assertEquals(listOf("徽标"), d.visibleElements().map { it.name })
    }

    @Test
    fun sibling_moves_whole_folder_subtree() {
        val d = newDoc()
        val a = d.addElement(LayerKind.IMAGE, "A", imgW = 100, imgH = 100)
        val b = d.addElement(LayerKind.IMAGE, "B", imgW = 100, imgH = 100)
        val c = d.addElement(LayerKind.IMAGE, "C", imgW = 100, imgH = 100)
        // 列表顶部顺序：C, B, A, 徽标, 贴花
        assertEquals(listOf(c, b, a), d.layers.take(3).map { it.id })

        val f = d.group(c)
        assertNotNull(f)
        assertFalse(d.moveSibling(f, -1)) // 已在顶
        assertTrue(d.moveSibling(f, 2))   // 置底：C(子树) 移到徽标/贴花之后
        assertEquals(c, d.layers.last().id)
        assertTrue(d.layers.indexOfFirst { it.id == c } > d.layers.indexOfFirst { it.name == "贴花" })

        // 顶层非文件夹元素的相对顺序随同级移动变化（c 在文件夹里，parent=f 不算顶层）
        assertTrue(d.moveSibling(b, 1))
        val order = d.layers.filter { it.parent == null && !it.isFolder }.map { it.id }
        assertEquals(a, order[0])
        assertEquals(b, order[1])
        assertEquals(4, order.size)

        // 越界/无效
        assertFalse(d.moveSibling("nope", -1))
    }

    @Test
    fun drag_out_of_folder_to_top_level() {
        val d = newDoc()
        val sticker = d.layers.first { it.kind == LayerKind.STICKER }.id
        val badge = d.layers.first { it.kind == LayerKind.BADGE }.id
        val f = d.addFolder()
        d.dragMove(sticker, f, into = true)
        d.dragMove(badge, f, into = true)

        // 拖到「徽标」上方（同父级 = f 内部），仍在 f 里
        assertTrue(d.dragMove(sticker, badge, into = false))
        assertEquals(f, d.byId(sticker)?.parent)
        val kids = d.layers.filter { it.parent == f }.map { it.id }
        assertEquals(listOf(sticker, badge), kids)

        // 拖到顶层元素（贴花已被拖进 f；用新元素作为顶层目标）
        val top = d.addElement(LayerKind.IMAGE, "顶层目标", imgW = 100, imgH = 100)
        assertTrue(d.dragMove(badge, top, into = false))
        assertNull(d.byId(badge)?.parent)
        assertTrue(d.layers.indexOfFirst { it.id == badge } < d.layers.indexOfFirst { it.id == top })
    }

    @Test
    fun duplicate_folder_deep_copy_and_delete_variants() {
        val d = newDoc()
        val sticker = d.layers.first { it.kind == LayerKind.STICKER }.id
        val badge = d.layers.first { it.kind == LayerKind.BADGE }.id
        val f = d.addFolder()
        d.rename(f, "组1")
        d.dragMove(sticker, f, into = true)
        d.dragMove(badge, f, into = true)

        val copyId = d.duplicate(f)
        assertNotNull(copyId)
        assertEquals("组1 副本", d.byId(copyId)?.name)
        assertEquals(2, d.layers.count { it.parent == copyId })
        // 原文件夹内容仍在且未被共享
        assertEquals(2, d.layers.count { it.parent == f })
        assertTrue(d.byId(sticker)!!.parent == f)
        assertEquals(6, d.layers.size)

        // 仅删文件夹：内容上移到顶层并保留
        assertTrue(d.deleteFolder(f, withContents = false))
        assertNull(d.byId(f))
        assertNull(d.byId(sticker)?.parent)
        assertNotNull(d.byId(sticker))
        assertNotNull(d.byId(badge))

        // 连同内容删除：副本文件夹及其子层一起消失，原件保留
        assertTrue(d.deleteFolder(copyId, withContents = true))
        assertNull(d.byId(copyId))
        assertEquals(0, d.layers.count { it.parent == copyId })
        assertEquals(2, d.layers.size)
        assertNotNull(d.byId(sticker))
        assertNotNull(d.byId(badge))

        // 空画布：删完所有元素
        for (l in d.layers.toList()) d.deleteElement(l.id)
        assertEquals(0, d.layers.size)
        assertNull(d.activeId)
        assertFalse(d.selected)
    }

    @Test
    fun add_element_sizes_and_image_limit_count() {
        val d = newDoc()
        val id = d.addElement(LayerKind.IMAGE, "图1", imgW = 400, imgH = 200, photoW = 2000.0, photoH = 3000.0)
        val l = d.byId(id)!!
        assertEquals(400.0, l.bw, 1e-9)
        assertEquals(200.0, l.bh, 1e-9)
        assertEquals(0.0, l.skew)
        assertEquals(id, d.activeId)
        assertTrue(d.selected)
        // 四角落在照片坐标范围内且中心 ≈ (0.5,0.5)
        val c = DocGeo.centroid(l.quad)
        assertEquals(1000.0, c.x, 4.0)
        assertEquals(1500.0, c.y, 4.0)
        assertEquals(1, d.imageCount())

        // 放进文件夹的图片也计入上限统计
        val f = d.addFolder()
        d.dragMove(id, f, into = true)
        assertEquals(1, d.imageCount())

        val t = d.addElement(LayerKind.TEXT, "文字", text = TextSpec(text = "你好"))
        assertEquals(LayerKind.TEXT, d.byId(t)?.kind)
        assertEquals(190.0, d.byId(t)!!.bw, 1e-9)
    }

    @Test
    fun bg_change_clear_and_restore() {
        val d = newDoc()
        d.setBg(Bg(BgKind.SOLID, "蓝色", 0xFF2F80ED))
        assertEquals(BgKind.SOLID, d.bg?.kind)
        assertEquals(0xFF2F80ED, d.bg?.color)
        d.clearBg()
        assertNull(d.bg)
        d.setBg(Bg(BgKind.SCENE, "场景照片"))
        assertEquals(BgKind.SCENE, d.bg?.kind)
    }

    @Test
    fun history_undo_redo_merge_and_cap() {
        val d = newDoc()
        val h = d.historyRef
        assertFalse(h.canUndo)

        val before = d.snapshot()
        val id = d.addElement(LayerKind.IMAGE, "图1", imgW = 100, imgH = 100)
        assertTrue(h.push(before, "添加图片"))
        assertTrue(h.canUndo)
        assertEquals("添加图片", h.undoLabel)
        assertFalse(h.canRedo)

        // 撤销 → 回到 2 层；重做 → 3 层
        val e = h.popUndo()!!
        d.restore(e.before)
        assertEquals(2, d.layers.size)
        assertTrue(h.canRedo)
        assertEquals("添加图片", h.redoLabel)
        val r = h.popRedo()!!
        assertEquals(e.before, r.before)

        // 撤销后再做新操作清空 redo
        h.popUndo()
        assertTrue(h.canRedo)
        val b2 = d.snapshot()
        val b2Id = d.addElement(LayerKind.TEXT, "文字", text = TextSpec())
        assertTrue(h.push(b2, "添加文字"))
        assertFalse(h.canRedo)
        assertNotNull(d.byId(b2Id))

        // 同 key 900ms 内合并：不增加栈深度
        val s0 = h.undoSize
        val snap = d.snapshot()
        assertTrue(h.push(snap, "大小 1", key = "range:hu", time = 1000))
        assertEquals(s0 + 1, h.undoSize)
        assertFalse(h.push(snap, "大小 2", key = "range:hu", time = 1400))
        assertEquals(s0 + 1, h.undoSize)
        assertEquals("大小 2", h.undoLabel)
        // 超窗口另起一步
        assertTrue(h.push(snap, "大小 3", key = "range:hu", time = 3000))
        assertEquals(s0 + 2, h.undoSize)
        // 不同 key 另起一步
        assertTrue(h.push(snap, "旋转", key = "range:rot", time = 3100))

        // 超过 60 步丢最旧
        val h2 = DecalDoc.History(60)
        for (i in 0 until 70) h2.push(snap, "步$i", time = i * 1000L)
        assertEquals(60, h2.undoSize)
        // 弹 60 次后为空
        var n = 0
        while (h2.popUndo() != null) n++
        assertEquals(60, n)
        assertFalse(h2.canUndo)
    }

    @Test
    fun presets_and_validation_and_ratio() {
        assertEquals(6, CanvasPresets.ALL.size)
        assertNull(CanvasPresets.validate(1080, 1920))
        assertNull(CanvasPresets.validate(64, 64))
        assertNull(CanvasPresets.validate(8192, 8192))
        assertNotNull(CanvasPresets.validate(63, 100))
        assertNotNull(CanvasPresets.validate(100, 9000))
        assertNotNull(CanvasPresets.validate(100, 1000)) // 1:10 超 1:4
        assertNotNull(CanvasPresets.validate(1000, 100))
        assertEquals("9:16", CanvasPresets.ratioLabel(1080, 1920))
        assertEquals("1:1", CanvasPresets.ratioLabel(1080, 1080))
        assertEquals("1:4", CanvasPresets.ratioLabel(100, 400))
        assertEquals(5, DecalDoc.Prefs.IMAGE_LIMIT)
        assertEquals(60, DecalDoc.Prefs.UNDO_STEPS)
        assertEquals(4, DecalDoc.Prefs.PRESET_COLORS.size)
        assertEquals(0xFFFFFFFFL, DecalDoc.Prefs.PRESET_COLORS[0].third)
    }

    @Test
    fun canvas_layout_fits_and_zooms() {
        val l1 = CanvasLayout.fit(1080, 1920, 393.0, 700.0)
        val l2 = CanvasLayout.fit(1080, 1920, 393.0, 700.0, zoom = 2.0)
        val l3 = CanvasLayout.fit(1080, 1920, 393.0, 700.0, zoom = 9.0) // clamp 4
        assertTrue(abs(l1.cw - 1080 * l1.fitK) < 1e-9)
        assertTrue(abs(l1.ch - 1920 * l1.fitK) < 1e-9)
        assertEquals(l1.cw * 2, l2.cw, 1e-6)
        assertEquals((393.0 - l2.cw) / 2, l2.ox, 1e-9)
        assertEquals(l1.fitK * 4, l3.k, 1e-9)
        assertEquals(l1.cw * 4, l3.cw, 1e-6)
        // 小画布 64×64 在小 stage 中居中且受 pad 约束
        val small = CanvasLayout.fit(64, 64, 200.0, 200.0)
        assertEquals(184.0, small.cw, 1e-9)
        assertEquals(184.0, small.ch, 1e-9)
        assertEquals(8.0, small.ox, 1e-9)
    }

    @Test
    fun doc_geo_quad_hit_rotate_and_roundtrip() {
        val w = 2000.0; val h = 3000.0
        val cx = 0.4; val cy = 0.6; val hu = 0.30; val rot = 15.0; val bw = 190.0; val bh = 84.0
        val q = DocGeo.buildQuad(cx, cy, hu, rot, bw, bh, w, h, Layer.SKEW)
        assertEquals(4, q.size)
        val c = DocGeo.centroid(q)
        assertEquals(cx * w, c.x, 1e-6)
        assertEquals(cy * h, c.y, 1e-6)
        assertTrue(DocGeo.inQuad(c, q))
        assertFalse(DocGeo.inQuad(Pt(0.0, 0.0), q))

        // 反推 hu/rot 与原值一致（hu 取值 0.06..1.50 以 0.01 为粒度）
        val (rhu, rrot) = DocGeo.estHuRot(q, bw, bh, Layer.SKEW)
        assertEquals(hu, rhu, 0.011)
        assertEquals(rot, rrot, 0.5)

        // 500% 大小（hu=1.50 → s=5）往返不截断
        val q5 = DocGeo.buildQuad(0.5, 0.5, 1.50, 0.0, 190.0, 84.0, 1000.0, 1000.0, Layer.SKEW)
        val (rhu5, _) = DocGeo.estHuRot(q5, 190.0, 84.0, Layer.SKEW)
        assertEquals(1.50, rhu5, 0.011)
        assertTrue(DocGeo.inQuad(Pt(500.0 + 190.0 * 2.0, 500.0), q5))

        // 旋转手柄在顶部边外侧
        val rp = DocGeo.rotHandlePos(q, 32.0)
        assertTrue(DocGeo.centroid(q).let { hypot(it.x - rp.x, it.y - rp.y) } > 60.0)
        // 默认贴花 0° 时手柄在选框上方（y 更小）
        val q0 = DocGeo.buildQuad(0.5, 0.5, 0.30, 0.0, 190.0, 84.0, 1000.0, 1000.0, Layer.SKEW)
        val rp0 = DocGeo.rotHandlePos(q0, 32.0)
        assertTrue(rp0.y < DocGeo.centroid(q0).y)

        // 与 shared Homography：四角可解单应，且映射回中心稳定
        val hm = Homography.solve(q)
        assertNotNull(hm)
        val (u, v) = Homography.jacobian(hm!!, cx, cy)
        assertTrue(u > 0 && v > 0)
    }

    private fun hypot(x: Double, y: Double): Double = kotlin.math.hypot(x, y)
}
