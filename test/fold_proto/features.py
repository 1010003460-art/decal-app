import json, math
import numpy as np
from proto import load, inside_quad
from proto2 import analyze2

W, H = 980, 658
D = load("building.bin")
dh, dw = D.shape


def sample(px, py):
    fx = px * dw / W - 0.5
    fy = py * dh / H - 0.5
    x0 = np.clip(np.floor(fx).astype(int), 0, dw - 2)
    y0 = np.clip(np.floor(fy).astype(int), 0, dh - 2)
    ax = np.clip(fx - x0, 0, 1)
    ay = np.clip(fy - y0, 0, 1)
    return (D[y0, x0] * (1 - ax) * (1 - ay) + D[y0, x0 + 1] * ax * (1 - ay)
            + D[y0 + 1, x0] * (1 - ax) * ay + D[y0 + 1, x0 + 1] * ax * ay)


def continuity(seg, quad, c1, c2, delta):
    (x1, y1), (x2, y2) = seg
    L = math.hypot(x2 - x1, y2 - y1)
    ex, ey = (x2 - x1) / L, (y2 - y1) / L
    nx, ny = -ey, ex
    s1 = c1[0] * nx / W + c1[1] * ny / H
    s2 = c2[0] * nx / W + c2[1] * ny / H
    ts = np.linspace(-0.35 * L, 0.35 * L, 31)
    px = 0.5 * (x1 + x2) + ts * ex
    py = 0.5 * (y1 + y2) + ts * ey
    xp, yp = px + nx * delta, py + ny * delta
    xm, ym = px - nx * delta, py - ny * delta
    ok = (inside_quad(xp, yp, quad) & inside_quad(xm, ym, quad))
    zp = sample(xp, yp)[ok]
    zm = sample(xm, ym)[ok]
    if len(zp) < 3:
        return None
    jump = zp - zm
    pred = delta * (s1 + s2)
    misfit = np.abs(jump - pred)
    return float(np.median(misfit)), float(np.median(np.abs(jump)))


def main():
    rows = json.load(open("sweep_building.json"))
    out = []
    for r in rows:
        if not r["pred"] or "snap" not in r:
            continue
        res = analyze2("q", "building.bin", W, H, r["quad"])
        c1, c2 = res["c1"], res["c2"]
        rng = res.get("tau", 0.0) / 0.015
        m3 = continuity(r["snap"], r["quad"], c1, c2, 3.0)
        m6 = continuity(r["snap"], r["quad"], c1, c2, 6.0)
        e0, e1 = r["snap_err"]
        grp = "GT" if min(max(e0), max(e1)) <= 12 else "OTH"
        g1 = math.hypot(c1[0], c1[1])
        g2 = math.hypot(c2[0], c2[1])
        cosn = abs(c1[0] * c2[0] + c1[1] * c2[1]) / max(g1 * g2, 1e-9)
        out.append((grp, r["quad"], r["score"], r["da"], r["off"], r["ratio"], res["rms2"], rng,
                    m3, m6, g1, g2, cosn, r["snap"]))
    out.sort(key=lambda t: (t[0], -(t[8][0] if t[8] else 0)))
    print("%-3s %-30s score  da off ratio rms2  rng   mis3   mis6 | g1    g2   cosn" % ("grp", "quad"))
    for (grp, q, score, da, off, ratio, rms2, rng, m3, m6, g1, g2, cosn, sn) in out:
        a = (m3[0] / rng) if m3 else -1
        b = (m6[0] / rng) if m6 else -1
        print("%-3s %-30s %5.1f %3d %3d %5.2f %.4f %.3f  %5.3f %5.3f | %.2f %.2f %.2f" % (
            grp, str(q), score, da, off, ratio, rms2, rng, a, b, g1, g2, cosn))
    for grp in ("GT", "OTH"):
        sub = [t for t in out if t[0] == grp]
        for label, vals in (("mis3/rng", [(t[8][0] / t[7]) for t in sub if t[8]]),
                            ("mis6/rng", [(t[9][0] / t[7]) for t in sub if t[9]]),
                            ("score", [t[2] for t in sub]),
                            ("abs(da)", [abs(t[3]) for t in sub])):
            v = np.array(vals)
            print("%s %-9s n=%d min %.3f med %.3f p90 %.3f max %.3f" % (
                grp, label, len(v), v.min(), np.median(v), np.percentile(v, 90), v.max()))


if __name__ == "__main__":
    main()
