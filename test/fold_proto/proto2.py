import math
import numpy as np
from proto import load, inside_quad, fit_plane, apply_plane, clip_line_to_quad, dist_point_line

def ransac_plane(x, y, z, tau, iters=800, seed=0):
    n = len(z)
    rng = np.random.default_rng(seed)
    best_mask = None
    best_cnt = 0
    for _ in range(iters):
        idx = rng.choice(n, 3, replace=False)
        c = fit_plane(x[idx], y[idx], z[idx])
        m = np.abs(z - apply_plane(c, x, y)) < tau
        cnt = int(m.sum())
        if cnt > best_cnt:
            best_cnt = cnt
            best_mask = m
    if best_mask is None or best_cnt < 3:
        return None, None
    c = fit_plane(x[best_mask], y[best_mask], z[best_mask])
    return c, best_mask

def two_plane_robust(x, y, z, tau, seed=0, rounds=12):
    c1, m1 = ransac_plane(x, y, z, tau, seed=seed)
    if c1 is None:
        return None
    rest = ~m1
    if rest.sum() < 5:
        return None
    c2, _ = ransac_plane(x[rest], y[rest], z[rest], tau, seed=seed + 1)
    if c2 is None:
        return None
    for _ in range(rounds):
        r1 = np.abs(z - apply_plane(c1, x, y))
        r2 = np.abs(z - apply_plane(c2, x, y))
        l1 = (r1 <= r2) & (r1 < tau)
        l2 = (r2 < r1) & (r2 < tau)
        if l1.sum() < 5 or l2.sum() < 5:
            return None
        c1 = fit_plane(x[l1], y[l1], z[l1])
        c2 = fit_plane(x[l2], y[l2], z[l2])
    r1 = np.abs(z - apply_plane(c1, x, y))
    r2 = np.abs(z - apply_plane(c2, x, y))
    l1 = (r1 <= r2) & (r1 < tau)
    l2 = (r2 < r1) & (r2 < tau)
    if l1.sum() < 5 or l2.sum() < 5:
        return None
    res = np.concatenate([r1[l1], r2[l2]])
    rms = float(np.sqrt(np.mean(res * res)))
    return dict(c1=c1, c2=c2, l1=l1, l2=l2, inl=l1 | l2, rms=rms,
                n1=int(l1.sum()), n2=int(l2.sum()))

def fit_quad(x, y, z, mask):
    A = np.stack([x * x, x * y, y * y, x, y, np.ones_like(x)], 1)
    A = A[mask]
    c, *_ = np.linalg.lstsq(A, z[mask], rcond=None)
    r = z - np.stack([x * x, x * y, y * y, x, y, np.ones_like(x)], 1) @ c
    return c, r

def quad_robust(x, y, z, tau, rounds=8):
    m = np.ones(len(z), bool)
    for _ in range(rounds):
        c, r = fit_quad(x, y, z, m)
        m2 = np.abs(r) < tau
        if m2.sum() < 10 or (m2 == m).all():
            m = m2
            break
        m = m2
    if m.sum() < 10:
        return None
    c, r = fit_quad(x, y, z, m)
    return float(np.sqrt(np.mean(r[m] ** 2))), float(m.mean())

def analyze2(name, dump, W, H, quad, gt=None, tau_frac=0.015):
    D = load(dump)
    dh, dw = D.shape
    qd = [(x * dw / W, y * dh / H) for x, y in quad]
    yy, xx = np.mgrid[0:dh, 0:dw]
    m = inside_quad(xx + 0.5, yy + 0.5, qd)
    X = (xx[m] + 0.5) * W / dw
    Y = (yy[m] + 0.5) * H / dh
    z = D[m]
    valid = z > 1e-3
    X, Y, z = X[valid], Y[valid], z[valid]
    n = len(z)
    ux = X / W - 0.5
    vy = Y / H - 0.5
    out = dict(name=name, n=n, nquad=int(m.sum()))
    if n < 50:
        out["fail"] = "few-valid"
        return out
    rng = float(np.percentile(z, 95) - np.percentile(z, 5))
    tau = max(tau_frac * rng, 0.006)
    c0, m0 = ransac_plane(ux, vy, z, tau)
    out["tau"] = tau
    if c0 is not None:
        r0 = np.abs(z - apply_plane(c0, ux, vy))
        out["cov1"] = float(m0.mean())
        out["rms1"] = float(np.sqrt(np.mean(r0[m0] ** 2)))
    qr = quad_robust(ux, vy, z, tau)
    if qr is not None:
        out["qrms"] = qr[0]
        out["qcov"] = qr[1]
    tp = two_plane_robust(ux, vy, z, tau)
    if tp is None:
        out["fail"] = "two-plane-none"
        return out
    c1, c2 = tp["c1"], tp["c2"]
    out["cov2"] = float(tp["inl"].mean())
    out["rms2"] = tp["rms"]
    out["pmin"] = float(min(tp["n1"], tp["n2"]) / max(1, tp["n1"] + tp["n2"]))
    A = c1[0] - c2[0]
    B = c1[1] - c2[1]
    C = c1[2] - c2[2]
    a_img = A / W
    b_img = B / H
    c_img = C - 0.5 * A - 0.5 * B
    out["gd"] = math.hypot(A, B)
    out["g1"] = math.hypot(c1[0], c1[1])
    out["g2"] = math.hypot(c2[0], c2[1])
    seg = clip_line_to_quad(a_img, b_img, c_img, quad)
    if seg is not None:
        qdiag = max(math.hypot(quad[i][0] - quad[j][0], quad[i][1] - quad[j][1])
                    for i in range(4) for j in range(i + 1, 4))
        out["seg"] = (seg[1], seg[2])
        out["lenf"] = seg[0] / qdiag
        if gt is not None:
            x1, y1, x2, y2 = gt
            ga = y1 - y2
            gb = x2 - x1
            gc = x1 * y2 - x2 * y1
            gn = math.hypot(a_img, b_img) * math.hypot(ga, gb)
            out["gt_d1"] = dist_point_line(seg[1][0], seg[1][1], ga, gb, gc)
            out["gt_d2"] = dist_point_line(seg[2][0], seg[2][1], ga, gb, gc)
            out["gt_ang"] = math.degrees(math.acos(min(1.0, abs(a_img * ga + b_img * gb) / max(gn, 1e-12))))
    return out
