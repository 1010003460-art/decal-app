package com.wancai.decal.shared

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * 贴花 App 的「项目文档」模型（双端共用，纯 Kotlin / 无平台依赖）。
 *
 * 对应界面原型 output/ui-redesign.html 的 state.layers / state.bg / prefs：
 *   · layers = 扁平前序列表（第 1 项最上层，渲染从后往前）；文件夹的子孙紧跟在它后面，parent 指向文件夹 id。
 *   · 元素 kind = STICKER / IMAGE / TEXT / BADGE / SHAPE；文件夹 = FOLDER（不参与渲染/命中）。
 *   · 背景：SCENE（原始场景照片）/ SOLID（预设单色）/ null（透明棋盘格）。
 *   · 历史：文档快照栈（上限 60 步；同 key 的连续改动在 900ms 内合并为一步）。
 *
 * 坐标约定与 DecalState 一致：cx/cy 为 uv（0..1），quad 为照片图像像素四点，
 * bw/bh 为元素框的像素宽高（图片按原图像素 1:1），hu 为半宽系数（0.06..1.50，0.30 = 100% 大小）。
 */
enum class LayerKind { FOLDER, STICKER, IMAGE, TEXT, BADGE, SHAPE }

/** 文字贴花样式（与 Android TextDecalStyle / iOS TextDecalStyle 同义）。 */
data class TextSpec(
    val text: String = "贴花",
    val fontSize: Double = 110.0,
    val bold: Boolean = true,
    val fillGradient: Boolean = true,
    val fillColor: Long = 0xFFFFD166,
    val fillColor2: Long = 0xFFFF5E7E,
    val fillAngle: Double = 90.0,
    val strokeMode: Int = 1, // 0 无 / 1 单色 / 2 渐变
    val strokeColor: Long = 0xFFFFFFFF,
    val strokeColor2: Long = 0xFF7BEAFF,
    val strokeAngle: Double = 90.0,
    val strokeWidth: Double = 6.0,
)

/** 手动贴合的一笔「遮挡」：在贴花上涂抹（露出底图）的折线点（局部框 0..1 坐标）+ 半径（按框短边比例）。 */
data class CutStroke(val pts: List<Pt>, val r: Float = 0.03f)

/** 一个图层（图片 / 文字 / 贴花 / 徽标 / 形状 / 文件夹）。 */
data class Layer(
    val id: String,
    val kind: LayerKind,
    val name: String,
    val parent: String? = null,
    val visible: Boolean = true,
    val collapsed: Boolean = false,
    val cx: Double = 0.5,
    val cy: Double = 0.5,
    val hu: Double = 0.30,
    val rot: Double = 0.0,
    val shade: Double = 0.65,
    val contact: Double = 0.0,
    val blend: Int = 0,
    val bw: Double = 190.0,
    val bh: Double = 84.0,
    val skew: Double = SKEW,
    val quad: List<Pt> = emptyList(),
    val imgW: Int = 0,
    val imgH: Int = 0,
    val src: String? = null,
    val text: TextSpec? = null,
    val textApplied: Boolean = false,
    /** 手动贴合：5×5 控制网格（行主序、局部框 0..1 坐标）；null = 规则网格（无手动形变）。 */
    val warp: List<Pt>? = null,
    /** 手动遮挡笔画（衣领/褶皱盖住贴花的地方涂抹露底）。 */
    val cut: List<CutStroke> = emptyList(),
) {
    val isFolder: Boolean get() = kind == LayerKind.FOLDER

    companion object {
        /** 非图片元素的默认斜切（原型 K = tan(-6°)）；图片不斜切。 */
        const val SKEW = -0.10510423526567647
    }
}

enum class BgKind { SCENE, SOLID }

/** 背景：null = 透明棋盘格；SCENE = 原始场景照片；SOLID = 预设单色（color 为 ARGB）。 */
data class Bg(val kind: BgKind, val name: String, val color: Long = 0)

/** 文档快照（不可变值，用于撤销/重做与状态同步）。 */
data class DocSnap(
    val layers: List<Layer>,
    val bg: Bg?,
    val activeId: String?,
    val selected: Boolean,
    /** 人像美颜与五官参数（非破坏性，随历史一起撤销/重做）。 */
    val retouch: RetouchParams = RetouchParams(),
)

/** 画布预设（与原型 CANVAS_PRESETS 一致）。 */
data class CanvasPreset(val key: String, val name: String, val w: Int, val h: Int, val tag: String)

