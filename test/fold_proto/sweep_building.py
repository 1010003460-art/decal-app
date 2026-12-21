import math, json
import numpy as np
from PIL import Image, ImageDraw
from proto import dist_point_line, load
from proto2 import analyze2, continuity_rel, side_purity
from snap import gradient, snap as snap_fn
from decide import decide

W, H = 980, 658
DUMP = "building.bin"
IMG = "../building.png"
GTS = [("crease", (677, 176, 743, 403)), ("roof", (743, 403, 870, 450))]
SIZES = [(150, 110), (230, 170)]
STRIDE = 70


def line_of(p, q):
    x1, y1 = p
    x2, y2 = q
    a = y1 - y2
    b = x2 - x1
    c = x1 * y2 - x2 * y1
    n = math.hypot(a, b)
    return a / n, b / n, c / n


def ang_diff(a1, b1, a2, b2):
    d1 = math.atan2(b1, a1) % math.pi
    d2 = math.atan2(b2, a2) % math.pi
    d = abs(d1 - d2)
    return math.degrees(min(d, math.pi - d))


def gt_err(seg, gt):
    a, b, c = line_of(gt[:2], gt[2:])
    e1 = dist_point_line(seg[0][0], seg[0][1], a, b, c)
    e2 = dist_point_line(seg[1][0], seg[1][1], a, b, c)
    sa, sb = line_of(seg[0], seg[1])[:2]
    return max(e1, e2), ang_diff(a, b, sa, sb)


def main():
    gx, gy = gradient(IMG)
    D = load(DUMP)
    quads = []
    for sw, sh in SIZES:
        for y0 in range(0, H - sh + 1, STRIDE):
            for x0 in range(0, W - sw + 1, STRIDE):
                quads.append([(x0, y0), (x0 + sw, y0), (x0 + sw, y0 + sh), (x0, y0 + sh)])
    rows = []
    for i, quad in enumerate(quads):
        r = analyze2("q", DUMP, W, H, quad)
        score = None
        cont = None
        purity = None
        snaps = {}
        if "seg" in r:
            fit_seg = r["seg"]
            snaps["fit"] = [list(map(float, p)) for p in fit_seg]
            q, sc, da, off = snap_fn(gx, gy, fit_seg, quad, angle_span=20, off_span=25)
            if q is not None:
                sn = (q[1], q[2])
                score = float(sc)
                cont = continuity_rel(D, W, H, quad, sn, r["c1"], r["c2"], 3.0)
                purity = side_purity(D, W, H, quad, sn, r["c1"], r["c2"], r["tau"])
                snaps["snap"] = [list(map(float, p)) for p in sn]
                snaps["score"] = float(sc)
                snaps["da"] = float(da)
                snaps["off"] = float(off)
                snaps["snap_err"] = [gt_err(sn, gt) for _, gt in GTS]
                snaps["fit_err"] = [gt_err(fit_seg, gt) for _, gt in GTS]
        pred, why = decide(r, score, cont, purity)
        row = dict(i=i, quad=quad, pred=bool(pred), why=why,
                   ratio=float(r["gd"] / max(r["g1"] + r["g2"], 1e-9)) if "cov2" in r else None,
                   cov2=r.get("cov2"), lenf=r.get("lenf"), pmin=r.get("pmin"),
                   cont=cont, purity=purity, score=score)
        row.update(snaps)
        rows.append(row)
        if (i + 1) % 20 == 0:
            print("progress", i + 1, "/", len(quads), flush=True)
    json.dump(rows, open("sweep_building.json", "w"))
    summarize(rows)
    draw(rows)


def summarize(rows):
    n = len(rows)
    pos = [r for r in rows if r["pred"]]
    print("total", n, "accepted", len(pos), "rejected", n - len(pos))
    reasons = {}
    for r in rows:
        if not r["pred"]:
            reasons[r["why"]] = reasons.get(r["why"], 0) + 1
    print("reject reasons:", reasons)
    for name in ("crease", "roof"):
        idx = 0 if name == "crease" else 1
        m = [r for r in pos if "snap" in r and max(r["snap_err"][idx]) <= 12]
        print("\n== matched GT", name, ":", len(m))
        if not m:
            continue
        fe = [r["fit_err"][idx] for r in m]
        se = [r["snap_err"][idx] for r in m]
        for tag, arr in (("fit(maxdx)", fe), ("snap(maxdx)", se)):
            d = np.array(arr)
            print("  %s  max %.1f  med %.1f  p90 %.1f" % (
                tag, d[:, 0].max(), np.median(d[:, 0]), np.percentile(d[:, 0], 90)))
            print("  %s  angle med %.1f  p90 %.1f  max %.1f" % (
                tag, np.median(d[:, 1]), np.percentile(d[:, 1], 90), d[:, 1].max()))
    other = [r for r in pos if "snap" in r and max(r["snap_err"][0]) > 12 and max(r["snap_err"][1]) > 12]
    print("\n== accepted but not on GT1/GT2:", len(other))
    for r in other:
        print("  ", r["quad"], "ratio=%.2f cov2=%.2f pmin=%.2f" % (r["ratio"], r["cov2"], r["pmin"]),
              "snap", [[round(v) for v in p] for p in r["snap"]], "score=%.1f" % r["score"])


def draw(rows):
    base = Image.open(IMG).convert("RGB")
    im = Image.blend(base, Image.new("RGB", base.size, (255, 255, 255)), 0.45)
    d = ImageDraw.Draw(im)
    for name, gt in GTS:
        d.line([gt[:2], gt[2:]], fill=(255, 200, 0), width=3)
    for r in rows:
        q = r["quad"]
        outline = (0, 160, 0) if r["pred"] else (190, 190, 190)
        d.line(q + [q[0]], fill=outline, width=1 if r["pred"] else 1)
        if r["pred"] and "snap" in r:
            on = max(r["snap_err"][0]) <= 12 or max(r["snap_err"][1]) <= 12
            col = (230, 30, 30) if on else (150, 30, 220)
            d.line([tuple(r["snap"][0]), tuple(r["snap"][1])], fill=col, width=3)
            d.line([tuple(r["fit"][0]), tuple(r["fit"][1])], fill=(0, 140, 200), width=1)
    im.save("sweep_building.png")
    print("saved sweep_building.png")


if __name__ == "__main__":
    main()
