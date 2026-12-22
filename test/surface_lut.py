"""A+B 人脸曲面贴合 shared 镜像（FaceSurface.kt 的 numpy 逐段对照）

`shared/FaceSurface.kt` 把「真 3D 人脸 + 披挂式下颌续接」落到自适应网格 LUT 上：
  MediaPipe 478 点 → 相机空间 → 898 三角光栅化到网格点（z/法线/相机位置）
  → 脸轮廓/下颌线：脸内=3D；两侧与上方=裁掉（occ=0）
  → 下颌以下：接深度图（前景门控 + 逐列接缝锚定 + 斜率回归×0.5）→ 贴纸垂到脖子
  → 有效区 z 按 σ=11% 脸高 高斯平滑（去唇/鼻三角尖刺）
  → 双向 3D 弧长（u′ 沿列、v′ 沿行，斜率上限 2.0）
  → 朝向剔除 occ + 唇下/下颌接触阴影 sh → RGBA 打包

本脚本用途：
  1. 写 golden：test/fixtures/face_surface_input.bin（478×3 float32）
               test/fixtures/face_surface_lut.bin（rows×cols×4 float32，与 SurfaceLut.rgba 同序）
               （深度直接用 test/fold_proto/face.bin，GoldenTest 也读它）
  2. 按 shader 双线性采样重渲染，出图 test/surface_lut_face.png
  3. 供 verify_phase2_lut.py 调用 build_grid 做 Android 运行时逐格对拍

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
# 贴花框：与 FaceSurfaceGoldenTest 一致
BOX = (int(FW.X0), int(FW.Y0), int(FW.X1), int(FW.Y1))   # (218, 448, 470, 574)
X0, Y0, X1, Y1 = BOX

# ---- 与 FaceSurface.kt 同名的常量（改一处必须同步另一处）----
TARGET_CELL_PX = 2.0
MAX_POINTS = 24000
MIN_COLS, MAX_COLS = 17, 257
MIN_ROWS, MAX_ROWS = 9, 257
CAM_F, CAM_Z0 = 0.85, 1.0
SLOPE_MAX = 2.0
FACING_EPS = 0.05
SIGMA_K = 0.11
SIGMA_MIN_PX, SIGMA_MAX_PX = 8.0, 48.0
CONTACT_K, CONTACT_STR, CONTACT_MAX_PX = 0.7, 0.7, 30.0
JAW_K, JAW_STR = 0.10, 0.65
JAW_BAND_MIN_PX, JAW_BAND_MAX_PX = 6.0, 40.0
DEPTH_SCALE = 0.5
DEPTH_FG_LO, DEPTH_FG_HI = 0.35, 0.55
SHADE = 0.75


def load_pts():
    d = json.loads((HERE / "fixtures" / "face_landmarks.json").read_text(encoding="utf-8"))
    return np.asarray(d["faces"][0]["pts"], dtype=np.float32), (d["width"], d["height"])


def clamp(v, lo, hi):
    return np.minimum(np.maximum(v, lo), hi)


def grid_dims(wpx, hpx):
    """与 FaceSurface.gridDims 同公式（Python round 是银行家舍入 → 用 floor(x+0.5)）。"""
    cell = max(TARGET_CELL_PX, np.sqrt(wpx * hpx / MAX_POINTS))
    cell = max(cell, wpx / (MAX_COLS - 1), hpx / (MAX_ROWS - 1))
    cols = int(clamp(np.floor(wpx / cell + 0.5) + 1, MIN_COLS, MAX_COLS))
    rows = int(clamp(np.floor(hpx / cell + 0.5) + 1, MIN_ROWS, MAX_ROWS))
    return cols, rows


def rasterize(pts, tris, gx, gy):
    """与 FaceSurface.lut 第 2 步一致：线性插值（非透视校正）到网格点，先三角先得。"""
    P = F3.cameraspace(pts.astype(np.float64))
    vn = F3.vertex_normals(P, tris)
    px = pts[:, 0].astype(np.float64) * W
    py = pts[:, 1].astype(np.float64) * H
    rows, cols = gx.shape
    fx = gx.ravel()
    fy = gy.ravel()
    n = fx.size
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
        cand = (fx >= xmin) & (fx <= xmax) & (fy >= ymin) & (fy <= ymax) & np.isnan(z)
        idx = np.nonzero(cand)[0]
        if idx.size == 0:
            continue
        qx = fx[idx]; qy = fy[idx]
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
    return z.reshape(rows, cols), nrm.reshape(rows, cols, 3), pos.reshape(rows, cols, 3)


def fill_nearest(v):
    """列内线性插值 + 端点持出；无覆盖列复制最近覆盖列（同 fillNearest）。"""
    rows, cols = v.shape
    out = np.full((rows, cols), np.nan)
    ok = np.isfinite(v)
    rr = np.arange(rows)
    col_ok = ok.any(0)
    for c in range(cols):
        if col_ok[c]:
            out[:, c] = np.interp(rr, rr[ok[:, c]], v[ok[:, c], c])
    okc = np.nonzero(col_ok)[0]
    for c in np.nonzero(~col_ok)[0]:
        best = okc[np.argmin(np.abs(okc - c))]
        out[:, c] = out[:, best]
    return out


def gauss_kernel(sig):
    if sig <= 1e-6:
        return np.array([1.0])
    n = max(1, int(np.floor(sig * 3 + 0.5)))
    x = np.arange(-n, n + 1, dtype=np.float64)
    k = np.exp(-x * x / (2 * sig * sig))
    return k / k.sum()


def blur2d_aniso(a, sig_y, sig_x):
    out = np.asarray(a, dtype=np.float64).copy()
    for sig, axis in ((sig_y, 0), (sig_x, 1)):
        k = gauss_kernel(sig)
        if k.size == 1:
            continue
        n = k.size // 2
        pad = np.pad(out, [(n, n), (0, 0)] if axis == 0 else [(0, 0), (n, n)], mode="edge")
        acc = np.zeros_like(out)
        for i, kw in enumerate(k):
            sl = (slice(i, i + out.shape[0]), slice(None)) if axis == 0 else (slice(None), slice(i, i + out.shape[1]))
            acc += kw * pad[sl]
        out = acc
    return out


def sample_depth(depth, gx, gy, dw, dh):
    d, w, h = depth
    return FW.bilinear(d, gx / W * w, gy / H * h)


def arc_from_z(gx, gy, zs):
    rows, cols = gx.shape
    cc = np.arange(cols)
    cl = np.maximum(cc - 1, 0); ch = np.minimum(cc + 1, cols - 1)
    dc = np.hypot(gx[:, ch] - gx[:, cl], gy[:, ch] - gy[:, cl]) / np.maximum(ch - cl, 1)
    sc = np.clip((zs[:, ch] - zs[:, cl]) / np.maximum(dc, 1e-9), -SLOPE_MAX, SLOPE_MAX)
    step_c = np.sqrt(1.0 + sc * sc)
    rr = np.arange(rows)
    rl = np.maximum(rr - 1, 0); rh = np.minimum(rr + 1, rows - 1)
    dr = np.hypot(gx[rh, :] - gx[rl, :], gy[rh, :] - gy[rl, :]) / np.maximum(rh - rl, 1)[:, None]
    sr = np.clip((zs[rh, :] - zs[rl, :]) / np.maximum(dr, 1e-9), -SLOPE_MAX, SLOPE_MAX)
    step_r = np.sqrt(1.0 + sr * sr)

    u = np.zeros((rows, cols))
    acc = np.zeros(rows)
    for c in range(1, cols):
        acc = acc + (step_c[:, c - 1] + step_c[:, c]) * 0.5
        u[:, c] = acc
    u = u / np.maximum(u[:, -1:], 1e-9)

    v = np.zeros((rows, cols))
    acc = np.zeros(cols)
    for r in range(1, rows):
        acc = acc + (step_r[r - 1, :] + step_r[r, :]) * 0.5
        v[r, :] = acc
    v = v / np.maximum(v[-1:, :], 1e-9)
    return u, v


def lip_contact(pts, gx, gy):
    ox = pts[FW.OUTER_LOWER, 0].astype(np.float64) * W
    oy = pts[FW.OUTER_LOWER, 1].astype(np.float64) * H
    ix = pts[FW.INNER_LOWER, 0].astype(np.float64) * W
    iy = pts[FW.INNER_LOWER, 1].astype(np.float64) * H
    order = np.argsort(ix)
    thick = np.clip(oy - np.interp(ox, ix[order], iy[order]), 0.0, None)
    w = np.clip(CONTACT_K * thick, 0.0, CONTACT_MAX_PX)
    so = np.argsort(ox)
    oy_at = np.interp(gx, ox[so], oy[so], left=np.nan, right=np.nan)
    w_at = np.interp(gx, ox[so], w[so], left=0.0, right=0.0)
    t = (gy - oy_at) / np.maximum(w_at, 1e-6)
    sh = np.where(np.isfinite(oy_at) & (t > 0) & (t < 1), CONTACT_STR * np.clip(1.0 - t, 0.0, 1.0) ** 1.5, 0.0)
    return sh


def build_grid(gx, gy, pts, tris, depth=None):
    """核心镜像：输入网格点（图像 px 坐标）+ 人脸点 + 可选深度，返回全部字段。"""
    rows, cols = gx.shape
    n = rows * cols
    z, nrm, pos = rasterize(pts, tris, gx, gy)
    covered = np.isfinite(z)
    cov = float(covered.mean())
    if not covered.any():
        return None

    # 轮廓 / 下颌线
    jaw_row = np.full(cols, -1)
    for c in range(cols):
        rr = np.nonzero(covered[:, c])[0]
        if rr.size:
            jaw_row[c] = rr[-1]
    face_cols = np.nonzero(jaw_row >= 0)[0]
    cmin, cmax = int(face_cols[0]), int(face_cols[-1])
    below = np.zeros((rows, cols), dtype=bool)
    for c in range(cmin, cmax + 1):
        jr = jaw_row[c]
        if jr >= 0:
            below[jr + 1:, c] = True
    face = covered

    face_h_px = float(pts[:, 1].max() - pts[:, 1].min()) * H
    if face_h_px <= 1e-6:
        face_h_px = 100.0

    # 下颌以下深度续接
    zface = fill_nearest(z) * W
    zall = zface.copy()
    fg = np.ones((rows, cols))
    fit_b = 0.0
    if depth is not None:
        dgrid = sample_depth(depth, gx, gy, *depth[1:3])
        med = float(np.median(dgrid[covered]))
        if med > 1e-6:
            fg = np.clip((dgrid - DEPTH_FG_LO * med) / ((DEPTH_FG_HI - DEPTH_FG_LO) * med), 0.0, 1.0)
        dc = dgrid[covered]
        zc = zface[covered]
        dm = dc.mean(); zm = zc.mean()
        var_d = float(((dc - dm) ** 2).sum())
        b = float(((dc - dm) * (zc - zm)).sum() / var_d * DEPTH_SCALE) if var_d > 1e-9 else 0.0
        fit_b = b
        for c in face_cols:
            jr = int(jaw_row[c])
            zs = zface[jr, c]
            ds = dgrid[jr, c]
            rr = np.arange(jr + 1, rows)
            ok = below[rr, c] & (fg[rr, c] > 0.01)
            zall[rr[ok], c] = zs + b * (dgrid[rr[ok], c] - ds)

    valid = face | (below & (fg > 0.01))
    zfill = fill_nearest(np.where(valid, zall, np.nan))

    # 网格像素尺寸（四条边平均，与 Kotlin 取四个映射角点一致）
    def edge(a, b):
        return float(np.hypot(a[0] - b[0], a[1] - b[1]))
    wpx = 0.5 * (edge((gx[0, 0], gy[0, 0]), (gx[0, -1], gy[0, -1])) +
                 edge((gx[-1, 0], gy[-1, 0]), (gx[-1, -1], gy[-1, -1])))
    hpx = 0.5 * (edge((gx[0, 0], gy[0, 0]), (gx[-1, 0], gy[-1, 0])) +
                 edge((gx[0, -1], gy[0, -1]), (gx[-1, -1], gy[-1, -1])))

    # 前景 z 平滑
    sigma_px = float(clamp(SIGMA_K * face_h_px, SIGMA_MIN_PX, SIGMA_MAX_PX))
    sig_x = sigma_px / max(wpx / (cols - 1), 1e-6)
    sig_y = sigma_px / max(hpx / (rows - 1), 1e-6)
    zs = blur2d_aniso(zfill, sig_y, sig_x)
    u, v = arc_from_z(gx, gy, zs)

    # occ
    nl = np.linalg.norm(nrm, axis=-1)
    pl = np.linalg.norm(pos, axis=-1)
    facing = -np.sum(nrm * pos, axis=-1) / np.maximum(nl * pl, 1e-12)
    occ_face = np.where(nl > 1e-9, np.clip(facing / FACING_EPS, 0.0, 1.0), 1.0)
    occ = np.where(face, occ_face, np.where(below, fg, 0.0))

    # 接触阴影：唇下 + 下颌
    sh = np.where(valid, lip_contact(pts, gx, gy), 0.0)
    band = float(clamp(JAW_K * face_h_px, JAW_BAND_MIN_PX, JAW_BAND_MAX_PX))
    jaw_y = np.full(cols, np.nan)
    for c in face_cols:
        jaw_y[c] = gy[int(jaw_row[c]), c]
    t = (gy - jaw_y[None, :]) / band
    ok = below & np.isfinite(jaw_y)[None, :] & (t > 0) & (t < 1)
    sh_jaw = np.where(ok, JAW_STR * np.clip(1.0 - t, 0.0, 1.0) ** 1.5, 0.0)
    sh = np.where(valid, np.maximum(sh, sh_jaw), 0.0)

    return dict(cols=cols, rows=rows, gx=gx, gy=gy, pts=pts, tris=tris,
                z=z, nrm=nrm, pos=pos, covered=covered, cov=cov,
                face=face, below=below, valid=valid, fg=fg,
                jaw_row=jaw_row, face_cols=face_cols, zface=zface, zall=zall, zfill=zfill, zs=zs,
                u=u, v=v, occ=occ, sh=sh, sh_jaw=sh_jaw, b=fit_b,
                face_h_px=face_h_px, band=band)


def build(box=BOX, pts=None, depth=None, tris=None):
    if pts is None:
        pts, (lw, lh) = load_pts()
        assert (lw, lh) == (W, H)
    if tris is None:
        tris = FW.load_tris()
    if depth is None:
        depth = FW.load_depth()
    x0, y0, x1, y1 = box
    cols, rows = grid_dims(x1 - x0, y1 - y0)
    gx, gy = np.meshgrid(np.linspace(x0, x1, cols), np.linspace(y0, y1, rows))
    return build_grid(gx, gy, pts, tris, depth)


def sample_lut(grid, sx, sy):
    """shader warpAt 的手动双线性：sx,sy ∈ [0,1] → 网格 [0, cols-1]×[0, rows-1]。"""
    h, w = grid.shape
    fx = np.clip(sx * (w - 1), 0, w - 1.001)
    fy = np.clip(sy * (h - 1), 0, h - 1.001)
    x0 = fx.astype(np.int32); y0 = fy.astype(np.int32)
    tx = fx - x0; ty = fy - y0
    x1 = np.minimum(x0 + 1, w - 1); y1 = np.minimum(y0 + 1, h - 1)
    a = grid[y0, x0] * (1 - tx) + grid[y0, x1] * tx
    b = grid[y1, x0] * (1 - tx) + grid[y1, x1] * tx
    return a * (1 - ty) + b * ty


def write_golden(d):
    out = HERE / "fixtures"
    d["pts"].astype("<f4").tofile(out / "face_surface_input.bin")
    rgba = np.stack([d["u"], d["v"], d["occ"], d["sh"]], -1).astype("<f4")
    rgba.tofile(out / "face_surface_lut.bin")
    print(f"golden: {d['cols']}x{d['rows']} ({rgba.size * 4}B)  cov={d['cov']:.6f}")


def render_grid_lut(d, face, contact=True):
    """按 shader 路径用网格 LUT 重渲染贴花框（1×），光照与 F3 同公式。"""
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
    rgb = c[..., :3] / np.maximum(c[..., 3:4], 1e-4)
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
    print(f"网格 {d['cols']}x{d['rows']}  覆盖 {d['cov']*100:.1f}%  "
          f"脸 {d['face'].mean()*100:.1f}% / 下颌 {d['below'].mean()*100:.1f}% / 裁掉 {(1-d['valid'].mean())*100:.1f}%")
    print(f"u' {d['u'].min():.3f}..{d['u'].max():.3f}  v' {d['v'].min():.3f}..{d['v'].max():.3f}  "
          f"σ={clamp(SIGMA_K*d['face_h_px'], SIGMA_MIN_PX, SIGMA_MAX_PX):.1f}px  下颌带宽={d['band']:.1f}px  b={d['b']:.2f}px/深度")
    print(f"occ: 脸内 min={d['occ'][d['face']].min():.3f}  下颌 max={d['occ'][d['below']].max():.3f}  "
          f"裁掉区 max={d['occ'][~d['valid']].max() if (~d['valid']).any() else 0.0:.3f}")
    shv = d['sh'][d['valid']]
    print(f"contact: valid 内 >0.05 占比 {(shv>0.05).mean()*100:.1f}%  max={shv.max():.3f}  "
          f"下颌 sh max={d['sh_jaw'].max():.3f}")

    write_golden(d)

    face = FW.load_face()
    out_grid = render_grid_lut(d, face, contact=True)
    out_nc = render_grid_lut(d, face, contact=False)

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

    panels = [panel2x(face, "① 关形变"), panel2x(out_grid, "② 网格LUT+下颌续接+阴影")]
    w, h = panels[0].size
    canvas = Image.new("RGB", (w * 2 + 6, h), (255, 255, 255))
    for i, p in enumerate(panels):
        canvas.paste(p, (i * (w + 6), 0))
    outp = HERE / "surface_lut_face.png"
    canvas.save(outp)
    print("saved", outp.name, canvas.size)


if __name__ == "__main__":
    main()
