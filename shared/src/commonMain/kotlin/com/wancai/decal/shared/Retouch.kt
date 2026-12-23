package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * 人像美颜与五官微调参数（全部 0..1 归一化，0 = 不处理）。
 *
 * 非破坏性：只保存参数，原图始终不动；预览与导出都按参数实时重算。
 *  - 肤色类：smooth 磨皮 / whiten 美白提亮 / even 匀肤（压肤色色偏）
 *  - 换肤/换唇：skinTone 肤色预设 + skinToneStrength 强度 / lipColor 纯色 ARGB + lipColorStrength 强度
 *  - 五官类：faceSlim 瘦脸 / eyeSize 大眼 / noseSlim 瘦鼻 / lipFull 丰唇 / browLift 提眉
 *
 * 对应界面：「美颜与五官」面板。取值上限故意克制（不追求网红蛇精脸），保证自然。
 */
data class RetouchParams(
    val smooth: Float = 0f,
    val whiten: Float = 0f,
    val even: Float = 0f,
    val faceSlim: Float = 0f,
    val eyeSize: Float = 0f,
    val noseSlim: Float = 0f,
    val lipFull: Float = 0f,
    val browLift: Float = 0f,
    /** 肤色预设 id：0=原肤，1..6 见 SkinTones。 */
    val skinTone: Int = 0,
    /** 换肤色强度 0..1（skinTone=0 时不生效）。 */
    val skinToneStrength: Float = 0f,
    /** 纯色唇色 ARGB（0 = 不改唇色）。 */
    val lipColor: Int = 0,
    /** 换唇色强度 0..1（lipColor=0 时不生效）。 */
    val lipColorStrength: Float = 0f,
) {
    val hasColor: Boolean get() = (skinTone != 0 && skinToneStrength > 0f) || (lipColor != 0 && lipColorStrength > 0f)
    val hasTone: Boolean get() = smooth > 0f || whiten > 0f || even > 0f || hasColor
    val hasShape: Boolean get() = faceSlim > 0f || eyeSize > 0f || noseSlim > 0f || lipFull > 0f || browLift > 0f
    val isIdentity: Boolean get() = !hasTone && !hasShape

    fun clamped(): RetouchParams = RetouchParams(
        smooth = smooth.coerceIn(0f, 1f),
        whiten = whiten.coerceIn(0f, 1f),
        even = even.coerceIn(0f, 1f),
        faceSlim = faceSlim.coerceIn(0f, 1f),
        eyeSize = eyeSize.coerceIn(0f, 1f),
        noseSlim = noseSlim.coerceIn(0f, 1f),
        lipFull = lipFull.coerceIn(0f, 1f),
        browLift = browLift.coerceIn(0f, 1f),
        skinTone = skinTone,
        skinToneStrength = skinToneStrength.coerceIn(0f, 1f),
        lipColor = lipColor,
        lipColorStrength = lipColorStrength.coerceIn(0f, 1f),
    )

    /** 按面板 which 键改单个参数（滑杆 0..100 → 0..1）。 */
    fun with(which: String, v: Float): RetouchParams {
        val x = v.coerceIn(0f, 1f)
        return when (which) {
            "smooth" -> copy(smooth = x)
            "whiten" -> copy(whiten = x)
            "even" -> copy(even = x)
            "faceSlim" -> copy(faceSlim = x)
            "eyeSize" -> copy(eyeSize = x)
            "noseSlim" -> copy(noseSlim = x)
            "lipFull" -> copy(lipFull = x)
            "browLift" -> copy(browLift = x)
            "skinToneStrength" -> copy(skinToneStrength = x)
            "lipColorStrength" -> copy(lipColorStrength = x)
            else -> this
        }
    }

    /** 选肤色预设；id=0 还原原肤并清零强度。 */
    fun withSkinTone(id: Int, strength: Float? = null): RetouchParams =
        if (id == 0) copy(skinTone = 0, skinToneStrength = 0f)
        else copy(skinTone = id, skinToneStrength = (strength ?: if (skinTone == 0) 0.8f else skinToneStrength).coerceIn(0f, 1f))

    /** 选纯色唇色；argb=0 还原原唇并清零强度。 */
    fun withLipColor(argb: Int, strength: Float? = null): RetouchParams =
        if (argb == 0) copy(lipColor = 0, lipColorStrength = 0f)
        else copy(lipColor = argb, lipColorStrength = (strength ?: if (lipColor == 0) 0.75f else lipColorStrength).coerceIn(0f, 1f))

    fun value(which: String): Float = when (which) {
        "smooth" -> smooth
        "whiten" -> whiten
        "even" -> even
        "faceSlim" -> faceSlim
        "eyeSize" -> eyeSize
        "noseSlim" -> noseSlim
        "lipFull" -> lipFull
        "browLift" -> browLift
        "skinToneStrength" -> skinToneStrength
        "lipColorStrength" -> lipColorStrength
        else -> 0f
    }

    companion object {
        val NONE = RetouchParams()
        /** 原生：只做极轻的肤色整理，像天生好皮。 */
        val ORIGINAL = RetouchParams(smooth = 0.18f, whiten = 0.08f, even = 0.12f)
        /** 自然：日常人像推荐，肤色 + 轻微轮廓。 */
        val NATURAL = RetouchParams(smooth = 0.36f, whiten = 0.18f, even = 0.26f, faceSlim = 0.20f, eyeSize = 0.14f, noseSlim = 0.08f)
        /** 精致：完整一轮，变化可见但不过火。 */
        val FINE = RetouchParams(smooth = 0.56f, whiten = 0.30f, even = 0.44f, faceSlim = 0.40f, eyeSize = 0.34f, noseSlim = 0.22f, lipFull = 0.18f, browLift = 0.15f)
    }
}

