package com.wancai.decal.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 图层混合模式清单与 PS 默认顺序对齐（Kotlin 侧仅存清单；公式在 GLSL/MSL 着色器里）。 */
class BlendModesTest {
    @Test
    fun namesAreCompleteAndOrderedLikePhotoshop() {
        assertEquals(27, BlendModes.COUNT)
        assertEquals(BlendModes.COUNT, BlendModes.NAMES.size)
        assertEquals(BlendModes.NAMES.distinct().size, BlendModes.NAMES.size)
        assertEquals("正常", BlendModes.NAMES[BlendModes.NORMAL])
        assertEquals("溶解", BlendModes.NAMES[BlendModes.DISSOLVE])
        assertEquals("正片叠底", BlendModes.NAMES[BlendModes.MULTIPLY])
        assertEquals("叠加", BlendModes.NAMES[BlendModes.OVERLAY])
        assertEquals("差值", BlendModes.NAMES[BlendModes.DIFFERENCE])
        assertEquals("颜色", BlendModes.NAMES[BlendModes.COLOR])
        assertEquals("明度", BlendModes.NAMES[BlendModes.LUMINOSITY])
        assertTrue(BlendModes.LUMINOSITY == 26)
    }
}
