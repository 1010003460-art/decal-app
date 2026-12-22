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
    fun anchorRefIsGlobalPercentileNotCenter() {
        // 10 个格：9 个 0.4 + 1 个 0.9 → 90 分位（idx=round(9*0.9)=8）落在 0.4，
        // 不是均值 0.45 也不是最大值 0.9；函数没有位置参数，天然与贴花中心无关。
        val blur = DoubleArray(10) { 0.4 }
        blur[7] = 0.9
        assertEquals(0.4, LightField.anchorRef(blur), 1e-12)
    }

    @Test
    fun anchorRefHasAbsoluteFloorForDarkPhotos() {
        // 均匀暗图：90 分位 0.12 低于下限 → 抬到 0.30，暗场景里贴花也会整体压暗
        val dark = DoubleArray(16) { 0.12 }
        assertEquals(0.30, LightField.anchorRef(dark), 1e-12)
        // 均匀亮图：参考白 = 该亮度，白贴纸保持正白（kk = 1）
        val bright = DoubleArray(16) { 0.72 }
        assertEquals(0.72, LightField.anchorRef(bright), 1e-12)
        // 空输入兜底
        assertEquals(0.30, LightField.anchorRef(DoubleArray(0)), 1e-12)
    }
}
