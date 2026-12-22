"""B/C 曲面贴合离线原型（Phase 0）

输入：
  test/face.png                     658×980 用户照片
  test/fixtures/face_landmarks.json FaceLandmarker 478 点（android 探针 probe_face_dump 导出）
  test/fixtures/canonical_face_model.obj  MediaPipe 官方 468 点三角拓扑（898 面）
  test/fold_proto/face.bin          深度模型输出 686×518 大端 float
输出：
  test/warp2d_face.png              四联图：关形变 / 仅 B(深度) / 仅 C(人脸网格) / C优先+B
  test/warp2d_face_zoom.png         同上去掉原图缩小，放大贴花框对比
  stdout                            覆盖率、残差 rms、局部拉伸/压缩比等读数

唇下遮挡：下唇边缘凸出，其下凹进去的皮肤被唇缘挡住。沿外唇下缘向下生成遮挡带
      （宽 = OCC_K × 下唇厚度，嘴角收窄），带内贴花 alpha=0；唇上的字保留，带下皮肤上的字继续。

说明：本脚本只做原型与定参，正式实现见 shared/Warp.kt（2D）、shared/FaceSurface.kt。
"""
import json
import os
import pathlib
import sys

import numpy as np
from PIL import Image, ImageDraw, ImageFont

HERE = pathlib.Path(__file__).parent
sys.path.insert(0, str(HERE))
import light_check as LC          # noqa: E402  复用光照公式（shader 同源）
import light_demo as LD           # noqa: E402  复用 lowfreq

# ---- 贴花框（用户截图里 MAX 所在位置；probe_corners 218,448,470,448,470,574,218,574）----
X0, Y0, X1, Y1 = 218.0, 448.0, 470.0, 574.0
IMG_W, IMG_H = 658, 980
ROWS, COLS = 16, 33

# ---- 可调参数（Phase 0 定参后写进 shared 并锁死）----
SIGMA_B = 2.0          # B：与 Warp.kt 一致，单位=LUT 格
SIGMA_C = float(os.environ.get("SIGMA_C", "1.5"))  # C：网格更干净，σ 小一点保留唇沟
GAIN_B = 0.7           # B：Warp.kt 既有经验常数
GAIN_C = float(os.environ.get("GAIN_C", "1.4"))    # C：1.4 为观感定参（0.8 横向几乎直，用户要更重；1.4 中心拉伸~0.67、两侧 1.5+，clamp 1.5%）
Z_SCALE = 1.0          # C：z 倍率（MediaPipe z 与 x 同尺度，*图宽得像素）
MAX_SLOPE = 1.5        # B 斜率上限
MAX_SLOPE_C = float(os.environ.get("MAX_SLOPE_C", "2.5"))  # C 斜率上限（网格更陡，上限放宽）
FLAT_GATE = 0.02       # 与 Warp.kt 相同
SHADE = 0.75           # 默认表面融合强度
# 下唇外缘（61→…→291）与内缘（78→…→308），估计唇凸出量 = 下唇厚度
OUTER_LOWER = [61, 146, 91, 181, 84, 17, 314, 405, 321, 375, 291]
INNER_LOWER = [78, 95, 88, 178, 87, 14, 317, 402, 318, 324, 308]
OCC_K = 0.7            # 遮挡带宽 = OCC_K × 下唇厚度（凸出越多、唇下遮挡越宽）

LUMA = np.array(LC.LUMA, dtype=np.float32)


# ------------------------------------------------------------------ 数据加载

def load_face():
    return np.asarray(Image.open(HERE / "face.png").convert("RGB"), dtype=np.float32) / 255.0


def load_landmarks():
    d = json.loads((HERE / "fixtures" / "face_landmarks.json").read_text(encoding="utf-8"))
    pts = np.asarray(d["faces"][0]["pts"], dtype=np.float64)
    return pts, d["width"], d["height"], d["faces"][0].get("matrix")


def load_tris():
    tri = []
    for line in (HERE / "fixtures" / "canonical_face_model.obj").read_text(encoding="utf-8").splitlines():
        if line.startswith("f "):
            idx = [int(tok.split("/")[0]) - 1 for tok in line.split()[1:4]]
            tri.append(idx)
    return np.asarray(tri, dtype=np.int32)


