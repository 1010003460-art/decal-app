"""弧长扭曲的最终形态验证：CPU 生成 LUT → 按 shader 的真实路径渲染。

和 warp_real.py 的区别：
  · warp_real 逐行重算弧长并把贴花铺满整个框（不考虑贴花框在平面内缩进）
  · 这里产出**和 Swift 端同一份 LUT**（rows×cols），渲染时严格走
    「屏幕像素 → hinv → uv → n → 查 LUT → 贴花 texel」，与 Shaders.metal 一致
  · 判据是连续的，不做平面/曲面分类：平面残差为 0 → LUT 自动退化成恒等

关键设计：深度是**相对**的，绝对尺度不可知，所以用
    残差 = 深度 − 行内线性拟合（平面在深度图上就是线性的）
    归一化 = 残差 / 整块深度跨度
    g = d(归一化残差)/du      ← 无量纲
    arc = ∫ sqrt(1 + (gain·g)²) du
平面：残差 ≈ 0 → arc 恒等。曲面：arc 变长。**没有任何 if 判断平/曲。**

用法：python test/warp_lut.py
"""
import json
import pathlib
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = pathlib.Path(__file__).parent
ROOT = HERE.parent
ROWS, COLS = 16, 33


def dlt(quad_img):
    src = [(0, 0), (1, 0), (1, 1), (0, 1)]
    A = []
    for (u, v), (x, y) in zip(src, quad_img):
        A.append([u, v, 1, 0, 0, 0, -x * u, -x * v, -x])
        A.append([0, 0, 0, u, v, 1, -y * u, -y * v, -y])
    _, _, Vt = np.linalg.svd(np.array(A, dtype=np.float64))
    h = Vt[-1]
    return (h / h[-1]).reshape(3, 3)


def bilin(tex, x, y):
    single = tex.ndim == 2
    t3 = tex[..., None] if single else tex
    h, w = t3.shape[:2]
    x = np.clip(x, 0, w - 1.001)
    y = np.clip(y, 0, h - 1.001)
    x0 = np.floor(x).astype(np.int32)
    y0 = np.floor(y).astype(np.int32)
    tx, ty = (x - x0)[..., None], (y - y0)[..., None]
    a = t3[y0, x0] * (1 - tx) + t3[y0, x0 + 1] * tx
    b = t3[y0 + 1, x0] * (1 - tx) + t3[y0 + 1, x0 + 1] * tx
    out = a * (1 - ty) + b * ty
    return out[..., 0] if single else out


def smooth1d(a, sigma=0.0):
    """5 点二项式打底；sigma>0 再叠一个高斯。
    深度图是 8bit，1/255 的量化噪声除以深度跨度后被放大成「每列几个百分点」，
    乘 gain 再乘 cols 就是十几倍的假斜率 —— 不平滑的话红线会抖成锯齿。"""
    k = np.array([1, 4, 6, 4, 1], np.float64)
    k /= k.sum()
    pad = np.pad(a, 2, mode="edge")
    out = sum(pad[i:i + a.size] * k[i] for i in range(5))
    if sigma > 0:
        r = int(np.ceil(sigma * 3))
        x = np.arange(-r, r + 1)
        g = np.exp(-x * x / (2 * sigma * sigma))
        g /= g.sum()
        out = np.convolve(np.pad(out, r, mode="edge"), g, "valid")
    return out


