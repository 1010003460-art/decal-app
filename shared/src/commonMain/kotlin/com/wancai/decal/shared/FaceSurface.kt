package com.wancai.decal.shared

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * MediaPipe Face Landmarker 输出：478×3 交错归一化坐标
 * （x,y ∈ [0,1] 按图像；z 与 x 同尺度，朝相机为负）。第 469..478 是虹膜点，三角拓扑不用。
 */
class FaceLandmarks(val pts: FloatArray)

/** 照片像素（非预乘 RGBA 字节、上到下）：下颌以下「按衣服区分」的肤色判据用。 */
class PhotoRgba(val rgba: ByteArray, val width: Int, val height: Int)

/**
 * 人脸 3D 贴花 LUT（A 方案），行主序 RGBA 交错：
 *   R = u′ 横向弧长坐标    G = v′ 纵向弧长坐标
 *   B = 朝向剔除 occ       A = 唇下接触阴影强度（已 ×contactStr，0=无）
 * 与 test/face_warp3d.py 的数学同源；与深度 B 路径的 2D LUT 同通道语义（B=1, A=0）。
 */
class SurfaceLut(
    val cols: Int,
    val rows: Int,
    val rgba: FloatArray,
    /** 三角网格落在贴花框内的采样点比例（0..1） */
    val coverage: Double,
    /**
     * 可选的「凹凸位移场」：每个网格顶点在贴花框归一化坐标里的偏移 (dx, dy)，
     * 长度 cols*rows*2。绘制时把目标顶点沿它平移，让纹路被褶皱「拉/挤」出弯曲；
     * null = 不做位移（旧的人脸 / 平面 LUT 不受影响）。
     */
    val shift: FloatArray? = null,
) {
    /** 覆盖率够不够当主来源（不足则上层回退深度 B）。 */
    val usable: Boolean get() = coverage >= FaceSurface.minCoverage

    fun u(r: Int, c: Int): Float = rgba[(r * cols + c) * 4]
    fun v(r: Int, c: Int): Float = rgba[(r * cols + c) * 4 + 1]
    fun occ(r: Int, c: Int): Float = rgba[(r * cols + c) * 4 + 2]
    fun contact(r: Int, c: Int): Float = rgba[(r * cols + c) * 4 + 3]
}

/**
 * 真 3D 人脸曲面贴花（「披挂式」）：
 *   MediaPipe 478 点 → 相机空间（假设焦距 camF×图宽、相机距 camZ0×图宽）
 *   → 898 个三角在贴花网格上光栅化（深度 / 法线 / 相机空间位置）
 *   → 脸轮廓内：3D 曲面；脸轮廓两侧与上方：裁掉（occ=0；边缘用边界多边形 SDF 覆盖率抗锯齿）
 *   → 下颌线以下：接深度图（前景门控 + 逐列接缝锚定 + 斜率对齐），且只保留
 *     与下颌连通、判为颈部皮肤（YCbCr 暖肤色 + 下颌正下方暗影桥接）的格子 → 到衣领就停
 *   → 双向前景 z 平滑（σ≈11% 脸高）去掉唇/鼻的三角尖刺，再积 3D 弧长（u′ 沿列、v′ 沿行）
 *   → 朝向剔除 + 唇下/下颌接触阴影（3×3 子采样抗锯齿）
 *
 * 与旧 A 方案（外轮廓按最近列延拓、整块平铺）的区别：轮廓外不再假装是脸面，
 * 贴纸被脸挡住的地方就消失；下颌以下沿脖子垂到衣领，形成「从脸上垂下来」的观感。
 */
object FaceSurface {

    const val nLandmarks = 478

    /** 自适应网格：目标 ~2px/格，总格数封顶（框大时放大格距，拖框重算要快）。 */
    const val targetCellPx = 2.0
    const val maxPoints = 24000
    const val minCols = 17
    const val maxCols = 257
    const val minRows = 9
    const val maxRows = 257

    /** 相机假设：焦距 = camF × 图宽，相机距 = camZ0 × 图宽（宽度归一化单位）。 */
    const val camF = 0.85
    const val camZ0 = 1.0

    /** 3D 弧长斜率上限（同原型 SLOPE_MAX）。 */
    const val slopeMax = 3.0
    /** 法线朝向剔除：facing < facingEps 完全透明。 */
    const val facingEps = 0.05

    /**
     * z 平滑（图像 px）：σ = clamp(sigmaK × 脸高, sigmaMinPx, sigmaMaxPx)。
     * MediaPipe z 在唇/鼻/眼窝处逐三角起伏剧烈，直接积分弧长会让相邻行的横向比例差很多 →
     * 字形笔画被上下行错开成锯齿。贴纸本身也不会逐颗跟小于 σ 的凹凸（像布/胶带跨过）。
     */
    const val sigmaK = 0.11
    const val sigmaMinPx = 8.0
    const val sigmaMaxPx = 48.0

    /** 唇下接触阴影：带宽 = contactK × 下唇厚度；强度 = contactStr。 */
    const val contactK = 0.7
    const val contactStr = 0.7
    const val contactMaxPx = 30.0

    /** 下颌接触阴影（下颌线向下）：带宽 = clamp(jawK × 脸高, jawMin, jawMax) px。 */
    const val jawK = 0.10
    const val jawStr = 0.65
    const val jawBandMinPx = 6.0
    const val jawBandMaxPx = 40.0

    /**
     * 下颌以下深度续接：z 斜率 = depthScale × (脸网格 z 对深度回归斜率)。
     * 单目深度只是相对尺度，直接用回归斜率会把脖子拉得过弯；0.5 与脸网格 Z 尺度折中。
     */
    const val depthScale = 0.5
    /** 前景门控：深度 < fgLo×脸中位 = 背景（裁掉）；> fgHi× = 前景。 */
    const val depthFgLo = 0.35
    const val depthFgHi = 0.55

    /** 轮廓边缘覆盖率抗锯齿：alpha = clamp(edgeAaPx + sdf_px, 0, 1)（图像 px）。 */
    const val edgeAaPx = 0.5
    /** 轮廓样条（Catmull-Rom 闭合平滑）：采样步长 / 带内精确判内外带宽（图像 px）。 */
    const val smoothStepPx = 2.5
    const val smoothBandPx = 6.0

    /** 下颌阴影/下颌线列范围：下颌线 y ≥ yMax − jawColK×脸高，避免脸侧边界也投下颌影。 */
    const val jawColK = 0.12

    /**
     * 下颌以下「按衣服区分」：YCbCr 色度判据（8bit 当量：Cr−Cb = warm）。
     * 皮肤 warm > 4 且 Cr > 126 且 Cb < 133；衣物（蓝衬衫 / 灰毛衣 / 深蓝 T 恤）warm 明显为负。
     * 下颌正下方深阴影（下巴投影）色度噪声大 → 暗且不偏蓝（Y < 0.22 && warm > −3）在下颌线下
     * darkBridgeK×脸高 内视为皮肤桥接；再往下只认暖肤色，避免衣服口袋/下摆的暗部误选。
     */
    const val skinWarmMin = 4.0
    const val skinCrMin = 126.0
    const val skinCbMax = 133.0
    /** 相对脸部参考：暖/黄/橙衣物也过基础判据 → 用脸内皮肤中位色度限幅（warm ≤ wRef+15、Cb ≥ cRef−12）。 */
    const val skinWarmTol = 15.0
    const val skinCbTol = 12.0
    /** 相对脸部参考：warm 最低低这么多（挡米白/驼色低饱和衣物；暗部由 dark 桥接兜底）。 */
    const val skinWarmDrop = 22.0
    /** BFS 边界阻断：相邻格中心亮度差 / 色度差（Cb,Cr 8bit 欧氏）超过即停（米色/浅色衣物与皮肤同色度时靠边界跃变分开）。 */
    const val blockDY = 0.10
    const val blockDC = 5.0
    const val shadowYMax = 0.22
    const val shadowWarmMin = -3.0
    const val darkBridgeK = 0.22
    /** 每格 4×4 子采样判皮肤比例；3×3 均值平滑后 ≥ skinThresh 才算可通行，边缘格保留比例做 AA。 */
    const val skinSub = 4
    const val skinThresh = 0.5
    /** 回填皮肤内小洞的连通块面积上限（格）；样片实测 1~8 格，留余量到 12（约 200px²）。 */
    const val holeMaxCells = 12
    /** 接触阴影（唇下 / 下颌）每格 3×3 子采样抗锯齿，细阴影带不再出锯齿。 */
    const val shadowSub = 3

    /**
     * 耳朵（MediaPipe 478 点不含耳朵）：脸轮廓两侧耳带内、照片判为皮肤且深度在前景 →
     * 从轮廓锚点按深度回归斜率接出 z（同颈部「披挂」思路）。需 photo + depth 同时可用。
     * 耳带上下界 = 侧burn 顶 127/356 往上 earTopPadK、耳垂底 132/361 往下 earBotPadK（耳轮顶高出标志 0.03~0.12 脸高，随姿态变）。
     * 核心带（标志 ±0.02/0.03 脸高）用原判据：肤色 / 冷调阴影放宽（warm > earWarmMin、Y 在 earYMin..earYMax、cb < earCbMax）。
     * 上下扩展带（耳轮顶/耳垂）只用「亮耳」相对脸部参考判据：warm ∈ [wRef−12, wRef+28]、cb ∈ [cRef−28, cRef+12]、Y ∈ 0.05..0.90
     * （背光耳比脸颊更暖；棕/黑发 warm 低、cb 偏高、Y 低被挡）。
     * 耳宽上限随纵向渐缩（耳轮顶最宽 earMaxK → 耳垂 earMaxLoK）：侧脸下方紧邻米色墙与亮耳同色，只能靠几何上限挡。
     * 远侧隐藏耳（侧脸）：一侧耳格数 < earSideMinK×另一侧 → 那是露出的脸颊轮廓，整侧剔除。
     * 深度前景相对轮廓锚点深度：fg = clamp((d − earFgLo·dA)/((earFgHi−earFgLo)·dA), 0, 1)。
     */
    const val earTopPadK = 0.13
    const val earBotPadK = 0.05
    const val earMaxK = 0.25       // 轮廓外侧耳宽上限：耳带上部/耳轮顶（×脸高，耳廓最外扩处）
    const val earMaxLoK = 0.175    // 耳带下部（耳垂）收窄上限（侧脸下方紧邻米色墙与亮耳同色，只能靠几何上限挡）
    const val earTaperT0 = 0.25    // t=(y−耳顶标志)/(耳垂标志−耳顶标志)：t≤T0 用 earMaxK
    const val earTaperT1 = 0.85    //   t≥T1 用 earMaxLoK，之间线性
    const val earMaxPx = 90.0
    const val earWarmMin = 0.0     // 阴影耳放宽：warm > 0（阴影皮肤仍偏红；灰黑发/鬓角 warm −3..−13 会被误判）
    const val earYMin = 0.04
    const val earYMax = 0.62
    const val earCbMax = 136.0
    const val earLitWa = 12.0
    const val earLitWb = 28.0
    const val earLitBc = 12.0
    const val earLitCbl = 28.0
    const val earLitY0 = 0.05
    const val earLitY1 = 0.90
    const val earRimY0 = 0.55   // 耳轮/耳垂边缘高光（过曝偏白）：Y 高、warm 被冲淡 → 单独高光判据
    const val earRimY1 = 0.96
    const val earRimWMin = 4.0  // 挡中性灰背景 warm≈0~2
    const val earRimBc = 22.0
    const val earRimCbl = 28.0
    const val earRimWb = 40.0
    const val earSideMinK = 0.08
    const val earFgLo = 0.5
    const val earFgHi = 0.7
    const val earFgMin = 0.9   // 入耳格的最低深度前景：fg=0.9 ⇔ d ≥ 0.68×锚点深度（实测真耳格 fg 几乎全 1）
    /** 耳带左右轮廓链（边界环上的竖直段，y 单调）：左 127→234→93→132→58，右 356→454→323→361→288。 */
    private val earChainL = intArrayOf(127, 234, 93, 132, 58)
    private val earChainR = intArrayOf(356, 454, 323, 361, 288)

    /** 可用为人脸来源的最低覆盖率。 */
    const val minCoverage = 0.25

    /** 下唇外缘（61→…→291）与内缘（78→…→308），用于估计唇厚 = 凸出量。 */
    val outerLower = intArrayOf(61, 146, 91, 181, 84, 17, 314, 405, 321, 375, 291)
    val innerLower = intArrayOf(78, 95, 88, 178, 87, 14, 317, 402, 318, 324, 308)

