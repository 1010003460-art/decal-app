package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LightFieldTest {

    @Test
    fun blurKeepsConstant() {
        val w = 8
        val h = 5
        val src = DoubleArray(w * h) { 0.37 }
        val out = LightField.blur3x3(src, w, h)
        for (v in out) assertTrue(abs(v - 0.37) < 1e-12, "v=$v")
    }

    @Test
    fun blurIsNormalizedAndSmooth() {
        val w = 8
        val h = 5
        val src = DoubleArray(w * h)
        src[2 * w + 3] = 1.0 // 单点冲击
        val out = LightField.blur3x3(src, w, h)
        // 冲击点自己保留 4/9（3×3 邻域内自身只算一次），邻居各 1/9 / 角落 1/4 之类
        assertTrue(out[2 * w + 3] < 1.0 && out[2 * w + 3] > 0.0)
        var sum = 0.0
        for (v in out) sum += v
        // 3×3 平均不守恒总能量（边界处归一化不同），但必须在合理范围
        assertTrue(sum > 0.0 && sum < 9.0)
    }

    @Test
    fun anchorReadsBlurredValueAndClamps() {
        val w = 8
        val h = 4
        val blur = DoubleArray(w * h) { 0.5 }
        blur[1 * w + 2] = 0.20
        blur[3 * w + 7] = 0.99
        blur[0] = 0.01
        val imgW = 800.0
        val imgH = 400.0
        // 正向比例采样：x=250 → col = 250/800*7 = 2.1875 → round 2
        assertEquals(0.20, LightField.anchorAt(blur, w, h, Pt(250.0, 100.0), imgW, imgH), 1e-12)
        // 下限 0.03：低于下限的点被抬起
        assertEquals(0.03, LightField.anchorAt(blur, w, h, Pt(0.0, 0.0), imgW, imgH), 1e-12)
        // 越界坐标被 clamp 到边缘
        val edge = LightField.anchorAt(blur, w, h, Pt(99999.0, 99999.0), imgW, imgH)
        assertTrue(abs(edge - 0.99) < 1e-12)
    }
}
