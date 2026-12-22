"""A 方案（真 3D 人脸曲面）shared 同口径离线校验（Phase 1）

`shared/FaceSurface.kt` 是把 `face_warp3d.py` 的真 3D 数学落到 65×33 网格 LUT 上：
  MediaPipe 478 点 → 相机空间 → 三角线性插值光栅化到网格点（z/法线/相机位置）
  → 覆盖外按列延拓 → 双向 3D 弧长（u′ 沿列、v′ 沿行，斜率上限 2.0）
  → 朝向剔除 occ → 唇下接触阴影 sh → RGBA 打包
本脚本是同一公式的 numpy 镜像，用途：
  1. 写 golden：test/fixtures/face_surface_input.bin（478×3 float32）
               test/fixtures/face_surface_lut.bin（33×65×4 float32，与 SurfaceLut.rgba 同序）
  2. 用网格 LUT 按 shader 的采样方式重渲染（最近双线性）与全分辨率原型对比读数
  3. 出图 test/surface_lut_face.png

用法：python test/surface_lut.py
"""
import json
import pathlib
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = pathlib.Path(__file__).parent
sys.path.insert(0, str(HERE))
import face_warp as FW          # noqa: E402
import face_warp3d as F3        # noqa: E402
import light_demo as LD         # noqa: E402
import light_check as LC        # noqa: E402

W, H = FW.IMG_W, FW.IMG_H
X0, Y0, X1, Y1 = int(FW.X0), int(FW.Y0), int(FW.X1), int(FW.Y1)
COLS, ROWS = 65, 33
SLOPE_MAX = 2.0
FACING_EPS = 0.05
CONTACT_K, CONTACT_STR, CONTACT_MAX = 0.7, 0.7, 30.0
SHADE = 0.75


def load_pts():
    d = json.loads((HERE / "fixtures" / "face_landmarks.json").read_text(encoding="utf-8"))
    return np.asarray(d["faces"][0]["pts"], dtype=np.float32), (d["width"], d["height"])


def grid():
    xs = np.linspace(X0, X1, COLS)
    ys = np.linspace(Y0, Y1, ROWS)
    return np.meshgrid(xs, ys)          # GX, GY 形状 (ROWS, COLS)


def rasterize(pts, tris, gx, gy):
    """与 FaceSurface.lut 第 1 步一致：线性插值（非透视校正）到网格点，先到先得。"""
    P = F3.cameraspace(pts.astype(np.float64))
    vn = F3.vertex_normals(P, tris)
    px = pts[:, 0].astype(np.float64) * W
    py = pts[:, 1].astype(np.float64) * H
    gx = gx.ravel(); gy = gy.ravel()
    n = gx.size
    z = np.full(n, np.nan)
    nrm = np.zeros((n, 3))
    pos = np.zeros((n, 3))
    for i0, i1, i2 in tris:
        ax, ay, bx, by, cx, cy = px[i0], py[i0], px[i1], py[i1], px[i2], py[i2]
        den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
        if abs(den) < 1e-9:
            continue
        xmin = min(ax, bx, cx); xmax = max(ax, bx, cx)
        ymin = min(ay, by, cy); ymax = max(ay, by, cy)
        cand = (gx >= xmin) & (gx <= xmax) & (gy >= ymin) & (gy <= ymax) & np.isnan(z)
        idx = np.nonzero(cand)[0]
        if idx.size == 0:
            continue
        qx = gx[idx]; qy = gy[idx]
        w0 = ((by - cy) * (qx - cx) + (cx - bx) * (qy - cy)) / den
        w1 = ((cy - ay) * (qx - cx) + (ax - cx) * (qy - cy)) / den
        w2 = 1.0 - w0 - w1
        ins = (w0 >= -1e-6) & (w1 >= -1e-6) & (w2 >= -1e-6)
        if not ins.any():
            continue
        j = idx[ins]
        w0, w1, w2 = w0[ins][:, None], w1[ins][:, None], w2[ins][:, None]
        z[j] = (w0 * P[i0, 2] + w1 * P[i1, 2] + w2 * P[i2, 2])[:, 0]
        nrm[j] = w0 * vn[i0] + w1 * vn[i1] + w2 * vn[i2]
        pos[j] = w0 * P[i0] + w1 * P[i1] + w2 * P[i2]
    return z.reshape(ROWS, COLS), nrm.reshape(ROWS, COLS, 3), pos.reshape(ROWS, COLS, 3)


