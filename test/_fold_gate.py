# -*- coding: utf-8 -*-
"""折角门禁原型：把 FoldDetect（深度双平面 + 棱线吸附）与直线门禁（单平面定形）接成一条流程。

  框内检出真折角 → FoldGeom 双单应折角贴花（左右各一套透视，折痕处 uv 连续）
  框内无折角   → 直线门禁单平面定形（test/_line_gate.py 的 building 平墙面结果）

用法: python test/_fold_gate.py
输出: test/line_gate/building_fold_overlay.png   折角分支叠图（2x）
      test/line_gate/fold_vs_flat.png            左折角 / 右平贴 对照
      test/line_gate/fold_report.json            折角判据 + 接缝连续性 + 二面角
"""
import os, sys, json, math
import numpy as np
import cv2
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "fold_proto"))
sys.path.insert(0, HERE)
from proto2 import analyze2, continuity_rel, side_purity  # noqa: E402
from proto import load, dist_point_line  # noqa: E402
from snap import gradient, snap  # noqa: E402
from decide import decide  # noqa: E402
import _line_gate as lg  # noqa: E402

OUT = "test/line_gate"
TAG = "building"
W, H = 980, 658
# 跨白立方体竖棱的框（与 FoldBuildingTest / App 探针 Q1 同框）
Q_FOLD = [(630, 270), (795, 290), (805, 395), (640, 390)]
GT = (677, 176, 743, 403)  # 竖棱真值（人工标注，仅用于核对）
FLAT_QUAD = [(625, 300), (695, 310), (700, 380), (630, 380)]  # 立方体左面平区（对照：应判无折角）
BIN = "test/fold_proto/building.bin"


def dot(a, b):
    return float(np.dot(a, b))


def cross(a, b):
    return np.cross(a, b)


def _norm(a):
    n = float(np.linalg.norm(a))
    return a / n if n > 1e-12 else a


def fold_detect(quad, img_path):
    """与 shared/FoldDetect.kt 同口径：双平面 RANSAC + 吸附 + 7 项判据。"""
    D = load(BIN)
    r = analyze2("q", BIN, W, H, quad)
    seg = None
    score = cont = purity = None
    if "seg" in r:
        gx, gy = gradient(img_path)
        q, score, da, off = snap(gx, gy, r["seg"], quad, angle_span=20, off_span=25)
        seg = (q[1], q[2])
        cont = continuity_rel(D, W, H, quad, seg, r["c1"], r["c2"], 3.0)
        purity = side_purity(D, W, H, quad, seg, r["c1"], r["c2"], r["tau"])
    pred, why = decide(r, score, cont, purity)
    return dict(pred=bool(pred), why=why, r=r, seg=seg, score=score, cont=cont, purity=purity)


