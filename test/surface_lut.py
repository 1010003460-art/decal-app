"""A+B 人脸曲面贴合 shared 镜像（FaceSurface.kt 的 numpy 逐段对照）

`shared/FaceSurface.kt` 把「真 3D 人脸 + 披挂式下颌续接 + 衣服区分」落到自适应网格 LUT 上：
  MediaPipe 478 点 → 相机空间 → 898 三角光栅化到网格点（z/法线/相机位置）
  → 脸轮廓/下颌线：脸内=3D（轮廓用边界多边形 SDF 做覆盖率 AA）；两侧与上方=裁掉
  → 下颌以下：接深度图（前景门控 + 逐列接缝锚定 + 斜率回归×0.5），且只保留
    与下颌连通、判为颈部皮肤（YCbCr 暖肤色，下颌正下方暗影桥接）的格子 → 在衣领处裁掉
  → 有效区 z 按 σ=11% 脸高 高斯平滑（去唇/鼻三角尖刺）
  → 双向 3D 弧长（u′ 沿列、v′ 沿行，斜率上限 2.0）
  → 朝向剔除 × 轮廓 AA + 唇下/下颌接触阴影（3×3 子采样抗锯齿）→ RGBA 打包

本脚本用途：
  1. 写 golden：test/fixtures/face_surface_input.bin（478×3 float32）
               test/fixtures/face_surface_lut.bin（rows×cols×4 float32，与 SurfaceLut.rgba 同序）
               （深度直接用 test/fold_proto/face.bin，照片直接用 test/face.png）
  2. 按 shader 双线性采样重渲染，出图 test/surface_lut_face.png
  3. 供 verify_phase2_lut.py 调用 build_grid 做 Android 运行时逐格对拍

用法：python test/surface_lut.py
"""
import json
import pathlib
import sys
from collections import Counter, deque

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
SLOPE_MAX = 3.0            # 3D 弧长斜率上限（五官增益后需要更大余量，避免陡处削顶）
FACING_EPS = 0.05
SIGMA_K = 0.11
SIGMA_MIN_PX, SIGMA_MAX_PX = 8.0, 48.0
CONTACT_K, CONTACT_STR, CONTACT_MAX_PX = 0.7, 0.7, 30.0
JAW_K, JAW_STR = 0.10, 0.65
JAW_BAND_MIN_PX, JAW_BAND_MAX_PX = 6.0, 40.0
DEPTH_SCALE = 0.5
DEPTH_FG_LO, DEPTH_FG_HI = 0.35, 0.55
# 下颌裁切 / 衣服区分 / 抗锯齿
JAW_COL_K = 0.12          # 下颌线列范围：下颌 y ≥ yMax − JAW_COL_K×脸高
SKIN_WARM_MIN = 4.0       # Cr−Cb（8bit 单位）> 4：暖肤色
SKIN_CR_MIN = 126.0
SKIN_CB_MAX = 133.0
SKIN_WARM_TOL = 15.0      # 相对颈部参考：warm 最多高这么多（挡暖色衣物）
SKIN_CB_TOL = 12.0        # 相对颈部参考：Cb 最低低这么多（挡高饱和黄/橙）
SKIN_WARM_DROP = 22.0     # 相对脸部参考：warm 最低低这么多（挡米白/驼色低饱和衣物；暗部由 dark 桥接兜底）
BLOCK_DY = 0.10           # BFS 边界阻断：相邻格中心亮度差
BLOCK_DC = 5.0            # BFS 边界阻断：相邻格中心色度差（Cb/Cr 8bit 欧氏）
SHADOW_Y_MAX = 0.22       # 下颌投影暗部桥接：Y < 0.22 且 warm > −3
SHADOW_WARM_MIN = -3.0
DARK_BRIDGE_K = 0.22      # 只在颌线下方 0.22×脸高 内桥接暗部
SKIN_SUB = 4
SKIN_THRESH = 0.5
HOLE_MAX_CELLS = 12       # 回填皮肤内小洞的连通块面积上限（格）
SHADOW_SUB = 3
EDGE_AA_PX = 0.5          # 轮廓覆盖率 = clamp(0.5 + sdf_px, 0, 1)
SNAP_EPS = 1e-6           # 网格坐标距整数 < 此值 → 吸附取整（同 FaceSurface.snapCoord）
SHADE = 0.75

# ---- 五官（眉/眼/鼻/唇）：细节 z + 羽化 mask + 眼窝 AO + 竖直投影阴影 ----
FEATURE_GROUPS = {
    "eyeL": [33, 7, 163, 144, 145, 153, 154, 155, 133, 173, 157, 158, 159, 160, 161, 246],
    "eyeR": [263, 249, 390, 373, 374, 380, 381, 382, 362, 398, 384, 385, 386, 387, 388, 466],
    "browL": [70, 63, 105, 66, 107, 55, 65, 52, 53, 46],
    "browR": [300, 293, 334, 296, 336, 285, 295, 282, 283, 276],
    "lips": [61, 185, 40, 39, 37, 0, 267, 269, 270, 409, 291, 375, 321, 405, 314, 17, 84, 181, 91, 146],
    "nose": [168, 6, 197, 195, 5, 4, 1, 2, 98, 327, 294, 278, 344, 440, 275, 45, 220, 115, 48, 64,
             129, 358, 279, 360, 363, 420, 49, 102, 331, 460, 305, 290, 328, 462, 326, 97],
}
FEAT_SIGMA_K = 0.03       # 五官细节 z 轻平滑（px，×脸高；也用于 mask 羽化）
FEAT_SIGMA_MIN_PX = 3.0
FEAT_SIGMA_MAX_PX = 12.0
FEAT_GAIN = 1.15          # mask 羽化后略增益补回边缘衰减
FEAT_DEPTH_GAIN = 1.7     # 五官细节斜率相对全局平滑的偏差倍率（>1 五官更“深”：鼻梁/眼窝/唇更鼓）
FEAT_YAW_LO = 0.25        # 偏航比 ≤ 此值：五官加深全量（接近正面）
FEAT_YAW_HI = 0.80        # 偏航比 ≥ 此值：五官加深关闭（大侧脸 x 被透视压缩，细节斜率会被灌爆）
AO_K = 0.025              # 凹陷 AO：每 px 深度差 → 阴影
AO_MAX = 0.35
CAST_K = 0.10             # 投影阴影搜索距离（×脸高，向下）
CAST_MIN_PX = 6.0
CAST_MAX_PX = 40.0
CAST_SLOPE = 0.28         # 允许的自由斜率（光方向）
CAST_DEPTH_PX = 18.0      # 遮挡深度（px）达到 → 满强度
CAST_MAX = 0.34

