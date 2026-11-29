"""贴纸「卷上曲面」的数学验证。纯 numpy，不依赖模型。

核心问题：平面单应为什么在曲面上必然不产生扭曲？

因为平面单应 = 正交投影。圆柱上的点 P(θ) 正交投影到切平面，横坐标是 R·sinθ，
而屏幕上的位置**也是** R·sinθ —— 两者线性相关，所以贴纸在屏幕上不变形。
真实贴纸材料不可拉伸，贴纸内容应按**弧长** R·θ 均匀分布，投影到屏幕后才在
边缘被压缩。sinθ vs θ 就是「幻灯片」和「贴纸」的区别。

所以正确的采样坐标是弧长参数化：

    u(x) = ∫ sqrt(1 + (dz/dx)²) dx   （一维可分近似，对圆柱精确）

这个积分在 shader 里做不了（每像素独立，无法累积），但在 CPU 上是一次 cumsum。
本脚本验证两件事：
  1. 上面的积分对圆柱是否精确等于弧长（数值 vs 解析）
  2. 视觉上是否真的出现边缘压缩

用法：python test/warp_check.py
"""
import numpy as np
from PIL import Image, ImageDraw

W, H = 960, 620
CX, CY = W // 2, H // 2
R = 300.0                     # 圆柱半径（像素）
DX0, DX1 = CX - 210, CX + 210  # 贴纸在屏幕上的横向范围
DY0, DY1 = CY - 150, CY + 150


def cyl_depth(xs):
    """圆柱相对深度：0=远（边缘），1=近（正对相机）。"""
    t = xs - CX
    return np.where(np.abs(t) < R, np.sqrt(np.maximum(R * R - t * t, 0.0)) / R, 0.0)


def decal_tex(w=840, h=600):
    im = Image.new("RGB", (w, h), (252, 250, 244))
    d = ImageDraw.Draw(im)
    for i in range(0, w, 60):
        d.line([(i, 0), (i, h)], fill=(210, 70, 60), width=4)
    for j in range(0, h, 60):
        d.line([(0, j), (w, j)], fill=(40, 100, 170), width=4)
    d.ellipse([w // 2 - 130, h // 2 - 130, w // 2 + 130, h // 2 + 130],
              outline=(25, 25, 25), width=9)
    return np.asarray(im, np.float32) / 255.0


def arc_u(xs):
    """沿 x 的弧长参数化，归一化到 [0,1]（贴纸横向范围）。"""
    dep_px = cyl_depth(xs) * R                    # 相对深度 → 像素深度
    g = np.gradient(dep_px)                       # dz/dx，单位：像素/像素
    step = np.sqrt(1.0 + g * g)                   # 每像素对应的弧长
    arc = np.concatenate([[0.0], np.cumsum(step[:-1])])
    lo, hi = np.searchsorted(xs, DX0), np.searchsorted(xs, DX1)
    span = arc[hi] - arc[lo]
    return (arc - arc[lo]) / span


def render(use_arc):
    tex = decal_tex()
    th, tw = tex.shape[:2]
    xs = np.arange(W, dtype=np.float32)
    dep = cyl_depth(xs)
    shade = 0.22 + 0.78 * np.clip(dep, 0, 1) ** 1.1        # 瓶身明暗
    img = np.repeat(shade[None, :, None], H, 0).repeat(3, 2)

    u = arc_u(xs) if use_arc else (xs - DX0) / (DX1 - DX0)
    v = (np.arange(H, dtype=np.float32) - DY0) / (DY1 - DY0)

    x0, x1 = int(np.searchsorted(xs, DX0)), int(np.searchsorted(xs, DX1))
    y0, y1 = int(DY0), int(DY1)
    tu = np.clip((u[x0:x1] * (tw - 1)).astype(int), 0, tw - 1)
    tv = np.clip((v[y0:y1] * (th - 1)).astype(int), 0, th - 1)
    patch = tex[np.ix_(tv, tu)]
    # 贴纸只在 u∈[0,1] 内存在
    mask = ((u[x0:x1] >= 0) & (u[x0:x1] <= 1))[None, :] & np.ones((y1 - y0, 1), bool)
    img[y0:y1, x0:x1][mask] = patch[mask]
    return img


def main():
    print("1. 弧长积分 vs 解析解")
    xs = np.arange(W, dtype=np.float32)
    t = xs - CX
    ok = np.abs(t) < R * 0.95
    # 解析：θ = asin(t/R)
    theta = np.arcsin(np.clip(t / R, -1, 1))
    # 数值：cumsum 的弧长 / 半径
    dep_px = cyl_depth(xs) * R
    g = np.gradient(dep_px)
    arc = np.concatenate([[0.0], np.cumsum(np.sqrt(1.0 + g * g)[:-1])])
    c = np.searchsorted(xs, CX)
    num = (arc - arc[c]) / R
    err = np.abs(num[ok] - (theta[ok] - theta[c])).max()
    print(f"   数值 ∫secθ dx / R 与 asin(t/R) 最大偏差 {err:.5f} rad "
          f"= {np.degrees(err):.3f}°  {'PASS' if err < 0.01 else 'FAIL'}")

    print("2. 渲染对照")
    a = render(False)     # 平面（现状）
    b = render(True)      # 弧长（新）
    sep = np.full((H, 8, 3), 1.0, np.float32)
    row = np.concatenate([a, sep, b], 1)
    out = "test/warp_check.png"
    Image.fromarray((np.clip(row, 0, 1) * 255).astype(np.uint8)).save(out)
    print(f"   已写 {out}   左＝平面单应（现状）  右＝弧长参数化（新）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
