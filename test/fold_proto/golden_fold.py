"""一致性双平面：保留深度法线方向，只把它们「掰」到共同包含一条过吸附折线的三维交线。
验证：吸附线左右两侧 uv 完全连续（u==u0, v 相同），且透视方向不变形。
"""
import numpy as np
from proto2 import analyze2
from snap import gradient, snap

W, H = 980, 658
Q = [(630, 270), (795, 290), (805, 395), (640, 390)]
r = analyze2('q', 'building.bin', W, H, Q)
c1 = np.array(r['c1']); c2 = np.array(r['c2'])
gx, gy = gradient('../building.png')
_q, sc, da, off = snap(gx, gy, r['seg'], Q, angle_span=20, off_span=25)
(ax, ay), (bx, by) = _q[1], _q[2]

cx, cy = W / 2., H / 2.
f = 0.8 * W
l = np.array([ay - by, bx - ax, ax * by - bx * ay], float)
l = l / np.linalg.norm(l[:2])
lq = np.array([l[0] * f, l[1] * f, l[2] + l[0] * cx + l[1] * cy])


def qpix(x, y):
    return np.array([(x - cx) / f, (y - cy) / f, 1.])


def dot(a, b):
    return float(a.dot(b))


def cross(a, b):
    return np.cross(a, b)


nL0 = np.array([c1[0] * f / W, c1[1] * f / H, c1[2]]); nL0 /= np.linalg.norm(nL0)
nR0 = np.array([c2[0] * f / W, c2[1] * f / H, c2[2]]); nR0 /= np.linalg.norm(nR0)

# 1) 交线方向：原两平面交向投影到 lq 视平面
cdir = cross(nL0, nR0)
lqh = lq / np.linalg.norm(lq)
dstar = cdir - dot(cdir, lqh) * lqh
print('|cdir|=%.4f |proj|=%.4f' % (np.linalg.norm(cdir), np.linalg.norm(dstar)))
dstar /= np.linalg.norm(dstar)

# 2) 法线掰到 dstar 的垂面，保留其余方向
nL = nL0 - dot(nL0, dstar) * dstar; nL /= np.linalg.norm(nL)
nR = nR0 - dot(nR0, dstar) * dstar; nR /= np.linalg.norm(nR)
print('normal adjust angle L=%.2fdeg R=%.2fdeg' % (
    np.degrees(np.arccos(np.clip(dot(nL0, nL), -1, 1))),
    np.degrees(np.arccos(np.clip(dot(nR0, nR), -1, 1)))))

# 3) 过吸附线中点的三维点 X0（两平面到该像素深度点的中点），把两平面钉到同一条三维交线上
M = (0.5 * (ax + bx), 0.5 * (ay + by))
qM = qpix(*M)
XL = qM / dot(nL0, qM); XR = qM / dot(nR0, qM)
X0 = 0.5 * (XL + XR)
cL = dot(nL, X0); cR = dot(nR, X0)
nL = nL / cL; nR = nR / cR
print('cL=%.4f cR=%.4f' % (cL, cR))

# 4) 原公式
def rowpix(v):
    return np.array([v[0] / f, v[1] / f, v[2] - (v[0] * cx + v[1] * cy) / f])

dL = cross(nL, lq); dL /= np.linalg.norm(dL)
dR = cross(nR, lq); dR /= np.linalg.norm(dR)
print('dL.dR=%.6f' % dot(dL, dR))


def inter(p1, p2, p3, p4):
    x1, y1 = p1; x2, y2 = p2; x3, y3 = p3; x4, y4 = p4
    dd = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4)
    return (((x1 * y2 - y1 * x2) * (x3 - x4) - (x1 - x2) * (x3 * y4 - y3 * x4)) / dd,
            ((x1 * y2 - y1 * x2) * (y3 - y4) - (y1 - y2) * (x3 * y4 - y3 * x4)) / dd)


