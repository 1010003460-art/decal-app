import CoreGraphics
import Foundation
import SwiftUI
import UIKit

/// 文字贴花样式（与 Android TextDecalStyle 字段同义）。
struct TextDecalStyle {
    var text: String = "贴花"
    var fontSize: CGFloat = 110
    var bold: Bool = true
    var fillMode: Int = 1            // 0 单色 / 1 渐变
    var fillColor: Color = Color(red: 1.0, green: 0.82, blue: 0.40)
    var fillColor2: Color = Color(red: 1.0, green: 0.37, blue: 0.49)
    var fillAngle: Double = 90       // 0 左→右，90 上→下
    var strokeMode: Int = 1          // 0 无 / 1 单色 / 2 渐变
    var strokeColor: Color = .white
    var strokeColor2: Color = Color(red: 0.49, green: 0.92, blue: 1.0)
    var strokeAngle: Double = 90
    var strokeWidth: CGFloat = 6
}

/// 文字 → 透明底贴花图（对应 Android TextDecal）。
/// 用 CoreGraphics 直接合成：文字先画成 alpha mask，再按 mask 填单色/线性渐变；
/// 描边 mask（NSStrokeWidth 仅轮廓）先铺在下面，填充 mask 盖在上面 → 可见外描边 ≈ strokeWidth。
enum TextDecal {
    private struct TextLayout {
        let font: UIFont
        let paragraph: NSParagraphStyle
        let cw: CGFloat
        let ch: CGFloat
        let pad: CGFloat
        let w: Int
        let h: Int
    }

    static func render(_ st: TextDecalStyle, preview: Bool = false) -> CGImage? {
        let text = st.text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        let scale: CGFloat = preview ? 1 : 2
        let maxW: CGFloat = preview ? 900 : 1800
        let maxH: CGFloat = preview ? 640 : 3000
        var fontPt = max(24, min(240, st.fontSize)) * scale
        let strokePx = st.strokeMode == 0 ? 0 : max(0, min(30, st.strokeWidth)) * scale
        let pad = 16 * scale + strokePx
        let maxContent = max(1, maxW - pad * 2)

        var layout: TextLayout?
        for _ in 0..<7 {
            let font = UIFont.systemFont(ofSize: fontPt, weight: st.bold ? .bold : .regular)
            let para = NSMutableParagraphStyle()
            para.lineSpacing = fontPt * 0.04
            let attrs: [NSAttributedString.Key: Any] = [.font: font, .paragraphStyle: para]
            let bound = (text as NSString).boundingRect(
                with: CGSize(width: maxContent, height: .greatestFiniteMagnitude),
                options: [.usesLineFragmentOrigin, .usesFontLeading],
                attributes: attrs, context: nil)
            let cw = max(1, ceil(bound.width))
            let ch = max(1, ceil(bound.height))
            let w = Int(ceil(cw + pad * 2))
            let h = Int(ceil(ch + pad * 2))
            layout = TextLayout(font: font, paragraph: para, cw: cw, ch: ch, pad: pad, w: w, h: h)
            if h <= Int(maxH) && w <= Int(maxW) + 2 { break }
            fontPt *= 0.82
        }
        guard let l = layout, l.w > 0, l.h > 0, l.w <= 4096, l.h <= 4096 else { return nil }

        let size = CGSize(width: l.w, height: l.h)
        let drawRect = CGRect(x: l.pad, y: l.pad, width: l.cw, height: l.ch)
        let fillMask = makeMask(text: text, layout: l, drawRect: drawRect, stroke: false, size: size)
        let strokeMask: CGImage? = (st.strokeMode == 0 || strokePx <= 0.05) ? nil :
            makeMask(text: text, layout: l, drawRect: drawRect, stroke: true, strokePx: strokePx, size: size)

        guard let ctx = CGContext(
            data: nil, width: l.w, height: l.h, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }
        ctx.clear(CGRect(origin: .zero, size: size))
        if let sm = strokeMask,
           let img = tint(sm, c1: st.strokeColor, c2: st.strokeColor2,
                          gradient: st.strokeMode == 2, angle: st.strokeAngle) {
            ctx.draw(img, in: CGRect(origin: .zero, size: size))
        }
        if let fm = fillMask,
           let img = tint(fm, c1: st.fillColor, c2: st.fillColor2,
                          gradient: st.fillMode == 1, angle: st.fillAngle) {
            ctx.draw(img, in: CGRect(origin: .zero, size: size))
        }
        return ctx.makeImage()
    }

    /// 把文字画成全黑不透明（alpha 即字形/描边形状）的 mask 图。
    private static func makeMask(
        text: String, layout l: TextLayout, drawRect: CGRect,
        stroke: Bool, strokePx: CGFloat = 0, size: CGSize
    ) -> CGImage? {
        let fmt = UIGraphicsImageRendererFormat()
        fmt.scale = 1
        fmt.opaque = false
        let attrs: [NSAttributedString.Key: Any]
        if stroke {
            // NSStrokeWidth 是字号百分比；正数=仅描边。中心描边×2，填充盖住内侧后可见外描边≈strokePx
            let pct = (strokePx * 2 / l.font.pointSize) * 100
            attrs = [
                .font: l.font,
                .paragraphStyle: l.paragraph,
                .strokeColor: UIColor.black,
                .strokeWidth: NSNumber(value: Double(pct)),
            ]
        } else {
            attrs = [
                .font: l.font,
                .paragraphStyle: l.paragraph,
                .foregroundColor: UIColor.black,
            ]
        }
        return UIGraphicsImageRenderer(size: size, format: fmt).image { _ in
            (text as NSString).draw(
                with: drawRect,
                options: [.usesLineFragmentOrigin, .usesFontLeading],
                attributes: attrs, context: nil)
        }.cgImage
    }

    /// 按 mask 的 alpha 给一块画布上色（单色或线性渐变）。
    /// 渐变方向与 Android 同口径：0° 左→右，90° 上→下；CG 坐标 y 向上，所以 dy 取反。
    private static func tint(
        _ mask: CGImage, c1: Color, c2: Color, gradient: Bool, angle: Double
    ) -> CGImage? {
        let w = mask.width, h = mask.height
        guard let ctx = CGContext(
            data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
            space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
        ) else { return nil }
        let rect = CGRect(x: 0, y: 0, width: w, height: h)
        let u1 = UIColor(c1).cgColor
        let u2 = UIColor(c2).cgColor
        if gradient {
            let rad = angle * .pi / 180
            let dx = CGFloat(cos(rad))
            let dy = CGFloat(sin(rad))
            var ext = abs(CGFloat(w) * dx) + abs(CGFloat(h) * dy)
            if ext < 0.001 { ext = 1 }
            let cx = CGFloat(w) / 2
            let cy = CGFloat(h) / 2
            let hx = dx * ext / 2
            let hy = -dy * ext / 2
            let locs: [CGFloat] = [0, 1]
            if let g = CGGradient(colorsSpace: CGColorSpaceCreateDeviceRGB(),
                                  colors: [u1, u2] as CFArray, locations: locs) {
                ctx.drawLinearGradient(
                    g,
                    start: CGPoint(x: cx - hx, y: cy - hy),
                    end: CGPoint(x: cx + hx, y: cy + hy),
                    options: [.drawsBeforeStartLocation, .drawsAfterEndLocation])
            }
        } else {
            ctx.setFillColor(u1)
            ctx.fill(rect)
        }
        ctx.setBlendMode(.destinationIn)
        ctx.draw(mask, in: rect)
        return ctx.makeImage()
    }
}