def load_depth():
    raw = (HERE / "fold_proto" / "face.bin").read_bytes()
    w, h = np.frombuffer(raw[:8], dtype=">i4")
    d = np.frombuffer(raw[8:8 + w * h * 4], dtype=">f4").reshape(h, w).astype(np.float64)
    return d, w, h


# ------------------------------------------------------------------ 网格与高度场

def decal_grid():
    u = np.linspace(0.0, 1.0, COLS)
    v = np.linspace(0.0, 1.0, ROWS)
    U, V = np.meshgrid(u, v)
    gx = X0 + U * (X1 - X0)
    gy = Y0 + V * (Y1 - Y0)
    return U, V, gx, gy


def face_z_at(pts, tris, qx, qy):
    """2D 三角栅格化：返回 (z_px, valid)。z_px = z * IMG_W（z 与 x 同尺度）。"""
    px = pts[:, 0] * IMG_W
    py = pts[:, 1] * IMG_H
    pz = pts[:, 2] * IMG_W * Z_SCALE
    qx = qx.ravel()
    qy = qy.ravel()
    z = np.full(qx.size, np.nan)
    for i0, i1, i2 in tris:
        ax, ay, az = px[i0], py[i0], pz[i0]
        bx, by, bz = px[i1], py[i1], pz[i1]
        cx, cy, cz = px[i2], py[i2], pz[i2]
        den = (by - cy) * (ax - cx) + (cx - bx) * (ay - cy)
        if abs(den) < 1e-9:
            continue
        w0 = ((by - cy) * (qx - cx) + (cx - bx) * (qy - cy)) / den
        w1 = ((cy - ay) * (qx - cx) + (ax - cx) * (qy - cy)) / den
        w2 = 1.0 - w0 - w1
        inside = (w0 >= -1e-6) & (w1 >= -1e-6) & (w2 >= -1e-6) & np.isnan(z)
        if inside.any():
            z[inside] = w0[inside] * az + w1[inside] * bz + w2[inside] * cz
    return z.reshape(ROWS, COLS), (~np.isnan(z)).reshape(ROWS, COLS)


def bilinear(field, xs, ys):
    """对 2D 数组做双线性采样（坐标按像素索引，夹取边界）。"""
    h, w = field.shape
    fx = np.clip(xs, 0, w - 1.001)
    fy = np.clip(ys, 0, h - 1.001)
    x0 = fx.astype(np.int32)
    y0 = fy.astype(np.int32)
    tx = fx - x0
    ty = fy - y0
    x1 = np.minimum(x0 + 1, w - 1)
    y1 = np.minimum(y0 + 1, h - 1)
    a = field[y0, x0] * (1 - tx) + field[y0, x1] * tx
    b = field[y1, x0] * (1 - tx) + field[y1, x1] * tx
    return a * (1 - ty) + b * ty


def depth_grid(gx, gy):
    d, dw, dh = load_depth()
    return bilinear(d, gx / IMG_W * dw, gy / IMG_H * dh)


def fill_nearest(vals, valid):
    """未覆盖格填最近的有效格值（不外推，夹取）。"""
    if valid.all():
        return vals.copy()
    out = vals.copy()
    vr, vc = np.nonzero(valid)
    for r in range(vals.shape[0]):
        for c in range(vals.shape[1]):
            if not valid[r, c]:
                d2 = (vr - r) ** 2 + (vc - c) ** 2
                k = int(np.argmin(d2))
                out[r, c] = vals[vr[k], vc[k]]
    return out


def gauss_kernel(sigma):
    n = max(1, int(round(sigma * 3)))
    k = np.array([np.exp(-(i - n) ** 2 / (2 * sigma * sigma)) for i in range(2 * n + 1)])
    return k / k.sum()


def blur2d(a, sigma):
    k = gauss_kernel(sigma)
    n = len(k) // 2
    rows, cols = a.shape
    tmp = np.zeros_like(a)
    for c in range(cols):
        col = np.array([sum(a[np.clip(r + j - n, 0, rows - 1), c] * k[j] for j in range(len(k)))
                        for r in range(rows)])
        tmp[:, c] = col
    out = np.zeros_like(a)
    for r in range(rows):
        out[r] = np.array([sum(tmp[r, np.clip(c + j - n, 0, cols - 1)] * k[j] for j in range(len(k)))
                           for c in range(cols)])
    return out


