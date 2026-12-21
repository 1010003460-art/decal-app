package com.wancai.decal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View

/**
 * 叠加层：画平面框 + 四角手柄，并把触摸转成 model 的拖动/捏合。
 * 贴花自身不画框（随折角/透视弯曲时四角直线框跟不上，命中改在 uv 空间判定）。
 * 对应 iOS 的 Handles(Canvas) + ContentView 的 dragGesture / magnifyGesture。
 */
class OverlayView(
    context: Context,
    private val model: DecalModel,
    private val state: DecalState,
) : View(context) {

    private val density = resources.displayMetrics.density

    private val planePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        color = Color.argb(235, 122, 232, 250)
    }
    private val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = Color.WHITE
    }

    private var activeId = -1
    private var pinching = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                model.pinch(detector.scaleFactor.toDouble())
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                model.endPinch()
            }
        }
    ).apply { isQuickScaleEnabled = false }

    /**
     * stage 尺寸以本 view 自身布局为准（与 GLSurfaceView 同 MATCH_PARENT，尺寸恒等）。
     * 只靠 GL 的 onSurfaceChanged 写 state 会漏一次重绘：首图加载后底部控制条出现，
     * stage 由 2209 缩到 1734，overlay 仍停在旧尺寸 → 手柄偏移 237px、抓角抓错 → 拖框贴花骤变。
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        state.stageW = w.toDouble()
        state.stageH = h.toDouble()
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!state.hasPhoto) return false
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeId = event.getPointerId(0)
                pinching = false
                model.touchStart(event.x.toDouble(), event.y.toDouble())
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指落下 = 捏合：结束单指拖动，后续交给 ScaleGestureDetector
                pinching = true
                activeId = -1
                model.touchEnd()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!pinching && activeId >= 0) {
                    val idx = event.findPointerIndex(activeId)
                    if (idx >= 0) model.touchMove(event.getX(idx).toDouble(), event.getY(idx).toDouble())
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // 一根手指抬起：不恢复拖动，避免位置跳一下；等全部抬起再清理
                activeId = -1
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeId = -1
                pinching = false
                model.touchEnd()
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = state
        if (!s.hasPhoto || s.corners.size != 4) return

        // 平面框
        val pts = s.corners.map { s.toScreen(it) }
        val plane = Path()
        plane.moveTo(pts[0].x.toFloat(), pts[0].y.toFloat())
        for (i in 1 until 4) plane.lineTo(pts[i].x.toFloat(), pts[i].y.toFloat())
        plane.close()
        canvas.drawPath(plane, planePaint)

        // 四角手柄
        val cornerMode = s.mode == Tool.CORNER
        val r = (if (cornerMode) 12f else 8f) * density
        dotFill.color = Color.argb(if (cornerMode) 242 else 107, 47, 182, 200)
        for (p in pts) {
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), r, dotFill)
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), r, dotStroke)
        }
    }
}
