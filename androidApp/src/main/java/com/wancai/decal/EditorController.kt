package com.wancai.decal

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import com.wancai.decal.shared.Bg
import com.wancai.decal.shared.BgKind
import com.wancai.decal.shared.BlendModes
import com.wancai.decal.shared.DocGeo
import com.wancai.decal.shared.DocSnap
import com.wancai.decal.shared.CanvasLayout
import com.wancai.decal.shared.CanvasPresets
import com.wancai.decal.shared.DecalDoc
import com.wancai.decal.shared.Homography
import com.wancai.decal.shared.Layer
import com.wancai.decal.shared.LayerKind
import com.wancai.decal.shared.Pt
import com.wancai.decal.shared.CutStroke
import com.wancai.decal.shared.RetouchParams
import com.wancai.decal.shared.SurfaceLut
import com.wancai.decal.shared.TextSpec
import java.io.File
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 编辑器控制器：把原型里的全部文档操作（图层树/文件夹/背景/撤销重做/文字/混合/导出/偏好）
 * 落到 shared.DecalDoc 上，并负责画布布局、缩放平移与图片/Q 版导出。
 */
class EditorController(val app: Context, val model: DecalModel) : LayerAssets {

    companion object {
        /** 免费版导出长边上限；Pro 可解锁至 4096。 */
        const val FREE_EXPORT_CAP = 2048
    }

    data class LoadedImage(val name: String, val w: Int, val h: Int, val bmp: Bitmap)
    data class LayerRow(val layer: Layer, val depth: Int, val hiddenByParent: Boolean)

    private val main = Handler(Looper.getMainLooper())
    private val sp = app.getSharedPreferences("decal_editor", Context.MODE_PRIVATE)
    private val density = app.resources.displayMetrics.density

    val doc = DecalDoc()
    var projectW = 1080
        private set
    var projectH = 1920
        private set
    var projectCreated = false
        private set
    var prefs: DecalDoc.Prefs = loadPrefs()
        private set

    // 画布布局
    var stageW = 0.0; private set
    var stageH = 0.0; private set
    var zoom = 1.0; private set
    var panX = 0.0; private set
    var panY = 0.0; private set
    var comparing = false; private set
    var sheetCover = 0.0; private set

    // 回调
    var onDocChanged: (() -> Unit)? = null        // 结构/选中/属性变化：面板与顶栏刷新
    var onStageInvalidate: (() -> Unit)? = null   // 只重绘画布与手柄
    var onHistoryChanged: (() -> Unit)? = null
    var onTransformLive: (() -> Unit)? = null     // 拖动时同步滑杆数值
    var onZoomChanged: (() -> Unit)? = null
    var onPrefsChanged: (() -> Unit)? = null
    var onTextLive: (() -> Unit)? = null
    var toast: ((String) -> Unit)? = null
    var onStageEmptyTap: (() -> Unit)? = null
    var onDiscLeft: (() -> Unit)? = null
    var onDiscRight: (() -> Unit)? = null
    var onDiscPan: ((Boolean) -> Unit)? = null
    /** 深度预览开（由「效果」/「我的」开关同步；仅影响预览灰度）。 */
    var depthPreviewOn: Boolean = false
    /** 遮挡蒙版开关（「效果」/「我的」同步）。 */
    var occlOn: Boolean = false

    // 位图资产（图层 id → 位图；撤销恢复仍保留本次会话位图）
    private val bitmaps = HashMap<String, Bitmap>()
    private val blackCache = HashMap<String, Bitmap>()
    private val blackOn = HashSet<String>()

    // 历史辅助
    private var contBefore: DocSnap? = null
    private var contPushed = false
    private var contLabel = ""
    private var contKey: String? = null
    private var gestureBefore: DocSnap? = null
    private var gestureLabel = ""
    private var gesturePushed = false
    private var textEntrySnap: DocSnap? = null

    init {
        projectW = sp.getInt("projectW", 1080).coerceIn(CanvasPresets.MIN, CanvasPresets.MAX)
        projectH = sp.getInt("projectH", 1920).coerceIn(CanvasPresets.MIN, CanvasPresets.MAX)
        projectCreated = sp.getBoolean("projectCreated", false)
        doc.resetAll(projectW.toDouble(), projectH.toDouble())
        applyDefaultBg(silent = true)
        model.onPhotoApplied = { onPhotoChanged() }
    }

    // ---------------------------------------------------------------- 偏好持久化

    private fun loadPrefs(): DecalDoc.Prefs {
        val def = DecalDoc.Prefs()
        return DecalDoc.Prefs(
            pro = sp.getBoolean("pro", def.pro),
            plan = sp.getString("plan", def.plan) ?: def.plan,
            proExpiresAt = sp.getLong("proExpiresAt", def.proExpiresAt),
            proLifetime = sp.getBoolean("proLifetime", def.proLifetime),
            logged = sp.getBoolean("logged", def.logged),
            defaultCanvasW = sp.getInt("defW", def.defaultCanvasW),
            defaultCanvasH = sp.getInt("defH", def.defaultCanvasH),
            // 默认背景改为透明；旧版本存下的 "scene"（场景照片）视同透明，想用场景可在「背景」里重新选
            defaultBg = (sp.getString("defBg", def.defaultBg) ?: def.defaultBg).let { if (it == "scene") "none" else it },
            grid = sp.getBoolean("grid", def.grid),
            exportRes = sp.getInt("exportRes", def.exportRes),
            exportPng = sp.getBoolean("exportPng", def.exportPng),
            autoSave = sp.getBoolean("autoSave", def.autoSave),
            stats = sp.getBoolean("stats", def.stats),
            defaultOccl = sp.getBoolean("defOccl", def.defaultOccl),
            defaultDepth = sp.getBoolean("defDepth", def.defaultDepth),
            defaultBlack = sp.getBoolean("defBlack", def.defaultBlack),
        )
    }

    private fun savePrefs(p: DecalDoc.Prefs) {
        sp.edit()
            .putBoolean("pro", p.pro).putString("plan", p.plan).putBoolean("logged", p.logged)
            .putLong("proExpiresAt", p.proExpiresAt).putBoolean("proLifetime", p.proLifetime)
            .putInt("defW", p.defaultCanvasW).putInt("defH", p.defaultCanvasH).putString("defBg", p.defaultBg)
            .putBoolean("grid", p.grid).putInt("exportRes", p.exportRes).putBoolean("exportPng", p.exportPng)
            .putBoolean("autoSave", p.autoSave).putBoolean("stats", p.stats)
            .putBoolean("defOccl", p.defaultOccl).putBoolean("defDepth", p.defaultDepth).putBoolean("defBlack", p.defaultBlack)
            .apply()
    }

    fun updatePrefs(p: DecalDoc.Prefs) {
        prefs = p
        savePrefs(p)
        onPrefsChanged?.invoke()
        onStageInvalidate?.invoke()
    }

    private fun saveProjectMeta() {
        sp.edit().putInt("projectW", projectW).putInt("projectH", projectH).putBoolean("projectCreated", projectCreated).apply()
    }

    // ---------------------------------------------------------------- 项目 / 重置

    /** 新建画布：按新像素尺寸重置场景，清空历史与图层。 */
    fun createProject(w: Int, h: Int) {
        val err = CanvasPresets.validate(w, h)
        if (err != null) { toast?.invoke(err); return }
        projectW = w; projectH = h; projectCreated = true
        zoom = 1.0; panX = 0.0; panY = 0.0; comparing = false
        depthPreviewOn = false; occlOn = false
        blackOn.clear(); blackCache.clear()
        doc.resetAll(w.toDouble(), h.toDouble())
        applyDefaultBg(silent = true)
        saveProjectMeta()
        markCreated()
        onHistoryChanged?.invoke()
        onZoomChanged?.invoke()
        notifyUi()
        toast?.invoke("已创建项目 · 画布 $w × $h px")
    }

    private fun markCreated() { projectCreated = true; saveProjectMeta() }

    private fun applyDefaultBg(silent: Boolean = false) {
        when (prefs.defaultBg) {
            "solid" -> doc.setBg(Bg(BgKind.SOLID, "白色", 0xFFFFFFFFL))
            "scene" -> doc.setBg(Bg(BgKind.SCENE, "场景照片"))
            // 默认透明通道（PS 风格棋盘格）；旧偏好里的 scene 也按透明处理，只有用户主动选照片才出场景
            else -> doc.setBg(null)
        }
    }

    /** 重置全部：清空画布为空场景，保留一步「重置全部」可撤销。 */
    fun resetScene() {
        val before = doc.snapshot()
        doc.resetAll(projectW.toDouble(), projectH.toDouble())
        doc.historyRef.push(before, "重置全部", null, System.currentTimeMillis())
        comparing = false
        depthPreviewOn = false; occlOn = false
        zoom = 1.0; panX = 0.0; panY = 0.0
        blackOn.clear()
        onHistoryChanged?.invoke()
        onZoomChanged?.invoke()
        notifyUi()
        toast?.invoke("已重置 · 画布已清空")
    }

    // ---------------------------------------------------------------- 历史

    val canUndo: Boolean get() = doc.historyRef.canUndo
    val canRedo: Boolean get() = doc.historyRef.canRedo
    val undoLabel: String? get() = doc.historyRef.undoLabel
    val redoLabel: String? get() = doc.historyRef.redoLabel

    private fun pushBefore(before: DocSnap, label: String, key: String? = null) {
        doc.historyRef.push(before, label, key, System.currentTimeMillis())
        onHistoryChanged?.invoke()
    }

    fun undo() {
        val cur = doc.snapshot()
        val e = doc.historyRef.undo(cur) ?: return
        doc.restore(e.before)
        contBefore = null; textEntrySnap = null
        onHistoryChanged?.invoke()
        notifyUi()
        onBeautyTargetChanged()
        toast?.invoke("已撤销 · ${e.label}")
    }

    fun redo() {
        val cur = doc.snapshot()
        val e = doc.historyRef.redo(cur) ?: return
        doc.restore(e.before)
        contBefore = null; textEntrySnap = null
        onHistoryChanged?.invoke()
        notifyUi()
        onBeautyTargetChanged()
        toast?.invoke("已重做 · ${e.label}")
    }

    fun clearHistory() {
        doc.historyRef.clear()
        onHistoryChanged?.invoke()
        toast?.invoke("当前撤销历史已清空")
    }

    // ---------------------------------------------------------------- 图层查询

    fun activeLayer(): Layer? = doc.activeLayer()
    fun activeElement(): Layer? = doc.activeElement()