/**
 * 人脸五官几何（从 FaceMesh 478 点提取，坐标统一为「u 单位」）：
 * 图像横轴归一化单位；纵向乘 ys = imgH/imgW 后与横向等比，避免非等比图里五官被拉斜。
 */
class FaceGeo(
    val ys: Double,
    val faceW: Double,
    val faceH: Double,
    val cheekLX: Double, val cheekLY: Double,
    val cheekRX: Double, val cheekRY: Double,
    val jawLX: Double, val jawLY: Double,
    val jawRX: Double, val jawRY: Double,
    val chinX: Double, val chinY: Double,
    val eyeLX: Double, val eyeLY: Double, val eyeLW: Double,
    val eyeRX: Double, val eyeRY: Double, val eyeRW: Double,
    val noseLX: Double, val noseLY: Double,
    val noseRX: Double, val noseRY: Double,
    val mouthLX: Double, val mouthLY: Double,
    val mouthRX: Double, val mouthRY: Double,
    val lipTopX: Double, val lipTopY: Double,
    val lipBotX: Double, val lipBotY: Double,
    val browLX: Double, val browLY: Double,
    val browRX: Double, val browRY: Double,
)

object RetouchGeo {

    /**
     * 从 478×3 归一化关键点提取五官几何；点数不足或脸太小（横向宽 < 1%）返回 null。
     * @param imgW/imgH 原图像素尺寸，仅用来算长宽比（ys = imgH / imgW）。
     */
    fun from(pts: FloatArray, imgW: Double, imgH: Double): FaceGeo? {
        if (pts.size < 478 * 3 || imgW <= 0.0 || imgH <= 0.0) return null
        val ys = imgH / imgW
        fun x(i: Int) = pts[i * 3].toDouble()
        fun y(i: Int) = pts[i * 3 + 1].toDouble() * ys
        val left = x(234); val right = x(454)
        val fw = abs(right - left)
        val fh = abs(y(152) - y(10))
        if (fw < 0.01 || fh < 0.01) return null
        val eyeLx = (x(33) + x(133)) / 2.0
        val eyeLy = (y(33) + y(133)) / 2.0
        val eyeRw = abs(x(362) - x(263)).coerceAtLeast(fw * 0.12)
        val eyeLw = abs(x(133) - x(33)).coerceAtLeast(fw * 0.12)
        return FaceGeo(
            ys = ys, faceW = fw, faceH = fh,
            cheekLX = left, cheekLY = (y(234) + y(172)) / 2.0,
            cheekRX = right, cheekRY = (y(454) + y(397)) / 2.0,
            jawLX = x(172), jawLY = y(172),
            jawRX = x(397), jawRY = y(397),
            chinX = x(152), chinY = y(152),
            eyeLX = eyeLx, eyeLY = eyeLy, eyeLW = eyeLw,
            eyeRX = (x(263) + x(362)) / 2.0, eyeRY = (y(263) + y(362)) / 2.0, eyeRW = eyeRw,
            noseLX = x(98), noseLY = y(98),
            noseRX = x(327), noseRY = y(327),
            mouthLX = x(61), mouthLY = y(61),
            mouthRX = x(291), mouthRY = y(291),
            lipTopX = x(13), lipTopY = y(13),
            lipBotX = x(14), lipBotY = y(14),
            browLX = (x(70) + x(63) + x(105)) / 3.0,
            browLY = (y(70) + y(63) + y(105)) / 3.0,
            browRX = (x(300) + x(293) + x(334)) / 3.0,
            browRY = (y(300) + y(293) + y(334)) / 3.0,
        )
    }

