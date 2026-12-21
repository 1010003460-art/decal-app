# -*- coding: utf-8 -*-
"""直线门禁原型：MoGe 点云拟合平面 → 用墙面两族真实直线的正交性自标定等效焦距 →
在平面方向空间里搜"哪条 3D 方向能解释照片直线" → 由两个结构方向在平面内摆贴花 3D 矩形并投影四角，
叠图 + 定量报告。只用点云定平面与位置，用照片直线定方向与焦距，不碰逐像素法线。

用法: python test/_line_gate.py [spec ...]
  spec = tag[@x0,y0,x1,y1][#peel]   # 可选 ROI 像素框 / 剥离前 peel 个主平面
  例: wall_crop   building@0,330,540,620   building@290,555,560,610
输出: test/line_gate/<spec>_overlay.png + report.json
"""
import os, sys, json, math
import numpy as np
import cv2
from PIL import Image

OUT = "test/line_gate"
os.makedirs(OUT, exist_ok=True)
DECAL = "test/decal.png"
G_ = 448  # MoGe 固定输入边长


# ---------- 数据 ----------
def load(tag):
    img = Image.open(f"test/{tag}.png").convert("RGB")
    W, H = img.size
    d = np.load(f"test/moge_probe/{tag}.npz")
    return np.asarray(img), W, H, d["pts"].astype(np.float64), d["msk"].astype(np.float64)


def grid_px(W, H):
    yy, xx = np.mgrid[0:G_, 0:G_]
    return (xx + 0.5) * W / G_, (yy + 0.5) * H / G_


# ---------- 点云自标定（焦距搜索的基准值）----------
def robust_lin(a, b):
    w = np.ones(len(a), bool)
    for _ in range(6):
        A = np.c_[a[w], np.ones(w.sum())]
        k, c = np.linalg.lstsq(A, b[w], rcond=None)[0]
        r = b - (k * a + c)
        s = 1.4826 * np.median(np.abs(r[w] - np.median(r[w]))) + 1e-6
        w = np.abs(r) < max(3 * s, 0.75)
    return k, c


def calibrate(pts, msk, W, H):
    px, py = grid_px(W, H)
    v = msk > 0.5
    X, Y, Z = pts[..., 0][v], pts[..., 1][v], pts[..., 2][v]
    ok = np.isfinite(X) & np.isfinite(Y) & np.isfinite(Z) & (Z > 1e-6)
    xz, yz = X[ok] / Z[ok], Y[ok] / Z[ok]
    fx, cx = robust_lin(xz, px[v][ok])
    fy, cy = robust_lin(yz, py[v][ok])
    err = np.hypot(cx + fx * xz - px[v][ok], cy + fy * yz - py[v][ok])
    return dict(fx=float(fx), fy=float(fy), cx=float(cx), cy=float(cy),
                med_err=float(np.median(err)), p90_err=float(np.percentile(err, 90)))


# ---------- 单平面 RANSAC + TLS（peel=k 剥离前 k 个主平面）----------
def fit_plane(pts, msk, tol_rel=0.006, iters=700, seed=7, peel=0, roi=None):
    v = (msk > 0.5)
    if roi is not None:
        gx, gy = grid_px(roi[4], roi[5])
        v = v & (gx >= roi[0]) & (gx <= roi[2]) & (gy >= roi[1]) & (gy <= roi[3])
    P_all = pts[v]
    good = np.all(np.isfinite(P_all), axis=1) & (P_all[:, 2] > 1e-6)
    P = P_all[good]
    idx_all = np.flatnonzero(v.ravel())[good]
    rng = np.random.RandomState(seed)
    alive = np.ones(len(P), bool)
    result = None
    for k in range(peel + 1):
        Q = P[alive]
        if len(Q) < 100:
            break
        Z = Q[:, 2]
        n_s = min(len(Q), 12000)
        S = Q[rng.choice(len(Q), n_s, replace=False)]
        best = None
        for _ in range(iters):
            i1, i2, i3 = rng.choice(n_s, 3, replace=False)
            p1, p2, p3 = S[i1], S[i2], S[i3]
            n = np.cross(p2 - p1, p3 - p1)
            nn = np.linalg.norm(n)
            if nn < 1e-9:
                continue
            n /= nn
            d = n @ p1
            if d < 0:
                n, d = -n, -d
            cnt = int(np.sum(np.abs(S @ n - d) / S[:, 2] < tol_rel))
            if best is None or cnt > best[0]:
                best = (cnt, n, d)
        _, n, d = best
        for _ in range(4):
            inl_q = np.abs(Q @ n - d) / Z < tol_rel
            R = Q[inl_q]
            c = R.mean(0)
            _, _, vt = np.linalg.svd(R - c, full_matrices=False)
            n = vt[2]
            d = n @ c
            if d < 0:
                n, d = -n, -d
        inl_alive = np.abs(P @ n - d) / P[:, 2] < tol_rel
        sel = alive & inl_alive
        res = np.abs(P[sel] @ n - d) / P[sel][:, 2]
        if k == peel:
            full = np.zeros(G_ * G_, bool)
            full[idx_all[sel]] = True
            result = dict(n=n, d=float(d), inl_full=full.reshape(G_, G_), tol=tol_rel,
                          cov=float(sel.sum() / good.sum()),
                          res_med=float(np.median(res)), res_p95=float(np.percentile(res, 95)),
                          tilt=float(np.degrees(np.arccos(min(1.0, abs(n[2]))))))
        alive &= ~inl_alive
    return result