    /**
     * 五官 landmark 组（眉×2 / 眼×2 / 唇 / 鼻）：各组取凸包作掩码，掩码内用细节 z 算弧长 + 五官阴影。
     * 顺序与 surface_lut.py FEATURE_GROUPS 一致（眼/眉/唇/鼻）。
     */
    private val featureGroups: Array<IntArray> = arrayOf(
        intArrayOf(33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246),
        intArrayOf(263, 249, 390, 373, 374, 380, 381, 382, 362, 398, 384, 385, 386, 387, 388, 466),
        intArrayOf(70, 63, 105, 66, 107, 55, 65, 52, 53, 46),
        intArrayOf(300, 293, 334, 296, 336, 285, 295, 282, 283, 276),
        intArrayOf(61, 185, 40, 39, 37, 0, 267, 269, 270, 409, 291, 375, 321, 405, 314, 17, 84, 181, 91, 146),
        intArrayOf(
            168, 6, 197, 195, 5, 4, 1, 2, 98, 327, 294, 278, 344, 440, 275, 45, 220, 115, 48, 64,
            129, 358, 279, 360, 363, 420, 49, 102, 331, 460, 305, 290, 328, 462, 326, 97,
        ),
    )

    // 五官细节 z / 掩码羽化 / 投影阴影 / AO（与 surface_lut.py 同名常量一致）
    const val featSigmaK = 0.03
    const val featSigmaMinPx = 3.0
    const val featSigmaMaxPx = 12.0
    const val featGain = 1.15
    const val featDepthGain = 1.7
    /** 偏航比（鼻尖相对两侧脸缘）≤ lo 五官加深全量；≥ hi 关闭（大侧脸 x 向透视压缩，细节斜率会被放大成褶皱）。 */
    const val featYawLo = 0.25
    const val featYawHi = 0.80
    const val aoK = 0.025
    const val aoMax = 0.35
    const val castK = 0.10
    const val castMinPx = 6.0
    const val castMaxPx = 40.0
    const val castSlope = 0.28
    const val castDepthPx = 18.0
    const val castMax = 0.34

    /** canonical_face_model.obj 的 898 个三角（MediaPipe FACEMESH_TESSELATION，只用前 468 点）。 */
    val triangles: IntArray = intArrayOf(
        173, 155, 133, 246, 33, 7, 382, 398, 362, 263, 466, 249, 308, 415, 324, 78, 95, 191,
        356, 389, 264, 127, 34, 162, 368, 264, 389, 139, 162, 34, 267, 0, 302, 37, 72, 0,
        11, 302, 0, 11, 0, 72, 349, 451, 350, 120, 121, 231, 452, 350, 451, 232, 231, 121,
        267, 302, 269, 37, 39, 72, 303, 269, 302, 73, 72, 39, 357, 343, 350, 128, 121, 114,
        277, 350, 343, 47, 114, 121, 350, 452, 357, 121, 128, 232, 453, 357, 452, 233, 232, 128,
        299, 333, 297, 69, 67, 104, 332, 297, 333, 103, 104, 67, 175, 152, 396, 175, 171, 152,
        377, 396, 152, 148, 152, 171, 381, 384, 382, 154, 155, 157, 398, 382, 384, 173, 157, 155,
        280, 347, 330, 50, 101, 118, 348, 330, 347, 119, 118, 101, 269, 303, 270, 39, 40, 73,
        304, 270, 303, 74, 73, 40, 9, 336, 151, 9, 151, 107, 337, 151, 336, 108, 107, 151,
        344, 278, 360, 115, 131, 48, 279, 360, 278, 49, 48, 131, 262, 431, 418, 32, 194, 211,
        424, 418, 431, 204, 211, 194, 304, 408, 270, 74, 40, 184, 409, 270, 408, 185, 184, 40,
        272, 310, 407, 42, 183, 80, 415, 407, 310, 191, 80, 183, 322, 270, 410, 92, 186, 40,
        409, 410, 270, 185, 40, 186, 347, 449, 348, 118, 119, 229, 450, 348, 449, 230, 229, 119,
        434, 432, 430, 214, 210, 212, 422, 430, 432, 202, 212, 210, 313, 314, 18, 83, 18, 84,
        17, 18, 314, 17, 84, 18, 307, 375, 306, 77, 76, 146, 291, 306, 375, 61, 146, 76,
        259, 387, 260, 29, 30, 160, 388, 260, 387, 161, 160, 30, 286, 414, 384, 56, 157, 190,
        398, 384, 414, 173, 190, 157, 418, 424, 406, 194, 182, 204, 335, 406, 424, 106, 204, 182,
        367, 416, 364, 138, 135, 192, 434, 364, 416, 214, 192, 135, 391, 423, 327, 165, 98, 203,
        358, 327, 423, 129, 203, 98, 298, 301, 284, 68, 54, 71, 251, 284, 301, 21, 71, 54,
        4, 275, 5, 4, 5, 45, 281, 5, 275, 51, 45, 5, 254, 373, 253, 24, 23, 144,
        374, 253, 373, 145, 144, 23, 320, 321, 307, 90, 77, 91, 375, 307, 321, 146, 91, 77,
        280, 425, 411, 50, 187, 205, 427, 411, 425, 207, 205, 187, 421, 313, 200, 201, 200, 83,
        18, 200, 313, 18, 83, 200, 335, 321, 406, 106, 182, 91, 405, 406, 321, 181, 91, 182,
        405, 321, 404, 181, 180, 91, 320, 404, 321, 90, 91, 180, 17, 314, 16, 17, 16, 84,
        315, 16, 314, 85, 84, 16, 425, 266, 426, 205, 206, 36, 423, 426, 266, 203, 36, 206,
        369, 396, 400, 140, 176, 171, 377, 400, 396, 148, 171, 176, 391, 269, 322, 165, 92, 39,
        270, 322, 269, 40, 39, 92, 417, 465, 413, 193, 189, 245, 464, 413, 465, 244, 245, 189,
        257, 258, 386, 27, 159, 28, 385, 386, 258, 158, 28, 159, 260, 388, 467, 30, 247, 161,
        466, 467, 388, 246, 161, 247, 248, 456, 419, 3, 196, 236, 399, 419, 456, 174, 236, 196,
        333, 298, 332, 104, 103, 68, 284, 332, 298, 54, 68, 103, 285, 8, 417, 55, 193, 8,
        168, 417, 8, 168, 8, 193, 340, 261, 346, 111, 117, 31, 448, 346, 261, 228, 31, 117,
        285, 417, 441, 55, 221, 193, 413, 441, 417, 189, 193, 221, 327, 460, 326, 98, 97, 240,
        328, 326, 460, 99, 240, 97, 277, 355, 329, 47, 100, 126, 371, 329, 355, 142, 126, 100,
        309, 392, 438, 79, 218, 166, 439, 438, 392, 219, 166, 218, 381, 382, 256, 154, 26, 155,
        341, 256, 382, 112, 155, 26, 360, 279, 420, 131, 198, 49, 429, 420, 279, 209, 49, 198,
        365, 364, 379, 136, 150, 135, 394, 379, 364, 169, 135, 150, 355, 277, 437, 126, 217, 47,
        343, 437, 277, 114, 47, 217, 443, 444, 282, 223, 52, 224, 283, 282, 444, 53, 224, 52,
        281, 275, 363, 51, 134, 45, 440, 363, 275, 220, 45, 134, 431, 262, 395, 211, 170, 32,
        369, 395, 262, 140, 32, 170, 337, 299, 338, 108, 109, 69, 297, 338, 299, 67, 69, 109,
        335, 273, 321, 106, 91, 43, 375, 321, 273, 146, 43, 91, 348, 450, 349, 119, 120, 230,
        451, 349, 450, 231, 230, 120, 467, 359, 342, 247, 113, 130, 446, 342, 359, 226, 130, 113,
        282, 283, 334, 52, 105, 53, 293, 334, 283, 63, 53, 105, 250, 458, 462, 20, 242, 238,
        461, 462, 458, 241, 238, 242, 276, 353, 300, 46, 70, 124, 383, 300, 353, 156, 124, 70,
        325, 292, 324, 96, 95, 62, 308, 324, 292, 78, 62, 95, 283, 276, 293, 53, 63, 46,
        300, 293, 276, 70, 46, 63, 447, 264, 345, 227, 116, 34, 372, 345, 264, 143, 34, 116,
        352, 345, 346, 123, 117, 116, 340, 346, 345, 111, 116, 117, 1, 19, 274, 1, 44, 19,
        354, 274, 19, 125, 19, 44, 248, 281, 456, 3, 236, 51, 363, 456, 281, 134, 51, 236,
        425, 426, 427, 205, 207, 206, 436, 427, 426, 216, 206, 207, 380, 381, 252, 153, 22, 154,
        256, 252, 381, 26, 154, 22, 391, 393, 269, 165, 39, 167, 267, 269, 393, 37, 167, 39,
        199, 428, 200, 199, 200, 208, 421, 200, 428, 201, 208, 200, 330, 329, 266, 101, 36, 100,
        371, 266, 329, 142, 100, 36, 422, 432, 273, 202, 43, 212, 287, 273, 432, 57, 212, 43,
        290, 250, 328, 60, 99, 20, 462, 328, 250, 242, 20, 99, 258, 286, 385, 28, 158, 56,
        384, 385, 286, 157, 56, 158, 342, 446, 353, 113, 124, 226, 265, 353, 446, 35, 226, 124,
        257, 386, 259, 27, 29, 159, 387, 259, 386, 160, 159, 29, 430, 422, 431, 210, 211, 202,
        424, 431, 422, 204, 202, 211, 445, 342, 276, 225, 46, 113, 353, 276, 342, 124, 113, 46,
        424, 422, 335, 204, 106, 202, 273, 335, 422, 43, 202, 106, 306, 292, 307, 76, 77, 62,
        325, 307, 292, 96, 62, 77, 366, 447, 352, 137, 123, 227, 345, 352, 447, 116, 227, 123,
        302, 268, 303, 72, 73, 38, 271, 303, 268, 41, 38, 73, 371, 358, 266, 142, 36, 129,
        423, 266, 358, 203, 129, 36, 327, 294, 460, 98, 240, 64, 455, 460, 294, 235, 64, 240,
        294, 331, 278, 64, 48, 102, 279, 278, 331, 49, 102, 48, 303, 271, 304, 73, 74, 41,
        272, 304, 271, 42, 41, 74, 427, 436, 434, 207, 214, 216, 432, 434, 436, 212, 216, 214,
        304, 272, 408, 74, 184, 42, 407, 408, 272, 183, 42, 184, 394, 430, 395, 169, 170, 210,
        431, 395, 430, 211, 210, 170, 395, 369, 378, 170, 149, 140, 400, 378, 369, 176, 140, 149,
        296, 334, 299, 66, 69, 105, 333, 299, 334, 104, 105, 69, 417, 168, 351, 193, 122, 168,
        6, 351, 168, 6, 168, 122, 280, 411, 352, 50, 123, 187, 376, 352, 411, 147, 187, 123,
        319, 320, 325, 89, 96, 90, 307, 325, 320, 77, 90, 96, 285, 295, 336, 55, 107, 65,
        296, 336, 295, 66, 65, 107, 404, 320, 403, 180, 179, 90, 319, 403, 320, 89, 90, 179,
        330, 348, 329, 101, 100, 119, 349, 329, 348, 120, 119, 100, 334, 293, 333, 105, 104, 63,
        298, 333, 293, 68, 63, 104, 323, 454, 366, 93, 137, 234, 447, 366, 454, 227, 234, 137,
        16, 315, 15, 16, 15, 85, 316, 15, 315, 86, 85, 15, 429, 279, 358, 209, 129, 49,
        331, 358, 279, 102, 49, 129, 15, 316, 14, 15, 14, 86, 317, 14, 316, 87, 86, 14,
        8, 285, 9, 8, 9, 55, 336, 9, 285, 107, 55, 9, 329, 349, 277, 100, 47, 120,
        350, 277, 349, 121, 120, 47, 252, 253, 380, 22, 153, 23, 374, 380, 253, 145, 23, 153,
        402, 403, 318, 178, 88, 179, 319, 318, 403, 89, 179, 88, 351, 6, 419, 122, 196, 6,
        197, 419, 6, 197, 6, 196, 324, 318, 325, 95, 96, 88, 319, 325, 318, 89, 88, 96,
        397, 367, 365, 172, 136, 138, 364, 365, 367, 135, 138, 136, 288, 435, 397, 58, 172, 215,
        367, 397, 435, 138, 215, 172, 438, 439, 344, 218, 115, 219, 278, 344, 439, 48, 219, 115,
        271, 311, 272, 41, 42, 81, 310, 272, 311, 80, 81, 42, 5, 281, 195, 5, 195, 51,
        248, 195, 281, 3, 51, 195, 273, 287, 375, 43, 146, 57, 291, 375, 287, 61, 57, 146,
        396, 428, 175, 171, 175, 208, 199, 175, 428, 199, 208, 175, 268, 312, 271, 38, 41, 82,
        311, 271, 312, 81, 82, 41, 444, 445, 283, 224, 53, 225, 276, 283, 445, 46, 225, 53,
        254, 339, 373, 24, 144, 110, 390, 373, 339, 163, 110, 144, 295, 282, 296, 65, 66, 52,
        334, 296, 282, 105, 52, 66, 346, 448, 347, 117, 118, 228, 449, 347, 448, 229, 228, 118,
        454, 356, 447, 234, 227, 127, 264, 447, 356, 34, 127, 227, 336, 296, 337, 107, 108, 66,
        299, 337, 296, 69, 66, 108, 151, 337, 10, 151, 10, 108, 338, 10, 337, 109, 108, 10,
        278, 439, 294, 48, 64, 219, 455, 294, 439, 235, 219, 64, 407, 415, 292, 183, 62, 191,
        308, 292, 415, 78, 191, 62, 358, 371, 429, 129, 209, 142, 355, 429, 371, 126, 142, 209,
        345, 372, 340, 116, 111, 143, 265, 340, 372, 35, 143, 111, 388, 390, 466, 161, 246, 163,
        249, 466, 390, 7, 163, 246, 352, 346, 280, 123, 50, 117, 347, 280, 346, 118, 117, 50,
        295, 442, 282, 65, 52, 222, 443, 282, 442, 223, 222, 52, 19, 94, 354, 19, 125, 94,
        370, 354, 94, 141, 94, 125, 295, 285, 442, 65, 222, 55, 441, 442, 285, 221, 55, 222,
        419, 197, 248, 196, 3, 197, 195, 248, 197, 195, 197, 3, 359, 263, 255, 130, 25, 33,
        249, 255, 263, 7, 33, 25, 275, 274, 440, 45, 220, 44, 457, 440, 274, 237, 44, 220,
        300, 383, 301, 70, 71, 156, 368, 301, 383, 139, 156, 71, 417, 351, 465, 193, 245, 122,
        412, 465, 351, 188, 122, 245, 466, 263, 467, 246, 247, 33, 359, 467, 263, 130, 33, 247,
        389, 251, 368, 162, 139, 21, 301, 368, 251, 71, 21, 139, 374, 386, 380, 145, 153, 159,
        385, 380, 386, 158, 159, 153, 379, 394, 378, 150, 149, 169, 395, 378, 394, 170, 169, 149,
        351, 419, 412, 122, 188, 196, 399, 412, 419, 174, 196, 188, 426, 322, 436, 206, 216, 92,
        410, 436, 322, 186, 92, 216, 387, 373, 388, 160, 161, 144, 390, 388, 373, 163, 144, 161,
        393, 326, 164, 167, 164, 97, 2, 164, 326, 2, 97, 164, 354, 370, 461, 125, 241, 141,
        462, 461, 370, 242, 141, 241, 0, 267, 164, 0, 164, 37, 393, 164, 267, 167, 37, 164,
        11, 12, 302, 11, 72, 12, 268, 302, 12, 38, 12, 72, 386, 374, 387, 159, 160, 145,
        373, 387, 374, 144, 145, 160, 12, 13, 268, 12, 38, 13, 312, 268, 13, 82, 13, 38,
        293, 300, 298, 63, 68, 70, 301, 298, 300, 71, 70, 68, 340, 265, 261, 111, 31, 35,
        446, 261, 265, 226, 35, 31, 380, 385, 381, 153, 154, 158, 384, 381, 385, 157, 158, 154,
        280, 330, 425, 50, 205, 101, 266, 425, 330, 36, 101, 205, 423, 391, 426, 203, 206, 165,
        322, 426, 391, 92, 165, 206, 429, 355, 420, 209, 198, 126, 437, 420, 355, 217, 126, 198,
        391, 327, 393, 165, 167, 98, 326, 393, 327, 97, 98, 167, 457, 438, 440, 237, 220, 218,
        344, 440, 438, 115, 218, 220, 382, 362, 341, 155, 112, 133, 463, 341, 362, 243, 133, 112,
        457, 461, 459, 237, 239, 241, 458, 459, 461, 238, 241, 239, 434, 430, 364, 214, 135, 210,
        394, 364, 430, 169, 210, 135, 414, 463, 398, 190, 173, 243, 362, 398, 463, 133, 243, 173,
        262, 428, 369, 32, 140, 208, 396, 369, 428, 171, 208, 140, 457, 274, 461, 237, 241, 44,
        354, 461, 274, 125, 44, 241, 316, 403, 317, 86, 87, 179, 402, 317, 403, 178, 179, 87,
        315, 404, 316, 85, 86, 180, 403, 316, 404, 179, 180, 86, 314, 405, 315, 84, 85, 181,
        404, 315, 405, 180, 181, 85, 313, 406, 314, 83, 84, 182, 405, 314, 406, 181, 182, 84,
        418, 406, 421, 194, 201, 182, 313, 421, 406, 83, 182, 201, 366, 401, 323, 137, 93, 177,
        361, 323, 401, 132, 177, 93, 408, 407, 306, 184, 76, 183, 292, 306, 407, 62, 183, 76,
        408, 306, 409, 184, 185, 76, 291, 409, 306, 61, 76, 185, 410, 409, 287, 186, 57, 185,
        291, 287, 409, 61, 185, 57, 436, 410, 432, 216, 212, 186, 287, 432, 410, 57, 186, 212,
        434, 416, 427, 214, 207, 192, 411, 427, 416, 187, 192, 207, 264, 368, 372, 34, 143, 139,
        383, 372, 368, 156, 139, 143, 457, 459, 438, 237, 218, 239, 309, 438, 459, 79, 239, 218,
        352, 376, 366, 123, 137, 147, 401, 366, 376, 177, 147, 137, 4, 1, 275, 4, 45, 1,
        274, 275, 1, 44, 1, 45, 428, 262, 421, 208, 201, 32, 418, 421, 262, 194, 32, 201,
        327, 358, 294, 98, 64, 129, 331, 294, 358, 102, 129, 64, 367, 435, 416, 138, 192, 215,
        433, 416, 435, 213, 215, 192, 455, 439, 289, 235, 59, 219, 392, 289, 439, 166, 219, 59,
        328, 462, 326, 99, 97, 242, 370, 326, 462, 141, 242, 97, 326, 370, 2, 97, 2, 141,
        94, 2, 370, 94, 141, 2, 460, 455, 305, 240, 75, 235, 289, 305, 455, 59, 235, 75,
        448, 339, 449, 228, 229, 110, 254, 449, 339, 24, 110, 229, 261, 446, 255, 31, 25, 226,
        359, 255, 446, 130, 226, 25, 449, 254, 450, 229, 230, 24, 253, 450, 254, 23, 24, 230,
        450, 253, 451, 230, 231, 23, 252, 451, 253, 22, 23, 231, 451, 252, 452, 231, 232, 22,
        256, 452, 252, 26, 22, 232, 256, 341, 452, 26, 232, 112, 453, 452, 341, 233, 112, 232,
        413, 464, 414, 189, 190, 244, 463, 414, 464, 243, 244, 190, 441, 413, 286, 221, 56, 189,
        414, 286, 413, 190, 189, 56, 441, 286, 442, 221, 222, 56, 258, 442, 286, 28, 56, 222,
        442, 258, 443, 222, 223, 28, 257, 443, 258, 27, 28, 223, 444, 443, 259, 224, 29, 223,
        257, 259, 443, 27, 223, 29, 259, 260, 444, 29, 224, 30, 445, 444, 260, 225, 30, 224,
        260, 467, 445, 30, 225, 247, 342, 445, 467, 113, 247, 225, 250, 309, 458, 20, 238, 79,
        459, 458, 309, 239, 79, 238, 290, 305, 392, 60, 166, 75, 289, 392, 305, 59, 75, 166,
        460, 305, 328, 240, 99, 75, 290, 328, 305, 60, 75, 99, 376, 433, 401, 147, 177, 213,
        435, 401, 433, 215, 213, 177, 250, 290, 309, 20, 79, 60, 392, 309, 290, 166, 60, 79,
        411, 416, 376, 187, 147, 192, 433, 376, 416, 213, 192, 147, 341, 463, 453, 112, 233, 243,
        464, 453, 463, 244, 243, 233, 453, 464, 357, 233, 128, 244, 465, 357, 464, 245, 244, 128,
        412, 343, 465, 188, 245, 114, 357, 465, 343, 128, 114, 245, 437, 343, 399, 217, 174, 114,
        412, 399, 343, 188, 114, 174, 363, 440, 360, 134, 131, 220, 344, 360, 440, 115, 220, 131,
        456, 420, 399, 236, 174, 198, 437, 399, 420, 217, 198, 174, 456, 363, 420, 236, 198, 134,
        360, 420, 363, 131, 134, 198, 361, 401, 288, 132, 58, 177, 435, 288, 401, 215, 177, 58,
        353, 265, 383, 124, 156, 35, 372, 383, 265, 143, 35, 156, 255, 249, 339, 25, 110, 7,
        390, 339, 249, 163, 7, 110, 261, 255, 448, 31, 228, 25, 339, 448, 255, 110, 25, 228,
        14, 317, 13, 14, 13, 87, 312, 13, 317, 82, 87, 13, 317, 402, 312, 87, 82, 178,
        311, 312, 402, 81, 178, 82, 402, 318, 311, 178, 81, 88, 310, 311, 318, 80, 88, 81,
        318, 324, 310, 88, 80, 95, 415, 310, 324, 191, 95, 80,
    )