def fill(z):
    """列内线性插值 + 端点持出；无覆盖列复制最近覆盖列（np.interp / argmin 语义）。"""
    out = np.full_like(z, np.nan)
    col_ok = np.zeros(COLS, bool)
    rr = np.arange(ROWS)
    for c in range(COLS):
        col = z[:, c]
        ok = ~np.isnan(col)
        if not ok.any():
            continue
        col_ok[c] = True
        out[:, c] = np.interp(rr, rr[ok], col[ok])
    okc = np.nonzero(col_ok)[0]
    for c in range(COLS):
        if col_ok[c]:
            continue
        best = okc[np.argmin(np.abs(okc - c))]
        out[:, c] = out[:, best]
    return out


def arc_2d(gx, gy, zpx):
    """双向弧长：斜率 = 相邻格高差 / 网格点像素距离，clamp ±SLOPE_MAX。"""
    cc = np.arange(COLS)
    cl = np.maximum(cc - 1, 0); ch = np.minimum(cc + 1, COLS - 1)
    dc = np.hypot(gx[:, ch] - gx[:, cl], gy[:, ch] - gy[:, cl]) / np.maximum(ch - cl, 1)
    sc = np.clip((zpx[:, ch] - zpx[:, cl]) / np.maximum(dc, 1e-9), -SLOPE_MAX, SLOPE_MAX)
    step_c = np.sqrt(1.0 + sc * sc)

    rr = np.arange(ROWS)
    rl = np.maximum(rr - 1, 0); rh = np.minimum(rr + 1, ROWS - 1)
    dr = np.hypot(gx[rh, :] - gx[rl, :], gy[rh, :] - gy[rl, :]) / np.maximum(rh - rl, 1)[:, None]
    sr = np.clip((zpx[rh, :] - zpx[rl, :]) / np.maximum(dr, 1e-9), -SLOPE_MAX, SLOPE_MAX)
    step_r = np.sqrt(1.0 + sr * sr)

    u = np.zeros((ROWS, COLS))
    acc = np.zeros(ROWS)
    for c in range(1, COLS):
        acc = acc + (step_c[:, c - 1] + step_c[:, c]) * 0.5
        u[:, c] = acc
    u = u / np.maximum(u[:, -1:], 1e-9)

    v = np.zeros((ROWS, COLS))
    acc = np.zeros(COLS)
    for r in range(1, ROWS):
        acc = acc + (step_r[r - 1, :] + step_r[r, :]) * 0.5
        v[r, :] = acc
    v = v / np.maximum(v[-1:, :], 1e-9)
    return u, v


def occ_grid(nrm, pos):
    nl = np.linalg.norm(nrm, axis=-1)
    pl = np.linalg.norm(pos, axis=-1)
    facing = -np.sum(nrm * pos, axis=-1) / np.maximum(nl * pl, 1e-12)
    occ = np.clip(facing / FACING_EPS, 0.0, 1.0)
    occ = np.where(nl > 1e-9, occ, 1.0)
    return occ, facing, nl


def contact_grid(pts, gx, gy):
    ox = pts[FW.OUTER_LOWER, 0].astype(np.float64) * W
    oy = pts[FW.OUTER_LOWER, 1].astype(np.float64) * H
    ix = pts[FW.INNER_LOWER, 0].astype(np.float64) * W
    iy = pts[FW.INNER_LOWER, 1].astype(np.float64) * H
    order = np.argsort(ix)
    thick = np.clip(oy - np.interp(ox, ix[order], iy[order]), 0.0, None)
    w = np.clip(CONTACT_K * thick, 0.0, CONTACT_MAX)
    so = np.argsort(ox)
    oy_at = np.interp(gx, ox[so], oy[so], left=np.nan, right=np.nan)
    w_at = np.interp(gx, ox[so], w[so], left=0.0, right=0.0)
    t = (gy - oy_at) / np.maximum(w_at, 1e-6)
    return np.where(np.isfinite(oy_at) & (t > 0) & (t < 1), CONTACT_STR * (1.0 - t) ** 1.5, 0.0), thick, w


def build():
    pts, (lw, lh) = load_pts()
    assert (lw, lh) == (W, H)
    tris = FW.load_tris()
    gx, gy = grid()
    z, nrm, pos = rasterize(pts, tris, gx, gy)
    cov = float(np.isfinite(z).mean())
    zpx = fill(z) * W
    u, v = arc_2d(gx, gy, zpx)
    occ, facing, nl = occ_grid(nrm, pos)
    sh, thick, bw = contact_grid(pts, gx, gy)
    return dict(pts=pts, tris=tris, gx=gx, gy=gy, z=z, cov=cov, zpx=zpx,
                u=u, v=v, occ=occ, facing=facing, sh=sh, thick=thick, bw=bw)


