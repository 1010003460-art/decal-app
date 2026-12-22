import CoreGraphics
import Foundation

// ============================================================================
// 「贴花贴到曲面上要卷起来」—— 弧长重参数化
//
// 平面单应把贴花当成一块刚性板：曲面上一段弧长 πR 的贴纸，硬塞进屏幕上的
// 弦长 2R，中间被压扁、两侧被拉长，整张纸看起来是「浮着的一块卡片」。
// 真实贴纸按弧长等距贴在表面上，所以屏幕上的贴花应该是
// **中间稀、两侧密**（中间正对相机、压缩最少）。
//
// 这里不判断「这是平面还是曲面」—— 判据是连续的，分类一定会跳变：
//   · 深度图里，平面就是一张斜面（透视 + 表面姿态），去掉线性项后残差 ≈ 0
//   · 残差 / 深度跨度 = 无量纲的「弯度」，平面的弯度趋近 0
//   · 弧长 = ∫sqrt(1 + (gain·g)²) du，g 是归一化残差的梯度
// 平面 → g ≈ 0 → 弧长恒等 → 输出和没有这个功能一模一样，不需要任何 if。
// 曲面 → 弧长变长 → 贴花被卷起来。中间每张照片都能接住，没有阈值悬崖。
//
// 为什么只有 gain 一个常数：深度是**相对**的（up-to-scale），
// 「深度差 0.1 对应表面转过多少弧度」在数学上不可知，只能经验标定。
// 标定值来自 bottle.png（圆柱，可见弧接近半圆）：中心拉伸落在 0.65 附近，
// 与理论 2/π ≈ 0.637 吻合。test/warp_lut.py 里是同一套公式的 Python 版。
// ============================================================================

enum Warp {

    /// 双向弧长 LUT（行主序 rows×cols，u′/v′ ∈ [0,1]）：与 shared Lut2D / FaceSurface R·G 同语义。
    struct Lut2D {
        let cols: Int
        let rows: Int
        let u: [Float]
        let v: [Float]
    }

    /// LUT 分辨率。33×16 而不是贴着照片分辨率走：
    /// 深度模型的有效结构分辨率远低于像素（内部降采样 1/14），
    /// 细网格只会把模型的块状噪声逐列搬进 LUT，贴花上的直线会抖成锯齿。
    /// 粗网格 + 硬件双线性插值天然就是低通，代价是 3KB 纹理。
    static let cols = 33
    static let rows = 16

    /// 归一化残差梯度 → 表面斜率。经验标定值，见文件头。
    static let gain: Double = 0.7
    /// 采样深度序列的高斯平滑（以 LUT 列为单位）。33 列上 σ=2 约覆盖 12% 贴花宽度。
    static let sigma: Double = 2.0
    /// 弯度低于这个值就当作纯平面（gate 线性回调到 0）。深度图自身噪声在 0.005 量级。
    static let flatGate: Double = 0.02