# ---- 耳朵（MediaPipe 478 点不含耳朵）：脸轮廓外侧耳带内皮肤 + 深度前景 → 轮廓锚点接出 z ----
EAR_TOP_PAD_K = 0.13      # 耳带上界 = 侧别耳顶标志 − k×脸高（耳轮顶可高出标志 0.03~0.12 脸高，按姿态变）
EAR_BOT_PAD_K = 0.05      # 耳带下界 = 耳垂标志 + k×脸高
EAR_MAX_K = 0.25          # 轮廓外侧耳宽上限（×脸高）：耳带上部/耳轮顶（耳廓最外扩）
EAR_MAX_LO_K = 0.175      # 耳带下部（耳垂）收窄上限（侧脸下方紧邻米色墙与亮耳同色，只能靠几何上限挡）
EAR_TAPER_T0 = 0.25       # t=(y−耳顶标志)/(耳垂标志−耳顶标志)：t≤T0 用 EAR_MAX_K
EAR_TAPER_T1 = 0.85       #   t≥T1 用 EAR_MAX_LO_K，之间线性
EAR_MAX_PX = 90.0
EAR_WARM_MIN = 0.0         # 阴影耳放宽：warm > 0（阴影皮肤仍偏红 warm>0；灰黑发/鬓角 warm −3..−13 会被误判）——仅核心带
EAR_Y_MIN = 0.04
EAR_Y_MAX = 0.62
EAR_CB_MAX = 136.0
EAR_LIT_WA = 12.0         # 扩展带（耳轮顶/耳垂）：相对脸部参考的亮耳皮肤 warm ≥ wRef−WA
EAR_LIT_WB = 28.0         #   warm ≤ wRef+WB（背光耳比脸颊更暖）
EAR_LIT_BC = 12.0         #   cb ≤ cRef+BC（棕发 cb 偏高被挡）
EAR_LIT_CBL = 28.0        #   cb ≥ cRef−CBL
EAR_LIT_Y0 = 0.05         #   Y 下限（黑发 Y≈0.02）/ 上限
EAR_LIT_Y1 = 0.90
EAR_RIM_Y0 = 0.55          # 耳轮/耳垂边缘高光（过曝偏白）：Y 高、warm 被冲淡 → 单独高光判据
EAR_RIM_Y1 = 0.96
EAR_RIM_WMIN = 4.0         #   warm 下限（挡中性灰背景 warm≈0~2）
EAR_RIM_BC = 22.0          #   cb ≤ cRef+22（c2 顶缘 125 vs cRef 104）
EAR_RIM_CBL = 28.0
EAR_RIM_WB = 40.0          #   warm ≤ wRef+40
EAR_SIDE_MIN_K = 0.08     # 远侧隐藏耳：一侧耳格数 < 0.08×另一侧 → 隐藏耳/露出的脸颊轮廓，整侧剔除
EAR_FG_LO = 0.5           # 耳区深度前景（相对轮廓锚点深度 d/dA）
EAR_FG_HI = 0.7
EAR_FG_MIN = 0.9          # 入耳格最低深度前景：fg=0.9 ⇔ d ≥ 0.68×锚点深度（实测真耳格 fg 几乎全 1）
EAR_CHAIN_L = [127, 234, 93, 132, 58]    # 耳带轮廓链（y 单调）：左 127→…→58
EAR_CHAIN_R = [356, 454, 323, 361, 288]  # 右 356→…→288


def load_pts():
    d = json.loads((HERE / "fixtures" / "face_landmarks.json").read_text(encoding="utf-8"))
    return np.asarray(d["faces"][0]["pts"], dtype=np.float32), (d["width"], d["height"])


def load_photo():
    """照片 RGB 字节（H×W×3 uint8），与 Android PhotoRgba 的 R/G/B 通道一致。"""
    return np.asarray(Image.open(HERE / "face.png").convert("RGB"), dtype=np.uint8)


def clamp(v, lo, hi):
    return np.minimum(np.maximum(v, lo), hi)


def snap_grid(a):
    """网格坐标吸附：距整数 < SNAP_EPS 取整（与 FaceSurface.snapCoord 同；幂等）。"""
    r = np.round(a)
    return np.where(np.abs(a - r) < SNAP_EPS, r, a)


def grid_dims(wpx, hpx):
    """与 FaceSurface.gridDims 同公式（Python round 是银行家舍入 → 用 floor(x+0.5)）。"""
    cell = max(TARGET_CELL_PX, np.sqrt(wpx * hpx / MAX_POINTS))
    cell = max(cell, wpx / (MAX_COLS - 1), hpx / (MAX_ROWS - 1))
    cols = int(clamp(np.floor(wpx / cell + 0.5) + 1, MIN_COLS, MAX_COLS))
    rows = int(clamp(np.floor(hpx / cell + 0.5) + 1, MIN_ROWS, MAX_ROWS))
    return cols, rows


def boundary_edges(tris):
    """三角网边界边（只被一个三角用到的边），与 Kotlin boundaryEdges() 同序（按首次出现）。"""
    cnt = Counter()
    first = []
    for a, b, c in tris:
        for e in ((a, b), (b, c), (c, a)):
            k = (e[0], e[1]) if e[0] < e[1] else (e[1], e[0])
            if cnt[k] == 0:
                first.append(k)
            cnt[k] += 1
    return [e for e in first if cnt[e] == 1]


_BOUNDARY = None


def boundary():
    global _BOUNDARY
    if _BOUNDARY is None:
        _BOUNDARY = boundary_edges(FW.load_tris())
    return _BOUNDARY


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


def box3(a):
    """3×3 均值（边缘 clamp），与 Kotlin boxBlur3 同。"""
    p = np.pad(a, 1, mode="edge")
    return sum(p[i:i + a.shape[0], j:j + a.shape[1]] for i in range(3) for j in range(3)) / 9.0


def sample_depth(depth, gx, gy, dw, dh):
    d, w, h = depth
    return FW.bilinear(d, gx / W * w, gy / H * h)