def fit_plane(z, valid):
    yy, xx = np.mgrid[0:z.shape[0], 0:z.shape[1]]
    xn = 2.0 * xx / (z.shape[1] - 1) - 1.0
    yn = 2.0 * yy / (z.shape[0] - 1) - 1.0
    A = np.stack([xn[valid], yn[valid], np.ones(valid.sum())], 1)
    coef, *_ = np.linalg.lstsq(A, z[valid], rcond=None)
    return coef[0] * xn + coef[1] * yn + coef[2]


def arc_lut(raw, valid, sigma, gain, scale_u, scale_v, max_slope=MAX_SLOPE):
    """与 Warp.kt 同构：平滑 → 平面拟合 → 归一化残差 → 双向斜率 → 积分 → 归一化弧长。"""
    z = fill_nearest(raw, valid)
    sm = blur2d(z, sigma)
    plane = fit_plane(sm, valid)
    res = sm - plane
    span = max(float(res[valid].max() - res[valid].min()), 1e-9)
    rn = res / span
    rms = float(np.sqrt((rn[valid] ** 2).mean()))
    gate = min(1.0, rms / FLAT_GATE)
    rows, cols = raw.shape
    du_n = 2.0 / (cols - 1)
    dv_n = 2.0 / (rows - 1)

    def grad_axis(axis):
        g = np.zeros_like(rn)
        if axis == 1:
            for c in range(cols):
                lo, hi = max(c - 1, 0), min(c + 1, cols - 1)
                g[:, c] = (rn[:, hi] - rn[:, lo]) / ((hi - lo) * du_n)
        else:
            for r in range(rows):
                lo, hi = max(r - 1, 0), min(r + 1, rows - 1)
                g[r, :] = (rn[hi, :] - rn[lo, :]) / ((hi - lo) * dv_n)
        return g

    gu_raw = gain * gate * scale_u * grad_axis(1)
    gv_raw = gain * gate * scale_v * grad_axis(0)
    clip_u = float((np.abs(gu_raw) > max_slope).mean())
    clip_v = float((np.abs(gv_raw) > max_slope).mean())
    gu = np.clip(gu_raw, -max_slope, max_slope)
    gv = np.clip(gv_raw, -max_slope, max_slope)

    def integrate(g, axis):
        step = np.sqrt(1.0 + g * g)
        if axis == 1:
            arc = np.concatenate([np.zeros((rows, 1)), np.cumsum((step[:, :-1] + step[:, 1:]) * 0.5, axis=1)], 1)
            total = np.maximum(arc[:, -1:], 1e-9)
            return arc / total
        arc = np.concatenate([np.zeros((1, cols)), np.cumsum((step[:-1, :] + step[1:, :]) * 0.5, axis=0)], 0)
        total = np.maximum(arc[-1:, :], 1e-9)
        return arc / total

    out_u = integrate(gu, 1)
    out_v = integrate(gv, 0)
    info = dict(span=span, rms=rms, gate=gate, valid=valid.mean(),
                gu=(float(gu.min()), float(gu.max())), gv=(float(gv.min()), float(gv.max())),
                clip_u=clip_u, clip_v=clip_v)
    return out_u, out_v, info


def lut_sample(lut, sx, sy):
    """sx,sy ∈ [0,1] 的贴花局部坐标 → 双线性取 LUT。"""
    h, w = lut.shape
    fx = np.clip(sx * (w - 1), 0, w - 1.001)
    fy = np.clip(sy * (h - 1), 0, h - 1.001)
    x0 = fx.astype(np.int32)
    y0 = fy.astype(np.int32)
    tx = fx - x0
    ty = fy - y0
    x1 = np.minimum(x0 + 1, w - 1)
    y1 = np.minimum(y0 + 1, h - 1)
    a = lut[y0, x0] * (1 - tx) + lut[y0, x1] * tx
    b = lut[y1, x0] * (1 - tx) + lut[y1, x1] * tx
    return a * (1 - ty) + b * ty


