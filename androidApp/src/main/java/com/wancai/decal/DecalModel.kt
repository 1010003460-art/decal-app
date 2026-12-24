package com.wancai.decal

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import com.wancai.decal.shared.BlendModes
import com.wancai.decal.shared.DepthData
import com.wancai.decal.shared.FaceLandmarks
import com.wancai.decal.shared.PhotoRgba
import com.wancai.decal.shared.Warp
import com.wancai.decal.shared.FaceSurface
import com.wancai.decal.shared.SurfaceLut
import com.wancai.decal.shared.FoldDetect
import com.wancai.decal.shared.FoldGeom
import com.wancai.decal.shared.FoldVp
import com.wancai.decal.shared.GrayImage
import com.wancai.decal.shared.Homography
import com.wancai.decal.shared.LightField
import com.wancai.decal.shared.PlaneFit
import com.wancai.decal.shared.Pt
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 主线程控制器：对应 iOS Editor.swift 中的状态变更/派生计算/手势/导出。
 * 与平台无关的数学全部走 shared（Homography / Warp / LightField），这里只做 Bitmap 与线程胶水。
 */
class DecalModel(
    private val state: DecalState,
    private val renderer: DecalRenderer,
    private val app: Context,
) {
    private val main = Handler(Looper.getMainLooper())

    var onUI: (() -> Unit)? = null
    var onToast: ((String) -> Unit)? = null
    var requestRender: (() -> Unit)? = null
    /** Activity 提供：把导出任务投到 GL 线程，回调在主线程。 */
    var exportOnGl: (((Bitmap?) -> Unit) -> Unit)? = null

    var busy = false
        private set

    /** 载图进度（0..100）与阶段文案，加载界面绑定；导出/换贴图不显示进度时 label 为空。 */
    var progress = 0
        private set
    var progressLabel = ""
        private set

    /** 载图后台线程更新进度（切回主线程再回调 UI）。 */
    private fun stage(label: String, pct: Int) {
        main.post {
            progressLabel = label
            progress = pct
            onUI?.invoke()
        }
    }

    /** 贴花半宽合法区间（与 iOS Editor.huRange 一致）。 */
    val huMin = 0.06
    val huMax = 0.46

    /** 人脸偏航比上限（鼻尖偏移/脸宽，约 >70° 正侧面时退回深度源）。 */
    private val FACE_YAW_MAX = 1.35

    /** 平面时的恒等 LUT：2×2 RGBA 双线性即可给出 (u,v,1,0)（u′=n0.x、v′=n0.y、occ=1、阴影=0）。 */
    private val identityWarp = WarpLutData(
        2, 2,
        floatArrayOf(
            0f, 0f, 1f, 0f, 1f, 0f, 1f, 0f,
            0f, 1f, 1f, 0f, 1f, 1f, 1f, 0f,
        )
    )

    /** 贴花深度源用的 478 点人脸（已过滤正侧面）；换图替换、同图拖动重算 LUT 用。 */
    private var faceLandmarks: List<FaceLandmarks> = emptyList()
    /** 美颜用的全量 478 点人脸（含大角度侧脸）：侧脸唇色/肤色保护也依赖它。 */
    private var beautyFaceLandmarks: List<FaceLandmarks> = emptyList()

    private var drag: Drag? = null
    /** 当前照片的灰度图（≤1280 长边），给折角识别的边缘吸附用。 */
    private var gray: GrayImage? = null
    /** 每次清/换折角都自增，丢弃过期的后台识别结果。 */
    private var foldGen = 0

    /** 上次折角检出用的折线与两平面；拖框时沿用它们按新框重算映射，避免中途退回单应平面跳一下。 */
    private var foldPlanes: FoldPlanes? = null
    private class FoldPlanes(val seg: List<Pt>, val c1: DoubleArray, val c2: DoubleArray, val vp: FoldVp? = null)
    private class FoldRun(val geom: FoldGeom?, val planes: FoldPlanes?)

    /** 当前照片自动透视贴合出的四角框（PlaneFit / 自动折角命中时非空；重置时恢复它）。 */
    private var autoCorners: List<Pt>? = null

    /** 贴图原始像素（非预乘 ARGB）：去黑底开关来回切时据此重算，不丢原图。 */
    private var decalSrc: IntArray? = null
    private var decalSrcW = 0
    private var decalSrcH = 0

    /** 文字贴花最近一次样式（点「文字」时回填对话框，方便在原来的基础上改）。 */
    var textStyle: TextDecalStyle = TextDecalStyle()

    /** 自动折角那一次的结果（折角几何 + 折线/两平面），reset 时连贴花一起恢复。 */
    private var autoFold: FoldRun? = null

    /** 深度模型（首次选图时在后台线程懒加载，避免拖慢启动）。 */
    private val depthModel by lazy { DepthModel(app) }
    val depthAvailable: Boolean get() = depthModel.isAvailable
    var lastDepthMs = -1L
        private set

    /** 前景分割遮挡（MediaPipe DeepLab-V3，同样首次用时懒加载）。 */
    private val occlusion by lazy { Occlusion(app) }

    /** 人脸网格（MediaPipe Face Landmarker，首次用时懒加载；模型缺失时不可用 → 只走深度路径）。 */
    private val faceMesh by lazy { FaceMesh(app) }
    var lastFaceMs = -1L
        private set

    /** 皮肤语义分割（MediaPipe Selfie Multiclass 256×256，端侧离线；美颜只作用在皮肤掩码上）。 */
    private val skinSeg by lazy { SkinSegmenter(app) }
    var lastSkinMs = -1L
        private set
    /** 最近一次载入照片的皮肤掩码（无人像皮肤 / 模型不可用为 null）。 */
    @Volatile var skinMask: SkinMask? = null
        private set

    /** 唇红语义分割（EasyPortrait SegFormer-B0 512，端侧离线；全角度统一唇区来源）。 */
    private val lipSeg by lazy { LipSegmenter(app) }
    var lastLipMs = -1L
        private set
    /** 最近一次载入照片的唇红掩码（无人脸唇 / 模型不可用为 null）。 */
    @Volatile var lipMask: LipMask? = null
        private set

    /** 主脸 478×3 归一化关键点（贴花深度源用）；无人脸为 null。 */
    fun primaryFacePts(): FloatArray? = faceLandmarks.firstOrNull()?.pts

    /** 美颜主脸关键点：优先正面/斜角，退化到全量（大角度侧脸也能上唇色）。 */
    fun beautyFacePts(): FloatArray? =
        faceLandmarks.firstOrNull()?.pts ?: beautyFaceLandmarks.firstOrNull()?.pts

    /** 新照片分析完成（主线程回调）：编辑器据此丢弃旧美颜缓存并按当前参数重算。 */
    var onPhotoApplied: (() -> Unit)? = null

    /** 最近一次载入的照片位图（新编辑器画布直接绘制用；不回收，换图替换）。 */
    @Volatile var photoBitmap: Bitmap? = null
    /** 皮肤/唇部分割结果对应的照片；换图置空，首次用美颜时按需计算。 */
    @Volatile private var beautyAssetsFor: Bitmap? = null
    @Volatile private var beautyAssetsLoading = false

    private data class Drag(
        val kind: Int,       // 0 = 角点, 1 = 贴花
        val corner: Int,
        val uv0: Pt,
        val c0: Pt,
    )

    init {
        installDefaultDecal()
        renderer.warpLut = identityWarp
    }

    // ---------------------------------------------------------------- 派生计算

    fun rebuild() {
        val s = state
        val h = Homography.solve(s.corners)
        s.hMat = h
        s.hInv = h?.inverse
        if (h != null) {
            val (ju, jv) = Homography.jacobian(h, s.center.x, s.center.y)
            s.jacU = ju
            s.jacV = jv
            recomputeHalf()
        }
        requestRender?.invoke()
    }

    private fun recomputeHalf() {
        val s = state
        val (a, b) = Homography.decalHalf(s.hu, s.jacU, s.jacV, s.decalAspect, huMax)
        s.halfW = a
        s.halfH = b
    }

    private fun rebuildWarp() {
        val s = state
        val f = s.fold
        renderer.foldData = f?.shaderData()
        if (f != null) {
            // 折角两平面各用一套单应，不再叠弧长/曲面 LUT
            renderer.warpLut = identityWarp
            android.util.Log.i("Decal", "warp identity (fold mode)")
            requestRender?.invoke()
            return
        }
        val h = s.hMat
        val t0 = SystemClock.uptimeMillis()
        // 选源顺序：C 人脸真 3D（覆盖率够）> B 深度双向 2D > 恒等
        var src = "identity"
        var out = identityWarp
        var faceCov = -1.0
        if (h != null && faceLandmarks.isNotEmpty()) {
            val photo = renderer.photoData?.let { PhotoRgba(it.rgba, it.w, it.h) }
            val fl = FaceSurface.lut(
                faceLandmarks, h, s.center, s.halfW, s.halfH, s.rot, s.imgW, s.imgH, s.depth, photo
            )
            if (fl != null) {
                faceCov = fl.coverage
                if (fl.usable) {
                    out = WarpLutData(fl.cols, fl.rows, fl.rgba)
                    src = "face"
                }
            }
        }
        if (src != "face" && h != null) {
            val d = s.depth
            val bl = if (d != null) {
                Warp.lut2D(d, h, s.center, s.halfW, s.halfH, s.rot, s.imgW, s.imgH)
            } else null
            if (bl != null) {
                val n = bl.cols * bl.rows
                val rgba = FloatArray(n * 4)
                for (i in 0 until n) {
                    rgba[i * 4] = bl.u[i]
                    rgba[i * 4 + 1] = bl.v[i]
                    rgba[i * 4 + 2] = 1f
                }
                out = WarpLutData(bl.cols, bl.rows, rgba)
                src = "depth2d"
            }
        }
        renderer.warpLut = out
        var uMid = 1.0
        if (src != "identity") {
            val c0 = out.cols / 2
            val r0 = out.rows / 2
            val iL = (r0 * out.cols + c0 - 1) * 4
            val iR = (r0 * out.cols + c0 + 1) * 4
            uMid = ((out.rgba[iR] - out.rgba[iL]) * 0.5 * (out.cols - 1)).toDouble()
        }
        android.util.Log.i(
            "Decal",
            "warp src=$src grid=${out.cols}x${out.rows} faces=${faceLandmarks.size}" +
                (if (faceCov >= 0.0) " faceCov=%.3f".format(faceCov) else "") +
                (if (src != "identity") " uMid=%.3f".format(uMid) else "") +
                " box=(%.4f,%.4f,%.4f,%.4f,%.1f) img=%.0fx%.0f".format(
                    s.center.x, s.center.y, s.halfW, s.halfH, s.rot, s.imgW, s.imgH
                ) +
                " time=${SystemClock.uptimeMillis() - t0}ms"
        )
        requestRender?.invoke()
    }

    // ---------------------------------------------------------------- 参数

    fun setHu(v: Double) {
        state.hu = v.coerceIn(huMin, huMax)
        recomputeHalf()
        rebuildWarp()   // 贴花框大小影响 LUT 的采样范围（平面时是恒等，不重传）
        onUI?.invoke()
    }

    /** 捏合结束：大小变了，按新 half 重算 LUT。 */
    fun endPinch() {
        if (!state.hasPhoto) return
        rebuildWarp()
        onUI?.invoke()
    }

    fun setRot(v: Double) {
        state.rot = v.coerceIn(-60.0, 60.0)
        rebuildWarp()   // 旋转改变了贴花框在平面上的方向 → LUT 要重算（平面时是恒等）
        onUI?.invoke()
    }

    fun setShade(v: Double) {
        state.shade = v.coerceIn(0.0, 1.0)
        requestRender?.invoke()
        onUI?.invoke()
    }

    fun setContact(v: Double) {
        state.contact = v.coerceIn(0.0, 1.0)
        requestRender?.invoke()
        onUI?.invoke()
    }

    /** 图层混合模式（PS 全 27 种，索引见 shared BlendModes）。 */
    fun setBlend(m: Int) {
        val i = m.coerceIn(0, BlendModes.COUNT - 1)
        if (state.blend == i) return
        state.blend = i
        android.util.Log.i("Decal", "blend mode=${BlendModes.NAMES[i]} ($i)")
        requestRender?.invoke()
        onUI?.invoke()
    }

    fun setMode(m: Tool) {
        state.mode = m
        onUI?.invoke()
    }

    /** 后台算折角；过期结果按 foldGen 丢弃。 */
    private fun scheduleFoldDetect() {
        val s = state
        if (!s.hasPhoto || s.depth == null || gray == null) return
        val gen = ++foldGen
        val corners = s.corners
        Thread {
            val run = detectFoldSync(corners)
            main.post {
                if (gen != foldGen || !state.hasPhoto) return@post
                state.fold = run.geom
                foldPlanes = run.planes
                rebuild()
                rebuildWarp()
                onUI?.invoke()
            }
        }.start()
    }

    private fun detectFoldSync(corners: List<Pt>): FoldRun {
        val s = state
        return detectFoldAt(corners, s.depth, gray, s.imgW, s.imgH)
    }

    /** 折角检测（纯函数，可在后台线程调）+ 记录重算映射需要的折线/平面。 */
    private fun detectFoldAt(corners: List<Pt>, d: DepthData?, g: GrayImage?, w: Double, h: Double): FoldRun {
        if (d == null || g == null) return FoldRun(null, null)
        val r = FoldDetect.detect(d, g, w, h, corners)
        val det = r.detection
        val geom = det?.let {
            FoldGeom.split(
                corners, listOf(it.snapped.first, it.snapped.second),
                it.c1, it.c2, w, h, vp = it.vp,
            )
        }
        android.util.Log.i("Decal", "fold detect ${r.message} accepted=${geom != null}")
        val planes = if (geom != null && det != null) {
            FoldPlanes(listOf(det.snapped.first, det.snapped.second), det.c1, det.c2, det.vp)
        } else null
        return FoldRun(geom, planes)
    }

    /** 探针用：直接给四个图像像素角点（顺序 左上/右上/右下/左下），走与手拖相同的校验与重算。 */
    fun setProbeCorners(list: List<Pt>) {
        val s = state
        if (!s.hasPhoto || list.size != 4) return
        val trial = list.map { Pt(it.x.coerceIn(0.0, s.imgW), it.y.coerceIn(0.0, s.imgH)) }
        if (Homography.solve(trial) == null) {
            toast("探针角点无效")
            return
        }
        s.corners = trial
        s.fold = null
        s.autoFitted = false
        foldPlanes = null
        foldGen++
        rebuild()
        val run = detectFoldSync(trial)
        s.fold = run.geom
        foldPlanes = run.planes
        rebuildWarp()
        onUI?.invoke()
    }

    fun reset() {
        val s = state
        if (!s.hasPhoto) return
        val af = autoFold
        if (af?.geom != null && autoCorners != null) {
            // 本图自动贴合命中的是折角：四角、双单应、折线/两平面一起恢复
            s.corners = autoCorners!!
            s.fold = af.geom
            foldPlanes = af.planes
            s.autoFitted = true
            s.center = Pt(0.5, 0.5)
            s.hu = 0.30
            s.rot = 0.0
            foldGen++
            rebuild()
            rebuildWarp()
            onUI?.invoke()
            toast("已重置")
            return
        }
        // 复位回「本图自动贴合」的结果：有自动透视框就回它，没有就回整图默认框
        val auto = if (foldPlanes == null) autoCorners else null
        s.corners = auto ?: defaultCorners(s.imgW, s.imgH)
        s.autoFitted = auto != null
        s.center = Pt(0.5, 0.5)
        s.hu = 0.30
        s.rot = 0.0
        s.fold = null
        foldPlanes = null
        foldGen++
        rebuild()
        rebuildWarp()
        scheduleFoldDetect()
        onUI?.invoke()
        toast("已重置")
    }

    private fun defaultCorners(w: Double, h: Double): List<Pt> {
        val ix = w * 0.04
        val iy = h * 0.04
        return listOf(Pt(ix, iy), Pt(w - ix, iy), Pt(w - ix, h - iy), Pt(ix, h - iy))
    }

    /** 粗略偏航（鼻尖相对两侧脸缘的横向偏移 / 脸宽）；正面≈0，正侧面≈±1.4。 */
    private fun faceYawRatio(pts: FloatArray): Double {
        if (pts.size < FaceSurface.nLandmarks * 3) return 0.0
        val l = pts[234 * 3].toDouble()
        val r = pts[454 * 3].toDouble()
        val n = pts[1 * 3].toDouble()
        val w = r - l
        if (abs(w) < 1e-4) return 0.0
        return (r + l - 2.0 * n) / w
    }

    // ---------------------------------------------------------------- 载入照片 / 贴花

    fun setPhotoFromUri(uri: Uri) {
        loadPhoto(ImageDecoder.createSource(app.contentResolver, uri))
    }

    /** 测试探针用：直接读设备上的文件。 */
    fun setPhotoFromFile(path: String) {
        loadPhoto(ImageDecoder.createSource(java.io.File(path)))
    }

    /** 图层模式自动贴合识别结果：type 为 fold（折角）/ plane（单平面）/ ground（地面）；quad 为位图像素四角（TL,TR,BR,BL）。 */
    class AutoFit(val type: String, val quad: List<Pt>)

    /**
     * 对任意位图跑一遍旧版同款的自动贴合识别链：深度 → 折角 → 单平面 → 地面。
     * 不改任何状态、不碰背景照片；没有可用平面返回 null。耗时约 1~3 秒（真机），调用方放后台线程。
     */
    fun detectAutoFit(bmp: Bitmap): AutoFit? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        val t0 = SystemClock.uptimeMillis()
        val depth = try {
            depthModel.infer(bmp)
        } catch (e: Exception) {
            android.util.Log.w("Decal", "autofit depth failed", e)
            null
        } ?: return null
        val gray = try {
            buildGray(bmp)
        } catch (e: Exception) {
            android.util.Log.w("Decal", "autofit gray failed", e)
            null
        } ?: return null
        val aw = bmp.width.toDouble()
        val ah = bmp.height.toDouble()
        // 1) 折角：整图自动找真折角（与旧版同判据），成功就用折角框
        val fa = try {
            FoldDetect.auto(depth, gray, aw, ah)
        } catch (e: Exception) {
            android.util.Log.w("Decal", "autofit fold failed", e)
            null
        }
        val det = fa?.detection
        if (det != null) {
            val geom = try {
                FoldGeom.split(det.quad, listOf(det.snapped.first, det.snapped.second), det.c1, det.c2, aw, ah, vp = det.vp)
            } catch (e: Exception) {
                null
            }
            if (geom != null) {
                android.util.Log.i("Decal", "autofit fold ok ${fa.message} ${SystemClock.uptimeMillis() - t0}ms quad=${fmtQuad(det.quad)}")
                return AutoFit("fold", det.quad)
            }
        }
        // 2) 单平面透视贴合
        val pa = try {
            PlaneFit.detect(depth, aw, ah, defaultCorners(aw, ah))
        } catch (e: Exception) {
            android.util.Log.w("Decal", "autofit plane failed", e)
            null
        }
        val pf = pa?.fit
        if (pf != null) {
            android.util.Log.i("Decal", "autofit plane ok ${pa.message} ${SystemClock.uptimeMillis() - t0}ms quad=${fmtQuad(pf.quad)}")
            return AutoFit("plane", pf.quad)
        }
        // 3) 地面主平面（街景 / 桌面）
        val ga = try {
            PlaneFit.detectGround(depth, aw, ah)
        } catch (e: Exception) {
            android.util.Log.w("Decal", "autofit ground failed", e)
            null
        }
        val gf = ga?.fit
        if (gf != null) {
            android.util.Log.i("Decal", "autofit ground ok ${ga.message} ${SystemClock.uptimeMillis() - t0}ms quad=${fmtQuad(gf.quad)}")
            return AutoFit("ground", gf.quad)
        }
        android.util.Log.i(
            "Decal",
            "autofit none ${SystemClock.uptimeMillis() - t0}ms fold=${fa?.message ?: "-"} plane=${pa?.message ?: "-"} ground=${ga?.message ?: "-"}"
        )
        return null
    }

    private fun fmtQuad(q: List<Pt>): String =
        q.joinToString(";", prefix = "[", postfix = "]") { "%.1f,%.1f".format(it.x, it.y) }

    /** 曲面贴合识别结果：quad 是底图照片像素坐标的框（TL,TR,BR,BL）；occ 为可选的更高分辨率衣物轮廓蒙版（目标空间）。 */
    class SurfaceFit(val quad: List<Pt>, val lut: SurfaceLut, val occ: Bitmap? = null)

    /**
     * 人脸/头部 3D 曲面 LUT（复用 FaceSurface 披挂式）：478 点关键点 → 自适应网格 3D 弧长 LUT
     * （含轮廓 AA、五官起伏、下颌接深度、肤色判据挡衣服、接触阴影）。识别不到人脸返回 null。
     * 返回的 LUT 以「人脸框」为单位方，调用方按该框摆贴花图层。
     */
    fun detectFaceFit(bmp: Bitmap): SurfaceFit? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        val t0 = SystemClock.uptimeMillis()
        val faces = try {
            faceMesh.detect(bmp)?.map { FaceLandmarks(it.pts) }
        } catch (e: Exception) {
            android.util.Log.w("Decal", "facefit detect failed", e)
            null
        }
        if (faces.isNullOrEmpty()) {
            android.util.Log.i("Decal", "facefit none ${SystemClock.uptimeMillis() - t0}ms")
            return null
        }
        val pts = faces.first().pts
        var x0 = 1f; var y0 = 1f; var x1 = 0f; var y1 = 0f
        for (i in 0 until FaceSurface.nLandmarks) {
            val x = pts[i * 3]; val y = pts[i * 3 + 1]
            if (x < x0) x0 = x; if (x > x1) x1 = x
            if (y < y0) y0 = y; if (y > y1) y1 = y
        }
        // 左右略扩、下颌往下多留一点给脖子，和 FaceSurface 披挂式口径一致
        val cx = (x0 + x1) * 0.5
        val fw = (x1 - x0) * 1.35
        val fh = (y1 - y0) * 1.75
        val left = ((cx - fw * 0.5) * bmp.width).coerceIn(0.0, bmp.width.toDouble())
        val top = ((y0 - (y1 - y0) * 0.22) * bmp.height).coerceIn(0.0, bmp.height.toDouble())
        val right = ((cx + fw * 0.5) * bmp.width).coerceIn(left + 4.0, bmp.width.toDouble())
        val bottom = ((y0 - (y1 - y0) * 0.22) * bmp.height + fh * bmp.height).coerceIn(top + 4.0, bmp.height.toDouble())
        val quad = listOf(Pt(left, top), Pt(right, top), Pt(right, bottom), Pt(left, bottom))
        val hMat = Homography.solve(quad) ?: return null
        val depth = try { depthModel.infer(bmp) } catch (e: Exception) { null }
        val photo = try { PhotoRgba(bitmapToRgba(bmp, premultiply = false), bmp.width, bmp.height) } catch (e: Exception) { null }
        val lut = FaceSurface.lut(faces, hMat, Pt(0.5, 0.5), 0.5, 0.5, 0.0,
            bmp.width.toDouble(), bmp.height.toDouble(), depth, photo)
        android.util.Log.i("Decal", "facefit ${if (lut?.usable == true) "ok" else "reject"} ${SystemClock.uptimeMillis() - t0}ms grid=${lut?.cols}x${lut?.rows} cov=${lut?.coverage}")
        val ok = lut?.takeIf { it.usable } ?: return null
        return SurfaceFit(quad, ok)
    }

    /**
     * 身体/衣物曲面贴合（v2 细粒度）：
     *  1) 整图 clothes 掩码只用于定位衣物外接框；
     *  2) 裁出衣物区域后重新跑一次 clothes 掩码（256×256 只覆盖衣物 → 等效分辨率提升数倍）；
     *  3) 深度也在裁剪图上重跑（同一 518×686 输入覆盖更小区域 → 像素密度更高），LUT 用 65×33 更密网格；
     *  4) 另出 160×160 高分辨率衣物轮廓蒙版供渲染器逐像素裁剪（不再受 33×16 LUT 网格限制）。
     */
    fun detectClothesFit(bmp: Bitmap): SurfaceFit? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        val t0 = SystemClock.uptimeMillis()
        val rough = try {
            skinSeg.clothes(bmp)
        } catch (e: Exception) {
            android.util.Log.w("Decal", "clothesfit seg failed", e)
            null
        }
        if (rough == null || rough.alpha.isEmpty()) {
            android.util.Log.i("Decal", "clothesfit none ${SystemClock.uptimeMillis() - t0}ms")
            return null
        }
        // 整图粗掩码上的衣物外接框（x/y 各自 2%/98% 分位）
        val xs = ArrayList<Int>(); val ys = ArrayList<Int>()
        for (y in 0 until rough.h) {
            for (x in 0 until rough.w) {
                if ((rough.alpha[y * rough.w + x].toInt() and 0xFF) >= 128) { xs.add(x); ys.add(y) }
            }
        }
        if (xs.size < rough.w * rough.h * 0.02) {
            android.util.Log.i("Decal", "clothesfit too-few ${xs.size} ${SystemClock.uptimeMillis() - t0}ms")
            return null
        }
        xs.sort(); ys.sort()
        val loX = xs[(xs.size * 0.02).toInt()].toDouble() / rough.w
        val hiX = xs[(xs.size * 0.98).toInt()].toDouble() / rough.w
        val loY = ys[(ys.size * 0.02).toInt()].toDouble() / rough.h
        val hiY = ys[(ys.size * 0.98).toInt()].toDouble() / rough.h
        val leftPx = loX * bmp.width; val topPx = loY * bmp.height
        val rightPx = hiX * bmp.width; val bottomPx = hiY * bmp.height
        // 外扩 12% 当裁剪区（给裁剪图里的掩码留边），并夹在画面内
        val padX = (rightPx - leftPx) * 0.12; val padY = (bottomPx - topPx) * 0.12
        val cx0 = (leftPx - padX).toInt().coerceIn(0, bmp.width - 1)
        val cy0 = (topPx - padY).toInt().coerceIn(0, bmp.height - 1)
        val cx1 = (rightPx + padX).toInt().coerceIn(cx0 + 1, bmp.width)
        val cy1 = (bottomPx + padY).toInt().coerceIn(cy0 + 1, bmp.height)
        val cw = cx1 - cx0; val ch = cy1 - cy0
        if (cw < 24 || ch < 24) return null
        val crop = try { Bitmap.createBitmap(bmp, cx0, cy0, cw, ch) } catch (e: Exception) { null } ?: return null
        val cloth: SkinMask
        val depth: DepthData?
        try {
            cloth = try { skinSeg.clothes(crop) } catch (e: Exception) {
                android.util.Log.w("Decal", "clothesfit crop seg failed", e); null
            } ?: run {
                android.util.Log.i("Decal", "clothesfit crop-seg-none ${SystemClock.uptimeMillis() - t0}ms")
                return null
            }
            depth = try { depthModel.infer(crop) } catch (e: Exception) {
                android.util.Log.w("Decal", "clothesfit crop depth failed", e); null
            }
        } finally {
            if (!crop.isRecycled) crop.recycle()
        }
        val cwD = cw.toDouble(); val chD = ch.toDouble()
        val cropQuad = listOf(Pt(0.0, 0.0), Pt(cwD, 0.0), Pt(cwD, chD), Pt(0.0, chD))
        val hMat = Homography.solve(cropQuad) ?: return null
        val w2d = depth?.let {
            try {
                // 局部裁剪 + 更密网格（65×33）：同样输入深度下能表达更多大褶皱/凸起
                Warp.lut2D(it, hMat, Pt(0.5, 0.5), 0.5, 0.5, 0.0, cwD, chD, 65, 33)
            } catch (e: Exception) {
                android.util.Log.w("Decal", "clothesfit warp failed", e)
                null
            }
        }
        val cols = w2d?.cols ?: 65
        val rows = w2d?.rows ?: 33
        val rgba = FloatArray(cols * rows * 4)
        var occCount = 0
        for (r in 0 until rows) {
            val t = r.toDouble() / (rows - 1)
            for (c in 0 until cols) {
                val s = c.toDouble() / (cols - 1)
                val occ = cloth.sample(s.toFloat(), t.toFloat())
                if (occ > 0.5f) occCount++
                val i = r * cols + c
                rgba[i * 4] = w2d?.u?.get(i) ?: s.toFloat()
                rgba[i * 4 + 1] = w2d?.v?.get(i) ?: t.toFloat()
                rgba[i * 4 + 2] = occ
                rgba[i * 4 + 3] = 0f
            }
        }
        val cov = occCount.toDouble() / (cols * rows)
        if (cov <= 0.05) {
            android.util.Log.i("Decal", "clothesfit reject cov=${"%.3f".format(cov)} ${SystemClock.uptimeMillis() - t0}ms")
            return null
        }
        val lut = SurfaceLut(cols, rows, rgba, cov)
        // 高分辨率衣物轮廓蒙版（160×160，只覆盖裁剪区），供渲染器 DST_IN 逐像素裁剪
        val os = 160
        val op = IntArray(os * os)
        for (j in 0 until os) {
            val t = (j + 0.5f) / os
            for (i in 0 until os) {
                val s = (i + 0.5f) / os
                val a = (cloth.sample(s, t) * 255f).toInt().coerceIn(0, 255)
                op[j * os + i] = Color.argb(a, 255, 255, 255)
            }
        }
        val occBmp = Bitmap.createBitmap(os, os, Bitmap.Config.ARGB_8888)
        occBmp.setPixels(op, 0, os, 0, 0, os, os)
        val quad = listOf(Pt(cx0.toDouble(), cy0.toDouble()), Pt(cx1.toDouble(), cy0.toDouble()),
            Pt(cx1.toDouble(), cy1.toDouble()), Pt(cx0.toDouble(), cy1.toDouble()))
        android.util.Log.i(
            "Decal",
            "clothesfit ok ${SystemClock.uptimeMillis() - t0}ms grid=${cols}x${rows} cov=${"%.3f".format(cov)} " +
                "curved=${w2d != null} crop=${cw}x${ch}@${cx0},${cy0} depth=${depth?.width}x${depth?.height} occ=$os"
        )
        return SurfaceFit(quad, lut, occBmp)
    }

    private fun loadPhoto(src: ImageDecoder.Source) {
        if (busy) {
            toast("上一张还在处理，稍等")
            return
        }
        busy = true
        progressLabel = "正在读取照片…"
        progress = 5
        onUI?.invoke()
        Thread {
            val bmp = try {
                decode(src, 4096)
            } catch (e: Exception) {
                android.util.Log.w("Decal", "photo decode failed", e)
                null
            }
            if (bmp == null) {
                main.post {
                    busy = false
                    progressLabel = ""
                    progress = 0
                    toast("这张图片读不出来")
                    onUI?.invoke()
                }
                return@Thread
            }
            stage("正在分析光照…", 15)
            val w = bmp.width
            val h = bmp.height
            val photoRgba = bitmapToRgba(bmp, premultiply = false)
            val light = buildLight(bmp)
            val grayImg = buildGray(bmp)
            stage("正在估算深度…", 45)
            val tD = SystemClock.uptimeMillis()
            val depth = depthModel.infer(bmp)
            lastDepthMs = SystemClock.uptimeMillis() - tD
            val stats = depth?.let { d ->
                var mn = Float.MAX_VALUE
                var mx = -Float.MAX_VALUE
                var sum = 0.0
                for (v in d.values) {
                    if (v < mn) mn = v
                    if (v > mx) mx = v
                    sum += v
                }
                "min=%.3f max=%.3f mean=%.3f".format(mn, mx, sum / d.values.size)
            }
            android.util.Log.i(
                "Decal",
                "depth infer ${lastDepthMs}ms ok=${depth != null} $stats " +
                    "avail=${depthModel.isAvailable} err=${depthModel.initError} " +
                    "dims=${depth?.width}x${depth?.height}"
            )
            stage("正在识别人像…", 65)
            val tFace = SystemClock.uptimeMillis()
            val detected = try {
                faceMesh.detect(bmp)
            } catch (e: Exception) {
                android.util.Log.w("Decal", "face detect failed", e)
                null
            }
            lastFaceMs = SystemClock.uptimeMillis() - tFace
            // 贴花只挡接近正侧面（|偏航比| > 1.35 约 >70°）；美颜保留全量关键点
            val yaw = detected.orEmpty().map { faceYawRatio(it.pts) }
            val allFaceList = detected.orEmpty().map { FaceLandmarks(it.pts) }
            val faceList = allFaceList.filterIndexed { i, _ -> abs(yaw[i]) <= FACE_YAW_MAX }
            android.util.Log.i(
                "Decal",
                "face infer ${lastFaceMs}ms raw=${detected?.size ?: -1} kept=${faceList.size} " +
                    "yaw=[${yaw.joinToString(",") { "%.2f".format(it) }}] " +
                    "avail=${faceMesh.isAvailable} err=${faceMesh.initError}"
            )
            stage("正在匹配画面透视…", 82)
            val defaultQuad = defaultCorners(w.toDouble(), h.toDouble())
            val aw = w.toDouble()
            val ah = h.toDouble()
            var foldRun = FoldRun(null, null)
            var autoQuad: List<Pt>? = null
            if (depth != null && grayImg != null) {
                // 判断链：先判折角（整图自动找真折角 → FoldGeom 双单应），没有折角再走单平面透视贴合
                val tF = SystemClock.uptimeMillis()
                val fa = FoldDetect.auto(depth, grayImg, aw, ah)
                val det = fa.detection
                val geom = det?.let {
                    FoldGeom.split(
                        it.quad, listOf(it.snapped.first, it.snapped.second),
                        it.c1, it.c2, aw, ah, vp = it.vp,
                    )
                }
                android.util.Log.i(
                    "Decal",
                    "auto fold ${if (geom != null) "ok" else "reject"} ${fa.message} ${SystemClock.uptimeMillis() - tF}ms" +
                        (det?.let {
                            " quad=[%s] seg=[%.1f,%.1f;%.1f,%.1f]".format(
                                it.quad.joinToString(";") { p -> "%.1f,%.1f".format(p.x, p.y) },
                                it.snapped.first.x, it.snapped.first.y,
                                it.snapped.second.x, it.snapped.second.y,
                            )
                        } ?: "")
                )
                if (geom != null && det != null) {
                    foldRun = FoldRun(
                        geom,
                        FoldPlanes(listOf(det.snapped.first, det.snapped.second), det.c1, det.c2, det.vp),
                    )
                    autoQuad = det.quad
                } else {
                    val tP = SystemClock.uptimeMillis()
                    val pa = PlaneFit.detect(depth, aw, ah, defaultQuad)
                    android.util.Log.i(
                        "Decal",
                        "auto plane ${if (pa.fit != null) "ok" else "reject"} ${pa.message} ${SystemClock.uptimeMillis() - tP}ms" +
                            (pa.fit?.quad?.joinToString(";", prefix = " quad=[", postfix = "]") {
                                "%.1f,%.1f".format(it.x, it.y)
                            } ?: "")
                    )
                    autoQuad = pa.fit?.quad
                    if (autoQuad == null) {
                        // 街道/桌面这类地平线入画的多平面场景：单平面 PlaneFit 会拒，退到「地面主平面」
                        val tG = SystemClock.uptimeMillis()
                        val ga = PlaneFit.detectGround(depth, aw, ah)
                        android.util.Log.i(
                            "Decal",
                            "auto ground ${if (ga.fit != null) "ok" else "reject"} ${ga.message} ${SystemClock.uptimeMillis() - tG}ms"
                        )
                        autoQuad = ga.fit?.quad
                    }
                }
            }
            stage("正在准备画布…", 96)
            main.post {
                photoBitmap = bmp
                applyPhoto(photoRgba, w, h, light, depth, grayImg, faceList, allFaceList, foldRun, autoQuad)
                busy = false
                progressLabel = ""
                progress = 0
                onUI?.invoke()
            }
        }.start()
    }

    private fun applyPhoto(
        photoRgba: ByteArray, w: Int, h: Int, light: LightData, depth: DepthData?,
        grayImg: GrayImage?, faceList: List<FaceLandmarks>, allFaceList: List<FaceLandmarks>,
        foldRun: FoldRun, autoQuad: List<Pt>?,
    ) {
        val s = state
        val wasPhoto = s.hasPhoto   // 换图保留「贴花」模式，否则拖贴花又没反应
        gray = grayImg
        faceLandmarks = faceList
        beautyFaceLandmarks = allFaceList
        skinMask = null
        lipMask = null
        beautyAssetsFor = null
        renderer.occlData = null
        foldGen++
        s.fold = foldRun.geom
        foldPlanes = foldRun.planes
        autoCorners = autoQuad
        autoFold = if (foldRun.geom != null && autoQuad != null) foldRun else null
        s.autoFitted = autoQuad != null
        s.imgW = w.toDouble()
        s.imgH = h.toDouble()
        s.anchor = LightField.anchorRef(light.blur)
        android.util.Log.i("Decal", "light anchor=%.3f low=%dx%d".format(s.anchor, light.w, light.h))
        renderer.photoData = ImgData(w, h, photoRgba)
        renderer.lightData = ImgData(light.w, light.h, light.rgba)

        drag = null
        s.corners = autoQuad ?: defaultCorners(s.imgW, s.imgH)
        s.center = Pt(0.5, 0.5)
        s.hu = 0.30
        s.rot = 0.0
        if (!wasPhoto) s.mode = Tool.CORNER
        s.depth = depth
        s.showingDepth = false   // 换图就退回照片，别让人以为照片变黑白了
        renderer.depthPreviewData = depth?.let { buildDepthPreview(it) }
        s.hasPhoto = true
        rebuild()
        rebuildWarp()
        onPhotoApplied?.invoke()
        onUI?.invoke()
    }

    /** 当前照片的皮肤/唇部分割是否已算好（同一张照片只算一次；换图自动失效）。 */
    val beautyAssetsReady: Boolean get() = photoBitmap != null && beautyAssetsFor === photoBitmap

    /** 首次用到美颜时才跑皮肤/唇部分割，避免每张照片都付两个模型的开销。 */
    fun ensureBeautyAssets(onDone: (() -> Unit)? = null) {
        if (photoBitmap == null) return
        if (beautyAssetsReady) {
            onDone?.let { main.post(it) }
            return
        }
        if (beautyAssetsLoading) return
        beautyAssetsLoading = true
        Thread {
            try {
                ensureBeautyAssetsSync()
            } finally {
                beautyAssetsLoading = false
                onDone?.let { main.post(it) }
            }
        }.start()
    }

    /** 导出在后台线程调用：同步补齐美颜掩码，保证与预览同口径。 */
    fun ensureBeautyAssetsSync() {
        val bmp = photoBitmap ?: return
        if (beautyAssetsFor === bmp) return
        synchronized(this) {
            if (beautyAssetsFor === bmp) return
            val b = photoBitmap ?: return
            val a = analyzeBeautySync(b, beautyFaceLandmarks.firstOrNull()?.pts)
            if (photoBitmap === b && a != null) {
                skinMask = a.skin
                lipMask = a.lip
                beautyAssetsFor = b
            }
        }
    }

    /** 任意位图的人像分析结果（皮肤 / 唇部掩码 + 478 点人脸关键点）。 */
    class BeautyAnalysis(val skin: SkinMask?, val lip: LipMask?, val facePts: FloatArray?)

    /** 对任意位图同步跑一次皮肤/唇部分割 + 人脸关键点（导入图片图层走这条，不碰背景照片状态）。 */
    fun analyzeBeautySync(bmp: Bitmap, facePts: FloatArray?): BeautyAnalysis? {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return null
        val tSkin = SystemClock.uptimeMillis()
        val skin = try {
            skinSeg.skin(bmp)
        } catch (e: Exception) {
            android.util.Log.w("Decal", "skin seg failed", e)
            null
        }
        lastSkinMs = SystemClock.uptimeMillis() - tSkin
        val tLip = SystemClock.uptimeMillis()
        val lip = try {
            lipSeg.lips(bmp, facePts)
        } catch (e: Exception) {
            android.util.Log.w("Decal", "lip seg failed", e)
            null
        }
        lastLipMs = SystemClock.uptimeMillis() - tLip
        android.util.Log.i(
            "Decal",
            "beauty analyze skin=${skin != null} (${lastSkinMs}ms) lip=${lip != null} (${lastLipMs}ms) " +
                "skinAvail=${skinSeg.isAvailable} lipAvail=${lipSeg.isAvailable}"
        )
        return BeautyAnalysis(skin, lip, facePts)
    }

    /** 对一张图片图层位图做完整人像分析（人脸关键点 → 皮肤/唇部分割），失败返回 null。 */
    fun analyzeLayerBeauty(bmp: Bitmap): BeautyAnalysis? {
        val pts = try {
            faceMesh.detect(bmp)?.firstOrNull()?.pts
        } catch (e: Exception) {
            android.util.Log.w("Decal", "layer face detect failed", e)
            null
        }
        return analyzeBeautySync(bmp, pts)
    }

    /** 遮挡开关（对应 iOS Editor.toggleOcclusion）。没有分割结果时说清楚，否则像坏了。 */
    fun toggleOcclusion() {
        val s = state
        if (!s.hasPhoto) return
        if (renderer.occlData == null) {
            toast(
                if (occlusion.isAvailable) "这张照片没分出前景，遮挡用不了"
                else "前景模型加载失败：${occlusion.initError ?: "未知原因"}"
            )
            return
        }
        s.occlEnabled = !s.occlEnabled
        if (s.occlEnabled) toast("遮挡已开 · 被前景挡住的部分不画")
        requestRender?.invoke()
        onUI?.invoke()
    }

    /**
     * 探针用合成遮挡 mask（对应 iOS Editor.setProbeOcclusion）：
     * 左半全黑（挡住）、右半全白（可画）。真模型的 mask 不可控，用它单独验 shader 那段逻辑。
     */
    fun setProbeOcclusion() {
        val w = 64
        val h = 64
        val px = ByteArray(w * h * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = if (x < w / 2) 0 else 255
                val o = (y * w + x) * 4
                px[o] = v.toByte(); px[o + 1] = v.toByte(); px[o + 2] = v.toByte()
                px[o + 3] = (-1).toByte()
            }
        }
        renderer.occlData = ImgData(w, h, px)
        state.occlEnabled = true
        requestRender?.invoke()
        onUI?.invoke()
    }

    /**
     * 深度图 → 预览灰度（只在可视化时做 min/max 拉伸；Warp 计算绝不能用拉伸后的值，
     * 否则几乎全平的照片会被拉出满幅假曲率）。近处亮：模型 1 = 近，不用反相。
     */
    private fun buildDepthPreview(d: DepthData): ImgData? {
        val n = d.width * d.height
        if (d.width <= 0 || d.height <= 0 || d.values.size < n) return null
        var mn = Float.MAX_VALUE
        var mx = -Float.MAX_VALUE
        for (i in 0 until n) {
            val v = d.values[i]
            if (v < mn) mn = v
            if (v > mx) mx = v
        }
        val span = maxOf(mx - mn, 1e-5f)
        val px = ByteArray(n * 4)
        for (i in 0 until n) {
            val g = (((d.values[i] - mn) / span) * 255f).roundToInt().coerceIn(0, 255).toByte()
            val o = i * 4
            px[o] = g; px[o + 1] = g; px[o + 2] = g; px[o + 3] = (-1).toByte()
        }
        return ImgData(d.width, d.height, px)
    }

    /** 深度可视化开关（对应 iOS Editor.toggleDepth）。 */
    fun toggleDepth() {
        val s = state
        if (!s.hasPhoto) return
        if (renderer.depthPreviewData == null) {
            toast(
                if (depthModel.isAvailable) "这张照片算不出深度"
                else "深度模型加载失败：${depthModel.initError ?: "未知原因"}"
            )
            return
        }
        s.showingDepth = !s.showingDepth
        if (s.showingDepth) toast("深度预览 · 亮＝近 暗＝远，导出时仍是正常照片")
        requestRender?.invoke()
        onUI?.invoke()
    }

    fun setDecalFromUri(uri: Uri) {
        loadDecal(ImageDecoder.createSource(app.contentResolver, uri))
    }

    fun setDecalFromFile(path: String) {
        loadDecal(ImageDecoder.createSource(java.io.File(path)))
    }

    private fun loadDecal(src: ImageDecoder.Source) {
        if (busy) {
            toast("上一张还在处理，稍等")
            return
        }
        busy = true
        progressLabel = "正在读取贴图…"
        progress = 20
        onUI?.invoke()
        Thread {
            val bmp = try {
                decode(src, 2048)
            } catch (e: Exception) {
                android.util.Log.w("Decal", "decal decode failed", e)
                null
            }
            if (bmp == null) {
                main.post {
                    busy = false
                    progressLabel = ""
                    progress = 0
                    toast("这张贴图读不出来")
                    onUI?.invoke()
                }
                return@Thread
            }
            val w = bmp.width
            val h = bmp.height
            stage("正在处理贴图…", 70)
            val src = IntArray(w * h)
            bmp.getPixels(src, 0, w, 0, 0, w, h)
            bmp.recycle()
            val rgba = decalRgba(src, w, h, removeBlack = false)
            main.post {
                decalSrc = src
                decalSrcW = w
                decalSrcH = h
                state.decalBlackRemoved = false
                state.decalIsText = false
                state.decalAspect = h.toDouble() / w
                renderer.decalData = ImgData(w, h, rgba)
                recomputeHalf()
                rebuildWarp()
                requestRender?.invoke()
                busy = false
                progressLabel = ""
                progress = 0
                onUI?.invoke()
                toast("贴图已替换")
            }
        }.start()
    }

    /** 手动「去黑」（底栏 chip）：点一次去掉贴图的均匀黑底，再点一次恢复原图。不自动执行。 */
    fun toggleBlackBg() {
        val s = state
        if (s.decalBlackRemoved) {
            val px = decalSrc
            if (px != null) {
                renderer.decalData = ImgData(decalSrcW, decalSrcH, decalRgba(px, decalSrcW, decalSrcH, removeBlack = false))
                requestRender?.invoke()
            }
            s.decalBlackRemoved = false
            onUI?.invoke()
            toast("已恢复原贴图")
            return
        }
        val px = decalSrc
        if (px == null) {
            toast("当前没有可处理的贴图")
            return
        }
        val mask = blackBgMask(px, decalSrcW, decalSrcH)
        if (mask == null) {
            toast("这张贴图没有识别到黑底（只处理四边均匀的近黑背景）")
            return
        }
        val rgba = decalRgba(px, decalSrcW, decalSrcH, removeBlack = true, preMask = mask)
        renderer.decalData = ImgData(decalSrcW, decalSrcH, rgba)
        s.decalBlackRemoved = true
        android.util.Log.i("Decal", "decal removeBlack ok ${decalSrcW}x${decalSrcH}")
        requestRender?.invoke()
        onUI?.invoke()
        toast("已去掉黑色背景 · 再点「去黑」可恢复")
    }

    /**
     * 用「文字」生成贴花图（透明底；填充单色/渐变 + 描边单色/渐变）并替换贴花纹理。
     * 画布尺寸按文字自适应（2× 超采样，长文自动换行/缩字号），比例回填 decalAspect 供半宽半高计算。
     */
    fun applyTextDecal(style: TextDecalStyle) {
        val s = state
        val st = style.copy().also { it.text = it.text.trim() }
        if (st.text.isEmpty()) {
            toast("请输入文字")
            return
        }
        val bmp = TextDecal.render(st) ?: run {
            toast("文字渲染失败（内容太长或字号异常）")
            return
        }
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        val rgba = decalRgba(px, w, h, removeBlack = false)
        textStyle = st.copy()
        decalSrc = px
        decalSrcW = w
        decalSrcH = h
        s.decalBlackRemoved = false
        s.decalIsText = true
        s.decalAspect = h.toDouble() / w
        renderer.decalData = ImgData(w, h, rgba)
        recomputeHalf()
        rebuildWarp()
        requestRender?.invoke()
        onUI?.invoke()
        android.util.Log.i(
            "Decal",
            "text decal ${w}x${h} size=%.1f fill=%d #%06X..#%06X stroke=%d #%06X..#%06X w=%.1f".format(
                st.fontSize, st.fillMode,
                0xFFFFFF and st.fillColor, 0xFFFFFF and st.fillColor2,
                st.strokeMode, 0xFFFFFF and st.strokeColor, 0xFFFFFF and st.strokeColor2, st.strokeWidth,
            ),
        )
        toast("文字贴花已应用")
    }

    private fun installDefaultDecal() {
        val w = 1024
        val h = 340
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val pad = 8f
        val r = 40f
        val rect = RectF(pad, pad, w - pad, h - pad)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(245, 13, 150, 175)
            style = Paint.Style.FILL
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(230, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 7f
        }
        c.drawRoundRect(rect, r, r, fill)
        c.drawRoundRect(rect, r, r, stroke)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 152f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val fm = tp.fontMetrics
        val baseline = h / 2f - (fm.ascent + fm.descent) / 2f + 8f
        c.drawText("MAX", w / 2f, baseline, tp)
        state.decalAspect = h.toDouble() / w
        state.decalIsText = false
        renderer.decalData = ImgData(w, h, bitmapToRgba(bmp, premultiply = true))
        bmp.recycle()
    }

    // ---------------------------------------------------------------- 手势

    fun touchStart(x: Double, y: Double) {
        val s = state
        if (!s.hasPhoto || s.hMat == null) return
        val ip = s.toImage(x, y)

        // 「贴花」模式先判贴花：命中在 uv 空间（不画四角框，贴花随折角弯曲后直线框跟不上）。
        // 必须先于角点判定：小框时贴花离四个角点很近，角点先判定会把「拖贴花」变成「抓角点」，
        // 手一落最近角就跳到手指下，整个区域选框被拽偏几十上百像素。
        // 手柄在贴花外时仍可随时抓（走下面的角点分支）。
        if (s.mode == Tool.DECAL) {
            val uv0 = s.fold?.imageToUv(ip) ?: s.hInv?.map(ip.x, ip.y)
            if (uv0 != null) {
                val du = uv0.x - s.center.x
                val dv = uv0.y - s.center.y
                val rad = s.rot * Math.PI / 180.0
                val lx = du * cos(rad) + dv * sin(rad)
                val ly = -du * sin(rad) + dv * cos(rad)
                if (abs(lx) <= s.halfW && abs(ly) <= s.halfH) {
                    drag = Drag(1, -1, uv0, s.center)
                    return
                }
            }
        }

        // 角点命中半径 = 24dp（可见手柄 r=12dp，48dp 触控目标）。
        // 以前是 44dp=121px：小框（~190px 宽）里整块贴花都在半径内，点哪都抓角。
        var bi = -1
        var bd = Double.MAX_VALUE
        s.corners.forEachIndexed { i, c ->
            val d = hypot(c.x - ip.x, c.y - ip.y)
            if (d < bd) {
                bd = d
                bi = i
            }
        }
        val (k, _, _) = s.layout()
        if (bd * k <= 24.0 * app.resources.displayMetrics.density) {
            drag = Drag(0, bi, Pt(0.0, 0.0), Pt(0.0, 0.0))
        }
    }

    fun touchMove(x: Double, y: Double) {
        val d = drag ?: return
        val s = state
        val ip = s.toImage(x, y)

        if (d.kind == 0) {
            val i = d.corner
            if (i !in s.corners.indices) return
            val nc = Pt(ip.x.coerceIn(0.0, s.imgW), ip.y.coerceIn(0.0, s.imgH))
            val trial = s.corners.toMutableList()
            trial[i] = nc
            // 两个角拖到一起/三点共线 → 单应无解 → 拒绝这次移动，角停在上一帧有效位置
            if (Homography.solve(trial) == null) return
            s.corners = trial
            // 有已检出的折角时沿用它的折线与两平面，按新框同步重算映射 → 拖动中贴花连续折弯，
            // 不用先退回单应平面、松手再等异步识别（那会「一拖就变形跳一下」）。
            val f = foldPlanes?.let { p -> FoldGeom.split(trial, p.seg, p.c1, p.c2, s.imgW, s.imgH, vp = p.vp) }
            s.fold = f
            renderer.foldData = f?.shaderData()
            foldGen++
            rebuild()
            onUI?.invoke()
        } else {
            val uv1 = s.fold?.imageToUv(ip) ?: s.hInv?.map(ip.x, ip.y) ?: return
            val nx = (d.c0.x + uv1.x - d.uv0.x).coerceIn(-0.2, 1.2)
            val ny = (d.c0.y + uv1.y - d.uv0.y).coerceIn(-0.2, 1.2)
            s.center = Pt(nx, ny)
            val h = s.hMat ?: return
            val (ju, jv) = Homography.jacobian(h, nx, ny)
            s.jacU = ju
            s.jacV = jv
            recomputeHalf()
            requestRender?.invoke()
            onUI?.invoke()
        }
    }

    fun touchEnd() {
        val wasCorner = drag?.kind == 0
        if (drag == null) return
        drag = null
        // 光照基准是整张照片的参考白（载图算一次），拖动不改锚点，只重算弧长 LUT
        rebuildWarp()
        // 折角在拖动中已随框更新（split 成功）就保留；只有折角丢失时才重新完整识别
        if (wasCorner && state.fold == null) scheduleFoldDetect()
        onUI?.invoke()
    }

    fun pinch(scaleFactor: Double) {
        val s = state
        if (!s.hasPhoto || s.hMat == null) return
        // 捏合开始：取消单指拖动
        if (drag != null) drag = null
        s.hu = (s.hu * scaleFactor).coerceIn(huMin, huMax)
        recomputeHalf()
        requestRender?.invoke()
        onUI?.invoke()
    }

    // ---------------------------------------------------------------- 导出保存

    fun exportAndSave() {
        if (busy) return
        val s = state
        if (!s.hasPhoto || s.hInv == null) {
            toast("还没有照片或四个角无效")
            return
        }
        val enqueue = exportOnGl
        if (enqueue == null) {
            toast("导出失败")
            return
        }
        busy = true
        progressLabel = ""   // 导出不显示载图进度条，只让「保存」变 …
        onUI?.invoke()
        val t0 = SystemClock.uptimeMillis()
        enqueue { bmp ->
            if (bmp == null) {
                busy = false
                toast("导出失败")
                onUI?.invoke()
                return@enqueue
            }
            Thread {
                val ok = saveJpeg(bmp)
                val ms = SystemClock.uptimeMillis() - t0
                main.post {
                    busy = false
                    toast(if (ok) "已存入相册 · ${ms}ms" else "保存失败")
                    onUI?.invoke()
                }
            }.start()
        }
    }

    private fun saveJpeg(bmp: Bitmap): Boolean {
        return try {
            val resolver = app.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "xiuge_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/XiuGeXiaoTu")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            } ?: return false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } catch (e: Exception) {
            false
        }
    }

    // ---------------------------------------------------------------- 平台胶水

    private fun toast(msg: String) {
        onToast?.invoke(msg)
    }

    private class LightData(val rgba: ByteArray, val w: Int, val h: Int, val blur: DoubleArray)

    /** 灰度图（折角识别的边缘吸附用）：最长边 1280，亮度系数与 PIL convert("L") 一致。 */
    private fun buildGray(bmp: Bitmap): GrayImage {
        val maxSide = 1280
        val m = maxOf(bmp.width, bmp.height)
        val small = if (m > maxSide) {
            val sc = maxSide.toDouble() / m
            Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * sc).toInt().coerceAtLeast(1),
                (bmp.height * sc).toInt().coerceAtLeast(1),
                true,
            )
        } else bmp
        val w = small.width
        val h = small.height
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val data = FloatArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            data[i] = (0.299 * ((c ushr 16) and 0xFF) +
                0.587 * ((c ushr 8) and 0xFF) +
                0.114 * (c and 0xFF)).toFloat()
        }
        if (small !== bmp) small.recycle()
        return GrayImage(data, w, h)
    }

    /** 低频光照场：缩到 128px 宽 → 亮度 → 3×3 模糊 → RGBA 灰度纹理 + 模糊后数组（锚点口径）。 */
    private fun buildLight(bmp: Bitmap): LightData {
        val lw = LightField.lowW
        val lh = LightField.lowH(bmp.width.toDouble(), bmp.height.toDouble())
        val small = Bitmap.createScaledBitmap(bmp, lw, lh, true)
        val px = IntArray(lw * lh)
        small.getPixels(px, 0, lw, 0, 0, lw, lh)
        if (small !== bmp) small.recycle()

        val lum = DoubleArray(lw * lh)
        for (i in px.indices) {
            val c = px[i]
            lum[i] = (0.2126 * ((c ushr 16) and 0xFF) +
                0.7152 * ((c ushr 8) and 0xFF) +
                0.0722 * (c and 0xFF)) / 255.0
        }
        val blur = LightField.blur3x3(lum, lw, lh)
        val out = ByteArray(lw * lh * 4)
        for (i in blur.indices) {
            val v = (blur[i] * 255.0).roundToInt().coerceIn(0, 255).toByte()
            out[i * 4] = v
            out[i * 4 + 1] = v
            out[i * 4 + 2] = v
            out[i * 4 + 3] = 255.toByte()
        }
        return LightData(out, lw, lh, blur)
    }

    /** ImageDecoder 解码：自动应用 EXIF 方向，最长边压到 maxPixel。 */
    private fun decode(src: ImageDecoder.Source, maxPixel: Int): Bitmap? {
        return ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val mx = maxOf(w, h)
            if (mx > maxPixel) {
                val f = maxPixel.toFloat() / mx
                decoder.setTargetSize(
                    (w * f).roundToInt().coerceAtLeast(1),
                    (h * f).roundToInt().coerceAtLeast(1)
                )
            }
        }
    }

    /**
     * 贴图原始 ARGB 像素 → 预乘 RGBA 字节（上到下）。
     * removeBlack=true 时把 preMask（手动「去黑」算好的黑底掩码）像素 alpha 置 0；
     * 否则原样输出（透明 PNG 的 alpha 仍然保留）。
     */
    private fun decalRgba(
        src: IntArray, w: Int, h: Int, removeBlack: Boolean, preMask: BooleanArray? = null,
    ): ByteArray {
        val n = w * h
        val bg = if (!removeBlack) null else preMask ?: blackBgMask(src, w, h)
        val out = ByteArray(n * 4)
        var o = 0
        for (i in 0 until n) {
            val c = src[i]
            val a = if (bg != null && bg[i]) 0 else ((c ushr 24) and 0xFF)
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            // 预乘（shader 里 dt.rgb /= dt.a 还原直通色）
            out[o] = ((r * a + 127) / 255).toByte()
            out[o + 1] = ((g * a + 127) / 255).toByte()
            out[o + 2] = ((b * a + 127) / 255).toByte()
            out[o + 3] = a.toByte()
            o += 4
        }
        return out
    }

    /**
     * 找「均匀黑底」的掩码：四边 ≥85% 是近黑低饱和像素（且原图本身不透明）才返回 true 掩码。
     * 泛洪只从四边进入、只穿过近黑像素；去掉面积占比不在 3%~92% 的异常情况（全黑/主体太小）。
     */
    private fun blackBgMask(src: IntArray, w: Int, h: Int): BooleanArray? {
        if (w < 16 || h < 16) return null
        val n = w * h
        // 已经有成片透明像素的 PNG 不处理（避免把已透明的图再报一次「去了黑底」）
        var transparent = 0
        for (i in 0 until n) if (((src[i] ushr 24) and 0xFF) < 250) transparent++
        if (transparent > n / 20) return null

        fun isDark(c: Int): Boolean {
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val mx = maxOf(r, g, b)
            val mn = minOf(r, g, b)
            return mx <= 40 && mx - mn <= 26
        }

        var border = 0
        var dark = 0
        for (x in 0 until w) {
            border += 2
            if (isDark(src[x])) dark++
            if (isDark(src[(h - 1) * w + x])) dark++
        }
        for (y in 1 until h - 1) {
            border += 2
            if (isDark(src[y * w])) dark++
            if (isDark(src[y * w + w - 1])) dark++
        }
        if (border == 0 || dark.toDouble() / border < 0.85) return null

        val mask = BooleanArray(n)
        val stack = IntArray(n)
        var sp = 0
        fun seed(x: Int, y: Int) {
            val i = y * w + x
            if (!mask[i] && isDark(src[i])) {
                mask[i] = true
                stack[sp++] = i
            }
        }
        for (x in 0 until w) {
            seed(x, 0)
            seed(x, h - 1)
        }
        for (y in 1 until h - 1) {
            seed(0, y)
            seed(w - 1, y)
        }
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w
            val y = i / w
            if (x > 0) {
                val j = i - 1
                if (!mask[j] && isDark(src[j])) {
                    mask[j] = true; stack[sp++] = j
                }
            }
            if (x < w - 1) {
                val j = i + 1
                if (!mask[j] && isDark(src[j])) {
                    mask[j] = true; stack[sp++] = j
                }
            }
            if (y > 0) {
                val j = i - w
                if (!mask[j] && isDark(src[j])) {
                    mask[j] = true; stack[sp++] = j
                }
            }
            if (y < h - 1) {
                val j = i + w
                if (!mask[j] && isDark(src[j])) {
                    mask[j] = true; stack[sp++] = j
                }
            }
        }
        var cnt = 0
        for (m in mask) if (m) cnt++
        val frac = cnt.toDouble() / n
        if (frac < 0.03 || frac > 0.92) return null
        return mask
    }

    /**
     * Bitmap → RGBA 字节（上到下）。
     * premultiply=true 时乘 alpha —— 与 iOS CGImage 预乘一致，shader 的 dt.rgb /= dt.a 直接复用。
     * getPixels 返回非预乘 ARGB。
     */
    private fun bitmapToRgba(bmp: Bitmap, premultiply: Boolean): ByteArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val out = ByteArray(w * h * 4)
        var o = 0
        for (c in px) {
            val a = (c ushr 24) and 0xFF
            var r = (c ushr 16) and 0xFF
            var g = (c ushr 8) and 0xFF
            var b = c and 0xFF
            if (premultiply) {
                r = (r * a + 127) / 255
                g = (g * a + 127) / 255
                b = (b * a + 127) / 255
            }
            out[o] = r.toByte()
            out[o + 1] = g.toByte()
            out[o + 2] = b.toByte()
            out[o + 3] = a.toByte()
            o += 4
        }
        return out
    }
}
