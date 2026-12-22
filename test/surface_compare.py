# -*- coding: utf-8 -*-
"""曲面贴合（FaceSurface）对比出图：与 decal.frag 同 UV 映射的离线渲染。

旧诊断脚本按 `sm*(cols-1)` 把 LUT 铺满四角框（c1 halfW=0.3741 时横向拉宽 ~1.34×），
会在远侧背景凭空造出棋盘碎块/条带。这里按着色器真实映射
    n0 = (uv - center) / half  →  warpAt(n0*0.5 + 0.5)
取样（与 test/phase2_render_check.py 同式），并只保留 |uv-center| ≤ half 的贴花范围。

用法：python test/surface_compare.py [--out output/phase5c]
产出：
  phase5c_c1_before_after.png  左 Phase 5b（无阻尼/无偏航衰减，改前）× 右 5c（当前）
  phase5c_{c1,c2,c3,face}_zoom.png  当前 5c 放大
依赖本地探针素材（未入库，见 .gitignore）：test/android_probe/phase4/{c1,c2,c3}_lm.json、
{c1,c2,c3}_depth.bin、decal_checker.png（test/make_checker_decal.py 生成）。
"""
import argparse
import json
import pathlib
import struct
import sys

import numpy as np
from PIL import Image

ROOT = pathlib.Path(__file__).resolve().parent.parent
HERE = ROOT / "test"
sys.path.insert(0, str(HERE))
import face_warp as FW      # noqa: E402
import surface_lut as SL    # noqa: E402
import warp_lut as WL       # noqa: E402

PROBE = ROOT / "test" / "android_probe" / "phase4"
ASPECT = 1.5390625
FEAT_GAIN_5B = 1.7
CROP_BA = (360, 100, 660, 420)
ZOOM = {
    "c1": (330, 90, 880, 715),
    "c2": (330, 80, 880, 705),
    "c3": (330, 90, 880, 715),
    "face": (140, 130, 520, 560),
}
SPEC = {
    "c1": ("beige1.jpg", [328, 135, 630, 135, 630, 513, 328, 513], 0.46, PROBE / "c1_lm.json", PROBE / "c1_depth.bin"),
    "c2": ("beige2.jpg", [378, 110, 723, 110, 723, 542, 378, 542], 0.46, PROBE / "c2_lm.json", PROBE / "c2_depth.bin"),
    "c3": ("beige3.jpg", [394, 121, 747, 121, 747, 563, 394, 563], 0.46, PROBE / "c3_lm.json", PROBE / "c3_depth.bin"),
    "face": ("face.png", [5, 0, 652, 0, 652, 960, 5, 960], 0.30, ROOT / "test" / "fixtures" / "face_landmarks.json", None),
}


def load_depth(path):
    raw = path.read_bytes()
    w, h = struct.unpack(">ii", raw[:8])
    return np.frombuffer(raw[8:8 + w * h * 4], dtype=">f4").reshape(h, w).astype(np.float64), w, h