    /// 生成 rows×cols 的行主序 LUT：LUT[r][c] = 该点在贴花上的归一化弧长位置。
    /// 没有深度图、几何退化、矩阵不可逆时返回 nil，调用方绑恒等纹理。
    static func lut(depth: DepthModel.Depth, hMat: Mat3, center: CGPoint,
                    half: (Double, Double), rot: Double,
                    imgW: Double, imgH: Double) -> [Float]? {
        guard let raw = sampleGrid(depth: depth, hMat: hMat, center: center,
                                   half: half, rot: rot, imgW: imgW, imgH: imgH) else { return nil }
        var mn = Double.greatestFiniteMagnitude
        var mx = -Double.greatestFiniteMagnitude
        for v in raw {
            mn = min(mn, v); mx = max(mx, v)
        }

        let span = max(mx - mn, 1e-6)
        // 深度一条横线上几乎不变（比如整块都在远处的均匀墙面）时没有可用的形状信息
        guard span > 0.004 else { return nil }

        // ---- 2) 二维平滑：u 和 v 都要 ----
        // 只平滑 u 会让相邻行的扭曲强度错开，贴花上的竖线被切成一段段横向错位的小台阶。
        let k = gaussKernel(sigma)
        var sm = [Double](repeating: 0, count: rows * cols)
        for r in 0..<rows { blur(&sm, raw, r * cols, 1, cols, k) }
        let tmp = sm
        for c in 0..<cols { blur(&sm, tmp, c, cols, rows, k) }

        // ---- 3) 二维平面拟合（最小二乘），残差才是「弯」----
        // 平面在深度图上就是一张斜面；逐行拟合会让行与行的基线各自漂移。
        guard let plane = fitPlane(sm) else { return nil }

        var res = [Double](repeating: 0, count: rows * cols)
        var sq = 0.0
        for r in 0..<rows {
            let y = 2.0 * Double(r) / Double(rows - 1) - 1
            for c in 0..<cols {
                let x = 2.0 * Double(c) / Double(cols - 1) - 1
                let i = r * cols + c
                let e = (sm[i] - (plane[0] * x + plane[1] * y + plane[2])) / span
                res[i] = e
                sq += e * e
            }
        }
        let gate = min(1.0, (sq / Double(res.count)).squareRoot() / flatGate)
        if gate < 1e-4 { return nil }        // 纯平面：连纹理都不用建

        // ---- 4) 逐行积分弧长 ----
        let du = 1.0 / Double(cols - 1)
        var out = [Float](repeating: 0, count: rows * cols)
        var arc = [Double](repeating: 0, count: cols)
        var step = [Double](repeating: 1, count: cols)
        for r in 0..<rows {
            let base = r * cols
            for c in 0..<cols {
                let lo = c > 0 ? c - 1 : c
                let hi = c < cols - 1 ? c + 1 : c
                let g = (res[base + hi] - res[base + lo]) / (Double(hi - lo) * du)
                let gc = min(max(gain * gate * g, -3.0), 3.0)
                step[c] = (1.0 + gc * gc).squareRoot()
            }
            arc[0] = 0
            for c in 1..<cols { arc[c] = arc[c - 1] + (step[c - 1] + step[c]) * 0.5 * du }
            let total = max(arc[cols - 1], 1e-9)
            for c in 0..<cols { out[base + c] = Float(arc[c] / total) }
        }
        return out
    }

