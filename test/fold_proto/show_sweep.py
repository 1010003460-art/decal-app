import json, math
from proto import clip_line_to_quad

rows = json.load(open("sweep_building.json"))
GTS = [("crease", (677, 176, 743, 403)), ("roof", (743, 403, 870, 450))]

def clip_len(quad, gt):
    x1, y1, x2, y2 = gt
    a, b, c = y1 - y2, x2 - x1, x1 * y2 - x2 * y1
    r = clip_line_to_quad(a, b, c, quad)
    return 0.0 if r is None else r[0]

print("== accepted & matched, detail")
for r in rows:
    if not r["pred"] or "snap_err" not in r:
        continue
    e0, e1 = r["snap_err"]
    f0, f1 = r["fit_err"]
    which = None
    if max(e0) <= 12:
        which = ("crease", f0, e0)
    elif max(e1) <= 12:
        which = ("roof", f1, e1)
    if which:
        name, fe, se = which
        print("%-6s %-34s ratio=%.2f cov2=%.2f pmin=%.2f | fit dx=%4.1f ang=%4.1f | snap dx=%4.1f ang=%4.1f da=%d off=%d" % (
            name, str(r["quad"]), r["ratio"], r["cov2"], r["pmin"],
            fe[0], fe[1], se[0], se[1], r["da"], r["off"]))

for name, gt in GTS:
    crossing = [r for r in rows if clip_len(r["quad"], gt) > 1]
    acc = [r for r in crossing if r["pred"]]
    matched = [r for r in acc if "snap_err" in r and (max(r["snap_err"][0]) <= 12 if name == "crease" else max(r["snap_err"][1]) <= 12)]
    other = [r for r in acc if r not in matched]
    print("\n%s: crossing quads=%d  accepted=%d  matched=%d  accepted-other=%d  rejected=%d" % (
        name, len(crossing), len(acc), len(matched), len(other), len(crossing) - len(acc)))
    for r in crossing:
        if r["pred"] and r not in matched:
            print("   other:", r["quad"], "snap", [[round(v) for v in p] for p in r["snap"]], "score=%.1f" % r["score"])
