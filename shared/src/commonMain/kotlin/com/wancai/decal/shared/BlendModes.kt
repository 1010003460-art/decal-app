package com.wancai.decal.shared

/**
 * 贴花-照片「图层混合模式」清单（顺序与 Photoshop 默认列表一致）。
 * 数值即 GLSL `uBlend` / MSL `u.blend` 的 int 参数，也是 iOS BlendMode.swift 的 rawValue —— 三处必须同序。
 * 0 正常（默认，等价旧版直接贴花）；1 溶解；2..22 分离式通道公式；23..26 非分离式（色相/饱和度/颜色/明度）。
 * 计算公式见 androidApp/src/main/assets/decal.frag 的 blendRGB()，iOS Decal/Shaders.metal 逐行同公式。
 */
object BlendModes {
    const val NORMAL = 0
    const val DISSOLVE = 1
    const val DARKEN = 2
    const val MULTIPLY = 3
    const val COLOR_BURN = 4
    const val LINEAR_BURN = 5
    const val DARKER_COLOR = 6
    const val LIGHTEN = 7
    const val SCREEN = 8
    const val COLOR_DODGE = 9
    const val LINEAR_DODGE = 10
    const val LIGHTER_COLOR = 11
    const val OVERLAY = 12
    const val SOFT_LIGHT = 13
    const val HARD_LIGHT = 14
    const val VIVID_LIGHT = 15
    const val LINEAR_LIGHT = 16
    const val PIN_LIGHT = 17
    const val HARD_MIX = 18
    const val DIFFERENCE = 19
    const val EXCLUSION = 20
    const val SUBTRACT = 21
    const val DIVIDE = 22
    const val HUE = 23
    const val SATURATION = 24
    const val COLOR = 25
    const val LUMINOSITY = 26

    val NAMES: List<String> = listOf(
        "正常", "溶解", "变暗", "正片叠底", "颜色加深", "线性加深", "深色",
        "变亮", "滤色", "颜色减淡", "线性减淡（添加）", "浅色",
        "叠加", "柔光", "强光", "亮光", "线性光", "点光", "实色混合",
        "差值", "排除", "减去", "划分",
        "色相", "饱和度", "颜色", "明度",
    )
    val COUNT: Int get() = NAMES.size
}
