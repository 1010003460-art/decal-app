// 弧长 LUT 的数学门禁，直接编真源码跑（不起模拟器）：
//   swiftc -O Decal/DepthModel.swift Decal/Homography.swift Decal/Warp.swift \
//          test/WarpCheck.swift -o /tmp/warpcheck && /tmp/warpcheck
//
// 钉住四件事，都是「错了会让贴花整体坏掉但不会崩」的类型：
//   1. 平面深度场 → 必须返回 nil 或恒等（上层绑 2×2 恒等 LUT）。平面不能有任何扭曲，
//      哪怕 0.5% 也会在贴花边缘被看出来（直线变波浪）
//   2. 圆柱深度场 → 必须扭，且中心压缩、两侧更陡（贴纸包圆柱的定性特征）
//   3. 近乎平的表面 + 深度噪声 → 不能被当成曲面。深度模型有量化噪声，
//      把噪声放大成假曲率就是「贴纸在墙上像水波纹」那种 bug
//   4. 双向 2D LUT（深度 B 路径，与 shared Warp.lut2D / test/warp_lut.py 同口径）：
//      横向圆柱只扭 u′、纵向圆柱只扭 v′，基准值与 Python 镜像一致

import CoreGraphics
import Foundation

@main
struct WarpCheck {
    static var fail = 0

    static func check(_ name: String, _ ok: Bool, _ detail: String = "") {
        print((ok ? "PASS  " : "FAIL  ") + name + (detail.isEmpty ? "" : "  [\(detail)]"))
        if !ok { fail += 1 }
    }

    /// f 的入参是深度图上的归一化坐标 [-1,1]
    static func depth(_ w: Int, _ h: Int, _ f: (Double, Double) -> Double) -> DepthModel.Depth {
        var v = [Float](repeating: 0, count: w * h)
        for y in 0..<h {
            let ny = 2.0 * Double(y) / Double(h - 1) - 1
            for x in 0..<w {
                let nx = 2.0 * Double(x) / Double(w - 1) - 1
                v[y * w + x] = Float(min(max(f(nx, ny), 0), 1))
            }
        }
        return DepthModel.Depth(values: v, width: w, height: h)
    }

    static let imgW = 640.0, imgH = 640.0
    /// 单位方 → 整张照片，uv 到像素就是乘一下，方便算预期值
    static let quad = [CGPoint(x: 0, y: 0), CGPoint(x: imgW, y: 0),
                       CGPoint(x: imgW, y: imgH), CGPoint(x: 0, y: imgH)]

    static func lut(_ d: DepthModel.Depth, half: Double = 0.4) -> [Float]? {
        guard let h = Homography.solve(quad) else { return nil }
        return Warp.lut(depth: d, hMat: h, center: CGPoint(x: 0.5, y: 0.5),
                        half: (half, half), rot: 0, imgW: imgW, imgH: imgH)
    }

    static func lut2D(_ d: DepthModel.Depth, half: Double = 0.4) -> Warp.Lut2D? {
        guard let h = Homography.solve(quad) else { return nil }
        return Warp.lut2D(depth: d, hMat: h, center: CGPoint(x: 0.5, y: 0.5),
                          half: (half, half), rot: 0, imgW: imgW, imgH: imgH)
    }

    /// u′ 在 (r,c) 的斜率（dt/du）；1.0 = 不扭曲
    static func slopeU(_ l: Warp.Lut2D, _ r: Int, _ c: Int) -> Double {
        (Double(l.u[r * l.cols + c + 1]) - Double(l.u[r * l.cols + c - 1]))
            / 2 * Double(l.cols - 1)
    }

    /// v′ 在 (r,c) 的斜率（dt/dv）
    static func slopeV(_ l: Warp.Lut2D, _ r: Int, _ c: Int) -> Double {
        (Double(l.v[(r + 1) * l.cols + c]) - Double(l.v[(r - 1) * l.cols + c]))
            / 2 * Double(l.rows - 1)
    }

    /// LUT 的 u′/v′ 与恒等网格（c/(cols-1)、r/(rows-1)）的最大偏差
    static func identityDev(_ l: Warp.Lut2D) -> (Double, Double) {
        var du = 0.0, dv = 0.0
        for r in 0..<l.rows {
            for c in 0..<l.cols {
                let i = r * l.cols + c
                du = max(du, abs(Double(l.u[i]) - Double(c) / Double(l.cols - 1)))
                dv = max(dv, abs(Double(l.v[i]) - Double(r) / Double(l.rows - 1)))
            }
        }
        return (du, dv)
    }

    /// LUT 中间那一列的斜率（dt/du）。1.0 = 不扭曲，<1 = 中间被放大
    static func midSlope(_ l: [Float]) -> Double {
        let c = Warp.cols / 2, r = Warp.rows / 2
        let i = r * Warp.cols + c
        return Double(l[i + 1] - l[i - 1]) / 2 * Double(Warp.cols - 1)
    }

