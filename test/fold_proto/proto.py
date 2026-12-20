import struct, math, sys
import numpy as np

def load(path):
    with open(path, "rb") as f:
        w, h = struct.unpack(">ii", f.read(8))
        d = np.frombuffer(f.read(), dtype=">f4")
    assert d.size == w * h
    return d.reshape(h, w).astype(np.float64)

def parse_quad(s):
    nums = [float(v) for v in s.replace(",", " ").split()]
    assert len(nums) == 8
    return [(nums[i], nums[i + 1]) for i in range(0, 8, 2)]

def inside_quad(px, py, quad):
    area = 0.0
    for i in range(4):
        x1, y1 = quad[i]
        x2, y2 = quad[(i + 1) % 4]
        area += x1 * y2 - x2 * y1
    sign = 1.0 if area > 0 else -1.0
    ok = np.ones(px.shape, bool)
    for i in range(4):
        x1, y1 = quad[i]
        x2, y2 = quad[(i + 1) % 4]
        ok &= sign * ((x2 - x1) * (py - y1) - (y2 - y1) * (px - x1)) >= 0
    return ok

def fit_plane(x, y, z):
    A = np.stack([x, y, np.ones_like(x)], 1)
    c, *_ = np.linalg.lstsq(A, z, rcond=None)
    return c

def apply_plane(c, x, y):
    return c[0] * x + c[1] * y + c[2]

def clip_line_to_quad(a, b, c, quad):
    pts = []
    for i in range(4):
        x1, y1 = quad[i]
        x2, y2 = quad[(i + 1) % 4]
        s1 = a * x1 + b * y1 + c
        s2 = a * x2 + b * y2 + c
        if abs(s1) < 1e-9 and abs(s2) < 1e-9:
            pts += [(x1, y1), (x2, y2)]
        elif abs(s1) < 1e-9:
            pts.append((x1, y1))
        elif abs(s2) < 1e-9:
            pts.append((x2, y2))
        elif s1 * s2 < 0:
            t = s1 / (s1 - s2)
            pts.append((x1 + t * (x2 - x1), y1 + t * (y2 - y1)))
    uniq = []
    for p in pts:
        if not any(math.hypot(p[0] - q[0], p[1] - q[1]) < 1e-6 for q in uniq):
            uniq.append(p)
    if len(uniq) < 2:
        return None
    best = None
    for i in range(len(uniq)):
        for j in range(i + 1, len(uniq)):
            d = math.hypot(uniq[i][0] - uniq[j][0], uniq[i][1] - uniq[j][1])
            if best is None or d > best[0]:
                best = (d, uniq[i], uniq[j])
    return best

def dist_point_line(px, py, a, b, c):
    return abs(a * px + b * py + c) / math.hypot(a, b)