def _warp_sample(depth, x, y):
    """与 Warp.sample 同式：深度图双线性（x/y 为深度图像素坐标，夹到 w-1.001/h-1.001）。"""
    d, w, h = depth
    fx = min(max(float(x), 0.0), w - 1.001)
    fy = min(max(float(y), 0.0), h - 1.001)
    x0 = int(fx); y0 = int(fy)
    tx = fx - x0; ty = fy - y0
    x1 = min(x0 + 1, w - 1); y1 = min(y0 + 1, h - 1)
    v00 = float(d[y0, x0]); v01 = float(d[y0, x1])
    v10 = float(d[y1, x0]); v11 = float(d[y1, x1])
    a = v00 * (1 - tx) + v01 * tx
    b = v10 * (1 - tx) + v11 * tx
    return a * (1 - ty) + b * ty


def _chain_at(pts, chain, y):
    """耳带轮廓链在图像 y 处的 (x_px, z_px)：段线性，y 越界夹两端（同 earChainAt）。"""
    i0 = chain[0]
    px0 = float(pts[i0, 0]) * W
    py0 = float(pts[i0, 1]) * H
    pz0 = (CAM_Z0 + float(pts[i0, 2])) * W
    if y > py0:
        for j in range(1, len(chain)):
            i = chain[j]
            qx = float(pts[i, 0]) * W
            qy = float(pts[i, 1]) * H
            qz = (CAM_Z0 + float(pts[i, 2])) * W
            if y <= qy:
                t = (y - py0) / max(qy - py0, 1e-9)
                px0 += t * (qx - px0)
                pz0 += t * (qz - pz0)
                break
            px0 = qx; py0 = qy; pz0 = qz
    return px0, pz0


def _convex_hull(points):
    """单调链凸包（按 (x,y) 排序，cross<=0 弹出）；返回 [(x,y),…] 逆时针。"""
    p = sorted(points)
    if len(p) <= 2:
        return p

    def cross(o, a, b):
        return (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])

    lo = []
    for q in p:
        while len(lo) >= 2 and cross(lo[-2], lo[-1], q) <= 0:
            lo.pop()
        lo.append(q)
    up = []
    for q in reversed(p):
        while len(up) >= 2 and cross(up[-2], up[-1], q) <= 0:
            up.pop()
        up.append(q)
    return lo[:-1] + up[:-1]


def _feature_hulls(pts):
    """五官凸包（图像 px）：眉 / 眼 / 鼻 / 唇，与 FaceSurface.featureHulls 同序同算法。"""
    out = []
    for idx in FEATURE_GROUPS.values():
        out.append(_convex_hull([(float(pts[i, 0] * W), float(pts[i, 1] * H)) for i in idx]))
    return out


def _point_in_convex(poly, x, y):
    """凸多边形内测（所有边叉积同号；与 Kotlin inConvex 同 eps）。"""
    sign = 0
    m = len(poly)
    for i in range(m):
        ax, ay = poly[i]
        bx, by = poly[(i + 1) % m]
        cr = (bx - ax) * (y - ay) - (by - ay) * (x - ax)
        if cr > 1e-9:
            if sign < 0:
                return False
            sign = 1
        elif cr < -1e-9:
            if sign > 0:
                return False
            sign = -1
    return True


def _feature_mask(gx, gy, hulls):
    """五官掩码（0/1）：网格点落入任一五官凸包。"""
    rows, cols = gx.shape
    out = np.zeros((rows, cols))
    for r in range(rows):
        for c in range(cols):
            x = gx[r, c]
            y = gy[r, c]
            for poly in hulls:
                if _point_in_convex(poly, x, y):
                    out[r, c] = 1.0
                    break
    return out


def arc_from_z(gx, gy, zs, zd=None, w=None, gain=None):
    """双向 3D 弧长；给 zd/w 时斜率按五官掩码混合（全局平滑 ↔ 五官细节）。"""
    rows, cols = gx.shape
    cc = np.arange(cols)
    cl = np.maximum(cc - 1, 0); ch = np.minimum(cc + 1, cols - 1)
    dc = np.hypot(gx[:, ch] - gx[:, cl], gy[:, ch] - gy[:, cl]) / np.maximum(ch - cl, 1)
    sc_raw = (zs[:, ch] - zs[:, cl]) / np.maximum(dc, 1e-9)
    rr = np.arange(rows)
    rl = np.maximum(rr - 1, 0); rh = np.minimum(rr + 1, rows - 1)
    dr = np.hypot(gx[rh, :] - gx[rl, :], gy[rh, :] - gy[rl, :]) / np.maximum(rh - rl, 1)[:, None]
    sr_raw = (zs[rh, :] - zs[rl, :]) / np.maximum(dr, 1e-9)
    if zd is not None and w is not None:
        g = FEAT_DEPTH_GAIN if gain is None else float(gain)
        sc_d = (zd[:, ch] - zd[:, cl]) / np.maximum(dc, 1e-9)
        sr_d = (zd[rh, :] - zd[rl, :]) / np.maximum(dr, 1e-9)
        # 细节斜率按基准坡度平方衰减：侧脸/轮廓附近基准坡度大（透视压缩）时，细节不再被放大成褶皱
        sc_raw = sc_raw + w * (sc_d - sc_raw) * g / (1.0 + sc_raw * sc_raw)
        sr_raw = sr_raw + w * (sr_d - sr_raw) * g / (1.0 + sr_raw * sr_raw)
    sc = np.clip(sc_raw, -SLOPE_MAX, SLOPE_MAX)
    step_c = np.sqrt(1.0 + sc * sc)
    sr = np.clip(sr_raw, -SLOPE_MAX, SLOPE_MAX)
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


def _lip_params(pts):
    ox = pts[FW.OUTER_LOWER, 0].astype(np.float64) * W
    oy = pts[FW.OUTER_LOWER, 1].astype(np.float64) * H
    ix = pts[FW.INNER_LOWER, 0].astype(np.float64) * W
    iy = pts[FW.INNER_LOWER, 1].astype(np.float64) * H
    order = np.argsort(ix)
    thick = np.clip(oy - np.interp(ox, ix[order], iy[order]), 0.0, None)
    w = np.clip(CONTACT_K * thick, 0.0, CONTACT_MAX_PX)
    so = np.argsort(ox)
    return ox[so], oy[so], w[so]


def _lip_at(ox, oy, w, x, y):
    """唇下阴影：x/y 可为数组（同 contactShadow 公式）。"""
    inside = (x >= ox[0]) & (x <= ox[-1])
    oy_at = np.interp(x, ox, oy)
    w_at = np.interp(x, ox, w, left=0.0, right=0.0)
    t = (y - oy_at) / np.maximum(w_at, 1e-6)
    return np.where(inside & (t > 0) & (t < 1), CONTACT_STR * np.clip(1.0 - t, 0.0, 1.0) ** 1.5, 0.0)