object CanvasPresets {
    const val MIN = 64
    const val MAX = 8192
    val ALL: List<CanvasPreset> = listOf(
        CanvasPreset("phone", "手机竖屏", 1080, 1920, "9:16 · 抖音 / 快手"),
        CanvasPreset("land", "手机横屏", 1920, 1080, "16:9 · B 站 / 横屏"),
        CanvasPreset("square", "方形主图", 1080, 1080, "1:1 · 头像 / 电商"),
        CanvasPreset("xhs", "小红书", 1242, 1660, "3:4 · 图文笔记"),
        CanvasPreset("social", "社交 4:5", 1080, 1350, "4:5 · 信息流"),
        CanvasPreset("a4", "A4 印刷", 2480, 3508, "210:297 · 海报"),
    )

    /** 校验宽高（64–8192、比例 1:4–4:1）；合法返回 null，否则返回中文错误。 */
    fun validate(w: Int, h: Int): String? {
        if (w < MIN || w > MAX) return "宽度需在 $MIN–$MAX px 之间"
        if (h < MIN || h > MAX) return "高度需在 $MIN–$MAX px 之间"
        val r = w.toDouble() / h.toDouble()
        if (r > 4.0 || r < 0.25) return "宽高比需在 1:4–4:1 之间"
        return null
    }

    fun ratioLabel(w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return "—"
        val known = listOf(1 to 1, 4 to 5, 3 to 4, 2 to 3, 9 to 16, 210 to 297, 5 to 4, 4 to 3, 3 to 2, 16 to 9, 21 to 9)
        val r = w.toDouble() / h.toDouble()
        for ((a, b) in known) {
            if (kotlin.math.abs(r - a.toDouble() / b) / (a.toDouble() / b) < 0.012) return "$a:$b"
        }
        var x = w; var y = h
        while (y != 0) { val t = x % y; x = y; y = t }
        val g = if (x == 0) 1 else x
        val a = w / g; val b = h / g
        return if (a <= 32 && b <= 32) "$a:$b" else "${kotlin.math.round(r * 100) / 100} : 1"
    }
}

/** 文档几何（对应原型 buildQuad / estHuRot / inQuad / rotHandlePos，供双端 UI 命中与手柄共用）。 */
object DocGeo {
    /** 顶部旋转手柄距选框的距离（图像像素：由 UI 乘 1/k 折算成屏幕恒定尺寸）。 */
    const val ROT_OFF = 32.0

    /** 由中心/半宽/旋转/框尺寸建四角（图像像素）；顺序 左上→右上→右下→左下。 */
    fun buildQuad(
        cx: Double, cy: Double, hu: Double, rot: Double,
        bw: Double, bh: Double, imgW: Double, imgH: Double,
        skew: Double = Layer.SKEW,
    ): List<Pt> {
        val s = hu / 0.30
        val r = rot * kotlin.math.PI / 180.0
        val cs = kotlin.math.cos(r)
        val sn = kotlin.math.sin(r)
        val hw = bw / 2.0
        val hh = bh / 2.0
        val pts = listOf(Pt(-1.0, -1.0), Pt(1.0, -1.0), Pt(1.0, 1.0), Pt(-1.0, 1.0))
        return pts.map { (u, v) ->
            val x = u * hw * s + v * hh * s * skew
            val y = v * hh * s
            Pt(cx * imgW + x * cs - y * sn, cy * imgH + x * sn + y * cs)
        }
    }

    fun centroid(q: List<Pt>): Pt =
        if (q.size != 4) Pt(0.0, 0.0)
        else Pt((q[0].x + q[1].x + q[2].x + q[3].x) / 4.0, (q[0].y + q[1].y + q[2].y + q[3].y) / 4.0)

    /** 由四角反推 hu（6..150 → 0.06..1.50，即大小 20%..500%）与旋转角（度）。 */
    fun estHuRot(q: List<Pt>, bw: Double, bh: Double, skew: Double): Pair<Double, Double> {
        if (q.size != 4) return 0.30 to 0.0
        val wx = (q[1].x - q[0].x + q[2].x - q[3].x) / 2.0
        val wy = (q[1].y - q[0].y + q[2].y - q[3].y) / 2.0
        val hx = (q[3].x - q[0].x + q[2].x - q[1].x) / 2.0
        val hy = (q[3].y - q[0].y + q[2].y - q[1].y) / 2.0
        val s = (hypot(wx, wy) / bw + hypot(hx, hy) / (bh * hypot(1.0, skew))) / 2.0
        val hu = (kotlin.math.round(s * 30.0).toInt().coerceIn(6, 150)) / 100.0
        val rot = kotlin.math.atan2(wy, wx) * 180.0 / kotlin.math.PI
        return hu to rot
    }