def project(P, cal):
    return cal["cx"] + cal["fx"] * P[..., 0] / P[..., 2], cal["cy"] + cal["fy"] * P[..., 1] / P[..., 2]


def backproject(px, py, cal, pl):
    r = np.stack([(px - cal["cx"]) / cal["fx"], (py - cal["cy"]) / cal["fy"], np.ones_like(px)], -1)
    den = r @ pl["n"]
    t = pl["d"] / np.where(np.abs(den) < 1e-9, np.nan, den)
    return r * t[..., None]


# ---------- LSD 直线（过滤到平面掩码内；CLAHE 提亮白瓷砖缝这类弱线）----------
def detect_lines(img, W, H, mask, min_frac=0.65):
    gray = cv2.cvtColor(img, cv2.COLOR_RGB2GRAY)
    gray = cv2.createCLAHE(clipLimit=3.0, tileGridSize=(8, 8)).apply(gray)
    raw = cv2.createLineSegmentDetector(0).detect(gray)[0]
    if raw is None:
        return np.zeros((0, 5))
    segs = raw.reshape(-1, 4).astype(np.float64)
    L = np.hypot(segs[:, 2] - segs[:, 0], segs[:, 3] - segs[:, 1])
    keep = L >= max(12.0, 0.014 * max(W, H))
    segs, L = segs[keep], L[keep]
    out = []
    for (x1, y1, x2, y2), l in zip(segs, L):
        t = np.linspace(0, 1, 12)
        xs = x1 + (x2 - x1) * t
        ys = y1 + (y2 - y1) * t
        gx = np.clip((xs / W * G_).astype(int), 0, G_ - 1)
        gy = np.clip((ys / H * G_).astype(int), 0, G_ - 1)
        if mask[gy, gx].mean() >= min_frac:
            out.append([x1, y1, x2, y2, l])
    return np.array(out) if out else np.zeros((0, 5))


# ---------- 在平面方向空间搜索能解释照片直线的 3D 方向 ----------
def dir_errors(r_mid, s_dir, d3, cal):
    """每条线段在自身中点处，指向 d3 消失点的预测方向 与 实际线段方向 的夹角(度)。"""
    dz = d3[2]
    if abs(dz) > 1e-6:
        vp = np.array([cal["cx"] + cal["fx"] * d3[0] / dz, cal["cy"] + cal["fy"] * d3[1] / dz])
        u = vp[None, :] - r_mid
        u = u / (np.linalg.norm(u, axis=1, keepdims=True) + 1e-12)
    else:
        u = np.tile(np.array([cal["fx"] * d3[0], cal["fy"] * d3[1]]), (len(r_mid), 1))
        u = u / (np.linalg.norm(u, axis=1, keepdims=True) + 1e-12)
    c = np.clip(np.abs(np.sum(u * s_dir, axis=1)), 0, 1)
    return np.degrees(np.arccos(c))


