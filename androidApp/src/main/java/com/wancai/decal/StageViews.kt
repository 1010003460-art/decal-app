package com.wancai.decal

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.wancai.decal.shared.DocGeo
import com.wancai.decal.shared.Homography
import com.wancai.decal.shared.Layer
import com.wancai.decal.shared.Pt
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** 舞台画布：绘制背景 + 全部图层（与导出共用 DocRenderer）。 */
class LayerCanvasView(context: Context, private val ctrl: EditorController) : View(context) {
    private var lastW = 0; private var lastH = 0

    init { setWillNotDraw(false) }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastW = w; lastH = h
        ctrl.onStageSize(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width != lastW || height != lastH) { lastW = width; lastH = height; ctrl.onStageSize(width, height) }
        val rect = ctrl.canvasRect()
        if (rect.width() <= 1f || rect.height() <= 1f) return
        val d = resources.displayMetrics.density
        if (ctrl.comparing) {
            // 按住看原图：只显示照片（cover 填满画布），隐藏背景改动与所有元素
            canvas.drawColor(0xFF0A0C11.toInt())
            canvas.save(); canvas.clipRect(rect)
            val bmp = ctrl.rawPhotoBitmap()
            if (bmp != null) DocRenderer.drawPhotoCover(canvas, rect, bmp)
            else DocRenderer.drawSceneFallback(canvas, rect)
            canvas.restore()
            return
        }
        DocRenderer.drawPreviewBackdrop(
            canvas, rect, ctrl.doc.bg, ctrl,
            grayscale = ctrl.depthPreviewOn, grid = ctrl.prefs.grid, density = d,
        )
        DocRenderer.drawDoc(canvas, ctrl.doc, ctrl.projectW, ctrl.projectH, rect, ctrl, preview = true)
    }
}

/**
 * 交互叠加层：四角手柄 + 顶部旋转手柄 + 拖动本体/角点/旋转 + 点击空白取消选择。
 * 触点在元素本体上时先命中顶层可见元素，再开始拖动；改的是文档当前激活元素。
 */
class OverlayView(context: Context, private val ctrl: EditorController) : View(context) {

