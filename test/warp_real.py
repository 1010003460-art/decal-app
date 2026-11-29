"""用真实照片 + 真实模型深度，验证「贴纸卷上曲面」的最终效果。

链路：深度图 → 沿 x 的弧长积分 → 贴花 uv 重映射 → 渲染。
和 warp_check.py 的区别：那边用解析圆柱验证数学，这里用模型给的真实深度。

用法：python test/warp_real.py
需要 depthmaps/<name>_depth.png（由 CI 的 run_depth.swift 产出）
"""
import json
import pathlib
import numpy as np
from PIL import Image, ImageDraw

HERE = pathlib.Path(__file__).parent
ROOT = HERE.parent


def load_depth(path, w, h):
    d = np.asarray(Image.open(path).convert("L"), np.float32) / 255.0
    return np.asarray(Image.fromarray((d * 255).astype(np.uint8)).resize((w, h), Image.BILINEAR),
                      np.float32) / 255.0


def arc_lut(depth_row, strength):
    """一行深度 → 累积弧长 LUT，归一化到 [0,1]。"""
    g = np.gradient(depth_row) * strength
    step = np.sqrt(1.0 + g * g)
    arc = np.concatenate([[0.0], np.cumsum(step[:-1])])
    return arc / max(arc[-1], 1e-6)


def main():
    tag = "bottle"
    info = json.loads((ROOT / f"test/chk_{tag}.json").read_text(encoding="utf-8"))
    photo = np.asarray(Image.open(ROOT / "test" / info["img"]).convert("RGB"), np.float32) / 255.0
    H, W = photo.shape[:2]

    dpath = ROOT / f"depthmaps/{tag}_depth.png"
    if not dpath.exists():
        raise SystemExit(f"缺深度图 {dpath}，先在 CI 跑 probe-depth 然后下载 artifact")
    depth = load_depth(dpath, W, H)

    # 单应：贴花平面 → 屏幕
    src = (ROOT / "test/ref_check.py").read_text(encoding="utf-8")
    exec(src.split("def run(")[0], globals())   # 函数内的 exec 默认进不了局部作用域
    Hm = dlt(info["corners"])
    Minv = np.linalg.inv(Hm)

    ys, xs = np.mgrid[0:H, 0:W]
    Q = Minv @ np.stack([xs + 0.5, ys + 0.5, np.ones_like(xs)], -1).reshape(-1, 3).T
    uv = (Q[:2] / Q[2]).T.reshape(H, W, 2)

    c = np.array([info["center"]["x"], info["center"]["y"]], np.float32)
    hw, hh = info["half"]
    rot = np.radians(info["rot"])
    ca, sa = np.cos(rot), np.sin(rot)
    d = uv - c
    e = np.stack([ca * d[..., 0] + sa * d[..., 1], -sa * d[..., 0] + ca * d[..., 1]], -1)
    n = e / np.array([hw, hh], np.float32)
    m = np.maximum(np.abs(n[..., 0]), np.abs(n[..., 1]))
    cov = m <= 1.0

    def make_test_decal(w=480, h=900):
        """网格图案：压缩/拉伸一眼可见。真实的 MAX 文字压到 113px 宽会糊成条纹，看不出形变。"""
        im = Image.new("RGBA", (w, h), (250, 248, 240, 255))
        dr = ImageDraw.Draw(im)
        for i in range(0, w, 60):
            dr.line([(i, 0), (i, h)], fill=(200, 60, 50, 255), width=5)
        for j in range(0, h, 60):
            dr.line([(0, j), (w, j)], fill=(40, 95, 165, 255), width=5)
        dr.ellipse([w // 2 - 90, h // 2 - 90, w // 2 + 90, h // 2 + 90],
                   outline=(25, 25, 25, 255), width=9)
        dr.rectangle([2, 2, w - 3, h - 3], outline=(25, 25, 25, 255), width=7)
        return np.asarray(im, np.float32) / 255.0

    dec = make_test_decal()
    dh, dw = dec.shape[:2]

    def render(strength, bx0, bx1, by0, by1):
        out = photo.copy()
        for y in range(by0, by1 + 1):
            seg = depth[y, bx0:bx1 + 1].astype(np.float64)
            # 必须先平滑：深度存的是 8bit PNG，1/255 的量化噪声乘 strength 会被放大成假梯度，
            # 累积出来就是竖条纹。5 点二项式核，代价可忽略。
            k = np.array([1, 4, 6, 4, 1], np.float64); k /= k.sum()
            seg = np.convolve(np.pad(seg, 2, mode="edge"), k, "valid")
            # 梯度 clamp：瓶子轮廓处深度骤降，不夹住会让单个像素主导积分
            g = np.clip(np.gradient(seg) * strength, -4.0, 4.0)
            arc = np.concatenate([[0.0], np.cumsum(np.sqrt(1.0 + g * g)[:-1])])
            u = arc / max(arc[-1], 1e-9)
            v = (np.arange(bx0, bx1 + 1) * 0 + (y - by0) / max(by1 - by0, 1))

            sx = np.clip(u * (dw - 1), 0, dw - 1.001)
            sy = np.clip(v * (dh - 1), 0, dh - 1.001)
            ix, iy = sx.astype(int), sy.astype(int)
            fx, fy = (sx - ix)[:, None], (sy - iy)[:, None]
            patch = (dec[iy, ix] * (1 - fx) * (1 - fy) + dec[iy, ix + 1] * fx * (1 - fy)
                     + dec[iy + 1, ix] * (1 - fx) * fy + dec[iy + 1, ix + 1] * fx * fy)
            a = patch[:, 3:4]
            out[y, bx0:bx1 + 1] = out[y, bx0:bx1 + 1] * (1 - a) + patch[:, :3] * a
        return out

    # 贴着瓶身的框：用深度图找瓶身横向范围，只取标签那一段高度
    row = depth[int(H * 0.62)]
    fg = np.where(row > 0.35)[0]
    bx0, bx1 = int(fg.min()) + 4, int(fg.max()) - 4
    by0, by1 = int(H * 0.38), int(H * 0.72)
    print(f"瓶身框 x={bx0}..{bx1} ({bx1-bx0}px)  y={by0}..{by1}")

    imgs = [photo]
    for st in (0.0, 350.0, 700.0):
        imgs.append(render(st, bx0, bx1, by0, by1))
    sep = np.full((H, 6, 3), 1.0, np.float32)
    row = imgs[0]
    for im in imgs[1:]:
        row = np.concatenate([row, sep, im], 1)
    outp = ROOT / "test/warp_real.png"
    Image.fromarray((np.clip(row, 0, 1) * 255).astype(np.uint8)).save(outp)
    print("已写", outp, "  原图 / 平面(0) / 弧长(350) / 弧长(700)")


if __name__ == "__main__":
    main()