def load_sample(name):
    """返回照片/landmark/深度/网格与 LUT 的 half 尺寸（与 App 同口径）。"""
    photo_rel, corners, hu, lm_path, depth_path = SPEC[name]
    if not lm_path.exists() or (depth_path is not None and not depth_path.exists()):
        raise SystemExit("缺少探针素材 %s（本地诊断产物不入库）" % lm_path)
    src = Image.open(ROOT / "test" / photo_rel).convert("RGB")
    W, H = src.size
    pts = np.array(json.load(open(lm_path))["faces"][0]["pts"], dtype=np.float64)
    depth = load_depth(depth_path) if depth_path else FW.load_depth()
    Hm = WL.dlt([(corners[0], corners[1]), (corners[2], corners[3]),
                 (corners[4], corners[5]), (corners[6], corners[7])])

    def mp(px, py):
        q = Hm @ np.array([px, py, 1.0])
        return q[0] / q[2], q[1] / q[2]

    e = 1e-3
    p0 = np.array(mp(0.5, 0.5))
    ju = np.linalg.norm(np.array(mp(0.5 + e, 0.5)) - p0) / e
    jv = np.linalg.norm(np.array(mp(0.5, 0.5 + e)) - p0) / e
    ratio = ju / jv * ASPECT
    hw, hh = (hu / ratio, hu) if ratio > 1 else (hu, hu * ratio)
    if max(hw, hh) > 0.46:
        f = 0.46 / max(hw, hh)
        hw *= f
        hh *= f
    bc = [mp(0.5 + ex, 0.5 + ey) for ex, ey in ((-hw, -hh), (hw, -hh), (-hw, hh), (hw, hh))]

    def dist(p, q):
        return float(np.hypot(p[0] - q[0], p[1] - q[1]))

    wpx = 0.5 * (dist(bc[0], bc[1]) + dist(bc[2], bc[3]))
    hpx = 0.5 * (dist(bc[0], bc[2]) + dist(bc[1], bc[3]))
    cols, rows = SL.grid_dims(wpx, hpx)
    gx = np.zeros((rows, cols))
    gy = np.zeros((rows, cols))
    for r in range(rows):
        ey = (2 * r / (rows - 1) - 1) * hh
        for c in range(cols):
            ex = (2 * c / (cols - 1) - 1) * hw
            P = Hm @ np.array([0.5 + ex, 0.5 + ey, 1.0])
            gx[r, c], gy[r, c] = P[0] / P[2], P[1] / P[2]
    return dict(name=name, W=W, H=H, photo=np.asarray(src, dtype=np.uint8), pts=pts, depth=depth,
                gx=SL.snap_grid(gx), gy=SL.snap_grid(gy), Hm=Hm, hw=hw, hh=hh)


def arc_5b(gx, gy, zs, zd=None, w=None, gain=None):
    """Phase 5b 改前弧长：细节斜率 ×1.7 直接叠加（无基准坡度阻尼、无偏航衰减）。"""
    rows, cols = gx.shape
    cc = np.arange(cols); cl = np.maximum(cc - 1, 0); ch = np.minimum(cc + 1, cols - 1)
    dc = np.hypot(gx[:, ch] - gx[:, cl], gy[:, ch] - gy[:, cl]) / np.maximum(ch - cl, 1)
    sc = (zs[:, ch] - zs[:, cl]) / np.maximum(dc, 1e-9)
    rr = np.arange(rows); rl = np.maximum(rr - 1, 0); rh = np.minimum(rr + 1, rows - 1)
    dr = np.hypot(gx[rh] - gx[rl], gy[rh] - gy[rl]) / np.maximum(rh - rl, 1)[:, None]
    sr = (zs[rh] - zs[rl]) / np.maximum(dr, 1e-9)
    if zd is not None and w is not None:
        scd = (zd[:, ch] - zd[:, cl]) / np.maximum(dc, 1e-9)
        srd = (zd[rh] - zd[rl]) / np.maximum(dr, 1e-9)
        sc = sc + FEAT_GAIN_5B * w * (scd - sc)
        sr = sr + FEAT_GAIN_5B * w * (srd - sr)
    sc = np.clip(sc, -SL.SLOPE_MAX, SL.SLOPE_MAX); sr = np.clip(sr, -SL.SLOPE_MAX, SL.SLOPE_MAX)
    u = np.zeros((rows, cols)); acc = np.zeros(rows)
    for c in range(1, cols):
        acc = acc + (np.sqrt(1 + sc[:, c - 1] ** 2) + np.sqrt(1 + sc[:, c] ** 2)) * 0.5
        u[:, c] = acc
    u /= np.maximum(u[:, -1:], 1e-9)
    v = np.zeros((rows, cols)); acc = np.zeros(cols)
    for r in range(1, rows):
        acc = acc + (np.sqrt(1 + sr[r - 1, :] ** 2) + np.sqrt(1 + sr[r, :] ** 2)) * 0.5
        v[r, :] = acc
    v /= np.maximum(v[-1:, :], 1e-9)
    return u, v


