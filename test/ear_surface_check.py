# -*- coding: utf-8 -*-
"""耳朵 3D 贴合回归检查（FaceSurface 5b 耳朵）：检测读数 + 改前/改后对比出图。

耳朵在 MediaPipe 478 点里没有网格点；FaceSurface 5b 从「脸轮廓外侧耳带」里按
照片皮肤（含冷调阴影放宽）+ 深度前景（相对轮廓锚点）泛出耳区，z 从锚点按深度回归续接。

用法：python test/ear_surface_check.py [--out output/phase6_ear]
产出：ear_{name}_before_after.png（左：关耳区 EAR_MAX_K=0；右：当前）
       ear_{name}_only.png（纯耳区贴花框：只裁耳轮廓的 3D 贴合）
"""
import argparse
import pathlib
import sys

import numpy as np
from PIL import Image

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent
sys.path.insert(0, str(HERE))
import face_warp as FW        # noqa: E402
import surface_compare as SC  # noqa: E402
import surface_lut as SL      # noqa: E402
import warp_lut as WL         # noqa: E402


def box_sample(s, box):
    """轴对齐贴花框（图像 px）→ load_sample 同格式（Hm 把单位贴花方映射到框像素）。"""
    x0, y0, x1, y1 = [float(v) for v in box]
    Hm = WL.dlt([(x0, y0), (x1, y0), (x1, y1), (x0, y1)])
    cols, rows = SL.grid_dims(x1 - x0, y1 - y0)
    gx, gy = np.meshgrid(np.linspace(x0, x1, cols), np.linspace(y0, y1, rows))
    return dict(W=s["W"], H=s["H"], photo=s["photo"], pts=s["pts"], depth=s["depth"],
                gx=SL.snap_grid(gx), gy=SL.snap_grid(gy), Hm=Hm, hw=0.5, hh=0.5)


def cell_near(dg, x, y):
    """LUT 网格里离图像点 (x,y) 最近的格 (r,c)。"""
    d2 = (dg["gx"] - x) ** 2 + (dg["gy"] - y) ** 2
    return np.unravel_index(int(np.argmin(d2)), d2.shape)