    /** 人脸归一化包围盒（x0, y0, x1, y1），已按比例向外扩 [pad]。用于裁剪处理区域。 */
    fun faceBox(pts: FloatArray, pad: Float = 0.25f): FloatArray? {
        if (pts.size < 478 * 3) return null
        var x0 = 1f; var y0 = 1f; var x1 = 0f; var y1 = 0f
        val ids = intArrayOf(10, 152, 234, 454, 127, 356, 33, 263, 61, 291)
        for (i in ids) {
            val px = pts[i * 3]; val py = pts[i * 3 + 1]
            if (px < x0) x0 = px; if (px > x1) x1 = px
            if (py < y0) y0 = py; if (py > y1) y1 = py
        }
        val w = x1 - x0; val h = y1 - y0
        if (w <= 1e-4f || h <= 1e-4f) return null
        x0 -= w * pad; x1 += w * pad; y0 -= h * pad; y1 += h * pad
        return floatArrayOf(x0.coerceIn(0f, 1f), y0.coerceIn(0f, 1f), x1.coerceIn(0f, 1f), y1.coerceIn(0f, 1f))
    }

    /**
     * 五官液化的「反向采样偏移」：输出像素 (u, v) 应去原图 (u + out[0], v + out[1]) 取色。
     * 前方是正向位移 d（高斯加权、对称成对），这里取 -d 并换算回 v 的归一化单位。
     * 每像素零分配：结果写入 out[0..1]。
     */
    fun sampleOffset(g: FaceGeo, p: RetouchParams, u: Double, v: Double, out: FloatArray) {
        var dx = 0.0
        var dy = 0.0
        val fw = g.faceW
        val fh = g.faceH
        val yv = v * g.ys

        if (p.faceSlim > 0f) {
            val s = p.faceSlim.toDouble()
            val sx = fw * 0.23
            val sy = fh * 0.27
            // 左颊（234）向右收，右颊（454）向左收
            dx += s * fw * 0.085 * blob(u, yv, g.cheekLX, g.cheekLY, sx, sy)
            dx -= s * fw * 0.085 * blob(u, yv, g.cheekRX, g.cheekRY, sx, sy)
            // 下颌角（172 / 397）向内
            val jsx = fw * 0.20
            val jsy = fh * 0.22
            dx += s * fw * 0.045 * blob(u, yv, g.jawLX, g.jawLY, jsx, jsy)
            dx -= s * fw * 0.045 * blob(u, yv, g.jawRX, g.jawRY, jsx, jsy)
            // 下巴（152）轻微上提
            dy -= s * fh * 0.055 * blob(u, yv, g.chinX, g.chinY, fw * 0.20, fh * 0.12)
        }

        if (p.eyeSize > 0f) {
            val s = p.eyeSize.toDouble()
            // 眼周径向向外扩张（以眼中为心的高斯场）；分母加 0.35σ 保证中心连续、不抖动
            val rxL = u - g.eyeLX; val ryL = yv - g.eyeLY
            val sigL = g.eyeLW * 0.55
            val qL = rxL * rxL + ryL * ryL
            val wL = exp(-qL / (2.0 * sigL * sigL)) * s * g.eyeLW * 0.15 / (sqrt(qL) + 0.35 * sigL)
            dx += rxL * wL; dy += ryL * wL

            val rxR = u - g.eyeRX; val ryR = yv - g.eyeRY
            val sigR = g.eyeRW * 0.55
            val qR = rxR * rxR + ryR * ryR
            val wR = exp(-qR / (2.0 * sigR * sigR)) * s * g.eyeRW * 0.15 / (sqrt(qR) + 0.35 * sigR)
            dx += rxR * wR; dy += ryR * wR
        }

        if (p.noseSlim > 0f) {
            val s = p.noseSlim.toDouble()
            val sx = fw * 0.085
            val sy = fh * 0.10
            // 左鼻翼（98）向右（+x），右鼻翼（327）向左（-x）
            dx += s * fw * 0.040 * blob(u, yv, g.noseLX, g.noseLY, sx, sy)
            dx -= s * fw * 0.040 * blob(u, yv, g.noseRX, g.noseRY, sx, sy)
        }

        if (p.lipFull > 0f) {
            val s = p.lipFull.toDouble()
            // 嘴角（61 / 291）向外
            val sx = fw * 0.11
            val sy = fh * 0.08
            dx -= s * fw * 0.040 * blob(u, yv, g.mouthLX, g.mouthLY, sx, sy)
            dx += s * fw * 0.040 * blob(u, yv, g.mouthRX, g.mouthRY, sx, sy)
            // 上唇（13）向上、下唇（14）向下
            dy -= s * fh * 0.050 * blob(u, yv, g.lipTopX, g.lipTopY, fw * 0.10, fh * 0.065)
            dy += s * fh * 0.050 * blob(u, yv, g.lipBotX, g.lipBotY, fw * 0.10, fh * 0.065)
        }

        if (p.browLift > 0f) {
            val s = p.browLift.toDouble()
            val sx = fw * 0.17
            val sy = fh * 0.07
            dy -= s * fh * 0.040 * blob(u, yv, g.browLX, g.browLY, sx, sy)
            dy -= s * fh * 0.040 * blob(u, yv, g.browRX, g.browRY, sx, sy)
        }

        // 反向采样：源 = 目标 - 正向位移；v 方向除以 ys 回到 v 归一化单位
        out[0] = (-dx).toFloat()
        out[1] = (-dy / g.ys).toFloat()
    }

