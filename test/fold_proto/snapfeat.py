import json, math
import numpy as np
from snap import gradient, sample

rows = json.load(open("sweep_building.json"))
gx, gy = gradient("../building.png")


def profile(seg):
    (x1, y1), (x2, y2) = seg
    L = math.hypot(x2 - x1, y2 - y1)
    ex, ey = (x2 - x1) / L, (y2 - y1) / L
    nx, ny = -ey, ex
    ts = np.linspace(-0.42 * L, 0.42 * L, 61)
    xs = 0.5 * (x1 + x2) + ts * ex
    ys = 0.5 * (y1 + y2) + ts * ey
    ax, ay = sample(gx, gy, xs, ys)
    val = np.abs(ax * nx + ay * ny)
    cap = np.minimum(val, 60.0)
    on = val > 8.0
    best = cur = 0
    for v in on:
        cur = cur + 1 if v else 0
        best = max(best, cur)
    return float(np.median(cap)), float(on.mean()), best / len(on), float(np.percentile(cap, 25))


print("%-3s %-34s score med  f8  run  p25" % ("grp", "quad"))
for r in rows:
    if not r["pred"]:
        continue
    e0, e1 = r["snap_err"]
    grp = "GT" if min(max(e0), max(e1)) <= 12 else "OTH"
    med, f8, run, p25 = profile(r["snap"])
    print("%-3s %-34s %5.1f %4.1f %.2f %.2f %4.1f" % (grp, str(r["quad"]), r["score"], med, f8, run, p25))
