"""Phase 2 shader 端到端校验：用 Android 运行时导出的 LUT（warp_dump.bin）在 Python 里
按 decal.frag 同一条管线重渲染，与 App 导出 jpg 对拍（MAE / 像素对齐）。

依赖的探针（face.png）：
  am start ... --es probe_photo /data/local/tmp/face.png --es probe_decal /data/local/tmp/decal.png \
    --es probe_corners "134,406,554,406,554,616,134,616" --ez probe_dump_warp true --ez probe_save true
用法：python test/phase2_render_check.py [dump] [app_jpg]
"""
import sys

import numpy as np
from PIL import Image

HERE = __import__("pathlib").Path(__file__).parent
sys.path.insert(0, str(HERE))
import face_warp as FW      # noqa: E402
import light_check as LC    # noqa: E402
import light_demo as LD     # noqa: E402
import surface_lut as SL    # noqa: E402
import warp_lut as WL       # noqa: E402

CORNERS = [(134, 406), (554, 406), (554, 616), (134, 616)]
CENTER = (0.5, 0.5)
HALF = (0.3, 0.1992)
SHADE = 0.75
BOX = (205, 455, 485, 570)   # 对比区域 x0,y0,x1,y1


def main():
    dump_path = sys.argv[1] if len(sys.argv) > 1 else str(HERE / "android_probe/phase2/warp_dump.bin")
    app_path = sys.argv[2] if len(sys.argv) > 2 else str(HERE / "android_probe/phase2/face_phase2.jpg")
    raw = open(dump_path, "rb").read()
    cols, rows = np.frombuffer(raw[:8], dtype=">i4")
    lut = np.frombuffer(raw[8:], dtype=">f4").reshape(rows, cols, 4)

    face = np.asarray(Image.open(HERE / "face.png").convert("RGB"), np.float32) / 255.0
    decal = np.asarray(Image.open(HERE / "decal.png").convert("RGBA"), np.float32) / 255.0
    H, W = face.shape[:2]
    dh, dw = decal.shape[:2]

    Hm = WL.dlt(CORNERS)
    Minv = np.linalg.inv(Hm)
    ys, xs = np.mgrid[0:H, 0:W]
    P = np.stack([xs + 0.5, ys + 0.5, np.ones_like(xs)], -1).reshape(-1, 3).T
    Q = Minv @ P
    uv = (Q[:2] / Q[2]).T.reshape(H, W, 2)
    d = uv - np.array(CENTER)
    ex, ey = d[..., 0], d[..., 1]
    n0x, n0y = ex / HALF[0], ey / HALF[1]
    sx = np.clip(n0x * 0.5 + 0.5, 0, 1)
    sy = np.clip(n0y * 0.5 + 0.5, 0, 1)
    wpx = SL.sample_lut(lut[..., 0], sx, sy)
    wpy = SL.sample_lut(lut[..., 1], sx, sy)
    wpz = SL.sample_lut(lut[..., 2], sx, sy)
    wpw = SL.sample_lut(lut[..., 3], sx, sy)

    fx = np.clip((wpx * 2 - 1) * 0.5 + 0.5, 0, 1) * (dw - 1)
    fy = np.clip((wpy * 2 - 1) * 0.5 + 0.5, 0, 1) * (dh - 1)
    ix = np.minimum(fx.astype(np.int32), dw - 2); iy = np.minimum(fy.astype(np.int32), dh - 2)
    tx = (fx - ix)[..., None]; ty = (fy - iy)[..., None]
    c = (decal[iy, ix] * (1 - tx) + decal[iy, ix + 1] * tx) * (1 - ty) + \
        (decal[iy + 1, ix] * (1 - tx) + decal[iy + 1, ix + 1] * tx) * ty
    rgb, a_d = c[..., :3], c[..., 3]

    aa = np.maximum(np.abs(n0x), np.abs(n0y))
    a = a_d * (aa < 1.0) * wpz
    surf, anchor = LD.lowfreq(face, 128)
    SX, SY = xs + 0.5, ys + 0.5
    base = np.stack([FW.bilinear(face[..., k], SX, SY) for k in range(3)], -1)
    s = FW.bilinear(surf, SX, SY)
    ratio = np.clip(s / max(anchor, 0.02), LC.RATIO_MIN, LC.RATIO_MAX)
    kk = 1.0 + (np.clip(ratio ** LC.KK_GAMMA, LC.KK_MIN, LC.KK_MAX) - 1.0) * SHADE
    paint = rgb * kk[..., None]
    mx = np.maximum(np.max(paint, -1, keepdims=True), 1.0)
    paint = paint / mx
    cs = np.minimum(kk, 1.0 / np.maximum(kk, 1e-3))
    L = (paint @ np.array(LC.LUMA, dtype=np.float32))[..., None]
    paint = L + (paint - L) * (cs ** (0.4 * SHADE))[..., None]
    haze = (np.clip(1.0 - kk, 0, 1) * 0.35 * SHADE)[..., None]
    paint = paint * (1 - haze) + s[..., None] * haze
    paint = paint * (1.0 - wpw)[..., None]
    out = base * (1 - a[..., None]) + paint * a[..., None]

    app = np.asarray(Image.open(app_path).convert("RGB"), np.float32) / 255.0
    x0, y0, x1, y1 = BOX
    diff = np.abs(out[y0:y1, x0:x1] - app[y0:y1, x0:x1]) * 255
    mask = a[y0:y1, x0:x1] > 0.2
    print(f"box MAE={diff.mean():.2f} p90={np.percentile(diff, 90):.1f}")
    print(f"decal-only MAE={diff[mask].mean():.2f} p50={np.median(diff[mask]):.1f} "
          f"p90={np.percentile(diff[mask], 90):.1f} (n={int(mask.sum())})")
    side = np.concatenate([
        (np.clip(out, 0, 1) * 255).astype(np.uint8)[y0:y1, x0:x1],
        (np.clip(app, 0, 1) * 255).astype(np.uint8)[y0:y1, x0:x1],
    ], 0)
    Image.fromarray(side).resize((side.shape[1] * 3, side.shape[0] * 3), Image.LANCZOS).save(
        HERE / "android_probe/phase2/py_vs_app.png")
    print("saved test/android_probe/phase2/py_vs_app.png (上=Python期望 下=App导出)")


if __name__ == "__main__":
    main()
