package com.wancai.decal.shared

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 低频光照场：128px 宽灰度 + 3×3 模糊。
 *
 * 是 shader 里 texture(3) 的数据源。
 *
 * 锚点 anchor 是**整张照片的参考白**（模糊图的 90 分位亮度，下限 0.30），
 * 每张照片算一次、不随贴花位置变。旧版取「贴花中心那一点」做基准，
 * 会让均匀受光处 kk ≡ 1（滑杆拉到 100% 也没变化）、整块落在阴影里的贴花也不变暗。
 *
 * 与 shader 的换算（decal.frag / Shaders.metal 同公式）：
 *   ratio = clamp(surf / max(anchor, 0.02), 0.15, 1.5)
 *   kk    = mix(1.0, clamp(pow(ratio, 0.6), 0.45, 1.2), shade)
 * 下限 0.45 是防「暗部消失」：纯按 ratio 乘（1.35 次幂）会把深阴影/肤色暗部的贴花
 * 压到 0.08，脸部右下阴影里 X 几乎变黑被吞掉（实测 ratio≈0.16 → kk 0.12）。
 * 0.6 次幂让暗部缓降、亮部封顶 1.2 防高光烧白。常数必须与两个 shader 逐字一致
 * （test/light_check.py 会校验）。
 */
object LightField {
    const val lowW = 128
    const val anchorMin = 0.30
    const val anchorPercentile = 0.90
    const val ratioMin = 0.15
    const val ratioMax = 1.5
    const val kkGamma = 0.6
    const val kkMin = 0.45
    const val kkMax = 1.2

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

    /** 全局参考白：模糊光照场的 90 分位亮度，下限 [anchorMin]。空输入返回下限。 */
    fun anchorRef(blur: DoubleArray): Double {
        if (blur.isEmpty()) return anchorMin
        val s = blur.sortedArray()
        val idx = ((s.size - 1) * anchorPercentile).roundToInt().coerceIn(0, s.size - 1)
        return max(anchorMin, min(1.0, s[idx]))
    }
}
