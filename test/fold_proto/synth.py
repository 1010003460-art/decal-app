import struct
import numpy as np

W, H = 686, 518
yy, xx = np.mgrid[0:H, 0:W]
u = (xx + 0.5) / W - 0.5
v = (yy + 0.5) / H - 0.5

def save(name, d, sigma=0.004, seed=0):
    rng = np.random.default_rng(seed)
    d = d + rng.normal(0, sigma, d.shape)
    with open(name + ".bin", "wb") as f:
        f.write(struct.pack(">ii", W, H))
        f.write(d.astype(">f4").tobytes())

s = 5.5 * u - v
left = 1.0 + 3 * u + 1 * v
right = 1.0 - 2.5 * u + 2 * v
save("synth_fold", np.where(s > 0, left, right))

save("synth_flat", 1.0 + 3 * u + 1 * v)

# same gradient, offset step (parallel planes, no crease angle)
save("synth_step", np.where(s > 0, 1.0 + 3 * u + 1 * v + 0.3, 1.0 + 3 * u + 1 * v))

# smooth quadratic bend (cylinder-like), no kink
save("synth_cyl", 1.0 - 2.0 * u * u + 0.3 * v)

# smooth cubic bend
save("synth_cubic", 1.0 - 2.0 * u * u - 1.0 * u * u * u + 0.3 * v)

# noisy fold like real depth output
save("synth_fold_noisy", np.where(s > 0, left, right), sigma=0.03, seed=3)
