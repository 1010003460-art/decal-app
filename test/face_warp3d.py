"""A 方案：真 3D 曲面贴花原型

用 MediaPipe 478 点 + canonical 网格做相机空间重建 → 逐像素光栅化（深度/法线/位置）
→ 全分辨率弧长映射（u/v 各自沿 3D 表面弧长积分）→ 朝向剔除（法线背向即隐藏）
→ 贴花按 3D 弧长采样，遮挡跳过的那段弧长自动让下方纹理错位。

环境变量：CAM_F 焦距(宽归一)，CAM_Z0 相机距离(宽归一)，Z3 z 倍率，SLOPE_MAX 斜率上限，
         CONTACT_K 唇下接触阴影带宽系数(×下唇厚度，默认 0.7)，CONTACT_STR 阴影强度(默认 0.7)
输出：test/warp3d_face.png（关形变 / 真3D / 真3D+接触阴影 三联）+ test/warp3d_zoom.png + 读数
"""
import os
import pathlib
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = pathlib.Path(__file__).parent
sys.path.insert(0, str(HERE))
import face_warp as FW          # noqa: E402
import light_demo as LD         # noqa: E402
import light_check as LC        # noqa: E402

W, H = FW.IMG_W, FW.IMG_H
X0, Y0, X1, Y1 = int(FW.X0), int(FW.Y0), int(FW.X1), int(FW.Y1)
SS = 2                          # 超采样
RW, RH = (X1 - X0) * SS, (Y1 - Y0) * SS

CAM_F = float(os.environ.get("CAM_F", "0.85"))
CAM_Z0 = float(os.environ.get("CAM_Z0", "1.0"))
Z3 = float(os.environ.get("Z3", "1.0"))
SLOPE_MAX = float(os.environ.get("SLOPE_MAX", "2.0"))
FACE_EPS = 0.05
SHADE = 0.75


def cameraspace(pts):
    """MediaPipe 归一化 (x,y,z) → 相机空间 (X,Y,Z)，像素可精确重投影回原图。"""
    x, y, z = pts[:, 0], pts[:, 1], pts[:, 2] * Z3
    Z = CAM_Z0 + z
    X = (x - 0.5) * Z / CAM_F
    Y = (y * H / W - 0.5 * H / W) * Z / CAM_F
    return np.stack([X, Y, Z], 1)


def vertex_normals(P, tris):
    fn = np.cross(P[tris[:, 1]] - P[tris[:, 0]], P[tris[:, 2]] - P[tris[:, 0]])
    vn = np.zeros_like(P)
    for k in range(3):
        np.add.at(vn, tris[:, k], fn)
    # 朝向检查：整体法线应朝向相机（-P）
    cen = P[tris].mean(1)
    if np.median(np.sum(fn * (-cen), 1)) < 0:
        vn = -vn
        fn = -fn
    vn /= np.maximum(np.linalg.norm(vn, axis=1, keepdims=True), 1e-12)
    return vn


