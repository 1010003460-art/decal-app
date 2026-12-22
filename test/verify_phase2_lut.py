"""Phase 2 校验：Android 运行时 LUT（adb 导出 warp_dump.bin）与 Python 镜像逐格对拍。

用法：python test/verify_phase2_lut.py --dump test/android_probe/phase2/warp_dump.bin \
        --corners 134,406,554,406,554,616,134,616 --box 0.5,0.5,0.3,0.1992,0.0
"""
import argparse
import struct
import sys

import numpy as np

HERE = __import__("pathlib").Path(__file__).parent
sys.path.insert(0, str(HERE))
import face_warp as FW          # noqa: E402
import surface_lut as SL        # noqa: E402
import warp_lut as WL           # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dump", required=True)
    ap.add_argument("--corners", required=True, help="8 个数：左上/右上/右下/左下（图像像素）")
    ap.add_argument("--box", required=True, help="center.x,center.y,halfW,halfH,rot(度)")
    ap.add_argument("--no-side", action="store_true", help="跳过 sidecar 差异检查")
    a = ap.parse_args()

    raw = open(a.dump, "rb").read()
    cols, rows = struct.unpack(">ii", raw[:8])   # DataOutputStream 大端
    lut = np.frombuffer(raw[8:], dtype=">f4").reshape(rows, cols, 4)
    print(f"dump {cols}x{rows}  u=[{lut[...,0].min():.4f},{lut[...,0].max():.4f}] "
          f"v=[{lut[...,1].min():.4f},{lut[...,1].max():.4f}] "
          f"occ=[{lut[...,2].min():.4f},{lut[...,2].max():.4f}] "
          f"sh=[{lut[...,3].min():.4f},{lut[...,3].max():.4f}]")
    assert (cols, rows) == (SL.COLS, SL.ROWS), (cols, rows)

    cv = [float(v) for v in a.corners.split(",")]
    assert len(cv) == 8
    Hm = WL.dlt([(cv[0], cv[1]), (cv[2], cv[3]), (cv[4], cv[5]), (cv[6], cv[7])])
    bx = [float(v) for v in a.box.split(",")]
    center = (bx[0], bx[1])
    half = (bx[2], bx[3])
    rot = bx[4]
    W, H = FW.IMG_W, FW.IMG_H

    # 网格点（与 FaceSurface.lut 第 0 步同公式：uv → center + R·e → hMat）
    ca, sa = np.cos(np.radians(rot)), np.sin(np.radians(rot))
    gx = np.zeros((rows, cols)); gy = np.zeros((rows, cols))
    for r in range(rows):
        ey = (2 * r / (rows - 1) - 1) * half[1]
        for c in range(cols):
            ex = (2 * c / (cols - 1) - 1) * half[0]
            P = Hm @ np.array([center[0] + ca * ex - sa * ey,
                               center[1] + sa * ex + ca * ey, 1.0])
            gx[r, c], gy[r, c] = P[0] / P[2], P[1] / P[2]

    pts, (lw, lh) = SL.load_pts()
    tris = FW.load_tris()
    z, nrm, pos = SL.rasterize(pts, tris, gx, gy)
    cov = float(np.isfinite(z).mean())
    zpx = SL.fill(z) * W
    u, v = SL.arc_2d(gx, gy, zpx)
    occ, _, _ = SL.occ_grid(nrm, pos)
    sh, _, _ = SL.contact_grid(pts, gx, gy)
    py = np.stack([u, v, occ, sh], -1).astype(np.float32)
    print(f"python cov={cov:.4f}")

    # 容差：u/v 逐格 float 精度；occ 对法线极敏感（facing/0.05），且夹具 JSON 只保留 5 位小数
    tols = {"u": 1e-3, "v": 1e-3, "occ": 1e-2, "sh": 2e-3}
    ok = True
    for k, name in enumerate(("u", "v", "occ", "sh")):
        d = np.abs(py[..., k] - lut[..., k])
        idx = np.unravel_index(int(d.argmax()), d.shape)
        print(f"  {name:3s} maxdiff={d.max():.2e} mean={d.mean():.2e} "
              f"at r={idx[0]} c={idx[1]} (py={py[..., k][idx]:.4f} app={lut[..., k][idx]:.4f})")
        if d.max() > tols[name]:
            ok = False
    print("RESULT:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