    private fun blob(u: Double, yv: Double, cx: Double, cy: Double, sx: Double, sy: Double): Double {
        val ex = (u - cx) / sx
        val ey = (yv - cy) / sy
        val q = ex * ex + ey * ey
        return if (q > 12.0) 0.0 else exp(-0.5 * q)
    }

    /**
     * 双线性采样偏移后的整图位移场（供 GPU 版本/调试用）：cols×rows 网格，RGBA float 每格 (dx, dy, 0, 1)。
     */
    fun displacementField(g: FaceGeo, p: RetouchParams, cols: Int, rows: Int): FloatArray {
        val out = FloatArray(cols * rows * 4)
        val tmp = FloatArray(2)
        for (r in 0 until rows) {
            val v = (r + 0.5) / rows
            for (c in 0 until cols) {
                val u = (c + 0.5) / cols
                if (p.hasShape) sampleOffset(g, p, u, v, tmp) else { tmp[0] = 0f; tmp[1] = 0f }
                val o = (r * cols + c) * 4
                out[o] = tmp[0]; out[o + 1] = tmp[1]; out[o + 2] = 0f; out[o + 3] = 1f
            }
        }
        return out
    }
}

/** 肤色预设：在 YCbCr 空间收敛整体肤色，并恢复局部血色与明暗起伏，使换肤融进皮肤。 */
data class SkinTonePreset(
    val id: Int,
    val name: String,
    /** 色卡绝对色度（锚点，保证色准） */
    val cb: Float,
    val cr: Float,
    /** 相对原肤的色度偏移（自适应，避免暖黄/橄榄底泛紫、深肤色发黄绿） */
    val dCb: Float,
    val dCr: Float,
    val yShift: Float,
    val swatch: Int,
)

