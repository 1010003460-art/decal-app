"""光照层的性质检查。纯标准库，1 秒跑完，进 CI（macOS runner 没装 numpy）。

⚠️ 这里的公式必须和 Decal/Shaders.metal、androidApp/assets/decal.frag 的 `if (a > 0.002)` 段
逐字对应（第 6 项会直接读两个 shader 文件校验常数）；改 shader 不改这里 → 门禁失效。

检的是物理性质，不是「算出来的数值好看」：
  1. 亮度守恒：亮部未滚降时，贴花亮度严格 = 原亮度 × kk；降饱和不许偷偷改亮度
  2. 饱和度只降不升：印刷品在明处过曝趋白、暗处被散射光冲淡，两头都掉饱和
  3. 色相守恒：整体系数 + 滚降都不许改变色相
  4. shade=0 时完整退化成「原样贴上去」，不留任何残影
  5. 全局参考白 + 软下限：均匀表面 kk=1；阴影 surf=0.3×anchor 时 kk≈0.49（明显压暗）；
     深阴影 ratio=0.15 时 kk 仍 >= 0.45（下穷贴花不黑掉）；亮部封顶 1.2
  6. 双端 shader 公式/常数逐字一致
  7. 真实照片上的 kk 范围（有 numpy/PIL 才跑，CI 跳过）

被否决的方案，避免以后再走一遍：
  · 色温跟随 tint = base/surf —— 白面上 tint 恒为 1（白白相乘还是白，物理对但零收益），
    彩色面上会把贴花刷成表面固有色（砖墙染红、草地染绿），那是表面颜色不是光照颜色。
  · 逐像素亮度做 kk —— 贴花会透出底下的砖缝/手写字，是半透明叠加不是印刷。
    现方案用 128px 低频光照场（texture(3)，见 buildLightTex）。
  · 贴花中心做锚点 —— 均匀受光处 kk 恒为 1、阴影里的整块贴花也不变暗（100% 滑杆无效）。
    现方案用全图 90 分位亮度 + 下限 0.30 做全局参考白（LightField.anchorRef）。
"""
import colorsys
import pathlib
import re

LUMA = (0.2126, 0.7152, 0.0722)
ROOT = pathlib.Path(__file__).resolve().parent.parent

# 与 shared/LightField.kt、两个 shader 一致（第 6 项会校验 shader 文本）
RATIO_MIN, RATIO_MAX = 0.15, 1.5
KK_GAMMA, KK_MIN, KK_MAX = 0.6, 0.45, 1.2
ANCHOR_MIN, ANCHOR_PCT = 0.30, 0.90


def kk_of(surf, anchor, shade):
    """ratio=clamp(surf/max(anchor,.02),.15,1.5); kk=mix(1,clamp(pow(ratio,0.6),.45,1.2),shade)"""
    ratio = min(max(surf / max(anchor, 0.02), RATIO_MIN), RATIO_MAX)
    base = min(max(ratio ** KK_GAMMA, KK_MIN), KK_MAX)
    return 1.0 + (base - 1.0) * shade


def anchor_ref(blur):
    """模糊光照场的 90 分位亮度，下限 0.30（LightField.anchorRef）。"""
    if not blur:
        return ANCHOR_MIN
    s = sorted(blur)
    idx = min(len(s) - 1, max(0, int(round((len(s) - 1) * ANCHOR_PCT))))
    return max(ANCHOR_MIN, min(1.0, s[idx]))


def paint_of(dt, surf, anchor, shade):
    """dt: RGB 三元组；surf: 表面低频亮度。与 shader 同序，逐字对应。"""
    kk = kk_of(surf, anchor, shade)

    paint = [c * kk for c in dt]                     # 整体乘：色相不变
    mx = max(paint)
    if mx > 1.0:
        paint = [v / mx for v in paint]              # 过曝整体滚降

    cs = min(kk, 1.0 / max(kk, 1e-3))
    g = cs ** (0.4 * shade)
    lx = sum(c * w for c, w in zip(paint, LUMA))
    paint = [lx + (c - lx) * g for c in paint]       # 两端降饱和

    haze = min(max(1.0 - kk, 0.0), 1.0) * 0.35 * shade
    # 混低频表面亮度，不混逐像素 base（暗部 haze 权重大时不会透出底图纹理）
    return [p * (1 - haze) + surf * haze for p in paint], kk


def legacy_paint_of(dt, kk):
    """被换掉的旧公式（直接给 kk，用旧范围 0.25..2.5），只用来做对照，证明第 3 条不是空话。"""
    L = sum(c * w for c, w in zip(dt, LUMA))
    g = kk ** (0.42 * 1.0)
    return [min(max(L * kk + (c - L) * g, 0.0), 1.0) for c in dt]


