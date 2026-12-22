# -*- coding: utf-8 -*-
"""整脸/下颌探针用竖版棋盘格贴花（512x788，aspect 0.65）：看轮廓裁剪、下颌续接与阴影。"""
import pathlib
from PIL import Image, ImageDraw

w, h = 512, 788
im = Image.new("RGBA", (w, h), (0, 0, 0, 0))
d = ImageDraw.Draw(im)
cell = 32
for gy in range(0, h // cell + 1):
    for gx in range(0, w // cell + 1):
        if (gx + gy) % 2 == 0:
            col = (235, 235, 235, 255)
        else:
            col = (30, 110, 160, 255)
        d.rectangle([gx * cell, gy * cell, (gx + 1) * cell - 1, (gy + 1) * cell - 1], fill=col)
# 中心红色圆圈（看中轴是否被拉歪）
cx, cy = w // 2, h // 2
r = 130
d.ellipse([cx - r, cy - r, cx + r, cy + r], outline=(225, 50, 45, 255), width=10)
# 水平/竖直细参考线
d.line([0, cy, w, cy], fill=(225, 50, 45, 200), width=3)
d.line([cx, 0, cx, h], fill=(225, 50, 45, 200), width=3)
out = pathlib.Path(__file__).parent / "android_probe" / "phase4"
out.mkdir(parents=True, exist_ok=True)
p = out / "decal_checker.png"
im.save(p)
print("saved", p, im.size)