tp = inter(Q[0], Q[1], (ax, ay), (bx, by))
bp = inter(Q[3], Q[2], (ax, ay), (bx, by))
uTop = (tp[0] - Q[0][0]) / (Q[1][0] - Q[0][0])
uBot = (bp[0] - Q[3][0]) / (Q[2][0] - Q[3][0])
u0 = 0.5 * (uTop + uBot)
PL = (0.5 * (Q[0][0] + Q[3][0]), 0.5 * (Q[0][1] + Q[3][1]))
PR = (0.5 * (Q[1][0] + Q[2][0]), 0.5 * (Q[1][1] + Q[2][1]))
SL = dot(lq, qpix(*PL)) / dot(nL, qpix(*PL))
SR = dot(lq, qpix(*PR)) / dot(nR, qpix(*PR))
aUL = (0 - u0) / SL
aUR = (1 - u0) / SR
tAL = dot(dL, qpix(ax, ay)) / dot(nL, qpix(ax, ay))
tBL = dot(dL, qpix(bx, by)) / dot(nL, qpix(bx, by))
tAR = dot(dR, qpix(ax, ay)) / dot(nR, qpix(ax, ay))
tBR = dot(dR, qpix(bx, by)) / dot(nR, qpix(bx, by))


def Hmat(n, d, a_u, TA, TB):
    av = 1.0 / (TB - TA)
    return np.stack([u0 * rowpix(n) + a_u * rowpix(lq), av * (rowpix(d) - TA * rowpix(n)), rowpix(n)])


HL = Hmat(nL, dL, aUL, tAL, tBL)
HR = Hmat(nR, dR, aUR, tAR, tBR)
print('u0=%.8f' % u0)
print('seam v mismatch:')
for t in (0.0, 0.25, 0.5, 0.75, 1.0):
    px = ax + (bx - ax) * t; py = ay + (by - ay) * t
    q = np.array([px, py, 1.])
    ul = HL @ q; ur = HR @ q
    print('  t=%.2f L=(%.6f,%.6f) R=(%.6f,%.6f)' % (t, ul[0]/ul[2], ul[1]/ul[2], ur[0]/ur[2], ur[1]/ur[2]))

HLi = np.linalg.inv(HL); HRi = np.linalg.inv(HR)
for p in [(700, 390), (720, 400), (760, 360), (780, 350)]:
    l_ = HL @ np.array([p[0], p[1], 1.]); r_ = HR @ np.array([p[0], p[1], 1.])
    ul = l_[:2] / l_[2]; ur = r_[:2] / r_[2]
    uv = ul if ul[0] <= u0 else ur
    print('p %s -> %s uv (%.6f, %.6f)' % (p, 'L' if ul[0] <= u0 else 'R', uv[0], uv[1]))
for st in [(0.25, 0.5), (0.45, 0.5), (0.7, 0.5)]:
    u, v = st
    Mx = HLi if u <= u0 else HRi
    q = Mx @ np.array([u, v, 1.0])
    print('uv %s -> pixel (%.2f, %.2f)' % (st, q[0] / q[2], q[1] / q[2]))

# 模拟渲染
from PIL import Image
img = np.array(Image.open('../building.png').convert('RGB'))
dec = np.array(Image.open('../decal.png').convert('RGBA'), float)
dh, dw = dec.shape[:2]
halfW = 0.30
halfH = 0.30 * 340.0 / 1024.0
out = img.copy()
yy, xx = np.mgrid[0:H, 0:W]
px = xx + 0.5; py = yy + 0.5
pl = np.stack([px.ravel(), py.ravel(), np.ones(W * H)], 1)
qL = pl @ HL.T; qR = pl @ HR.T
uL = qL[:, 0] / qL[:, 2]; vL = qL[:, 1] / qL[:, 2]
uR = qR[:, 0] / qR[:, 2]; vR = qR[:, 1] / qR[:, 2]
left = uL <= u0
u = np.where(left, uL, uR); v = np.where(left, vL, vR)
nx = (u - 0.5) / halfW; ny = (v - 0.5) / halfH
ins = (np.abs(nx) <= 1) & (np.abs(ny) <= 1)
tx = np.clip(((nx * 0.5 + 0.5) * (dw - 1)).astype(int), 0, dw - 1)
ty = np.clip(((ny * 0.5 + 0.5) * (dh - 1)).astype(int), 0, dh - 1)
c = dec[ty, tx]
a = (c[:, 3] / 255.0) * ins
m = a > 0.01
base = out.reshape(-1, 3).astype(float)
base[m] = base[m] * (1 - a[m, None]) + c[m, :3] * a[m, None]
out = base.reshape(H, W, 3).astype(np.uint8)
Image.fromarray(out).save('../../test/android_probe/fold_consistent_sim.png')
Image.fromarray(out).crop((560, 180, 860, 470)).resize((600, 580)).save(
    '../../test/android_probe/fold_consistent_sim_crop.png')
print('saved; covered px=%d' % m.sum())