def lip_contact(pts, gx, gy):
    ox, oy, w = _lip_params(pts)
    return _lip_at(ox, oy, w, gx, gy)


def _sub_xy(gx, gy, ox, oy):
    """网格单元内 (ox,oy)∈[0,1] 处的坐标（格点双线性；末行/末列索引 clamp）。"""
    rows, cols = gx.shape
    r1 = np.minimum(np.arange(rows) + 1, rows - 1)
    c1 = np.minimum(np.arange(cols) + 1, cols - 1)
    w00 = (1 - ox) * (1 - oy); w10 = ox * (1 - oy)
    w01 = (1 - ox) * oy; w11 = ox * oy

    def bil(a):
        return w00 * a + w10 * a[:, c1] + w01 * a[r1, :] + w11 * a[np.ix_(r1, c1)]

    return bil(gx), bil(gy)


# ---- 轮廓样条（Catmull-Rom 闭合平滑）：通过全部原顶点、不收缩，把折角变圆 ----
SMOOTH_STEP_PX = 2.5      # 样条采样步长（图像 px）
SMOOTH_BAND_PX = 6.0      # 曲线附近带内用射线法判内外；带外沿用栅格 covered
_RING = "unset"


def _ordered_ring():
    """边界边 → 有序闭合环（顶点 id）；非 2-正则单环返回 None（回退原始折线）。"""
    edges = boundary()
    adj = {}
    for a, b in edges:
        adj.setdefault(a, []).append(b)
        adj.setdefault(b, []).append(a)
    if any(len(v) != 2 for v in adj.values()):
        return None
    start = edges[0][0]
    ring = [start]
    prev, cur = -1, start
    while True:
        nx = adj[cur]
        nxt = nx[0] if nx[0] != prev else nx[1]
        if nxt == start:
            break
        if len(ring) > len(adj):
            return None
        ring.append(nxt)
        prev, cur = cur, nxt
    return ring if len(ring) == len(adj) else None