# ------------------------------------------------------------------ 贴花与合成

def make_decal(w=1024, h=340):
    im = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    try:
        f = ImageFont.truetype("arialbd.ttf", 230)
    except OSError:
        f = ImageFont.load_default()
    d.text((w // 2, h // 2), "MAX", font=f, fill=(45, 212, 224, 255), anchor="mm")
    return np.asarray(im, dtype=np.float32) / 255.0


def render(face, decal, lut_u, lut_v, surf, anchor, occ=None):
    out = face.copy()
    x0, y0, x1, y1 = int(X0), int(Y0), int(X1), int(Y1)
    ys, xs = np.mgrid[y0:y1, x0:x1]
    sx = (xs + 0.5 - X0) / (X1 - X0)
    sy = (ys + 0.5 - Y0) / (Y1 - Y0)
    tu = np.ones_like(sx) if lut_u is None else lut_sample(lut_u, sx, sy)
    tv = np.ones_like(sy) if lut_v is None else lut_sample(lut_v, sx, sy)
    dh, dw = decal.shape[:2]
    fx = np.clip(tu * (dw - 1), 0, dw - 1)
    fy = np.clip(tv * (dh - 1), 0, dh - 1)
    dpx = np.clip(fx + 0.5, 0, dw - 1).astype(np.int32)
    dpy = np.clip(fy + 0.5, 0, dh - 1).astype(np.int32)
    # 双线性取贴花
    ix = fx.astype(np.int32)
    iy = fy.astype(np.int32)
    ix1 = np.minimum(ix + 1, dw - 1)
    iy1 = np.minimum(iy + 1, dh - 1)
    tx = (fx - ix)[..., None]
    ty = (fy - iy)[..., None]
    c = (decal[iy, ix] * (1 - tx) + decal[iy, ix1] * tx) * (1 - ty) + \
        (decal[iy1, ix] * (1 - tx) + decal[iy1, ix1] * tx) * ty
    rgb = c[..., :3]
    a = c[..., 3:4]
    if occ is not None:
        a = a * (1.0 - occ[y0:y1, x0:x1, None])
    # 与 shader 同序的表面融合
    base = face[y0:y1, x0:x1]
    s = surf[y0:y1, x0:x1]
    ratio = np.clip(s / max(anchor, 0.02), LC.RATIO_MIN, LC.RATIO_MAX)
    kk = 1.0 + (np.clip(ratio ** LC.KK_GAMMA, LC.KK_MIN, LC.KK_MAX) - 1.0) * SHADE
    # 预乘纹理（PNG 直通 alpha；原型里直接按直通处理）
    paint = rgb * kk[..., None]
    mx = np.maximum(np.max(paint, axis=-1, keepdims=True), 1.0)
    paint = paint / mx
    cs = np.minimum(kk, 1.0 / np.maximum(kk, 1e-3))
    g = (cs ** (0.4 * SHADE))[..., None]
    L = (paint @ LUMA)[..., None]
    paint = L + (paint - L) * g
    haze = (np.clip(1.0 - kk, 0.0, 1.0) * 0.35 * SHADE)[..., None]
    paint = paint * (1 - haze) + s[..., None] * haze
    out[y0:y1, x0:x1] = base * (1 - a) + paint * a
    return out


def lip_occluder(pts):
    """唇下遮挡带：下唇边缘凸出，其下凹进去的皮肤被唇缘挡住。
    带宽 w(x) = OCC_K × 下唇厚度(x)（内缘到外缘竖向距离，凸出量代理），沿外唇下缘向下延伸；
    带内贴花 alpha=0：唇上的字保留，带下露出的皮肤上字继续。4× 超采样抗锯齿。"""
    k = float(os.environ.get("OCC_K", str(OCC_K)))
    ox = pts[OUTER_LOWER, 0] * IMG_W
    oy = pts[OUTER_LOWER, 1] * IMG_H
    ix = pts[INNER_LOWER, 0] * IMG_W
    iy = pts[INNER_LOWER, 1] * IMG_H
    order = np.argsort(ix)
    thick = np.clip(oy - np.interp(ox, ix[order], iy[order]), 0.0, None)
    w = np.clip(k * thick, 0.0, 24.0)
    ss = 4
    im = Image.new("L", (IMG_W * ss, IMG_H * ss), 0)
    top = [(float(x * ss), float(y * ss)) for x, y in zip(ox, oy)]
    bot = [(float(x * ss), float((y + ww) * ss)) for x, y, ww in zip(ox, oy, w)]
    ImageDraw.Draw(im).polygon(top + bot[::-1], fill=255)
    im = im.resize((IMG_W, IMG_H), Image.BOX)
    return np.asarray(im, dtype=np.float32) / 255.0


def crop(img):
    return img[int(Y0) - 28:int(Y1) + 28, int(X0) - 28:int(X1) + 28]


def cjk_font(size):
    for p in ("C:/Windows/Fonts/msyhbd.ttc", "C:/Windows/Fonts/simhei.ttf", "arialbd.ttf"):
        try:
            return ImageFont.truetype(p, size)
        except OSError:
            pass
    return ImageFont.load_default()


def label(img, text):
    im = Image.fromarray((np.clip(img, 0, 1) * 255).astype(np.uint8))
    d = ImageDraw.Draw(im)
    f = cjk_font(22)
    tw = int(d.textlength(text, font=f))
    d.rectangle([0, 0, tw + 18, 32], fill=(20, 20, 20))
    d.text((9, 4), text, font=f, fill=(255, 255, 255))
    return im


def main():
    face = load_face()
    pts, lw, lh, mat = load_landmarks()
    assert (lw, lh) == (IMG_W, IMG_H), (lw, lh)
    tris = load_tris()
    U, V, gx, gy = decal_grid()
    halfW = (X1 - X0) / 2.0
    halfH = (Y1 - Y0) / 2.0

    # B：深度
    raw_b = depth_grid(gx, gy)
    valid_b = np.ones((ROWS, COLS), dtype=bool)
    lut_bu, lut_bv, info_b = arc_lut(raw_b, valid_b, SIGMA_B, GAIN_B, 1.0, 1.0)

    # C：人脸网格 z（像素）
    raw_c, valid_c = face_z_at(pts, tris, gx, gy)
    cov = float(valid_c.mean())
    z = fill_nearest(raw_c, valid_c)
    span_c = float(z.max() - z.min())
    scale = span_c / halfW
    scale_v = span_c / halfH
    # 注意：arc_lut 内部已把残差除以 span，乘回 span/halfW 得到物理斜率
    lut_cu, lut_cv, info_c = arc_lut(raw_c, valid_c, SIGMA_C, GAIN_C, scale, scale_v, MAX_SLOPE_C)

    # 混合：C 覆盖的格用 C，其余用 B（C 优先）
    cov_frac = float(valid_c.mean())
    use_c = cov_frac >= 0.25
    if use_c:
        raw_m = np.where(valid_c, raw_c, 0.0)
        # 混合方案里，未覆盖格直接沿用 B 的残差形状？为保持简单，先用 C + 最近夹取
        lut_mu, lut_mv, info_m = lut_cu, lut_cv, info_c
    else:
        lut_mu, lut_mv, info_m = lut_bu, lut_bv, info_b

    surf, anchor = LD.lowfreq(face, 128)
    occ = lip_occluder(pts)
    ident = (np.tile(np.linspace(0, 1, COLS), (ROWS, 1)), np.tile(np.linspace(0, 1, ROWS)[:, None], (1, COLS)))
    panels = {
        "off": render(face, make_decal(), *ident, surf, anchor, occ),
        "B": render(face, make_decal(), lut_bu, lut_bv, surf, anchor, occ),
        "C": render(face, make_decal(), lut_cu, lut_cv, surf, anchor, occ),
        "C+B": render(face, make_decal(), lut_mu, lut_mv, surf, anchor, occ),
    }

    # ---- 读数 ----
    print("== 输入 ==")
    print(f"贴花框 x {X0:.0f}..{X1:.0f} (w={X1-X0:.0f}px) y {Y0:.0f}..{Y1:.0f} (h={Y1-Y0:.0f}px)；网格 {ROWS}×{COLS}")
    print(f"C 网格覆盖: {cov*100:.1f}%  z(px) 范围 {np.nanmin(raw_c):.1f}..{np.nanmax(raw_c):.1f} span={span_c:.1f}px")
    for name, info, lu, lv in (("B", info_b, lut_bu, lut_bv), ("C", info_c, lut_cu, lut_cv)):
        print(f"[{name}] span={info['span']:.4f} rms={info['rms']:.3f} gate={info['gate']:.2f} "
              f"gu={info['gu'][0]:+.2f}..{info['gu'][1]:+.2f} gv={info['gv'][0]:+.2f}..{info['gv'][1]:+.2f} "
              f"clamp_u={info['clip_u']*100:.1f}% clamp_v={info['clip_v']*100:.1f}%")
    # 竖向局部比例：中心列（row 轴）源坐标步进 = d(v')/d(v)；>1 源推进快 = 贴花在该处压扁
    cmid = COLS // 2
    print("== 竖向局部形变（中心列 c=16；d v'/dv >1 压扁、<1 拉长）==")
    print("  row    y   " + "  ".join(f"{n:>6s}" for n in ("B", "C")))
    for r in (0, 3, 5, 7, 8, 9, 10, 11, 13, 15):
        y = Y0 + r / (ROWS - 1) * (Y1 - Y0)
        db = (lut_bv[min(r + 1, ROWS - 1), cmid] - lut_bv[max(r - 1, 0), cmid]) / \
             ((min(r + 1, ROWS - 1) - max(r - 1, 0)) / (ROWS - 1))
        dc = (lut_cv[min(r + 1, ROWS - 1), cmid] - lut_cv[max(r - 1, 0), cmid]) / \
             ((min(r + 1, ROWS - 1) - max(r - 1, 0)) / (ROWS - 1))
        print(f"  {r:3d} {y:5.0f}   {db:6.3f}  {dc:6.3f}")
    # 横向局部比例：嘴线行（找 C 的 z 在中间行附近最小的地方）
    rmid = 8
    print("== 横向局部形变（row=8；d u'/du >1 压扁、<1 拉长）==")
    for c in (0, 4, 8, 12, 16, 20, 24, 28, 32):
        x = X0 + c / (COLS - 1) * (X1 - X0)
        db = (lut_bu[rmid, min(c + 1, COLS - 1)] - lut_bu[rmid, max(c - 1, 0)]) / \
             ((min(c + 1, COLS - 1) - max(c - 1, 0)) / (COLS - 1))
        dc = (lut_cu[rmid, min(c + 1, COLS - 1)] - lut_cu[rmid, max(c - 1, 0)]) / \
             ((min(c + 1, COLS - 1) - max(c - 1, 0)) / (COLS - 1))
        print(f"  c={c:2d} x={x:5.0f}   B={db:6.3f}  C={dc:6.3f}")

    # 逐行差：max|Δlut|
    print("LUT 边界: u∈[%.3f..%.3f] v'∈[%.3f..%.3f]" % (
        min(lut_cu.min(), lut_bu.min()), max(lut_cu.max(), lut_bu.max()),
        min(lut_cv.min(), lut_bv.min()), max(lut_cv.max(), lut_bv.max())))

    # ---- 出图 ----
    strips = [label(crop(panels[k]), t) for k, t in (
        ("off", "① 关形变"), ("B", "② 仅B:深度"), ("C", "③ 仅C:人脸网格"), ("C+B", "④ C优先"))]
    z2 = 3 if "--zoom2" in sys.argv else 2
    strips = [s.resize((s.width * z2, s.height * z2), Image.LANCZOS) for s in strips]
    w, h = strips[0].size
    canvas = Image.new("RGB", (w * 2 + 6, h * 2 + 6), (255, 255, 255))
    for i, s in enumerate(strips):
        canvas.paste(s, ((i % 2) * (w + 6), (i // 2) * (h + 6)))
    out_path = HERE / os.environ.get("OUT", "warp2d_face.png")
    canvas.save(out_path)
    print(f"saved test/{out_path.name}", canvas.size)


if __name__ == "__main__":
    main()