def build_lut(dep, Hm, center, half, rot, imgW, imgH, gain=0.7, flat_gate=0.02, sigma=2.0):
    """产出 rows×cols 的 LUT：LUT[r][c] = 该点在贴花上的归一化弧长位置（0..1）。"""
    dh, dw = dep.shape
    ca, sa = np.cos(np.radians(rot)), np.sin(np.radians(rot))
    tu = np.linspace(0, 1, COLS)
    tv = np.linspace(0, 1, ROWS)

    out = np.tile(tu, (ROWS, 1))
    inside = np.zeros((ROWS, COLS), bool)

    # 1) 采一遍深度场
    raw = np.zeros((ROWS, COLS))
    for r, v in enumerate(tv):
        ey = (2 * v - 1) * half[1]
        ex = (2 * tu - 1) * half[0]
        dx, dy = ca * ex - sa * ey, sa * ex + ca * ey
        P = np.stack([center[0] + dx, center[1] + dy, np.ones(COLS)], 0)
        Q = Hm @ P
        px, py = Q[0] / Q[2], Q[1] / Q[2]
        inside[r] = (px > 0) & (px < imgW) & (py > 0) & (py < imgH)
        raw[r] = bilin(dep, px * dw / imgW, py * dh / imgH)

    span = max(float(raw[inside].max() - raw[inside].min()) if inside.any() else 0.0, 1e-6)
    du = 1.0 / (COLS - 1)

    # 2) 二维平滑：u 方向和 v 方向都要。只平滑 u 会让相邻行的扭曲强度错开，
    #    贴花上的竖线会被切成一段段横向错位的小台阶（第一次就跑出来了）
    sm = np.array([smooth1d(row, sigma) for row in raw])
    sm = np.array([smooth1d(col, sigma) for col in sm.T]).T

    # 3) 二维平面拟合。平面在深度图上就是一个斜面（透视 + 表面姿态），
    #    拟合掉它，剩下的残差才是「弯」。逐行拟合会让行与行的残差基线漂移。
    xs = np.tile(np.linspace(-1, 1, COLS), (ROWS, 1))
    ys = np.tile(np.linspace(-1, 1, ROWS)[:, None], (1, COLS))
    A = np.stack([xs.ravel(), ys.ravel(), np.ones(ROWS * COLS)], 1)
    coef, *_ = np.linalg.lstsq(A, sm.ravel(), rcond=None)
    res = (sm - (A @ coef).reshape(ROWS, COLS)) / span     # 归一化残差，无量纲

    # 4) 整块一个 gate：这块区域到底是不是平的。逐行算会让每行强度不同，
    #    和逐行拟合叠加就是上面那种台阶。平面 → gate 趋 0 → LUT 退化成恒等。
    gate = min(1.0, float(np.sqrt((res ** 2).mean())) / flat_gate)

    for r in range(ROWS):
        g = np.clip(np.gradient(res[r]) / du, -3.0, 3.0)
        step = np.sqrt(1.0 + (gain * gate * g) ** 2)
        arc = np.concatenate([[0.0], np.cumsum((step[:-1] + step[1:]) * 0.5)]) * du
        out[r] = arc / max(arc[-1], 1e-9)
    return out, raw, span


def render(photo, dep, Hm, center, half, rot, dec, lut):
    H, W = photo.shape[:2]
    dh, dw = dep.shape
    Minv = np.linalg.inv(Hm)
    ys, xs = np.mgrid[0:H, 0:W]
    P = np.stack([xs + 0.5, ys + 0.5, np.ones_like(xs)], -1).reshape(-1, 3).T
    Q = Minv @ P
    uv = (Q[:2] / Q[2]).T.reshape(H, W, 2)

    ca, sa = np.cos(np.radians(rot)), np.sin(np.radians(rot))
    d = uv - np.array(center)
    ex = ca * d[..., 0] + sa * d[..., 1]
    ey = -sa * d[..., 0] + ca * d[..., 1]
    nx0, ny = ex / half[0], ey / half[1]

    tu = np.clip(nx0 * 0.5 + 0.5, 0, 1)
    tv = np.clip(ny * 0.5 + 0.5, 0, 1)
    rx = bilin(lut, tu * (lut.shape[1] - 1), tv * (lut.shape[0] - 1))
    nx = rx * 2 - 1

    # 贴花的边界由**未重映射**的 nx0 决定：重映射后的值恒在 [-1,1]，
    # 拿它判边界等于永不裁剪（第一次跑就踩了，贴图横向糊到背景上）
    m = np.maximum(np.abs(nx0), np.abs(ny))
    a = (m < 1.0).astype(np.float32)
    t = bilin(dec, np.clip(nx * 0.5 + 0.5, 0, 1) * (dec.shape[1] - 1),
              np.clip(ny * 0.5 + 0.5, 0, 1) * (dec.shape[0] - 1))
    t[..., 3] *= a
    return photo * (1 - t[..., 3:4]) + t[..., :3] * t[..., 3:4]


