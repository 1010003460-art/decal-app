from proto2 import analyze2
from run2 import fmt

QUAD = [(100, 60), (586, 60), (586, 458), (100, 458)]
GT = (305.6, 103.6, 380.4, 414.4)
for n in ["synth_fold", "synth_flat", "synth_step", "synth_cyl", "synth_cubic", "synth_fold_noisy"]:
    gt = GT if "fold" in n else None
    r = analyze2(n, n + ".bin", 686, 518, QUAD, gt)
    print(fmt(r))