    fun parentOf(l: Layer): Layer? = l.parent?.let { doc.byId(it) }

    fun isHiddenByParent(l: Layer): Boolean {
        var p = parentOf(l); var guard = 0
        while (p != null && guard++ < 64) {
            if (!p.visible) return true
            p = parentOf(p)
        }
        return false
    }

    fun isVisibleEffective(l: Layer): Boolean = l.visible && !isHiddenByParent(l)

    /** 图层列表可见行（折叠文件夹的子孙不显示；前序顺序：上层在前）。 */
    fun rows(): List<LayerRow> {
        val byParent = HashMap<String?, MutableList<Layer>>()
        for (l in doc.layers) byParent.getOrPut(l.parent) { ArrayList() }.add(l)
        val out = ArrayList<LayerRow>()
        fun dfs(parent: String?, depth: Int, hidden: Boolean) {
            for (l in byParent[parent].orEmpty()) {
                val hp = hidden || !l.visible
                out.add(LayerRow(l, depth, hp))
                if (l.isFolder && !l.collapsed) dfs(l.id, depth + 1, hp)
            }
        }
        dfs(null, 0, false)
        return out
    }

    fun descendants(l: Layer): List<Layer> {
        val out = ArrayList<Layer>()
        val frontier = ArrayList<String>().apply { add(l.id) }
        for (x in doc.layers) {
            if (x.parent != null && x.parent in frontier) { out.add(x); frontier.add(x.id) }
        }
        return out
    }

    // ---------------------------------------------------------------- 选中 / 激活

    fun setSelected(on: Boolean) {
        if (doc.selected == on) return
        doc.selected = on
        onStageInvalidate?.invoke()
        onDocChanged?.invoke()
    }

    fun activate(id: String, select: Boolean = true) {
        val l = doc.byId(id) ?: return
        val prevTarget = beautyLayer()?.id
        doc.activeId = id
        doc.selected = !l.isFolder && select && isVisibleEffective(l)
        if (beautyLayer()?.id != prevTarget) onBeautyTargetChanged()
        onStageInvalidate?.invoke()
        onDocChanged?.invoke()
    }

    // ---------------------------------------------------------------- 图层操作

    private fun uniqueName(base0: String): String {
        val base = base0.ifBlank { "图片" }.take(10)
        var name = base; var k = 2
        while (doc.layers.any { it.name == name }) name = "$base ${k++}"
        return name
    }

    fun addFolder(): String {
        val before = doc.snapshot()
        val id = doc.addFolder()
        pushBefore(before, "新建文件夹")
        notifyUi()
        toast?.invoke("已新建「${doc.byId(id)?.name ?: "文件夹"}」· 可把图片和元素拖入")
        return id
    }

    fun groupActive() {
        val it = activeLayer() ?: return
        val before = doc.snapshot()
        val id = doc.group(it.id) ?: return
        pushBefore(before, "编组「${it.name}」")
        notifyUi()
        toast?.invoke("已编组到「${doc.byId(id)?.name ?: "文件夹"}」· 可把其他元素拖入")
    }

    fun rename(id: String, newName: String) {
        val old = doc.byId(id) ?: return
        val n = newName.trim()
        if (n.isEmpty()) { toast?.invoke("名称不能为空"); return }
        if (n == old.name) return
        val before = doc.snapshot()
        if (doc.rename(id, n)) {
            pushBefore(before, "重命名「${old.name}」")
            notifyUi()
            toast?.invoke("已重命名为「$n」")
        }
    }

    fun toggleVisible(id: String) {
        val l = doc.byId(id) ?: return
        val before = doc.snapshot()
        doc.toggleVisible(id)
        val now = doc.byId(id) ?: return
        if (doc.activeId == id && !now.isFolder) {
            doc.selected = now.visible && !isHiddenByParent(now)
        }
        pushBefore(before, (if (now.visible) "显示" else "隐藏") + (if (l.isFolder) "文件夹" else "图层") + "「${l.name}」")
        notifyUi()
        toast?.invoke((if (now.visible) "已显示" else "已隐藏") + "「${l.name}」" + (if (l.isFolder) " · 内部内容同步" else ""))
    }

    fun toggleCollapsed(id: String) {
        val f = doc.byId(id) ?: return
        if (!f.isFolder) return
        val before = doc.snapshot()
        doc.toggleCollapsed(id)
        pushBefore(before, (if (f.collapsed) "展开" else "折叠") + "文件夹「${f.name}」")
        notifyUi()
    }

    fun moveActive(mode: Int) {
        val it = activeLayer() ?: return
        val before = doc.snapshot()
        if (doc.moveSibling(it.id, mode)) {
            pushBefore(before, "调整「${it.name}」层级")
            notifyUi()
            toast?.invoke("「${it.name}」层级已调整")
        }
    }

    fun dragMove(id: String, targetId: String?, into: Boolean): Boolean {
        val it = doc.byId(id) ?: return false
        val before = doc.snapshot()
        val ok = doc.dragMove(id, targetId, into)
        if (!ok) return false
        if (!it.isFolder) {
            val now = doc.byId(id) ?: return true
            doc.selected = isVisibleEffective(now) && doc.activeId == id
        }
        pushBefore(before, "调整「${it.name}」层级")
        notifyUi()
        toast?.invoke("「${it.name}」层级已调整" + (if (into) " · 已放入文件夹" else ""))
        return true
    }

    fun duplicateActive() {
        val it = activeLayer() ?: return
        val subImgs = (listOf(it) + descendants(it)).count { x -> x.kind == LayerKind.IMAGE }
        if (it.kind == LayerKind.IMAGE || it.isFolder) {
            if (doc.imageCount() + subImgs > DecalDoc.Prefs.IMAGE_LIMIT) {
                toast?.invoke("最多 ${DecalDoc.Prefs.IMAGE_LIMIT} 张图片 · 无法再复制"); return
            }
        }
        val before = doc.snapshot()
        val srcId = it.id
        val newId = doc.duplicate(srcId) ?: return
        // 位图随复制迁移（文件夹内图片一并复制）
        val srcLayers = listOf(it) + descendants(it)
        val newRoot = doc.byId(newId)
        if (newRoot != null) {
            val copies = listOf(newRoot) + descendants(newRoot)
            // 按原顺序配对（原件子树 → 副本子树），并整体偏移一点避免完全重叠
            val dx = projectW * 0.055; val dy = projectH * 0.028
            val copyIds = copies.map { c -> c.id }.toSet()
            for (i in srcLayers.indices) {
                val sb = bitmaps[srcLayers[i].id]
                if (sb != null && i < copies.size) bitmaps[copies[i].id] = sb
            }
            for (cid in copyIds) {
                doc.edit(cid) { l ->
                    l.copy(quad = l.quad.map { q -> Pt(q.x + dx, q.y + dy) }, cx = l.cx + dx / projectW)
                }
            }
        }
        pushBefore(before, "复制「${it.name}」")
        notifyUi()
        val nn = doc.byId(newId)?.name ?: it.name
        toast?.invoke(if (doc.byId(newId)?.isFolder == true) "已复制文件夹「$nn」及其内容" else "已复制为「$nn」· 位于原层上方")
    }

    fun deleteActive() {
        val it = activeLayer() ?: return
        if (it.isFolder) return
        val before = doc.snapshot()
        doc.deleteElement(it.id)
        pushBefore(before, "删除「${it.name}」")
        onBeautyTargetChanged()
        notifyUi()
        toast?.invoke("已删除「${it.name}」" + if (doc.layers.none { l -> !l.isFolder }) " · 画布已空，可撤销恢复" else "")
    }

    fun deleteFolder(id: String, withContents: Boolean) {
        val f = doc.byId(id) ?: return
        if (!f.isFolder) return
        val before = doc.snapshot()
        val prevTarget = beautyLayer()?.id
        if (doc.deleteFolder(id, withContents)) {
            pushBefore(before, if (withContents) "删除文件夹「${f.name}」及内容" else "仅删除文件夹「${f.name}」")
            if (beautyLayer()?.id != prevTarget) onBeautyTargetChanged()
            val a = doc.activeElement()
            if (doc.activeId != null && !doc.selected && a != null && isVisibleEffective(a)) doc.selected = true
            notifyUi()
            toast?.invoke(if (withContents) "已删除文件夹「${f.name}」及内容" else "已删除文件夹「${f.name}」· 内容已移到上层")
        }
    }

    /** 当前激活元素所在的同级索引（用于按钮禁用提示，不必须）。 */
    fun activeSiblingIndex(): Int {
        val it = activeLayer() ?: return -1
        return doc.siblingsOf(it.id).indexOfFirst { x -> x.id == it.id }
    }

    // ---------------------------------------------------------------- 背景

    fun setBg(bg: Bg?) {
        val before = doc.snapshot()
        doc.setBg(bg)
        pushBefore(before, if (bg == null) "删除背景" else "设置背景「${bg.name}」")
        notifyUi()
        toast?.invoke(if (bg == null) "已删除背景 · 透明画布" else "背景已设为「${bg.name}」")
    }

    fun clearBg() {
        if (doc.bg == null) return
        setBg(null)
    }

    // ---------------------------------------------------------------- 当前元素属性（连续滑杆 / 离散修改）

    fun beginContinuous(label: String, key: String) {
        contBefore = doc.snapshot()
        contPushed = false
        contLabel = label
        contKey = key
    }

    /** 连续滑杆过程中的实时修改：首次改动前记录历史，其后按 900ms 窗口合并。 */
    fun liveMutate(block: (Layer) -> Layer): Boolean {
        val l = activeElement() ?: return false
        val before = contBefore
        if (before != null) {
            val snap = if (!contPushed) before else doc.snapshot()
            doc.historyRef.push(snap, contLabel, contKey, System.currentTimeMillis())
            contPushed = true
        } else {
            doc.historyRef.push(doc.snapshot(), "调整「${l.name}」", null, System.currentTimeMillis())
        }
        val ok = doc.edit(l.id, block)
        onStageInvalidate?.invoke()
        if (ok && before != null) onHistoryChanged?.invoke()
        return ok
    }

    fun endContinuous() {
        contBefore = null; contPushed = false
        onHistoryChanged?.invoke()
        onStageInvalidate?.invoke()
    }

    fun changeActive(label: String, key: String?, block: (Layer) -> Layer): Boolean {
        val l = activeElement() ?: return false
        val before = doc.snapshot()
        val ok = doc.edit(l.id, block)
        if (!ok) return false
        doc.historyRef.push(before, label, key, System.currentTimeMillis())
        onHistoryChanged?.invoke()
        onStageInvalidate?.invoke()
        return true
    }

