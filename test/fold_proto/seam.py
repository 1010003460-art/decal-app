"""量化：把贴花框按折线切成左右两个子四边形，各自单独用单应参数化时，
公共折线上的纹理 v 参数是否一致（不一致会在折痕处撕开贴图）。"""
import math
import numpy as np


def homography_square_to_quad(q):
    # q: [TL, TR, BR, BL] in image pixels
    src = [(0, 0), (1, 0), (1, 1), (0, 1)]
    A = []
    b = []
    for (u, v), (x, y) in zip(src, q):
        A.append([u, v, 1, 0, 0, 0, -u * x, -v * x]); b.append(x)
        A.append([0, 0, 0, u, v, 1, -u * y, -v * y]); b.append(y)
    h = np.linalg.solve(np.array(A, float), np.array(b, float))
    return np.append(h, 1.0).reshape(3, 3)


def apply(H, x, y):
    p = H @ np.array([x, y, 1.0])
    return p[0] / p[2], p[1] / p[2]


def edge_v_on_s(H, s, v):
    """参数 s 边上，v 从 0 到 1 的物理点列表"""
    return [apply(H, s, t) for t in np.linspace(0, 1, 21)]


def solve_homography_4pt(dst, src):
    # map src -> dst, given 4 point pairs
    A = []
    b = []
    for (u, v), (x, y) in zip(src, dst):
        A.append([u, v, 1, 0, 0, 0, -u * x, -v * x]); b.append(x)
        A.append([0, 0, 0, u, v, 1, -u * y, -v * y]); b.append(y)
    h = np.linalg.solve(np.array(A, float), np.array(b, float))
    return np.append(h, 1.0).reshape(3, 3)


def param_along_edge(Hinv, edge_axis, fixed, pts_img):
    """返回每个物理点在归一化边参数上的取值"""
    out = []
    for x, y in pts_img:
        p = Hinv @ np.array([x, y, 1.0])
        u, v = p[0] / p[2], p[1] / p[2]
        out.append(float(u if edge_axis == "u" else v))
    return out


q = [(630, 270), (795, 290), (805, 395), (640, 390)]
# fold line from GT-ish 折线
A_pt = (677, 270)   # top intersection approx
B_pt = (722, 390)   # bottom intersection approx
# refine intersections with top/bottom edges
def inter(p1, p2, p3, p4):
    l1 = np.cross([p1[0], p1[1], 1.0], [p2[0], p2[1], 1.0])
    l2 = np.cross([p3[0], p3[1], 1.0], [p4[0], p4[1], 1.0])
    p = np.cross(l1, l2)
    return p[0] / p[2], p[1] / p[2]

# fold line given by two points from GT
L1 = (677, 176); L2 = (743, 403)
A = inter(L1, L2, q[0], q[1])
B = inter(L1, L2, q[3], q[2])
print("A", A, "B", B)
QL = [q[0], A, B, q[3]]
QR = [A, q[1], q[2], B]
HL = homography_square_to_quad(QL)
HR = homography_square_to_quad(QR)
HLi = np.linalg.inv(HL)
HRi = np.linalg.inv(HR)
# For physical points A->B, left side parameter is s=1, vL = y_local; right is s=0, vR = y_local
pts = [apply(HL, 1, t) for t in np.linspace(0, 1, 11)]
print("vL vs vR along fold:")
for t, (x, y) in zip(np.linspace(0, 1, 11), pts):
    p1 = HLi @ np.array([x, y, 1]); p2 = HRi @ np.array([x, y, 1])
    vL = p1[1] / p1[2]; vR = p2[1] / p2[2]
    print(" t=%.1f  vL=%.3f vR=%.3f diff=%+.3f" % (t, vL, vR, vR - vL))