def search_family(mid, sdir, wlen, cal, basis, exclude=None, ortho_only=False, sigma=2.0, deg=0.5):
    """φ∈[0,π) 网格搜索 + 细化：d3 = cosφ*e1 + sinφ*e2。返回 (d3, φ, errs)。
    ortho_only=True 时只取与 exclude 方向接近垂直(±15°)的候选（矩形墙面两族结构线正交）。"""
    phis = np.arange(0, 180, deg)
    best = (-1, None)
    for ph in phis:
        if exclude is not None:
            dd = abs(((ph - exclude + 90) % 180) - 90)  # 0=同向, 90=垂直
            if (dd < 75) if ortho_only else (dd < 30):
                continue
        a = np.radians(ph)
        d3 = np.cos(a) * basis[0] + np.sin(a) * basis[1]
        e = dir_errors(mid, sdir, d3, cal)
        sc = float(np.sum(wlen * np.exp(-0.5 * (e / sigma) ** 2)))
        if sc > best[0]:
            best = (sc, ph)
    ph = best[1]
    for step in (0.1, 0.02):
        for dph in (-step, step):
            a = np.radians(ph + dph)
            d3 = np.cos(a) * basis[0] + np.sin(a) * basis[1]
            e = dir_errors(mid, sdir, d3, cal)
            sc = float(np.sum(wlen * np.exp(-0.5 * (e / sigma) ** 2)))
            if sc > best[0]:
                best = (sc, ph + dph)
        ph = best[1]
    a = np.radians(ph)
    d3 = np.cos(a) * basis[0] + np.sin(a) * basis[1]
    return d3, ph, dir_errors(mid, sdir, d3, cal)