    /** 点是否在四边形内（射线方向一致法；凸/凹四边形均可用）。 */
    fun inQuad(p: Pt, q: List<Pt>): Boolean {
        if (q.size != 4) return false
        var sign = 0
        for (i in 0 until 4) {
            val a = q[i]
            val b = q[(i + 1) % 4]
            val cr = (b.x - a.x) * (p.y - a.y) - (b.y - a.y) * (p.x - a.x)
            if (kotlin.math.abs(cr) < 1e-9) continue
            val sg = if (cr > 0) 1 else -1
            if (sign == 0) sign = sg else if (sg != sign) return false
        }
        return sign != 0
    }

    /** 顶部旋转手柄位置（沿第一条边外法线偏移 off；返回手柄点与外接边中点）。 */
    fun rotHandlePos(q: List<Pt>, off: Double): Pt {
        if (q.size != 4) return Pt(0.0, 0.0)
        val a = q[0]; val b = q[1]
        val c = centroid(q)
        val mx = (a.x + b.x) / 2.0
        val my = (a.y + b.y) / 2.0
        var nx = b.y - a.y
        var ny = -(b.x - a.x)
        val len = hypot(nx, ny)
        if (len > 1e-9) { nx /= len; ny /= len }
        if (nx * (mx - c.x) + ny * (my - c.y) < 0) { nx = -nx; ny = -ny }
        return Pt(mx + nx * off, my + ny * off)
    }
}

/** 文档操作与历史：全部在单一对象上修改（UI 层负责调 record 记录撤销点）。 */
class DecalDoc {
    var layers: List<Layer> = emptyList()
        private set
    var bg: Bg? = null
        private set
    var activeId: String? = null
    var selected: Boolean = false
    /** 当前人像美颜 / 五官参数；只存参数，底图原图不动。 */
    var retouch: RetouchParams = RetouchParams()

    private var seq = 1
    private val history = History(60)

    private class Node(var layer: Layer) {
        val kids: MutableList<Node> = mutableListOf()
    }

    val historyRef: History get() = history

    init {
        seedScene()
        history.clear()
    }

    // ---------------------------------------------------------------- 树工具

    private fun parse(): MutableList<Node> {
        val map = HashMap<String, Node>()
        for (l in layers) map[l.id] = Node(l)
        val roots = mutableListOf<Node>()
        for (l in layers) {
            val n = map[l.id] ?: continue
            val p = l.parent?.let { map[it] }
            if (p != null && p.layer.kind == LayerKind.FOLDER) p.kids.add(n) else roots.add(n)
        }
        return roots
    }

    private fun flatten(roots: List<Node>): List<Layer> {
        val out = ArrayList<Layer>()
        fun dfs(n: Node, parentId: String?) {
            val l = n.layer.copy(parent = parentId)
            out.add(l)
            if (l.kind == LayerKind.FOLDER) for (k in n.kids) dfs(k, l.id)
        }
        for (r in roots) dfs(r, null)
        return out
    }

    /** 在树里找到节点与其所在的兄弟列表（父容器的 kids 或 roots）。 */
    private fun locate(roots: MutableList<Node>, id: String): Pair<MutableList<Node>, Int>? {
        fun search(list: MutableList<Node>): Pair<MutableList<Node>, Int>? {
            for (i in list.indices) {
                val n = list[i]
                if (n.layer.id == id) return list to i
                if (n.layer.kind == LayerKind.FOLDER) {
                    val hit = search(n.kids)
                    if (hit != null) return hit
                }
            }
            return null
        }
        return search(roots)
    }