    /// 深度 B 路径的双向弧长 LUT（u′ 沿列、v′ 沿行）：lut() 的 2D 版，与 shared Warp.lut2D 逐行同口径。
    /// 归一化（原始深度跨度）、梯度刻度（u/v ∈ [0,1]）、gain、maxSlope 全部与 lut() 相同 →
    /// 仅与 x 有关的曲面 u′ 与 lut() 一致（y 向恒等）；v′ 给纵向起伏用。
    /// 刻意不用残差自身跨度归一化：平板/平面的模糊边界残差会被放大成假弯（越平越扭）。
    /// 平面 / 退化返回 nil，调用方绑 2×2 恒等 LUT。
    static func lut2D(depth: DepthModel.Depth, hMat: Mat3, center: CGPoint,
                      half: (Double, Double), rot: Double,
                      imgW: Double, imgH: Double) -> Lut2D? {
        guard let raw = sampleGrid(depth: depth, hMat: hMat, center: center,
                                   half: half, rot: rot, imgW: imgW, imgH: imgH) else { return nil }
        let n = rows * cols
        var mn = Double.greatestFiniteMagnitude
        var mx = -Double.greatestFiniteMagnitude
        for v in raw {
            mn = min(mn, v); mx = max(mx, v)
        }
        let span = max(mx - mn, 1e-6)
        if span <= 0.004 { return nil }

        // 二维平滑 + 二维平面拟合，残差才是「弯」
        let k = gaussKernel(sigma)
        var sm = [Double](repeating: 0, count: n)
        for r in 0..<rows { blur(&sm, raw, r * cols, 1, cols, k) }
        let tmp = sm
        for c in 0..<cols { blur(&sm, tmp, c, cols, rows, k) }
        guard let plane = fitPlane(sm) else { return nil }

        var res = [Double](repeating: 0, count: n)
        var sq = 0.0
        for r in 0..<rows {
            let y = 2.0 * Double(r) / Double(rows - 1) - 1
            for c in 0..<cols {
                let x = 2.0 * Double(c) / Double(cols - 1) - 1
                let i = r * cols + c
                let e = (sm[i] - (plane[0] * x + plane[1] * y + plane[2])) / span
                res[i] = e
                sq += e * e
            }
        }
        let gate = min(1.0, (sq / Double(n)).squareRoot() / flatGate)
        if gate < 1e-4 { return nil }

        // 双向归一化残差梯度（u/v ∈ [0,1] 刻度），上限 ±3 与 shared 一致
        let duN = 1.0 / Double(cols - 1)
        let dvN = 1.0 / Double(rows - 1)
        var gu = [Double](repeating: 0, count: n)
        var gv = [Double](repeating: 0, count: n)
        for r in 0..<rows {
            let rl = r > 0 ? r - 1 : r
            let rh = r < rows - 1 ? r + 1 : r
            for c in 0..<cols {
                let cl = c > 0 ? c - 1 : c
                let ch = c < cols - 1 ? c + 1 : c
                let i = r * cols + c
                let gx = (res[r * cols + ch] - res[r * cols + cl]) / (Double(ch - cl) * duN)
                gu[i] = min(max(gain * gate * gx, -3.0), 3.0)
                let gy = (res[rh * cols + c] - res[rl * cols + c]) / (Double(rh - rl) * dvN)
                gv[i] = min(max(gain * gate * gy, -3.0), 3.0)
            }
        }

        // 逐行积分 u′、逐列积分 v′（归一化弧长 0..1）
        var u = [Float](repeating: 0, count: n)
        var v = [Float](repeating: 0, count: n)
        for r in 0..<rows {
            let base = r * cols
            var acc = 0.0
            u[base] = 0
            for c in 1..<cols {
                acc += ((1.0 + gu[base + c - 1] * gu[base + c - 1]).squareRoot()
                      + (1.0 + gu[base + c] * gu[base + c]).squareRoot()) * 0.5
                u[base + c] = Float(acc)
            }
            let total = max(acc, 1e-9)
            for c in 0..<cols { u[base + c] = Float(Double(u[base + c]) / total) }
        }
        for c in 0..<cols {
            var acc = 0.0
            v[c] = 0
            for r in 1..<rows {
                acc += ((1.0 + gv[(r - 1) * cols + c] * gv[(r - 1) * cols + c]).squareRoot()
                      + (1.0 + gv[r * cols + c] * gv[r * cols + c]).squareRoot()) * 0.5
                v[r * cols + c] = Float(acc)
            }
            let total = max(acc, 1e-9)
            for r in 0..<rows { v[r * cols + c] = Float(Double(v[r * cols + c]) / total) }
        }
        return Lut2D(cols: cols, rows: rows, u: u, v: v)
    }

    // ---------------------------------------------------------------- 内部

    /// 把深度图在贴花框的 rows×cols 网格上采样（lut / lut2D 共用）。非法输入返回 nil。
    private static func sampleGrid(depth: DepthModel.Depth, hMat: Mat3, center: CGPoint,
                                   half: (Double, Double), rot: Double,
                                   imgW: Double, imgH: Double) -> [Double]? {
        guard depth.width > 1, depth.height > 1, imgW > 0, imgH > 0,
              half.0 > 1e-6, half.1 > 1e-6,
              depth.values.count >= depth.width * depth.height else { return nil }
        let rad = rot * .pi / 180
        let ca = cos(rad), sa = sin(rad)
        let sx = Double(depth.width) / imgW
        let sy = Double(depth.height) / imgH
        var raw = [Double](repeating: 0, count: rows * cols)
        for r in 0..<rows {
            let ey = (2.0 * Double(r) / Double(rows - 1) - 1) * half.1
            for c in 0..<cols {
                let ex = (2.0 * Double(c) / Double(cols - 1) - 1) * half.0
                // shader 里 e = R(-rot)·d，这里反着来：d = R(rot)·e
                let ox = ca * ex - sa * ey
                let oy = sa * ex + ca * ey
                guard let p = hMat.map(Double(center.x) + ox, Double(center.y) + oy) else { return nil }
                raw[r * cols + c] = sample(depth, Float(Double(p.x) * sx), Float(Double(p.y) * sy))
            }
        }
        return raw
    }