def main():
    ok = True

    def check(name, cond, detail=""):
        nonlocal ok
        print(f"  {'PASS' if cond else 'FAIL'}  {name}" + (f"   {detail}" if detail else ""))
        ok = ok and bool(cond)

    colors = [(1, 1, 1), (0, 0, 0), (0, 0.75, 0.86), (0.9, 0.2, 0.1),
              (0.05, 0.05, 0.4), (0.15, 0.65, 0.25), (0.85, 0.15, 0.55)]
    anchor, shade = 0.6, 0.75

    print("1. 亮度守恒（未滚降区间，亮度严格 = L×kk；降饱和不许改亮度）")
    worst = 0.0
    for c in colors:
        for s in (0.02, 0.1, 0.3, 0.6, 0.9, 1.1):
            kk = kk_of(s, anchor, shade)
            L = sum(v * w for v, w in zip(c, LUMA))
            if L * kk > 1.0:
                continue                              # 滚降区间另算，见第 3 条
            paint = [v * kk for v in c]
            mx = max(paint)
            if mx > 1.0:
                paint = [v / mx for v in paint]
            g = min(kk, 1.0 / kk) ** (0.4 * shade)
            lx = sum(v * w for v, w in zip(paint, LUMA))
            after = [lx + (v - lx) * g for v in paint]
            worst = max(worst, abs(sum(v * w for v, w in zip(after, LUMA)) - lx))
    check("色度项零亮度贡献", worst < 1e-9, f"最大偏差 {worst:.2e}")

    print("2. 饱和度只降不升（两端都掉饱和，旧公式在暗处抬饱和）")
    kmin, kmax = KK_MIN, KK_MAX
    dark = [kmin + i * (1.0 - kmin) / 59 for i in range(60)]
    light = [1.0 + i * (kmax - 1.0) / 60 for i in range(61)]
    gd = [min(k, 1.0 / k) ** (0.4 * shade) for k in dark]
    gl = [min(k, 1.0 / k) ** (0.4 * shade) for k in light]
    check("增益处处 <= 1", max(gd + gl) <= 1 + 1e-9, f"最大 {max(gd + gl):.4f}")
    up = all(gd[i + 1] >= gd[i] - 1e-9 for i in range(len(gd) - 1))
    dn = all(gl[i + 1] <= gl[i] + 1e-9 for i in range(len(gl) - 1))
    check("向 kk=1 单调增、离开 kk=1 单调减", up and dn,
          f"kk={kmin:.3f} → {gd[0]:.3f}，kk=1 → {gl[0]:.3f}，kk={kmax:.3f} → {gl[-1]:.3f}")
    old = 0.5 ** 0.42
    check("对照：旧公式在 kk=0.5 的增益", old > 0.5, f"{old:.3f} > 0.5（这就是被换掉的原因）")

    print("3. 色相守恒 + 不越界（旧公式在这里翻车）")
    def hue(c):
        return colorsys.rgb_to_hsv(*[min(max(v, 0.0), 1.0) for v in c])[0] * 360.0

    worst_h, worst_out, worst_legacy = 0.0, 0.0, 0.0
    for c in colors:
        for kk in (kmin, 0.3, 0.7, 1.0, 1.3, 1.6, kmax):
            paint = [v * kk for v in c]
            mx = max(paint)
            if mx > 1.0:
                paint = [v / mx for v in paint]
            g = min(kk, 1.0 / kk) ** 0.4
            lx = sum(v * w for v, w in zip(paint, LUMA))
            after = [lx + (v - lx) * g for v in paint]
            if max(c) - min(c) > 0.02:
                d = abs(hue(after) - hue(c))
                worst_h = max(worst_h, min(d, 360 - d))
            worst_out = max(worst_out, max(after) - 1.0, -min(after))
            # 历史对照固定用旧范围顶值 kk=2.5（旧公式在那里把绿削白、色相漂 >100°）
            lg = legacy_paint_of(c, 2.5)
            if max(c) - min(c) > 0.02:
                d = abs(hue(lg) - hue(c))
                worst_legacy = max(worst_legacy, min(d, 360 - d))
    check("色相漂移 < 0.5°（含滚降区间）", worst_h < 0.5, f"最大 {worst_h:.3f}°")
    check("结果天然落在 [0,1]，不靠 clamp 兜底", worst_out < 1e-9, f"越界 {worst_out:.2e}")
    check("对照：旧公式最大色相漂移", worst_legacy > 20.0,
          f"{worst_legacy:.1f}°（绿被削成纯白），这就是本轮的 bug")

    print("4. shade=0 退化成原样贴上去")
    bad = None
    for s in (0.05, 0.3, 0.9, 1.2):
        for c in colors:
            p, _ = paint_of(c, s, anchor, 0.0)
            if max(abs(p[i] - c[i]) for i in range(3)) > 1e-6:
                bad = (s, c, [round(v, 6) for v in p])
    check("shade=0 时 paint == dt（贴花原样）", bad is None, str(bad or ""))

    print("5. 全局参考白 + 软下限：均匀表面 kk=1；暗处明显压暗但不黑掉")
    check("均匀亮面（surf == anchor）kk = 1", abs(kk_of(0.7, 0.7, 1.0) - 1.0) < 1e-12,
          f"kk = {kk_of(0.7, 0.7, 1.0):.3f}")
    anchor_p = anchor_ref([0.80] * 100)
    check("均匀场景 anchorRef = 场景亮度", abs(anchor_p - 0.80) < 1e-12, f"anchor={anchor_p:.3f}")
    shadow = kk_of(0.3 * 0.8, 0.8, 1.0)
    check("阴影 surf=0.3×anchor、shade=100% → 明显压暗（0.44~0.60）", 0.44 <= shadow <= 0.60,
          f"kk = {shadow:.3f}")
    mid = kk_of(0.3 * 0.8, 0.8, 0.75)
    check("同上 shade=75% 仍明显（0.55~0.70）", 0.55 <= mid < 0.70, f"kk = {mid:.3f}")
    deep = kk_of(0.15 * 0.8, 0.8, 1.0)
    check("深阴影（ratio=0.15）有下限 0.45，贴花不黑掉", abs(deep - KK_MIN) < 1e-12,
          f"kk = {deep:.3f}（旧版 0.08）")
    bright = kk_of(1.5 * 0.8, 0.8, 1.0)
    check("亮部封顶 1.2，不烧白", abs(bright - KK_MAX) < 1e-12, f"kk = {bright:.3f}")
    dark_anchor = anchor_ref([0.12] * 16)
    dark_kk = kk_of(0.12, dark_anchor, 1.0)
    check("暗图（0.12）锚点下限 0.30 → 贴花也压暗", dark_anchor == 0.30 and dark_kk < 0.70,
          f"anchor={dark_anchor:.2f} kk={dark_kk:.3f}")

    print("6. 双端 shader 公式/常数逐字一致")
    srcs = {
        "decal.frag": (ROOT / "androidApp/src/main/assets/decal.frag").read_text(encoding="utf-8"),
        "Shaders.metal": (ROOT / "Decal/Shaders.metal").read_text(encoding="utf-8"),
    }
    pats = [
        ("ratio clamp", r"clamp\(\s*surf / max\(u(?:Anchor|\.anchor), 0\.02\), 0\.15, 1\.5\)"),
        ("kk pow + 软限幅", r"clamp\(pow\(ratio, 0\.6\), 0\.45, 1\.2\)"),
        ("kk mix", r"mix\(1\.0, clamp\(pow\(ratio, 0\.6\), 0\.45, 1\.2\), u(?:Shade|\.shade)\)"),
        ("haze lowfreq", r"mix\(paint, (?:vec3\(surf\)|float3\(surf\)), haze\)"),
    ]
    for name, pat in pats:
        hits = [k for k, v in srcs.items() if re.search(pat, v)]
        check(f"{name} 双端一致", len(hits) == 2, f"{hits}")
    leftovers = [k for k, v in srcs.items() if re.search(r"clamp\(surf / max\(u", v)
                 and ("0.25, 2.5" in v or "pow(ratio, 1.35)" in v or "sqrt(ratio)" in v)]
    check("旧 clamp (0.25, 2.5) / pow(1.35) 已清除", leftovers == [], f"残留 {leftovers}")

    print("7. 真实照片上的 kk 范围（有 numpy/PIL 才跑，CI 跳过）")
    try:
        import numpy as np
        from PIL import Image
        LUMA_NP = np.array(LUMA, dtype=np.float32)
        for path in ("test/building.png", "test/bottle.png", "test/face.png", "test/wall_crop.png"):
            try:
                im = np.asarray(Image.open(ROOT / path).convert("RGB"), dtype=np.float32) / 255.0
            except FileNotFoundError:
                continue
            H, W = im.shape[:2]
            lw = 128
            lh = max(1, round(lw * H / W))
            small = np.asarray(Image.fromarray((im * 255).astype(np.uint8)).resize((lw, lh), Image.BILINEAR),
                               dtype=np.float32) / 255.0
            lum = small @ LUMA_NP
            pad = np.pad(lum, 1, mode="edge")
            blur = sum(pad[dy:dy + lh, dx:dx + lw] for dy in range(3) for dx in range(3)) / 9.0
            a = anchor_ref([float(v) for v in blur.ravel()])
            # 默认居中框 30%×20%
            sub = blur[int(lh * 0.40):int(lh * 0.60), int(lw * 0.35):int(lw * 0.65)]
            ratio = np.clip(sub / max(a, 0.02), RATIO_MIN, RATIO_MAX)
            kk = 1.0 + (np.clip(ratio ** KK_GAMMA, KK_MIN, KK_MAX) - 1.0) * 1.0
            print(f"     {path:20s} anchor={a:.3f}  100% kk={kk.min():.2f}..{kk.max():.2f}")
    except ImportError:
        print("     跳过（没有 numpy/PIL）")

    print("\n判定：" + ("PASS" if ok else "FAIL"))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