def write_golden(d):
    out = HERE / "fixtures"
    d["pts"].astype("<f4").tofile(out / "face_surface_input.bin")
    rgba = np.stack([d["u"], d["v"], d["occ"], d["sh"]], -1).astype("<f4")
    rgba.tofile(out / "face_surface_lut.bin")
    print(f"golden: face_surface_input.bin ({d['pts'].size * 4}B)  "
          f"face_surface_lut.bin ({rgba.size * 4}B)  cov={d['cov']:.4f}")


def sample_lut(grid, sx, sy):
    """shader warpAt 的手动双线性：sx,sy ∈ [0,1] → 网格 [0, COLS-1]×[0, ROWS-1]。"""
    h, w = grid.shape
    fx = np.clip(sx * (w - 1), 0, w - 1.001)
    fy = np.clip(sy * (h - 1), 0, h - 1.001)
    x0 = fx.astype(np.int32); y0 = fy.astype(np.int32)
    tx = fx - x0; ty = fy - y0
    x1 = np.minimum(x0 + 1, w - 1); y1 = np.minimum(y0 + 1, h - 1)
    a = grid[y0, x0] * (1 - tx) + grid[y0, x1] * tx
    b = grid[y1, x0] * (1 - tx) + grid[y1, x1] * tx
    return a * (1 - ty) + b * ty


def render_grid_lut(d, face, contact=True):
    """按 shader 路径用 65×33 网格 LUT 重渲染贴花框（1×），与 F3 的全局光照同公式。"""
    decal = FW.make_decal()
    dh, dw = decal.shape[:2]
    ys, xs = np.mgrid[Y0:Y1, X0:X1]
    sx = (xs + 0.5 - X0) / (X1 - X0)
    sy = (ys + 0.5 - Y0) / (Y1 - Y0)
    tu = sample_lut(d["u"], sx, sy)
    tv = sample_lut(d["v"], sx, sy)
    oc = sample_lut(d["occ"], sx, sy)
    sh = sample_lut(d["sh"], sx, sy) if contact else np.zeros_like(sx)
    fx = np.clip(tu * (dw - 1), 0, dw - 1.001)
    fy = np.clip(tv * (dh - 1), 0, dh - 1.001)
    ix = fx.astype(np.int32); iy = fy.astype(np.int32)
    ix1 = np.minimum(ix + 1, dw - 1); iy1 = np.minimum(iy + 1, dh - 1)
    tx = (fx - ix)[..., None]; ty = (fy - iy)[..., None]
    c = (decal[iy, ix] * (1 - tx) + decal[iy, ix1] * tx) * (1 - ty) + \
        (decal[iy1, ix] * (1 - tx) + decal[iy1, ix1] * tx) * ty
    rgb = c[..., :3]
    a = c[..., 3:4] * oc[..., None]

    surf, anchor = LD.lowfreq(face, 128)
    SX = xs + 0.5; SY = ys + 0.5
    base = np.stack([FW.bilinear(face[..., k], SX, SY) for k in range(3)], -1)
    s = FW.bilinear(surf, SX, SY)
    ratio = np.clip(s / max(anchor, 0.02), LC.RATIO_MIN, LC.RATIO_MAX)
    kk = 1.0 + (np.clip(ratio ** LC.KK_GAMMA, LC.KK_MIN, LC.KK_MAX) - 1.0) * SHADE
    paint = rgb * kk[..., None]
    mx = np.maximum(np.max(paint, axis=-1, keepdims=True), 1.0)
    paint = paint / mx
    cs = np.minimum(kk, 1.0 / np.maximum(kk, 1e-3))
    gg = (cs ** (0.4 * SHADE))[..., None]
    L = (paint @ np.array(LC.LUMA, dtype=np.float32))[..., None]
    paint = L + (paint - L) * gg
    haze = (np.clip(1.0 - kk, 0.0, 1.0) * 0.35 * SHADE)[..., None]
    paint = paint * (1 - haze) + s[..., None] * haze
    paint = paint * (1.0 - sh)[..., None]
    out = face.copy()
    out[Y0:Y1, X0:X1] = base * (1 - a) + paint * a
    return out


