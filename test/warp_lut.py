"""弧长扭曲的最终形态验证：CPU 生成 LUT → 按 shader 的真实路径渲染。

和 warp_real.py 的区别：
  · warp_real 逐行重算弧长并把贴花铺满整个框（不考虑贴花框在平面内缩进）
  · 这里产出**和 shared Warp.lut2D 同一份双向 LUT**（33×16 的 u′、v′），渲染时严格走
    「屏幕像素 → hinv → uv → n → 查 LUT → 贴花 texel」，边界用未重映射的 n0
  · 判据是连续的，不做平面/曲面分类：平面残差为 0 → LUT 自动退化成恒等

关键设计（Phase 1 对齐 shared/Warp.kt lut2D）：深度是**相对**的，绝对尺度不可知，所以用
    残差 = 平滑后深度 − 二维平面拟合（平面在深度图上就是线性的）
    归一化 = 残差 / 整块原始深度跨度（不是残差自身跨度：否则平面边缘残差会被放大成假弯）
    gu/gv = d(归一化残差)/du,dv（u,v∈[0,1]），clamp ±3.0
    arc_u = ∫ sqrt(1 + (gain·gate·gu)²) du，arc_v 同理沿 v
平面：残差 ≈ 0 → arc 恒等。曲面：arc 变长。**没有任何 if 判断平/曲。**

用法：python test/warp_lut.py   （verify() 断言与 Warp2DTest 同口径）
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
    """高斯平滑。必须和 Warp.swift 的 gaussKernel 逐字对应：
    同样的 3σ 截断、同样的归一化 —— 两边口径一分裂，同一个 gain 会算出不同的弧长，
    视觉调参就变成对着两套数字猜。"""
    if sigma <= 0:
        return np.asarray(a, np.float64)
    r = int(np.ceil(sigma * 3))
    x = np.arange(-r, r + 1)
    g = np.exp(-x * x / (2 * sigma * sigma))
    g /= g.sum()
    return np.convolve(np.pad(a, r, mode="edge"), g, "valid")


def build_lut2d(dep, Hm, center, half, rot, imgW, imgH, gain=0.7, flat_gate=0.02, sigma=2.0):
    """shared Warp.lut2D 的 numpy 镜像：u′ 沿列、v′ 沿行；平面/退化返回 None。
    归一化（span=原始深度跨度）、梯度刻度（u/v∈[0,1]）、gain、maxSlope=3.0 与 Warp.lut() 相同。"""
    dh, dw = dep.shape
    ca, sa = np.cos(np.radians(rot)), np.sin(np.radians(rot))
    tu = np.linspace(0, 1, COLS)
    tv = np.linspace(0, 1, ROWS)

    raw = np.zeros((ROWS, COLS))
    for r, v in enumerate(tv):
        ey = (2 * v - 1) * half[1]
        ex = (2 * tu - 1) * half[0]
        dx, dy = ca * ex - sa * ey, sa * ex + ca * ey
        P = np.stack([center[0] + dx, center[1] + dy, np.ones(COLS)], 0)
        Q = Hm @ P
        px, py = Q[0] / Q[2], Q[1] / Q[2]
        raw[r] = bilin(dep, px * dw / imgW, py * dh / imgH)

    span = max(float(raw.max() - raw.min()), 1e-6)
    if span <= 0.004:
        return None

    # 二维平滑（u、v 都要）+ 二维平面拟合，残差才是「弯」
    sm = np.array([smooth1d(row, sigma) for row in raw])
    sm = np.array([smooth1d(col, sigma) for col in sm.T]).T
    xs = np.tile(np.linspace(-1, 1, COLS), (ROWS, 1))
    ys = np.tile(np.linspace(-1, 1, ROWS)[:, None], (1, COLS))
    A = np.stack([xs.ravel(), ys.ravel(), np.ones(ROWS * COLS)], 1)
    coef, *_ = np.linalg.lstsq(A, sm.ravel(), rcond=None)
    res = (sm - (A @ coef).reshape(ROWS, COLS)) / span
    rms = float(np.sqrt((res ** 2).mean()))
    gate = min(1.0, rms / flat_gate)
    if gate < 1e-4:
        return None

    du, dv = 1.0 / (COLS - 1), 1.0 / (ROWS - 1)
    gx = np.zeros_like(res)
    gy = np.zeros_like(res)
    for c in range(COLS):
        lo, hi = max(c - 1, 0), min(c + 1, COLS - 1)
        gx[:, c] = (res[:, hi] - res[:, lo]) / ((hi - lo) * du)
    for r in range(ROWS):
        lo, hi = max(r - 1, 0), min(r + 1, ROWS - 1)
        gy[r, :] = (res[hi, :] - res[lo, :]) / ((hi - lo) * dv)
    gu = np.clip(gain * gate * gx, -3.0, 3.0)
    gv = np.clip(gain * gate * gy, -3.0, 3.0)

    def integrate(g, axis):
        step = np.sqrt(1.0 + g * g)
        if axis == 1:
            arc = np.concatenate([np.zeros((ROWS, 1)),
                                  np.cumsum((step[:, :-1] + step[:, 1:]) * 0.5, axis=1)], 1)
            return arc / np.maximum(arc[:, -1:], 1e-9)
        arc = np.concatenate([np.zeros((1, COLS)),
                              np.cumsum((step[:-1, :] + step[1:, :]) * 0.5, axis=0)], 0)
        return arc / np.maximum(arc[-1:, :], 1e-9)

    out_u = integrate(gu, 1)
    out_v = integrate(gv, 0)
    info = dict(span=span, rms=rms, gate=gate,
                gu=(float(gu.min()), float(gu.max())), gv=(float(gv.min()), float(gv.max())))
    return out_u, out_v, info


def verify(tag, lu, lv):
    """2D 契约断言（与 Warp2DTest 同口径）。"""
    tu = np.tile(np.linspace(0, 1, COLS), (ROWS, 1))
    tv = np.tile(np.linspace(0, 1, ROWS)[:, None], (1, COLS))
    su = np.gradient(lu, axis=1) * (COLS - 1)
    sv = np.gradient(lv, axis=0) * (ROWS - 1)
    if tag == "building":
        # 真实深度图的白墙并不严格共面（门框/背景过渡），只能断言主形变接近恒等。
        # 严格「平面恒等」由 shared Warp2DTest 的合成平面保证。
        mid_u = float(np.median(su[:, COLS // 2]))
        mid_v = float(np.median(sv[ROWS // 2, :]))
        dev = max(float(np.abs(lu - tu).max()), float(np.abs(lv - tv).max()))
        assert abs(mid_u - 1.0) < 0.02, f"building u 中心拉伸 {mid_u}"
        assert abs(mid_v - 1.0) < 0.06, f"building v 中心拉伸 {mid_v}"
        print(f"    [check] building u中心={mid_u:.3f} v中心={mid_v:.3f} maxdev={dev:.4f} OK")
    elif tag == "bottle":
        mid = float(np.median(su[:, COLS // 2]))
        side = float(min(np.median(su[:, 3]), np.median(su[:, COLS - 4])))
        assert mid < 0.95, f"bottle 中心 u 应压扁: {mid}"
        assert side > mid * 1.3, f"bottle 两侧应更陡: side={side} mid={mid}"
        dv = max(float(np.abs(lv - tv).max()), float(np.abs(lv[:, :] - tv).max()))
        assert dv < 0.01, f"bottle 纵向应恒等: dev={dv}"
        print(f"    [check] bottle 中心u={mid:.3f} 侧u={side:.3f} v恒等dev={dv:.5f} OK")
    else:
        print(f"    [check] {tag} u中心={float(np.median(su[:, COLS // 2])):.3f} "
              f"v中心={float(np.median(sv[ROWS // 2, :])):.3f} (无硬断言，观感项)")


def render(photo, dep, Hm, center, half, rot, dec, lut_u, lut_v=None):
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
    nx0, ny0 = ex / half[0], ey / half[1]

    tu = np.clip(nx0 * 0.5 + 0.5, 0, 1)
    tv = np.clip(ny0 * 0.5 + 0.5, 0, 1)
    rx = bilin(lut_u, tu * (lut_u.shape[1] - 1), tv * (lut_u.shape[0] - 1))
    nx = rx * 2 - 1
    if lut_v is not None:
        ry = bilin(lut_v, tu * (lut_v.shape[1] - 1), tv * (lut_v.shape[0] - 1))
        ny = ry * 2 - 1
    else:
        ny = ny0

    # 贴花的边界由**未重映射**的 nx0/ny0 决定：重映射后的值恒在 [-1,1]，
    # 拿它判边界等于永不裁剪（第一次跑就踩了，贴图横向糊到背景上）
    m = np.maximum(np.abs(nx0), np.abs(ny0))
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
    tu1 = np.tile(np.linspace(0, 1, COLS), (ROWS, 1))
    tv1 = np.tile(np.linspace(0, 1, ROWS)[:, None], (1, COLS))
    for sigma, g in combos:
        got = build_lut2d(dep, Hm, center, half, rot, W, H, gain=g, sigma=sigma)
        if got is None:
            print(f"  {tag:9s} σ={sigma:<4} gain={g:<4} 平面/退化 → 恒等")
            imgs.append(render(photo, dep, Hm, center, half, rot, dec, tu1, tv1))
            continue
        lu, lv, info = got
        imgs.append(render(photo, dep, Hm, center, half, rot, dec, lu, lv))
        su = np.gradient(lu, axis=1) * (COLS - 1)
        sv = np.gradient(lv, axis=0) * (ROWS - 1)
        mid_u = float(np.median(su[:, COLS // 2]))
        mid_v = float(np.median(sv[ROWS // 2, :]))
        jit_u = float(np.median(np.abs(np.diff(lu, 2, axis=1))) * (COLS - 1) ** 2)
        print(f"  {tag:9s} σ={sigma:<4} gain={g:<4} 跨度={info['span']:.3f} gate={info['gate']:.2f} "
              f"u中心拉伸={mid_u:.3f} v中心拉伸={mid_v:.3f} 抖动u={jit_u:.4f}")
        if sigma == 2.0 and g == 0.7:
            verify(tag, lu, lv)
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
