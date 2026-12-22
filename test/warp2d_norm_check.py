"""单独验证 2D 弧长 LUT 的「归一化跨度」这一坑。

两个变体只差一行：
  raw  : span = max(raw) - min(raw)            （Warp.lut2D / lut 现行口径）
  res  : span = max(sm - plane) - min(sm - plane) （旧写法：用残差自身跨度）

预期：
  raw  → 平面残差为 0 → gate 趋 0 → 恒等；有噪声/曲率时才按真实幅度起效
  res  → 平面做了高斯平滑后边界被截断出 ~1e-3 的残差，除以极小的残差跨度就被放大成
         满幅假弯（残差被拉满 ±1），越平越扭；常数深度更是把数值噪声当曲率。

用法：python test/warp2d_norm_check.py
"""
import json
import pathlib
import sys

import numpy as np

HERE = pathlib.Path(__file__).parent
sys.path.insert(0, str(HERE))
import warp_lut as WL  # noqa: E402

ROWS, COLS = WL.ROWS, WL.COLS
SIGMA, GAIN, FLAT_GATE, MAX_SLOPE = 2.0, 0.7, 0.02, 3.0


def lut_variant(raw, mode):
    """与 Warp.lut2D 同数学，只切换 span 口径。返回 (u, v, info) 或 None。"""
    span_pre = max(float(raw.max() - raw.min()), 1e-6)
    # 旧写法（res）只在残差跨度上判退化，raw 跨度门限是后加的；这里忠实复现两者
    if mode == "raw" and span_pre <= 0.004:
        return None

    sm = np.array([WL.smooth1d(row, SIGMA) for row in raw])
    sm = np.array([WL.smooth1d(col, SIGMA) for col in sm.T]).T
    xs = np.tile(np.linspace(-1, 1, COLS), (ROWS, 1))
    ys = np.tile(np.linspace(-1, 1, ROWS)[:, None], (1, COLS))
    A = np.stack([xs.ravel(), ys.ravel(), np.ones(ROWS * COLS)], 1)
    coef, *_ = np.linalg.lstsq(A, sm.ravel(), rcond=None)
    res_raw = sm - (A @ coef).reshape(ROWS, COLS)

    if mode == "res":
        span = max(float(res_raw.max() - res_raw.min()), 1e-9)
    else:
        span = span_pre
    res = res_raw / span
    rms = float(np.sqrt((res ** 2).mean()))
    gate = min(1.0, rms / FLAT_GATE)
    if gate < 1e-4:
        return None

    du, dv = 1.0 / (COLS - 1), 1.0 / (ROWS - 1)
    gx = np.zeros_like(res)
    gy = np.zeros_like(res)
    for c in range(COLS):
        lo, hi = max(c - 1, 0), min(c + 1, COLS - 1)
        gx[:, c] = (res[:, hi] - res[:, lo]) / ((hi - lo) * du)
    for r in range(ROWS):
        lo, hi = max(r - 1, 0), min(r + 1, ROWS - 1)
        gy[r, :] = (res[hi, :] - res[lo, :]) / ((hi - lo) * dv)
    gu = np.clip(GAIN * gate * gx, -MAX_SLOPE, MAX_SLOPE)
    gv = np.clip(GAIN * gate * gy, -MAX_SLOPE, MAX_SLOPE)

    def integrate(g, axis):
        step = np.sqrt(1.0 + g * g)
        if axis == 1:
            arc = np.concatenate([np.zeros((ROWS, 1)),
                                  np.cumsum((step[:, :-1] + step[:, 1:]) * 0.5, axis=1)], 1)
            return arc / np.maximum(arc[:, -1:], 1e-9)
        arc = np.concatenate([np.zeros((1, COLS)),
                              np.cumsum((step[:-1, :] + step[1:, :]) * 0.5, axis=0)], 0)
        return arc / np.maximum(arc[-1:, :], 1e-9)

    info = dict(span=span, span_raw=span_pre, rms=rms, gate=gate,
                res=res_raw, gu=(float(gu.min()), float(gu.max())),
                gv=(float(gv.min()), float(gv.max())))
    return integrate(gu, 1), integrate(gv, 0), info


def sample_synthetic(fn, w=128, h=128):
    v = np.zeros((h, w), np.float64)
    for y in range(h):
        ny = 2.0 * y / (h - 1) - 1.0
        for x in range(w):
            nx = 2.0 * x / (w - 1) - 1.0
            v[y, x] = np.clip(fn(nx, ny), 0.0, 1.0)
    return v


def grid_from(dep, Hm, center, half, rot, imgW, imgH):
    dh, dw = dep.shape
    ca, sa = np.cos(np.radians(rot)), np.sin(np.radians(rot))
    tu = np.linspace(0, 1, COLS)
    tv = np.linspace(0, 1, ROWS)
    raw = np.zeros((ROWS, COLS))
    for r, v in enumerate(tv):
        ey = (2 * v - 1) * half[1]
        ex = (2 * tu - 1) * half[0]
        dx, dy = ca * ex - sa * ey, sa * ex + ca * ey
        P = np.stack([center[0] + dx, center[1] + dy, np.ones(COLS)], 0)
        Q = Hm @ P
        px, py = Q[0] / Q[2], Q[1] / Q[2]
        raw[r] = WL.bilin(dep, px * dw / imgW, py * dh / imgH)
    return raw


