import math
import numpy as np
from PIL import Image

def gradient(path):
    g = np.asarray(Image.open(path).convert("L"), dtype=np.float64)
    gx = np.zeros_like(g)
    gy = np.zeros_like(g)
    gx[:, 1:-1] = g[:, 2:] - g[:, :-2]
    gy[1:-1, :] = g[2:, :] - g[:-2, :]
    return gx, gy

def sample(gx, gy, xs, ys):
    h, w = gx.shape
    xs = np.clip(xs, 0, w - 1.001)
    ys = np.clip(ys, 0, h - 1.001)
    x0 = xs.astype(int)
    y0 = ys.astype(int)
    fx = xs - x0
    fy = ys - y0
    def bil(a):
        return (a[y0, x0] * (1 - fx) * (1 - fy) + a[y0, x0 + 1] * fx * (1 - fy)
                + a[y0 + 1, x0] * (1 - fx) * fy + a[y0 + 1, x0 + 1] * fx * fy)
    return bil(gx), bil(gy)

def snap(gx, gy, seg, quad, angle_span=12, off_span=25, ang_step=1, off_step=2):
    (x1, y1), (x2, y2) = seg
    cx, cy = 0.5 * (x1 + x2), 0.5 * (y1 + y2)
    base = math.atan2(y2 - y1, x2 - x1)
    L = math.hypot(x2 - x1, y2 - y1)
    ts = np.linspace(-0.42 * L, 0.42 * L, max(8, int(L)))
    best = None
    for da in range(-angle_span, angle_span + 1, ang_step):
        th = base + math.radians(da)
        ex, ey = math.cos(th), math.sin(th)
        nx, ny = -ey, ex
        xs0 = cx + ts * ex
        ys0 = cy + ts * ey
        for s in range(-off_span, off_span + 1, off_step):
            xs = xs0 + nx * s
            ys = ys0 + ny * s
            ax, ay = sample(gx, gy, xs, ys)
            val = np.abs(ax * nx + ay * ny)
            score = float(np.mean(np.minimum(val, 60.0)))
            if best is None or score > best[0]:
                best = (score, da, s, ex, ey, nx, ny)
    score, da, s, ex, ey, nx, ny = best
    px = cx + nx * s
    py = cy + ny * s
    A = nx
    B = ny
    C = -(nx * px + ny * py)
    from proto import clip_line_to_quad
    q = clip_line_to_quad(A, B, C, quad)
    return q, score, da, s
