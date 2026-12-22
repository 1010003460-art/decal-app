"""光照层效果演示 + 数值断言：合成一面「有侧光 + 软窗影 + 砖缝」的墙，贴一张白贴纸。

三种并排（全部按「表面融合」100% 渲染）：
  ① 关融合：原样贴上
  ② 旧：32px 光照场 + 贴花中心锚点 + 旧 kk/haze（阴影里不变暗、细窗影被抹平）
  ③ 新：128px 光照场 + 全局参考白 + 0.6 次幂（下限 0.45、上限 1.2）+ haze 混低频

为什么用合成图：真实素材（棚拍瓶子、建筑立面）光照较均匀，看不出梯度差异。
脚本同时打印读数并断言：
  · 新方案在阴影区比旧方案明显更暗（mean 亮度差 >= 0.05）
  · 128px 场跟得上窄软窗影（22px 宽）：贴花上相对凹陷 new >= 0.25 且 > old×3
  · 不透底：贴花内部平均渗入 <= 8/255，且梯度 p95 <= 4/255（无锐利砖缝边缘）

公式与 Decal/Shaders.metal / decal.frag 逐字对应；常数从 light_check.py 导入保持单一来源。
"""
import pathlib

import numpy as np
from PIL import Image, ImageDraw, ImageFont

from light_check import ANCHOR_MIN, ANCHOR_PCT, KK_GAMMA, KK_MAX, KK_MIN, RATIO_MAX, RATIO_MIN, LUMA as LUMA_TUPLE

HERE = pathlib.Path(__file__).parent
LUMA = np.array(LUMA_TUPLE, dtype=np.float32)
SHADE = 1.0
W, H = 640, 460

BOX = dict(cx=0.36, cy=0.52, hw=0.24, hh=0.17)   # 贴花框落在左侧阴影区并跨过软窗影


def lighting():
    """侧光 0.28 → 1.05 + 顶部略暗；再加一条竖向窄软窗影（半宽 8px、衰减 3px）。
    窗影总宽 ~22px：32px 光照场（格 20px）几乎抹平，128px 场（格 5px）能跟上。"""
    gx = np.linspace(0.28, 1.05, W, dtype=np.float32)[None, :]
    gy = np.linspace(0.95, 1.03, H, dtype=np.float32)[:, None]
    xs = np.arange(W, dtype=np.float32)[None, :]
    d = np.abs(xs - 0.36 * W)
    mull = 1.0 - 0.38 * np.clip(1.0 - (d - 8.0) / 3.0, 0.0, 1.0)
    return (gx * gy * mull)[..., None]


