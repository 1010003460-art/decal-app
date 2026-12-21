package com.wancai.decal

import com.wancai.decal.shared.DepthData
import com.wancai.decal.shared.FoldGeom
import com.wancai.decal.shared.Mat3
import com.wancai.decal.shared.Pt
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

enum class Tool { CORNER, DECAL }

/**
 * 渲染与交互共享的全部状态。与 iOS 的 Editor.swift 同样的字段语义：
 *   · corners / center 是「图像像素」与「uv」，与屏幕尺寸无关
 *   · stage 尺寸只负责把图像坐标摆到屏幕上（k / ox / oy）
 * UI 线程写，GL 线程读 → 所有跨线程字段都标 @Volatile（引用不可变/整体替换）。
 */
class DecalState {
    // ---- 几何 ----
    @Volatile var imgW = 0.0
    @Volatile var imgH = 0.0
    @Volatile var corners: List<Pt> = emptyList()
    @Volatile var center = Pt(0.5, 0.5)

    // ---- 参数 ----
    @Volatile var hu = 0.30
    @Volatile var rot = 0.0        // 度
    @Volatile var shade = 0.75
    /** 接触阴影默认关闭（0）：贴图字形几乎顶满画布时，4px 阴影环会贴成黑描边。滑块仍可手动开。 */
    @Volatile var contact = 0.0
    @Volatile var mode = Tool.CORNER

    // ---- 派生 ----
    @Volatile var hMat: Mat3? = null
    @Volatile var hInv: Mat3? = null
    /** 自动识别出的折角几何（null = 单平面）。只影响渲染与命中映射，四角/中心仍用原贴花框。 */
    @Volatile var fold: FoldGeom? = null
    @Volatile var jacU = 1.0
    @Volatile var jacV = 1.0
    @Volatile var halfW = 0.30
    @Volatile var halfH = 0.10
    @Volatile var anchor = 0.2
    @Volatile var decalAspect = 340.0 / 1024.0

    // ---- 舞台（画布像素）----
    @Volatile var stageW = 0.0
    @Volatile var stageH = 0.0

    @Volatile var hasPhoto = false

    // ---- 低频光照场（3×3 模糊后）----
    @Volatile var lowBlur: DoubleArray = DoubleArray(0)
    @Volatile var lowW = 0
    @Volatile var lowH = 0

    // ---- 深度（LiteRT 接入后非空）----
    @Volatile var depth: DepthData? = null
    /** 深度预览开关：只影响预览，导出始终是正常贴花照片。 */
    @Volatile var showingDepth = false

    // ---- 遮挡（MediaPipe 前景分割）----
    /** 默认关：分割可能把贴花要贴的主体本身判成前景，那时贴花会被自己挡掉，必须能一键退回。 */
    @Volatile var occlEnabled = false

    /** 返回 (k, ox, oy)：图像像素 → 画布像素的缩放与居中偏移。与 Metal 版布局公式一致。 */
    fun layout(): Triple<Double, Double, Double> {
        if (imgW <= 0 || imgH <= 0 || stageW <= 1 || stageH <= 1) return Triple(1.0, 0.0, 0.0)
        val k = min(stageW / imgW, stageH / imgH)
        return Triple(k, (stageW - imgW * k) / 2, (stageH - imgH * k) / 2)
    }

    fun toScreen(p: Pt): Pt {
        val (k, ox, oy) = layout()
        return Pt(p.x * k + ox, p.y * k + oy)
    }

    fun toImage(x: Double, y: Double): Pt {
        val (k, ox, oy) = layout()
        return Pt((x - ox) / k, (y - oy) / k)
    }

    /** 贴花四角在图像坐标中的位置（与 Swift Editor.decalQuadImage 同公式）。 */
    fun decalQuadImage(): List<Pt> {
        val h = hMat ?: return emptyList()
        val rad = rot * Math.PI / 180.0
        val c = cos(rad)
        val s = sin(rad)
        val unit = listOf(-1.0 to -1.0, 1.0 to -1.0, 1.0 to 1.0, -1.0 to 1.0)
        val f = fold
        return unit.mapNotNull { (a, b) ->
            val du = a * halfW * c - b * halfH * s
            val dv = a * halfW * s + b * halfH * c
            val u = center.x + du
            val v = center.y + dv
            if (f != null) f.uvToImage(u, v) else h.map(u, v)
        }
    }
}