def smooth_boundary(pts):
    """有序环 → Catmull-Rom 采样折线 (P,2) 图像 px；环异常时回退边端点。"""
    global _RING
    if _RING == "unset":
        _RING = _ordered_ring()
    P = pts[:, :2].astype(np.float64) * np.array([W, H], dtype=np.float64)
    if _RING is None:
        out = []
        for a, b in boundary():
            out.append(P[a]); out.append(P[b])
        return np.asarray(out, dtype=np.float64)
    ring = _RING
    m = len(ring)
    out = []
    for i in range(m):
        p0 = P[ring[(i - 1) % m]]
        p1 = P[ring[i]]
        p2 = P[ring[(i + 1) % m]]
        p3 = P[ring[(i + 2) % m]]
        seg = float(np.hypot(*(p2 - p1)))
        steps = int(clamp(np.floor(seg / SMOOTH_STEP_PX + 0.5), 1, 32))
        for s in range(steps):
            t = s / steps
            t2 = t * t
            t3 = t2 * t
            q = 0.5 * ((2.0 * p1) + (-p0 + p2) * t + (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2
                       + (-p0 + 3.0 * p1 - 3.0 * p2 + p3) * t3)
            out.append(q)
    return np.asarray(out, dtype=np.float64)


def _sdf_to_boundary(pts, gx, gy, inside):
    """网格点到平滑轮廓的有向距离（px；轮廓内正、外负）。"""
    if _ordered_ring() is None:
        return np.where(inside, 1.0, -1.0)
    poly = smooth_boundary(pts)
    nxt = np.roll(poly, -1, axis=0)
    fx = gx.ravel(); fy = gy.ravel()
    dmin = np.full(fx.size, 1e18)
    for (ax, ay), (bx, by) in zip(poly, nxt):
        vx, vy = bx - ax, by - ay
        l2 = max(vx * vx + vy * vy, 1e-12)
        t = np.clip(((fx - ax) * vx + (fy - ay) * vy) / l2, 0.0, 1.0)
        dd = np.hypot(fx - (ax + t * vx), fy - (ay + t * vy))
        dmin = np.minimum(dmin, dd)
    dmin = dmin.reshape(gx.shape)
    ins = inside.copy()
    band = dmin < SMOOTH_BAND_PX
    if band.any():
        px_ = gx[band]; py_ = gy[band]
        cnt = np.zeros(px_.size, dtype=np.int32)
        for (ax, ay), (bx, by) in zip(poly, nxt):
            if ay == by:
                continue
            cr = (ay > py_) != (by > py_)
            xint = ax + (py_ - ay) * (bx - ax) / (by - ay)
            cnt += (cr & (px_ < xint)).astype(np.int32)
        ins[band] = (cnt & 1) == 1
    return np.where(ins, dmin, -dmin)


def build_grid(gx, gy, pts, tris, depth=None, photo=None):
    """核心镜像：输入网格点（图像 px 坐标）+ 人脸点 + 可选深度/照片，返回全部字段。"""
    gx = snap_grid(gx); gy = snap_grid(gy)
    rows, cols = gx.shape
    n = rows * cols
    z, nrm, pos = rasterize(pts, tris, gx, gy)
    covered = np.isfinite(z)
    covered_count = int(covered.sum())

    # ---- 1) 轮廓覆盖率 AA：边界多边形有向距离 → 面积覆盖率 ----
    sdf = _sdf_to_boundary(pts, gx, gy, covered)
    face_a = np.clip(EDGE_AA_PX + sdf, 0.0, 1.0)

    # ---- 2) 轮廓 / 下颌线；下颌阴影列范围（下颌线 y ≥ yMax − JAW_COL_K×脸高）----
    jaw_row = np.full(cols, -1)
    for c in range(cols):
        rr = np.nonzero(covered[:, c])[0]
        if rr.size:
            jaw_row[c] = rr[-1]
    face_cols = np.nonzero(jaw_row >= 0)[0]
    below = np.zeros((rows, cols), dtype=bool)
    for c in face_cols:
        below[int(jaw_row[c]) + 1:, c] = True
    face = covered

    face_h_px = float(pts[:, 1].max() - pts[:, 1].min()) * H
    if face_h_px <= 1e-6:
        face_h_px = 100.0

    if face_cols.size:
        jaw_y_cols = gy[jaw_row[face_cols], face_cols]
        ymax = float(jaw_y_cols.max())
        jaw_sel = jaw_y_cols >= ymax - JAW_COL_K * face_h_px
        jaw_cols = face_cols[jaw_sel]
        jaw_xc = gx[jaw_row[jaw_cols], jaw_cols]
        jaw_yc = gy[jaw_row[jaw_cols], jaw_cols]
        _jo = np.argsort(jaw_xc, kind="stable")
        jaw_xc = jaw_xc[_jo]
        jaw_yc = jaw_yc[_jo]
    else:
        jaw_cols = np.zeros(0, dtype=np.int64)
        jaw_xc = np.zeros(0)
        jaw_yc = np.zeros(0)

    # ---- 3) 下颌以下深度续接 ----
    zface = fill_nearest(z) * W if covered_count else np.full((rows, cols), np.nan)
    zall = zface.copy()
    fg = np.ones((rows, cols))
    dgrid = None
    fit_b = 0.0
    if depth is not None:
        dgrid = sample_depth(depth, gx, gy, *depth[1:3])
        if covered_count:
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

    # ---- 4) 下颌以下可见区：衣服区分（皮肤连通域）或（无照片时）深度前景 ----
    rr_idx = np.arange(rows)[:, None]
    below_a = np.zeros((rows, cols))
    ear_a = np.zeros((rows, cols))
    ear_fg = np.zeros((rows, cols))
    ear_cells = 0
    if photo is not None:
        im = photo.astype(np.float64) / 255.0
        r_, g_, b_ = im[..., 0], im[..., 1], im[..., 2]
        yy = 0.299 * r_ + 0.587 * g_ + 0.114 * b_
        cb = (0.564 * (b_ - yy) + 0.5) * 255.0
        cr = (0.713 * (r_ - yy) + 0.5) * 255.0
        warm = cr - cb
        base_skin = (warm > SKIN_WARM_MIN) & (cr > SKIN_CR_MIN) & (cb < SKIN_CB_MAX)
        is_dark = (yy < SHADOW_Y_MAX) & (warm > SHADOW_WARM_MIN)
        ph, pw = photo.shape[:2]
        # 相对脸部参考：暖/橙/黄衣物也满足基础判据；取脸内（覆盖格中心）皮肤像素中位色度再限幅
        fi = np.flatnonzero(covered)
        xr = np.clip(gx.ravel()[fi], 0, pw - 1).astype(np.int32)
        yr = np.clip(gy.ravel()[fi], 0, ph - 1).astype(np.int32)
        rf = base_skin[yr, xr]
        if rf.sum() >= 6:
            wref = float(np.median(warm[yr[rf], xr[rf]]))
            cref = float(np.median(cb[yr[rf], xr[rf]]))
            is_skin = base_skin & (warm <= wref + SKIN_WARM_TOL) & (cb >= cref - SKIN_CB_TOL) & (warm >= wref - SKIN_WARM_DROP)
        else:
            is_skin = base_skin
        skin_frac = np.zeros((rows, cols))
        dark_frac = np.zeros((rows, cols))
        near = rr_idx >= jaw_row[None, :]     # 只算下颌行及以下（3×3 平滑只用到这些行）
        for iy in range(SKIN_SUB):
            oy = (iy + 0.5) / SKIN_SUB
            for ix in range(SKIN_SUB):
                ox = (ix + 0.5) / SKIN_SUB
                sx_, sy_ = _sub_xy(gx, gy, ox, oy)
                xi = np.clip(sx_.astype(np.int32), 0, pw - 1)
                yi = np.clip(sy_.astype(np.int32), 0, ph - 1)
                skin_frac += np.where(near, is_skin[yi, xi], 0)
                dark_frac += np.where(near, is_dark[yi, xi], 0)
        skin_frac /= SKIN_SUB * SKIN_SUB
        dark_frac /= SKIN_SUB * SKIN_SUB
        cell_px = max(np.hypot(gx[-1, 0] - gx[0, 0], gy[-1, 0] - gy[0, 0]) / max(rows - 1, 1), 1e-6)
        dark_rows = int(np.floor(DARK_BRIDGE_K * face_h_px / cell_px + 0.5))
        in_dark = (rr_idx > jaw_row[None, :]) & (rr_idx <= jaw_row[None, :] + dark_rows)
        pass_f = np.where(in_dark, np.maximum(skin_frac, dark_frac), skin_frac)
        pass_s = box3(pass_f)
        passable = below & (pass_s >= SKIN_THRESH) & (fg > 0.01)
        # 格中心颜色：米色/浅色衣物与皮肤色度接近，靠边界亮度/色度跃变阻断 BFS
        xi_c = np.clip(gx.astype(np.int32), 0, pw - 1)
        yi_c = np.clip(gy.astype(np.int32), 0, ph - 1)
        cy_ = yy[yi_c, xi_c]; ccb_ = cb[yi_c, xi_c]; ccr_ = cr[yi_c, xi_c]
        comp = np.zeros((rows, cols), dtype=bool)
        dq = deque()
        for c in face_cols:
            jr = int(jaw_row[c])
            for rr in range(jr + 1, min(rows, jr + 4)):
                if passable[rr, c] and not comp[rr, c]:
                    comp[rr, c] = True
                    dq.append((rr, c))
        while dq:
            rr, cc = dq.popleft()
            for dr, dc in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                r2, c2 = rr + dr, cc + dc
                if 0 <= r2 < rows and 0 <= c2 < cols and passable[r2, c2] and not comp[r2, c2]:
                    if (abs(cy_[r2, c2] - cy_[rr, cc]) > BLOCK_DY or
                            np.hypot(ccb_[r2, c2] - ccb_[rr, cc], ccr_[r2, c2] - ccr_[rr, cc]) > BLOCK_DC):
                        continue
                    comp[r2, c2] = True
                    dq.append((r2, c2))
        # 回填皮肤内小洞：~comp ∩ below 的 4 连通小块（≤ HOLE_MAX_CELLS 且贴 comp）并入 comp
        filled = np.zeros((rows, cols), dtype=bool)
        seen_h = np.zeros((rows, cols), dtype=bool)
        for r0 in range(rows):
            for c0 in range(cols):
                if comp[r0, c0] or not below[r0, c0] or seen_h[r0, c0]:
                    continue
                st = [(r0, c0)]; seen_h[r0, c0] = True; cells = []; nb_comp = False
                while st:
                    rr, cc = st.pop(); cells.append((rr, cc))
                    for dr, dc in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                        r2, c2 = rr + dr, cc + dc
                        if 0 <= r2 < rows and 0 <= c2 < cols:
                            if comp[r2, c2]:
                                nb_comp = True
                            elif below[r2, c2] and not seen_h[r2, c2]:
                                seen_h[r2, c2] = True; st.append((r2, c2))
                if nb_comp and len(cells) <= HOLE_MAX_CELLS:
                    for rr, cc in cells:
                        comp[rr, cc] = True
                        filled[rr, cc] = True
        # 皮肤边界覆盖率 AA：comp 的 2×2 邻域均值 → below_a = cov × fg（below 内）
        c0f = comp.astype(np.float64)
        cp = np.pad(c0f, ((0, 1), (0, 1)), mode="edge")
        skin_cov = 0.25 * (cp[:-1, :-1] + cp[:-1, 1:] + cp[1:, :-1] + cp[1:, 1:])
        below_a = np.where(below, skin_cov * fg, 0.0)
        below_extra = dict(comp=comp, skin_frac=skin_frac, pass_s=pass_s, dark_rows=dark_rows, filled=filled, passable=passable)
    else:
        below_a[below] = fg[below]
        comp = None
        below_extra = {}

    # ---- 4b) 耳朵：脸轮廓外侧耳带里的皮肤（含冷调阴影放宽）+ 深度前景 → 轮廓锚点接出 z ----
    if photo is not None and depth is not None:
        ear_yl0 = float(pts[127, 1]) * H - EAR_TOP_PAD_K * face_h_px
        ear_yl1 = float(pts[132, 1]) * H + EAR_BOT_PAD_K * face_h_px
        ear_yr0 = float(pts[356, 1]) * H - EAR_TOP_PAD_K * face_h_px
        ear_yr1 = float(pts[361, 1]) * H + EAR_BOT_PAD_K * face_h_px
        # 核心带 = 原纵向范围（耳根/耳甲，原判据）；上下扩展带（耳轮顶/耳垂）只用亮耳皮肤判据
        core_l0 = float(pts[127, 1]) * H - 0.02 * face_h_px
        core_l1 = float(pts[132, 1]) * H + 0.03 * face_h_px
        core_r0 = float(pts[356, 1]) * H - 0.02 * face_h_px
        core_r1 = float(pts[361, 1]) * H + 0.03 * face_h_px
        ylt = float(pts[127, 1]) * H; ylb = float(pts[132, 1]) * H
        yrt = float(pts[356, 1]) * H; yrb = float(pts[361, 1]) * H
        ear_max_hi = min(EAR_MAX_K * face_h_px, EAR_MAX_PX)
        ear_max_lo = min(EAR_MAX_LO_K * face_h_px, EAR_MAX_PX)
        ear_zone = np.zeros((rows, cols), dtype=bool)
        ear_core = np.zeros((rows, cols), dtype=bool)
        ear_side = np.zeros((rows, cols), dtype=np.int8)
        ear_z = np.zeros((rows, cols))
        for r in range(rows):
            # 行内面片边界（有覆盖格时用它当锚点；纯耳区框该行为空 → 退回 landmark 轮廓链）
            rc = np.nonzero(covered[r])[0]
            fcl = int(rc[0]) if rc.size else -1
            fcr = int(rc[-1]) if rc.size else -1
            for c in range(cols):
                if face[r, c] or below[r, c]:
                    continue
                y = float(gy[r, c])
                if (y < ear_yl0 and y < ear_yr0) or (y > ear_yl1 and y > ear_yr1):
                    continue
                x = float(gx[r, c])
                found = False
                side = 0
                if ear_yl0 <= y <= ear_yl1:
                    ear_max = ear_max_hi + (ear_max_lo - ear_max_hi) * float(np.clip(
                        ((y - ylt) / max(ylb - ylt, 1e-6) - EAR_TAPER_T0) / (EAR_TAPER_T1 - EAR_TAPER_T0), 0.0, 1.0))
                    if fcl >= 0:
                        if x < gx[r, fcl] and gx[r, fcl] - x <= ear_max:
                            zA = float(zface[r, fcl]); dA = float(dgrid[r, fcl])
                            found = True; side = -1
                    else:
                        lx, lz = _chain_at(pts, EAR_CHAIN_L, y)
                        if x < lx and lx - x <= ear_max:
                            zA = lz; dA = _warp_sample(depth, lx * (depth[1] / W), y * (depth[2] / H))
                            found = True; side = -1
                if not found and ear_yr0 <= y <= ear_yr1:
                    ear_max = ear_max_hi + (ear_max_lo - ear_max_hi) * float(np.clip(
                        ((y - yrt) / max(yrb - yrt, 1e-6) - EAR_TAPER_T0) / (EAR_TAPER_T1 - EAR_TAPER_T0), 0.0, 1.0))
                    if fcr >= 0:
                        if x > gx[r, fcr] and x - gx[r, fcr] <= ear_max:
                            zA = float(zface[r, fcr]); dA = float(dgrid[r, fcr])
                            found = True; side = 1
                    else:
                        rx, rz = _chain_at(pts, EAR_CHAIN_R, y)
                        if x > rx and x - rx <= ear_max:
                            zA = rz; dA = _warp_sample(depth, rx * (depth[1] / W), y * (depth[2] / H))
                            found = True; side = 1
                if not found or dA <= 1e-6:
                    continue
                ear_zone[r, c] = True
                ear_side[r, c] = side
                ear_core[r, c] = (side < 0 and core_l0 <= y <= core_l1) or (side > 0 and core_r0 <= y <= core_r1)
                fgE = float(np.clip((dgrid[r, c] - EAR_FG_LO * dA) / ((EAR_FG_HI - EAR_FG_LO) * dA), 0.0, 1.0))
                ear_fg[r, c] = fgE
                ear_z[r, c] = zA + fit_b * (dgrid[r, c] - dA)
        if ear_zone.any():
            core_px = is_skin | ((warm > EAR_WARM_MIN) & (yy > EAR_Y_MIN) & (yy < EAR_Y_MAX) & (cb < EAR_CB_MAX))
            if rf.sum() >= 6:
                lit_px = ((warm >= wref - EAR_LIT_WA) & (warm <= wref + EAR_LIT_WB)
                          & (cb <= cref + EAR_LIT_BC) & (cb >= cref - EAR_LIT_CBL)
                          & (yy >= EAR_LIT_Y0) & (yy <= EAR_LIT_Y1))
                rim_px = ((yy >= EAR_RIM_Y0) & (yy <= EAR_RIM_Y1) & (warm >= EAR_RIM_WMIN)
                          & (warm <= wref + EAR_RIM_WB) & (cb <= cref + EAR_RIM_BC)
                          & (cb >= cref - EAR_RIM_CBL))
                lit_px = lit_px | rim_px
            else:
                lit_px = (yy >= EAR_LIT_Y0) & (yy <= EAR_LIT_Y1)
            hit_core = np.zeros((rows, cols))
            hit_lit = np.zeros((rows, cols))
            for iy in range(SKIN_SUB):
                oy = (iy + 0.5) / SKIN_SUB
                for ix in range(SKIN_SUB):
                    ox = (ix + 0.5) / SKIN_SUB
                    sxs, sys_ = _sub_xy(gx, gy, ox, oy)
                    xi = np.clip(sxs.astype(np.int32), 0, pw - 1)
                    yi = np.clip(sys_.astype(np.int32), 0, ph - 1)
                    hit_core += np.where(ear_zone & ear_core, core_px[yi, xi], 0)
                    hit_lit += np.where(ear_zone, lit_px[yi, xi], 0)
            thr = SKIN_THRESH * SKIN_SUB * SKIN_SUB
            ear_comp = ear_zone & ((ear_core & (hit_core >= thr)) | (hit_lit >= thr)) & (ear_fg >= EAR_FG_MIN)
            # 远侧隐藏耳（侧脸）：一侧耳格数远少于另一侧 → 那是露出的脸颊轮廓，整侧剔除
            nl = int((ear_comp & (ear_side < 0)).sum())
            nr = int((ear_comp & (ear_side > 0)).sum())
            if nl > 0 and nr > 0:
                if nl < EAR_SIDE_MIN_K * nr:
                    ear_comp = ear_comp & (ear_side > 0)
                elif nr < EAR_SIDE_MIN_K * nl:
                    ear_comp = ear_comp & (ear_side < 0)
            # 耳朵边界 AA（同颈部 2×2 邻域均值）：ear_a = cov × 深度前景；耳格 z 从轮廓锚点续接
            ec = ear_comp.astype(np.float64)
            ep = np.pad(ec, ((0, 1), (0, 1)), mode="edge")
            ecov = 0.25 * (ep[:-1, :-1] + ep[:-1, 1:] + ep[1:, :-1] + ep[1:, 1:])
            ear_a = np.where(ear_zone, ecov * ear_fg, 0.0)
            ear_cells = int((ear_a > 0.002).sum())
            zall = np.where(ear_zone & (ecov > 0), ear_z, zall)

    # 脸/下颌/耳朵都没有覆盖 → 不可用；覆盖率把耳朵有效格计入（纯耳区贴花框也能走 3D 路径）
    if covered_count == 0 and ear_cells == 0:
        return None
    cov = (covered_count + ear_cells) / float(rows * cols)

    valid = ((face_a > 0.002) | (below_a > 0.002) | (ear_a > 0.002)) & np.isfinite(zall)
    zfill = fill_nearest(np.where(valid, zall, np.nan))

    # 网格像素尺寸（四条边平均，与 Kotlin 取四个映射角点一致）
    def edge(a, b):
        return float(np.hypot(a[0] - b[0], a[1] - b[1]))
    wpx = 0.5 * (edge((gx[0, 0], gy[0, 0]), (gx[0, -1], gy[0, -1])) +
                 edge((gx[-1, 0], gy[-1, 0]), (gx[-1, -1], gy[-1, -1])))
    hpx = 0.5 * (edge((gx[0, 0], gy[0, 0]), (gx[-1, 0], gy[-1, 0])) +
                 edge((gx[0, -1], gy[0, -1]), (gx[-1, -1], gy[-1, -1])))

    # 前景 z 平滑（全局）
    sigma_px = float(clamp(SIGMA_K * face_h_px, SIGMA_MIN_PX, SIGMA_MAX_PX))
    sig_x = sigma_px / max(wpx / (cols - 1), 1e-6)
    sig_y = sigma_px / max(hpx / (rows - 1), 1e-6)
    zs = blur2d_aniso(zfill, sig_y, sig_x)
    # 五官：眉/眼/鼻/唇凸包掩码（高斯羽化）+ 细节 z（轻平滑）→ 弧长斜率按掩码混合
    feat_hulls = _feature_hulls(pts)
    feat_raw = _feature_mask(gx, gy, feat_hulls)
    fsig_px = float(clamp(FEAT_SIGMA_K * face_h_px, FEAT_SIGMA_MIN_PX, FEAT_SIGMA_MAX_PX))
    fsig_x = fsig_px / max(wpx / (cols - 1), 1e-6)
    fsig_y = fsig_px / max(hpx / (rows - 1), 1e-6)
    z_det = blur2d_aniso(zfill, fsig_y, fsig_x)
    w_feat = np.clip(blur2d_aniso(feat_raw, fsig_y, fsig_x) * FEAT_GAIN, 0.0, 1.0)
    # 偏航比（鼻尖相对两侧脸缘，同 App faceYawRatio）：大侧脸关闭五官加深
    px_ = pts[:, 0] * W
    yaw_ratio = abs((px_[454] + px_[234] - 2.0 * px_[1]) / max(abs(px_[454] - px_[234]), 1e-9))
    feat_eff = 1.0 + (FEAT_DEPTH_GAIN - 1.0) * float(clamp((FEAT_YAW_HI - yaw_ratio) / (FEAT_YAW_HI - FEAT_YAW_LO), 0.0, 1.0))
    u, v = arc_from_z(gx, gy, zs, z_det, w_feat, feat_eff)

    # occ：脸内 = 覆盖率 × 朝向剔除；下颌 = 衣服/前景 alpha；耳朵 = 耳区 AA alpha；其余 0
    nl = np.linalg.norm(nrm, axis=-1)
    pl = np.linalg.norm(pos, axis=-1)
    facing = -np.sum(nrm * pos, axis=-1) / np.maximum(nl * pl, 1e-12)
    fgate = np.where(nl > 1e-9, np.clip(facing / FACING_EPS, 0.0, 1.0), 1.0)
    occ = np.where((face_a > 0.002) & np.isfinite(zall), face_a * fgate, np.maximum(below_a, ear_a))

    # 接触阴影：3×3 子采样抗锯齿（唇下 + 下颌）
    sh = np.zeros((rows, cols))
    band = float(clamp(JAW_K * face_h_px, JAW_BAND_MIN_PX, JAW_BAND_MAX_PX))
    lox, loy, lw = _lip_params(pts)
    sh_jaw_cc = np.zeros((rows, cols))
    for iy in range(SHADOW_SUB):
        oy = (iy + 0.5) / SHADOW_SUB
        for ix in range(SHADOW_SUB):
            ox = (ix + 0.5) / SHADOW_SUB
            sxs, sys_ = _sub_xy(gx, gy, ox, oy)
            sl = _lip_at(lox, loy, lw, sxs, sys_)
            if jaw_xc.size:
                inside = (sxs >= jaw_xc[0]) & (sxs <= jaw_xc[-1])
                jy = np.interp(sxs, jaw_xc, jaw_yc)
                tt = (sys_ - jy) / band
                sj = np.where(inside & (tt > 0) & (tt < 1), JAW_STR * np.clip(1.0 - tt, 0.0, 1.0) ** 1.5, 0.0)
            else:
                sj = np.zeros((rows, cols))
            sh += np.maximum(sl, sj)
            if iy == SHADOW_SUB // 2 and ix == SHADOW_SUB // 2:
                sh_jaw_cc = sj
    sh /= SHADOW_SUB * SHADOW_SUB
    # 五官阴影：①竖直投影（光从上方/前方：上方有更近的表面 → 本格变暗：眉→眼窝、鼻底、下唇下）
    #          ②凹陷 AO（z_det 比全局平滑更远 = 凹进去：眼窝）
    cell_px_y = float(np.hypot(gx[-1, 0] - gx[0, 0], gy[-1, 0] - gy[0, 0])) / max(rows - 1, 1)
    cast_px = float(clamp(CAST_K * face_h_px, CAST_MIN_PX, CAST_MAX_PX))
    cast_j = max(2, int(np.floor(cast_px / max(cell_px_y, 1e-6) + 0.5)))
    cast = np.zeros((rows, cols))
    for r in range(rows):
        for c in range(cols):
            if not valid[r, c]:
                continue
            z0 = z_det[r, c]
            best = 0.0
            for j in range(1, cast_j + 1):
                rr = r - j
                if rr < 0:
                    break
                if not valid[rr, c]:
                    continue
                dd = z0 - z_det[rr, c] - CAST_SLOPE * j * cell_px_y
                if dd > best:
                    best = dd
            cast[r, c] = min(1.0, best / CAST_DEPTH_PX) * CAST_MAX
    cast = box3(cast)
    ao = np.clip(np.maximum(0.0, z_det - zs) * AO_K, 0.0, AO_MAX) * w_feat
    feat_sh = np.maximum(cast, ao)
    sh = sh + feat_sh * (1.0 - sh)
    sh = np.where(valid, sh, 0.0)

    out = dict(cols=cols, rows=rows, gx=gx, gy=gy, pts=pts, tris=tris,
               z=z, nrm=nrm, pos=pos, covered=covered, cov=cov,
               face=face, face_a=face_a, below=below, below_a=below_a, valid=valid, fg=fg,
               jaw_row=jaw_row, face_cols=face_cols, jaw_cols=jaw_cols,
               zface=zface, zall=zall, zfill=zfill, zs=zs, z_det=z_det, w_feat=w_feat,
               u=u, v=v, occ=occ, sh=sh, sh_jaw=sh_jaw_cc, b=fit_b,
               ear_a=ear_a, ear_fg=ear_fg, ear_cells=ear_cells,
               face_h_px=face_h_px, band=band)
    out.update(below_extra)
    return out


def build(box=BOX, pts=None, depth=None, tris=None, photo="auto"):
    if pts is None:
        pts, (lw, lh) = load_pts()
        assert (lw, lh) == (W, H)
    if tris is None:
        tris = FW.load_tris()
    if depth is None:
        depth = FW.load_depth()
    if photo == "auto":
        photo = load_photo()
    x0, y0, x1, y1 = box
    cols, rows = grid_dims(x1 - x0, y1 - y0)
    gx, gy = np.meshgrid(np.linspace(x0, x1, cols), np.linspace(y0, y1, rows))
    return build_grid(gx, gy, pts, tris, depth, photo)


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


EAR_BOX = (135.0, 300.0, 260.0, 470.0)   # 左耳 + 左脸边混合框（5b 耳朵分支对拍）


def write_ear_golden():
    d = build(box=EAR_BOX)
    assert d["ear_cells"] > 100, f"ear cells {d['ear_cells']}"
    rgba = np.stack([d["u"], d["v"], d["occ"], d["sh"]], -1).astype("<f4")
    rgba.tofile(HERE / "fixtures" / "face_surface_ear_lut.bin")
    print(f"ear golden: {d['cols']}x{d['rows']} ({rgba.size * 4}B)  cov={d['cov']:.6f}  ear={d['ear_cells']}")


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
    face_a = d["face_a"]
    covered = d["face"]
    print(f"网格 {d['cols']}x{d['rows']}  覆盖 {d['cov']*100:.1f}%  "
          f"脸 {covered.mean()*100:.1f}% / 下颌 {d['below'].mean()*100:.1f}% / 裁掉 {(1-d['valid'].mean())*100:.1f}%")
    print(f"轮廓 AA: 部分覆盖 {(int(((face_a > 0.002) & (face_a < 0.998)).sum()))} 格  "
          f"下颌可见 {int((d['below_a'] > 0.002).sum())} 格  下颌阴影列 {len(d['jaw_cols'])}")
    if "comp" in d:
        comp = d["comp"]
        print(f"颈部连通域 {int(comp.sum())} 格  皮肤判据: 部分覆盖格 {int(((d['pass_s'] > 0.02) & (d['pass_s'] < SKIN_THRESH)).sum())}  "
              f"暗部桥接行 {d['dark_rows']}")
    print(f"u' {d['u'].min():.3f}..{d['u'].max():.3f}  v' {d['v'].min():.3f}..{d['v'].max():.3f}  "
          f"σ={clamp(SIGMA_K*d['face_h_px'], SIGMA_MIN_PX, SIGMA_MAX_PX):.1f}px  下颌带宽={d['band']:.1f}px  b={d['b']:.2f}px/深度")
    print(f"occ: 脸内 min={d['occ'][d['face']].min():.3f}  下颌 max={d['occ'][d['below']].max():.3f}  "
          f"裁掉区 max={d['occ'][~d['valid']].max() if (~d['valid']).any() else 0.0:.3f}")
    shv = d["sh"][d["valid"]]
    print(f"contact: valid 内 >0.05 占比 {(shv>0.05).mean()*100:.1f}%  max={shv.max():.3f}  "
          f"下颌 sh max={d['sh_jaw'].max():.3f}")

    write_golden(d)
    write_ear_golden()

    face = FW.load_face()
    out_grid = render_grid_lut(d, face, contact=True)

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
