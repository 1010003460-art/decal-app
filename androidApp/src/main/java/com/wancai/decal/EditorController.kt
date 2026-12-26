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

    // 位图资产（图层 id → 位图；撤销恢复仍保留本次会话位图）
    private val bitmaps = HashMap<String, Bitmap>()
    private val blackCache = HashMap<String, Bitmap>()
    private val blackOn = HashSet<String>()
    private val grayCache = HashMap<Bitmap, Bitmap>()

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
        depthPreviewOn = false
        grayCache.clear()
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
        depthPreviewOn = false
        grayCache.clear()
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
            x.copy(hu = 0.30, rot = 0.0, shade = 0.20, contact = 0.0,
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
        val shade = if (which == "shade") 0.20 else l.shade
        val contact = if (which == "contact") 0.0 else l.contact
        doc.edit(l.id) { x ->
            x.copy(hu = hu, rot = rot, shade = shade, contact = contact,
                quad = DocGeo.buildQuad(x.cx, x.cy, hu, rot, x.bw, x.bh, projectW.toDouble(), projectH.toDouble(), x.skew))
        }
        pushBefore(before, "恢复默认「${adjName(which)}」")
        onTransformLive?.invoke()
        notifyUi()
        val defText = when (which) {
            "hu" -> "100%"; "rot" -> "0°"; "shade" -> "20%"; else -> "0%"
        }
        toast?.invoke("已恢复默认 $defText")
    }

    private fun adjName(which: String): String = when (which) {
        "hu" -> "大小"; "rot" -> "旋转"; "shade" -> "表面融合"; else -> "接触阴影"
    }

    fun setActiveBlend(i: Int) {
        val l = activeElement()
        if (l == null) { toast?.invoke("先选中一个图层，再设置混合模式"); return }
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
        gestureActive = true
        synchronized(sceneFitCache) { sceneFitCache.clear() }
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
        gestureActive = false
        synchronized(sceneFitCache) { sceneFitCache.clear() }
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

    // ---- 场景场：底图识别一次，任何元素自由拖动时按当前 quad 实时重算贴合 ----
    @Volatile private var sceneField: SceneField? = null
    @Volatile private var sceneFor: Bitmap? = null
    @Volatile private var sceneLoading = false
    @Volatile private var gestureActive = false
    private val sceneFitCache = HashMap<String, SceneField.Fit>()

    override fun surfaceLut(layer: Layer): SurfaceLut? = sceneFitFor(layer)?.lut
    override fun surfaceRect(layer: Layer): FloatArray? = null
    override fun surfaceOcc(layer: Layer): Bitmap? = sceneFitFor(layer)?.occ
    override fun surfaceModulate(layer: Layer): Bitmap? = sceneFitFor(layer)?.mod
    /** 柔化贴花深色描边：默认开，效果面板「柔化描边」可关。 */
    var softOutlineOn: Boolean = true
        private set
    override fun softOutline(layer: Layer): Boolean = softOutlineOn
    fun setSoftOutline(on: Boolean) {
        softOutlineOn = on
        onStageInvalidate?.invoke()
    }
    override fun surfaceHighlight(layer: Layer): Bitmap? = sceneFitFor(layer)?.light
    /** 遮挡裁切：默认开（按衣物/皮肤掩码与折边裁掉贴花溢出部分）；关掉则贴花完整盖过衣领/物体边缘。 */
    var occClipOn: Boolean = true
        private set
    fun setOccClip(on: Boolean) {
        if (occClipOn == on) return
        occClipOn = on
        synchronized(sceneFitCache) { sceneFitCache.clear() }
        onStageInvalidate?.invoke()
        toast?.invoke(if (on) "遮挡已开 · 贴花按衣物/皮肤轮廓与折边裁切" else "遮挡已关 · 贴花完整盖过衣领")
    }

    /** 底图场景识别（后台一次），完成后重绘画布；换底图才重算。 */
    fun ensureSceneField(force: Boolean = false) {
        val base = baseImageLayer() ?: return
        val bmp = bitmaps[base.id] ?: return
        if (sceneLoading) return
        if (!force && sceneFor === bmp) return
        sceneLoading = true
        sceneField = null
        Thread {
            val sf = try { model.analyzeScene(bmp) } catch (e: Exception) {
                android.util.Log.w("Decal", "scene analyze failed", e); null
            }
            sceneField = sf
            sceneFor = bmp
            sceneLoading = false
            synchronized(sceneFitCache) { sceneFitCache.clear() }
            if (sf != null) main.post {
                onStageInvalidate?.invoke()
                notifyUi()
                toast?.invoke(
                    if (hasFittableElement()) "场景已识别 · 直接拖动元素即可实时贴合"
                    else "底图「${base.name}」已识别 · 再导入一张贴图或新建文字即可贴合"
                )
            }
        }.start()
    }

    /** 文字始终走贴合（包括输入中），保证所见即所得。 */
    override fun isTextEditing(layer: Layer): Boolean = false

    /** 当前图层是否参与实时贴合（有场景场、且不是底图本身；图片和文字都可以）。 */
    fun isFittedLayer(l: Layer?): Boolean =
        l != null && sceneField != null &&
            (l.kind == LayerKind.IMAGE || l.kind == LayerKind.TEXT) &&
            l.id != baseImageLayer()?.id

    /**
     * 元素当前在画布里的四角 → 映射回底图像素四角 → 从场景场实时重算贴合。
     * 缓存按「当前 quad + 手势态」作键，拖动时 quad 一变就重算，绝不锁死在旧位置。
     */
    private fun sceneFitFor(l: Layer): SceneField.Fit? {
        val sf = sceneField ?: return null
        val base = baseImageLayer() ?: return null
        if (l.id == base.id || l.quad.size != 4 || base.quad.size != 4) return null
        if (sceneFor !== bitmaps[base.id]) return null
        val key = l.quad.joinToString("|") { "${it.x.roundToInt()},${it.y.roundToInt()}" } +
            "|" + gestureActive + "|" + l.shade + "|" + occClipOn
        synchronized(sceneFitCache) {
            sceneFitCache[key]?.let { return it }
        }
        val baseH = Homography.solve(base.quad) ?: return null
        val inv = baseH.inverse ?: return null
        val photoQuad = l.quad.mapNotNull { p ->
            val uv = inv.map(p.x, p.y) ?: return@mapNotNull null
            Pt(uv.x * sf.photoW, uv.y * sf.photoH)
        }
        if (photoQuad.size != 4) return null
        val fit = sf.fit(photoQuad, gestureActive, l.shade.coerceIn(0.0, 1.0).toFloat(), occClipOn) ?: return null
        synchronized(sceneFitCache) {
            if (sceneFitCache.size > 6) sceneFitCache.clear()
            sceneFitCache[key] = fit
        }
        return fit
    }

    private fun visibleImageLayers(): List<Layer> =
        doc.renderOrder().filter { it.kind == LayerKind.IMAGE && isVisibleEffective(it) && bitmaps.containsKey(it.id) }

    /** 手动指定的底图 id（跨文件夹生效）；未指定时取最底层可见图片图层。 */
    private var baseLayerId: String? = null

    fun baseImageLayer(): Layer? {
        val pinned = baseLayerId?.let { doc.byId(it) }
        if (pinned != null && pinned.kind == LayerKind.IMAGE && isVisibleEffective(pinned) && bitmaps.containsKey(pinned.id)) {
            return pinned
        }
        return visibleImageLayers().firstOrNull()
    }

    /** 底图之上是否已有可贴合的元素（图片或文字）。 */
    private fun hasFittableElement(): Boolean {
        val baseId = baseImageLayer()?.id
        return doc.renderOrder().any {
            it.id != baseId && isVisibleEffective(it) &&
                (it.kind == LayerKind.IMAGE || it.kind == LayerKind.TEXT)
        }
    }

    /** 识别底图场景（深度/光影/衣物/缝隙/转角），完成后任意元素自由拖动即实时贴合。 */
    fun autoFitLayers() {
        val base = baseImageLayer()
        if (base == null) {
            toast?.invoke("先导入一张底图照片（最底层图片图层），再放贴图或文字")
            return
        }
        toast?.invoke("正在识别底图「${base.name}」的光影与凹凸… 首次约几秒")
        ensureSceneField(force = true)
    }

    /** 手动指定底图：记住底图图层 id（不移动层级、跨文件夹生效），并重跑场景识别。 */
    fun setBaseImage(id: String?) {
        val l = id?.let { doc.byId(it) }
        if (l == null || l.kind != LayerKind.IMAGE || !bitmaps.containsKey(l.id)) {
            toast?.invoke("先选中一张图片图层，再设为底图")
            return
        }
        if (!isVisibleEffective(l)) {
            toast?.invoke("「${l.name}」被隐藏了 · 先显示它再设为底图")
            return
        }
        if (baseImageLayer()?.id == l.id) {
            toast?.invoke("「${l.name}」已是底图 · 重新识别中")
            ensureSceneField(force = true)
            return
        }
        baseLayerId = l.id
        doc.activeId = l.id
        doc.selected = true
        synchronized(sceneFitCache) { sceneFitCache.clear() }
        notifyUi()
        toast?.invoke("已把「${l.name}」设为底图 · 文件夹内外都贴合，正在识别")
        ensureSceneField(force = true)
    }

    // ---------------------------------------------------------------- 文字

    /** 当前图层能否直接承载文字：图片层 / 文件夹不行（图片层的文字字段不参与绘制），需要新建文字图层。 */
    fun canEditTextOn(l: Layer?): Boolean = l != null && !l.isFolder && l.kind != LayerKind.IMAGE

    /** 新建一个独立的文字图层（居中，青色印刷字、无硬黑描边、框够大以跨过褶皱），设为当前选中并进入文字编辑。 */
    fun addTextLayer(): String? {
        val before = doc.snapshot()
        val spec = textPrintSpec("新文字")
        val id = doc.addElement(
            LayerKind.TEXT, uniqueName("文字"),
            text = spec,
            photoW = projectW.toDouble(), photoH = projectH.toDouble(),
            cx = 0.5, cy = 0.5, hu = 0.55, rot = 0.0,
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
        if (l?.kind == LayerKind.TEXT) return textPrintSpec(content)
        val plain = l?.kind == LayerKind.BADGE || l?.kind == LayerKind.SHAPE
        return TextSpec(
            text = content, fontSize = 100.0, bold = true,
            fillGradient = !plain, fillColor = if (plain) 0xFFFFFFFFL else 0xFFFFFFFFL, fillColor2 = 0xFFFFD166L, fillAngle = 90.0,
            strokeMode = if (l?.kind == LayerKind.TEXT) 1 else 0, strokeColor = 0xFF111827L, strokeColor2 = 0xFF31A8FFL,
            strokeAngle = 90.0, strokeWidth = 8.0,
        )
    }

    /** 贴合专用文字样式：中明度青色压印、无硬描边，光影/褶皱/布色渗透看得见；用户仍可任意改字改色。 */
    private fun textPrintSpec(content: String) = TextSpec(
        text = content, fontSize = 100.0, bold = true,
        fillGradient = false, fillColor = 0xFF00BED6L, fillColor2 = 0xFF00BED6L, fillAngle = 90.0,
        strokeMode = 0, strokeColor = 0xFF111827L, strokeColor2 = 0xFF31A8FFL,
        strokeAngle = 90.0, strokeWidth = 0.0,
    )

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
        val src = if (layer.id in blackOn) blackCache.getOrPut(layer.id) { removeBlack(base) } else base
        return if (depthPreviewOn) grayPreview(src) else src
    }

    /** 深度预览灰度：与背景预览同一套去饱和，仅用于预览缓存；导出走独立 assets 不受影响。 */
    private fun grayPreview(src: Bitmap): Bitmap {
        grayCache[src]?.let { return it }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val cm = android.graphics.ColorMatrix().apply { setSaturation(0.12f) }
        cm.postConcat(android.graphics.ColorMatrix().apply { setScale(1.06f, 1.06f, 1.06f, 1f) })
        val c = Canvas(out)
        c.drawBitmap(src, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = android.graphics.ColorMatrixColorFilter(cm)
        })
        grayCache[src] = out
        return out
    }

    fun hasBitmap(l: Layer?): Boolean = l != null && bitmaps.containsKey(l.id)

    fun isBlackOn(id: String): Boolean = id in blackOn

    /** 效果 / 我的：遮挡蒙版开关，接到场景贴合的真实轮廓/折边裁切上。 */
    fun setOcclusion(on: Boolean) {
        setOccClip(on)
    }

    /** 效果 / 我的：深度预览开关（仅影响预览灰度，导出仍为正常照片）。 */
    fun setDepthPreview(on: Boolean) {
        if (depthPreviewOn == on) return
        depthPreviewOn = on
        if (!on) grayCache.clear()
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
        // 有底图图层就后台识别场景场，避免只导入一张时点「识别场景」反复提示补图
        if (visibleImageLayers().isNotEmpty()) ensureSceneField()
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
        synchronized(sceneFitCache) { sceneFitCache.clear() }
        ensureSceneField()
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
                    override fun surfaceModulate(layer: Layer): Bitmap? = this@EditorController.surfaceModulate(layer)
                    override fun surfaceHighlight(layer: Layer): Bitmap? = this@EditorController.surfaceHighlight(layer)
                    override fun softOutline(layer: Layer): Boolean = this@EditorController.softOutline(layer)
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
