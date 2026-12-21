# -*- coding: utf-8 -*-
"""MoGe-2 输出分析：法线聚类分面 + 各面点云平面残差，对比现有 DA2 深度拟合。"""
import numpy as np
from PIL import Image

OUT = "test/moge_probe"


def kmeans_sphere(n, k=6, iters=40):
    rng = np.random.RandomState(3)
    c = n[rng.choice(len(n), k, replace=False)].copy()
    lab = np.zeros(len(n), np.int32)
    for _ in range(iters):
        s = n @ c.T
        lab = s.argmax(1)
        for j in range(k):
            m = lab == j
            if m.any():
                v = n[m].mean(0)
                c[j] = v / max(np.linalg.norm(v), 1e-9)
    return lab, c


def run(tag):
    d = np.load(f"{OUT}/{tag}.npz")
    pts, nrm, msk = d["pts"], d["nrm"], d["msk"]
    W, H = d["size"]
    Hh, Ww = msk.shape
    valid = msk > 0.5
    n = nrm[valid] / np.maximum(np.linalg.norm(nrm[valid], axis=1, keepdims=True), 1e-9)
    lab, c = kmeans_sphere(n, k=6)
    print(f"\n=== {tag} {W}x{H}  mask={valid.mean():.2f}  valid={valid.sum()} ===")
    full = np.full(msk.shape, -1, np.int32)
    full[valid] = lab
    # 按占比排序输出各簇：均值法线、朝向角、与该面点云拟合残差
    P = pts[valid]
    stats = []
    for j in range(len(c)):
        m = lab == j
        if m.sum() < 0.02 * len(lab):
            continue
        v = c[j]
        # 统一朝相机（nz<0）
        if v[2] > 0:
            v = -v
        tilt = np.degrees(np.arccos(min(1.0, abs(v[2]))))
        pj = P[m]
        # 平面拟合 aX+bY+cZ = 1
        A = pj.astype(np.float64)
        try:
            abc, *_ = np.linalg.lstsq(A, np.ones(len(A)), rcond=None)
            res = np.abs(A @ abc - 1) / max(np.linalg.norm(abc), 1e-12)
            rms = np.median(np.abs(res)) / max(np.median(pj[:, 2]), 1e-9)
        except Exception:
            rms = float("nan")
        stats.append((m.sum() / len(lab), j, v, tilt, rms, m.mean()))
    stats.sort(reverse=True)
    for frac, j, v, tilt, rms, _ in stats:
        print(f"  cluster {j}: {frac*100:5.1f}%  n=({v[0]:+.2f},{v[1]:+.2f},{v[2]:+.2f})  tilt={tilt:5.1f}deg  plane_rms/Z={rms:.4f}")
    # 彩色分面图
    cmap = [(230, 60, 60), (60, 200, 90), (70, 120, 240), (240, 200, 50), (200, 80, 220), (60, 210, 210)]
    vis = np.zeros((Hh, Ww, 3), np.uint8)
    for idx, (_, j, *_rest) in enumerate(stats):
        vis[full == j] = cmap[idx % len(cmap)]
    Image.fromarray(vis).resize((W, H), Image.NEAREST).save(f"{OUT}/{tag}_planes.png")
    # 中心像素簇 & 占比最大簇是否同一面
    cu, cv = int(Ww * 0.5), int(Hh * 0.55)
    print(f"  center(50%,55%) cluster={full[cv, cu]}  valid={valid[cv, cu]}")
    # 法线朝相机俯仰/偏航（相对相机轴）
    mv = n.mean(0)
    mv /= np.linalg.norm(mv)
    if mv[2] > 0:
        mv = -mv
    print(f"  overall mean normal=({mv[0]:+.3f},{mv[1]:+.3f},{mv[2]:+.3f})  tilt={np.degrees(np.arccos(abs(mv[2]))):.1f}deg")


if __name__ == "__main__":
    import sys
    for t in sys.argv[1:] or ["wall_crop", "building", "bottle", "face"]:
        run(t)
