"""把底图「场景场」识别结果画成一张图：凹凸（深度）、明暗（亮度细节）、褶皱/缝隙/边缘（强梯度）、物体（人脸关键点）。

数据源：test/android_probe/phase4/warm_depth.bin（Depth Anything V2 Small 的 686×518 相对深度）
        test/android_probe/phase4/warm_landmarks.json（478 点人脸关键点）
        test/warm_shirt.jpg（原图）
跟 App 里 SceneField 用的是同一份底图与同一类信号，用来肉眼检查「场景场」看到了什么。

用法：python test/scene_field_viz.py
"""
import json
import pathlib

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "screenshots"
SRC = ROOT / "test" / "warm_shirt.jpg"
DEPTH = ROOT / "test" / "android_probe" / "phase4" / "warm_depth.bin"
LM = ROOT / "test" / "android_probe" / "phase4" / "warm_landmarks.json"
FONT = r"C:\Windows\Fonts\msyh.ttc"

W, H = 492, 684  # 每格大小（4:5.56，按原图 984×1368 缩到 50%）


def load_font(size):
    try:
        return ImageFont.truetype(FONT, size)
    except Exception:
        return ImageFont.load_default()


def colormap(v, stops, colors):
    """v∈[0,1] 的二维数组 → RGB uint8（分段线性插值）。"""
    out = np.zeros(v.shape + (3,), dtype=np.float32)
    for i in range(len(stops) - 1):
        a, b = stops[i], stops[i + 1]
        m = (v >= a) & (v <= b)
        t = ((v - a) / max(b - a, 1e-6))[m][..., None]
        out[m] = np.array(colors[i], dtype=np.float32) * (1 - t) + np.array(colors[i + 1], dtype=np.float32) * t
    out[v < stops[0]] = colors[0]
    out[v > stops[-1]] = colors[-1]
    return np.clip(out, 0, 255).astype(np.uint8)


def _box_blur(a, r, axis):
    a = np.moveaxis(a, axis, 0)
    pad = np.concatenate([np.repeat(a[:1], r, axis=0), a, np.repeat(a[-1:], r, axis=0)], axis=0)
    cs = np.cumsum(pad, axis=0, dtype=np.float64)
    cs = np.concatenate([np.zeros_like(cs[:1]), cs], axis=0)
    out = (cs[2 * r + 1:] - cs[:-(2 * r + 1)]) / (2 * r + 1)
    return np.moveaxis(out.astype(np.float32), 0, axis)


def blur_f(arr, radius):
    """近似高斯：两次可分离盒式模糊（numpy 累加和，避免依赖 PIL 的浮点高斯）。"""
    r = max(1, int(round(radius)))
    out = _box_blur(_box_blur(arr.astype(np.float32), r, 0), r, 1)
    return out


