"""Canvas 网格分片可行性离线验证（不改 Android 代码）。

用 golden 人脸 LUT（test/fixtures/face_surface_lut.bin，127×64 RGBA）验证：
  把「目标贴花框」切成 N×N 格，每格四角查 LUT 得源四边形 (u′,v′)，
  求一个局部单应（等价于 Android Matrix.setPolyToPoly），格内逐像素用该单应采样贴花。
与 shader 的全分辨率 LUT 双线性逆采样逐像素对比 MAE / p95 / 最大差。

用法：python test/mesh_tile_check.py
"""
import pathlib
import numpy as np
from PIL import Image, ImageDraw

HERE = pathlib.Path(__file__).parent
COLS, ROWS = 127, 64
BOX = (218, 448, 470, 574)  # 与 FaceSurfaceGoldenTest / surface_lut.py 一致
X0, Y0, X1, Y1 = BOX


def load_lut():
    raw = np.fromfile(HERE / "fixtures" / "face_surface_lut.bin", dtype="<f4")
    assert raw.size == COLS * ROWS * 4, (raw.size, COLS * ROWS * 4)
    return raw.reshape(ROWS, COLS, 4)


def sample_lut(grid, s, t):
    """双线性采样 LUT 的一个通道；s,t ∈ [0,1] 为目标框归一化坐标。"""
    gx = np.clip(s, 0, 1) * (COLS - 1)
    gy = np.clip(t, 0, 1) * (ROWS - 1)
    x0 = np.floor(gx).astype(np.int32)
    y0 = np.floor(gy).astype(np.int32)
    x1 = np.minimum(x0 + 1, COLS - 1)
    y1 = np.minimum(y0 + 1, ROWS - 1)
    fx = (gx - x0)[..., None]
    fy = (gy - y0)[..., None]
    a = grid[y0, x0] * (1 - fx) + grid[y0, x1] * fx
    b = grid[y1, x0] * (1 - fx) + grid[y1, x1] * fx
    return a * (1 - fy) + b * fy


def homography(src4, dst4):
    """4 点单应：dst4 → src4（与 shared/Homography.solve 同口径，8×8 高斯消元）。"""
    a = np.zeros((8, 9), dtype=np.float64)
    for i in range(4):
        x, y = dst4[i]
        u, v = src4[i]
        a[2 * i] = [x, y, 1, 0, 0, 0, -u * x, -u * y, u]
        a[2 * i + 1] = [0, 0, 0, x, y, 1, -v * x, -v * y, v]
    for col in range(8):
        piv = col + np.argmax(np.abs(a[col:, col]))
        if abs(a[piv, col]) < 1e-12:
            return None
        a[[col, piv]] = a[[piv, col]]
        a[col] /= a[col, col]
        for r in range(8):
            if r != col:
                a[r] -= a[r, col] * a[col]
    h = np.append(a[:8, 8], 1.0)
    return h.reshape(3, 3)


