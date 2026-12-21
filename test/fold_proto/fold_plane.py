"""平面驱动双单应原型：pixel -> uv 的单应第三行绑定该侧深度平面系数（1/z 仿射），
使贴花左右两半各自的透视方向由真实墙面决定，而不是由用户框的四角决定。
用法: py fold_plane.py [f_ratio]
"""
import sys, math
import numpy as np
from PIL import Image
from proto2 import analyze2
from proto import load

W, H = 980, 658
Q = [(630, 270), (795, 290), (805, 395), (640, 390)]
FIMG = '../../test/building.png'
DECAL = '../../test/decal.png'
F_RATIO = float(sys.argv[1]) if len(sys.argv) > 1 else 0.8

def cross(a, b):
    return np.array([a[1]*b[2]-a[2]*b[1], a[2]*b[0]-a[0]*b[2], a[0]*b[1]-a[1]*b[0]])

def main():
    r = analyze2('q', 'building.bin', W, H, Q)
    c1 = np.array(r['c1']); c2 = np.array(r['c2'])
    from snap import gradient, snap
    gx, gy = gradient(FIMG)
    qs, sc, da, off = snap(gx, gy, r['seg'], Q, angle_span=20, off_span=25)
    (ax, ay), (bx, by) = qs[1], qs[2]
    print('snap score=%.1f da=%d off=%d seg=(%.2f,%.2f)-(%.2f,%.2f)' % (sc, da, off, ax, ay, bx, by))
    cx, cy = W / 2.0, H / 2.0
    f = F_RATIO * W
    l = np.array([ay - by, bx - ax, ax * by - bx * ay], float)
    lq = np.array([l[0] * f, l[1] * f, l[2] + l[0] * cx + l[1] * cy])

    def nrow(c):
        m = np.array([c[0] * f / W, c[1] * f / H, c[2]])
        n = m / np.linalg.norm(m)
        return n

    def rowpix(v):
        return np.array([v[0] / f, v[1] / f, v[2] - (v[0] * cx + v[1] * cy) / f])

    def qpix(x, y):
        return np.array([(x - cx) / f, (y - cy) / f, 1.0])

    nL, nR = nrow(c1), nrow(c2)
    dl = cross(nL, lq); dl /= np.linalg.norm(dl)
    dr = cross(nR, lq); dr /= np.linalg.norm(dr)

    def T_of(n, g, x, y):
        q = qpix(x, y)
        return g.dot(q) / n.dot(q)
    # 每侧独立按端点 A→0、B→1 归一（同一 3D 折线上的仿射重标，折线上必定一致）
    TLA, TLB = T_of(nL, dl, ax, ay), T_of(nL, dl, bx, by)
    TRA, TRB = T_of(nR, dr, ax, ay), T_of(nR, dr, bx, by)
    print('T L(A,B)=(%.4f,%.4f) R(A,B)=(%.4f,%.4f)' % (TLA, TLB, TRA, TRB))

    # 横向坐标：α_k = (lq·q)/(n_k·q)，零集就是折线，两侧折线上同为 0
    def S_of(n, x, y):
        q = qpix(x, y)
        return lq.dot(q) / n.dot(q)

    PL = (0.5 * (Q[0][0] + Q[3][0]), 0.5 * (Q[0][1] + Q[3][1]))
    PR = (0.5 * (Q[1][0] + Q[2][0]), 0.5 * (Q[1][1] + Q[2][1]))

    # 折线在框顶/底的 u（沿用旧切分口径算 u0）
    def inter(p1, p2, p3, p4):
        x1, y1 = p1; x2, y2 = p2; x3, y3 = p3; x4, y4 = p4
        dd = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4)
        px = ((x1 * y2 - y1 * x2) * (x3 - x4) - (x1 - x2) * (x3 * y4 - y3 * x4)) / dd
        py = ((x1 * y2 - y1 * x2) * (y3 - y4) - (y1 - y2) * (x3 * y4 - y3 * x4)) / dd
        return px, py
    tp = inter(Q[0], Q[1], (ax, ay), (bx, by))
    bp = inter(Q[3], Q[2], (ax, ay), (bx, by))
    uTop = (tp[0] - Q[0][0]) / (Q[1][0] - Q[0][0])
    uBot = (bp[0] - Q[3][0]) / (Q[2][0] - Q[3][0])
    u0 = 0.5 * (uTop + uBot)
    print('uTop uBot u0', uTop, uBot, u0, 'P_L', PL, 'P_R', PR)

    SL = S_of(nL, *PL)
    SR = S_of(nR, *PR)
    a_uL = (0.0 - u0) / SL
    a_uR = (1.0 - u0) / (SR if abs(SR) > 1e-9 else 1.0)
    print('alpha(PL)', SL, 'alpha(PR)', SR, 'a_uL', a_uL, 'a_uR', a_uR)

    def Hmat(n, d, a_u, TA, TB):
        av = 1.0 / (TB - TA)
        ru = u0 * rowpix(n) + a_u * rowpix(lq)
        rv = av * (rowpix(d) - TA * rowpix(n))
        rw = rowpix(n)
        return np.stack([ru, rv, rw])

    HL = Hmat(nL, dl, a_uL, TLA, TLB)
    HR = Hmat(nR, dr, a_uR, TRA, TRB)

    def mapuv(M, x, y):
        p = M @ np.array([x, y, 1.0])
        return p[0] / p[2], p[1] / p[2]

    # 检查折线上左右 uv 一致性
    for t in (0.0, 0.5, 1.0):
        x = ax + (bx - ax) * t; y = ay + (by - ay) * t
        ul, vl = mapuv(HL, x, y); ur, vr = mapuv(HR, x, y)
        print('seam t=%.1f L(%.4f,%.4f) R(%.4f,%.4f) d=(%.2e,%.2e)' % (t, ul, vl, ur, vr, ul - ur, vl - vr))

    # 字形基线/竖线方向：左右两侧各抽 uv 点映射到像素
    def uv2img(M_inv, u, v):
        p = M_inv @ np.array([u, v, 1.0])
        return p[0] / p[2], p[1] / p[2]
    HLi, HRi = np.linalg.inv(HL), np.linalg.inv(HR)
    def img_of(u, v):
        return uv2img(HLi, u, v) if u <= u0 else uv2img(HRi, u, v)
    for v in (0.5,):
        for u in (0.25, 0.45, 0.6, 0.75):
            p0 = img_of(u - 0.02, v); p1 = img_of(u + 0.02, v)
            print('row v=%.2f u=%.2f pos(%.1f,%.1f) slope_deg %.1f' % (
                v + (0.0 if u <= u0 else 0.0), u, *img_of(u, v),
                math.degrees(math.atan2(p1[1] - p0[1], p1[0] - p0[0]))))
        for u in (0.35, 0.7):
            p0 = img_of(u, v - 0.02); p1 = img_of(u, v + 0.02)
            print('col u=%.2f slope_deg %.1f' % (u, math.degrees(math.atan2(p1[1] - p0[1], p1[0] - p0[0]))))

    # 模拟渲染
    img = np.array(Image.open(FIMG).convert('RGB'))
    dec = np.array(Image.open(DECAL).convert('RGBA'), float)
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
    Image.fromarray(out).save('../../test/android_probe/fold_plane_sim.png')
    Image.fromarray(out).crop((560, 180, 860, 470)).resize((600, 580)).save(
        '../../test/android_probe/fold_plane_sim_crop.png')
    print('saved fold_plane_sim.png f=%.0f' % f)

if __name__ == '__main__':
    main()