def fold_geom(quad, seg, c_left, c_right, f_ratio=0.8):
    """与 shared/Fold.kt FoldGeom.split 同口径（法线掰到折线视平面 + 钉到吸附线中点）。"""
    f = f_ratio * W
    cx, cy = W * 0.5, H * 0.5
    q0, q1, q2, q3 = [np.array(p, float) for p in quad]
    A, B = np.array(seg[0], float), np.array(seg[1], float)

    # 折线与上下边求交 → u0
    def inter(p1, p2, p3, p4):
        x1, y1 = p1; x2, y2 = p2; x3, y3 = p3; x4, y4 = p4
        dd = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4)
        if abs(dd) < 1e-12:
            return None
        return (((x1 * y2 - y1 * x2) * (x3 - x4) - (x1 - x2) * (x3 * y4 - y3 * x4)) / dd,
                ((x1 * y2 - y1 * x2) * (y3 - y4) - (y1 - y2) * (x3 * y4 - y3 * x4)) / dd)

    top = inter(q0, q1, A, B)
    bot = inter(q3, q2, A, B)
    if top is None or bot is None:
        return None
    uTop = (top[0] - q0[0]) / (q1[0] - q0[0])
    uBot = (bot[0] - q3[0]) / (q2[0] - q3[0])
    u0 = 0.5 * (uTop + uBot)

    l = np.array([A[1] - B[1], B[0] - A[0], A[0] * B[1] - B[0] * A[1]], float)
    l = l / np.hypot(l[0], l[1])
    lq = np.array([l[0] * f, l[1] * f, l[2] + l[0] * cx + l[1] * cy])

    def nrow(c):
        v = np.array([c[0] * f / W, c[1] * f / H, c[2]], float)
        return _norm(v)

    def rowpix(v):
        return np.array([v[0] / f, v[1] / f, v[2] - (v[0] * cx + v[1] * cy) / f])

    def qpix(p):
        return np.array([(p[0] - cx) / f, (p[1] - cy) / f, 1.0])

    nL0, nR0 = nrow(c_left), nrow(c_right)
    cDir = cross(nL0, nR0)
    kProj = dot(cDir, lq) / dot(lq, lq)
    dStar = _norm(cDir - kProj * lq)
    if np.linalg.norm(dStar) < 0.2:
        return None

    def align(n0):
        return _norm(n0 - dot(n0, dStar) * dStar)

    nL, nR = align(nL0), align(nR0)
    M = 0.5 * (A + B)
    qM = qpix(M)
    nqML, nqMR = dot(nL0, qM), dot(nR0, qM)
    if abs(nqML) < 1e-9 or abs(nqMR) < 1e-9:
        return None
    X0 = 0.5 * (qM / nqML + qM / nqMR)
    nL = nL / dot(nL, X0)
    nR = nR / dot(nR, X0)

    dL, dR = _norm(cross(nL, lq)), _norm(cross(nR, lq))
    if np.linalg.norm(cross(nL, lq)) < 1e-12 or np.linalg.norm(cross(nR, lq)) < 1e-12:
        return None

    PL = 0.5 * (q0 + q3)
    PR = 0.5 * (q1 + q2)
    qPL, qPR = qpix(PL), qpix(PR)
    SL = dot(lq, qPL) / dot(nL, qPL)
    SR = dot(lq, qPR) / dot(nR, qPR)
    if abs(SL) < 1e-9 or abs(SR) < 1e-9 or SL * SR >= 0:
        return None
    aUL = -u0 / SL
    aUR = (1.0 - u0) / SR
    qA, qB = qpix(A), qpix(B)
    tAL = dot(dL, qA) / dot(nL, qA)
    tBL = dot(dL, qB) / dot(nL, qB)
    tAR = dot(dR, qA) / dot(nR, qA)
    tBR = dot(dR, qB) / dot(nR, qB)
    if abs(tBL - tAL) < 1e-9 or abs(tBR - tAR) < 1e-9:
        return None

    def Hmat(n, d, a_u, TA, TB):
        rn, rl, rd = rowpix(n), rowpix(lq), rowpix(d)
        return np.stack([u0 * rn + a_u * rl, (rd - TA * rn) / (TB - TA), rn])

    HL, HR = Hmat(nL, dL, aUL, tAL, tBL), Hmat(nR, dR, aUR, tAR, tBR)
    left, right = np.linalg.inv(HL), np.linalg.inv(HR)

    def mapuv(Mx, p):
        v = Mx @ np.array([p[0], p[1], 1.0])
        return v[:2] / v[2]

    # 自检：折线中点左右 uv 重合且 u==u0
    ul, ur = mapuv(HL, M), mapuv(HR, M)
    seam = float(max(abs(ul[0] - ur[0]), abs(ul[1] - ur[1])))
    if seam > 1e-3 or abs(ul[0] - u0) > 1e-3:
        return None
    if mapuv(HL, PL)[0] > u0 or mapuv(HR, PR)[0] <= u0:
        return None
    dihedral = float(np.degrees(np.arccos(np.clip(abs(dot(nL, nR)) / (np.linalg.norm(nL) * np.linalg.norm(nR)), 0, 1))))
    return dict(u0=float(u0), HL=HL, HR=HR, left=left, right=right, nL=nL, nR=nR,
                dihedral=dihedral, seam=seam)