def main():
    d = build()
    print(f"C 网格覆盖 {d['cov']*100:.1f}%  (grid {ROWS}×{COLS} over {X1-X0}×{Y1-Y0}px)")
    print(f"u' {d['u'].min():.3f}..{d['u'].max():.3f}  v' {d['v'].min():.3f}..{d['v'].max():.3f}")
    c = COLS // 2
    print("u' 中心行局部比例 (d u'/d c 归一化；>1 压扁):")
    for cc in (0, 8, 16, 24, 32, 40, 48, 56, 64):
        lo, hi = max(cc - 1, 0), min(cc + 1, COLS - 1)
        r = (d["u"][ROWS // 2, hi] - d["u"][ROWS // 2, lo]) / ((hi - lo) / (COLS - 1))
        print(f"  c={cc:2d} x≈{X0 + cc/(COLS-1)*(X1-X0):4.0f}  ratio={r:5.3f}")
    print("v' 中心列局部比例:")
    for rr in (0, 4, 8, 12, 16, 20, 24, 28, 32):
        lo, hi = max(rr - 1, 0), min(rr + 1, ROWS - 1)
        r = (d["v"][hi, c] - d["v"][lo, c]) / ((hi - lo) / (ROWS - 1))
        print(f"  r={rr:2d} y≈{Y0 + rr/(ROWS-1)*(Y1-Y0):4.0f}  ratio={r:5.3f}")
    print(f"occ: 覆盖格 min={np.min(d['occ'][np.isfinite(d['z'])]):.3f}  全图 min={d['occ'].min():.3f}"
          f"  (<0.99 占比 {float((d['occ']<0.99).mean())*100:.1f}%)")
    print(f"contact: 带宽 max={d['bw'].max():.1f}px  sh>0.05 格数 {(d['sh']>0.05).sum()}  max={d['sh'].max():.3f}")

    write_golden(d)

    face = FW.load_face()
    out_off = face.copy()
    out_grid = render_grid_lut(d, face, contact=True)
    out_grid_nc = render_grid_lut(d, face, contact=False)

    # 与全分辨率原型对比（face_warp3d.py 同时写 warp3d_raw.png：框右下各外扩 5px 的 1× 结果）
    raw_path = HERE / "warp3d_raw.png"
    if raw_path.exists():
        ref = np.asarray(Image.open(raw_path).convert("RGB"), dtype=np.float32) / 255.0
        mine = out_grid[Y0:Y1 + 5, X0:X1 + 5]   # 与 face_warp3d 的 box 同切片
        if ref.shape == mine.shape:
            mae = float(np.abs(ref - mine).mean() * 255.0)
            print(f"vs 全分辨率原型: MAE = {mae:.2f}/255  (同框 {mine.shape[1]}×{mine.shape[0]})")

    # 出图：关 / 全分辨率原型 / 网格 LUT(含阴影) / 网格 LUT(无阴影)
    def crop(img):
        return img[Y0 - 28:Y1 + 28, X0 - 28:X1 + 28]

    f = FW.cjk_font(22)

    def lab(img, text):
        im = Image.fromarray((np.clip(img, 0, 1) * 255).astype(np.uint8))
        dr = ImageDraw.Draw(im)
        tw = int(dr.textlength(text, font=f))
        dr.rectangle([0, 0, tw + 18, 32], fill=(20, 20, 20))
        dr.text((9, 4), text, font=f, fill=(255, 255, 255))
        return im

    def panel2x(img, text):
        im = lab(crop(img), text)
        return im.resize((im.width * 2, im.height * 2), Image.LANCZOS)

    ref_path = HERE / "warp3d_face.png"
    if ref_path.exists():
        ref = Image.open(ref_path)
        # ③ 面板：宽 1860 = 3*(616+6)，每块 616×364
        ref_panel = ref.crop((2 * 616, 0, 3 * 616, ref.height))
    else:
        ref_panel = panel2x(out_grid_nc, "全分辨率原型(未生成)")
    panels = [panel2x(out_off, "① 关形变"), ref_panel,
              panel2x(out_grid, "② 网格LUT+阴影(待接)")]
    w, h = panels[0].size
    canvas = Image.new("RGB", (w * 3 + 12, h), (255, 255, 255))
    for i, p in enumerate(panels):
        canvas.paste(p, (i * (w + 6), 0))
    outp = HERE / "surface_lut_face.png"
    canvas.save(outp)
    print("saved", outp.name, canvas.size)


if __name__ == "__main__":
    main()