    private fun findNode(roots: List<Node>, id: String): Node? {
        for (n in roots) {
            if (n.layer.id == id) return n
            if (n.layer.kind == LayerKind.FOLDER) {
                val hit = findNode(n.kids, id)
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun newId(): String = "L" + (seq++).toString().padStart(3, '0')

    // ---------------------------------------------------------------- 初始场景 / 重置

    /**
     * 初始/重置场景：徽标在上、贴花在下（列表第 1 行最上）。
     * 传入照片图像像素尺寸以生成初始四角；回调可按需再定制默认场景。
     */
    fun seedScene(imgW: Double = 1000.0, imgH: Double = 1000.0) {
        layers = emptyList()
        bg = null
        val stickerId = newId()
        val badgeId = newId()
        val sticker = Layer(
            id = stickerId, kind = LayerKind.STICKER, name = "贴花",
            cx = 0.5, cy = 0.58, hu = 0.36, rot = 0.0, shade = 0.75, contact = 0.0, blend = 0, bw = 190.0, bh = 84.0,
            quad = DocGeo.buildQuad(0.5, 0.58, 0.36, 0.0, 190.0, 84.0, imgW, imgH, Layer.SKEW),
        )
        val badge = Layer(
            id = badgeId, kind = LayerKind.BADGE, name = "徽标",
            cx = 0.5, cy = 0.30, hu = 0.20, rot = 0.0, shade = 0.65, contact = 0.0, blend = 0, bw = 120.0, bh = 120.0,
            quad = DocGeo.buildQuad(0.5, 0.30, 0.20, 0.0, 120.0, 120.0, imgW, imgH, 0.0),
        )
        layers = listOf(badge, sticker)
        activeId = stickerId
        selected = true
    }

    /** 重置全部：清空为空画布 + 透明背景（棋盘格，和 PS 一样），清空撤销历史（新建项目走这条路，不带固定元素）。 */
    fun resetAll(imgW: Double = 1000.0, imgH: Double = 1000.0) {
        layers = emptyList()
        activeId = null
        selected = false
        bg = null
        retouch = RetouchParams()
        history.clear()
    }

    // ---------------------------------------------------------------- 查询

    fun byId(id: String?): Layer? = if (id == null) null else layers.firstOrNull { it.id == id }

    fun activeLayer(): Layer? = byId(activeId)

    /** 当前激活的「元素」（文件夹不算）。 */
    fun activeElement(): Layer? = activeLayer()?.takeIf { !it.isFolder }

    /** 可见元素（从顶到底的顺序；父文件夹隐藏时子孙继承隐藏）。 */
    fun visibleElements(): List<Layer> {
        val roots = parse()
        val out = ArrayList<Layer>()
        fun dfs(n: Node, parentHidden: Boolean) {
            val eff = n.layer.visible && !parentHidden
            if (n.layer.kind != LayerKind.FOLDER && eff) out.add(n.layer)
            if (n.layer.kind == LayerKind.FOLDER) for (k in n.kids) dfs(k, !eff)
        }
        for (r in roots) dfs(r, false)
        return out
    }

    /** 渲染顺序（从底到顶）。 */
    fun renderOrder(): List<Layer> = visibleElements().reversed()

    fun imageCount(): Int = layers.count { it.kind == LayerKind.IMAGE }

    fun siblingsOf(id: String): List<Layer> {
        val it = byId(id) ?: return emptyList()
        return layers.filter { it.parent == it.parent }
    }

    // ---------------------------------------------------------------- 添加 / 编组 / 重命名

    /**
     * 顶部新增元素（parent = null），自动设为当前激活并选中。返回新 id。
     * imgW/imgH 是元素自身位图尺寸（IMAGE 用）；photoW/photoH 是当前照片像素尺寸（展开四角用）。
     */
    fun addElement(
        kind: LayerKind, name: String,
        imgW: Int = 0, imgH: Int = 0, src: String? = null, text: TextSpec? = null,
        photoW: Double = 1000.0, photoH: Double = 1000.0,
        cx: Double = 0.5, cy: Double = 0.5, hu: Double = 0.30, rot: Double = 0.0,
    ): String {
        require(kind != LayerKind.FOLDER)
        val id = newId()
        val bw: Double
        val bh: Double
        if (kind == LayerKind.IMAGE && imgW > 0 && imgH > 0) {
            // 按原图像素 1:1 进场，不压缩比例；缩放交给「大小」滑杆（100% = 原尺寸）
            bw = imgW.toDouble()
            bh = imgH.toDouble()
        } else if (kind == LayerKind.TEXT) {
            bw = 190.0; bh = 96.0
        } else if (kind == LayerKind.BADGE || kind == LayerKind.SHAPE) {
            bw = 120.0; bh = 120.0
        } else {
            bw = 190.0; bh = 84.0
        }
        val skew = if (kind == LayerKind.IMAGE) 0.0 else if (kind == LayerKind.BADGE || kind == LayerKind.SHAPE) 0.0 else Layer.SKEW
        val q = DocGeo.buildQuad(cx, cy, hu, rot, bw, bh, photoW, photoH, skew)
        val layer = Layer(
            id = id, kind = kind, name = name, cx = cx, cy = cy, hu = hu, rot = rot,
            bw = bw, bh = bh, skew = skew, quad = q,
            imgW = imgW, imgH = imgH, src = src, text = text,
            textApplied = kind == LayerKind.TEXT,
        )
        layers = listOf(layer) + layers
        activeId = id
        selected = true
        return id
    }

    /** 顶部新建空文件夹（parent = null）。返回新 id。 */
    fun addFolder(): String {
        val id = newId()
        layers = listOf(Layer(id = id, kind = LayerKind.FOLDER, name = "文件夹")) + layers
        activeId = id
        selected = false
        return id
    }

    /** 编组（PS Ctrl+G）：把 id（元素或文件夹）收进新建文件夹，文件夹占据原位置。返回新文件夹 id。 */
    fun group(id: String): String? {
        val roots = parse()
        val loc = locate(roots, id) ?: return null
        val (list, idx) = loc
        val node = list.removeAt(idx)
        val fId = newId()
        val folder = Node(Layer(id = fId, kind = LayerKind.FOLDER, name = "文件夹"))
        folder.kids.add(node)
        list.add(idx, folder)
        layers = flatten(roots)
        activeId = fId
        selected = false
        return fId
    }

    fun rename(id: String, name: String): Boolean {
        val t = name.trim()
        if (t.isEmpty()) return false
        val old = byId(id) ?: return false
        if (old.name == t) return false
        layers = layers.map { if (it.id == id) it.copy(name = t) else it }
        return true
    }

    // ---------------------------------------------------------------- 折叠 / 显隐

    fun toggleCollapsed(id: String) {
        layers = layers.map { if (it.id == id) it.copy(collapsed = !it.collapsed) else it }
    }

    fun toggleVisible(id: String) {
        layers = layers.map { if (it.id == id) it.copy(visible = !it.visible) else it }
    }

    // ---------------------------------------------------------------- 层级移动

    /**
     * 同级移动：mode = -2 置顶 / -1 上移 / +1 下移 / +2 置底；整棵子树随文件夹移动。
     * 返回是否真的发生了移动。
     */
    fun moveSibling(id: String, mode: Int): Boolean {
        val roots = parse()
        val loc = locate(roots, id) ?: return false
        val (list, i) = loc
        val to = when (mode) {
            -2 -> 0
            -1 -> i - 1
            1 -> i + 1
            2 -> list.size - 1
            else -> return false
        }
        val j = to.coerceIn(0, list.size - 1)
        if (j == i) return false
        val node = list.removeAt(i)
        list.add(j, node)
        layers = flatten(roots)
        return true
    }

    /**
     * 拖拽放置：
     *   into = true  → 放进文件夹（target 必须是文件夹，不能进自身/自身后代；文件夹自动展开）；
     *   into = false → 移到 target 的上方（同父级区域；不能拖到自己的后代上）。
     * 返回是否移动成功。
     */
    fun dragMove(id: String, targetId: String?, into: Boolean): Boolean {
        if (targetId == id) return false
        val roots = parse()
        val moving = findNode(roots, id) ?: return false
        if (targetId != null) {
            if (!into && findNode(moving.kids, targetId) != null) return false // 不能放到自己子树里
            if (into && findNode(moving.kids, targetId) != null) return false
            val targetNode = findNode(roots, targetId) ?: return false
            if (into) {
                if (targetNode.layer.kind != LayerKind.FOLDER) return false
                val loc = locate(roots, id) ?: return false
                loc.first.removeAt(loc.second)
                targetNode.layer = targetNode.layer.copy(collapsed = false)
                targetNode.kids.add(0, moving)
                layers = flatten(roots)
                return true
            }
        }
        val locMove = locate(roots, id) ?: return false
        locMove.first.removeAt(locMove.second)
        if (targetId == null) {
            roots.add(moving)
        } else {
            val targetNode = findNode(roots, targetId) ?: run {
                locMove.first.add(locMove.second, moving) // 还原
                return false
            }
            // 目标若是文件夹且它自己没在移动的子树里：把节点放在同一容器、目标之前
            val locT = locate(roots, targetId) ?: run {
                locMove.first.add(locMove.second, moving)
                return false
            }
            locT.first.add(locT.second, moving)
        }
        layers = flatten(roots)
        return true
    }

    /** 同父级内调整到指定索引（用于拖拽排序的精确落点）；失败返回 false。 */
    fun moveToIndex(id: String, indexInSiblings: Int): Boolean {
        val roots = parse()
        val loc = locate(roots, id) ?: return false
        val (list, i) = loc
        val j = indexInSiblings.coerceIn(0, list.size - 1)
        if (j == i) return false
        val node = list.removeAt(i)
        list.add(j, node)
        layers = flatten(roots)
        return true
    }

    // ---------------------------------------------------------------- 复制 / 删除

    /** 深拷贝（文件夹连同内容），插在原位置之后。返回新根 id。 */
    fun duplicate(id: String): String? {
        val roots = parse()
        val loc = locate(roots, id) ?: return null
        val (list, idx) = loc
        fun clone(n: Node): Node {
            val nl = if (n.layer.id == id) n.layer.copy(id = newId(), name = n.layer.name + " 副本") else n.layer.copy(id = newId())
            val c = Node(nl)
            for (k in n.kids) c.kids.add(clone(k))
            return c
        }
        val copy = clone(list[idx])
        list.add(idx + 1, copy)
        layers = flatten(roots)
        activeId = copy.layer.id
        selected = copy.layer.kind != LayerKind.FOLDER
        return copy.layer.id
    }

    /** 删除一个元素（图片/文字/贴花/徽标/形状）；文件夹用 deleteFolder。返回是否删除。 */
    fun deleteElement(id: String): Boolean {
        val l = byId(id) ?: return false
        if (l.isFolder) return false
        val roots = parse()
        val loc = locate(roots, id) ?: return false
        loc.first.removeAt(loc.second)
        layers = flatten(roots)
        if (activeId == id) reselect()
        return true
    }

    /**
     * 删除文件夹：
     *   withContents = true  → 连同子孙一起删除；
     *   withContents = false → 只删文件夹，内容上移到其父级并占据原位置。
     */
    fun deleteFolder(id: String, withContents: Boolean): Boolean {
        val f = byId(id) ?: return false
        if (!f.isFolder) return false
        val roots = parse()
        val loc = locate(roots, id) ?: return false
        val (list, idx) = loc
        val node = list.removeAt(idx)
        if (!withContents) {
            var at = idx
            for (k in node.kids) { list.add(at, k); at++ }
        }
        layers = flatten(roots)
        if (activeId == id || (withContents && activeId == null)) reselect()
        else if (activeId != null && byId(activeId) == null) reselect()
        return true
    }

    private fun reselect() {
        val first = layers.firstOrNull { !it.isFolder }
        activeId = first?.id
        selected = first != null
    }

    // ---------------------------------------------------------------- 编辑参数 / 背景

    /** 编辑单个图层（拷贝替换）。返回是否有变化。 */
    fun edit(id: String?, mutate: (Layer) -> Layer): Boolean {
        if (id == null) return false
        var changed = false
        layers = layers.map { l ->
            if (l.id == id) {
                val n = mutate(l)
                if (n != l) changed = true
                n
            } else l
        }
        return changed
    }

    fun setBg(b: Bg?) {
        bg = b
    }

    fun clearBg() {
        bg = null
    }

    // ---------------------------------------------------------------- 快照 / 历史

    fun snapshot(): DocSnap = DocSnap(layers, bg, activeId, selected, retouch)

    fun restore(s: DocSnap) {
        layers = s.layers
        bg = s.bg
        activeId = s.activeId
        selected = s.selected
        retouch = s.retouch
    }

    /** 历史条目（撤销/重做栈）。 */
    data class HistoryEntry(val before: DocSnap, val label: String, val key: String?, val time: Long)

    /** 快照栈：记录「改动前」快照 + 动作名；同一 key 900ms 内的连续改动合并。 */
    class History(private val max: Int = 60) {
        private val undoStack = ArrayDeque<HistoryEntry>()
        private val redoStack = ArrayDeque<HistoryEntry>()
        val canUndo: Boolean get() = undoStack.isNotEmpty()
        val canRedo: Boolean get() = redoStack.isNotEmpty()
        val undoLabel: String? get() = undoStack.lastOrNull()?.label
        val redoLabel: String? get() = redoStack.lastOrNull()?.label
        val undoSize: Int get() = undoStack.size
        val redoSize: Int get() = redoStack.size

        fun clear() {
            undoStack.clear(); redoStack.clear()
        }

        /** 记录一次改动：before 为改动前快照。key 非空时在 900ms 窗口内合并到上一条。 */
        fun push(before: DocSnap, label: String, key: String? = null, time: Long = 0L): Boolean {
            val now = time
            redoStack.clear()
            val last = undoStack.lastOrNull()
            if (key != null && last != null && last.key == key && now >= 0 && now - last.time in 0..900L) {
                undoStack[undoStack.lastIndex] = last.copy(label = label, time = now)
                return false
            }
            undoStack.addLast(HistoryEntry(before, label, key, now))
            while (undoStack.size > max) undoStack.removeFirst()
            return true
        }

        fun popUndo(): HistoryEntry? = undoStack.removeLastOrNull()?.also { redoStack.addLast(it) }
        fun popRedo(): HistoryEntry? = redoStack.removeLastOrNull()?.also { undoStack.addLast(it) }

        /** 撤销并记录「当前 -> 重做」快照（UI 用；保存 redo 目标状态）。 */
        fun undo(current: DocSnap): HistoryEntry? {
            val e = undoStack.removeLastOrNull() ?: return null
            redoStack.addLast(HistoryEntry(current, e.label, null, 0L))
            return e
        }

        /** 重做并记录「当前 -> 撤销」快照。 */
        fun redo(current: DocSnap): HistoryEntry? {
            val e = redoStack.removeLastOrNull() ?: return null
            undoStack.addLast(HistoryEntry(current, e.label, null, 0L))
            return e
        }
    }

    /** 用户偏好 / 商业化展示状态（原生端可用 SharedPreferences 持久化其中字段）。 */
    data class Prefs(
        val pro: Boolean = false,
        val plan: String = "year",
        /** Pro 云端权益到期时间（毫秒时间戳）；0 表示无到期时间（永久或未开通）。 */
        val proExpiresAt: Long = 0L,
        /** 永久买断 Pro。 */
        val proLifetime: Boolean = false,
        val logged: Boolean = false,
        val defaultCanvasW: Int = 1080,
        val defaultCanvasH: Int = 1920,
        val defaultBg: String = "none", // none（透明，默认）/ solid / scene
        val grid: Boolean = false,
        val exportRes: Int = 4096,
        val exportPng: Boolean = false,
        val autoSave: Boolean = true,
        val stats: Boolean = false,
        val defaultOccl: Boolean = false,
        val defaultDepth: Boolean = false,
        val defaultBlack: Boolean = false,
    ) {
        companion object {
            const val IMAGE_LIMIT = 5
            const val UNDO_STEPS = 60
            val PRESET_COLORS: List<Triple<String, String, Long>> = listOf(
                Triple("白", "白色", 0xFFFFFFFFL),
                Triple("蓝", "蓝色", 0xFF2F80EDL),
                Triple("绿", "绿色", 0xFF27AE60L),
                Triple("黑", "黑色", 0xFF000000L),
            )
        }
    }
}

/** 画布在舞台内的等比 fit 布局（对应原型 layoutStage；zoom 相对 fit，1.0 = 100% 适应画布）。 */
data class StageLayout(val fitK: Double, val k: Double, val ox: Double, val oy: Double, val cw: Double, val ch: Double)

object CanvasLayout {
    fun fit(
        projectW: Int, projectH: Int, stageW: Double, stageH: Double,
        zoom: Double = 1.0, pad: Double = 8.0,
    ): StageLayout {
        if (projectW <= 0 || projectH <= 0 || stageW <= 0 || stageH <= 0) return StageLayout(1.0, 1.0, 0.0, 0.0, 0.0, 0.0)
        val availW = (stageW - 2 * pad).coerceAtLeast(1.0)
        val availH = (stageH - 2 * pad).coerceAtLeast(1.0)
        val fit = minOf(availW / projectW, availH / projectH)
        val z = zoom.coerceIn(0.25, 4.0)
        val cw = projectW * fit * z
        val ch = projectH * fit * z
        return StageLayout(fit, fit * z, (stageW - cw) / 2, (stageH - ch) / 2, cw, ch)
    }
}