def render_fold(img, dec, geom, S=2, alpha=0.92):
    """与 fold_proto/golden_fold.py 同口径：贴花按 3:1 居中放在框内（中心 uv=0.5，半宽 0.30），
    左半走 HL、右半走 HR —— 跨折痕的字符在折线两侧各按自己的墙面透视。"""
    dh, dw = dec.shape[:2]
    W2, H2 = W * S, H * S
    halfW = 0.30
    halfH = halfW * dh / dw
    yy, xx = np.mgrid[0:H2, 0:W2]
    px = (xx + 0.5) / S
    py = (yy + 0.5) / S
    pl = np.stack([px.ravel(), py.ravel(), np.ones(W2 * H2)], 1)
    qL = pl @ geom["HL"].T
    qR = pl @ geom["HR"].T
    with np.errstate(divide="ignore", invalid="ignore"):
        uL, vL = qL[:, 0] / qL[:, 2], qL[:, 1] / qL[:, 2]
        uR, vR = qR[:, 0] / qR[:, 2], qR[:, 1] / qR[:, 2]
    left = uL <= geom["u0"]
    u = np.where(left, uL, uR)
    v = np.where(left, vL, vR)
    nx = (u - 0.5) / halfW
    ny = (v - 0.5) / halfH
    ins = (np.abs(nx) <= 1) & (np.abs(ny) <= 1) & np.isfinite(u) & np.isfinite(v)
    tx = np.clip(((nx * 0.5 + 0.5) * (dw - 1)), 0, dw - 1).reshape(H2, W2)
    ty = np.clip(((ny * 0.5 + 0.5) * (dh - 1)), 0, dh - 1).reshape(H2, W2)
    out = np.asarray(Image.fromarray(img).resize((W2, H2), Image.BICUBIC)).astype(np.float32)
    tex = dec.astype(np.float32)
    c = cv2.remap(tex, tx.astype(np.float32), ty.astype(np.float32), cv2.INTER_LINEAR)
    a = (c[..., 3:4] / 255.0) * alpha * ins.reshape(H2, W2, 1)
    out = out * (1 - a) + c[..., :3] * a
    return np.clip(out, 0, 255).astype(np.uint8)


