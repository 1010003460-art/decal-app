import json, math
import numpy as np
from proto import load, inside_quad
from proto2 import analyze2

W, H = 980, 658
D = load("building.bin")
dh, dw = D.shape
rows = json.load(open("sweep_building.json"))
GTS = [("crease", (677, 176, 743, 403)), ("roof", (743, 403, 870, 450))]


def purity(quad, seg, r):
    qd = [(x * dw / W, y * dh / H) for x, y in quad]
    yy, xx = np.mgrid[0:dh, 0:dw]
    m = inside_quad(xx + 0.5, yy + 0.5, qd)
    X = (xx[m] + 0.5) * W / dw
    Y = (yy[m] + 0.5) * H / dh
    z = D[m]
    ok = z > 1e-3
    X, Y, z = X[ok], Y[ok], z[ok]
    ux, vy = X / W - 0.5, Y / H - 0.5
    c1, c2, tau = r["c1"], r["c2"], r["tau"]
    r1 = np.abs(z - (c1[0] * ux + c1[1] * vy + c1[2]))
    r2 = np.abs(z - (c2[0] * ux + c2[1] * vy + c2[2]))
    l1 = (r1 <= r2) & (r1 < tau)
    l2 = (r2 < r1) & (r2 < tau)
    (x1, y1), (x2, y2) = seg
    a, b, c = y1 - y2, x2 - x1, x1 * y2 - x2 * y1
    s = a * X + b * Y + c
    sp, sm = s >= 0, s < 0
    p1 = (l1 & sp).sum() + (l2 & sm).sum()
    p2 = (l1 & sm).sum() + (l2 & sp).sum()
    tot = int(l1.sum() + l2.sum())
    return max(p1, p2) / max(tot, 1)


for r in rows:
    if not r["pred"]:
        continue
    res = analyze2("q", "building.bin", W, H, r["quad"])
    e0, e1 = r["snap_err"]
    grp = "GT" if min(max(e0), max(e1)) <= 12 else "OTH"
    p = purity(r["quad"], r["snap"], res)
    print("%-3s %-34s da=%4d off=%4d purity=%.2f score=%4.1f" % (grp, str(r["quad"]), r["da"], r["off"], p, r["score"]))