    /**
     * 生成贴花框的 3D 曲面 LUT。
     * 网格语义与 Warp.lut 一致：贴花局部坐标 (center + R·e) 经 hMat → 图像像素。
     * depth 非空时下颌以下接深度图（前景门控 + 逐列接缝锚定）；photo 非空时下颌以下再按
     * 皮肤/衣服裁切（只留与下颌连通的颈部皮肤）；两者皆空时下颌以下沿用脸面 z 平着垂下。
     * 多张脸时先检出的脸覆盖优先（已覆盖的格不会被后一张改写）。
     * 框外/无人脸/输入非法返回 null。
     */
    fun lut(
        faces: List<FaceLandmarks>,
        hMat: Mat3,
        center: Pt,
        halfW: Double,
        halfH: Double,
        rot: Double,
        imgW: Double,
        imgH: Double,
        depth: DepthData? = null,
        photo: PhotoRgba? = null,
    ): SurfaceLut? {
        if (faces.isEmpty() || imgW <= 0 || imgH <= 0 || halfW <= 1e-6 || halfH <= 1e-6) return null
        val rad = rot * PI / 180.0
        val ca = cos(rad)
        val sa = sin(rad)

        // 0) 贴花框的图像像素尺寸 → 自适应网格
        fun corner(ex: Double, ey: Double): Pt? =
            hMat.map(center.x + ca * ex - sa * ey, center.y + sa * ex + ca * ey)
        val p00 = corner(-halfW, -halfH) ?: return null
        val p10 = corner(halfW, -halfH) ?: return null
        val p01 = corner(-halfW, halfH) ?: return null
        val p11 = corner(halfW, halfH) ?: return null
        fun dist(a: Pt, b: Pt): Double = hypot(a.x - b.x, a.y - b.y)
        val wPx = (dist(p00, p10) + dist(p01, p11)) * 0.5
        val hPx = (dist(p00, p01) + dist(p10, p11)) * 0.5
        if (wPx <= 1e-6 || hPx <= 1e-6) return null
        val dims = gridDims(wPx, hPx)
        val cols = dims[0]
        val rows = dims[1]
        val n = rows * cols

        // 1) 网格点 → 图像像素
        val gx = DoubleArray(n)
        val gy = DoubleArray(n)
        for (r in 0 until rows) {
            val ey = (2.0 * r / (rows - 1) - 1.0) * halfH
            for (c in 0 until cols) {
                val ex = (2.0 * c / (cols - 1) - 1.0) * halfW
                val p = hMat.map(center.x + ca * ex - sa * ey, center.y + sa * ex + ca * ey) ?: return null
                gx[r * cols + c] = snapCoord(p.x)
                gy[r * cols + c] = snapCoord(p.y)
            }
        }

        // 2) 网格点光栅化：z（相机空间，宽度归一化）、法线（未归一化）、相机空间点。
        //    图像空间分桶：每个三角只查它 bbox 覆盖的桶（24k 格 × 898 三角不能盲扫）。
        val z = DoubleArray(n) { Double.NaN }
        val nrm = DoubleArray(n * 3)
        val pos = DoubleArray(n * 3)
        var coveredCount = 0
        val bucketPx = max(16.0, sqrt(imgW * imgH / 8192.0))
        val bw = max(1, (imgW / bucketPx).toInt() + 1)
        val bh = max(1, (imgH / bucketPx).toInt() + 1)
        val nb = bw * bh
        val counts = IntArray(nb)
        val bIdx = IntArray(n)
        for (k in 0 until n) {
            val bx = clampInt((gx[k] / bucketPx).toInt(), 0, bw - 1)
            val by = clampInt((gy[k] / bucketPx).toInt(), 0, bh - 1)
            val b = by * bw + bx
            bIdx[k] = b
            counts[b]++
        }
        val start = IntArray(nb + 1)
        for (i in 0 until nb) start[i + 1] = start[i] + counts[i]
        val cursor = start.copyOf()
        val order = IntArray(n)
        for (k in 0 until n) {
            val b = bIdx[k]
            order[cursor[b]++] = k
        }
        val triCount = triangles.size / 3
        for (face in faces) {
            if (face.pts.size < nLandmarks * 3) continue
            val P = cameraspace(face.pts, imgW, imgH)
            val vn = vertexNormals(P)
            val sx = DoubleArray(nLandmarks) { face.pts[it * 3].toDouble() * imgW }
            val sy = DoubleArray(nLandmarks) { face.pts[it * 3 + 1].toDouble() * imgH }
            for (t in 0 until triCount) {
                val i0 = triangles[t * 3]
                val i1 = triangles[t * 3 + 1]
                val i2 = triangles[t * 3 + 2]
                val ax = sx[i0]; val ay = sy[i0]
                val bx = sx[i1]; val by = sy[i1]
                val cx = sx[i2]; val cy = sy[i2]
                val den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
                if (abs(den) < 1e-9) continue
                val xMin = min(ax, min(bx, cx)); val xMax = max(ax, max(bx, cx))
                val yMin = min(ay, min(by, cy)); val yMax = max(ay, max(by, cy))
                val bx0 = clampInt((xMin / bucketPx).toInt(), 0, bw - 1)
                val bx1 = clampInt((xMax / bucketPx).toInt(), 0, bw - 1)
                val by0 = clampInt((yMin / bucketPx).toInt(), 0, bh - 1)
                val by1 = clampInt((yMax / bucketPx).toInt(), 0, bh - 1)
                for (bb in by0..by1) for (ab in bx0..bx1) {
                    val b = bb * bw + ab
                    for (ii in start[b] until start[b + 1]) {
                        val k = order[ii]
                        if (!z[k].isNaN()) continue
                        val qx = gx[k]; val qy = gy[k]
                        if (qx < xMin || qx > xMax || qy < yMin || qy > yMax) continue
                        val w0 = ((by - cy) * (qx - cx) + (cx - bx) * (qy - cy)) / den
                        val w1 = ((cy - ay) * (qx - cx) + (ax - cx) * (qy - cy)) / den
                        val w2 = 1.0 - w0 - w1
                        if (w0 < -1e-6 || w1 < -1e-6 || w2 < -1e-6) continue
                        z[k] = w0 * P[i0 * 3 + 2] + w1 * P[i1 * 3 + 2] + w2 * P[i2 * 3 + 2]
                        nrm[k * 3] = w0 * vn[i0 * 3] + w1 * vn[i1 * 3] + w2 * vn[i2 * 3]
                        nrm[k * 3 + 1] = w0 * vn[i0 * 3 + 1] + w1 * vn[i1 * 3 + 1] + w2 * vn[i2 * 3 + 1]
                        nrm[k * 3 + 2] = w0 * vn[i0 * 3 + 2] + w1 * vn[i1 * 3 + 2] + w2 * vn[i2 * 3 + 2]
                        pos[k * 3] = w0 * P[i0 * 3] + w1 * P[i1 * 3] + w2 * P[i2 * 3]
                        pos[k * 3 + 1] = w0 * P[i0 * 3 + 1] + w1 * P[i1 * 3 + 1] + w2 * P[i2 * 3 + 1]
                        pos[k * 3 + 2] = w0 * P[i0 * 3 + 2] + w1 * P[i1 * 3 + 2] + w2 * P[i2 * 3 + 2]
                        coveredCount++
                    }
                }
            }
        }
        // 覆盖率在耳朵（5b）之后计入（纯耳区贴花框网格无三角也可能可用）；
        // 但没有任何有效人脸点（连耳朵锚点都没有）时直接不可用，别进后续 z 填充。
        val f0 = faces.firstOrNull { it.pts.size >= nLandmarks * 3 }
        if (coveredCount == 0 && f0 == null) return null

        // 3) 脸轮廓 / 下颌线：按列取最下面一个覆盖格；只有脸列范围内才垂到下颌以下
        //    轮廓覆盖率 AA：边界多边形（三角网边界边）有向距离 → alpha = clamp(0.5 + sdf_px, 0, 1)
        val face = BooleanArray(n) { !z[it].isNaN() }
        val sdf = if (f0 != null) {
            boundarySdf(f0.pts, gx, gy, face, n, imgW, imgH, bucketPx, bw, bh, start, order)
        } else DoubleArray(n)
        // sdf 为有向距离（平滑轮廓内正、外负），直接叠加 AA 带宽
        val faceA = DoubleArray(n) { clamp(edgeAaPx + sdf[it], 0.0, 1.0) }
        val jawRow = IntArray(cols) { -1 }
        var cMin = cols
        var cMax = -1
        for (c in 0 until cols) {
            var last = -1
            for (r in 0 until rows) if (face[r * cols + c]) last = r
            jawRow[c] = last
            if (last >= 0) {
                if (c < cMin) cMin = c
                if (c > cMax) cMax = c
            }
        }
        val below = BooleanArray(n)
        for (c in cMin..cMax) {
            val jr = jawRow[c]
            if (jr < 0) continue
            for (r in jr + 1 until rows) below[r * cols + c] = true
        }

        // 脸高（图像 px）：用第一张有效脸的 y 跨度；σ 与下颌阴影带宽按它定
        var faceHpx = 0.0
        if (f0 != null) {
            var yMin = Double.MAX_VALUE
            var yMax = -Double.MAX_VALUE
            for (i in 0 until nLandmarks) {
                val y = f0.pts[i * 3 + 1] * imgH
                if (y < yMin) yMin = y
                if (y > yMax) yMax = y
            }
            faceHpx = yMax - yMin
        }
        if (faceHpx <= 1e-6) faceHpx = 100.0

        // 下颌线：下颌列 = 下颌边界 y ≥ yMax − jawColK×脸高；下颌阴影只沿这些列投（脸侧边界不算下颌）
        val jawY = DoubleArray(cols) { Double.NaN }
        val jawX = DoubleArray(cols) { Double.NaN }
        run {
            var yMax = -Double.MAX_VALUE
            for (c in cMin..cMax) {
                val jr = jawRow[c]
                if (jr < 0) continue
                val y = gy[jr * cols + c]
                if (y > yMax) yMax = y
            }
            val lim = yMax - jawColK * faceHpx
            for (c in cMin..cMax) {
                val jr = jawRow[c]
                if (jr < 0) continue
                val y = gy[jr * cols + c]
                if (y >= lim) {
                    jawY[c] = y
                    jawX[c] = gx[jr * cols + c]
                }
            }
        }
        // 下颌线折线（按 x 升序；np.interp 同口径），subsample 求下颌阴影用
        val jawPts = ArrayList<Triple<Double, Double, Int>>()
        for (c in cMin..cMax) if (!jawY[c].isNaN()) jawPts.add(Triple(jawX[c], jawY[c], c))
        jawPts.sortBy { it.first }
        val jawN = jawPts.size
        val jawXs = DoubleArray(jawN) { jawPts[it].first }
        val jawYs = DoubleArray(jawN) { jawPts[it].second }

        // 4) 下颌以下接深度图：前景门控 + 逐列接缝锚定 + 斜率回归（px/深度单位 × depthScale）
        val fg = DoubleArray(n) { 1.0 }
        val zface = if (coveredCount > 0) {
            fillNearest(z, cols, rows).also { for (k in 0 until n) it[k] *= imgW }
        } else DoubleArray(n) { Double.NaN }   // camera Z；NaN 按列延拓；纯耳区框无脸网格
        val zall = zface.copyOf()
        var dgrid: DoubleArray? = null
        var fitB = 0.0
        if (depth != null && depth.width > 1 && depth.height > 1 &&
            depth.values.size >= depth.width * depth.height
        ) {
            val dg = DoubleArray(n)
            val sxD = depth.width.toDouble() / imgW
            val syD = depth.height.toDouble() / imgH
            for (k in 0 until n) {
                dg[k] = Warp.sample(depth, (gx[k] * sxD).toFloat(), (gy[k] * syD).toFloat())
            }
            dgrid = dg
            if (coveredCount > 0) {
                val faceDepth = DoubleArray(coveredCount)
                var fc = 0
                for (k in 0 until n) if (face[k]) faceDepth[fc++] = dg[k]
                faceDepth.sort()
                val med = faceDepth[faceDepth.size / 2]
                if (med > 1e-6) {
                    for (k in 0 until n) {
                        fg[k] = clamp((dg[k] - depthFgLo * med) / ((depthFgHi - depthFgLo) * med), 0.0, 1.0)
                    }
                }
                var dm = 0.0
                var zm = 0.0
                for (k in 0 until n) if (face[k]) { dm += dg[k]; zm += zface[k] }
                dm /= coveredCount
                zm /= coveredCount
                var cov = 0.0
                var varD = 0.0
                for (k in 0 until n) if (face[k]) {
                    val dd = dg[k] - dm
                    cov += dd * (zface[k] - zm)
                    varD += dd * dd
                }
                val b = if (varD > 1e-9) cov / varD * depthScale else 0.0
                fitB = b
                for (c in cMin..cMax) {
                    val jr = jawRow[c]
                    if (jr < 0) continue
                    val kj = jr * cols + c
                    val zs = zface[kj]
                    val ds = dg[kj]
                    for (r in jr + 1 until rows) {
                        val k = r * cols + c
                        if (below[k] && fg[k] > 0.01) zall[k] = zs + b * (dg[k] - ds)
                    }
                }
            }
        }

        // 5) 下颌以下 alpha：有照片 → 皮肤（衣服）区分；无照片 → 只按深度前景门控
        val belowA = DoubleArray(n)
        val earA = DoubleArray(n)
        var earCells = 0
        if (photo != null && photo.width > 1 && photo.height > 1 &&
            photo.rgba.size >= photo.width * photo.height * 4
        ) {
            // 每格 4×4 子采样：肤色（YCbCr 暖）/ 暗影桥接（仅颌线下 darkBridgeK×脸高 内）
            // 只算下颌行及以下（3×3 平滑与连通域只用这些行），脸内大块不再重复判色
            val pw = photo.width
            val ph = photo.height
            val px = photo.rgba
            // 相对脸部参考：取脸内覆盖格中心的皮肤像素中位色度，暖/黄/橙衣物超出限幅就被挡
            val refW = DoubleArray(n)
            val refC = DoubleArray(n)
            var refN = 0
            for (k in 0 until n) {
                if (!face[k]) continue
                val xi = gx[k].toInt().coerceIn(0, pw - 1)
                val yi = gy[k].toInt().coerceIn(0, ph - 1)
                val o = (yi * pw + xi) * 4
                val rr = (px[o].toInt() and 255) / 255.0
                val gg = (px[o + 1].toInt() and 255) / 255.0
                val bb = (px[o + 2].toInt() and 255) / 255.0
                val yy = 0.299 * rr + 0.587 * gg + 0.114 * bb
                val cb = (0.564 * (bb - yy) + 0.5) * 255.0
                val cr = (0.713 * (rr - yy) + 0.5) * 255.0
                val warm = cr - cb
                if (warm > skinWarmMin && cr > skinCrMin && cb < skinCbMax) {
                    refW[refN] = warm
                    refC[refN] = cb
                    refN++
                }
            }
            var warmMax = Double.MAX_VALUE
            var warmMin = -Double.MAX_VALUE
            var cbMin = -Double.MAX_VALUE
            if (refN >= 6) {
                val sw = refW.copyOf(refN).also { it.sort() }
                val sc = refC.copyOf(refN).also { it.sort() }
                val m = refN / 2
                val wMed = if (refN % 2 == 0) (sw[m - 1] + sw[m]) / 2 else sw[m]
                val cMed = if (refN % 2 == 0) (sc[m - 1] + sc[m]) / 2 else sc[m]
                warmMax = wMed + skinWarmTol
                warmMin = wMed - skinWarmDrop
                cbMin = cMed - skinCbTol
            }
            val skinFrac = DoubleArray(n)
            val darkFrac = DoubleArray(n)
            val sub = DoubleArray(2)
            val rStart = IntArray(cols) { if (jawRow[it] >= 0) jawRow[it] else 0 }
            for (c in 0 until cols) {
                val r0 = rStart[c]
                for (iy in 0 until skinSub) {
                    val oy = (iy + 0.5) / skinSub
                    for (ix in 0 until skinSub) {
                        val ox = (ix + 0.5) / skinSub
                        for (r in r0 until rows) {
                            subPoint(gx, gy, cols, rows, r, c, ox, oy, sub)
                            val xi = sub[0].toInt().coerceIn(0, pw - 1)
                            val yi = sub[1].toInt().coerceIn(0, ph - 1)
                            val o = (yi * pw + xi) * 4
                            val rr = (px[o].toInt() and 255) / 255.0
                            val gg = (px[o + 1].toInt() and 255) / 255.0
                            val bb = (px[o + 2].toInt() and 255) / 255.0
                            val yy = 0.299 * rr + 0.587 * gg + 0.114 * bb
                            val cb = (0.564 * (bb - yy) + 0.5) * 255.0
                            val cr = (0.713 * (rr - yy) + 0.5) * 255.0
                            val warm = cr - cb
                            val k = r * cols + c
                            if (warm > skinWarmMin && cr > skinCrMin && cb < skinCbMax && warm <= warmMax && warm >= warmMin && cb >= cbMin) skinFrac[k] += 1.0
                            if (yy < shadowYMax && warm > shadowWarmMin) darkFrac[k] += 1.0
                        }
                    }
                }
            }
            val invSub = 1.0 / (skinSub * skinSub)
            for (k in 0 until n) {
                skinFrac[k] *= invSub
                darkFrac[k] *= invSub
            }
            val cellPx = max(
                hypot(gx[(rows - 1) * cols] - gx[0], gy[(rows - 1) * cols] - gy[0]) / max(rows - 1, 1),
                1e-6,
            )
            val darkRows = (darkBridgeK * faceHpx / cellPx + 0.5).toInt()
            val passF = DoubleArray(n)
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val k = r * cols + c
                    val jr = jawRow[c]
                    passF[k] = if (r > jr && r <= jr + darkRows) max(skinFrac[k], darkFrac[k]) else skinFrac[k]
                }
            }
            val passS = boxBlur3(passF, cols, rows)
            // 可通行格 = 下颌以下 ∩ 平滑皮肤比例 ≥ 阈值 ∩ 深度前景
            val passable = BooleanArray(n) { below[it] && passS[it] >= skinThresh && fg[it] > 0.01 }
            // 格中心颜色（仅可通行格）：米色/浅色衣物与皮肤色度接近，靠边界亮度/色度跃变阻断连通
            val cellY = DoubleArray(n)
            val cellCb = DoubleArray(n)
            val cellCr = DoubleArray(n)
            for (k in 0 until n) {
                if (!passable[k]) continue
                val xi = gx[k].toInt().coerceIn(0, pw - 1)
                val yi = gy[k].toInt().coerceIn(0, ph - 1)
                val o = (yi * pw + xi) * 4
                val rr = (px[o].toInt() and 255) / 255.0
                val gg = (px[o + 1].toInt() and 255) / 255.0
                val bb = (px[o + 2].toInt() and 255) / 255.0
                val yv = 0.299 * rr + 0.587 * gg + 0.114 * bb
                cellY[k] = yv
                cellCb[k] = (0.564 * (bb - yv) + 0.5) * 255.0
                cellCr[k] = (0.713 * (rr - yv) + 0.5) * 255.0
            }
            val blocked: (Int, Int) -> Boolean = { a, b ->
                abs(cellY[b] - cellY[a]) > blockDY ||
                    hypot(cellCb[b] - cellCb[a], cellCr[b] - cellCr[a]) > blockDC
            }
            // 从下颌线向下 4 连通泛洪：只留与下颌连通的皮肤（衣领以下不再续）
            val comp = BooleanArray(n)
            val queue = IntArray(n)
            var qh = 0
            var qt = 0
            for (c in cMin..cMax) {
                val jr = jawRow[c]
                if (jr < 0) continue
                for (rr in jr + 1 until min(rows, jr + 4)) {
                    val k = rr * cols + c
                    if (passable[k] && !comp[k]) {
                        comp[k] = true
                        queue[qt++] = k
                    }
                }
            }
            while (qh < qt) {
                val k = queue[qh++]
                val r = k / cols
                val c = k % cols
                if (r + 1 < rows) {
                    val q = k + cols
                    if (passable[q] && !comp[q] && !blocked(k, q)) { comp[q] = true; queue[qt++] = q }
                }
                if (r > 0) {
                    val q = k - cols
                    if (passable[q] && !comp[q] && !blocked(k, q)) { comp[q] = true; queue[qt++] = q }
                }
                if (c + 1 < cols) {
                    val q = k + 1
                    if (passable[q] && !comp[q] && !blocked(k, q)) { comp[q] = true; queue[qt++] = q }
                }
                if (c > 0) {
                    val q = k - 1
                    if (passable[q] && !comp[q] && !blocked(k, q)) { comp[q] = true; queue[qt++] = q }
                }
            }
            // 回填皮肤内的小洞：~comp ∩ below 的 4 连通小块（≤ holeMaxCells 且贴 comp）并入 comp
            //（阻断/肤色判据在领口褶皱阴影处的误伤；样片实测洞 1~8 格）
            val seen = BooleanArray(n)
            val block = IntArray(n)
            for (r0 in 0 until rows) {
                for (c0 in 0 until cols) {
                    val s0 = r0 * cols + c0
                    if (comp[s0] || !below[s0] || seen[s0]) continue
                    var bh = 0
                    var bt = 0
                    seen[s0] = true
                    block[bt++] = s0
                    var nbComp = false
                    while (bh < bt) {
                        val k = block[bh++]
                        val r = k / cols
                        val c = k % cols
                        if (r + 1 < rows) {
                            val q = k + cols
                            if (comp[q]) nbComp = true else if (below[q] && !seen[q]) { seen[q] = true; block[bt++] = q }
                        }
                        if (r > 0) {
                            val q = k - cols
                            if (comp[q]) nbComp = true else if (below[q] && !seen[q]) { seen[q] = true; block[bt++] = q }
                        }
                        if (c + 1 < cols) {
                            val q = k + 1
                            if (comp[q]) nbComp = true else if (below[q] && !seen[q]) { seen[q] = true; block[bt++] = q }
                        }
                        if (c > 0) {
                            val q = k - 1
                            if (comp[q]) nbComp = true else if (below[q] && !seen[q]) { seen[q] = true; block[bt++] = q }
                        }
                    }
                    if (nbComp && bt <= holeMaxCells) for (j in 0 until bt) comp[block[j]] = true
                }
            }
            // 皮肤边界覆盖率 AA：comp 的 2×2 邻域均值（格级 0.25/0.5/0.75 过渡）→ belowA = cov × fg
            for (r in 0 until rows) {
                val r1 = min(r + 1, rows - 1)
                for (c in 0 until cols) {
                    val k = r * cols + c
                    if (!below[k]) continue
                    val c1 = min(c + 1, cols - 1)
                    var cov = 0.0
                    if (comp[k]) cov += 1.0
                    if (comp[r * cols + c1]) cov += 1.0
                    if (comp[r1 * cols + c]) cov += 1.0
                    if (comp[r1 * cols + c1]) cov += 1.0
                    if (cov > 0.0) belowA[k] = cov * 0.25 * fg[k]
                }
            }

