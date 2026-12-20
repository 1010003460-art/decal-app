package com.wancai.decal.shared

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 低频光照场：32px 宽灰度 + 3×3 模糊。
 *
 * 是 shader 里 texture(3) 的数据源，也是 anchor 的取值口径 ——
 * anchor 必须读「模糊后」的值：shader 的 surf 采的就是模糊后的纹理，
 * 两边口径不一致时「贴花中心亮度 = 表面亮度」不成立（face.png 实测差 21%）。
 */
object LightField {
    const val lowW = 32

    fun lowH(imgW: Double, imgH: Double): Int =
        max(1, (lowW * imgH / max(1.0, imgW)).roundToInt())

    /** 3×3 均值模糊（越界跳过），与 Editor.buildLightTex 同序。 */
    fun blur3x3(lowLum: DoubleArray, w: Int, h: Int): DoubleArray {
        val out = DoubleArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0.0
                var n = 0
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val xx = x + dx
                        val yy = y + dy
                        if (xx < 0 || xx >= w || yy < 0 || yy >= h) continue
                        s += lowLum[yy * w + xx]
                        n++
                    }
                }
                out[y * w + x] = s / n
            }
        }
        return out
    }

    /** 锚点亮度：在模糊图上按比例取最近点，下限 0.03。p 是图像像素坐标。 */
    fun anchorAt(lowBlur: DoubleArray, w: Int, h: Int, p: Pt, imgW: Double, imgH: Double): Double {
        if (lowBlur.isEmpty() || w <= 0 || h <= 0 || imgW <= 0 || imgH <= 0) return 0.2
        if (!p.x.isFinite() || !p.y.isFinite()) return 0.2
        val bx = min(w - 1, max(0, (p.x / imgW * (w - 1)).roundToInt()))
        val by = min(h - 1, max(0, (p.y / imgH * (h - 1)).roundToInt()))
        return max(0.03, lowBlur[by * w + bx])
    }
}