    /// 两侧斜率（离边缘 3 列）
    static func sideSlope(_ l: [Float], nearRight: Bool) -> Double {
        let c = nearRight ? Warp.cols - 4 : 3, r = Warp.rows / 2
        let i = r * Warp.cols + c
        return Double(l[i + 1] - l[i - 1]) / 2 * Double(Warp.cols - 1)
    }

    static func main() {
        // ---------- 1. 平面：严格线性 → 必须不扭 ----------
        // 允许两种结果：返回 nil（最省）或者返回一张恒等 LUT。都不许真的扭。
        let plane = depth(128, 128) { x, y in 0.55 + 0.20 * x + 0.10 * y }
        if let l = lut(plane) {
            let mid = midSlope(l), side = sideSlope(l, nearRight: false)
            check("平面深度 → 不产生扭曲", abs(mid - 1) < 0.002 && abs(side - 1) < 0.002,
                  "mid=\(String(format: "%.4f", mid)) side=\(String(format: "%.4f", side))")
        } else {
            check("平面深度 → 返回 nil（上层绑恒等）", true)
        }

        // ---------- 2. 圆柱：抛物线截面 ----------
        // d = 0.8 - 0.35x²：中心最近、两侧远，和瓶身一个形状
        let cyl = depth(128, 128) { x, _ in 0.80 - 0.35 * x * x }
        if let l = lut(cyl) {
            let mid = midSlope(l)
            let left = sideSlope(l, nearRight: false)
            let right = sideSlope(l, nearRight: true)
            check("圆柱 → 生成 LUT", true)
            // 中间正对相机、压缩最小 → dt/du 小于 1（内容被放大）
            check("圆柱中心 dt/du < 0.95", mid < 0.95,
                  String(format: "%.3f", mid))
            // 两侧掠射 → 比中心陡得多
            check("圆柱两侧斜率 > 中心 × 1.3",
                  min(left, right) > mid * 1.3,
                  String(format: "L=%.2f R=%.2f mid=%.2f", left, right, mid))
            // LUT 单调：不允许回折（回折 = 贴花镜像，边缘会出现假缝）
            var mono = true
            for r in 0..<Warp.rows {
                for c in 1..<Warp.cols where l[r * Warp.cols + c] < l[r * Warp.cols + c - 1] - 1e-6 {
                    mono = false
                }
            }
            check("LUT 每行严格单调递增", mono)
            // 行与行之间必须一致：圆柱沿高度方向不变化，上下两行应几乎相同
            var vdiff = 0.0
            for c in 0..<Warp.cols {
                vdiff = max(vdiff, abs(Double(l[c]) - Double(l[(Warp.rows - 1) * Warp.cols + c])))
            }
            check("圆柱上下两行一致（<0.01）", vdiff < 0.01,
                  String(format: "%.4f", vdiff))
        } else {
            check("圆柱 → 生成 LUT", false, "返回 nil")
        }

        // ---------- 3. 平面 + 深度量化噪声 ----------
        // 8bit 深度图 1/255 ≈ 0.004。这类噪声乘上 gain 会被放大成假曲率，
        // 表现是「贴纸贴在白墙上出现水波纹」。必须仍然判成平面。
        // 用 sin 哈希做确定性噪声（无状态，同一个测试永远同一个值）
        func noise(_ x: Double, _ y: Double) -> Double {
            let v = sin(x * 127.1 + y * 311.7) * 43758.5453
            return (v - v.rounded(.down)) - 0.5
        }
        let noisy = depth(128, 128) { x, y in
            0.55 + 0.20 * x + 0.10 * y + noise(x, y) * 0.008
        }
        if let l = lut(noisy) {
            let mid = midSlope(l)
            check("平面+噪声 → 仍判为平面", abs(mid - 1) < 0.005,
                  "mid=\(String(format: "%.4f", mid))")
        } else {
            check("平面+噪声 → 仍判为平面", true)
        }

        // ---------- 4. 极端输入不能崩 ----------
        let tiny = DepthModel.Depth(values: [0.1, 0.9, 0.2, 0.8], width: 2, height: 2)
        _ = lut(tiny)
        check("2×2 深度图不崩", true)

        // 全常数深度（相机贴着一面墙）→ 没有任何形状信息
        if lut(depth(32, 32) { _, _ in 0.5 }) != nil {
            check("常数深度 → 返回 nil", false)
        } else {
            check("常数深度 → 返回 nil", true)
        }

        // 贴花框完全在照片外 → 不能崩、不能返回垃圾
        let out = depth(32, 32) { x, _ in 0.5 + 0.4 * x }
        _ = Warp.lut(depth: out, hMat: Homography.solve(quad)!,
                     center: CGPoint(x: 3.0, y: 3.0), half: (0.4, 0.4),
                     rot: 0, imgW: imgW, imgH: imgH)
        check("贴花框在照片外不崩", true)

        // ---------- 5. 双向 2D LUT：平面 / 噪声平面 → u′、v′ 都恒等 ----------
        if let l = lut2D(plane) {
            let (du, dv) = identityDev(l)
            check("2D 平面 → u′/v′ 恒等", du < 2e-3 && dv < 2e-3,
                  "du=\(String(format: "%.5f", du)) dv=\(String(format: "%.5f", dv))")
        } else {
            check("2D 平面 → 返回 nil（上层绑恒等）", true)
        }
        if let l = lut2D(noisy) {
            let (du, dv) = identityDev(l)
            check("2D 平面+噪声 → 仍判为平面", du < 6e-3 && dv < 6e-3,
                  "du=\(String(format: "%.5f", du)) dv=\(String(format: "%.5f", dv))")
        } else {
            check("2D 平面+噪声 → 返回 nil（上层绑恒等）", true)
        }

        // ---------- 6. 横向圆柱：只扭 u′，v′ 恒等 ----------
        // 基准值来自 test/warp_lut.py build_lut2d（与 shared Warp.lut2D 同口径）
        if let l = lut2D(cyl) {
            let r = l.rows / 2
            let mid = slopeU(l, r, l.cols / 2)
            let left = slopeU(l, r, 3), right = slopeU(l, r, l.cols - 4)
            check("2D 横向圆柱 → u′ 中心压缩（镜像 0.6121）",
                  abs(mid - 0.612068) < 1e-3, String(format: "%.4f", mid))
            check("2D 横向圆柱 → u′ 两侧更陡（镜像 1.3548/1.3529）",
                  abs(left - 1.354828) < 1e-3 && abs(right - 1.352850) < 1e-3
                    && min(left, right) > mid * 1.3,
                  String(format: "L=%.4f R=%.4f mid=%.4f", left, right, mid))
            let uCenter = Double(l.u[r * l.cols + l.cols / 2])
            check("2D 横向圆柱 → u′ 中点与镜像一致（0.50026）",
                  abs(uCenter - 0.500261) < 5e-4, String(format: "%.6f", uCenter))
            let (_, dv) = identityDev(l)
            check("2D 横向圆柱 → v′ 恒等", dv < 2e-3, String(format: "%.5f", dv))
            var rowDiff = 0.0
            var mono = true
            for rr in 0..<l.rows {
                for c in 0..<l.cols {
                    rowDiff = max(rowDiff, abs(Double(l.u[rr * l.cols + c]) - Double(l.u[r * l.cols + c])))
                }
                for c in 1..<l.cols where l.u[rr * l.cols + c] < l.u[rr * l.cols + c - 1] - 1e-6 {
                    mono = false
                }
            }
            check("2D 横向圆柱 → u′ 各行一致且单调", rowDiff < 1e-4 && mono,
                  String(format: "rowDiff=%.6f", rowDiff))
        } else {
            check("2D 横向圆柱 → 生成 LUT", false, "返回 nil")
        }

        // ---------- 7. 纵向圆柱：只扭 v′，u′ 恒等 ----------
        let cylY = depth(128, 128) { _, y in 0.80 - 0.35 * y * y }
        if let l = lut2D(cylY) {
            let c = l.cols / 2
            let mid = slopeV(l, l.rows / 2, c)
            let top = slopeV(l, 3, c), bot = slopeV(l, l.rows - 4, c)
            check("2D 纵向圆柱 → v′ 中心压缩（镜像 0.7063）",
                  abs(mid - 0.706320) < 1e-3, String(format: "%.4f", mid))
            check("2D 纵向圆柱 → v′ 两端更陡（镜像 1.1585/1.1577）",
                  abs(top - 1.158489) < 1e-3 && abs(bot - 1.157667) < 1e-3
                    && min(top, bot) > mid * 1.3,
                  String(format: "T=%.4f B=%.4f mid=%.4f", top, bot, mid))
            let (du, _) = identityDev(l)
            check("2D 纵向圆柱 → u′ 恒等", du < 2e-3, String(format: "%.5f", du))
        } else {
            check("2D 纵向圆柱 → 生成 LUT", false, "返回 nil")
        }

        // ---------- 8. 2D 极端输入不能崩 ----------
        _ = lut2D(tiny)
        check("2D 2×2 深度图不崩", true)
        if lut2D(depth(32, 32) { _, _ in 0.5 }) != nil {
            check("2D 常数深度 → 返回 nil", false)
        } else {
            check("2D 常数深度 → 返回 nil", true)
        }
        _ = Warp.lut2D(depth: out, hMat: Homography.solve(quad)!,
                       center: CGPoint(x: 3.0, y: 3.0), half: (0.4, 0.4),
                       rot: 0, imgW: imgW, imgH: imgH)
        check("2D 贴花框在照片外不崩", true)

        print(fail == 0 ? "\n全部通过" : "\n\(fail) 项失败")
        exit(fail == 0 ? 0 : 1)
    }
}