object SkinTones {
    /**
     * 0 = 原肤（不换色）；1..6 为可选肤色。
     * 有效目标 = 0.5 × (色卡绝对色度) + 0.5 × (原肤参考 + 相对偏移)，
     * 兼顾色卡所见即所得与不同底色的自然过渡；yShift 取色卡亮度差的温和比例。
     */
    val ALL = listOf(
        SkinTonePreset(0, "原肤", 0f, 0f, 0f, 0f, 0f, 0xFFE3C4AE.toInt()),
        SkinTonePreset(1, "白皙", 117f, 142f, 5f, -5f, 10f, 0xFFF3D9CB.toInt()),
        SkinTonePreset(2, "粉嫩", 120f, 148f, 8f, 0f, 4f, 0xFFF0C9C6.toInt()),
        SkinTonePreset(3, "暖黄", 102f, 149f, -10f, 0f, 2f, 0xFFE6C39A.toInt()),
        SkinTonePreset(4, "蜜桃", 107f, 152f, -5f, 3f, 6f, 0xFFF0C4A8.toInt()),
        SkinTonePreset(5, "小麦", 100f, 156f, -12f, 6f, -16f, 0xFFC68F69.toInt()),
        SkinTonePreset(6, "古铜", 101f, 156f, -10f, 6f, -32f, 0xFF9E6645.toInt()),
    )

    fun of(id: Int): SkinTonePreset? = ALL.firstOrNull { it.id == id && it.id != 0 }
}

/**
 * 唇部几何（MediaPipe FaceMesh 478 点标准外/内唇环，各 20 点，顺序闭合）。
 * 外唇环围出上下唇；内唇环围出嘴缝/口腔，张嘴时扣除以免把牙齿染成唇色。
 */
object LipGeo {
    val OUTER = intArrayOf(
        61, 146, 91, 181, 84, 17, 314, 405, 321, 375,
        291, 409, 270, 269, 267, 0, 37, 39, 40, 185,
    )
    val INNER = intArrayOf(
        78, 95, 88, 178, 87, 14, 317, 402, 318, 324,
        308, 415, 310, 311, 312, 13, 82, 81, 80, 191,
    )

    /**
     * 关键点 → 工作分辨率像素多边形（扁平 [x0,y0,x1,y1,...]）。
     * 若同时开了丰唇等液化，按一阶逆位移跟随唇形移动，避免色块错位。
     * @param inner true 取内唇环（口腔），false 取外唇环
     */
    fun polygon(
        pts: FloatArray, w: Int, h: Int, geo: FaceGeo?, p: RetouchParams?, inner: Boolean,
    ): FloatArray? {
        val ids = if (inner) INNER else OUTER
        if (pts.size < 478 * 3) return null
        val out = FloatArray(ids.size * 2)
        val off = FloatArray(2)
        for (i in ids.indices) {
            var u = pts[ids[i] * 3].toDouble()
            var v = pts[ids[i] * 3 + 1].toDouble()
            if (geo != null && p != null) {
                RetouchGeo.sampleOffset(geo, p, u, v, off)
                // off 是反向采样偏移 (-d)，所以正向位移后的位置 = 原位置 - off
                u -= off[0].toDouble()
                v -= off[1].toDouble()
            }
            out[i * 2] = (u * w).toFloat()
            out[i * 2 + 1] = (v * h).toFloat()
        }
        return out
    }

    /**
     * 极端正侧面时 FaceLandmarker 的 2D 唇环会压缩/翻转、出现边自交，
     * 此时按多边形填色会戳出尖角；检测到自交即退回关键点凸包软唇区。
     */
    fun unreliable(poly: FloatArray): Boolean {
        val n = poly.size / 2
        if (n < 3) return true
        for (i in 0 until n) {
            val a1 = i * 2; val a2 = ((i + 1) % n) * 2
            for (j in i + 2 until n) {
                if (i == 0 && j == n - 1) continue
                val b1 = j * 2; val b2 = ((j + 1) % n) * 2
                if (cross(poly[a1], poly[a1 + 1], poly[a2], poly[a2 + 1],
                        poly[b1], poly[b1 + 1], poly[b2], poly[b2 + 1])) return true
            }
        }
        return false
    }

