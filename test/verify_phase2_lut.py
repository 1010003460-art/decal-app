"""Phase 2/4 校验：Android 运行时 LUT（adb 导出 warp_dump.bin）与 Python 镜像逐格对拍。

用法：python test/verify_phase2_lut.py --dump test/android_probe/phase2/warp_dump.bin \
        --corners 134,406,554,406,554,616,134,616 --box 0.5,0.5,0.3,0.1992,0.0
推荐用 --hu 0.30 --aspect 1.5390625（App 的 decalAspect）：由 corners 精确求 half。
日志 box 只印 4 位小数；half 差 2e-5 就会让三角缝/轮廓边界约 14 格翻面（occ 差 1.0）。
"""
import argparse
import pathlib
import struct
import sys

import numpy as np

HERE = pathlib.Path(__file__).parent
sys.path.insert(0, str(HERE))
import face_warp as FW          # noqa: E402
import surface_lut as SL        # noqa: E402
import warp_lut as WL           # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dump", required=True)
    ap.add_argument("--corners", required=True, help="8 个数：左上/右上/右下/左下（图像像素）")
    ap.add_argument("--box", help="center.x,center.y,halfW,halfH,rot(度)")
    ap.add_argument("--hu", type=float, help="若给：按 App 同公式由 corners 求单应 + hu 算精确 half（中心 0.5,0.5 rot 0）")
    ap.add_argument("--aspect", type=float, default=1.0, help="配合 --hu：贴花高宽比（App 的 decalAspect）")
    a = ap.parse_args()

    raw = open(a.dump, "rb").read()
    cols, rows = struct.unpack(">ii", raw[:8])   # DataOutputStream 大端
    lut = np.frombuffer(raw[8:], dtype=">f4").reshape(rows, cols, 4)
    print(f"dump {cols}x{rows}  u=[{lut[...,0].min():.4f},{lut[...,0].max():.4f}] "
          f"v=[{lut[...,1].min():.4f},{lut[...,1].max():.4f}] "
          f"occ=[{lut[...,2].min():.4f},{lut[...,2].max():.4f}] "
          f"sh=[{lut[...,3].min():.4f},{lut[...,3].max():.4f}]")

    cv = [float(v) for v in a.corners.split(",")]
    assert len(cv) == 8
    Hm = WL.dlt([(cv[0], cv[1]), (cv[2], cv[3]), (cv[4], cv[5]), (cv[6], cv[7])])
    rot = 0.0
    if a.hu is not None:
        # 与 App 完全相同：Homography.solve(corners) → jacobian(0.5,0.5) → decalHalf(hu, ju, jv, aspect, 0.46)
        # --box 日志只印 4 位小数，0.00002 的 half 误差在三角缝处就能翻格；这里精确算
        def mp(px, py):
            q = Hm @ np.array([px, py, 1.0])
            return q[0] / q[2], q[1] / q[2]
        e = 1e-3
        p0 = mp(0.5, 0.5); p1 = mp(0.5 + e, 0.5); p2 = mp(0.5, 0.5 + e)
        ju = max(1e-6, float(np.hypot(p1[0] - p0[0], p1[1] - p0[1])) / e)
        jv = max(1e-6, float(np.hypot(p2[0] - p0[0], p2[1] - p0[1])) / e)
        ratio = ju / jv * a.aspect
        hw, hh = a.hu, a.hu * ratio
        if ratio > 1:
            hw, hh = a.hu / ratio, a.hu
        if max(hw, hh) > 0.46:
            f = 0.46 / max(hw, hh)
            hw *= f; hh *= f
        center, half = (0.5, 0.5), (hw, hh)
        print(f"exact half=({hw:.12f},{hh:.12f}) from hu={a.hu} aspect={a.aspect}")
    else:
        if not a.box:
            raise SystemExit("需要 --box 或 --hu")
        bx = [float(v) for v in a.box.split(",")]
        center = (bx[0], bx[1])
        half = (bx[2], bx[3])
        rot = bx[4]
    W, H = FW.IMG_W, FW.IMG_H

    # 网格尺寸：与 FaceSurface.lut 第 0 步同口径（贴花框四角经 hMat 映射后的平均边长 → gridDims）
    ca, sa = np.cos(np.radians(rot)), np.sin(np.radians(rot))

    def mapy(px, py):
        q = Hm @ np.array([px, py, 1.0])
        return q[0] / q[2], q[1] / q[2]

    def dist(p, q):
        return float(np.hypot(p[0] - q[0], p[1] - q[1]))
    bc = [mapy(center[0] + ca * ex - sa * ey, center[1] + sa * ex + ca * ey)
          for ex, ey in ((-half[0], -half[1]), (half[0], -half[1]), (-half[0], half[1]), (half[0], half[1]))]
    wpx = 0.5 * (dist(bc[0], bc[1]) + dist(bc[2], bc[3]))
    hpx = 0.5 * (dist(bc[0], bc[2]) + dist(bc[1], bc[3]))
    ecols, erows = SL.grid_dims(wpx, hpx)
    print(f"decal box {wpx:.1f}x{hpx:.1f}px → grid {ecols}x{erows}")
    assert (cols, rows) == (ecols, erows), (cols, rows, ecols, erows)

    # 网格点（与 FaceSurface.lut 第 1 步同公式：uv → center + R·e → hMat）
    gx = np.zeros((rows, cols)); gy = np.zeros((rows, cols))
    for r in range(rows):
        ey = (2 * r / (rows - 1) - 1) * half[1]
        for c in range(cols):
            ex = (2 * c / (cols - 1) - 1) * half[0]
            P = Hm @ np.array([center[0] + ca * ex - sa * ey,
                               center[1] + sa * ex + ca * ey, 1.0])
            gx[r, c], gy[r, c] = P[0] / P[2], P[1] / P[2]
    gx = SL.snap_grid(gx); gy = SL.snap_grid(gy)

    pts, (lw, lh) = SL.load_pts()
    tris = FW.load_tris()
    depth = FW.load_depth()
    d = SL.build_grid(gx, gy, pts, tris, depth, SL.load_photo())
    py = np.stack([d["u"], d["v"], d["occ"], d["sh"]], -1).astype(np.float32)
    print(f"python cov={d['cov']:.4f} b={d['b']:.2f} grid={d['cols']}x{d['rows']}")

    # 阴影边界格：子采样落在唇下/下颌线 t≈0 或 t≈1 的 5e-3 内 → 跨语言 float 噪声翻转 1/9 采样
    # （差 0.65/9=0.0722 的整数倍），属边界敏感而非算法不一致，单独列出不计严格容差。
    jr = d["jaw_row"]; jc = d["jaw_cols"]
    jxc = gx[jr[jc], jc]; jyc = gy[jr[jc], jc]
    jo = np.argsort(jxc, kind="stable"); jxc, jyc = jxc[jo], jyc[jo]
    lox, loy, lw = SL._lip_params(pts)
    band = d["band"]
    edge = np.zeros((rows, cols), dtype=bool)
    for iy in range(SL.SHADOW_SUB):
        for ix in range(SL.SHADOW_SUB):
            ox = (ix + 0.5) / SL.SHADOW_SUB; oy = (iy + 0.5) / SL.SHADOW_SUB
            sxs, sys_ = SL._sub_xy(gx, gy, ox, oy)
            oy_at = np.interp(sxs, lox, loy)
            w_at = np.interp(sxs, lox, lw, left=0.0, right=0.0)
            tl = (sys_ - oy_at) / np.maximum(w_at, 1e-6)
            edge |= ((sxs >= lox[0]) & (sxs <= lox[-1]) & (w_at > 1e-6) &
                     ((np.abs(tl) < 5e-3) | (np.abs(tl - 1) < 5e-3)))
            jy = np.interp(sxs, jxc, jyc)
            tj = (sys_ - jy) / band
            edge |= ((sxs >= jxc[0]) & (sxs <= jxc[-1]) &
                     ((np.abs(tj) < 5e-3) | (np.abs(tj - 1) < 5e-3)))

    # 容差：u/v 逐格 float 精度；occ 对法线极敏感（facing/0.05），且夹具 JSON 只保留 5 位小数
    tols = {"u": 1e-3, "v": 1e-3, "occ": 1e-2, "sh": 2e-3}
    ok = True
    for k, name in enumerate(("u", "v", "occ", "sh")):
        dd = np.abs(py[..., k] - lut[..., k])
        idx = np.unravel_index(int(dd.argmax()), dd.shape)
        print(f"  {name:3s} maxdiff={dd.max():.2e} mean={dd.mean():.2e} "
              f"at r={idx[0]} c={idx[1]} (py={py[..., k][idx]:.4f} app={lut[..., k][idx]:.4f})")
        if name == "sh":
            off = dd > tols[name]
            de = dd[edge]; d0 = dd[~edge]
            print(f"      edge cells={int(edge.sum())} edge maxdiff={de.max():.3e} "
                  f"off-edge maxdiff={d0.max():.3e} off-edge n>{tols[name]}={int(off[~edge].sum())}")
            if d0.max() > tols[name]:
                ok = False
        elif dd.max() > tols[name]:
            ok = False
    print("RESULT:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