# ---------- 主流程 ----------
def run(spec):
    tag, _, pk = spec.partition("#")
    peel = int(pk) if pk else 0
    roi = None
    if "@" in tag:
        tag, rtxt = tag.split("@", 1)
        roi = tuple(float(x) for x in rtxt.split(","))  # x0,y0,x1,y1
    img, W, H, pts, msk = load(tag)
    if roi is not None:
        roi = roi + (float(W), float(H))
    cal0 = calibrate(pts, msk, W, H)
    pl0 = fit_plane(pts, msk, peel=peel, roi=roi)
    if pl0 is None:
        return dict(tag=spec, error="no plane", checks={}, **{"pass": False})
    n0, d0 = pl0["n"], pl0["d"]
    # ---- 面区域掩码：容差放到 1.5%（MoGe 在平面内有 1% 量级渐变）→ 小闭运算补反光孔 →
    #      减掉明显更近的前景（灯柱等 rr<-0.02）→ 只留够大的连通块 ----
    Pv = pts.astype(np.float64)
    Zv = Pv[..., 2]
    valid = (msk > 0.5) & np.all(np.isfinite(Pv), -1) & (Zv > 1e-6)
    rr = np.full(Zv.shape, np.nan)
    rr[valid] = (Pv[valid] @ n0 - d0) / Zv[valid]
    base = valid & np.isfinite(rr) & (np.abs(rr) < 0.015)
    surf = cv2.morphologyEx(base.astype(np.uint8), cv2.MORPH_CLOSE, np.ones((11, 11), np.uint8)) > 0
    occ = valid & np.isfinite(rr) & (rr < -0.02)
    occ = cv2.dilate(occ.astype(np.uint8), np.ones((3, 3), np.uint8)) > 0
    surf &= ~occ
    nlab0, labels0, stats0, _ = cv2.connectedComponentsWithStats(surf.astype(np.uint8), 8)
    keep0 = [i for i in range(1, nlab0) if stats0[i, cv2.CC_STAT_AREA] >= 200]
    reg_cells = int(max([stats0[i, cv2.CC_STAT_AREA] for i in keep0], default=0))
    surf = np.isin(labels0, keep0)
    cov_mask = surf
    corner_mask = cv2.dilate(cov_mask.astype(np.uint8), np.ones((5, 5), np.uint8)) > 0
    S_out = spec.replace("#", "_").replace("@", "_roi_").replace(",", "_")

    segs = detect_lines(img, W, H, cov_mask)
    if len(segs) < 4:
        print(f"[{spec}] too few lines in plane mask: {len(segs)}")
        return dict(tag=spec, error=f"too few lines: {len(segs)}", checks={}, **{"pass": False})
    mid = (segs[:, :2] + segs[:, 2:4]) / 2
    sdir = np.stack([segs[:, 2] - segs[:, 0], segs[:, 3] - segs[:, 1]], 1)
    sdir = sdir / (np.linalg.norm(sdir, axis=1, keepdims=True) + 1e-12)
    wlen = segs[:, 4]

    def frame(a):
        """等效焦距 a*cal0 下的：平面法线/距离、相机内参、平面内正交基。
        P' = (X/a, Y/a, Z) 与原投影完全一致；只有 3D 夹角随 a 变。"""
        m = np.array([a * n0[0], a * n0[1], n0[2]])
        nm = np.linalg.norm(m)
        n = m / nm
        cal = dict(cal0)
        cal["fx"] = cal0["fx"] * a
        cal["fy"] = cal0["fy"] * a
        e1 = np.cross(n, [0, 0, 1.0])
        if np.linalg.norm(e1) < 1e-6:
            e1 = np.cross(n, [0, 1.0, 0])
        e1 /= np.linalg.norm(e1)
        e2 = np.cross(n, e1)
        return n, d0 / nm, cal, (e1, e2)

    def two_families(a, deg):
        n, d, cal, basis = frame(a)
        dA, phA, errA = search_family(mid, sdir, wlen, cal, basis, deg=deg)
        dB, phB, errB = search_family(mid, sdir, wlen, cal, basis, exclude=phA, ortho_only=True, deg=deg)
        ortho = float(np.degrees(np.arccos(np.clip(abs(dA @ dB), 0, 1))))
        return dA, phA, errA, dB, phB, errB, ortho

    # ---- 焦距自标定：选等效焦距 a，使照片里两族结构直线在 3D 中趋于正交（且两族支持足够）----
    cand = []
    for a in np.arange(0.55, 1.451, 0.05):
        dA, phA, errA, dB, phB, errB, ortho = two_families(a, 1.0)
        nA, nB = int((errA < 3).sum()), int((errB < 3).sum())
        if nA >= 3 and nB >= 3:
            cand.append(((nA + nB) * math.exp(-0.5 * ((ortho - 90) / 3.0) ** 2), float(a)))
    a_best = 1.0
    if cand:
        a0 = max(cand)[1]
        fine = []
        for a in np.arange(max(0.5, a0 - 0.05), min(1.5, a0 + 0.0501), 0.01):
            dA, phA, errA, dB, phB, errB, ortho = two_families(a, 1.0)
            nA, nB = int((errA < 3).sum()), int((errB < 3).sum())
            if nA >= 3 and nB >= 3:
                fine.append(((nA + nB) * math.exp(-0.5 * ((ortho - 90) / 3.0) ** 2), float(a)))
        a_best = max(fine)[1] if fine else a0

    n, d, cal, basis = frame(a_best)
    pl = dict(pl0)
    pl["n"], pl["d"] = n, d
    pl["tilt"] = float(np.degrees(np.arccos(min(1.0, abs(n[2])))))
    dA, phA, errA, dB, phB, errB, ortho = two_families(a_best, 0.25)

    p1 = backproject(segs[:, 0], segs[:, 1], cal, pl)
    p2 = backproject(segs[:, 2], segs[:, 3], cal, pl)
    ok = np.all(np.isfinite(p1), 1) & np.all(np.isfinite(p2), 1)
    segs, p1, p2 = segs[ok], p1[ok], p2[ok]
    mid, sdir, wlen = mid[ok], sdir[ok], wlen[ok]
    errA, errB = errA[ok], errB[ok]

    def fam(err):
        m = err < 3.0
        ang = err[m]
        pxerr = wlen[m] * np.tan(np.radians(ang))
        return m, dict(count=int(m.sum()), len_px=float(wlen[m].sum()), n_total=int(len(wlen)),
                       ang_med=float(np.median(ang)) if m.any() else None,
                       ang_p90=float(np.percentile(ang, 90)) if m.any() else None,
                       px_med=float(np.median(pxerr)) if m.any() else None,
                       px_p90=float(np.percentile(pxerr, 90)) if m.any() else None)

    maskA, fA = fam(errA)
    maskB, fB = fam(errB)
    maskA &= errA <= errB
    maskB &= errB < errA

    # 正交化后的贴花轴：U 朝右、V 朝上
    c0 = p1.mean(0)

    def screen_vec(dv):
        q = project(c0 + dv * 0.05, cal)
        q0 = project(c0, cal)
        v = np.array([float(q[0] - q0[0]), float(q[1] - q0[1])])
        return v / (np.linalg.norm(v) + 1e-12)

    swapped = screen_vec(dA)[0] ** 2 < screen_vec(dB)[0] ** 2
    if not swapped:
        U3, Vraw = dA, dB
    else:
        U3, Vraw = dB, dA
    if screen_vec(U3)[0] < 0:
        U3 = -U3
    if Vraw @ U3 < 0:
        Vraw = -Vraw
    V3 = Vraw - (Vraw @ U3) * U3
    V3 /= np.linalg.norm(V3)
    if screen_vec(V3)[1] > 0:
        V3 = -V3

    # 贴花轴与两族直线的真实偏差（按最终正交轴 U3/V3 计，而不是各自原始方向）
    eU = dir_errors(mid, sdir, U3, cal)
    eV = dir_errors(mid, sdir, V3, cal)
    maskU, maskV = (maskB, maskA) if swapped else (maskA, maskB)

    def axis_stat(m, err):
        m = m & (err < 6.0)
        ang = err[m]
        pxerr = wlen[m] * np.tan(np.radians(ang))
        return dict(count=int(m.sum()),
                    ang_med=float(np.median(ang)) if m.any() else None,
                    ang_p90=float(np.percentile(ang, 90)) if m.any() else None,
                    px_med=float(np.median(pxerr)) if m.any() else None,
                    px_p90=float(np.percentile(pxerr, 90)) if m.any() else None)

    axU = axis_stat(maskU, eU)
    axV = axis_stat(maskV, eV)

    # ---- 贴花 3D 矩形：在平面内点区域里找「能放下的最大贴花比例矩形」----
    # 之前是 UV 外接框居中 + 失败就缩，结果框跑到面外/跨到台沿和灯柱上、缩得太小；
    # 现改为：把平面内点栅格化到 UV，腐蚀留边后求给定长宽比的最大内接矩形（积分图判定 + 距离变换选最靠内位置）。
    dec = Image.open(DECAL)
    dw, dh = dec.size
    asp = dw / dh
    ptsa = pts * np.array([1.0 / a_best, 1.0 / a_best, 1.0])

    Ps = ptsa[surf]
    Ps = Ps[np.all(np.isfinite(Ps), 1)]
    Uv = (Ps - c0) @ U3
    Vv = (Ps - c0) @ V3
    u0, u1 = np.percentile(Uv, [1, 99])
    v0, v1 = np.percentile(Vv, [1, 99])
    w0, h0 = u1 - u0, v1 - v0
    cell = max(w0, h0) / 260.0
    GW = int(np.ceil(w0 / cell)) + 3
    GH = int(np.ceil(h0 / cell)) + 3
    gu = np.round((Uv - u0) / cell).astype(int) + 1
    gv = np.round((Vv - v0) / cell).astype(int) + 1
    inb = (gu >= 0) & (gu < GW) & (gv >= 0) & (gv < GH)
    uvm = np.zeros((GH, GW), np.uint8)
    uvm[gv[inb], gu[inb]] = 1
    uvm = cv2.morphologyEx(uvm, cv2.MORPH_CLOSE, np.ones((3, 3), np.uint8))

    # 留边：约 1% 面尺寸（至少 2 格），四边不贴面边界
    mcell = max(2, int(round(0.012 * max(GW, GH))))
    er = cv2.erode(uvm, np.ones((2 * mcell + 1, 2 * mcell + 1), np.uint8))
    D = cv2.distanceTransform(er, cv2.DIST_L2, 5)
    ii = np.zeros((GH + 1, GW + 1), np.int32)
    ii[1:, 1:] = np.cumsum(np.cumsum(er.astype(np.int32), 0), 1)

    best = None
    for ws in range(GW, 7, -1):
        hs = int(round(ws / asp))
        if hs < 6 or hs > GH:
            continue
        s_rect = ii[hs:, ws:] - ii[:-hs, ws:] - ii[hs:, :-ws] + ii[:-hs, :-ws]
        ys, xs = np.where(s_rect == ws * hs)
        if len(ys) == 0:
            continue
        cyc = np.clip((ys + hs / 2.0).astype(int), 0, GH - 1)
        cxc = np.clip((xs + ws / 2.0).astype(int), 0, GW - 1)
        k = int(np.argmax(D[cyc, cxc]))
        best = (ws, hs, int(xs[k]), int(ys[k]), float(D[cyc[k], cxc[k]]))
        break

    if best is None:
        print(f"[{spec}] no inscribed decal rect in surface (uv {GW}x{GH})")
        return dict(tag=spec, error="no inscribed rect", checks={}, **{"pass": False})
    ws_b, hs_b, rx, ry, rdist = best
    # 栅格索引 k ↔ U = u0 + (k-1)*cell （见上面 gu/gv 的映射），矩形占格 rx..rx+ws_b-1
    U_lo = u0 + (rx - 1) * cell
    U_hi = u0 + (rx + ws_b - 2) * cell
    V_lo = v0 + (ry - 1) * cell
    V_hi = v0 + (ry + hs_b - 2) * cell
    rect_uv = np.array([[U_lo, V_hi], [U_hi, V_hi], [U_hi, V_lo], [U_lo, V_lo]])
    P4 = c0 + rect_uv[:, :1] * U3 + rect_uv[:, 1:2] * V3
    qx, qy = project(P4, cal)
    quad = np.stack([qx, qy], 1)
    s = float(ws_b * cell / max(w0, h0, 1e-9))
    rep_uv = dict(rect_cells=[ws_b, hs_b], margin_cells=mcell, center_dist_cells=round(rdist, 2))

    # 覆盖率按真实面掩码（不是凸包）量：surf 已在 448 网格上
    surf_grid = surf

    def area_cov(q):
        m = cv2.fillPoly(np.zeros((G_, G_), np.uint8), [np.round(q * [G_ / W, G_ / H]).astype(np.int32)], 1) > 0
        return float((m & surf_grid).sum() / max(m.sum(), 1))

    def corners_on_plane(q):
        # 四角在 UV 栅格里必须落在腐蚀后的面区域内（与内接矩形同一套判据）
        ok = True
        for U, V in rect_uv:
            gy = int(round((V - v0) / cell)) + 1
            gx = int(round((U - u0) / cell)) + 1
            ok = ok and (0 <= gy < GH and 0 <= gx < GW and er[gy, gx] > 0)
        return bool(ok)

    margin = 0.015 * min(W, H)
    cover = area_cov(quad)
    qmask = cv2.fillPoly(np.zeros((G_, G_), np.uint8), [np.round(quad * [G_ / W, G_ / H]).astype(np.int32)], 1) > 0
    occ_hit = float((qmask & occ).sum() / max(qmask.sum(), 1))
    inside = bool(np.all((quad[:, 0] >= margin) & (quad[:, 0] <= W - margin) &
                         (quad[:, 1] >= margin) & (quad[:, 1] <= H - margin)))
    c_on = corners_on_plane(quad)
    elen = [round(float(np.hypot(*(quad[(i + 1) % 4] - quad[i]))), 1) for i in range(4)]

    rep = dict(tag=spec, size=[W, H],
               cal={k: round(v, 3) for k, v in cal0.items()},
               focal=dict(a=round(a_best, 3), fx=round(cal["fx"], 1), fy=round(cal["fy"], 1),
                          fov_x_deg=round(float(np.degrees(2 * np.arctan(W / (2 * cal["fx"])))), 1),
                          ortho_after=round(ortho, 1)),
               plane=dict(n=[round(float(x), 4) for x in n], d=round(float(d), 3),
                          tilt=round(pl["tilt"], 1), cov=round(pl0["cov"], 3),
                          region_cells=reg_cells,
                          res_med=round(pl0["res_med"], 4), res_p95=round(pl0["res_p95"], 4),
                          tol=pl0["tol"]),
               lines=dict(total=int(len(wlen)), famA=fA, famB=fB, ortho_deg=round(ortho, 2)),
               decal=dict(aspect=round(asp, 3), scale=round(float(s), 3), quad=quad.round(1).tolist(),
                          edge_px=elen, in_image=inside, corners_on_plane=c_on,
                          area_inlier_cov=round(cover, 3), occluder_cov=round(occ_hit, 3),
                          uv=rep_uv, axU=axU, axV=axV))
    checks = {
        "plane_region>=8000": reg_cells >= 8000,
        "plane_res_p95<=0.015": pl0["res_p95"] <= 0.015,
        "tilt in [5,60]": 5 <= pl["tilt"] <= 60,
        "two_families": fA["count"] >= 5 and fB["count"] >= 3,
        "ortho_err<=3deg": abs(ortho - 90) <= 3,
        "decal_edge_ang_p90<=3deg": max(axU["ang_p90"] or 99, axV["ang_p90"] or 99) <= 3.0,
        "decal_edge_px_med<=1.5px": max(axU["px_med"] or 99, axV["px_med"] or 99) <= 1.5,
        "quad_in_image": inside,
        "corners_on_plane": c_on,
        "area_cov>=0.85": cover >= 0.85,
        "no_occluder<=0.02": occ_hit <= 0.02,
    }
    rep["checks"] = {k: bool(v) for k, v in checks.items()}
    rep["pass"] = bool(all(checks.values()))
    if not os.environ.get("GATE_QUIET"):
        print(json.dumps(rep, ensure_ascii=False, indent=1))

    # ---- 叠图（2x）：贴花按四角透视贴 + 四角框 + 两族直线 ----
    S = 2
    base = Image.fromarray(img).resize((W * S, H * S), Image.BICUBIC).convert("RGBA")
    arr = np.asarray(base).copy()
    for m, col in ((maskA, (255, 64, 200, 255)), (maskB, (64, 170, 255, 255))):
        for i in np.where(m)[0]:
            x1, y1, x2, y2 = segs[i, :4]
            cv2.line(arr, (int(x1 * S), int(y1 * S)), (int(x2 * S), int(y2 * S)), col, 1, cv2.LINE_AA)
    base = Image.fromarray(arr)
    dst = np.float32(quad * S).reshape(4, 2)
    M = cv2.getPerspectiveTransform(np.float32([[0, 0], [dw, 0], [dw, dh], [0, dh]]), dst)
    warped = cv2.warpPerspective(np.asarray(dec.convert("RGBA")), M, base.size, flags=cv2.INTER_AREA)
    wa = warped[..., 3:4].astype(np.float32) / 255.0 * 0.92
    bar = np.asarray(base).astype(np.float32).copy()
    bar[..., :3] = bar[..., :3] * (1 - wa) + warped[..., :3] * wa
    arr = np.clip(bar, 0, 255).astype(np.uint8)
    pts_draw = (quad * S).astype(np.int32)
    cv2.polylines(arr, [pts_draw], True, (0, 235, 235, 255), 2, cv2.LINE_AA)
    for p in pts_draw:
        cv2.circle(arr, tuple(int(v) for v in p), 6, (0, 235, 235, 255), -1, cv2.LINE_AA)
        cv2.circle(arr, tuple(int(v) for v in p), 6, (10, 10, 10, 255), 1, cv2.LINE_AA)
    Image.fromarray(arr).save(f"{OUT}/{S_out}_overlay.png")
    return rep