    private fun cross(
        ax: Float, ay: Float, bx: Float, by: Float,
        cx: Float, cy: Float, dx: Float, dy: Float,
    ): Boolean {
        fun s(px: Float, py: Float, qx: Float, qy: Float, rx: Float, ry: Float) =
            (qx - px) * (ry - py) - (qy - py) * (rx - px)
        val d1 = s(ax, ay, bx, by, cx, cy)
        val d2 = s(ax, ay, bx, by, dx, dy)
        val d3 = s(cx, cy, dx, dy, ax, ay)
        val d4 = s(cx, cy, dx, dy, bx, by)
        return ((d1 > 0f && d2 < 0f) || (d1 < 0f && d2 > 0f)) &&
            ((d3 > 0f && d4 < 0f) || (d3 < 0f && d4 > 0f))
    }

    /**
     * 2D 凸包（Andrew monotone chain），供极端正侧面唇环自交时取关键点包络，
     * 避免自交多边形填色戳出尖角，也不会像椭圆那样扩到脸颊/鼻翼。
     */
    fun convexHull(poly: FloatArray): FloatArray {
        val pts = mutableListOf<Pair<Float, Float>>()
        var i = 0
        while (i < poly.size) {
            pts.add(poly[i] to poly[i + 1])
            i += 2
        }
        if (pts.size < 3) return poly.copyOf()
        pts.sortWith(compareBy<Pair<Float, Float>> { it.first }.thenBy { it.second })
        fun turn(o: Pair<Float, Float>, a: Pair<Float, Float>, b: Pair<Float, Float>) =
            (a.first - o.first) * (b.second - o.second) - (a.second - o.second) * (b.first - o.first)
        fun chain(src: List<Pair<Float, Float>>): MutableList<Pair<Float, Float>> {
            val out = mutableListOf<Pair<Float, Float>>()
            for (p in src) {
                while (out.size >= 2 && turn(out[out.size - 2], out[out.size - 1], p) <= 0f) {
                    out.removeAt(out.size - 1)
                }
                out.add(p)
            }
            return out
        }
        val lower = chain(pts)
        val upper = chain(pts.asReversed())
        val hull = lower.dropLast(1) + upper.dropLast(1)
        if (hull.size < 3) return poly.copyOf()
        val out = FloatArray(hull.size * 2)
        for (k in hull.indices) {
            out[k * 2] = hull[k].first
            out[k * 2 + 1] = hull[k].second
        }
        return out
    }

    /** 射线法判断点是否在闭合多边形内。 */
    fun inside(poly: FloatArray, x: Float, y: Float): Boolean {
        var hit = false
        val n = poly.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = poly[i * 2]; val yi = poly[i * 2 + 1]
            val xj = poly[j * 2]; val yj = poly[j * 2 + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) hit = !hit
            j = i
        }
        return hit
    }
}

/**
 * 五官与毛发保护：皮肤分割在 256×256 上会把眉毛/胡须/眼白/牙齿边缘掺进 face-skin 概率，
 * 换肤/磨皮/美白前叠加「几何排除 + 肤色色度门限」双重过滤，只让真正的皮肤参与。
 */
object FaceProtect {

    /** 肤色色度门限：眼白/牙齿接近中性色、眉毛/胡子偏暗低饱和，权重趋近 0。 */
    fun chromaWeight(y: Float, cb: Float, cr: Float): Float {
        val dcb = (cb - 106f) / 22f
        val dcr = (cr - 148f) / 18f
        val d = sqrt(dcb * dcb + dcr * dcr)
        val chroma = ((1.30f - d) / 0.50f).coerceIn(0f, 1f)
        val dark = ((y - 52f) / 38f).coerceIn(0f, 1f)
        val bright = ((242f - y) / 22f).coerceIn(0f, 1f)
        return chroma * dark * bright
    }