            // 5b) 耳朵：脸轮廓外侧耳带里的皮肤（含冷调阴影放宽）+ 深度前景 → 从轮廓锚点接出 z
            val dg = dgrid
            if (f0 != null && dg != null && depth != null) {
                val ep = f0.pts
                val earYL0 = ep[127 * 3 + 1] * imgH - earTopPadK * faceHpx
                val earYL1 = ep[132 * 3 + 1] * imgH + earBotPadK * faceHpx
                val earYR0 = ep[356 * 3 + 1] * imgH - earTopPadK * faceHpx
                val earYR1 = ep[361 * 3 + 1] * imgH + earBotPadK * faceHpx
                // 核心带 = 原纵向范围（耳根/耳甲，原判据）；上下扩展带（耳轮顶/耳垂）只用亮耳皮肤判据
                val coreL0 = ep[127 * 3 + 1] * imgH - 0.02 * faceHpx
                val coreL1 = ep[132 * 3 + 1] * imgH + 0.03 * faceHpx
                val coreR0 = ep[356 * 3 + 1] * imgH - 0.02 * faceHpx
                val coreR1 = ep[361 * 3 + 1] * imgH + 0.03 * faceHpx
                val earMaxHi = min(earMaxK * faceHpx, earMaxPx)
                val earMaxLo = min(earMaxLoK * faceHpx, earMaxPx)
                val yLT = ep[127 * 3 + 1] * imgH
                val yLB = ep[132 * 3 + 1] * imgH
                val yRT = ep[356 * 3 + 1] * imgH
                val yRB = ep[361 * 3 + 1] * imgH
                // 耳宽上限随纵向 t 渐缩（耳轮顶最宽 → 耳垂收窄）：t=(y−耳顶标志)/(耳垂标志−耳顶标志)
                fun earMaxAt(yy: Double, yTop: Double, yBot: Double): Double {
                    val t = (yy - yTop) / maxOf(yBot - yTop, 1e-6)
                    val f = clamp((t - earTaperT0) / (earTaperT1 - earTaperT0), 0.0, 1.0)
                    return earMaxHi + (earMaxLo - earMaxHi) * f
                }
                val sxD = depth.width.toDouble() / imgW
                val syD = depth.height.toDouble() / imgH
                val anc = DoubleArray(3)   // [x, z_px, 锚点深度]
                val earZone = BooleanArray(n)
                val earCore = BooleanArray(n)
                val earSide = IntArray(n)
                val earFg = DoubleArray(n)
                val earZ = DoubleArray(n)
                val earComp = BooleanArray(n)
                val esub = DoubleArray(2)
                val hitThr = skinThresh * skinSub * skinSub
                // 亮耳相对脸部参考限幅（warmMin/warmMax/cbMin = wRef−22 / wRef+15 / cRef−12；无参考时为 ±MAX → 只剩 Y 门）
                val litWLo = warmMin + (skinWarmDrop - earLitWa)
                val litWHi = warmMax + (earLitWb - skinWarmTol)
                val litCLo = cbMin + (skinCbTol - earLitCbl)
                val litCHi = cbMin + (skinCbTol + earLitBc)
                val hasRef = warmMin > -1e300 && warmMax < 1e300 && cbMin > -1e300
                val rimWHi = warmMax + (earRimWb - skinWarmTol)
                val rimCLo = cbMin + (skinCbTol - earRimCbl)
                val rimCHi = cbMin + (skinCbTol + earRimBc)
                for (r in 0 until rows) {
                    // 行内面片边界（有覆盖格时用它当锚点；纯耳区框该行为空 → 退回 landmark 轮廓链）
                    var faceCL = -1
                    var faceCR = -1
                    for (c in 0 until cols) if (face[r * cols + c]) { if (faceCL < 0) faceCL = c; faceCR = c }
                    for (c in 0 until cols) {
                        val k = r * cols + c
                        if (face[k] || below[k]) continue
                        val y = gy[k]
                        if (y < earYL0 && y < earYR0 || y > earYL1 && y > earYR1) continue
                        val x = gx[k]
                        var found = false
                        var side = 0
                        if (y >= earYL0 && y <= earYL1) {
                            val earMaxL = earMaxAt(y, yLT, yLB)
                            if (faceCL >= 0) {
                                val ka = r * cols + faceCL
                                if (x < gx[ka] && gx[ka] - x <= earMaxL) {
                                    anc[0] = gx[ka]; anc[1] = zface[ka]; anc[2] = dg[ka]
                                    found = true; side = -1
                                }
                            } else {
                                earChainAt(ep, earChainL, y, imgW, imgH, anc)
                                if (x < anc[0] && anc[0] - x <= earMaxL) {
                                    anc[2] = Warp.sample(depth, (anc[0] * sxD).toFloat(), (y * syD).toFloat())
                                    found = true; side = -1
                                }
                            }
                        }
                        if (!found && y >= earYR0 && y <= earYR1) {
                            val earMaxR = earMaxAt(y, yRT, yRB)
                            if (faceCR >= 0) {
                                val ka = r * cols + faceCR
                                if (x > gx[ka] && x - gx[ka] <= earMaxR) {
                                    anc[0] = gx[ka]; anc[1] = zface[ka]; anc[2] = dg[ka]
                                    found = true; side = 1
                                }
                            } else {
                                earChainAt(ep, earChainR, y, imgW, imgH, anc)
                                if (x > anc[0] && x - anc[0] <= earMaxR) {
                                    anc[2] = Warp.sample(depth, (anc[0] * sxD).toFloat(), (y * syD).toFloat())
                                    found = true; side = 1
                                }
                            }
                        }
                        if (!found) continue
                        val zA = anc[1]
                        val dA = anc[2]
                        if (dA <= 1e-6) continue
                        earZone[k] = true
                        earSide[k] = side
                        earCore[k] = (side < 0 && y >= coreL0 && y <= coreL1) || (side > 0 && y >= coreR0 && y <= coreR1)
                        val fgE = clamp((dg[k] - earFgLo * dA) / ((earFgHi - earFgLo) * dA), 0.0, 1.0)
                        earFg[k] = fgE
                        earZ[k] = zA + fitB * (dg[k] - dA)
                        var hitCore = 0
                        var hitLit = 0
                        for (iy in 0 until skinSub) {
                            val oy = (iy + 0.5) / skinSub
                            for (ix in 0 until skinSub) {
                                val ox = (ix + 0.5) / skinSub
                                subPoint(gx, gy, cols, rows, r, c, ox, oy, esub)
                                val xi = esub[0].toInt().coerceIn(0, pw - 1)
                                val yi = esub[1].toInt().coerceIn(0, ph - 1)
                                val o = (yi * pw + xi) * 4
                                val rr = (px[o].toInt() and 255) / 255.0
                                val gg = (px[o + 1].toInt() and 255) / 255.0
                                val bb = (px[o + 2].toInt() and 255) / 255.0
                                val yy = 0.299 * rr + 0.587 * gg + 0.114 * bb
                                val cb = (0.564 * (bb - yy) + 0.5) * 255.0
                                val cr = (0.713 * (rr - yy) + 0.5) * 255.0
                                val warm = cr - cb
                                if (earCore[k]) {
                                    val strict = warm > skinWarmMin && cr > skinCrMin && cb < skinCbMax &&
                                        warm <= warmMax && warm >= warmMin && cb >= cbMin
                                    val shaded = warm > earWarmMin && yy > earYMin && yy < earYMax && cb < earCbMax
                                    if (strict || shaded) hitCore++
                                }
                                if (warm >= litWLo && warm <= litWHi && cb >= litCLo && cb <= litCHi &&
                                    yy >= earLitY0 && yy <= earLitY1
                                ) hitLit++
                                else if (hasRef && yy >= earRimY0 && yy <= earRimY1 && warm >= earRimWMin &&
                                    warm <= rimWHi && cb >= rimCLo && cb <= rimCHi
                                ) hitLit++
                            }
                        }
                        if ((earCore[k] && hitCore >= hitThr || hitLit >= hitThr) && fgE >= earFgMin) earComp[k] = true
                    }
                }
                // 远侧隐藏耳（侧脸）：一侧耳格数远少于另一侧 → 那是露出的脸颊轮廓，整侧剔除
                var nL = 0
                var nR = 0
                for (k in 0 until n) if (earComp[k]) {
                    if (earSide[k] < 0) nL++ else if (earSide[k] > 0) nR++
                }
                if (nL > 0 && nR > 0) {
                    if (nL < earSideMinK * nR) {
                        for (k in 0 until n) if (earSide[k] < 0) earComp[k] = false
                    } else if (nR < earSideMinK * nL) {
                        for (k in 0 until n) if (earSide[k] > 0) earComp[k] = false
                    }
                }
                // 耳朵边界 AA（同颈部 2×2 邻域均值）：earA = cov × 深度前景；耳格 z 从轮廓锚点续接
                for (r in 0 until rows) {
                    val r1 = min(r + 1, rows - 1)
                    for (c in 0 until cols) {
                        val k = r * cols + c
                        if (!earZone[k]) continue
                        val c1 = min(c + 1, cols - 1)
                        var cov = 0.0
                        if (earComp[k]) cov += 1.0
                        if (earComp[r * cols + c1]) cov += 1.0
                        if (earComp[r1 * cols + c]) cov += 1.0
                        if (earComp[r1 * cols + c1]) cov += 1.0
                        if (cov > 0.0) {
                            earA[k] = cov * 0.25 * earFg[k]
                            if (earA[k] > 0.002) earCells++
                            zall[k] = earZ[k]
                        }
                    }
                }
            }
        } else {
            for (k in 0 until n) if (below[k]) belowA[k] = fg[k]
        }

        // 脸/下颌/耳朵都没有覆盖 → 不可用；覆盖率把耳朵有效格计入（纯耳区贴花框也能走 3D 路径）
        if (coveredCount == 0 && earCells == 0) return null
        val coverage = (coveredCount + earCells).toDouble() / n

        // 有效区 = 脸（含轮廓 AA 半覆盖格）∪ 下颌可见区 ∪ 耳朵；其余（两侧 / 上方 / 背景 / 衣服）裁掉
        val valid = BooleanArray(n) {
            (faceA[it] > 0.002 || belowA[it] > 0.002 || earA[it] > 0.002) && !zall[it].isNaN()
        }
        val zIn = DoubleArray(n) { if (valid[it]) zall[it] else Double.NaN }
        val zfill = fillNearest(zIn, cols, rows)

        // 6) 前景 z 平滑：全局 σ（脸整体弧度） + 五官细节 σ（眉/眼/鼻/唇掩码内保留起伏）
        val sigmaPx = clamp(sigmaK * faceHpx, sigmaMinPx, sigmaMaxPx)
        val sigX = sigmaPx / max(wPx / (cols - 1), 1e-6)
        val sigY = sigmaPx / max(hPx / (rows - 1), 1e-6)
        val zs = blur2d(zfill, cols, rows, sigY, sigX)
        val featHulls = if (f0 != null) featureHulls(f0.pts, imgW, imgH) else emptyArray<DoubleArray>()
        val featRaw = DoubleArray(n)
        if (featHulls.isNotEmpty()) {
            for (k in 0 until n) {
                val x = gx[k]
                val y = gy[k]
                for (poly in featHulls) {
                    if (inConvex(poly, x, y)) {
                        featRaw[k] = 1.0
                        break
                    }
                }
            }
        }
        val fSigPx = clamp(featSigmaK * faceHpx, featSigmaMinPx, featSigmaMaxPx)
        val fSigX = fSigPx / max(wPx / (cols - 1), 1e-6)
        val fSigY = fSigPx / max(hPx / (rows - 1), 1e-6)
        val zDet = blur2d(zfill, cols, rows, fSigY, fSigX)
        val wTmp = blur2d(featRaw, cols, rows, fSigY, fSigX)
        val wFeat = DoubleArray(n) { clamp(wTmp[it] * featGain, 0.0, 1.0) }
        // 偏航比（同 DecalModel.faceYawRatio）：大侧脸关闭五官加深
        val yawRatio = if (f0 != null) {
            val lx = f0.pts[234 * 3].toDouble()
            val rx = f0.pts[454 * 3].toDouble()
            val nx = f0.pts[1 * 3].toDouble()
            val ww = rx - lx
            if (abs(ww) > 1e-6) abs((rx + lx - 2.0 * nx) / ww) else 0.0
        } else 0.0
        val featEff = 1.0 + (featDepthGain - 1.0) * clamp((featYawHi - yawRatio) / (featYawHi - featYawLo), 0.0, 1.0)

        // 7) 双向 3D 弧长（斜率 = dz_px / 网格像素距离）：斜率按五官掩码混合（全局平滑 ↔ 五官细节）
        //    细节斜率按基准坡度平方衰减（同 test/surface_lut.py）：侧脸/轮廓附近基准坡度大，细节不再放大成褶皱
        val stepC = DoubleArray(n)
        val stepR = DoubleArray(n)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val k = r * cols + c
                val wf = wFeat[k]
                val cl = if (c > 0) c - 1 else c
                val ch = if (c < cols - 1) c + 1 else c
                val dcPx = hypot(gx[r * cols + ch] - gx[r * cols + cl], gy[r * cols + ch] - gy[r * cols + cl]) /
                    max(ch - cl, 1)
                val scG = (zs[r * cols + ch] - zs[r * cols + cl]) / max(dcPx, 1e-9)
                val scD = (zDet[r * cols + ch] - zDet[r * cols + cl]) / max(dcPx, 1e-9)
                val sc = clamp(scG + wf * (scD - scG) * featEff / (1.0 + scG * scG), -slopeMax, slopeMax)
                stepC[k] = sqrt(1.0 + sc * sc)

                val rl = if (r > 0) r - 1 else r
                val rh = if (r < rows - 1) r + 1 else r
                val drPx = hypot(gx[rh * cols + c] - gx[rl * cols + c], gy[rh * cols + c] - gy[rl * cols + c]) /
                    max(rh - rl, 1)
                val srG = (zs[rh * cols + c] - zs[rl * cols + c]) / max(drPx, 1e-9)
                val srD = (zDet[rh * cols + c] - zDet[rl * cols + c]) / max(drPx, 1e-9)
                val sr = clamp(srG + wf * (srD - srG) * featEff / (1.0 + srG * srG), -slopeMax, slopeMax)
                stepR[k] = sqrt(1.0 + sr * sr)
            }
        }
        val uArc = DoubleArray(n)
        for (r in 0 until rows) {
            val base = r * cols
            var acc = 0.0
            uArc[base] = 0.0
            for (c in 1 until cols) {
                acc += (stepC[base + c - 1] + stepC[base + c]) * 0.5
                uArc[base + c] = acc
            }
            val total = max(acc, 1e-9)
            for (c in 0 until cols) uArc[base + c] /= total
        }
        val vArc = DoubleArray(n)
        for (c in 0 until cols) {
            var acc = 0.0
            vArc[c] = 0.0
            for (r in 1 until rows) {
                acc += (stepR[(r - 1) * cols + c] + stepR[r * cols + c]) * 0.5
                vArc[r * cols + c] = acc
            }
            val total = max(acc, 1e-9)
            for (r in 0 until rows) vArc[r * cols + c] /= total
        }

        // 8) occ：脸内 = 轮廓覆盖率 × 朝向剔除；下颌 = 皮肤/前景 alpha；耳朵 = 耳区 AA alpha；其余 = 0
        val occ = DoubleArray(n)
        for (k in 0 until n) {
            if (faceA[k] > 0.002 && !zall[k].isNaN()) {
                val nx = nrm[k * 3]; val ny = nrm[k * 3 + 1]; val nz = nrm[k * 3 + 2]
                val nl = sqrt(nx * nx + ny * ny + nz * nz)
                val px = pos[k * 3]; val py = pos[k * 3 + 1]; val pz = pos[k * 3 + 2]
                val pl = sqrt(px * px + py * py + pz * pz)
                val g = if (nl > 1e-9) {
                    val facing = -(nx * px + ny * py + nz * pz) / max(nl * pl, 1e-12)
                    clamp(facing / facingEps, 0.0, 1.0)
                } else 1.0
                occ[k] = faceA[k] * g
            } else {
                occ[k] = maxOf(belowA[k], earA[k])
            }
        }

        // 9) 接触阴影：唇下 + 下颌，每格 3×3 子采样抗锯齿
        val band = clamp(jawK * faceHpx, jawBandMinPx, jawBandMaxPx)
        val lp = if (f0 != null) lipParams(f0.pts, imgW, imgH) else null
        val jawCount = jawXs.size
        val sh = DoubleArray(n)
        val sub2 = DoubleArray(2)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val k = r * cols + c
                if (!valid[k]) continue
                var acc = 0.0
                for (iy in 0 until shadowSub) {
                    val oy = (iy + 0.5) / shadowSub
                    for (ix in 0 until shadowSub) {
                        val ox = (ix + 0.5) / shadowSub
                        subPoint(gx, gy, cols, rows, r, c, ox, oy, sub2)
                        val x = sub2[0]
                        val y = sub2[1]
                        var s = if (lp != null) lipShadowAt(lp, x, y) else 0.0
                        if (jawCount > 0 && x >= jawXs[0] && x <= jawXs[jawCount - 1]) {
                            val jy = interp(x, jawXs, jawYs)
                            val tt = (y - jy) / band
                            if (tt > 0.0 && tt < 1.0) {
                                val sj = jawStr * (1.0 - tt).pow(1.5)
                                if (sj > s) s = sj
                            }
                        }
                        acc += s
                    }
                }
                sh[k] = acc / (shadowSub * shadowSub)
            }
        }

        // 9b) 五官阴影：竖直投影（眉→眼窝、鼻底、下唇下）+ 凹陷 AO（眼窝），叠加到接触阴影
        if (f0 != null) {
            val cellYPx = hypot(gx[(rows - 1) * cols] - gx[0], gy[(rows - 1) * cols] - gy[0]) / max(rows - 1, 1)
            val castPx = clamp(castK * faceHpx, castMinPx, castMaxPx)
            val castJ = max(2, floor(castPx / max(cellYPx, 1e-6) + 0.5).toInt())
            val cast = DoubleArray(n)
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val k = r * cols + c
                    if (!valid[k]) continue
                    val z0 = zDet[k]
                    var best = 0.0
                    var j = 1
                    while (j <= castJ) {
                        val rr = r - j
                        if (rr < 0) break
                        val q = rr * cols + c
                        if (valid[q]) {
                            val dd = z0 - zDet[q] - castSlope * j * cellYPx
                            if (dd > best) best = dd
                        }
                        j++
                    }
                    cast[k] = min(1.0, best / castDepthPx) * castMax
                }
            }
            val castS = boxBlur3(cast, cols, rows)
            for (k in 0 until n) {
                if (!valid[k]) continue
                val ao = clamp(max(0.0, zDet[k] - zs[k]) * aoK, 0.0, aoMax) * wFeat[k]
                val ex = max(castS[k], ao)
                if (ex > 0.0) sh[k] += ex * (1.0 - sh[k])
            }
        }

        // 10) 打包 RGBA
        val rgba = FloatArray(n * 4)
        for (k in 0 until n) {
            rgba[k * 4] = uArc[k].toFloat()
            rgba[k * 4 + 1] = vArc[k].toFloat()
            rgba[k * 4 + 2] = occ[k].toFloat()
            rgba[k * 4 + 3] = sh[k].toFloat()
        }
        return SurfaceLut(cols, rows, rgba, coverage)
    }

    // ---------------------------------------------------------------- 内部

    /** 相机空间：像素可精确重投影回原图（同原型 cameraspace）。 */
    private fun cameraspace(pts: FloatArray, imgW: Double, imgH: Double): DoubleArray {
        val P = DoubleArray(nLandmarks * 3)
        val aspect = imgH / imgW
        for (i in 0 until nLandmarks) {
            val x = pts[i * 3].toDouble()
            val y = pts[i * 3 + 1].toDouble()
            val zz = pts[i * 3 + 2].toDouble()
            val Z = camZ0 + zz
            P[i * 3] = (x - 0.5) * Z / camF
            P[i * 3 + 1] = (y * aspect - 0.5 * aspect) * Z / camF
            P[i * 3 + 2] = Z
        }
        return P
    }

    /** 顶点法线 = 相邻三角面法线求和、归一化；整体朝向按中位 dot(fn, -centroid) 翻正。 */
    private fun vertexNormals(P: DoubleArray): DoubleArray {
        val triCount = triangles.size / 3
        val fn = DoubleArray(triCount * 3)
        val dots = DoubleArray(triCount)
        for (t in 0 until triCount) {
            val i0 = triangles[t * 3] * 3
            val i1 = triangles[t * 3 + 1] * 3
            val i2 = triangles[t * 3 + 2] * 3
            val ux = P[i1] - P[i0]; val uy = P[i1 + 1] - P[i0 + 1]; val uz = P[i1 + 2] - P[i0 + 2]
            val vx = P[i2] - P[i0]; val vy = P[i2 + 1] - P[i0 + 1]; val vz = P[i2 + 2] - P[i0 + 2]
            val fx = uy * vz - uz * vy
            val fy = uz * vx - ux * vz
            val fz = ux * vy - uy * vx
            fn[t * 3] = fx; fn[t * 3 + 1] = fy; fn[t * 3 + 2] = fz
            val cx = (P[i0] + P[i1] + P[i2]) / 3.0
            val cy = (P[i0 + 1] + P[i1 + 1] + P[i2 + 1]) / 3.0
            val cz = (P[i0 + 2] + P[i1 + 2] + P[i2 + 2]) / 3.0
            dots[t] = fx * -cx + fy * -cy + fz * -cz
        }
        dots.sort()
        val sign = if (dots[triCount / 2] < 0.0) -1.0 else 1.0

        val vn = DoubleArray(nLandmarks * 3)
        for (t in 0 until triCount) {
            val fx = fn[t * 3] * sign
            val fy = fn[t * 3 + 1] * sign
            val fz = fn[t * 3 + 2] * sign
            for (j in 0 until 3) {
                val vi = triangles[t * 3 + j] * 3
                vn[vi] += fx; vn[vi + 1] += fy; vn[vi + 2] += fz
            }
        }
        for (i in 0 until nLandmarks) {
            val l = sqrt(vn[i * 3] * vn[i * 3] + vn[i * 3 + 1] * vn[i * 3 + 1] + vn[i * 3 + 2] * vn[i * 3 + 2])
            if (l > 1e-12) {
                vn[i * 3] /= l; vn[i * 3 + 1] /= l; vn[i * 3 + 2] /= l
            }
        }
        return vn
    }

    /** 同原型列延拓：列内线性插值 + 端点持出；无覆盖列复制最近覆盖列（并并列取靠前）。 */
    /** 五官凸包（图像 px，x,y 交错）：每组按 (x,y) 排序做单调链，cross<=0 弹出（同 Python _convex_hull）。 */
    private fun featureHulls(pts: FloatArray, imgW: Double, imgH: Double): Array<DoubleArray> =
        Array(featureGroups.size) { gi ->
            val idx = featureGroups[gi]
            val m = idx.size
            val px = DoubleArray(m * 2)
            for (i in 0 until m) {
                val v = idx[i]
                px[i * 2] = pts[v * 3].toDouble() * imgW
                px[i * 2 + 1] = pts[v * 3 + 1].toDouble() * imgH
            }
            val order = (0 until m).sortedWith(compareBy<Int> { px[it * 2] }.thenBy { px[it * 2 + 1] })
            fun cross(o: Int, a: Int, b: Int): Double =
                (px[a * 2] - px[o * 2]) * (px[b * 2 + 1] - px[o * 2 + 1]) -
                    (px[a * 2 + 1] - px[o * 2 + 1]) * (px[b * 2] - px[o * 2])
            val lo = IntArray(m + 1)
            var lt = 0
            for (q in order) {
                while (lt >= 2 && cross(lo[lt - 2], lo[lt - 1], q) <= 0.0) lt--
                lo[lt++] = q
            }
            val up = IntArray(m + 1)
            var ut = 0
            for (ii in m - 1 downTo 0) {
                val q = order[ii]
                while (ut >= 2 && cross(up[ut - 2], up[ut - 1], q) <= 0.0) ut--
                up[ut++] = q
            }
            val out = DoubleArray((lt - 1 + ut - 1) * 2)
            var o = 0
            for (i in 0 until lt - 1) {
                out[o++] = px[lo[i] * 2]
                out[o++] = px[lo[i] * 2 + 1]
            }
            for (i in 0 until ut - 1) {
                out[o++] = px[up[i] * 2]
                out[o++] = px[up[i] * 2 + 1]
            }
            out
        }

    /** 凸多边形内测（所有边叉积同号；eps 同 Python _point_in_convex）。 */
    private fun inConvex(poly: DoubleArray, x: Double, y: Double): Boolean {
        val m = poly.size / 2
        var sign = 0
        for (i in 0 until m) {
            val j = if (i + 1 < m) i + 1 else 0
            val ax = poly[i * 2]
            val ay = poly[i * 2 + 1]
            val bx = poly[j * 2]
            val by = poly[j * 2 + 1]
            val cr = (bx - ax) * (y - ay) - (by - ay) * (x - ax)
            if (cr > 1e-9) {
                if (sign < 0) return false
                sign = 1
            } else if (cr < -1e-9) {
                if (sign > 0) return false
                sign = -1
            }
        }
        return true
    }

    /**
     * 耳带轮廓链在图像 y 处的锚点：out[0] = 轮廓 x（px），out[1] = 相机 z（px，与 zface 同单位）。
     * 链上相邻 landmark 直线段插值（y 单调递增）；y 超出链两端夹到端点。
     */
    private fun earChainAt(pts: FloatArray, chain: IntArray, y: Double, imgW: Double, imgH: Double, out: DoubleArray) {
        val i0 = chain[0]
        var px0 = pts[i0 * 3].toDouble() * imgW
        var py0 = pts[i0 * 3 + 1].toDouble() * imgH
        var pz0 = (camZ0 + pts[i0 * 3 + 2]) * imgW
        if (y > py0) {
            for (j in 1 until chain.size) {
                val i = chain[j]
                val qx = pts[i * 3].toDouble() * imgW
                val qy = pts[i * 3 + 1].toDouble() * imgH
                val qz = (camZ0 + pts[i * 3 + 2]) * imgW
                if (y <= qy) {
                    val t = (y - py0) / max(qy - py0, 1e-9)
                    px0 += t * (qx - px0)
                    pz0 += t * (qz - pz0)
                    break
                }
                px0 = qx
                py0 = qy
                pz0 = qz
            }
        }
        out[0] = px0
        out[1] = pz0
    }

    private fun fillNearest(v: DoubleArray, cols: Int, rows: Int): DoubleArray {
        val out = DoubleArray(rows * cols) { Double.NaN }
        val colOk = BooleanArray(cols)
        for (c in 0 until cols) {
            var cnt = 0
            for (r in 0 until rows) if (!v[r * cols + c].isNaN()) cnt++
            if (cnt == 0) continue
            colOk[c] = true
            for (r in 0 until rows) {
                val val0 = v[r * cols + c]
                if (!val0.isNaN()) {
                    out[r * cols + c] = val0
                    continue
                }
                var up = r - 1
                while (up >= 0 && v[up * cols + c].isNaN()) up--
                var dn = r + 1
                while (dn < rows && v[dn * cols + c].isNaN()) dn++
                out[r * cols + c] = when {
                    up < 0 -> v[dn * cols + c]
                    dn >= rows -> v[up * cols + c]
                    else -> {
                        val t = (r - up).toDouble() / (dn - up)
                        v[up * cols + c] * (1 - t) + v[dn * cols + c] * t
                    }
                }
            }
        }
        for (c in 0 until cols) {
            if (colOk[c]) continue
            var best = -1
            for (k in 0 until cols) {
                if (!colOk[k]) continue
                if (best < 0 || abs(k - c) < abs(best - c)) best = k
            }
            for (r in 0 until rows) out[r * cols + c] = out[r * cols + best]
        }
        return out
    }

    /** 三角网边界边（只被 1 个三角用到），按首次出现顺序 pairs [a,b,...]。 */
    private val boundaryEdgesCache: IntArray by lazy {
        val cnt = LinkedHashMap<Int, Int>()
        val order = ArrayList<Int>()
        val triCount = triangles.size / 3
        for (t in 0 until triCount) {
            val a = triangles[t * 3]
            val b = triangles[t * 3 + 1]
            val c = triangles[t * 3 + 2]
            for (e in 0 until 3) {
                val u = when (e) { 0 -> a; 1 -> b; else -> c }
                val v = when (e) { 0 -> b; 1 -> c; else -> a }
                val key = if (u < v) u * nLandmarks + v else v * nLandmarks + u
                val old = cnt[key]
                if (old == null) {
                    cnt[key] = 1
                    order.add(key)
                } else {
                    cnt[key] = old + 1
                }
            }
        }
        val res = ArrayList<Int>()
        for (key in order) {
            if (cnt[key] == 1) {
                res.add(key / nLandmarks)
                res.add(key % nLandmarks)
            }
        }
        IntArray(res.size) { res[it] }
    }

    /** 有序闭合边界环（顶点 id）；非 2-正则单环返回 null（回退旧直边逻辑）。 */
    private val ringCache: IntArray? by lazy {
        val ed = boundaryEdgesCache
        val m = ed.size / 2
        if (m < 3) return@lazy null
        val a1 = IntArray(nLandmarks) { -1 }
        val a2 = IntArray(nLandmarks) { -1 }
        val deg = IntArray(nLandmarks)
        for (i in 0 until m) {
            val a = ed[i * 2]
            val b = ed[i * 2 + 1]
            if (deg[a] == 0) a1[a] = b else a2[a] = b
            if (deg[b] == 0) a1[b] = a else a2[b] = a
            deg[a]++; deg[b]++
        }
        for (i in 0 until nLandmarks) if (deg[i] != 0 && deg[i] != 2) return@lazy null
        val ring = IntArray(m)
        val start = ed[0]
        ring[0] = start
        var prev = -1
        var cur = start
        var cnt = 1
        while (cnt < m) {
            val nxt = if (a1[cur] != prev) a1[cur] else a2[cur]
            if (nxt == start || nxt < 0) break
            ring[cnt++] = nxt
            prev = cur
            cur = nxt
        }
        if (cnt != m) return@lazy null
        ring
    }

    /** 轮廓样条：有序环 → Catmull-Rom 采样折线（x,y 交错，图像 px）。回退时返回边界边端点。 */
    private fun smoothBoundary(pts: FloatArray, imgW: Double, imgH: Double): DoubleArray {
        val ring = ringCache
        if (ring == null) {
            val ed = boundaryEdgesCache
            val out = DoubleArray(ed.size * 2)
            for (i in 0 until ed.size) {
                val v = ed[i]
                out[i * 2] = pts[v * 3] * imgW
                out[i * 2 + 1] = pts[v * 3 + 1] * imgH
            }
            return out
        }
        val m = ring.size
        val out = ArrayList<Double>(m * 24)
        for (i in 0 until m) {
            val v0 = ring[(i + m - 1) % m]
            val v1 = ring[i]
            val v2 = ring[(i + 1) % m]
            val v3 = ring[(i + 2) % m]
            val x0 = pts[v0 * 3] * imgW
            val y0 = pts[v0 * 3 + 1] * imgH
            val x1 = pts[v1 * 3] * imgW
            val y1 = pts[v1 * 3 + 1] * imgH
            val x2 = pts[v2 * 3] * imgW
            val y2 = pts[v2 * 3 + 1] * imgH
            val x3 = pts[v3 * 3] * imgW
            val y3 = pts[v3 * 3 + 1] * imgH
            val seg = hypot(x2 - x1, y2 - y1)
            val steps = clampInt(floor(seg / smoothStepPx + 0.5).toInt(), 1, 32)
            for (s in 0 until steps) {
                val t = s.toDouble() / steps
                val t2 = t * t
                val t3 = t2 * t
                out.add(
                    0.5 * (2.0 * x1 + (-x0 + x2) * t + (2.0 * x0 - 5.0 * x1 + 4.0 * x2 - x3) * t2 +
                        (-x0 + 3.0 * x1 - 3.0 * x2 + x3) * t3),
                )
                out.add(
                    0.5 * (2.0 * y1 + (-y0 + y2) * t + (2.0 * y0 - 5.0 * y1 + 4.0 * y2 - y3) * t2 +
                        (-y0 + 3.0 * y1 - 3.0 * y2 + y3) * t3),
                )
            }
        }
        return DoubleArray(out.size) { out[it] }
    }

    /** 射线法：点是否在闭合折线内。 */
    private fun pointInPoly(poly: DoubleArray, x: Double, y: Double): Boolean {
        val m = poly.size / 2
        var cnt = 0
        for (i in 0 until m) {
            val j = if (i + 1 < m) i + 1 else 0
            val ax = poly[i * 2]
            val ay = poly[i * 2 + 1]
            val bx = poly[j * 2]
            val by = poly[j * 2 + 1]
            if ((ay > y) != (by > y)) {
                val xint = ax + (y - ay) * (bx - ax) / (by - ay)
                if (x < xint) cnt++
            }
        }
        return (cnt and 1) == 1
    }

    /**
     * 网格点到平滑轮廓的有向距离（px；轮廓内正、外负）。
     * 只对距平滑段 < smoothBandPx 的格做距离（按图像桶局部更新）；带内用射线法判内外，
     * 带外距离饱和 ±1e18 且内外沿用栅格 face（faceA 只关心 |sdf| < edgeAaPx）。
     */
    private fun boundarySdf(
        pts: FloatArray,
        gx: DoubleArray,
        gy: DoubleArray,
        face: BooleanArray,
        n: Int,
        imgW: Double,
        imgH: Double,
        bucketPx: Double,
        bw: Int,
        bh: Int,
        start: IntArray,
        order: IntArray,
    ): DoubleArray {
        if (ringCache == null) {
            return DoubleArray(n) { if (face[it]) 1.0 else -1.0 }
        }
        val poly = smoothBoundary(pts, imgW, imgH)
        val m = poly.size / 2
        val d = DoubleArray(n) { 1e18 }
        val reach = smoothBandPx
        for (i in 0 until m) {
            val j = if (i + 1 < m) i + 1 else 0
            val ax = poly[i * 2]
            val ay = poly[i * 2 + 1]
            val bx = poly[j * 2]
            val by = poly[j * 2 + 1]
            val vx = bx - ax
            val vy = by - ay
            val l2 = max(vx * vx + vy * vy, 1e-12)
            val x0 = min(ax, bx) - reach
            val x1 = max(ax, bx) + reach
            val y0 = min(ay, by) - reach
            val y1 = max(ay, by) + reach
            val bx0 = clampInt((x0 / bucketPx).toInt(), 0, bw - 1)
            val bx1 = clampInt((x1 / bucketPx).toInt(), 0, bw - 1)
            val by0 = clampInt((y0 / bucketPx).toInt(), 0, bh - 1)
            val by1 = clampInt((y1 / bucketPx).toInt(), 0, bh - 1)
            for (bb in by0..by1) for (ab in bx0..bx1) {
                val b = bb * bw + ab
                for (ii in start[b] until start[b + 1]) {
                    val k = order[ii]
                    val qx = gx[k]
                    val qy = gy[k]
                    if (qx < x0 || qx > x1 || qy < y0 || qy > y1) continue
                    val t = clamp(((qx - ax) * vx + (qy - ay) * vy) / l2, 0.0, 1.0)
                    val dd = hypot(qx - (ax + t * vx), qy - (ay + t * vy))
                    if (dd < d[k]) d[k] = dd
                }
            }
        }
        val out = DoubleArray(n)
        for (k in 0 until n) {
            val dk = d[k]
            val ins = if (dk < smoothBandPx) pointInPoly(poly, gx[k], gy[k]) else face[k]
            out[k] = if (ins) dk else -dk
        }
        return out
    }

    /** 网格单元内 (ox,oy)∈[0,1] 处的图像坐标（格点双线性；末行/末列 clamp）。 */
    private fun subPoint(
        gx: DoubleArray,
        gy: DoubleArray,
        cols: Int,
        rows: Int,
        r: Int,
        c: Int,
        ox: Double,
        oy: Double,
        out: DoubleArray,
    ) {
        val r1 = if (r + 1 < rows) r + 1 else r
        val c1 = if (c + 1 < cols) c + 1 else c
        val k00 = r * cols + c
        val k10 = r * cols + c1
        val k01 = r1 * cols + c
        val k11 = r1 * cols + c1
        val w00 = (1 - ox) * (1 - oy)
        val w10 = ox * (1 - oy)
        val w01 = (1 - ox) * oy
        val w11 = ox * oy
        out[0] = w00 * gx[k00] + w10 * gx[k10] + w01 * gx[k01] + w11 * gx[k11]
        out[1] = w00 * gy[k00] + w10 * gy[k10] + w01 * gy[k01] + w11 * gy[k11]
    }

    /** 3×3 均值（边缘 clamp）。 */
    private fun boxBlur3(a: DoubleArray, cols: Int, rows: Int): DoubleArray {
        val out = DoubleArray(rows * cols)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                var s = 0.0
                for (dr in -1..1) {
                    val rr = clampInt(r + dr, 0, rows - 1)
                    for (dc in -1..1) {
                        val cc = clampInt(c + dc, 0, cols - 1)
                        s += a[rr * cols + cc]
                    }
                }
                out[r * cols + c] = s / 9.0
            }
        }
        return out
    }

    /** 唇下阴影参数：外缘（按 x 升序）x/y 与每点带宽 w = clamp(contactK×唇厚, 0, contactMaxPx)。 */
    private class LipParams(val ox: DoubleArray, val oy: DoubleArray, val w: DoubleArray)

    private fun lipParams(pts: FloatArray, imgW: Double, imgH: Double): LipParams? {
        if (pts.size < nLandmarks * 3) return null
        val m = outerLower.size
        val ox = DoubleArray(m)
        val oy = DoubleArray(m)
        val ix = DoubleArray(m)
        val iy = DoubleArray(m)
        for (i in 0 until m) {
            ox[i] = pts[outerLower[i] * 3].toDouble() * imgW
            oy[i] = pts[outerLower[i] * 3 + 1].toDouble() * imgH
            ix[i] = pts[innerLower[i] * 3].toDouble() * imgW
            iy[i] = pts[innerLower[i] * 3 + 1].toDouble() * imgH
        }
        // 内缘按 x 排序后查外缘各点的内缘 y → 厚度 = 外缘 y − 内缘 y
        val iOrder = (0 until m).sortedBy { ix[it] }
        val ixS = DoubleArray(m) { ix[iOrder[it]] }
        val iyS = DoubleArray(m) { iy[iOrder[it]] }
        val w = DoubleArray(m)
        for (i in 0 until m) {
            val thick = max(0.0, oy[i] - interp(ox[i], ixS, iyS))
            w[i] = min(contactK * thick, contactMaxPx)
        }
        // 外缘按 x 排序（带宽随 x 走）
        val oOrder = (0 until m).sortedBy { ox[it] }
        return LipParams(
            DoubleArray(m) { ox[oOrder[it]] },
            DoubleArray(m) { oy[oOrder[it]] },
            DoubleArray(m) { w[oOrder[it]] },
        )
    }

    /** 单点唇下接触阴影强度（0..contactStr）：(1-t)^1.5，t=(y-唇下缘)/带宽。 */
    private fun lipShadowAt(lp: LipParams, x: Double, y: Double): Double {
        val m = lp.ox.size
        if (x < lp.ox[0] || x > lp.ox[m - 1]) return 0.0
        val oyAt = interp(x, lp.ox, lp.oy)
        val wAt = interp(x, lp.ox, lp.w)
        val t = (y - oyAt) / max(wAt, 1e-6)
        if (t <= 0.0 || t >= 1.0) return 0.0
        return contactStr * clamp(1.0 - t, 0.0, 1.0).pow(1.5)
    }

    /** xs 升序的线性插值，两端持出（np.interp 语义）。 */
    private fun interp(x: Double, xs: DoubleArray, ys: DoubleArray): Double {
        val n = xs.size
        if (x <= xs[0]) return ys[0]
        if (x >= xs[n - 1]) return ys[n - 1]
        var lo = 0
        var hi = n - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (xs[mid] <= x) lo = mid else hi = mid
        }
        val dx = xs[hi] - xs[lo]
        if (dx <= 1e-12) return ys[lo]
        val t = (x - xs[lo]) / dx
        return ys[lo] + (ys[hi] - ys[lo]) * t
    }

    private fun clamp(v: Double, lo: Double, hi: Double): Double = if (v < lo) lo else if (v > hi) hi else v

    /**
     * 网格坐标吸附：距整数 < 1e-6 的点取整。规则网格在均匀单应下会成排落在整数像素上
     * （如 960/320 步长），浮点噪声让 floor 方向随机翻行 → 与镜像/不同 CPU 对不上；
     * 吸附后两边一致（test/surface_lut.py snap_grid 同阈值）。
     */
    private fun snapCoord(v: Double): Double {
        val r = round(v)
        return if (abs(v - r) < 1e-6) r else v
    }

    private fun clampInt(v: Int, lo: Int, hi: Int): Int = if (v < lo) lo else if (v > hi) hi else v

    /** 自适应网格尺寸：目标 targetCellPx、总格数 ≤ maxPoints，再受 min/max 夹取。 */
    private fun gridDims(wPx: Double, hPx: Double): IntArray {
        var cell = max(targetCellPx, sqrt(wPx * hPx / maxPoints))
        cell = max(cell, wPx / (maxCols - 1))
        cell = max(cell, hPx / (maxRows - 1))
        val c = clampInt((wPx / cell).roundToInt() + 1, minCols, maxCols)
        val r = clampInt((hPx / cell).roundToInt() + 1, minRows, maxRows)
        return intArrayOf(c, r)
    }

    /** 可分离高斯：先 y 后 x，边缘 clamp；σ 单位 = 格（<1e-6 不模糊）。 */
    private fun blur2d(a: DoubleArray, cols: Int, rows: Int, sigY: Double, sigX: Double): DoubleArray {
        val tmp = DoubleArray(rows * cols)
        val ky = gaussKernel(sigY)
        val ny = ky.size / 2
        if (ky.size == 1) {
            System.arraycopy(a, 0, tmp, 0, a.size)
        } else {
            for (c in 0 until cols) for (r in 0 until rows) {
                var acc = 0.0
                for (j in ky.indices) {
                    val rr = clampInt(r + j - ny, 0, rows - 1)
                    acc += ky[j] * a[rr * cols + c]
                }
                tmp[r * cols + c] = acc
            }
        }
        val out = DoubleArray(rows * cols)
        val kx = gaussKernel(sigX)
        val nx = kx.size / 2
        if (kx.size == 1) {
            System.arraycopy(tmp, 0, out, 0, tmp.size)
        } else {
            for (r in 0 until rows) for (c in 0 until cols) {
                var acc = 0.0
                for (j in kx.indices) {
                    val cc = clampInt(c + j - nx, 0, cols - 1)
                    acc += kx[j] * tmp[r * cols + cc]
                }
                out[r * cols + c] = acc
            }
        }
        return out
    }

    /** 3σ 截断高斯核（半径至少 1；与 test/surface_lut.py 同一取整）。 */
    private fun gaussKernel(sig: Double): DoubleArray {
        if (sig <= 1e-6) return doubleArrayOf(1.0)
        val n = max(1, (sig * 3).roundToInt())
        val k = DoubleArray(n * 2 + 1) { i ->
            val x = (i - n).toDouble()
            exp(-x * x / (2 * sig * sig))
        }
        val s = k.sum()
        for (i in k.indices) k[i] /= s
        return k
    }
}
