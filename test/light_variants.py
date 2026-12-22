"""光照层：新旧实现在真实照片上的目视对比（tiles 均按「表面融合」100% 渲染）。

复刻 Shaders.metal / decal.frag 的完整融合链（单应/uv/贴花框全用 ref_check.py 的同一套 DLT）：
  左 = 旧实现：32px 光照场 + 贴花框中心锚点 + 旧 kk 范围(0.25..2.5) + haze 混逐像素底图
  右 = 新实现：128px 光照场 + 全局参考白(90 分位, 下限 0.30) + pow(0.6) 压缩(下限 0.45/上限 1.2) + haze 混低频

人工看这张图，不是自动判定。数值性质由 light_check.py / light_demo.py 锁。
"""
import json
import pathlib
import sys

import numpy as np
from PIL import Image

HERE = pathlib.Path(__file__).parent
sys.path.insert(0, str(HERE))
from light_check import ANCHOR_MIN, ANCHOR_PCT, KK_GAMMA, KK_MAX, KK_MIN, RATIO_MAX, RATIO_MIN, LUMA as LUMA_TUPLE

_src = (HERE / "ref_check.py").read_text(encoding="utf-8")
exec(_src.split("def run(")[0])          # 只取 dlt / grid_decal / bilinear，避开它的顶层测试

LUMA = np.array(LUMA_TUPLE, dtype=np.float32)
SHADE = 1.0


def kk_old(surf, anchor, shade):
    return 1.0 + (np.clip(surf / max(anchor, 0.02), 0.25, 2.5) - 1.0) * shade


def kk_new(surf, anchor, shade):
    ratio = np.clip(surf / max(anchor, 0.02), RATIO_MIN, RATIO_MAX)
    return 1.0 + (np.clip(ratio ** KK_GAMMA, KK_MIN, KK_MAX) - 1.0) * shade


def _paint(dt, kk, shade, haze_src):
    L = dt @ LUMA
    mx = np.maximum(np.max(dt * kk[..., None], axis=-1), 1.0)
    p = (dt * kk[..., None]) / mx[..., None]                 # 整体乘 + 过曝滚降
    cs = np.minimum(kk, 1.0 / np.maximum(kk, 1e-3))
    g = (cs ** (0.4 * shade))[..., None]
    L2 = p @ LUMA
    p = L2[..., None] + (p - L2[..., None]) * g              # 只降不升饱和
    hz = (np.clip(1.0 - kk, 0.0, 1.0) * 0.35 * shade)[..., None]
    return p * (1.0 - hz) + haze_src * hz


def paint_new(dt, surf, photo, anchor, shade):
    return _paint(dt, kk_new(surf, anchor, shade), shade, np.repeat(surf[..., None], 3, axis=-1))


def paint_old(dt, surf, photo, anchor, shade):
    return _paint(dt, kk_old(surf, anchor, shade), shade, photo)


def lowfreq_lum(photo, w=128):
    """降采样到 w 宽 → 亮度 → 3×3 模糊 → 双线性还原 + 全局参考白。"""
    H, W = photo.shape[:2]
    h = max(1, round(w * H / W))
    small = np.asarray(Image.fromarray((photo * 255).astype(np.uint8))
                       .resize((w, h), Image.BILINEAR), dtype=np.float32) / 255.0
    lum = small @ LUMA
    pad = np.pad(lum, 1, mode="edge")
    blur = sum(pad[dy:dy + h, dx:dx + w] for dy in range(3) for dx in range(3)) / 9.0
    s = np.sort(blur.ravel())
    idx = min(len(s) - 1, max(0, int(round((len(s) - 1) * ANCHOR_PCT))))
    anchor = max(ANCHOR_MIN, min(1.0, float(s[idx])))
    full = np.asarray(Image.fromarray((blur * 255).astype(np.uint8))
                      .resize((W, H), Image.BILINEAR), dtype=np.float32) / 255.0
    return full, anchor


def render(tag, mode):
    info = json.load(open(HERE / f"{tag}.json"))
    photo = np.asarray(Image.open(HERE / info["img"]).convert("RGB"), dtype=np.float32) / 255.0
    decal = np.asarray(Image.open(HERE / "decal.png").convert("RGBA"), dtype=np.float32) / 255.0
    H, W = photo.shape[:2]

    M = dlt(info["corners"])
    Minv = np.linalg.inv(M)
    ys, xs = np.mgrid[0:H, 0:W]
    P = np.stack([xs + 0.5, ys + 0.5, np.ones_like(xs)], -1).reshape(-1, 3).T
    Q = Minv @ P
    uv = (Q[:2] / Q[2]).T.reshape(H, W, 2)

    c = np.array([info["center"]["x"], info["center"]["y"]])
    hw, hh = info["half"]
    rot = np.radians(info["rot"])
    d = uv - c
    ca, sa = np.cos(rot), np.sin(rot)
    e = np.stack([ca * d[..., 0] + sa * d[..., 1], -sa * d[..., 0] + ca * d[..., 1]], -1)
    n = e / np.array([hw, hh])
    m = np.maximum(np.abs(n[..., 0]), np.abs(n[..., 1]))
    cov = (m <= 1.0).astype(np.float32)

    if mode == "new":
        surf, anchor = lowfreq_lum(photo, 128)
        fn = paint_new
    else:
        surf, _ = lowfreq_lum(photo, 32)
        anchor = float(surf[cov > 0].mean())   # 旧：贴花框内平均当基准
        fn = paint_old
    vt = np.clip(n * 0.5 + 0.5, 0, 1)
    dt = bilinear(decal[..., :3], vt[..., 0], vt[..., 1])
    da = bilinear(decal[..., 3:4], vt[..., 0], vt[..., 1])[..., 0]
    a = (da * cov)[..., None]

    p = np.clip(fn(dt, surf, photo, anchor, SHADE), 0, 1)
    out = photo * (1 - a) + p * a
    luma = (np.clip(out, 0, 1) @ LUMA)
    ring = cov > 0.5
    print(f"{tag} {mode}: anchor={anchor:.3f} 贴花区 mean={luma[ring].mean():.3f} std={luma[ring].std():.3f}")
    return (np.clip(out, 0, 1) * 255).astype(np.uint8)


if __name__ == "__main__":
    for tag in ["chk_bottle", "chk_face"]:
        a = render(tag, "old")
        b = render(tag, "new")
        sep = np.full((a.shape[0], 4, 3), 255, dtype=np.uint8)
        row = np.concatenate([a, sep, b], 1)
        out = HERE / f"light_{tag.replace('chk_', '')}.png"
        Image.fromarray(row).save(out)
        print("  已写", out.name)
    print("左＝旧(32px+中心锚点)  右＝新(128px+全局锚点+增益)  均 shade=100%")