    /** 预计算的五官排除区；逐像素查询零分配。 */
    class Zones private constructor(
        private val ellipses: FloatArray, // 每组 4 个：cx, cy, rx, ry（均为 u,v 归一化）
        private val outerLip: FloatArray?,
        private val lipBox: FloatArray?,  // x0,y0,x1,y1（像素），用于快速剔除唇部多边形判定
    ) {
        /** 1 = 不排除，0 = 完全排除（眼/眉/唇/口腔）。 */
        fun keep(u: Float, v: Float, x: Float, y: Float): Float {
            var k = 1f
            var i = 0
            while (i < ellipses.size) {
                val ex = (u - ellipses[i]) / ellipses[i + 2]
                val ey = (v - ellipses[i + 1]) / ellipses[i + 3]
                val d2 = ex * ex + ey * ey
                if (d2 < 1.54f) {
                    k = minOf(k, ((sqrt(d2) - 0.88f) / 0.36f).coerceIn(0f, 1f))
                }
                i += 4
            }
            if (outerLip != null && lipBox != null && x >= lipBox[0] && x <= lipBox[2] && y >= lipBox[1] && y <= lipBox[3]) {
                var hit = 0
                for (sy in -1..1) for (sx in -1..1) {
                    val px = x + (sx + 0.5f) / 3f
                    val py = y + (sy + 0.5f) / 3f
                    // 换肤保护要连嘴唇与口腔/牙齿一起排除，不扣内唇环
                    if (LipGeo.inside(outerLip, px, py)) hit++
                }
                k *= 1f - hit / 9f
            }
            return k
        }

        companion object {
            fun from(pts: FloatArray?, w: Int, h: Int, geo: FaceGeo?, p: RetouchParams?): Zones? {
                if (pts == null || pts.size < 478 * 3 || w <= 0 || h <= 0) return null
                val ys = h.toDouble() / w
                val off = FloatArray(2)
                fun uv(i: Int): DoubleArray {
                    val ux = pts[i * 3].toDouble()
                    val vy = pts[i * 3 + 1].toDouble()
                    if (geo != null && p != null) {
                        RetouchGeo.sampleOffset(geo, p, ux, vy, off)
                        return doubleArrayOf(ux - off[0], vy - off[1])
                    }
                    return doubleArrayOf(ux, vy)
                }
                fun avg(ids: IntArray): DoubleArray {
                    var su = 0.0; var sv = 0.0
                    for (i in ids) { val q = uv(i); su += q[0]; sv += q[1] }
                    return doubleArrayOf(su / ids.size, sv / ids.size)
                }
                val fw = geo?.faceW ?: run { val l = uv(234); val r = uv(454); abs(r[0] - l[0]) }
                val fh = geo?.faceH ?: run { val t = uv(10); val b = uv(152); abs(b[1] - t[1]) * ys }
                val eyeLw = geo?.eyeLW ?: (fw * 0.15)
                val eyeRw = geo?.eyeRW ?: (fw * 0.15)
                val el = avg(intArrayOf(33, 133, 7, 163, 144, 145, 153, 154, 155))
                val er = avg(intArrayOf(263, 362, 249, 390, 373, 374, 380, 381, 382))
                val bl = avg(intArrayOf(70, 63, 105, 66, 107, 108))
                val br = avg(intArrayOf(300, 293, 334, 296, 299, 298))
                fun ell(cx: Double, cyv: Double, rx: Double, ryu: Double): FloatArray =
                    floatArrayOf(cx.toFloat(), cyv.toFloat(), rx.toFloat(), (ryu / ys).toFloat())
                val ellipses = floatArrayOf(
                    *ell(el[0], el[1], eyeLw * 0.72, eyeLw * 0.55),
                    *ell(er[0], er[1], eyeRw * 0.72, eyeRw * 0.55),
                    *ell(bl[0], bl[1], fw * 0.16, fh * 0.075),
                    *ell(br[0], br[1], fw * 0.16, fh * 0.075),
                )
                val outerLip = LipGeo.polygon(pts, w, h, geo, p, false)
                val lipBox = outerLip?.let { poly ->
                    var x0 = w.toFloat(); var y0 = h.toFloat(); var x1 = -1f; var y1 = -1f
                    var k = 0
                    while (k < poly.size) {
                        val px = poly[k]; val py = poly[k + 1]
                        if (px < x0) x0 = px; if (px > x1) x1 = px
                        if (py < y0) y0 = py; if (py > y1) y1 = py
                        k += 2
                    }
                    floatArrayOf(x0 - 2f, y0 - 2f, x1 + 2f, y1 + 2f)
                }
                return Zones(ellipses, outerLip, lipBox)
            }
        }
    }
}