    fun setActiveHu(v: Double): Boolean {
        val l = activeElement() ?: return false
        val vv = v.coerceIn(0.06, 1.50)
        return liveMutate { x ->
            x.copy(hu = vv, quad = DocGeo.buildQuad(x.cx, x.cy, vv, x.rot, x.bw, x.bh, projectW.toDouble(), projectH.toDouble(), x.skew))
        }
    }

    fun setActiveRot(v: Double): Boolean {
        val l = activeElement() ?: return false
        val vv = v.coerceIn(-60.0, 60.0)
        return liveMutate { x ->
            x.copy(rot = vv, quad = DocGeo.buildQuad(x.cx, x.cy, x.hu, vv, x.bw, x.bh, projectW.toDouble(), projectH.toDouble(), x.skew))
        }
    }

    fun setActiveShade(v: Double): Boolean = liveMutate { it.copy(shade = v.coerceIn(0.0, 1.0)) }
    fun setActiveContact(v: Double): Boolean = liveMutate { it.copy(contact = v.coerceIn(0.0, 1.0)) }

    fun resetAdjust() {
        val l = activeElement() ?: return
        val before = doc.snapshot()
        doc.edit(l.id) { x ->
            x.copy(hu = 0.30, rot = 0.0, shade = 0.75, contact = 0.0,
                quad = DocGeo.buildQuad(x.cx, x.cy, 0.30, 0.0, x.bw, x.bh, projectW.toDouble(), projectH.toDouble(), x.skew))
        }
        pushBefore(before, "重置调整")
        onTransformLive?.invoke()
        notifyUi()
        toast?.invoke("已恢复默认调整")
    }

    /** 单条调整参数恢复默认（点滑杆数值触发）；只改该项，保留其余参数。 */
    fun resetActiveParam(which: String) {
        val l = activeElement() ?: run { toast?.invoke("画布为空 · 先添加元素再调整"); return }
        val before = doc.snapshot()
        val hu = if (which == "hu") 0.30 else l.hu
        val rot = if (which == "rot") 0.0 else l.rot
        val shade = if (which == "shade") 0.75 else l.shade
        val contact = if (which == "contact") 0.0 else l.contact
        doc.edit(l.id) { x ->
            x.copy(hu = hu, rot = rot, shade = shade, contact = contact,
                quad = DocGeo.buildQuad(x.cx, x.cy, hu, rot, x.bw, x.bh, projectW.toDouble(), projectH.toDouble(), x.skew))
        }
        pushBefore(before, "恢复默认「${adjName(which)}」")
        onTransformLive?.invoke()
        notifyUi()
        val defText = when (which) {
            "hu" -> "100%"; "rot" -> "0°"; "shade" -> "75%"; else -> "0%"
        }
        toast?.invoke("已恢复默认 $defText")
    }

    private fun adjName(which: String): String = when (which) {
        "hu" -> "大小"; "rot" -> "旋转"; "shade" -> "表面融合"; else -> "接触阴影"
    }

    fun setActiveBlend(i: Int) {
        val l = activeElement() ?: return
        val idx = i.coerceIn(0, BlendModes.COUNT - 1)
        if (l.blend == idx) return
        changeActive("设置混合模式", "blend:${l.id}") { it.copy(blend = idx) }
        notifyUi()
        toast?.invoke("混合模式：${BlendModes.NAMES[idx]}")
    }

    // ---------------------------------------------------------------- 画布手势（OverlayView 调用）

    fun beginGesture() {
        gestureBefore = doc.snapshot()
        gesturePushed = false
    }

    fun commitGesture(label: String) {
        if (gesturePushed) return
        gesturePushed = true
        gestureLabel = label
        gestureBefore?.let { pushBefore(it, label) }
    }

    fun liveEditActive(block: (Layer) -> Layer): Boolean {
        val l = activeElement() ?: return false
        val ok = doc.edit(l.id, block)
        onStageInvalidate?.invoke()
        onTransformLive?.invoke()
        return ok
    }

    fun endGesture() {
        gestureBefore = null
        gesturePushed = false
        onHistoryChanged?.invoke()
        onStageInvalidate?.invoke()
    }

    /** 图层面板拖拽落点（可放到目标上方/下方，或放进文件夹）。 */
    fun dragDrop(id: String, targetId: String?, into: Boolean, after: Boolean = false) {
        val it = doc.byId(id) ?: return
        val before = doc.snapshot()
        var ok = doc.dragMove(id, targetId, into)
        if (ok && after && !into && targetId != null) {
            doc.moveSibling(id, 1)
        }
        if (!ok) { toast?.invoke("无法移动到该位置"); return }
        if (!it.isFolder) {
            val now = doc.byId(id)
            if (now != null) doc.selected = doc.activeId == id && isVisibleEffective(now)
        }
        pushBefore(before, "调整「${it.name}」层级")
        notifyUi()
        toast?.invoke("「${it.name}」层级已调整" + (if (into) " · 已放入文件夹" else ""))
    }

    // ---- 人体含人脸/头部的曲面贴合：识别结果按图层 id 缓存，交给 DocRenderer 网格分片绘制 ----
    private data class HumanFit(
        val fit: DecalModel.SurfaceFit,
        val kind: String, // "face" / "clothes"
    )
    @Volatile private var autoFitBusy = false
    private var humanCache: Pair<Bitmap, List<HumanFit>>? = null
    private var autoFitCache: Pair<Bitmap, DecalModel.AutoFit?>? = null
    private val surfaceLuts = HashMap<String, SurfaceLut>()
    /** 等比适配后 LUT 上的取样子矩形 [u0,v0,u1,v1]（按图层 id）。 */
    private val surfaceRects = HashMap<String, FloatArray>()
    /** 高分辨率轮廓蒙版（alpha，目标空间）；只有衣物贴合层有。 */
    private val surfaceOccs = HashMap<String, Bitmap>()
    /** 目标空间明暗蒙版（暗、亮两张 alpha 图）。 */
    private val surfaceShades = HashMap<String, Pair<Bitmap, Bitmap>>()
    /** 手动贴合吸附用：每层的底图亮度源与照片坐标系里的贴合框（适配器自动带出，不参与渲染）。 */
    private val shadeSrcByLayer = HashMap<String, ShadeSource>()
    private val photoQuads = HashMap<String, List<Pt>>()

    override fun surfaceLut(layer: Layer): SurfaceLut? = surfaceLuts[layer.id]
    override fun surfaceRect(layer: Layer): FloatArray? = surfaceRects[layer.id]
    override fun surfaceOcc(layer: Layer): Bitmap? = surfaceOccs[layer.id]
    override fun surfaceShade(layer: Layer): Pair<Bitmap, Bitmap>? = surfaceShades[layer.id]

    // ---- A. 底图明暗 → 贴花光照融合 ----
    private class ShadeSource(
        val lum: FloatArray, val gw: Int, val gh: Int,
        val integral: DoubleArray, val anchor: Float,
        val photoW: Int, val photoH: Int,
    )