def render(s, dg, decal, crop, scale=2):
    """按 decal.frag 同映射渲染：LUT 的 u/v/occ 在贴花 half 框内双线性取样。"""
    u = dg["u"].astype(np.float64); v = dg["v"].astype(np.float64)
    occ = np.clip(dg["occ"].astype(np.float64), 0, 1)
    rows, cols = u.shape
    x0, y0, x1, y1 = crop
    yy, xx = np.mgrid[y0:y1, x0:x1]
    P = np.linalg.inv(s["Hm"]) @ np.stack([xx.ravel(), yy.ravel(), np.ones(xx.size)], 0)
    sm = (P[0] / P[2]).reshape(xx.shape); tm = (P[1] / P[2]).reshape(xx.shape)
    hw, hh = s["hw"], s["hh"]
    fx = np.clip((sm - 0.5 + hw) / (2 * hw) * (cols - 1), 0, cols - 1.001)
    fy = np.clip((tm - 0.5 + hh) / (2 * hh) * (rows - 1), 0, rows - 1.001)
    insm = (np.abs(sm - 0.5) <= hw) & (np.abs(tm - 0.5) <= hh)

    def bil(g):
        ix = np.clip(np.floor(fx).astype(int), 0, cols - 2)
        iy = np.clip(np.floor(fy).astype(int), 0, rows - 2)
        tx = np.clip(fx - ix, 0, 1); ty = np.clip(fy - iy, 0, 1)
        return (g[iy, ix] * (1 - tx) + g[iy, ix + 1] * tx) * (1 - ty) + \
               (g[iy + 1, ix] * (1 - tx) + g[iy + 1, ix + 1] * tx) * ty

    tu, tv, oc = bil(u), bil(v), bil(occ)
    dh, dw = decal.shape[:2]
    dx = np.clip(tu * (dw - 1), 0, dw - 1.001); dy = np.clip(tv * (dh - 1), 0, dh - 1.001)
    ix = dx.astype(int); iy = dy.astype(int)
    tx = (dx - ix)[..., None]; ty = (dy - iy)[..., None]
    col = (decal[iy, ix] * (1 - tx) + decal[iy, ix + 1] * tx) * (1 - ty) + \
          (decal[iy + 1, ix] * (1 - tx) + decal[iy + 1, ix + 1] * tx) * ty
    base = s["photo"][y0:y1, x0:x1].astype(np.float64) / 255.0
    a = (oc * insm)[..., None]
    out = np.clip(base * (1 - a) + col * a, 0, 1)
    im = Image.fromarray((out * 255).astype(np.uint8))
    return im.resize((im.width * scale, im.height * scale), Image.LANCZOS) if scale != 1 else im


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(ROOT / "output" / "phase5c"))
    a = ap.parse_args()
    out = pathlib.Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    decal = np.asarray(Image.open(PROBE / "decal_checker.png").convert("RGB"), dtype=np.float64) / 255.0
    tris = FW.load_tris()
    orig = SL.arc_from_z
    for name in ("c1", "c2", "c3", "face"):
        s = load_sample(name)
        SL.W, SL.H = s["W"], s["H"]
        dg = SL.build_grid(s["gx"], s["gy"], s["pts"], tris, s["depth"], s["photo"])
        zoom = render(s, dg, decal, ZOOM[name])
        zoom.save(out / ("phase5c_%s_zoom.png" % name))
        print("wrote", out / ("phase5c_%s_zoom.png" % name), zoom.size)
        if name == "c1":
            SL.arc_from_z = arc_5b
            dgb = SL.build_grid(s["gx"], s["gy"], s["pts"], tris, s["depth"], s["photo"])
            SL.arc_from_z = orig
            L = render(s, dgb, decal, CROP_BA)
            R = render(s, dg, decal, CROP_BA)
            ba = Image.new("RGB", (L.width + R.width, L.height))
            ba.paste(L, (0, 0)); ba.paste(R, (L.width, 0))
            ba.save(out / "phase5c_c1_before_after.png")
            print("wrote", out / "phase5c_c1_before_after.png", ba.size)


if __name__ == "__main__":
    main()