def run_auto(tag, max_peel=5):
    """整图自动模式：逐个剥离主平面，全部门禁都过了的候选里挑贴花最大的那个；
    一个都没过就返回 error（调用方保留默认框）。"""
    cands = []
    for k in range(max_peel):
        sp = f"{tag}#{k}"
        try:
            r = run(sp)
        except Exception as e:
            r = {"error": str(e)}
        if r.get("error") == "no plane":
            break
        if r.get("pass"):
            d = r["decal"]
            cands.append((d["edge_px"][0] * d["edge_px"][1], k, r))
    if not cands:
        return dict(tag=tag, error="no passing plane", checks={}, **{"pass": False})
    _, k, r = max(cands, key=lambda t: t[0])
    src, dst = f"{OUT}/{tag}_{k}_overlay.png", f"{OUT}/{tag}_overlay.png"
    if os.path.exists(src):
        Image.open(src).save(dst)
    r["tag"] = tag
    r["auto_peel"] = k
    return r


if __name__ == "__main__":
    specs = sys.argv[1:] or ["wall_crop", "building"]
    summary = {}
    for sp in specs:
        try:
            if "@" in sp or "#" in sp:
                summary[sp] = run(sp)
            else:
                summary[sp] = run_auto(sp)
        except Exception as e:
            import traceback
            traceback.print_exc()
            summary[sp] = {"error": str(e)}
    with open(f"{OUT}/report.json", "w", encoding="utf-8") as f:
        json.dump(summary, f, ensure_ascii=False, indent=1)
    print("\n=== 汇总 ===")
    for t, r in summary.items():
        if "error" in r:
            print(t, "ERROR", r["error"])
            continue
        bad = [k for k, v in r["checks"].items() if not v]
        print(f"{t}: {'PASS' if r['pass'] else 'FAIL ' + ','.join(bad)}")
