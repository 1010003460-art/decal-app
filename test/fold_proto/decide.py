from proto2 import analyze2, continuity_rel, side_purity
from proto import load, dist_point_line
from snap import gradient, snap

MIN_COV2 = 0.50
MIN_RATIO = 0.35
MIN_LENF = 0.30
MIN_PMIN = 0.20
MAX_CONT = 0.15
MIN_SCORE = 8.0
MIN_PURITY = 0.90

WQ = [(100, 60), (586, 60), (586, 458), (100, 458)]
SYN_GT = (305.6, 103.6, 380.4, 414.4)

CASES = [
    ("build_crease_Q1", "building.bin", 980, 658,
     [(630, 270), (795, 290), (805, 395), (640, 390)], (677, 176, 743, 403), True, "../building.png"),
    ("build_wing_Q2", "building.bin", 980, 658,
     [(590, 300), (810, 300), (820, 400), (600, 400)], (677, 176, 743, 403), True, "../building.png"),
    ("build_roof_b", "building.bin", 980, 658,
     [(770, 395), (860, 425), (815, 465), (725, 435)], (743, 403, 870, 450), True, "../building.png"),
    ("synth_fold", "synth_fold.bin", 686, 518, WQ, SYN_GT, True, None),
    ("synth_fold_noisy", "synth_fold_noisy.bin", 686, 518, WQ, SYN_GT, True, None),
    ("build_frontface", "building.bin", 980, 658,
     [(625, 300), (695, 310), (700, 380), (630, 380)], None, False, None),
    ("build_lowerwall", "building.bin", 980, 658,
     [(560, 540), (690, 545), (700, 585), (570, 585)], None, False, None),
    ("build_lowerwall_big", "building.bin", 980, 658,
     [(530, 525), (700, 530), (725, 605), (540, 610)], None, False, None),
    ("bottle_label", "bottle.bin", 476, 644,
     [(195, 300), (285, 300), (285, 470), (195, 470)], None, False, None),
    ("bottle_tall", "bottle.bin", 476, 644,
     [(180, 250), (295, 250), (295, 540), (180, 540)], None, False, None),
    ("face_whole", "face.bin", 658, 980,
     [(160, 250), (500, 250), (500, 560), (160, 560)], None, False, None),
    ("face_cheek", "face.bin", 658, 980,
     [(190, 300), (480, 300), (480, 520), (190, 520)], None, False, None),
    ("probe_synth", "probe_photo.bin", 600, 400,
     [(150, 100), (450, 100), (450, 300), (150, 300)], None, False, None),
    ("synth_flat", "synth_flat.bin", 686, 518, WQ, None, False, None),
    ("synth_step", "synth_step.bin", 686, 518, WQ, None, False, None),
    ("synth_cyl", "synth_cyl.bin", 686, 518, WQ, None, False, None),
    ("synth_cubic", "synth_cubic.bin", 686, 518, WQ, None, False, None),
]


def decide(r, score=None, cont=None, purity=None):
    if "cov2" not in r:
        return False, "no-two-plane"
    ratio = r["gd"] / max(r["g1"] + r["g2"], 1e-9)
    bad = []
    if r["cov2"] < MIN_COV2:
        bad.append("cov2=%.2f" % r["cov2"])
    if ratio < MIN_RATIO:
        bad.append("ratio=%.2f" % ratio)
    if r.get("lenf", 0) < MIN_LENF:
        bad.append("no-line")
    if r["pmin"] < MIN_PMIN:
        bad.append("pmin=%.2f" % r["pmin"])
    if cont is not None and cont > MAX_CONT:
        bad.append("cont=%.2f" % cont)
    if purity is not None and purity < MIN_PURITY:
        bad.append("purity=%.2f" % purity)
    if score is not None and score < MIN_SCORE:
        bad.append("score=%.1f" % score)
    return (len(bad) == 0), ("ok" if not bad else ",".join(bad))


def main():
    gcache = {}
    dcache = {}
    hit = 0
    npos = 0
    nneg = 0
    for name, dump, W, H, quad, gt, expect, img in CASES:
        r = analyze2(name, dump, W, H, quad, gt)
        if dump not in dcache:
            dcache[dump] = load(dump)
        D = dcache[dump]
        score = None
        cont = None
        purity = None
        snapmsg = ""
        if img is not None and "seg" in r:
            if img not in gcache:
                gcache[img] = gradient(img)
            gx, gy = gcache[img]
            q, score, da, off = snap(gx, gy, r["seg"], quad, angle_span=20, off_span=25)
            x1, y1, x2, y2 = gt
            ga = y1 - y2
            gb = x2 - x1
            gc = x1 * y2 - x2 * y1
            e1 = dist_point_line(q[1][0], q[1][1], ga, gb, gc)
            e2 = dist_point_line(q[2][0], q[2][1], ga, gb, gc)
            snapmsg = " snap=%.1f/%.1fpx" % (e1, e2)
            sn = (q[1], q[2])
            cont = continuity_rel(D, W, H, quad, sn, r["c1"], r["c2"], 3.0)
            purity = side_purity(D, W, H, quad, sn, r["c1"], r["c2"], r["tau"])
        elif "seg" in r:
            sn = r["seg"]
            cont = continuity_rel(D, W, H, quad, sn, r["c1"], r["c2"], 3.0)
            purity = side_purity(D, W, H, quad, sn, r["c1"], r["c2"], r["tau"])
        pred, why = decide(r, score, cont, purity)
        ratio = r["gd"] / max(r["g1"] + r["g2"], 1e-9) if "cov2" in r else -1.0
        mark = "PASS" if pred == expect else "FAIL"
        if expect:
            npos += 1
        else:
            nneg += 1
        if pred == expect:
            hit += 1
        print("%-4s %-19s pred=%-5s %-24s ratio=%5.2f cov2=%4.2f lenf=%4.2f cont=%5.3f pur=%4.2f%s" % (
            mark, name, pred, why, ratio, r.get("cov2", -1), r.get("lenf", -1),
            cont if cont is not None else -1, purity if purity is not None else -1, snapmsg))
    print("matched %d/%d (pos=%d neg=%d)" % (hit, len(CASES), npos, nneg))


if __name__ == "__main__":
    main()
