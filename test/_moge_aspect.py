# -*- coding: utf-8 -*-
"""对比：把图直接拉伸成 448x448（现在的做法） vs 保持宽高比 pad 成 448x448。
指标：mask 边界直线残差（原图像素）、平面内法线低频漂移。"""
import numpy as np
from PIL import Image
from ai_edge_litert.interpreter import Interpreter

MODEL = r"C:/Users/93044/.cache/moge/moge.tflite"
OUT = "test/moge_probe"


def infer(img448):
    it = Interpreter(model_path=MODEL, num_threads=4)
    it.allocate_tensors()
    x = np.asarray(img448.convert("RGB"), np.float32) / 255.0
    x = x.transpose(2, 0, 1)[None]
    it.set_tensor(it.get_input_details()[0]["index"], x)
    it.invoke()
    by = {o["name"].split(":")[-1]: it.get_tensor(o["index"]) for o in it.get_output_details()}
    return by["0"].reshape(448, 448, 3), by["1"].reshape(448, 448, 3), by["2"].reshape(448, 448)


def run_variant(img, mode):
    W, H = img.size
    if mode == "stretch":
        cv = img.resize((448, 448), Image.BILINEAR)
        x0 = y0 = 0; nw = nh = 448
    else:
        s = 448.0 / max(W, H)
        nw, nh = int(round(W * s)), int(round(H * s))
        # cv2 保持比例的居中 pad（用 cv2.copyMakeBorder 可支持 BORDER_REFLECT）
        import cv2
        a = np.asarray(img.convert("RGB").resize((nw, nh), Image.BILINEAR))
        top = (448 - nh) // 2; bot = 448 - nh - top
        left = (448 - nw) // 2; right = 448 - nw - left
        a = cv2.copyMakeBorder(a, top, bot, left, right, cv2.BORDER_REPLICATE)
        cv = Image.fromarray(a)
        x0, y0 = left, top
    pts, nrm, msk = infer(cv)
    nrm = nrm / np.maximum(np.linalg.norm(nrm, axis=-1, keepdims=True), 1e-9)
    return pts, nrm, msk, (x0, y0, nw, nh), W, H


def boundary_straight(msk, box, W, H, col_lo, col_hi):
    x0, y0, nw, nh = box
    act = msk[y0:y0 + nh, x0:x0 + nw] > 0.5
    rows = []
    for ix in range(int(nw * col_lo), int(nw * col_hi)):
        ys = np.where(act[:, ix])[0]
        if len(ys) == 0:
            continue
        rows.append((ix, ys[0]))
    rows = np.array(rows, float)
    xs, ys = rows[:, 0], rows[:, 1]
    for _ in range(4):
        A = np.c_[xs, np.ones(len(xs))]
        a, b = np.linalg.lstsq(A, ys, rcond=None)[0]
        r = ys - (a * xs + b)
        k = np.abs(r) < max(3 * np.std(r), 0.8)
        if k.all():
            break
        xs, ys = xs[k], ys[k]
    r = ys - (a * xs + b)
    scale = W / nw  # 还原到原图像素
    return r.std() * scale, np.percentile(np.abs(r), 95) * scale, np.abs(r).max() * scale, len(xs)


def drift(nrm, msk, box, W, H):
    x0, y0, nw, nh = box
    nx = nrm[y0:y0 + nh, x0:x0 + nw]
    mk = msk[y0:y0 + nh, x0:x0 + nw] > 0.5
    yy, xx = np.mgrid[0:nh, 0:nw]
    ox = (xx + 0.5) / nw; oy = (yy + 0.5) / nh
    sel = mk & (ox < 0.62) & (oy > 0.25) & (oy < 0.92)
    v = nx[sel]
    if len(v) < 100:
        return None
    ref = v.mean(0); ref /= np.linalg.norm(ref)
    sel2 = sel & (np.sum(nx * ref, -1) > np.cos(np.radians(10)))
    v = nx[sel2]; u = ox[sel2] - 0.5; w = oy[sel2] - 0.5
    co = []
    for c in range(3):
        A = np.c_[u, w, np.ones(len(u))]
        co.append(np.linalg.lstsq(A, v[:, c], rcond=None)[0])

    def at(uu, ww):
        o = np.array([co[c][0] * uu + co[c][1] * ww + co[c][2] for c in range(3)])
        return o / np.linalg.norm(o)

    ang = lambda a, b: np.degrees(np.arccos(np.clip(a @ b, -1, 1)))
    resid = np.degrees(np.std(np.arccos(np.clip(v @ ref, -1, 1))))
    return ang(at(-0.35, 0), at(0.3, 0)), ang(at(0, -0.35), at(0, 0.35)), resid, len(v)


for tag, col_lo, col_hi in [("wall_crop", 0.12, 0.95), ("building", 0.02, 0.42)]:
    img = Image.open(f"test/{tag}.png")
    W, H = img.size
    print(f"\n=== {tag} {W}x{H} ===")
    for mode in ["stretch", "pad"]:
        pts, nrm, msk, box, _, _ = run_variant(img, mode)
        b = boundary_straight(msk, box, W, H, col_lo, col_hi)
        d = drift(nrm, msk, box, W, H)
        eff = f"{box[2]}x{box[3]}"
        print(f"  {mode:7s} 有效={eff:9s} 边界直线残差 std={b[0]:.2f}px p95={b[1]:.2f} max={b[2]:.2f} (n={b[3]})  "
              + (f"法线漂移 左右={d[0]:.1f}° 上下={d[1]:.1f}° 残差std={d[2]:.1f}° (n={d[3]})" if d else "法线漂移 n/a"))
        if mode == "pad":
            nm = np.zeros((448, 448, 3), np.uint8)
            nm[box[1]:box[1] + box[3], box[0]:box[0] + box[2]] = np.clip((nrm * 0.5 + 0.5) * 255, 0, 255).astype(np.uint8)[box[1]:box[1] + box[3], box[0]:box[0] + box[2]]
            Image.fromarray(nm).save(f"{OUT}/{tag}_pad_normal.png")