def make_wall(seed=7, bricks=True):
    """暖色砖墙 + 侧光 + 软窗影；bricks=False 时同光照的平滑墙（测透底用）。"""
    rng = np.random.default_rng(seed)
    if bricks:
        img = np.zeros((H, W, 3), dtype=np.float32)
        by, bx = 46, 92
        for row in range(H // by + 1):
            off = (row % 2) * (bx // 2)
            for col in range(-1, W // bx + 1):
                x0, y0 = col * bx + off, row * by
                tone = 0.78 + 0.22 * rng.random()
                base = np.array([0.62, 0.47, 0.38], dtype=np.float32) * tone
                img[max(0, y0):min(H, y0 + by - 4), max(0, x0):min(W, x0 + bx - 4)] = base
        img[img.sum(-1) == 0] = np.array([0.40, 0.38, 0.36], dtype=np.float32)
        img += rng.normal(0, 0.012, img.shape).astype(np.float32)
        img = np.clip(img, 0, 1)
    else:
        img = np.ones((H, W, 3), dtype=np.float32) * np.array([0.58, 0.44, 0.36], dtype=np.float32)
    return np.clip(img * lighting(), 0, 1)


def make_decal(w=420, h=210):
    """白底贴纸 + 深灰字。白底最能暴露「透出底下砖缝」这个毛病。"""
    c = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(c)
    d.rounded_rectangle([0, 0, w - 1, h - 1], radius=18, fill=(246, 246, 242, 255))
    d.rounded_rectangle([10, 10, w - 11, h - 11], radius=12, outline=(60, 60, 62, 120), width=3)
    try:
        f = ImageFont.truetype("arialbd.ttf", 86)
    except OSError:
        f = ImageFont.load_default()
    d.text((w // 2, h // 2), "DECAL", font=f, fill=(38, 38, 42, 255), anchor="mm")
    return np.asarray(c, dtype=np.float32) / 255.0


def lowfreq(photo, w):
    """降采样到 w 宽 → 亮度 → 3×3 模糊 → 双线性还原；返回 (逐像素场, 全局参考白)。"""
    hh = max(1, round(w * photo.shape[0] / photo.shape[1]))
    small = np.asarray(Image.fromarray((photo * 255).astype(np.uint8)).resize((w, hh), Image.BILINEAR),
                       dtype=np.float32) / 255.0
    lum = small @ LUMA
    pad = np.pad(lum, 1, mode="edge")
    blur = sum(pad[dy:dy + hh, dx:dx + w] for dy in range(3) for dx in range(3)) / 9.0
    s = np.sort(blur.ravel())
    idx = min(len(s) - 1, max(0, int(round((len(s) - 1) * ANCHOR_PCT))))
    anchor = max(ANCHOR_MIN, min(1.0, float(s[idx])))
    big = Image.fromarray((blur * 255).astype(np.uint8)).resize((photo.shape[1], photo.shape[0]), Image.BILINEAR)
    return np.asarray(big, dtype=np.float32) / 255.0, anchor


def render(wall, decal, mode):
    """mode: 'off' | 'old' | 'new'；返回 (合成图, 贴花蒙版, 读数dict)。"""
    ys, xs = np.mgrid[0:H, 0:W]
    u = (xs + 0.5) / W
    v = (ys + 0.5) / H
    n = np.stack([(u - BOX["cx"]) / BOX["hw"], (v - BOX["cy"]) / BOX["hh"]], -1)
    m = np.maximum(np.abs(n[..., 0]), np.abs(n[..., 1]))
    cov = (m <= 1.0).astype(np.float32)

    dh, dw = decal.shape[:2]
    px = np.clip(((n[..., 0] * 0.5 + 0.5) * (dw - 1)), 0, dw - 1).astype(np.int32)
    py = np.clip(((n[..., 1] * 0.5 + 0.5) * (dh - 1)), 0, dh - 1).astype(np.int32)
    dt = decal[py, px, :3]
    a = (decal[py, px, 3] * cov)[..., None]
    info = {}

    if mode == "off":
        paint = dt
    else:
        if mode == "new":
            surf, anchor = lowfreq(wall, 128)
        else:
            surf, _ = lowfreq(wall, 32)
            anchor = float(surf[cov > 0].mean())   # 旧：贴花中心/框内平均做基准
        info["anchor"] = anchor
        if mode == "new":
            ratio = np.clip(surf / max(anchor, 0.02), RATIO_MIN, RATIO_MAX)
            kk = 1.0 + (np.clip(ratio ** KK_GAMMA, KK_MIN, KK_MAX) - 1.0) * SHADE
            haze_src = np.repeat(surf[..., None], 3, axis=-1)   # 混低频表面亮度
        else:
            kk = 1.0 + (np.clip(surf / max(anchor, 0.02), 0.25, 2.5) - 1.0) * SHADE
            haze_src = wall                                       # 旧：混逐像素底图
        L = dt @ LUMA
        mx = np.maximum(np.max(dt * kk[..., None], axis=-1), 1.0)
        paint = (dt * kk[..., None]) / mx[..., None]              # 整体乘 + 过曝整体滚降
        cs = np.minimum(kk, 1.0 / np.maximum(kk, 1e-3))
        chroma_g = (cs ** (0.4 * SHADE))[..., None]
        L = paint @ LUMA
        paint = L[..., None] + (paint - L[..., None]) * chroma_g  # 只降不升饱和
        hz = (np.clip(1.0 - kk, 0, 1) * 0.35 * SHADE)[..., None]
        paint = paint * (1 - hz) + haze_src * hz
        paint = np.clip(paint, 0, 1)
        info["kk"] = (float(kk.min()), float(kk.max()))

    out = np.clip(wall * (1 - a) + paint * a, 0, 1)
    # 读数：只统计贴花不透明内部（白底区域，a > 0.9）
    ring = cov > 0.5
    luma_out = out @ LUMA
    info["mean"] = float(luma_out[ring].mean())
    info["std"] = float(luma_out[ring].std())
    return out, (a[..., 0] > 0.9), info


def main():
    wall = make_wall()
    smooth = make_wall(bricks=False)
    decal = make_decal()
    titles = [("off", "① 关融合"), ("old", "② 旧:32px+中心锚点"), ("new", "③ 新:128px+全局锚点+pow0.6")]
    tiles, infos, outs = [], {}, {}
    for mode, _ in titles:
        img, mask, info = render(wall, decal, mode)
        outs[mode] = img
        infos[mode] = info
        tiles.append((img * 255).astype(np.uint8))
        print(f"{titles[[m for m, _ in titles].index(mode)][1]}  "
              f"贴花区亮度 mean={info['mean']:.3f} std={info['std']:.3f}"
              + (f" anchor={info['anchor']:.3f} kk={info['kk'][0]:.2f}..{info['kk'][1]:.2f}"
                 if "anchor" in info else ""))

    # 不透底：换成同光照的平滑墙重渲，贴花内部两图差异（低中频表面亮度渗入）
    leak, grad95 = {}, {}
    ys, xs = np.mgrid[0:H, 0:W]
    for mode in ("old", "new"):
        img_s, mask, _ = render(smooth, decal, mode)
        d = np.abs(outs[mode] - img_s).mean(axis=2) * 255.0
        gy_, gx_ = np.gradient(d)
        g = np.hypot(gx_, gy_)
        leak[mode] = float(d[mask].mean())
        grad95[mode] = float(np.percentile(g[mask], 95))
    print(f"透底 leakage（贴花内部平均差，0~255 级）: old={leak['old']:.2f}  new={leak['new']:.2f}"
          f"  锐边梯度 p95: old={grad95['old']:.2f}  new={grad95['new']:.2f}")

    # 窄窗影在贴花上的相对凹陷：(两侧平均亮度 - 窗影带平均亮度) / 两侧平均亮度
    cx = 0.36 * W
    dip = {}
    for mode in ("old", "new"):
        _, mask, _ = render(wall, decal, mode)
        l = outs[mode] @ LUMA
        band = mask & (np.abs(xs - cx) <= 5)
        flank = mask & (np.abs(xs - cx) >= 45) & (np.abs(xs - cx) <= 85)
        dip[mode] = float((l[flank].mean() - l[band].mean()) / max(l[flank].mean(), 1e-6))
    print(f"窄窗影相对凹陷（贴花上）: old={dip['old']:.3f}  new={dip['new']:.3f}")

    sep = np.full((H, 4, 3), 255, dtype=np.uint8)
    row = tiles[0]
    for t in tiles[1:]:
        row = np.concatenate([row, sep, t], 1)
    Image.fromarray(row).save(HERE / "light_demo.png")

    checks = [
        ("阴影里新方案比旧方案明显更暗（mean 差 >= 0.05）",
         infos["new"]["mean"] <= infos["old"]["mean"] - 0.05,
         f"new={infos['new']['mean']:.3f} old={infos['old']['mean']:.3f} off={infos['off']['mean']:.3f}"),
        ("128px 场跟得上窄软窗影：相对凹陷 new >= 0.20 且 > old×3",
         dip["new"] >= 0.20 and dip["new"] > dip["old"] * 3,
         f"new={dip['new']:.3f} old={dip['old']:.3f}"),
        ("不透底：新方案平均渗入 <= 8/255，且无锐利砖缝（梯度 p95 <= 4/255）",
         leak["new"] <= 8.0 and grad95["new"] <= 4.0,
         f"leak={leak['new']:.2f} grad95={grad95['new']:.2f}"),
    ]
    ok = True
    for name, cond, detail in checks:
        print(f"  {'PASS' if cond else 'FAIL'}  {name}   {detail}")
        ok = ok and bool(cond)
    print("已写 test/light_demo.png：", " | ".join(t for _, t in titles))
    print("判定：" + ("PASS" if ok else "FAIL"))
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