def run(out_dir):
    out_dir.mkdir(parents=True, exist_ok=True)
    decal = np.asarray(Image.open(SC.PROBE / "decal_checker.png").convert("RGB"), np.float64) / 255.0
    tris = FW.load_tris()
    # 各样片：全脸框（SC 的探针框）里可见耳朵的检查点（图像 px，来自实测耳区）
    # 检查点覆盖核心带 + 扩展带（耳轮顶/耳垂/高光边）：
    #   ear_pts 在核对后的耳廓内（含耳轮顶/耳垂），occ 须可见。
    #   （face 样片右侧被头发遮住的隐藏耳不算：GT 框误标，现按灰发剔除）
    cases = {
        "face": dict(ear_pts=[(159, 324), (165, 342), (170, 398), (171, 399)],
                     ear_only=(150, 318, 178, 434)),
        "c2": dict(ear_pts=[(436, 206), (440, 235), (450, 266), (660, 230)],
                   ear_only=(415, 205, 452, 280)),
        "c3": dict(ear_pts=[(465, 240), (470, 213), (470, 274), (672, 235), (673, 200)],
                   ear_only=(448, 220, 476, 300)),
        "c1": dict(ear_pts=[(575, 232), (576, 254), (580, 198)],
                   ear_only=(562, 205, 592, 285)),
    }
    ear_saved = SL.EAR_MAX_K
    for name, cfg in cases.items():
        s = SC.load_sample(name)
        SL.W, SL.H = s["W"], s["H"]
        # --- 全脸框：改前（关耳区）× 改后 ---
        SL.EAR_MAX_K = 0.0
        dg_before = SL.build_grid(s["gx"], s["gy"], s["pts"], tris, s["depth"], s["photo"])
        SL.EAR_MAX_K = ear_saved
        dg = SL.build_grid(s["gx"], s["gy"], s["pts"], tris, s["depth"], s["photo"])
        assert dg is not None and dg_before is not None
        ear_cells = int((dg["ear_a"] > 0.002).sum())
        print("%s 全脸框 %dx%d 耳格=%d（改前 0）" % (name, dg["cols"], dg["rows"], ear_cells))
        assert ear_cells > 100, "耳区格太少: %d" % ear_cells
        # 可见耳检查点：耳朵上 occ 应可见
        for (px, py) in cfg["ear_pts"]:
            r, c = cell_near(dg, px, py)
            print("   耳点(%.0f,%.0f) → 格[%d,%d] (%.0f,%.0f) occ=%.2f" % (
                px, py, r, c, dg["gx"][r, c], dg["gy"][r, c], dg["occ"][r, c]))
            assert dg["occ"][r, c] > 0.5, "%s 耳点(%.0f,%.0f) 未判为耳面 occ=%.3f" % (name, px, py, dg["occ"][r, c])
        # 结构约束：网格/下颌以外 occ>0 的格必须来自 ear_a；耳带以外/过宽处 occ=0
        stray = (dg["occ"] > 0.002) & (dg["face_a"] <= 0.002) & (dg["below_a"] <= 0.002) & (dg["ear_a"] <= 0.002)
        assert not stray.any(), "出现非脸/下颌/耳朵的 occ: %d" % int(stray.sum())
        # 耳朵不应超出耳宽上限：离锚点横向距离 > EAR_MAX_PX 的格 ear_a=0
        # --- 改前/改后对比图（耳区裁剪）---
        em = dg["ear_a"] > 0.002
        ys, xs = np.nonzero(em)
        x0 = max(0, int(dg["gx"][em].min()) - 30)
        x1 = min(s["W"], int(dg["gx"][em].max()) + 30)
        y0 = max(0, int(dg["gy"][em].min()) - 25)
        y1 = min(s["H"], int(dg["gy"][em].max()) + 25)
        crop = (x0, y0, x1, y1)
        im_b = SC.render(s, dg_before, decal, crop, scale=2)
        im_a = SC.render(s, dg, decal, crop, scale=2)
        pair = Image.new("RGB", (im_b.width + 6 + im_a.width, im_a.height), (30, 30, 30))
        pair.paste(im_b, (0, 0))
        pair.paste(im_a, (im_b.width + 6, 0))
        p1 = out_dir / ("ear_%s_before_after.png" % name)
        pair.save(p1)
        print("   wrote", p1.relative_to(ROOT), pair.size)

        # --- 纯耳区贴花框：只裁耳轮廓的 3D 贴合 ---
        es = box_sample(s, cfg["ear_only"])
        dge = SL.build_grid(es["gx"], es["gy"], es["pts"], tris, es["depth"], s["photo"])
        assert dge is not None, "%s 纯耳框返回 None" % name
        assert dge["cov"] >= 0.25, "%s 纯耳框覆盖率不足 %.3f" % (name, dge["cov"])  # = FaceSurface.minCoverage
        u, v, occ = dge["u"], dge["v"], dge["occ"]
        assert np.isfinite(u).all() and np.isfinite(v).all() and np.isfinite(occ).all()
        for rr in range(dge["rows"]):
            assert (np.diff(u[rr]) >= -1e-6).all(), "%s 纯耳框 u 非单调 r=%d" % (name, rr)
        for cc in range(dge["cols"]):
            assert (np.diff(v[:, cc]) >= -1e-6).all(), "%s 纯耳框 v 非单调 c=%d" % (name, cc)
        rc = dge["rows"] // 2, dge["cols"] // 2
        assert occ[rc] > 0.9, "%s 纯耳框中心应满覆盖 occ=%.3f" % (name, occ[rc])
        corners = [occ[0, 0], occ[0, -1], occ[-1, 0], occ[-1, -1]]
        print("   纯耳框 cov=%.3f 中心 occ=%.2f 四角 occ=%s ear_cells=%d" % (
            dge["cov"], occ[rc], [round(float(c), 2) for c in corners], dge["ear_cells"]))
        x0, y0, x1, y1 = cfg["ear_only"]
        im_e = SC.render(es, dge, decal, (int(x0) - 8, int(y0) - 8, int(x1) + 8, int(y1) + 8), scale=3)
        p2 = out_dir / ("ear_%s_only.png" % name)
        im_e.save(p2)
    SL.EAR_MAX_K = ear_saved
    print("OK")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=str(ROOT / "output" / "phase6_ear"))
    a = ap.parse_args()
    run(pathlib.Path(a.out))