    private fun buildShadeSource(base: Bitmap): ShadeSource? {
        if (base.isRecycled || base.width <= 0) return null
        // 亮度采样网格 384 宽：保留褶皱边缘的高频明暗（192 宽只剩模糊的团块）
        val gw = 384
        val gh = (gw.toDouble() * base.height / base.width).toInt().coerceIn(8, 1024)
        val small = try { Bitmap.createScaledBitmap(base, gw, gh, true) } catch (e: Exception) { null } ?: return null
        val px = IntArray(gw * gh)
        small.getPixels(px, 0, gw, 0, 0, gw, gh)
        if (small !== base) small.recycle()
        val lum = FloatArray(gw * gh)
        for (i in px.indices) {
            val c = px[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            lum[i] = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
        }
        val w1 = gw + 1
        val integ = DoubleArray(w1 * (gh + 1))
        for (y in 0 until gh) {
            var row = 0.0
            for (x in 0 until gw) {
                row += lum[y * gw + x]
                integ[(y + 1) * w1 + (x + 1)] = integ[y * w1 + (x + 1)] + row
            }
        }
        val sorted = lum.copyOf().also { it.sort() }
        val anchor = sorted[(sorted.size * 0.9).toInt().coerceIn(0, sorted.size - 1)].coerceAtLeast(0.05f)
        return ShadeSource(lum, gw, gh, integ, anchor, base.width, base.height)
    }

    private fun sampleLum(src: ShadeSource, sx: Float, sy: Float): Float {
        val fx = sx.coerceIn(0f, src.gw - 1.001f)
        val fy = sy.coerceIn(0f, src.gh - 1.001f)
        val x0 = fx.toInt(); val y0 = fy.toInt()
        val tx = fx - x0; val ty = fy - y0
        val x1 = (x0 + 1).coerceAtMost(src.gw - 1); val y1 = (y0 + 1).coerceAtMost(src.gh - 1)
        val a = src.lum[y0 * src.gw + x0] * (1 - tx) + src.lum[y0 * src.gw + x1] * tx
        val b = src.lum[y1 * src.gw + x0] * (1 - tx) + src.lum[y1 * src.gw + x1] * tx
        return a * (1 - ty) + b * ty
    }

    private fun boxMean(src: ShadeSource, sx: Float, sy: Float, r: Int): Float {
        val x0 = (sx - r).toInt().coerceIn(0, src.gw - 1)
        val x1 = (sx + r).toInt().coerceIn(x0, src.gw - 1)
        val y0 = (sy - r).toInt().coerceIn(0, src.gh - 1)
        val y1 = (sy + r).toInt().coerceIn(y0, src.gh - 1)
        val w = src.gw + 1
        val sum = src.integral[(y1 + 1) * w + (x1 + 1)] - src.integral[y0 * w + (x1 + 1)] -
            src.integral[(y1 + 1) * w + x0] + src.integral[y0 * w + x0]
        return (sum / ((x1 - x0 + 1) * (y1 - y0 + 1))).toFloat()
    }

    /**
     * 给贴合层生成目标空间明暗蒙版：
     *  - 低频项：底图局部均值 / 全图 90 分位（沿用旧 shader 的 0.6 次幂、0.45..1.2 夹取）→ 大区域受光差异
     *  - 高频项：像素亮度 / 局部均值 → 褶皱、凹凸、缝隙的明暗
     * 两张蒙版按「全强度」存 alpha，绘制时再乘图层的「表面融合」强度。
     */
    private fun buildShadeMaps(src: ShadeSource, base: Bitmap, photoQuad: List<Pt>, rect: FloatArray, aspect: Float): Pair<Bitmap, Bitmap>? {
        val hbox = Homography.solve(photoQuad) ?: return null
        // v3：按目标空间的真实比例出图（宽 384），保留褶皱级别的细节明暗；
        // 之前 40×40 的低分辨率网格把褶皱糊成了大片光斑，看起来「脏」而不真实。
        val mw = 384
        val mh = (mw / aspect.coerceAtLeast(0.05f)).roundToInt().coerceIn(16, 1024)
        val dark = IntArray(mw * mh)
        val light = IntArray(mw * mh)
        val r = (src.gw / 20).coerceAtLeast(4)  // 局部均值窗口（约 10% 图宽，仅作归一化，不抹掉细节）
        for (j in 0 until mh) {
            val t = rect[1] + (j + 0.5f) / mh * (rect[3] - rect[1])
            for (i in 0 until mw) {
                val u = rect[0] + (i + 0.5f) / mw * (rect[2] - rect[0])
                val p = hbox.map(u.toDouble(), t.toDouble()) ?: continue
                val sx = p.x.toFloat() * src.gw / base.width - 0.5f
                val sy = p.y.toFloat() * src.gh / base.height - 0.5f
                val lum = sampleLum(src, sx, sy)
                val mean = boxMean(src, sx, sy, r).coerceAtLeast(0.03f)
                // 高频：褶皱/凹凸/接缝的明暗反差（保留锐度，不夹太死）
                val hf = (lum / mean).coerceIn(0.42f, 1.55f)
                // 低频：整体受光/阴影（沿用旧 shader 的 0.6 次幂与 0.45..1.2）
                val low = Math.pow((mean / src.anchor).toDouble().coerceIn(0.15, 1.6), 0.6).toFloat().coerceIn(0.42f, 1.2f)
                val factor = (low * hf).coerceIn(0.32f, 1.45f)
                val o = j * mw + i
                if (factor < 1f) {
                    dark[o] = Color.argb(((1f - factor) * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
                } else {
                    light[o] = Color.argb(((factor - 1f) * 255f).toInt().coerceIn(0, 255), 255, 255, 255)
                }
            }
        }
        val d = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888).apply { setPixels(dark, 0, mw, 0, 0, mw, mh) }
        val lt = Bitmap.createBitmap(mw, mh, Bitmap.Config.ARGB_8888).apply { setPixels(light, 0, mw, 0, 0, mw, mh) }
        return d to lt
    }

    private fun visibleImageLayers(): List<Layer> =
        doc.renderOrder().filter { it.kind == LayerKind.IMAGE && isVisibleEffective(it) && bitmaps.containsKey(it.id) }

    /** 人体（人脸/头部 + 衣物）优先 → 建筑平面兜底；最多 2 张贴图层，贴合后仍是活图层可编辑。 */
    fun autoFitLayers() {
        if (autoFitBusy) { toast?.invoke("正在识别贴合，请稍候…"); return }
        val images = visibleImageLayers()
        val base = images.firstOrNull()
        val allStickers = images.drop(1)
        if (base == null) { toast?.invoke("先导入一张底图照片（图片图层）再自动贴合"); return }
        if (allStickers.isEmpty()) { toast?.invoke("自动贴合需要底图照片 + 至少一张贴图（图片图层）"); return }
        val sel = activeElement()
        // 选中贴图优先，其余按最上层补足，最多 2 张
        val targets = LinkedHashSet<String>()
        if (sel != null && allStickers.any { it.id == sel.id }) targets.add(sel.id)
        for (t in allStickers) if (targets.size >= 2) break else targets.add(t.id)
        val targetLayers = targets.mapNotNull { doc.byId(it) }
        val baseBmp = bitmaps[base.id] ?: return
        humanCache?.let { c -> if (bitmaps.values.none { it === c.first }) humanCache = null }
        autoFitCache?.let { c -> if (bitmaps.values.none { it === c.first }) autoFitCache = null }
        autoFitBusy = true
        toast?.invoke("正在识别人物/衣物… 首次约几秒")
        Thread {
            val cached = humanCache?.first === baseBmp
            val human = if (cached) humanCache!!.second else {
                val found = ArrayList<HumanFit>()
                try {
                    model.detectFaceFit(baseBmp)?.let { f -> found.add(HumanFit(f, "face")) }
                } catch (e: Exception) { android.util.Log.w("Decal", "facefit failed", e) }
                try {
                    model.detectClothesFit(baseBmp)?.let { f -> found.add(HumanFit(f, "clothes")) }
                } catch (e: Exception) { android.util.Log.w("Decal", "clothesfit failed", e) }
                humanCache = baseBmp to found
                found
            }
            var building: DecalModel.AutoFit? = null
            if (human.isEmpty()) {
                building = if (autoFitCache?.first === baseBmp) autoFitCache!!.second else {
                    val f = try { model.detectAutoFit(baseBmp) } catch (e: Exception) {
                        android.util.Log.w("Decal", "autofit failed", e); null
                    }
                    autoFitCache = baseBmp to f
                    f
                }
            }
            main.post {
                autoFitBusy = false
                val baseNow = doc.byId(base.id)
                val map = baseNow?.let { Homography.solve(it.quad) }
                if (baseNow == null || map == null) {
                    toast?.invoke("底图几何异常 · 自动贴合失败")
                    return@post
                }
                val photoW = baseNow.bw.takeIf { it > 0.0 } ?: baseBmp.width.toDouble()
                val photoH = baseNow.bh.takeIf { it > 0.0 } ?: baseBmp.height.toDouble()
                fun docQuad(q: List<Pt>): List<Pt>? =
                    q.mapNotNull { map.map(it.x / photoW, it.y / photoH) }.takeIf { it.size == 4 }

                val before = doc.snapshot()
                var ok = 0
                val kinds = ArrayList<String>()
                data class FitSlot(
                    val layer: Layer, val quad: List<Pt>, val lut: SurfaceLut?, val rect: FloatArray?,
                    val occ: Bitmap?, val shade: Pair<Bitmap, Bitmap>?, val photoQuad: List<Pt>?,
                    val shadeSrc: ShadeSource?,
                )
                val shadeSrc = if (human.isNotEmpty()) buildShadeSource(baseBmp) else null
                val slots: List<FitSlot> = if (human.isNotEmpty()) {
                    targetLayers.take(2).mapIndexedNotNull { idx, t ->
                        val h = human.getOrNull(idx) ?: return@mapIndexedNotNull null
                        val box = docQuad(h.fit.quad) ?: return@mapIndexedNotNull null
                        // 等比内接：贴图按自身宽高比放进贴合框，居中并留 8% 边，避免宽贴图被拉成竖条
                        fun d(a: Pt, b: Pt) = hypot(b.x - a.x, b.y - a.y)
                        val wd = (d(box[0], box[1]) + d(box[3], box[2])) / 2.0
                        val hd = (d(box[0], box[3]) + d(box[1], box[2])) / 2.0
                        if (wd <= 1e-6 || hd <= 1e-6) return@mapIndexedNotNull null
                        val aspect = if (t.bh > 0) t.bw / t.bh else 1.0
                        val margin = 0.92
                        val wf: Double; val hf: Double
                        if (aspect > wd / hd) { wf = margin; hf = margin * (wd / aspect) / hd }
                        else { hf = margin; wf = margin * (aspect * hd) / wd }
                        val u0 = (1 - wf) / 2; val v0 = (1 - hf) / 2
                        val hbox = Homography.solve(box) ?: return@mapIndexedNotNull null
                        val sub = listOf(
                            Pt(u0, v0), Pt(u0 + wf, v0), Pt(u0 + wf, v0 + hf), Pt(u0, v0 + hf),
                        ).mapNotNull { hbox.map(it.x, it.y) }
                        if (sub.size != 4) return@mapIndexedNotNull null
                        val rect = floatArrayOf(u0.toFloat(), v0.toFloat(), (u0 + wf).toFloat(), (v0 + hf).toFloat())
                        val subW = (d(sub[0], sub[1]) + d(sub[3], sub[2])) / 2
                        val subH = (d(sub[0], sub[3]) + d(sub[1], sub[2])) / 2
                        val docAspect = if (subH > 1e-6) (subW / subH).toFloat() else 1f
                        val shade = shadeSrc?.let { s ->
                            try { buildShadeMaps(s, baseBmp, h.fit.quad, rect, docAspect) } catch (e: Exception) {
                                android.util.Log.w("Decal", "shade maps failed", e); null
                            }
                        }
                        // 高分辨率轮廓蒙版原本铺满整框：按等比内接子矩形裁出对应一块再挂到图层上
                        val occSub = h.fit.occ?.let { full ->
                            val ox0 = (rect[0] * full.width).roundToInt().coerceIn(0, full.width - 1)
                            val oy0 = (rect[1] * full.height).roundToInt().coerceIn(0, full.height - 1)
                            val ox1 = (rect[2] * full.width).roundToInt().coerceIn(ox0 + 1, full.width)
                            val oy1 = (rect[3] * full.height).roundToInt().coerceIn(oy0 + 1, full.height)
                            try { Bitmap.createBitmap(full, ox0, oy0, ox1 - ox0, oy1 - oy0) } catch (e: Exception) { full }
                        }
                        kinds.add(h.kind)
                        FitSlot(t, sub, h.fit.lut, rect, occSub, shade, h.fit.quad, shadeSrc)
                    }
                } else {
                    val q = building?.let { docQuad(it.quad) } ?: emptyList()
                    if (q.size == 4) targetLayers.take(2).map { FitSlot(it, q, null, null, null, null, null, null) }
                    else emptyList()
                }
                for (slot in slots) {
                    val t = slot.layer; val q = slot.quad; val lut = slot.lut
                    if (doc.byId(t.id) == null) continue
                    val (hu, rot) = DocGeo.estHuRot(q, t.bw, t.bh, t.skew)
                    val cen = DocGeo.centroid(q)
                    if (doc.edit(t.id) { x ->
                            x.copy(quad = q, hu = hu, rot = rot, cx = cen.x / projectW, cy = cen.y / projectH)
                        }) {
                        if (lut != null) {
                            surfaceLuts[t.id] = lut
                            if (slot.rect != null) surfaceRects[t.id] = slot.rect else surfaceRects.remove(t.id)
                            if (slot.occ != null) surfaceOccs[t.id] = slot.occ else surfaceOccs.remove(t.id)
                            if (slot.shade != null) surfaceShades[t.id] = slot.shade else surfaceShades.remove(t.id)
                            if (slot.photoQuad != null) photoQuads[t.id] = slot.photoQuad else photoQuads.remove(t.id)
                            if (slot.shadeSrc != null) shadeSrcByLayer[t.id] = slot.shadeSrc else shadeSrcByLayer.remove(t.id)
                        } else {
                            surfaceLuts.remove(t.id); surfaceRects.remove(t.id)
                            surfaceOccs.remove(t.id); surfaceShades.remove(t.id)
                            photoQuads.remove(t.id); shadeSrcByLayer.remove(t.id)
                        }
                        ok++
                    }
                }
                if (ok > 0) {
                    pushBefore(before, "自动贴合 ${ok} 个图层")
                    notifyUi()
                    val kindName = when {
                        kinds.contains("face") && kinds.contains("clothes") -> "人脸 + 衣物"
                        kinds.contains("face") -> "人脸 3D"
                        kinds.contains("clothes") -> "衣物曲面"
                        else -> when (building?.type) { "fold" -> "折角"; "ground" -> "地面"; else -> "单平面" }
                    }
                    android.util.Log.i("Decal", "autofit applied ok=$ok kind=$kindName targets=${targetLayers.joinToString { it.name }}")
                    toast?.invoke("已自动贴合 $ok 个图层（$kindName · 可继续拖动/缩放）" + if (cached) " · 复用缓存" else "")
                } else {
                    toast?.invoke("未识别到人物/衣物或可用平面 · 可手动摆好贴花再调四角")
                }
            }
        }.start()
    }

    // ---- 手动贴合（半手搓）：5×5 控制网格变形 + 手动画遮挡笔 ----
    var cutBrushOn: Boolean = false
        private set
    var cutBrushRadius: Float = 0.035f
    private val gridN = 5

    fun isFittedLayer(l: Layer?): Boolean = l != null && surfaceLuts.containsKey(l.id)

    fun setCutBrush(on: Boolean) {
        cutBrushOn = on
        onStageInvalidate?.invoke()
    }

    /** 5×5 控制点（局部框 0..1）：图层没有手动变形时为规则网格。 */
    fun warpPointsOf(l: Layer): List<Pt> {
        l.warp?.takeIf { it.size == gridN * gridN }?.let { return it }
        val out = ArrayList<Pt>(gridN * gridN)
        for (j in 0 until gridN) for (i in 0 until gridN) {
            out.add(Pt(i.toDouble() / (gridN - 1), j.toDouble() / (gridN - 1)))
        }
        return out
    }

    /** 拖控制点：移动控制网格的某个顶点（局部框归一化坐标），贴花在这个点周围被「拽」过去。 */
    fun moveWarpPoint(idx: Int, unit: Pt): Boolean {
        val l = activeElement() ?: return false
        if (!isFittedLayer(l) || idx !in 0 until gridN * gridN) return false
        val pts = warpPointsOf(l).toMutableList()
        pts[idx] = Pt(unit.x.coerceIn(-0.25, 1.25), unit.y.coerceIn(-0.25, 1.25))
        if (!doc.edit(l.id) { it.copy(warp = pts) }) return false
        onStageInvalidate?.invoke()
        return true
    }

    /** 松手时把控制点吸附到 12px 内最近的一条强明暗边（褶皱脊线 / 衣领边）。 */
    fun snapWarpPoint(idx: Int) {
        val l = activeElement() ?: return
        val src = shadeSrcByLayer[l.id] ?: return
        val pq = photoQuads[l.id] ?: return
        val rect = surfaceRects[l.id] ?: return
        val pts = warpPointsOf(l).toMutableList()
        if (idx !in pts.indices) return
        val cur = pts[idx]
        val hb = Homography.solve(pq) ?: return
        val uBox = rect[0] + cur.x * (rect[2] - rect[0])
        val vBox = rect[1] + cur.y * (rect[3] - rect[1])
        val ph = hb.map(uBox.toDouble(), vBox.toDouble()) ?: return
        val gx0 = ph.x.toFloat() * src.gw / src.photoW - 0.5f
        val gy0 = ph.y.toFloat() * src.gh / src.photoH - 0.5f
        val cx = (gx0 + 0.5f).roundToInt()
        val cy = (gy0 + 0.5f).roundToInt()
        val rad = (12f * src.gw / src.photoW).toInt().coerceAtLeast(2)
        var bestX = -1; var bestY = -1; var best = 0f
        for (dy in -rad..rad) for (dx in -rad..rad) {
            val x = (cx + dx).coerceIn(1, src.gw - 2)
            val y = (cy + dy).coerceIn(1, src.gh - 2)
            val gx = src.lum[y * src.gw + x + 1] - src.lum[y * src.gw + x - 1]
            val gy = src.lum[(y + 1) * src.gw + x] - src.lum[(y - 1) * src.gw + x]
            val g = gx * gx + gy * gy
            if (g > best) { best = g; bestX = x; bestY = y }
        }
        if (best < 0.0004f || bestX < 0) return
        val edgePx = Pt((bestX + 0.5) * src.photoW / src.gw, (bestY + 0.5) * src.photoH / src.gh)
        val inv = hb.inverse ?: return
        val ub = inv.map(edgePx) ?: return
        val u = ((ub.x - rect[0]) / (rect[2] - rect[0])).toFloat()
        val v = ((ub.y - rect[1]) / (rect[3] - rect[1])).toFloat()
        if (u !in -0.25f..1.25f || v !in -0.25f..1.25f) return
        pts[idx] = Pt(u.toDouble(), v.toDouble())
        if (doc.edit(l.id) { it.copy(warp = pts) }) onStageInvalidate?.invoke()
    }

    /** 手动遮挡笔：在贴花上涂抹（局部框 0..1 坐标），涂过的地方露出底图（衣领/褶皱在前）。 */
    fun cutStroke(points: List<Pt>, newStroke: Boolean) {
        val l = activeElement() ?: return
        if (!isFittedLayer(l)) return
        val pts = points.map { Pt(it.x.coerceIn(-0.05, 1.05), it.y.coerceIn(-0.05, 1.05)) }
        val list = if (newStroke || l.cut.isEmpty()) l.cut + CutStroke(pts, cutBrushRadius)
        else l.cut.dropLast(1) + CutStroke(pts, l.cut.last().r)
        doc.edit(l.id) { it.copy(cut = list) }
        onStageInvalidate?.invoke()
    }

    /** 清除当前图层的手动变形与遮挡（一步撤销）。 */
    fun clearManualEdits() {
        val l = activeElement() ?: return
        if (l.warp == null && l.cut.isEmpty()) { toast?.invoke("当前图层没有手动贴合修改"); return }
        val before = doc.snapshot()
        doc.edit(l.id) { it.copy(warp = null, cut = emptyList()) }
        pushBefore(before, "重置手动贴合「${l.name}」")
        notifyUi()
        toast?.invoke("已清除「${l.name}」的手动变形与遮挡")
    }

    // ---------------------------------------------------------------- 文字

    /** 当前图层能否直接承载文字：图片层 / 文件夹不行（图片层的文字字段不参与绘制），需要新建文字图层。 */
    fun canEditTextOn(l: Layer?): Boolean = l != null && !l.isFolder && l.kind != LayerKind.IMAGE

    /** 新建一个独立的文字图层（居中，白字+深色描边），设为当前选中并进入文字编辑。 */
    fun addTextLayer(): String? {
        val before = doc.snapshot()
        val spec = defaultSpec(null).copy(text = "新文字", strokeMode = 1)
        val id = doc.addElement(
            LayerKind.TEXT, uniqueName("文字"),
            text = spec,
            photoW = projectW.toDouble(), photoH = projectH.toDouble(),
            cx = 0.5, cy = 0.5, hu = 0.30, rot = 0.0,
        )
        pushBefore(before, "新建文字图层")
        doc.selected = true
        textEntrySnap = doc.snapshot()
        onBeautyTargetChanged()
        notifyUi()
        toast?.invoke("已新建文字图层 · 在面板输入文字即可预览")
        return id
    }

    fun defaultSpec(l: Layer?): TextSpec {
        l?.text?.let { return it }
        val content = when (l?.kind) {
            LayerKind.TEXT -> "新文字"
            LayerKind.BADGE -> "NEW"
            LayerKind.SHAPE -> "色块"
            else -> "贴花"
        }
        val plain = l?.kind == LayerKind.BADGE || l?.kind == LayerKind.SHAPE
        return TextSpec(
            text = content, fontSize = 80.0, bold = true,
            fillGradient = !plain, fillColor = if (plain) 0xFFFFFFFFL else 0xFFFFFFFFL, fillColor2 = 0xFFFFD166L, fillAngle = 90.0,
            strokeMode = if (l?.kind == LayerKind.TEXT) 1 else 0, strokeColor = 0xFF111827L, strokeColor2 = 0xFF31A8FFL,
            strokeAngle = 90.0, strokeWidth = 8.0,
        )
    }

    fun enterTextMode() {
        textEntrySnap = doc.snapshot()
    }

    private var lastTextKey: String? = null
    private var lastTextAt = 0L

    /** 文字面板实时编辑（写入活动图层；900ms 内同 key 的连续输入/拖动合并为一步历史）。 */
    fun updateActiveText(spec: TextSpec, label: String, key: String, live: Boolean = true) {
        val l = activeElement() ?: return
        if (!canEditTextOn(l)) return
        if (live) {
            val now = SystemClock.uptimeMillis()
            val coalesce = key == lastTextKey && now - lastTextAt < 900
            if (!coalesce) {
                doc.historyRef.push(doc.snapshot(), label, key, System.currentTimeMillis())
                onHistoryChanged?.invoke()
            }
            lastTextKey = key; lastTextAt = now
            doc.edit(l.id) { it.copy(text = spec, textApplied = true) }
        }
        onStageInvalidate?.invoke()
    }

    fun applyText(spec: TextSpec) {
        val l = activeElement() ?: return
        if (!canEditTextOn(l)) { toast?.invoke("图片图层不能直接写字 · 请先新建文字图层"); return }
        if (spec.text.trim().isEmpty()) { toast?.invoke("请输入文字"); return }
        val clean = spec.copy(text = spec.text.trim())
        val before = doc.snapshot()
        doc.edit(l.id) { it.copy(text = clean, textApplied = true) }
        pushBefore(before, "应用文字")
        onStageInvalidate?.invoke()
        onDocChanged?.invoke()
        toast?.invoke("文字已应用 · 可继续拖动/缩放/旋转")
    }

    fun resetText(spec: TextSpec) {
        val l = activeElement() ?: return
        if (!canEditTextOn(l)) return
        updateActiveText(spec, "恢复默认文字样式", "text:reset", live = true)
        onStageInvalidate?.invoke()
        toast?.invoke("文字样式已恢复默认")
    }

    fun cancelText(): TextSpec? {
        val l = activeElement()
        val snap = textEntrySnap
        if (snap != null) {
            doc.restore(snap)
            textEntrySnap = null
            onHistoryChanged?.invoke()
            notifyUi()
        }
        toast?.invoke("已取消文字修改")
        return l?.let { defaultSpec(doc.byId(it.id)) }
    }

    fun endTextMode(keep: Boolean) {
        textEntrySnap = null
        if (keep) {
            onDocChanged?.invoke()
        }
    }

    // ---------------------------------------------------------------- 去黑 / 位图资产

    override fun photoBitmap(): Bitmap? {
        val base = model.photoBitmap ?: return null
        val p = doc.retouch
        if (p.isIdentity) return base
        // 美颜目标是导入图片图层时，背景照片不动，美颜结果由 bitmapFor(该图层) 提供
        if (beautyLayer() != null) return base
        val cached = retouchBmp
        if (cached != null && retouchFor == p) return cached
        return base
    }

    /** 未经美颜的原始照片（「按住看原图」对比用）。 */
    fun rawPhotoBitmap(): Bitmap? = model.photoBitmap

    override fun bitmapFor(layer: Layer): Bitmap? {
        val base = bitmaps[layer.id] ?: return null
        val p = doc.retouch
        if (!p.isIdentity && layer.kind == LayerKind.IMAGE && beautyLayer()?.id == layer.id) {
            val cached = retouchBmp
            if (cached != null && retouchFor == p) return cached
        }
        if (layer.id in blackOn) {
            return blackCache.getOrPut(layer.id) { removeBlack(base) }
        }
        return base
    }

    fun hasBitmap(l: Layer?): Boolean = l != null && bitmaps.containsKey(l.id)

    fun isBlackOn(id: String): Boolean = id in blackOn

    /** 效果 / 我的：遮挡蒙版开关（画布合成演示状态）。 */
    fun setOcclusion(on: Boolean) {
        if (occlOn == on) return
        occlOn = on
        onStageInvalidate?.invoke()
        toast?.invoke(if (on) "遮挡已开启 · 被前景挡住的贴花不画" else "遮挡已关闭")
    }

    /** 效果 / 我的：深度预览开关（仅影响预览灰度，导出仍为正常照片）。 */
    fun setDepthPreview(on: Boolean) {
        if (depthPreviewOn == on) return
        depthPreviewOn = on
        onStageInvalidate?.invoke()
        toast?.invoke(if (on) "深度预览已开启 · 仅预览，导出仍为正常照片" else "深度预览已关闭")
    }

    /** 效果 / 我的：贴图去黑（对当前图片元素生效）。 */
    fun setBlackRemoval(on: Boolean) {
        val l = activeElement()
        if (l == null || !bitmaps.containsKey(l.id)) {
            toast?.invoke("去黑默认已${if (on) "开启" else "关闭"} · 选中图片图层后生效")
            return
        }
        if ((l.id in blackOn) == on) return
        toggleBlackRemoval()
    }

    fun toggleBlackRemoval() {
        val l = activeElement() ?: run { toast?.invoke("先选中一个图片图层"); return }
        if (!bitmaps.containsKey(l.id)) {
            toast?.invoke("当前图层没有可去黑的图片（透明 PNG 不受影响）")
            return
        }
        val before = doc.snapshot()
        val now = if (l.id in blackOn) { blackOn.remove(l.id); false } else { blackOn.add(l.id); true }
        pushBefore(before, if (now) "贴图去黑" else "恢复原贴图")
        notifyUi()
        toast?.invoke(if (now) "已去掉黑色背景 · 再点「去黑」可恢复" else "已恢复原贴图")
    }

    private fun removeBlack(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val px = IntArray(w * h)
        out.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            val r = (c ushr 16) and 0xFF; val g = (c ushr 8) and 0xFF; val b = c and 0xFF
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            if (mx <= 38 && (mx - mn) <= 14) px[i] = c and 0x00FFFFFF
        }
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    // ---------------------------------------------------------------- 添加图片（相册多选，最多 5 张）

    fun addImagesAsync(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val remain = DecalDoc.Prefs.IMAGE_LIMIT - doc.imageCount()
        if (remain <= 0) { toast?.invoke("最多 ${DecalDoc.Prefs.IMAGE_LIMIT} 张图片 · 先删除已有图片"); return }
        val over = uris.size > remain
        val take = uris.take(remain)
        Thread {
            val loaded = ArrayList<LoadedImage>()
            for (uri in take) {
                try {
                    val decoded = decodeLayerBitmap(uri) ?: continue
                    loaded.add(decoded)
                } catch (e: Exception) {
                    android.util.Log.w("Decal", "layer img decode failed $uri", e)
                }
            }
            main.post {
                if (loaded.isEmpty()) { toast?.invoke("图片读取失败 · 请换一张试试"); return@post }
                addLoadedImages(loaded)
                if (over) toast?.invoke("最多 ${DecalDoc.Prefs.IMAGE_LIMIT} 张图片 · 已添加前 ${loaded.size} 张")
                else toast?.invoke("已添加 ${loaded.size} 张图片 · 位于最上层")
            }
        }.start()
    }

    private fun decodeLayerBitmap(uri: Uri): LoadedImage? {
        val src = ImageDecoder.createSource(app.contentResolver, uri)
        val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val w = info.size.width; val h = info.size.height
            val mx = max(w, h)
            if (mx > 4096) {
                val s = 4096f / mx
                decoder.setTargetSize(max(1, (w * s).roundToInt()), max(1, (h * s).roundToInt()))
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val display = runCatching {
            app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        val raw = display ?: uri.lastPathSegment ?: "图片"
        val name0 = raw.substringAfterLast('/').substringAfterLast(':').substringBeforeLast('.').trim()
        val name = if (name0.isEmpty() || name0.all { it.isDigit() }) "图片" else name0
        return LoadedImage(name, bmp.width, bmp.height, bmp)
    }

    fun addLoadedImages(loaded: List<LoadedImage>) {
        if (loaded.isEmpty()) return
        val before = doc.snapshot()
        val ids = ArrayList<String>()
        // 全部居中画布（和 PS 一样贴在画布正中间，不再错位排布）
        val cx = 0.5
        val cy = 0.5
        // 逆序加入：每张都置顶 → 第一张最终在最上层
        for (i in loaded.indices.reversed()) {
            val it = loaded[i]
            val id = doc.addElement(
                LayerKind.IMAGE, uniqueName(it.name), imgW = it.w, imgH = it.h, src = "mem://${it.name}",
                photoW = projectW.toDouble(), photoH = projectH.toDouble(), cx = cx, cy = cy, hu = 0.30, rot = 0.0,
            )
            bitmaps[id] = it.bmp
            ids.add(id)
        }
        if (ids.isNotEmpty()) {
            doc.activeId = ids.first()
            doc.selected = true
        }
        pushBefore(before, "添加 ${loaded.size} 张图片")
        // 新导入的图片成为美颜目标：后台先做一次人像分析，打开美颜面板时即可用
        ids.firstOrNull()?.let { id -> doc.byId(id)?.let { ensureLayerBeauty(it) } }
        notifyUi()
    }

    /** 美颜目标切换（选中了另一张图片图层 / 图层变化）：丢弃旧预览缓存，按需重算。 */
    fun onBeautyTargetChanged() {
        retouchToken++
        retouchPending = false
        retouchBmp = null
        retouchFor = RetouchParams.NONE
        // 被删图层的位图不再被引用时，清掉人像分析缓存释放内存
        val c = layerBeautyCache
        if (c != null && bitmaps.values.none { it === c.first }) {
            layerBeautyCache = null
            hasLayerBeauty = false
        }
        surfaceLuts.keys.removeAll { doc.byId(it) == null }
        surfaceRects.keys.removeAll { doc.byId(it) == null }
        surfaceOccs.keys.removeAll { doc.byId(it) == null }
        surfaceShades.keys.removeAll { doc.byId(it) == null }
        photoQuads.keys.removeAll { doc.byId(it) == null }
        shadeSrcByLayer.keys.removeAll { doc.byId(it) == null }
        val layer = beautyLayer()
        if (layer != null) ensureLayerBeauty(layer)
        if (!doc.retouch.isIdentity) scheduleRetouch()
    }

    // ---------------------------------------------------------------- 画布布局 / 缩放 / 平移

    private fun padPx(): Double = 8.0 * density

    fun onStageSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        stageW = w.toDouble(); stageH = h.toDouble()
        clampPan()
        onStageInvalidate?.invoke()
    }

    fun canvasRect(): RectF {
        if (stageW <= 1 || stageH <= 1) return RectF(0f, 0f, 0f, 0f)
        val l = CanvasLayout.fit(projectW, projectH, stageW, stageH, zoom, padPx())
        val x = (l.ox + panX).toFloat()
        val y = (l.oy + panY).toFloat()
        return RectF(x, y, x + l.cw.toFloat(), y + l.ch.toFloat())
    }

    fun canvasScale(): Float {
        val r = canvasRect()
        return if (projectW > 0) r.width() / projectW else 1f
    }

    /** 文档像素坐标 → 舞台像素坐标。 */
    fun docToStage(x: Double, y: Double): Pt {
        val r = canvasRect()
        val sx = if (projectW > 0) r.width() / projectW else 1f
        val sy = if (projectH > 0) r.height() / projectH else 1f
        return Pt(r.left + x * sx, r.top + y * sy)
    }

    fun stageToDoc(x: Double, y: Double): Pt {
        val r = canvasRect()
        val sx = if (projectW > 0) r.width() / projectW else 1f
        val sy = if (projectH > 0) r.height() / projectH else 1f
        return Pt((x - r.left) / sx, (y - r.top) / sy)
    }

    fun quadToStage(q: List<Pt>): List<Pt> = q.map { docToStage(it.x, it.y) }

    private fun baseLayout(zoomV: Double = zoom) = CanvasLayout.fit(projectW, projectH, stageW, stageH, zoomV, padPx())

    private fun clampPan() {
        if (stageW <= 1 || stageH <= 1) return
        val l = baseLayout()
        val availW = (stageW - 2 * padPx()).coerceAtLeast(1.0)
        val availH = (stageH - 2 * padPx()).coerceAtLeast(1.0)
        val maxX = ((l.cw - availW) / 2.0).coerceAtLeast(0.0)
        val maxY = ((l.ch - availH) / 2.0).coerceAtLeast(0.0)
        val extraUp = if (sheetCover > 0) min(l.ch * 0.38, sheetCover * 0.55) else 0.0
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-(maxY + extraUp), maxY)
    }

    fun setZoom(z0: Double) {
        val z = (Math.round(z0 * 100.0) / 100.0).coerceIn(0.25, 4.0)
        if (z == zoom) return
        zoom = z
        if (z <= 1.0001) { panX = 0.0; panY = 0.0 }
        clampPan()
        onZoomChanged?.invoke()
        onStageInvalidate?.invoke()
    }

    fun zoomStep(delta: Double) { setZoom(zoom + delta) }
    fun resetZoom() { setZoom(1.0); panX = 0.0; panY = 0.0; onStageInvalidate?.invoke() }

    fun panBy(dx: Double, dy: Double): Boolean {
        val ox = panX; val oy = panY
        panX += dx; panY += dy; clampPan()
        if (panX != ox || panY != oy) { onStageInvalidate?.invoke(); return true }
        return false
    }

    /** 工具弹窗浮层高度（像素）：允许画布上移把选中元素让出来；关闭时归零。 */
    fun setSheetCover(px: Double) {
        sheetCover = px.coerceAtLeast(0.0)
        if (sheetCover <= 0.0) {
            // 关闭弹窗后回正（保留缩放，平移归中）
            panX = 0.0; panY = 0.0
        } else {
            ensureActiveVisible()
        }
        clampPan()
        onStageInvalidate?.invoke()
    }

    fun activeBoundsStage(): RectF? {
        val l = activeElement() ?: return null
        if (!isVisibleEffective(l) || l.quad.size != 4) return null
        val pts = quadToStage(l.quad)
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (p in pts) { minX = min(minX, p.x.toFloat()); maxX = max(maxX, p.x.toFloat()); minY = min(minY, p.y.toFloat()); maxY = max(maxY, p.y.toFloat()) }
        return RectF(minX, minY, maxX, maxY)
    }

    /** 若选中元素被底部浮层压住，只平移画布把它让到浮层上方可见区。 */
    fun ensureActiveVisible() {
        if (sheetCover <= 0 || stageW <= 1) return
        val b = activeBoundsStage() ?: return
        val freeBottom = stageH - sheetCover - 10.0 * density
        val pad = 28.0 * density
        val minY = b.top - pad; val maxY = b.bottom + 18.0 * density
        var delta = 0.0
        if (maxY > freeBottom) delta = maxY - freeBottom
        else if (minY < 6.0 * density) delta = minY - 6.0 * density
        if (kotlin.math.abs(delta) >= 1.0) {
            panY -= delta
            clampPan()
            onStageInvalidate?.invoke()
        }
    }

    // ---------------------------------------------------------------- 人像美颜 / 五官

    @Volatile private var retouchBmp: Bitmap? = null
    @Volatile private var retouchFor: RetouchParams = RetouchParams.NONE
    @Volatile private var retouchBusy = false
    @Volatile private var retouchPending = false
    @Volatile private var retouchToken = 0
    /** 最近一次预览美颜耗时（ms，探针/日志用）。 */
    var retouchMs: Long = -1L
        private set

    private var retouchBefore: DocSnap? = null
    private var retouchPushed = false
    private var retouchLabel = ""
    private var retouchKey: String? = null

    // ---- 美颜目标：优先当前导入的图片图层，否则背景照片 ----

    /** 作为美颜目标的图片图层：当前选中的是图片图层就用它，否则用最顶层的第一个图片图层。 */
    fun beautyLayer(): Layer? {
        val l = activeElement()
        if (l != null && l.kind == LayerKind.IMAGE && bitmaps.containsKey(l.id)) return l
        return doc.visibleElements().firstOrNull { it.kind == LayerKind.IMAGE && bitmaps.containsKey(it.id) }
    }

    /** 美颜数据源：图层位图或背景照片（决定人脸/皮肤/唇部掩码取自哪张图）。 */
    private fun beautySourceBitmap(): Bitmap? = beautyLayer()?.let { bitmaps[it.id] } ?: model.photoBitmap

    /** 图层人像分析缓存（同一张位图实例只算一次；换图自动失效）。 */
    @Volatile private var layerBeautyCache: Pair<Bitmap, DecalModel.BeautyAnalysis>? = null
    @Volatile private var layerBeautyTarget: Bitmap? = null
    @Volatile private var layerBeautyLoading = false
    @Volatile private var hasLayerBeauty = false
    @Volatile private var layerBeautyVersion = 0

    /** 当前美颜目标是否已具备人像数据（皮肤掩码 / 唇掩码 / 五官点任一即可）。 */
    fun hasFace(): Boolean {
        val layer = beautyLayer()
        if (layer != null) {
            val c = layerBeautyCache
            if (c != null && c.first === bitmaps[layer.id]) {
                return c.second.skin != null || c.second.lip != null || c.second.facePts != null
            }
            // 缓存还没好：返回该位图最近一次的分析结果（避免每次都重新排后台任务）
            return layerBeautyTarget === bitmaps[layer.id] && hasLayerBeauty
        }
        return model.skinMask != null || model.lipMask != null || model.beautyFacePts() != null
    }

    /** 判断能否用美颜；数据还在后台计算时提示稍候而不是直接拒绝。 */
    private fun canRetouch(): Boolean {
        if (hasFace()) return true
        val layer = beautyLayer()
        if (layer != null) {
            if (layerBeautyLoading || layerBeautyTarget === bitmaps[layer.id]) {
                ensureBeautyAssetsForUi()
                toast?.invoke("正在识别人像，请稍候再试")
            }
        } else if (model.photoBitmap != null && !model.beautyAssetsReady) {
            ensureBeautyAssetsForUi()
            toast?.invoke("正在识别人像，请稍候再试")
        }
        return false
    }

    /** 打开美颜面板时：导入图片图层跑人像分析，否则补算背景照片掩码。 */
    fun ensureBeautyAssetsForUi() {
        val layer = beautyLayer()
        if (layer != null) {
            ensureLayerBeauty(layer)
            return
        }
        if (model.photoBitmap != null && !model.beautyAssetsReady) {
            model.ensureBeautyAssets { notifyUi() }
        }
    }

    /** 导入图片的人像分析（人脸关键点 → 皮肤/唇部掩码），后台跑一次并按位图缓存。 */
    fun ensureLayerBeauty(layer: Layer) {
        val bmp = bitmaps[layer.id] ?: return
        if (layerBeautyCache?.first === bmp) return
        synchronized(this) {
            if (layerBeautyCache?.first === bmp) return
            if (layerBeautyLoading && layerBeautyTarget === bmp) return
            layerBeautyLoading = true
            layerBeautyTarget = bmp
        }
        val version = ++layerBeautyVersion
        Thread {
            try {
                val a = model.analyzeLayerBeauty(bmp)
                synchronized(this) {
                    if (layerBeautyTarget === bmp && version == layerBeautyVersion) {
                        if (a != null) layerBeautyCache = bmp to a
                        hasLayerBeauty = layerBeautyCache?.first === bmp &&
                            (a?.skin != null || a?.lip != null || a?.facePts != null)
                    }
                }
                android.util.Log.i("Decal", "layer beauty ready=${a != null} face=${a?.facePts != null} skin=${a?.skin != null} lip=${a?.lip != null}")
            } catch (e: Exception) {
                android.util.Log.w("Decal", "layer beauty analyze failed", e)
            } finally {
                synchronized(this) { if (layerBeautyTarget === bmp) layerBeautyLoading = false }
                main.post { notifyUi() }
            }
        }.start()
    }

    /** 同步版（导出后台线程用）：保证目标图层的美颜掩码已算好。 */
    private fun ensureLayerBeautySync(layer: Layer, bmp: Bitmap): DecalModel.BeautyAnalysis? {
        layerBeautyCache?.let { if (it.first === bmp) return it.second }
        synchronized(this) {
            layerBeautyCache?.let { if (it.first === bmp) return it.second }
            val a = model.analyzeLayerBeauty(bmp) ?: return null
            layerBeautyTarget = bmp
            layerBeautyCache = bmp to a
            hasLayerBeauty = a.skin != null || a.lip != null || a.facePts != null
            return a
        }
    }

    private fun retouchName(which: String): String = when (which) {
        "smooth" -> "磨皮"; "whiten" -> "美白"; "even" -> "匀肤"
        "faceSlim" -> "瘦脸"; "eyeSize" -> "大眼"; "noseSlim" -> "瘦鼻"
        "lipFull" -> "丰唇"; "browLift" -> "提眉"
        "skinToneStrength" -> "换肤色"; "lipColorStrength" -> "换唇色"; else -> "美颜"
    }

    /** 滑杆按下：记连续修改起点（与 beginContinuous 同机制：同 key 900ms 内合并为一步历史）。 */
    fun beginRetouch(label: String, key: String) {
        retouchBefore = doc.snapshot()
        retouchPushed = false
        retouchLabel = label
        retouchKey = key
    }

    /** 改单个美颜参数（0..1）。连续滑杆走 beginRetouch → 本方法 → endRetouch。 */
    fun setRetouchParam(which: String, v: Float): Boolean {
        val old = doc.retouch
        val neu = old.with(which, v)
        if (neu == old) return false
        if (neu.value(which) > 0f && (which == "skinToneStrength" && old.skinTone == 0 || which == "lipColorStrength" && old.lipColor == 0)) {
            toast?.invoke("先选${if (which == "skinToneStrength") "肤色" else "唇色"}再调强度")
            return false
        }
        if (!canRetouch() && neu.value(which) > 0f) {
            if (old.value(which) == 0f) toast?.invoke("未识别到人像 · ${retouchName(which)}需要人像照片")
            return false
        }
        val before = retouchBefore
        if (before != null) {
            val snap = if (!retouchPushed) before else doc.snapshot()
            doc.historyRef.push(snap, retouchLabel, retouchKey, System.currentTimeMillis())
            retouchPushed = true
        } else {
            doc.historyRef.push(doc.snapshot(), "美颜「${retouchName(which)}」", null, System.currentTimeMillis())
        }
        doc.retouch = neu
        onHistoryChanged?.invoke()
        scheduleRetouch()
        return true
    }

    fun endRetouch() {
        retouchBefore = null; retouchPushed = false
        onHistoryChanged?.invoke()
        scheduleRetouch()
    }

    /** 选肤色预设（value=预设 id，0=原肤）或纯色唇色（value=ARGB，0=原唇）；记一步历史。 */
    fun setRetouchColor(which: String, value: Int): Boolean {
        val old = doc.retouch
        val neu = when (which) {
            "skinTone" -> old.withSkinTone(value)
            "lipColor" -> old.withLipColor(value)
            else -> return false
        }
        if (neu == old) return false
        if (neu.hasColor && !canRetouch()) {
            toast?.invoke("未识别到人像 · ${if (which == "skinTone") "换肤色" else "换唇色"}需要人像照片")
            return false
        }
        val before = doc.snapshot()
        doc.retouch = neu
        pushBefore(before, "美颜「${if (which == "skinTone") "换肤色" else "换唇色"}」")
        scheduleRetouch()
        return true
    }

    /** 套用预设（自然 / 精致 / 原生）或一键还原原图；整次操作记一步历史。
     *  非还原预设保留已选的肤色与唇色，方便在换色基础上继续套磨皮/五官预设。 */
    fun applyRetouchPreset(p: RetouchParams, label: String) {
        val base = p.clamped()
        val np = if (base.isIdentity) base else base.copy(
            skinTone = doc.retouch.skinTone,
            skinToneStrength = doc.retouch.skinToneStrength,
            lipColor = doc.retouch.lipColor,
            lipColorStrength = doc.retouch.lipColorStrength,
        )
        if (!np.isIdentity && !canRetouch()) {
            toast?.invoke("未识别到人像 · 美颜需要人像照片")
            return
        }
        if (doc.retouch == np) return
        val before = doc.snapshot()
        doc.retouch = np
        pushBefore(before, "美颜「$label」")
        scheduleRetouch()
        toast?.invoke(if (np.isIdentity) "已还原原图" else "已应用「$label」· 可继续微调滑杆")
    }

    /** 换图后丢弃旧的美颜缓存（旧图的结果不能贴到新图上），再按当前参数重算。 */
    fun onPhotoChanged() {
        retouchToken++
        retouchPending = false
        retouchBmp = null
        retouchFor = RetouchParams.NONE
        scheduleRetouch()
        notifyUi()
    }

    /**
     * 按当前参数异步重算美颜预览（节流：计算中只标记 pending，结束后用最新参数再算一次）。
     * 参数归零时立刻清缓存回到原图；原图与模型输出都不修改。
     */
    fun scheduleRetouch() {
        val p = doc.retouch
        if (p.isIdentity) {
            retouchToken++
            retouchPending = false
            retouchBmp = null
            retouchFor = RetouchParams.NONE
            refreshStage()
            return
        }
        val layer = beautyLayer()
        if (layer != null) {
            val lbmp = bitmaps[layer.id] ?: return
            if (layerBeautyCache?.first !== lbmp) {
                ensureLayerBeauty(layer)
                return
            }
        } else {
            if (model.photoBitmap == null) return
            if (!model.beautyAssetsReady) {
                model.ensureBeautyAssets { scheduleRetouch() }
                return
            }
        }
        retouchToken++
        retouchPending = true
        if (retouchBusy) return
        retouchBusy = true
        Thread {
            try {
                while (retouchPending) {
                    retouchPending = false
                    val token = retouchToken
                    val params = doc.retouch
                    if (params.isIdentity) { retouchBmp = null; retouchFor = RetouchParams.NONE; continue }
                    // 美颜数据源：导入的图片图层优先，否则背景照片
                    val lyr = beautyLayer()
                    val lb = lyr?.let { bitmaps[it.id] }
                    val base: Bitmap
                    val skin: SkinMask?
                    val lip: LipMask?
                    val pts: FloatArray?
                    if (lb != null) {
                        val a = ensureLayerBeautySync(lyr!!, lb)
                        base = lb; skin = a?.skin; lip = a?.lip; pts = a?.facePts
                    } else {
                        val pb = model.photoBitmap ?: break
                        base = pb; skin = model.skinMask; lip = model.lipMask; pts = model.beautyFacePts()
                    }
                    val t0 = SystemClock.uptimeMillis()
                    val out = try {
                        RetouchEngine.apply(base, skin, pts, lip, params, RetouchEngine.PREVIEW_MAX_SIDE)
                    } catch (e: Exception) {
                        android.util.Log.w("Decal", "retouch failed", e)
                        null
                    }
                    if (token == retouchToken) {
                        retouchBmp = out
                        retouchFor = params
                        retouchMs = SystemClock.uptimeMillis() - t0
                        android.util.Log.i("Decal", "retouch ${retouchMs}ms target=${if (lyr != null) "layer:${lyr.name}" else "photo"} face=${hasFace()} -> ${if (out == null) "null" else "${out.width}x${out.height}"}")
                        main.post {
                            refreshStage()
                            onDocChanged?.invoke()
                        }
                    } else {
                        retouchPending = true
                    }
                }
            } finally {
                retouchBusy = false
                if (retouchPending) main.post { scheduleRetouch() }
            }
        }.start()
    }

    // ---------------------------------------------------------------- 原图对比

    fun setComparing(on: Boolean) {
        if (comparing == on) return
        comparing = on
        onStageInvalidate?.invoke()
    }

    // ---------------------------------------------------------------- 导出

    /** Pro 权益是否生效（仅以登录后从云端同步到的权益缓存为准；到期自动失效）。 */
    fun isProActive(now: Long = System.currentTimeMillis()): Boolean {
        val p = prefs
        return p.pro && (p.proLifetime || p.proExpiresAt > now)
    }

    fun exportDimensions(): Pair<Int, Int> {
        val requested = prefs.exportRes
        val cap = if (isProActive()) requested else minOf(requested, FREE_EXPORT_CAP)
        val longSide = max(projectW, projectH)
        val s = min(1.0, cap.toDouble() / longSide)
        return max(1, (projectW * s).roundToInt()) to max(1, (projectH * s).roundToInt())
    }

    /** 合成并保存到相册 Pictures/XiuGeXiaoTu（JPEG 95% 或 PNG）。 */
    fun exportToGallery(cb: (Boolean, String) -> Unit) {
        val (w, h) = exportDimensions()
        val png = prefs.exportPng
        val bg = doc.bg
        val layersSnap = doc.layers
        val dir = File(app.filesDir, "export_tmp").apply { mkdirs() }
        val tmp = File(dir, "export_${System.currentTimeMillis()}.${if (png) "png" else "jpg"}")
        Thread {
            try {
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                DocRenderer.drawExportBackdrop(c, w, h, bg, this, opaque = !png)
                // 导出用全分辨率重算美颜（预览缓存只有 1280 长边，不能直接放大用）
                val expAssets = object : LayerAssets {
                    private var exportRetouch: Bitmap? = null
                    private var exportRetouchFor: String? = null

                    override fun photoBitmap(): Bitmap? {
                        val base = model.photoBitmap ?: return null
                        val p = doc.retouch
                        if (p.isIdentity) return base
                        if (beautyLayer() != null) return base
                        model.ensureBeautyAssetsSync()
                        return try {
                            RetouchEngine.apply(base, model.skinMask, model.beautyFacePts(), model.lipMask, p, maxOf(w, h))
                        } catch (e: Exception) {
                            android.util.Log.w("Decal", "export retouch failed", e)
                            base
                        }
                    }

                    override fun bitmapFor(layer: Layer): Bitmap? {
                        val base = bitmaps[layer.id] ?: return null
                        val p = doc.retouch
                        // 美颜目标落在导入图片图层上：导出用全分辨率重算，与预览同参数
                        if (!p.isIdentity && layer.kind == LayerKind.IMAGE && beautyLayer()?.id == layer.id) {
                            exportRetouch?.let { if (exportRetouchFor == layer.id) return it }
                            val a = ensureLayerBeautySync(layer, base)
                            val out = try {
                                RetouchEngine.apply(base, a?.skin, a?.facePts, a?.lip, p, maxOf(w, h))
                            } catch (e: Exception) {
                                android.util.Log.w("Decal", "export layer retouch failed", e)
                                base
                            }
                            exportRetouch = out
                            exportRetouchFor = layer.id
                            return out
                        }
                        return this@EditorController.bitmapFor(layer)
                    }

                    override fun surfaceLut(layer: Layer): SurfaceLut? = this@EditorController.surfaceLut(layer)
                    override fun surfaceRect(layer: Layer): FloatArray? = this@EditorController.surfaceRect(layer)
                    override fun surfaceOcc(layer: Layer): Bitmap? = this@EditorController.surfaceOcc(layer)
                    override fun surfaceShade(layer: Layer): Pair<Bitmap, Bitmap>? = this@EditorController.surfaceShade(layer)
                }
                DocRenderer.drawDoc(c, doc, projectW, projectH, RectF(0f, 0f, w.toFloat(), h.toFloat()), expAssets, preview = false)
                val saved = try {
                    java.io.FileOutputStream(tmp).use { out ->
                        if (png) bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                        else bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    }
                    tmp
                } catch (e: Exception) { null }
                if (saved != null && saved.length() > 0) {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, "xiuge_${System.currentTimeMillis()}.${if (png) "png" else "jpg"}")
                        put(MediaStore.Images.Media.MIME_TYPE, if (png) "image/png" else "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/XiuGeXiaoTu")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val resolver = app.contentResolver
                    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        resolver.openOutputStream(uri)?.use { out -> saved.inputStream().use { it.copyTo(out) } }
                        values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                    }
                    saved.delete()
                }
                bmp.recycle()
                val fmt = if (png) "PNG" else "JPEG 95%"
                main.post { cb(true, "已导出 $w × $h px · $fmt · 保存到相册") }
            } catch (e: Exception) {
                android.util.Log.w("Decal", "export failed", e)
                main.post { cb(false, "导出失败：${e.message ?: e.javaClass.simpleName}") }
            }
        }.start()
    }

    // ---------------------------------------------------------------- 辅助通知

    fun notifyUi() {
        onStageInvalidate?.invoke()
        onDocChanged?.invoke()
    }

    fun refreshStage() {
        onStageInvalidate?.invoke()
    }

    val densityF: Float get() = density

    /** 屏幕坐标命中测试用：返回触点所在最上层可见元素（无则 null）。 */
    fun hitElementAt(stageX: Double, stageY: Double): Layer? {
        val dp = stageToDoc(stageX, stageY)
        for (l in doc.visibleElements()) {
            if (l.quad.size == 4 && DocGeo.inQuad(dp, l.quad)) return l
        }
        return null
    }

    /** 选中元素屏幕移动/角点拖动所需：屏幕像素 → 文档像素的换算因子。 */
    fun docPerPixel(): Double {
        val r = canvasRect()
        return if (r.width() > 0) projectW / r.width().toDouble() else 1.0
    }

    fun boundsProject() = Pair(projectW.toDouble(), projectH.toDouble())
}