def rasterize(pts, tris):
    P = cameraspace(pts)
    vn = vertex_normals(P, tris)
    px = pts[:, 0] * W
    py = pts[:, 1] * H
    sx = (px - X0) * SS
    sy = (py - Y0) * SS
    buf_z = np.full((RH, RW), np.inf)
    buf_p = np.zeros((RH, RW, 3))
    buf_n = np.zeros((RH, RW, 3))
    for t in tris:
        i0, i1, i2 = t
        ax, ay, bx, by, cx, cy = sx[i0], sy[i0], sx[i1], sy[i1], sx[i2], sy[i2]
        x_lo = max(int(np.floor(min(ax, bx, cx))), 0)
        x_hi = min(int(np.ceil(max(ax, bx, cx))) + 1, RW)
        y_lo = max(int(np.floor(min(ay, by, cy))), 0)
        y_hi = min(int(np.ceil(max(ay, by, cy))) + 1, RH)
        if x_lo >= x_hi or y_lo >= y_hi:
            continue
        gx, gy = np.meshgrid(np.arange(x_lo, x_hi) + 0.5, np.arange(y_lo, y_hi) + 0.5)
        den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
        if abs(den) < 1e-9:
            continue
        w0 = ((by - cy) * (gx - cx) + (cx - bx) * (gy - cy)) / den
        w1 = ((cy - ay) * (gx - cx) + (ax - cx) * (gy - cy)) / den
        w2 = 1.0 - w0 - w1
        inside = (w0 >= -1e-6) & (w1 >= -1e-6) & (w2 >= -1e-6)
        if not inside.any():
            continue
        z0, z1, z2 = P[i0, 2], P[i1, 2], P[i2, 2]
        inv = w0 / z0 + w1 / z1 + w2 / z2
        zpix = 1.0 / np.where(inside, inv, 1.0)
        sub_z = buf_z[y_lo:y_hi, x_lo:x_hi]
        upd = inside & (zpix < sub_z)
        if not upd.any():
            continue
        u0, u1, u2 = w0 * upd / z0, w1 * upd / z1, w2 * upd / z2
        uw = np.where(upd, u0 + u1 + u2, 1.0)
        attrs = []
        for arr in (P, vn):
            a0, a1, a2 = arr[i0], arr[i1], arr[i2]
            val = (u0[..., None] * a0 + u1[..., None] * a1 + u2[..., None] * a2) / uw[..., None]
            attrs.append(val)
        sub_p = buf_p[y_lo:y_hi, x_lo:x_hi]
        sub_n = buf_n[y_lo:y_hi, x_lo:x_hi]
        sub_p[upd] = attrs[0][upd]
        sub_n[upd] = attrs[1][upd]
        sub_z[upd] = zpix[upd]
    return P, buf_z, buf_p, buf_n


def bil(field, xs, ys):
    """全图数组按全图像素坐标双线性采样。"""
    return FW.bilinear(field, xs, ys)