def measure(lu, lv):
    tu = np.tile(np.linspace(0, 1, COLS), (ROWS, 1))
    tv = np.tile(np.linspace(0, 1, ROWS)[:, None], (1, COLS))
    if lu is None:
        return dict(maxdev_u=0.0, maxdev_v=0.0, mid_u=1.0, mid_v=1.0, shape=0.0)
    su = np.gradient(lu, axis=1) * (COLS - 1)
    sv = np.gradient(lv, axis=0) * (ROWS - 1)
    return dict(
        maxdev_u=float(np.abs(lu - tu).max()),
        maxdev_v=float(np.abs(lv - tv).max()),
        mid_u=float(np.median(su[:, COLS // 2])),
        mid_v=float(np.median(sv[ROWS // 2, :])),
        # 形变总量：u 偏离恒等的平均幅度，直观表示「扭了多少」
        shape=float(np.abs(lu - tu).mean() + np.abs(lv - tv).mean()),
    )


def report(name, raw):
    print(f"\n=== {name} ===  raw 跨度={raw.max() - raw.min():.5f}")
    for mode in ("raw", "res"):
        got = lut_variant(raw, mode)
        if got is None:
            print(f"  {mode}: null（判平面 → 恒等）")
            continue
        lu, lv, info = got
        m = measure(lu, lv)
        print(f"  {mode}: span={info['span']:.6f} rms={info['rms']:.5f} gate={info['gate']:.3f} "
              f"| u 最大偏离={m['maxdev_u']:.4f} 平均形变={m['shape']:.4f} "
              f"u中心拉伸={m['mid_u']:.3f} v中心拉伸={m['mid_v']:.3f} "
              f"gu=[{info['gu'][0]:.2f},{info['gu'][1]:.2f}]")


def main():
    # 1) 合成平面（与 Warp2DTest.planeIsIdentity 同）
    def plane(x, y):
        return 0.55 + 0.20 * x + 0.10 * y

    dep = sample_synthetic(plane)
    Hm = WL.dlt([(0, 0), (128, 0), (128, 128), (0, 128)])
    raw = grid_from(dep, Hm, (0.5, 0.5), (0.4, 0.4), 0, 128, 128)
    report("合成平面 0.55+0.20x+0.10y", raw)

    # 2) 平面 + 0.008 噪声（与 Warp2DTest.noisePlaneStillIdentity 同）
    def noise(x, y):
        v = np.sin(x * 127.1 + y * 311.7) * 43758.5453
        return (v - np.floor(v)) - 0.5

    dep_n = sample_synthetic(lambda x, y: plane(x, y) + noise(x, y) * 0.008)
    report("平面+0.008 噪声", grid_from(dep_n, Hm, (0.5, 0.5), (0.4, 0.4), 0, 128, 128))

    # 2b) 平面 + 更小噪声 1e-4（只够把浮点边界效应放大）
    dep_t = sample_synthetic(lambda x, y: plane(x, y) + noise(x, y) * 1e-4)
    report("平面+1e-4 噪声", grid_from(dep_t, Hm, (0.5, 0.5), (0.4, 0.4), 0, 128, 128))

    # 2c) 常数深度 + 1e-6 量化噪声：raw 跨度 1e-6 直接判平面；res 把量化噪声拉满
    dep_c = sample_synthetic(lambda x, y: 0.5 + 1e-6 * ((x * 7 + y * 3) % 1.0))
    report("常数深度+1e-6 噪声", grid_from(dep_c, Hm, (0.5, 0.5), (0.4, 0.4), 0, 128, 128))

    # 契约回归：与 Warp2DTest.checkIdentity 同门槛（平面 2e-3 / 噪声平面 6e-3）
    dep_clean = sample_synthetic(plane)
    dep_noise = sample_synthetic(lambda x, y: plane(x, y) + noise(x, y) * 0.008)
    tol = {"clean": 2e-3, "noise": 6e-3}
    for label, dd in (("clean", dep_clean), ("noise", dep_noise)):
        raw = grid_from(dd, Hm, (0.5, 0.5), (0.4, 0.4), 0, 128, 128)
        for mode in ("raw", "res"):
            got = lut_variant(raw, mode)
            if got is None:
                verdict = "PASS(恒等)"
            else:
                m = measure(got[0], got[1])
                dev = max(m["maxdev_u"], m["maxdev_v"])
                verdict = ("PASS" if dev < tol[label] else "FAIL") + f"(maxdev={dev:.4f})"
            print(f"  [Warp2DTest 契约 {label}/{mode}] {verdict}")

    # 3) 真实数据：白墙 / 瓶身 / 面颊
    cases = [
        ("building", ([560, 210], [700, 190], [700, 330], [560, 350]), (0.5, 0.5), 0.45),
        ("bottle", ([172, 250], [296, 250], [296, 460], [172, 460]), (0.5, 0.5), 0.45),
        ("face", ([150, 300], [500, 300], [510, 700], [140, 700]), (0.5, 0.5), 0.45),
    ]
    for tag, corners, center, hu in cases:
        info = json.loads((HERE / f"chk_{tag}.json").read_text(encoding="utf-8"))
        photo = WL.Image.open(HERE / info["img"])
        W, H = photo.size
        dep = np.asarray(WL.Image.open(HERE.parent / f"depthmaps/{tag}_depth.png").convert("L"),
                         np.float32) / 255.0
        Hm = WL.dlt(corners)
        half = WL.app_half(Hm, center, hu, 1.0)
        raw = grid_from(dep.astype(np.float64), Hm, center, half, 0, W, H)
        report(f"真实 {tag}", raw)

    print("\n结论：raw 口径下平面 gate→0 或严格恒等，残差幅度天然受原始深度跨度约束；"
          "res 口径把边界/噪声残差拉满 ±1，平面也会扭。")


if __name__ == "__main__":
    main()