def main():
    OUT.mkdir(exist_ok=True)
    photo = Image.open(SRC).convert("RGB")
    # 原图 984×1368 → 每格 492×684（正好一半）
    orig = photo.resize((W, H), Image.LANCZOS)
    arr = np.asarray(orig, dtype=np.float32) / 255.0
    lum = 0.2126 * arr[..., 0] + 0.7152 * arr[..., 1] + 0.0722 * arr[..., 2]

    # ---------- 凹凸：深度（原始 518×686 → 放大到原图大小）----------
    with open(DEPTH, "rb") as f:
        import struct
        dw, dh = struct.unpack(">II", f.read(8))
        depth = np.frombuffer(f.read(), dtype=">f4").reshape(dh, dw).astype(np.float32)
    dep_img = Image.fromarray(depth, mode="F").resize((W, H), Image.BICUBIC)
    dep = np.asarray(dep_img, dtype=np.float32)
    lo, hi = np.percentile(dep, 2), np.percentile(dep, 98)
    dn = np.clip((dep - lo) / max(hi - lo, 1e-5), 0, 1)  # 0=远 1=近
    depth_rgb = colormap(dn, [0, 0.35, 0.65, 1],
                         [(20, 30, 90), (30, 120, 190), (250, 210, 100), (240, 90, 50)])
    depth_panel = Image.fromarray(depth_rgb)

    # 深度 → 法线光照浮雕（看凹凸/大褶皱，不是贴图本身）
    sm = blur_f(dep, 3.0)
    gy, gx = np.gradient(sm)
    scale = 26.0 / max(float(np.percentile(np.abs(gx) + np.abs(gy), 95)), 1e-6)
    nx = -gx * scale
    ny = -gy * scale
    nz = np.ones_like(nx)
    nl = np.sqrt(nx * nx + ny * ny + nz * nz)
    nx /= nl; ny /= nl; nz /= nl
    L = np.array([-0.45, -0.60, 0.66]); L /= np.linalg.norm(L)
    shade = np.clip(nx * L[0] + ny * L[1] + nz * L[2], 0, 1)
    relief = Image.fromarray((shade * 230 + 15).astype(np.uint8)).convert("RGB")

    # ---------- 明暗：高频明暗比（底图亮度 / 局部均值）----------
    mean = blur_f(lum, 22)
    hf = np.clip(lum / np.maximum(mean, 0.03), 0.30, 1.70)
    hn = np.clip((hf - 0.55) / (1.45 - 0.55), 0, 1)
    shade_rgb = colormap(hn, [0, 0.35, 0.5, 0.65, 1],
                         [(18, 26, 64), (52, 110, 180), (150, 150, 150), (246, 196, 102), (255, 251, 230)])
    shade_panel = Image.fromarray(shade_rgb)

    # ---------- 缝隙 / 褶皱 / 边缘：小尺度亮度梯度 ----------
    fine = blur_f(lum, 2.0)
    fy, fx = np.gradient(fine)
    mag = np.sqrt(fx * fx + fy * fy)
    thr = np.percentile(mag, 93)
    edge = np.clip((mag - thr) / max(float(np.percentile(mag, 99.5) - thr), 1e-6), 0, 1)
    edge_ov = arr.copy()
    # 强梯度 → 红色叠加（越强越红）
    edge_ov[..., 0] = np.clip(edge_ov[..., 0] * (1 - edge[..., None][..., 0] * 0.75) + edge * 0.95, 0, 1)
    edge_ov[..., 1] = np.clip(edge_ov[..., 1] * (1 - edge[..., None][..., 0] * 0.75), 0, 1)
    edge_ov[..., 2] = np.clip(edge_ov[..., 2] * (1 - edge[..., None][..., 0] * 0.75), 0, 1)
    edge_panel = Image.fromarray((edge_ov * 255).astype(np.uint8))

    # ---------- 物体：人脸 478 点 ----------
    obj = orig.copy()
    j = json.load(open(LM, encoding="utf-8"))
    faces = j.get("faces", [])
    if faces:
        first = faces[0]["pts"]
        a0 = np.array(first, dtype=np.float32)
        if a0.ndim == 1:
            pts = a0.reshape(-1, 3)[:, :3]
        elif a0.ndim == 2:
            pts = a0[:, :3]
        else:
            pts = a0.reshape(478, -1)[:, :3]
        mx = float(np.max(np.abs(pts[:, :2])))
        if mx > 1.5:
            pts[:, 0] /= 984.0
            pts[:, 1] /= 1368.0
        dr = ImageDraw.Draw(obj)
        for (u, v, _z) in pts:
            x, y = float(u) * W, float(v) * H
            dr.ellipse([x - 2, y - 2, x + 2, y + 2], fill=(60, 255, 140))
    obj_panel = obj

    # ---------- 拼版 ----------
    cell_w, cell_h = W, H
    pad = 22
    header_h = 96
    label_h = 54
    cols, rows = 3, 2
    sheet_w = pad + cols * (cell_w + pad)
    sheet_h = header_h + rows * (cell_h + label_h + pad) + pad
    sheet = Image.new("RGB", (sheet_w, sheet_h), (14, 17, 23))
    dr = ImageDraw.Draw(sheet)
    f_title = load_font(34)
    f_label = load_font(24)
    f_sub = load_font(16)
    dr.text((pad + 6, 20), "场景场识别：底图里被「看见」的凹凸、明暗、褶皱缝隙与物体", font=f_title, fill=(238, 244, 252))
    dr.text((pad + 6, 64), "底图 test/warm_shirt.jpg · 984×1368 · 离线端侧模型（Depth Anything V2 Small + Face Landmarker）", font=f_sub, fill=(150, 163, 184))

    panels = [
        (orig, "① 原图", "用户看到的底图"),
        (depth_panel, "② 凹凸 · 深度图", "橙=近 蓝=远 · 深度 518×686 放大 · 看大起伏（胸/肩/脸）"),
        (relief, "③ 凹凸 · 深度浮雕", "对深度求法线打光 → 看体积和大的折面"),
        (shade_panel, "④ 明暗 · 亮度细节", "亮度÷局部均值 · 蓝=暗褶 暖=高光 → 每道褶皱/缝隙的明暗"),
        (edge_panel, "⑤ 褶皱/缝隙 · 强梯度", "小尺度亮度梯度最强的 7% 标红 → 褶皱脊线、衣服边缘"),
        (obj_panel, "⑥ 物体 · 人脸 478 点", "Face Landmarker 输出 · 脸/眼/鼻/嘴/轮廓位置"),
    ]
    for idx, (im, title, sub) in enumerate(panels):
        r, c = divmod(idx, cols)
        x = pad + c * (cell_w + pad)
        y = header_h + r * (cell_h + label_h + pad)
        sheet.paste(im.convert("RGB"), (x, y + label_h))
        dr.text((x + 4, y + 4), title, font=f_label, fill=(120, 220, 250))
        dr.text((x + 4, y + 32), sub, font=f_sub, fill=(146, 158, 178))
    out = OUT / "scene_field_warm_shirt.png"
    sheet.save(out)
    print("saved", out, sheet.size)
    # 也单独输出一张深度的浮雕大图（方便看清）
    relief.save(OUT / "scene_depth_relief_warm_shirt.png")
    print("saved", OUT / "scene_depth_relief_warm_shirt.png", relief.size)

    # 衬衫局部放大：看清褶皱/缝隙的明暗与边缘
    box = (76, 286, 414, 656)   # 在 492×684 的格子坐标里裁衬衫
    tw, th = (box[2] - box[0]) * 2, (box[3] - box[1]) * 2
    zoom = [
        (orig.crop(box), "原图 · 衬衫局部（2× 放大）", "褶皱在照片里的样子"),
        (shade_panel.crop(box), "明暗 · 亮度细节", "蓝=暗沟/阴影，暖=亮脊/高光 → 褶皱、缝隙的明暗层次"),
        (edge_panel.crop(box), "褶皱 / 缝隙 · 强梯度", "红色 = 亮度变化最陡的地方（褶皱脊线、门襟、衣边）"),
        (relief.crop(box), "凹凸 · 深度浮雕", "深度图的法线打光：看胸、肩、衣身的大起伏与折面"),
    ]
    zp, zh = 20, 88
    zl = 56
    zsheet = Image.new("RGB", (2 * tw + 3 * zp, zh + 2 * (th + zl + zp) + zp), (14, 17, 23))
    zd = ImageDraw.Draw(zsheet)
    zd.text((zp + 4, 14), "衬衫局部：场景场实际「看见」的褶皱、缝隙、明暗、凹凸", font=load_font(30), fill=(238, 244, 252))
    zd.text((zp + 4, 54), "来自同一张底图、同一份模型输出（不是生成图）", font=f_sub, fill=(150, 163, 184))
    for i, (im, title, sub) in enumerate(zoom):
        r, c = divmod(i, 2)
        x = zp + c * (tw + zp)
        y = zh + r * (th + zl + zp)
        zsheet.paste(im.resize((tw, th), Image.LANCZOS).convert("RGB"), (x, y + zl))
        zd.text((x + 4, y + 2), title, font=f_label, fill=(120, 220, 250))
        zd.text((x + 4, y + 30), sub, font=f_sub, fill=(146, 158, 178))
    zout = OUT / "scene_field_shirt_closeup.png"
    zsheet.save(zout)
    print("saved", zout, zsheet.size)


if __name__ == "__main__":
    main()