def main():
    face = FW.load_face()
    pts, lw, lh, mat = FW.load_landmarks()
    assert (lw, lh) == (W, H)
    tris = FW.load_tris()
    P, buf_z, buf_p, buf_n = rasterize(pts, tris)
    cover = np.isfinite(buf_z)
    print(f"raster 覆盖 {cover.mean()*100:.1f}%  (box {X1-X0}x{Y1-Y0} @ {SS}x)")

    # ---- 覆盖外按列最近值延拓，得完整高度场 ----
    zf = buf_z.copy()
    rows = np.arange(RH)
    col_ok = cover.any(0)
    for c in range(RW):
        if not col_ok[c]:
            continue
        v = cover[:, c]
        zf[~v, c] = np.interp(rows[~v], rows[v], buf_z[v, c])
    if not col_ok.all():
        okc = np.nonzero(col_ok)[0]
        for c in np.nonzero(~col_ok)[0]:
            zf[:, c] = zf[:, okc[np.argmin(np.abs(okc - c))]]
    # 小高斯平滑去三角面包络棱角（屏幕 px，1px）
    sig = float(os.environ.get("Z3_SIGMA", "2.0")) * SS   # 去网格面边界 z 抖动（屏幕 px）
    k = max(1, int(round(sig * 3)))
    g = np.exp(-(np.arange(-k, k + 1)) ** 2 / (2 * sig * sig))
    g /= g.sum()
    zz = np.zeros_like(zf)
    for i, gi in enumerate(g):
        zz += gi * np.roll(zf, i - k, axis=0)
    zf = np.zeros_like(zz)
    for i, gi in enumerate(g):
        zf += gi * np.roll(zz, i - k, axis=1)
    zf = zf * W  # 相机空间 Z 是宽度归一化 → 像素单位

    dz_dy = np.gradient(zf, axis=0) * SS
    dz_dx = np.gradient(zf, axis=1) * SS
    sl_y = np.clip(dz_dy, -SLOPE_MAX, SLOPE_MAX)
    sl_x = np.clip(dz_dx, -SLOPE_MAX, SLOPE_MAX)
    gv = np.sqrt(1.0 + sl_y * sl_y)
    gu = np.sqrt(1.0 + sl_x * sl_x)
    v_arc = np.cumsum(gv, axis=0)
    v_arc /= np.maximum(v_arc[-1:, :], 1e-9)
    u_arc = np.cumsum(gu, axis=1)
    u_arc /= np.maximum(u_arc[:, -1:], 1e-9)

    # ---- 朝向：法线 vs 视线 ----
    vn = buf_n.copy()
    nlen = np.linalg.norm(vn, axis=-1, keepdims=True)
    vn = vn / np.maximum(nlen, 1e-9)
    plen = np.linalg.norm(buf_p, axis=-1, keepdims=True)
    view = -buf_p / np.maximum(plen, 1e-9)
    facing = np.sum(vn * view, axis=-1)
    facing = np.where(nlen[..., 0] > 0.5, facing, 1.0)
    occ = np.clip(facing / FACE_EPS, 0.0, 1.0)

    print(f"facing: min={facing.min():.3f} p5={np.percentile(facing,5):.3f} 背面占比={(facing<=0).mean()*100:.2f}%")
    print(f"slope dz/dy: min={dz_dy.min():.2f} max={dz_dy.max():.2f}  dz/dx: {dz_dx.min():.2f}..{dz_dx.max():.2f}")

    # ---- 采样贴花 ----
    decal = FW.make_decal()
    dh, dw = decal.shape[:2]
    xs = X0 + (np.arange(RW) + 0.5) / SS
    ys = Y0 + (np.arange(RH) + 0.5) / SS
    SX, SY = np.meshgrid(xs, ys)
    tu = u_arc
    tv = v_arc
    fx = np.clip(tu * (dw - 1), 0, dw - 1.001)
    fy = np.clip(tv * (dh - 1), 0, dh - 1.001)
    ix = fx.astype(np.int32)
    iy = fy.astype(np.int32)
    ix1 = np.minimum(ix + 1, dw - 1)
    iy1 = np.minimum(iy + 1, dh - 1)
    tx = (fx - ix)[..., None]
    ty = (fy - iy)[..., None]
    c = (decal[iy, ix] * (1 - tx) + decal[iy, ix1] * tx) * (1 - ty) + \
        (decal[iy1, ix] * (1 - tx) + decal[iy1, ix1] * tx) * ty
    rgb = c[..., :3]
    a = c[..., 3:4] * occ[..., None]

    # ---- 光照（与 face_warp.render 同公式）----
    surf, anchor = LD.lowfreq(face, 128)
    base = np.stack([bil(face[..., k], SX, SY) for k in range(3)], -1)
    s = np.stack([bil(surf, SX, SY) for _ in range(1)], -1)[..., 0]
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

    # ---- 唇下接触阴影：沿外唇下缘向下，带宽 = CONTACT_K × 下唇厚度，沿带宽渐隐 ----
    sh_k = float(os.environ.get("CONTACT_K", "0.7"))
    sh_str = float(os.environ.get("CONTACT_STR", "0.7"))
    ox = pts[FW.OUTER_LOWER, 0] * W
    oy = pts[FW.OUTER_LOWER, 1] * H
    ix = pts[FW.INNER_LOWER, 0] * W
    iy = pts[FW.INNER_LOWER, 1] * H
    o = np.argsort(ix)
    thick = np.clip(oy - np.interp(ox, ix[o], iy[o]), 0.0, None)   # 下唇厚度 = 外缘 y − 内缘 y
    w = np.clip(sh_k * thick, 0.0, 30.0)
    so = np.argsort(ox)
    oy_at = np.interp(SX, ox[so], oy[so], left=np.nan, right=np.nan)
    w_at = np.interp(SX, ox[so], w[so], left=0.0, right=0.0)
    t = (SY - oy_at) / np.maximum(w_at, 1e-6)
    sh = np.where(np.isfinite(oy_at) & (t > 0), np.clip(1.0 - t, 0.0, 1.0) ** 1.5, 0.0)
    paint_sh = paint * (1.0 - sh_str * sh)[..., None]
    print(f"contact: K={sh_k} str={sh_str} thick_max={thick.max():.1f}px band_max={w.max():.1f}px "
          f"shaded_px={(sh > 0.05).sum() / SS / SS:.0f}")

    out_ss = base * (1 - a) + paint * a
    out_sh_ss = base * (1 - a) + paint_sh * a

    # 2×2 平均降采样回 1×
    def down(img):
        return img.reshape(Y1 - Y0, SS, X1 - X0, SS, 3).mean((1, 3))

    out1 = down(out_ss)
    out = face.copy()
    out[Y0:Y1, X0:X1] = out1
    out_sh = face.copy()
    out_sh[Y0:Y1, X0:X1] = down(out_sh_ss)

    # 读数：中心列竖向局部比例、中心行横向局部比例
    cmid = RW // 2
    r1 = RH // 16
    print("== 3D 竖向局部比例（中心列；>1 压扁/源推进快）==")
    vc = v_arc[:, cmid]
    for k in range(16):
        r = int((k + 0.5) * r1)
        up, dn = min(r + 1, RH - 1), max(r - 1, 0)
        print(f"  y={Y0 + (r + 0.5) / SS:5.1f}  ratio={(vc[up] - vc[dn]) / ((up - dn) / RH):6.3f}  "
              f"facing={facing[r, cmid]:.3f}")
    print("== 3D 横向局部比例（mouth 行 row8；>1 压扁）==")
    ur = u_arc[8 * RH // 15]
    for k in range(0, 33, 4):
        c = int(k * RW / 32)
        lo, hi = max(c - 1, 0), min(c + 1, RW - 1)
        print(f"  x={X0 + (c + 0.5) / SS:5.1f}  ratio={(ur[hi] - ur[lo]) / ((hi - lo) / RW):6.3f}")

    # ---- 出图 ----
    def crop(img):
        return img[Y0 - 28:Y1 + 28, X0 - 28:X1 + 28]

    f = FW.cjk_font(22)
    def lab(img, text, wpx=150):
        im = Image.fromarray((np.clip(img, 0, 1) * 255).astype(np.uint8))
        d = ImageDraw.Draw(im)
        d.rectangle([0, 0, wpx, 32], fill=(20, 20, 20))
        d.text((9, 4), text, font=f, fill=(255, 255, 255))
        return im

    panels = [lab(crop(face), "① 关形变"), lab(crop(out), "② 真3D(网格+弧长)", 200),
              lab(crop(out_sh), "③ 真3D+接触阴影", 200)]
    panels = [p.resize((p.width * 2, p.height * 2), Image.LANCZOS) for p in panels]
    w, h = panels[0].size
    canvas = Image.new("RGB", (w * 3 + 12, h), (255, 255, 255))
    for i, p in enumerate(panels):
        canvas.paste(p, (i * (w + 6), 0))
    canvas.save(HERE / "warp3d_face.png")
    print("saved test/warp3d_face.png", canvas.size)

    # 3D+阴影局部放大（原图 1× 的 4 倍）+ 1× 原始（surface_lut.py 对拍用）
    box = out_sh[max(Y0, int(Y0) - 5):int(Y1) + 5, max(X0, int(X0) - 5):int(X1) + 5]
    raw1x = Image.fromarray((np.clip(box, 0, 1) * 255).astype(np.uint8))
    raw1x.save(HERE / "warp3d_raw.png")
    raw1x.resize((box.shape[1] * 4, box.shape[0] * 4), Image.LANCZOS).save(HERE / "warp3d_zoom.png")


if __name__ == "__main__":
    main()
