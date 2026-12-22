import CoreGraphics
import Foundation
import Metal

// ============================================================================
// CGImage → Metal 纹理
//
// 为什么不用 MTKTextureLoader：它按 CGImage 的 bitmapInfo 自己去推断像素格式，
// 推断不准的时候不报错、只是颜色不对。真机上出现过「照片整体发蓝、贴图发虚像透明的」，
// 而同一份代码在 Web 参考实现里是对的 —— 差异就落在这一层格式推断上。
//
// 为什么是 BGRA 而不是 RGBA：CGBitmapContext 在 iOS 上原生就是 BGRA
// （premultipliedFirst + byteOrder32Little）。写 premultipliedLast + byteOrder32Big（RGBA）
// 时 CGContext 可能直接返回 nil，于是纹理变 nil、整块照片不画，屏幕上只剩 clearColor 的
// 深蓝灰 —— 这正好就是「照片变成蓝色」那个现象。
//
// 行序：CGBitmapContext 的 buffer 第 0 行就是图像顶部，与 Metal 纹理 v=0（左上）一致，
// 不需要翻转。DecalTests/TextureIOSTests.swift 在 iOS 模拟器上对这两条都做了断言。
// ============================================================================

enum TextureIO {

    /// `mipmapped: true` 用于贴花：1024px 贴图常被缩到 150~200px，无 mipmap 会欠采样成锯齿。
    /// 生成失败只会退回「只有 level 0」的旧行为，不返回 nil（避免整张贴花消失）。
    static func bgra8(from cg: CGImage, device: MTLDevice, mipmapped: Bool = false) -> MTLTexture? {
        let w = cg.width, h = cg.height
        guard w > 0, h > 0, let cs = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }

        let info = CGImageAlphaInfo.premultipliedFirst.rawValue
                 | CGBitmapInfo.byteOrder32Little.rawValue
        guard let ctx = makeContext(width: w, height: h, space: cs, info: info) else { return nil }
        ctx.interpolationQuality = .high
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
        guard let buf = ctx.data else { return nil }

        let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .bgra8Unorm,
                                                         width: w, height: h, mipmapped: mipmapped)
        d.usage = .shaderRead
        guard let t = device.makeTexture(descriptor: d) else { return nil }
        t.replace(region: MTLRegionMake2D(0, 0, w, h), mipmapLevel: 0,
                  withBytes: buf, bytesPerRow: w * 4)
        if mipmapped, let q = device.makeCommandQueue(), let cb = q.makeCommandBuffer(),
           let blit = cb.makeBlitCommandEncoder() {
            blit.generateMipmaps(for: t)
            blit.endEncoding()
            cb.commit()
            cb.waitUntilCompleted()
        }
        return t
    }

    /// 单通道 8bit 纹理（遮挡 mask）。直接从 CVPixelBuffer 的字节上传，不经过 CGImage 重绘。
    /// 用 r8 而不是 bgra8：4096² 的 mask 按 RGBA 要 67MB，单通道只要 16.7MB。
    static func r8(bytes: UnsafeRawPointer, width: Int, height: Int,
                   bytesPerRow: Int, device: MTLDevice) -> MTLTexture? {
        guard width > 0, height > 0, bytesPerRow >= width else { return nil }
        let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .r8Unorm,
                                                         width: width, height: height,
                                                         mipmapped: false)
        d.usage = .shaderRead
        guard let t = device.makeTexture(descriptor: d) else { return nil }
        t.replace(region: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0,
                  withBytes: bytes, bytesPerRow: bytesPerRow)
        return t
    }

    /// 1×1 常量纹理。「没开遮挡」时绑一张全白，shader 采样恒为 1 —— 这样开关不需要
    /// uniform 字段，也不需要 shader 分支。
    static func solid(_ v: UInt8, device: MTLDevice) -> MTLTexture? {
        var b = v
        return r8(bytes: &b, width: 1, height: 1, bytesPerRow: 1, device: device)
    }

    /// 1×1 全透明（BGRA 全 0）。看深度预览时绑给 texture(1)，
    /// shader 里 `a = dt.a * cov` 恒为 0，贴花整块不画 ——
    /// 比「加一个 uniform 开关 + 分支」便宜，也不需要改 112 字节布局。
    static func transparent(device: MTLDevice) -> MTLTexture? {
        let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .bgra8Unorm,
                                                         width: 1, height: 1, mipmapped: false)
        d.usage = .shaderRead
        guard let t = device.makeTexture(descriptor: d) else { return nil }
        var px: UInt32 = 0
        t.replace(region: MTLRegionMake2D(0, 0, 1, 1), mipmapLevel: 0,
                  withBytes: &px, bytesPerRow: 4)
        return t
    }

    /// 四通道 float 纹理（弧长 LUT）：R = u′ 横向弧长、G = v′ 纵向弧长、
    /// B = 朝向剔除 occ、A = 唇下接触阴影（与 Android decal.frag 槽 4 同语义）。
    /// 用 rgba32Float 而不是 r8Unorm：r8 的 1/255 量化在 1024px 贴花上就是 4px 错位。
    /// 深度源 B=1、A=0；iOS 本轮只接深度 B 路径，但格式/通道语义与 shared FaceSurface 对齐。
    static func rgba32(_ v: [Float], width: Int, height: Int, device: MTLDevice) -> MTLTexture? {
        guard width > 0, height > 0, v.count >= width * height * 4 else { return nil }
        let d = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba32Float,
                                                         width: width, height: height,
                                                         mipmapped: false)
        d.usage = .shaderRead
        guard let t = device.makeTexture(descriptor: d) else { return nil }
        v.withUnsafeBytes { raw in
            t.replace(region: MTLRegionMake2D(0, 0, width, height), mipmapLevel: 0,
                      withBytes: raw.baseAddress!, bytesPerRow: width * 16)
        }
        return t
    }

    /// 2×2 恒等 LUT：四个角分别是 (u′=0/1, v′=0/1)，B=1（不剔除）、A=0（无接触阴影）。
    /// 平面 / 没有深度图时绑它：shader 手动双线性从 4 个角插出的就是 (n0.x, n0.y, 1, 0)，
    /// 贴花照原样摊平。1×1 常量做不到 —— 恒等映射的值依赖位置。
    static func warpIdentity(device: MTLDevice) -> MTLTexture? {
        rgba32([
            0, 0, 1, 0,   1, 0, 1, 0,
            0, 1, 1, 0,   1, 1, 1, 0,
        ], width: 2, height: 2, device: device)
    }

    /// 自己分配内存的 CGBitmapContext（data: nil 交给 CoreGraphics 管）
    static func makeContext(width: Int, height: Int,
                            space: CGColorSpace, info: UInt32) -> CGContext? {
        CGContext(data: nil, width: width, height: height,
                  bitsPerComponent: 8, bytesPerRow: width * 4,
                  space: space, bitmapInfo: info)
    }

    /// iOS 上可用的位图格式组合（单元测试用它判断平台支持面）
    static func nativeInfo() -> UInt32 {
        CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
    }
}
