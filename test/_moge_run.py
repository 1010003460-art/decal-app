# -*- coding: utf-8 -*-
"""MoGe-2 ViT-S (LiteRT tflite) 离线探针：跑单张图，落盘 points/normal/mask/scale 并出可视化。"""
import sys, os, time
import numpy as np
from PIL import Image
from ai_edge_litert.interpreter import Interpreter

MODEL = r"C:/Users/93044/.cache/moge/moge.tflite"
OUT = r"test/moge_probe"
os.makedirs(OUT, exist_ok=True)


def run(tag, src):
    img = Image.open(src).convert("RGB")
    W, H = img.size
    x = np.asarray(img.resize((448, 448), Image.BILINEAR), np.float32) / 255.0
    x = x.transpose(2, 0, 1)[None]
    it = Interpreter(model_path=MODEL, num_threads=4)
    it.allocate_tensors()
    ind = it.get_input_details()[0]
    t0 = time.time()
    it.set_tensor(ind["index"], x)
    it.invoke()
    dt = time.time() - t0
    outs = it.get_tensor_details()
    print(f"[{tag}] {W}x{H} run {dt:.2f}s input {ind['shape']} {ind['dtype']}")
    vals = []
    for o in it.get_output_details():
        v = it.get_tensor(o["index"])
        print(f"  out {o['name']} shape={v.shape} dtype={v.dtype} min={v.min():.3f} max={v.max():.3f} mean={v.mean():.3f}")
        vals.append(v)
    # 固定语义：:0 points、:1 normal、:2 mask、:3 scale（按名字后缀取，避免值域误判）
    by = {o["name"].split(":")[-1]: it.get_tensor(o["index"]) for o in it.get_output_details()}
    pts = by["0"].reshape(448, 448, 3)
    nrm = by["1"].reshape(448, 448, 3)
    msk = by["2"].reshape(448, 448)
    scl = by["3"]
    np.savez(f"{OUT}/{tag}.npz", pts=pts, nrm=nrm, msk=msk, scl=scl, size=np.array([W, H]))
    # 法线可视化
    nm = np.clip((nrm * 0.5 + 0.5) * 255, 0, 255).astype(np.uint8)
    nm[msk < 0.5] = 0
    Image.fromarray(nm).resize((W, H), Image.BILINEAR).save(f"{OUT}/{tag}_normal.png")
    # 深度可视化：z 越近越亮
    z = pts[..., 2]
    zz = z[msk > 0.5]
    lo, hi = np.percentile(zz, [2, 98])
    dz = np.clip((z - lo) / max(hi - lo, 1e-6), 0, 1)
    dz[msk < 0.5] = 0
    Image.fromarray((dz * 255).astype(np.uint8)).resize((W, H), Image.BILINEAR).save(f"{OUT}/{tag}_depth.png")
    # 点云 y 轴俯视图：颜色 = 法线方向，看平面/转角分布
    print(f"  scale={float(np.ravel(scl)[0]):.4f} mask>0.5={float((msk>0.5).mean()):.3f} z(valid) p5/50/95={np.percentile(zz,[5,50,95])}")


if __name__ == "__main__":
    for tag in sys.argv[1:] or ["wall_crop", "building", "bottle", "face"]:
        src = f"test/{tag}.png"
        if os.path.exists(src):
            run(tag, src)
        else:
            print("missing", src)