def make_decal():
    """合成贴花：棋盘格 + 文字，能看出形变与锯齿。"""
    w, h = 512, 256
    im = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    dr = ImageDraw.Draw(im)
    cell = 32
    for y in range(0, h, cell):
        for x in range(0, w, cell):
            if ((x // cell) + (y // cell)) % 2 == 0:
                dr.rectangle([x, y, x + cell - 1, y + cell - 1], fill=(80, 220, 255, 255))
            else:
                dr.rectangle([x, y, x + cell - 1, y + cell - 1], fill=(255, 120, 60, 255))
    dr.rectangle([40, 90, 470, 165], fill=(15, 20, 30, 230))
    dr.text((120, 112), "MAX  TILE  CHECK", fill=(255, 255, 255, 255))
    return np.asarray(im, dtype=np.float32) / 255.0


def bilinear_sample(decal, u, v):
    dh, dw = decal.shape[:2]
    fx = np.clip(u, 0, 1) * (dw - 1)
    fy = np.clip(v, 0, 1) * (dh - 1)
    x0 = np.floor(fx).astype(np.int32)
    y0 = np.floor(fy).astype(np.int32)
    x1 = np.minimum(x0 + 1, dw - 1)
    y1 = np.minimum(y0 + 1, dh - 1)
    tx = (fx - x0)[..., None]
    ty = (fy - y0)[..., None]
    a = decal[y0, x0] * (1 - tx) + decal[y0, x1] * tx
    b = decal[y1, x0] * (1 - tx) + decal[y1, x1] * tx
    return a * (1 - ty) + b * ty


def main():
    lut = load_lut()
    decal = make_decal()
    bw, bh = X1 - X0, Y1 - Y0
    ys, xs = np.mgrid[0:bh, 0:bw]
    s = (xs + 0.5) / bw
    t = (ys + 0.5) / bh

    # 参照：shader 全分辨率双线性逆采样
    ref_uv = sample_lut(lut[..., :2], s, t)
    ref_occ = sample_lut(lut[..., 2:3], s, t)
    ref = bilinear_sample(decal, ref_uv[..., 0], ref_uv[..., 1])
    ref[..., :3] *= ref_occ
    ref[..., 3] *= ref_occ[..., 0]

    print(f"golden LUT {COLS}x{ROWS}  box {bw}x{bh}  occ>0.5: {(ref_occ > 0.5).mean()*100:.1f}%")
    for n in (4, 6, 8, 10, 12, 16):
        out = np.zeros_like(ref)
        local = np.array([[0, 0], [1, 0], [1, 1], [0, 1]], dtype=np.float64)
        for j in range(n):
            for i in range(n):
                s0, s1 = i / n, (i + 1) / n
                t0, t1 = j / n, (j + 1) / n
                # 四角查 LUT 得源四边形（目标局部 (0,0)(1,0)(1,1)(0,1) → 源 u′/v′）
                src4 = np.array([
                    sample_lut(lut[..., :2], np.array(s0), np.array(t0)),
                    sample_lut(lut[..., :2], np.array(s1), np.array(t0)),
                    sample_lut(lut[..., :2], np.array(s1), np.array(t1)),
                    sample_lut(lut[..., :2], np.array(s0), np.array(t1)),
                ], dtype=np.float64)
                H = homography(src4, local)
                if H is None:
                    continue
                # 该格像素的局部坐标（ys 为行=t 方向，xs 为列=s 方向）
                y0p, y1p = j * bh // n, (j + 1) * bh // n
                x0p, x1p = i * bw // n, (i + 1) * bw // n
                gx = (xs[y0p:y1p, x0p:x1p] + 0.5) / bw
                gy = (ys[y0p:y1p, x0p:x1p] + 0.5) / bh
                lx = (gx - s0) / (s1 - s0)
                ly = (gy - t0) / (t1 - t0)
                p = np.stack([lx, ly, np.ones_like(lx)], -1)
                q = p @ H.T
                z = np.maximum(q[..., 2:3], 1e-6)
                u = q[..., 0:1] / z
                v = q[..., 1:2] / z
                c = bilinear_sample(decal, u[..., 0], v[..., 0])
                oc = sample_lut(lut[..., 2:3], gx, gy)
                c[..., :3] *= oc
                c[..., 3] *= oc[..., 0]
                out[y0p:y1p, x0p:x1p] = c
        diff = np.abs(out - ref)
        # 只在有贴花可见区比较（occ>0.05）
        vis = ref_occ[..., 0] > 0.05
        mae = diff[vis].mean() * 255
        p95 = np.percentile(diff[vis], 95) * 255
        mx = diff[vis].max() * 255
        print(f"网格 {n:2d}×{n:<2d} ({n*n:3d} 片): MAE={mae:6.2f}/255  p95={p95:6.2f}  max={mx:6.1f}")
        if n == 8:
            Image.fromarray((np.clip(out, 0, 1) * 255).astype(np.uint8)).save(HERE / "mesh_tile_8x8.png")
    Image.fromarray((np.clip(ref, 0, 1) * 255).astype(np.uint8)).save(HERE / "mesh_tile_ref.png")
    print("saved mesh_tile_ref.png, mesh_tile_8x8.png")


if __name__ == "__main__":
    main()