    private val density = resources.displayMetrics.density
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.6f * density; color = Color.argb(235, 95, 227, 247); strokeJoin = Paint.Join.ROUND
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.2f * density; color = 0x595FE3F7; pathEffect = DashPathEffect(floatArrayOf(2.4f * density, 3.2f * density), 0f)
    }
    private val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f * density; color = Color.WHITE }
    private val stemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.2f * density; color = 0xA65FE3F7.toInt(); pathEffect = DashPathEffect(floatArrayOf(3f * density, 3f * density), 0f)
    }
    private val rotIcon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.7f * density; color = Color.WHITE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    private var mode = 0            // 0 无 / 1 移动本体 / 2 角点 / 3 旋转 / 4 画布捏合 / 5 元素捏合 / 6 单指平移画布
    private var corner = -1
    private var downX = 0f; private var downY = 0f
    private var moved = false
    private var q0: List<Pt> = emptyList()
    private var cx0 = 0.0; private var cy0 = 0.0; private var rot0 = 0.0
    private var centerS = Pt(0.0, 0.0)
    private var ang0 = 0.0
    private var sign0 = 1
    private var downWasSelected = false
    private var downElementId: String? = null
    // 多指手势
    private var pinchDist0 = 1f
    private var pinchMidX = 0f; private var pinchMidY = 0f
    private var zoom0 = 1.0
    private var hu0 = 0.30
    private var scaleCenter = Pt(0.0, 0.0)
    private var pinchCommit = false
    private var lastPanX = 0f; private var lastPanY = 0f
    // 手动贴合（5×5 控制点拖拽 / 遮挡笔涂抹）
    private var warpIdx = -1
    private val cutPts = ArrayList<Pt>()

    init {
        isClickable = true
        setWillNotDraw(false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        ctrl.onStageSize(w, h)
    }

    private fun hitRadius(): Float = 18f * density
    private fun rotHitRadius(): Float = 20f * density
    private fun rotOffset(): Float = 32f * density

    private fun activeHandleQuad(): List<Pt>? {
        val l = ctrl.activeElement() ?: return null
        if (!ctrl.doc.selected || !ctrl.isVisibleEffective(l)) return null
        if (l.quad.size != 4) return null
        return ctrl.quadToStage(l.quad)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (ctrl.comparing) return true
                downX = event.x; downY = event.y; moved = false
                val qs = activeHandleQuad()
                if (qs != null) {
                    val rot = DocGeo.rotHandlePos(qs, rotOffset().toDouble())
                    if (hypot(event.x - rot.x, event.y - rot.y) <= rotHitRadius()) {
                        startRotate(event); return true
                    }
                    for (i in 0 until 4) {
                        if (hypot(event.x - qs[i].x, event.y - qs[i].y) <= hitRadius()) {
                            startCorner(i, event); return true
                        }
                    }
                }
                // 手动贴合：已自动贴合的图层显示 5×5 控制点；开遮挡笔时拖动=涂抹
                val al = ctrl.activeElement()
                if (al != null && ctrl.doc.selected && ctrl.isFittedLayer(al) && al.quad.size == 4) {
                    val hq = Homography.solve(al.quad)
                    val inv = hq?.inverse
                    if (hq != null && inv != null) {
                        if (ctrl.cutBrushOn) {
                            val dp = ctrl.stageToDoc(event.x.toDouble(), event.y.toDouble())
                            val lp = inv.map(dp)
                            if (lp != null && lp.x in -0.05..1.05 && lp.y in -0.05..1.05) {
                                cutPts.clear(); cutPts.add(lp)
                                ctrl.beginGesture(); mode = 8
                                ctrl.cutStroke(cutPts.toList(), true)
                                invalidate(); return true
                            }
                        } else {
                            val pts = ctrl.warpPointsOf(al)
                            for (i in pts.indices) {
                                val doc = hq.map(pts[i].x, pts[i].y) ?: continue
                                val sp = ctrl.docToStage(doc.x, doc.y)
                                if (hypot(event.x - sp.x.toFloat(), event.y - sp.y.toFloat()) <= 22f * density) {
                                    warpIdx = i; mode = 7
                                    ctrl.beginGesture()
                                    return true
                                }
                            }
                        }
                    }
                }
                // 命中顶层可见元素
                val hit = ctrl.hitElementAt(event.x.toDouble(), event.y.toDouble())
                if (hit != null) {
                    downWasSelected = ctrl.doc.selected && ctrl.doc.activeId == hit.id
                    downElementId = hit.id
                    if (ctrl.doc.activeId != hit.id) ctrl.activate(hit.id, true)
                    else if (!ctrl.doc.selected) ctrl.setSelected(true)
                    startMove(event)
                } else {
                    downWasSelected = false
                    downElementId = null
                    startCanvasPan(event)
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (ctrl.comparing || event.pointerCount < 2) return true
                if (mode != 0) { ctrl.endGesture(); mode = 0 }
                val l = ctrl.activeElement()
                val qs = activeHandleQuad()
                val p0 = Pt(event.getX(0).toDouble(), event.getY(0).toDouble())
                val p1 = Pt(event.getX(1).toDouble(), event.getY(1).toDouble())
                val onElement = l != null && qs != null && DocGeo.inQuad(p0, qs) && DocGeo.inQuad(p1, qs)
                pinchDist0 = twoFingerDist(event).coerceAtLeast(1f)
                val mid = twoFingerMid(event)
                pinchMidX = mid.x.toFloat(); pinchMidY = mid.y.toFloat()
                zoom0 = ctrl.zoom
                pinchCommit = false
                if (onElement) {
                    mode = 5
                    q0 = l.quad.map { Pt(it.x, it.y) }
                    hu0 = l.hu
                    scaleCenter = DocGeo.centroid(q0)
                    ctrl.beginGesture()
                } else {
                    mode = 4
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == 0) return true
                if (mode == 4 || mode == 5) {
                    if (event.pointerCount < 2) return true
                    val dist = twoFingerDist(event).coerceAtLeast(1f)
                    val mid = twoFingerMid(event)
                    if (mode == 4) {
                        ctrl.setZoom(zoom0 * (dist / pinchDist0))
                        ctrl.panBy(mid.x - pinchMidX, mid.y - pinchMidY)
                        pinchMidX = mid.x.toFloat(); pinchMidY = mid.y.toFloat()
                    } else {
                        val l = ctrl.activeElement() ?: return true
                        val scale = (dist / pinchDist0).toDouble().coerceIn(0.06 / hu0, 1.50 / hu0)
                        if (!pinchCommit && kotlin.math.abs(scale - 1.0) > 0.02) {
                            pinchCommit = true
                            ctrl.commitGesture("缩放「${l.name}」")
                        }
                        val nq = q0.map { p ->
                            Pt(scaleCenter.x + (p.x - scaleCenter.x) * scale, scaleCenter.y + (p.y - scaleCenter.y) * scale)
                        }
                        val nhu = (hu0 * scale).coerceIn(0.06, 1.50)
                        ctrl.liveEditActive { x -> x.copy(hu = nhu, quad = nq) }
                    }
                    invalidate()
                    return true
                }
                if (mode == 6) {
                    val dx = event.x - downX; val dy = event.y - downY
                    if (!moved && hypot(dx, dy) > 4f * density) moved = true
                    if (moved) {
                        ctrl.panBy((event.x - lastPanX).toDouble(), (event.y - lastPanY).toDouble())
                        lastPanX = event.x; lastPanY = event.y
                    }
                    invalidate()
                    return true
                }
                if (mode == 7) {
                    val al = ctrl.activeElement() ?: return true
                    val inv = Homography.solve(al.quad)?.inverse ?: return true
                    val dp = ctrl.stageToDoc(event.x.toDouble(), event.y.toDouble())
                    val unit = inv.map(dp) ?: return true
                    if (ctrl.moveWarpPoint(warpIdx, unit)) invalidate()
                    return true
                }
                if (mode == 8) {
                    val al = ctrl.activeElement() ?: return true
                    val inv = Homography.solve(al.quad)?.inverse ?: return true
                    val dp = ctrl.stageToDoc(event.x.toDouble(), event.y.toDouble())
                    val unit = inv.map(dp) ?: return true
                    val last = cutPts.lastOrNull()
                    if (last == null || hypot(unit.x - last.x, unit.y - last.y) > 0.006) {
                        cutPts.add(unit)
                        ctrl.cutStroke(cutPts.toList(), false)
                        invalidate()
                    }
                    return true
                }
                val dx = event.x - downX; val dy = event.y - downY
                if (!moved && hypot(dx, dy) > 3f * density) {
                    moved = true
                    val nm = ctrl.activeElement()?.name ?: "元素"
                    ctrl.commitGesture(when (mode) {
                        2 -> "调整「$nm」角点"
                        3 -> "旋转「$nm」"
                        else -> "移动「$nm」"
                    })
                }
                if (!moved) return true
                val l = ctrl.activeElement() ?: return true
                val W = ctrl.projectW.toDouble(); val H = ctrl.projectH.toDouble()
                when (mode) {
                    1 -> {
                        val k = ctrl.docPerPixel()
                        val ddx = dx * k; val ddy = dy * k
                        val c0 = DocGeo.centroid(q0)
                        val targetCx = (c0.x + ddx).coerceIn(W * 0.158, W * 0.842)
                        val targetCy = (c0.y + ddy).coerceIn(H * 0.112, H * 0.846)
                        val sx = targetCx - c0.x; val sy = targetCy - c0.y
                        ctrl.liveEditActive { x ->
                            x.copy(quad = q0.map { p -> Pt(p.x + sx, p.y + sy) }, cx = (cx0 * W + sx) / W, cy = (cy0 * H + sy) / H)
                        }
                    }
                    2 -> {
                        val dp = ctrl.stageToDoc(event.x.toDouble(), event.y.toDouble())
                        val px = dp.x.coerceIn(W * 0.025, W * 0.975)
                        val py = dp.y.coerceIn(H * 0.02, H * 0.98)
                        val cand = q0.mapIndexed { i, p -> if (i == corner) Pt(px, py) else p }
                        val area = signedArea(cand)
                        if (sign(area) == sign0 && kotlin.math.abs(area) > W * H * 0.00147) {
                            val (hu, rot0v) = DocGeo.estHuRot(cand, l.bw, l.bh, l.skew)
                            val cen = DocGeo.centroid(cand)
                            ctrl.liveEditActive { x ->
                                x.copy(quad = cand, hu = hu, rot = roundToIntSafe(rot0v).toDouble(), cx = cen.x / W, cy = cen.y / H)
                            }
                        }
                    }
                    3 -> {
                        val ang = atan2(event.y - centerS.y, event.x - centerS.x) - ang0
                        val cs = cos(ang); val sn = sin(ang)
                        val nq = q0.map { p ->
                            val x = p.x - centerS.x; val y = p.y - centerS.y
                            Pt(centerS.x + x * cs - y * sn, centerS.y + x * sn + y * cs)
                        }
                        val nr = roundToIntSafe(rot0 + Math.toDegrees(ang)).toDouble()
                        ctrl.liveEditActive { x -> x.copy(quad = nq, rot = nr) }
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (mode == 4 || mode == 5) {
                    finishPinch(mode)
                    mode = 0
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val m = mode; mode = 0; corner = -1
                when (m) {
                    4 -> Unit
                    5 -> finishPinch(m)
                    6 -> if (!moved) { ctrl.setSelected(false); ctrl.onStageEmptyTap?.invoke() }
                    7 -> { ctrl.endGesture(); ctrl.snapWarpPoint(warpIdx); warpIdx = -1 }
                    8 -> { ctrl.endGesture(); cutPts.clear() }
                    else -> {
                        val nm = ctrl.activeElement()?.name ?: "元素"
                        if (moved) {
                            ctrl.endGesture()
                            when (m) {
                                2 -> ctrl.toast?.invoke("已拖出透视 · 可继续微调角点")
                                3 -> ctrl.toast?.invoke("旋转已更新 · ${ctrl.activeElement()?.rot?.roundToInt() ?: 0}°")
                                else -> ctrl.toast?.invoke("「$nm」位置已更新")
                            }
                        } else {
                            ctrl.endGesture()
                            if (m == 1 && !downWasSelected && downElementId != null) ctrl.toast?.invoke("已选中「$nm」· 可拖四角变形，顶部圆点旋转")
                        }
                    }
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun twoFingerDist(e: MotionEvent): Float =
        hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))

    private fun twoFingerMid(e: MotionEvent): Pt =
        Pt(((e.getX(0) + e.getX(1)) / 2.0), ((e.getY(0) + e.getY(1)) / 2.0))

    private fun finishPinch(m: Int) {
        if (m != 5) return
        ctrl.endGesture()
        if (pinchCommit) {
            val pct = ((ctrl.activeElement()?.hu ?: 0.30) / 0.30 * 100).roundToInt()
            ctrl.toast?.invoke("元素大小 $pct%")
        }
    }

    private fun startCanvasPan(e: MotionEvent) {
        mode = 6
        lastPanX = e.x; lastPanY = e.y
    }

    private fun roundToIntSafe(v: Double): Int = v.roundToInt()
    private fun signedArea(q: List<Pt>): Double {
        var a = 0.0
        for (i in 0 until 4) {
            val p = q[i]; val n = q[(i + 1) % 4]
            a += p.x * n.y - n.x * p.y
        }
        return a / 2.0
    }
    private fun sign(v: Double): Int = if (v >= 0) 1 else -1

    private fun startMove(e: MotionEvent) {
        val l = ctrl.activeElement() ?: return
        mode = 1
        q0 = l.quad.map { Pt(it.x, it.y) }
        cx0 = l.cx; cy0 = l.cy
        ctrl.beginGesture()
    }

    private fun startCorner(i: Int, e: MotionEvent) {
        val l = ctrl.activeElement() ?: return
        mode = 2; corner = i
        q0 = l.quad.map { Pt(it.x, it.y) }
        sign0 = sign(signedArea(q0))
        ctrl.beginGesture()
    }

    private fun startRotate(e: MotionEvent) {
        val l = ctrl.activeElement() ?: return
        mode = 3
        q0 = l.quad.map { Pt(it.x, it.y) }
        rot0 = l.rot
        val qs = ctrl.quadToStage(l.quad)
        val c = DocGeo.centroid(qs)
        centerS = c
        ang0 = atan2(e.y - c.y, e.x - c.x)
        ctrl.beginGesture()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (ctrl.comparing) return
        val l = ctrl.activeElement() ?: return
        if (!ctrl.doc.selected || !ctrl.isVisibleEffective(l) || l.quad.size != 4) return
        val q = ctrl.quadToStage(l.quad)
        // 选框
        path.reset()
        path.moveTo(q[0].x.toFloat(), q[0].y.toFloat())
        for (i in 1 until 4) path.lineTo(q[i].x.toFloat(), q[i].y.toFloat())
        path.close()
        canvas.drawPath(path, framePaint)

        // 旋转手柄连线
        val rot = DocGeo.rotHandlePos(q, rotOffset().toDouble())
        val mx = ((q[0].x + q[1].x) / 2.0).toFloat(); val my = ((q[0].y + q[1].y) / 2.0).toFloat()
        canvas.drawLine(mx, my, rot.x.toFloat(), rot.y.toFloat(), stemPaint)

        // 四角
        val rDot = 7f * density; val rHalo = 15f * density
        for (p in q) {
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), rHalo, haloPaint)
            dotFill.color = 0xF231A8FF.toInt()
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), rDot, dotFill)
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), rDot, dotStroke)
        }
        // 顶部旋转手柄（圆 + 旋转箭头图标）
        val rx = rot.x.toFloat(); val ry = rot.y.toFloat()
        canvas.drawCircle(rx, ry, 16f * density, haloPaint)
        dotFill.color = 0xF231A8FF.toInt()
        canvas.drawCircle(rx, ry, 9.5f * density, dotFill)
        dotStroke.strokeWidth = 1.8f * density
        canvas.drawCircle(rx, ry, 9.5f * density, dotStroke)
        // 小旋转箭头
        val rr = 3.2f * density
        val rect = RectF(rx - rr, ry - rr, rx + rr, ry + rr)
        canvas.drawArc(rect, -150f, 235f, false, rotIcon)
        path.reset()
        path.moveTo(rx + rr * 0.9f, ry - rr * 1.25f)
        path.lineTo(rx + rr * 0.95f, ry - rr * 0.2f)
        path.lineTo(rx - rr * 0.1f, ry - rr * 0.45f)
        canvas.drawPath(path, rotIcon)
        // 手动贴合：5×5 控制点（金色小圆点），拖它把贴花拽进褶皱；开遮挡笔时半透明
        if (ctrl.isFittedLayer(l) && l.quad.size == 4) {
            val hm = Homography.solve(l.quad)
            if (hm != null) {
                val oldW = dotStroke.strokeWidth
                val oldC = dotStroke.color
                val rad = 4.6f * density
                for (p in ctrl.warpPointsOf(l)) {
                    val dp = hm.map(p.x, p.y) ?: continue
                    val sp = ctrl.docToStage(dp.x, dp.y)
                    dotFill.color = if (ctrl.cutBrushOn) 0x33FFD166 else 0xE60A0D13.toInt()
                    canvas.drawCircle(sp.x.toFloat(), sp.y.toFloat(), rad, dotFill)
                    dotStroke.strokeWidth = 1.4f * density
                    dotStroke.color = 0xFFFFD166.toInt()
                    canvas.drawCircle(sp.x.toFloat(), sp.y.toFloat(), rad, dotStroke)
                }
                dotStroke.strokeWidth = oldW
                dotStroke.color = oldC
            }
        }
    }
}