    private static func sample(_ d: DepthModel.Depth, _ x: Float, _ y: Float) -> Double {
        let fx = min(max(x, 0), Float(d.width) - 1.001)
        let fy = min(max(y, 0), Float(d.height) - 1.001)
        let x0 = Int(fx), y0 = Int(fy)
        let tx = Double(fx - Float(x0)), ty = Double(fy - Float(y0))
        let x1 = min(x0 + 1, d.width - 1), y1 = min(y0 + 1, d.height - 1)
        let a = Double(d.values[y0 * d.width + x0]) * (1 - tx) + Double(d.values[y0 * d.width + x1]) * tx
        let b = Double(d.values[y1 * d.width + x0]) * (1 - tx) + Double(d.values[y1 * d.width + x1]) * tx
        return a * (1 - ty) + b * ty
    }

    private static func gaussKernel(_ sigma: Double) -> [Double] {
        // 3σ 截断（核半宽 = 3σ）。test/warp_lut.py 的参照实现用同一个截断 ——
        // 两边截到不同的地方，同一个 gain 会算出差 3% 的弧长，以后对不上账。
        let n = max(1, Int((sigma * 3).rounded()))
        var k = (0...(n * 2)).map { i -> Double in
            let x = Double(i - n)
            return exp(-x * x / (2 * sigma * sigma))
        }
        let s = k.reduce(0, +)
        for i in k.indices { k[i] /= s }
        return k
    }

    /// 一维卷积写回 out（对 src 的 [start, start+stride*len) 序列）
    private static func blur(_ out: inout [Double], _ src: [Double],
                             _ start: Int, _ stride: Int, _ len: Int, _ k: [Double]) {
        let half = k.count / 2
        for i in 0..<len {
            var acc = 0.0
            for (j, w) in k.enumerated() {
                let idx = min(max(i + j - half, 0), len - 1)
                acc += src[start + idx * stride] * w
            }
            out[start + i * stride] = acc
        }
    }

    /// d ≈ a·x + b·y + c 的最小二乘，x/y 是归一化到 [-1,1] 的网格坐标。
    /// 正规方程 3×3，克拉默法则解。退化（共线/全等）返回 nil。
    private static func fitPlane(_ v: [Double]) -> [Double]? {
        var sxx = 0.0, sxy = 0.0, syy = 0.0, sx = 0.0, sy = 0.0, n = 0.0
        var sxd = 0.0, syd = 0.0, sd = 0.0
        for r in 0..<rows {
            let y = 2.0 * Double(r) / Double(rows - 1) - 1
            for c in 0..<cols {
                let x = 2.0 * Double(c) / Double(cols - 1) - 1
                let d = v[r * cols + c]
                sxx += x * x; sxy += x * y; syy += y * y
                sx += x; sy += y; n += 1
                sxd += x * d; syd += y * d; sd += d
            }
        }
        let m = [[sxx, sxy, sx], [sxy, syy, sy], [sx, sy, n]]
        let rhs = [sxd, syd, sd]
        let det = det3(m)
        guard abs(det) > 1e-9 else { return nil }
        return (0..<3).map { col in
            var a = m
            for i in 0..<3 { a[i][col] = rhs[i] }
            return det3(a) / det
        }
    }

    private static func det3(_ m: [[Double]]) -> Double {
        return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
             - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
             + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])
    }
}