def main():
    os.chdir(os.path.join(HERE, ".."))
    img = np.asarray(Image.open(f"test/{TAG}.png").convert("RGB"))
    dec = np.asarray(Image.open("test/decal.png").convert("RGBA"))
    S = 2
    rep = {}

    # ---------------- 折角分支：FlodDetect → FoldGeom ----------------
    fd = fold_detect(Q_FOLD, f"test/{TAG}.png")
    r = fd["r"]
    metrics = {k: (round(float(r[k]), 4) if isinstance(r.get(k), (int, float)) else r.get(k))
               for k in ("cov2", "gd", "g1", "g2", "lenf", "pmin", "tau", "rms2") if k in r}
    fold_rep = dict(quad=Q_FOLD, pred=fd["pred"], why=fd["why"], metrics=metrics,
                    cont=fd["cont"], purity=fd["purity"], score=fd["score"])
    if not fd["pred"]:
        rep["fold"] = fold_rep
        print("fold rejected:", fd["why"])
        return
    seg = fd["seg"]
    fold_rep["segment"] = [[round(float(v), 2) for v in p] for p in seg]
    ga, gb, gc = GT[1] - GT[3], GT[2] - GT[0], GT[0] * GT[3] - GT[2] * GT[1]
    fold_rep["snap_err_px"] = [round(float(dist_point_line(p[0], p[1], ga, gb, gc)), 2) for p in seg]

    # 左/右平面归属（约定 c1=左）：c1/c2 顺序不对时 fold_geom 的左右自检返回 None，换序重试
    c1 = np.array(r["c1"], float)
    c2 = np.array(r["c2"], float)
    geom = fold_geom(Q_FOLD, seg, c1, c2, 0.8)
    if geom is None:
        geom = fold_geom(Q_FOLD, seg, c2, c1, 0.8)
    if geom is None:
        print("FoldGeom rejected")
        return
    fold_rep["u0"] = round(geom["u0"], 5)
    fold_rep["seam_uv_err"] = geom["seam"]
    fold_rep["dihedral_deg"] = round(geom["dihedral"], 2)

    # 焦距自标定交叉核对：直线门禁（building 平墙面）给出 fx/fy，FoldGeom 假设 fx=fy=f → f=√(fx·fy)
    lg_rep = lg.run(f"{TAG}#3")
    fcal = lg_rep["focal"]
    f_geom = math.sqrt(fcal["fx"] * fcal["fy"])
    fold_rep["focal_check"] = dict(fx_linegate=fcal["fx"], fy_linegate=fcal["fy"],
                                   f_geom=round(f_geom, 1), f_ratio_geom=round(f_geom / W, 3),
                                   used_ratio=0.8)

    arr = render_fold(img, dec, geom, S=S)
    # 框 + 折线
    qd = (np.array(Q_FOLD) * S).astype(np.int32)
    cv2.polylines(arr, [qd], True, (0, 235, 235), 2, cv2.LINE_AA)
    for p in qd:
        cv2.circle(arr, tuple(int(v) for v in p), 6, (0, 235, 235), -1, cv2.LINE_AA)
        cv2.circle(arr, tuple(int(v) for v in p), 6, (10, 10, 10), 1, cv2.LINE_AA)
    sa = (np.array(seg[0]) * S).astype(int)
    sb = (np.array(seg[1]) * S).astype(int)
    cv2.line(arr, tuple(sa), tuple(sb), (255, 235, 0), 2, cv2.LINE_AA)
    # 标注
    pil = Image.fromarray(arr)
    dr = ImageDraw.Draw(pil)
    dr.rectangle([0, 0, 860, 28], fill=(0, 0, 0))
    dr.text((8, 8), "FOLD branch: FoldDetect PASS -> FoldGeom 2-plane homography  (yellow=crease, cyan=box)",
            fill=(255, 255, 255))
    pil.save(f"{OUT}/building_fold_overlay.png")
    rep["fold"] = fold_rep

    # ---------------- 平贴分支：同图平区框 → FoldDetect 应拒绝 → 直线门禁单平面 ----------------
    ff = fold_detect(FLAT_QUAD, f"test/{TAG}.png")
    flat_overlay = f"{OUT}/{TAG}_3_overlay.png"  # 上面 lg.run("building#3") 的产物
    rep["flat"] = dict(quad=FLAT_QUAD, fold_pred=ff["pred"], why=ff["why"],
                       line_gate_pass=bool(lg_rep.get("pass")),
                       line_gate_quad=lg_rep.get("decal", {}).get("quad"))

    if os.path.exists(flat_overlay):
        a = Image.open(f"{OUT}/building_fold_overlay.png").resize((980, 658), Image.LANCZOS)
        b = Image.open(flat_overlay).resize((980, 658), Image.LANCZOS)
        canvas = Image.new("RGB", (980 * 2 + 8, 658 + 30), (20, 20, 20))
        canvas.paste(a, (0, 30))
        canvas.paste(b, (988, 30))
        d2 = ImageDraw.Draw(canvas)
        d2.text((8, 8), "(A) real fold -> FoldDetect PASS -> bent across crease", fill=(255, 255, 255))
        d2.text((996, 8), "(B) no fold -> line gate single-plane flat decal", fill=(255, 255, 255))
        canvas.save(f"{OUT}/fold_vs_flat.png")

    with open(f"{OUT}/fold_report.json", "w", encoding="utf-8") as f:
        json.dump(rep, f, ensure_ascii=False, indent=1)
    print(json.dumps(rep, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