def make_decal(w=480, h=480):
    im = Image.new("RGBA", (w, h), (250, 248, 240, 255))
    dr = ImageDraw.Draw(im)
    for i in range(0, w, 60):
        dr.line([(i, 0), (i, h)], fill=(200, 60, 50, 255), width=5)
    for j in range(0, h, 60):
        dr.line([(0, j), (w, j)], fill=(40, 95, 165, 255), width=5)
    dr.ellipse([w // 2 - 110, h // 2 - 110, w // 2 + 110, h // 2 + 110],
               outline=(25, 25, 25, 255), width=9)
    dr.rectangle([2, 2, w - 3, h - 3], outline=(25, 25, 25, 255), width=7)
    return np.asarray(im, np.float32) / 255.0


def app_half(Hm, center, hu, decal_aspect):
    """和 Editor.decalHalf() 同一套算法：用雅可比还原贴花自身宽高比。
    App 里贴花的 half 不是随手给的 —— 它保证了「平面上贴花不变形」。
    测试里手填 half 会得到一张被框比例拉扁的贴纸，看扭曲时会误判。"""
    e = 1e-3
    p0 = Hm @ np.array([center[0], center[1], 1.0])
    p1 = Hm @ np.array([center[0] + e, center[1], 1.0])
    p2 = Hm @ np.array([center[0], center[1] + e, 1.0])
    p0, p1, p2 = p0[:2] / p0[2], p1[:2] / p1[2], p2[:2] / p2[2]
    jx = np.hypot(*(p1 - p0)) / e
    jy = np.hypot(*(p2 - p0)) / e
    ratio = (jx / jy) * decal_aspect
    a, b = hu, hu * ratio
    if ratio > 1:
        b, a = hu, hu / ratio
    mx = max(a, b)
    if mx > 0.46:
        a, b = a * 0.46 / mx, b * 0.46 / mx
    return (a, b)


def case(tag, corners, center, hu, rot, combos=((0.0, 0.0), (2.0, 0.35), (2.0, 0.7), (2.0, 1.4))):
    info = json.loads((HERE / f"chk_{tag}.json").read_text(encoding="utf-8"))
    photo = np.asarray(Image.open(HERE / info["img"]).convert("RGB"), np.float32) / 255.0
    H, W = photo.shape[:2]
    dep = np.asarray(Image.open(ROOT / f"depthmaps/{tag}_depth.png").convert("L"),
                     np.float32) / 255.0
    Hm = dlt(corners)
    dec = make_decal()
    half = app_half(Hm, center, hu, 1.0)   # 贴花 480×480，aspect = 1

    imgs = [photo]
    for sigma, g in combos:
        lut, raw, span = build_lut(dep, Hm, center, half, rot, W, H, gain=g, sigma=sigma)
        out = render(photo, dep, Hm, center, half, rot, dec, lut)
        slopes = np.gradient(lut, axis=1) * (COLS - 1)
        mid = float(np.median(slopes[:, COLS // 2]))
        # 抖动：LUT 的二阶差分。>0.02 就是红线上肉眼可见的弯折
        jit = float(np.median(np.abs(np.diff(lut, 2, axis=1))) * (COLS - 1) ** 2)
        print(f"  {tag:9s} σ={sigma:<4} gain={g:<4} 跨度={span:.3f} "
              f"中心拉伸={mid:.3f} 抖动={jit:.4f}")
        imgs.append(out)
    return imgs, photo


def main():
    # 瓶身：框收紧到瓶体本身（圆柱段），方贴花，u 方向正对横向曲率
    bottle = ([172, 250], [296, 250], [296, 460], [172, 460])
    # 脸：额头/面颊，曲面
    face = ([150, 300], [500, 300], [510, 700], [140, 700])
    # 建筑白墙：右侧那块平整的方格墙
    wall = ([560, 210], [700, 190], [700, 330], [560, 350])

    for name, tag, corners, center, hu, rot in [
        ("瓶身(圆柱)", "bottle", bottle, (0.5, 0.5), 0.45, 0),
        ("面颊(曲面)", "face", face, (0.5, 0.5), 0.45, 0),
        ("白墙(平面)", "building", wall, (0.5, 0.5), 0.45, 0),
    ]:
        print(name)
        imgs, _ = case(tag, corners, center, hu, rot)
        sep = np.full((imgs[0].shape[0], 6, 3), 1.0, np.float32)
        row = imgs[0]
        for im in imgs[1:]:
            row = np.concatenate([row, sep, im], 1)
        outp = HERE / f"warp_lut_{tag}.png"
        Image.fromarray((np.clip(row, 0, 1) * 255).astype(np.uint8)).save(outp)
        print("  已写", outp)


if __name__ == "__main__":
    main()