/** 圆形鼠标盘：左半左键、右半右键；按住拖动 ≥8px = 平移画布（不触发左右键）。 */
class MouseDiscView(context: Context, private val ctrl: EditorController) : View(context) {
    private val density = resources.displayMetrics.density
    private val sizePx = (112f * density).toInt()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val path = Path()

    private var pressSide = 0      // 0 无 / -1 左 / 1 右
    private var moved = false
    private var downRawX = 0f; private var downRawY = 0f
    private var lastRawX = 0f; private var lastRawY = 0f
    private var panned = false
    private var activePointer = -1

    init {
        isClickable = true
        setWillNotDraw(false)
        layoutParams = FrameLayout.LayoutParams(sizePx, sizePx, android.view.Gravity.BOTTOM or android.view.Gravity.END).apply {
            rightMargin = (14f * density).toInt(); bottomMargin = (16f * density).toInt()
        }
    }

    /** 由编辑器摆放：弹窗打开时上移到弹窗上方，与选中元素重叠时换到左侧。 */
    fun place(bottomPx: Int, onLeft: Boolean) {
        val lp = layoutParams as? FrameLayout.LayoutParams ?: return
        val m = (14f * density).toInt()
        val newGravity = android.view.Gravity.BOTTOM or (if (onLeft) android.view.Gravity.START else android.view.Gravity.END)
        if (lp.gravity == newGravity && lp.bottomMargin == bottomPx && lp.leftMargin == (if (onLeft) m else 0) && lp.rightMargin == (if (onLeft) 0 else m)) return
        lp.gravity = newGravity
        lp.bottomMargin = bottomPx
        lp.leftMargin = if (onLeft) m else 0
        lp.rightMargin = if (onLeft) 0 else m
        lp.topMargin = 0
        layoutParams = lp
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(sizePx, sizePx)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointer = event.getPointerId(0)
                pressSide = if (event.x < width / 2f) -1 else 1
                downRawX = event.rawX; downRawY = event.rawY; lastRawX = event.rawX; lastRawY = event.rawY
                moved = false; panned = false
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.getPointerId(event.actionIndex) != activePointer) return true
                val dx = event.rawX - downRawX; val dy = event.rawY - downRawY
                if (!moved && hypot(dx, dy) > 8f * density) {
                    moved = true; pressSide = 0; invalidate()
                }
                if (moved) {
                    val stepX = (event.rawX - lastRawX).toDouble()
                    val stepY = (event.rawY - lastRawY).toDouble()
                    if (ctrl.panBy(stepX, stepY)) panned = true
                    lastRawX = event.rawX; lastRawY = event.rawY
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.getPointerId(event.actionIndex) != activePointer) return true
                activePointer = -1
                val wasMoved = moved
                val wasPanned = panned
                val side = pressSide
                pressSide = 0; moved = false; panned = false
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) return true
                if (wasMoved) {
                    ctrl.onDiscPan?.invoke(wasPanned)
                } else {
                    if (side < 0) ctrl.onDiscLeft?.invoke() else ctrl.onDiscRight?.invoke()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2f; val cy = h / 2f; val r = min(w, h) / 2f
        // 圆形玻璃底
        fill.shader = null
        fill.color = 0xD60D1017.toInt()
        canvas.drawCircle(cx, cy, r, fill)
        canvas.save()
        path.reset(); path.addCircle(cx, cy, r, Path.Direction.CW); canvas.clipPath(path)
        // 按下高亮 / 平移状态
        if (pressSide < 0) {
            fill.shader = RadialGradient(w * 0.28f, cy, r * 0.85f, intArrayOf(0x9E31A8FF.toInt(), 0x2431A8FF), null, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, cx, h, fill)
        } else if (pressSide > 0) {
            fill.shader = RadialGradient(w * 0.72f, cy, r * 0.85f, intArrayOf(0xA88C7CFF.toInt(), 0x268C7CFF), null, Shader.TileMode.CLAMP)
            canvas.drawRect(cx, 0f, w, h, fill)
        }
        if (moved) {
            fill.shader = null
            fill.color = 0x66000000
            canvas.drawRect(0f, 0f, w, h, fill)
        }
        fill.shader = null
        // 中间分隔线
        stroke.shader = LinearGradient(cx, h * 0.19f, cx, h * 0.81f, intArrayOf(0x00FFFFFF, 0x45FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
        stroke.strokeWidth = 1f * density
        canvas.drawLine(cx, h * 0.19f, cx, h * 0.81f, stroke)
        stroke.shader = null
        // 高光
        stroke.color = 0x1CFFFFFF; stroke.strokeWidth = 1.2f * density
        canvas.drawCircle(cx, cy, r - 1.2f * density, stroke)
        canvas.restore()

        if (moved) {
            text.typeface = Typeface.DEFAULT_BOLD
            text.textSize = 9.5f * density
            text.color = 0xFF9FE8F5.toInt()
            canvas.drawText("平移", cx, h * 0.24f, text)
        }
        val alphaHalf = if (moved) 90 else 255
        // 左
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 21f * density
        text.color = Color.argb(alphaHalf, 255, 255, 255)
        canvas.drawText("L", w * 0.27f, h * 0.48f, text)
        text.typeface = Typeface.DEFAULT
        text.textSize = 8.5f * density
        text.color = Color.argb((alphaHalf * 0.66f).toInt(), 255, 255, 255)
        canvas.drawText("左键", w * 0.27f, h * 0.62f, text)
        // 右
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = 21f * density
        text.color = Color.argb(alphaHalf, 255, 255, 255)
        canvas.drawText("R", w * 0.73f, h * 0.48f, text)
        text.typeface = Typeface.DEFAULT
        text.textSize = 8.5f * density
        text.color = Color.argb((alphaHalf * 0.66f).toInt(), 255, 255, 255)
        canvas.drawText("右键", w * 0.73f, h * 0.62f, text)
        // 中心轴帽
        fill.color = 0xD107090D.toInt()
        canvas.drawCircle(cx, cy, 7.5f * density, fill)
        stroke.color = 0x57FFFFFF; stroke.strokeWidth = 1f * density
        canvas.drawCircle(cx, cy, 7.5f * density, stroke)
        fill.color = 0xE6FFFFFF.toInt()
        canvas.drawCircle(cx, cy, 2f * density, fill)
    }
}
