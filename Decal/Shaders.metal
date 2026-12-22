#include <metal_stdlib>
using namespace metal;

// 与 Editor.swift 的 `struct Uniforms` 逐字段同序、同类型。
// 5 个 float2 = 40，6 个 float = 24 → 64，float3x3 (align 16) = 48 → 112，int blend → 116，对齐 16 → 128。
// 与 Android decal.frag 的 uBlend 同一套枚举（0=正常；27 种 PS 混合模式）。
struct Uniforms {
    float2 canvas;
    float2 img;
    float2 offset;
    float2 center;
    float2 halfSize;
    float scale;
    float rot;
    float shade;
    float contact;
    float contactPx;
    float anchor;
    float3x3 hinv;
    int blend;
};

struct VOut {
    float4 pos [[position]];
};

// 一个覆盖全屏的大三角，不用顶点缓冲
vertex VOut vs_main(uint vid [[vertex_id]]) {
    float2 p[3] = { float2(-1.0, -1.0), float2(3.0, -1.0), float2(-1.0, 3.0) };
    VOut o;
    o.pos = float4(p[vid], 0.0, 1.0);
    return o;
}

// MSL 没有 GLSL 的 fwidth：屏幕导数绝对值之和。
// 直接内联而不用辅助函数 —— 部分 MSL 版本会拒绝在非 fragment 上下文里出现 dfdx。
#define FW(v) (fabs(dfdx(v)) + fabs(dfdy(v)))

// ============================================================================
// 图层混合模式（与 Photoshop / W3C Compositing 公式一致；逐行对齐 Android decal.frag）
// 0 正常单独处理；1 溶解按像素哈希随机保留；2..26 全在 blendRGB 里。
// ============================================================================
float blendLum(float3 c) { return 0.30 * c.r + 0.59 * c.g + 0.11 * c.b; }

float3 blendClip(float3 c) {
    float l = blendLum(c);
    float n = min(min(c.r, c.g), c.b);
    if (n < 0.0) c = l + (c - l) * l / max(l - n, 1e-6);
    float x = max(max(c.r, c.g), c.b);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / max(x - l, 1e-6);
    return c;
}

float3 blendSetLum(float3 c, float l) { return blendClip(c + (l - blendLum(c))); }

float blendSat(float3 c) { return max(max(c.r, c.g), c.b) - min(min(c.r, c.g), c.b); }

float3 blendSetSat(float3 c, float s) {
    float mn = min(min(c.r, c.g), c.b);
    float mx = max(max(c.r, c.g), c.b);
    float md = c.r + c.g + c.b - mn - mx;
    float d = mx - mn;
    if (d <= 1e-6) return float3(0.0);
    float3 r;
    r.r = c.r >= mx - 1e-6 ? s : (c.r <= mn + 1e-6 ? 0.0 : (md - mn) / d * s);
    r.g = c.g >= mx - 1e-6 ? s : (c.g <= mn + 1e-6 ? 0.0 : (md - mn) / d * s);
    r.b = c.b >= mx - 1e-6 ? s : (c.b <= mn + 1e-6 ? 0.0 : (md - mn) / d * s);
    return r;
}

float blendBurnCh(float b, float s) {
    if (b >= 1.0) return 1.0;
    if (s <= 0.0) return 0.0;
    return 1.0 - min(1.0, (1.0 - b) / s);
}

float blendDodgeCh(float b, float s) {
    if (b <= 0.0) return 0.0;
    if (s >= 1.0) return 1.0;
    return min(1.0, b / (1.0 - s));
}

float blendSoftD(float cb) {
    return cb <= 0.25 ? ((16.0 * cb - 12.0) * cb + 4.0) * cb : sqrt(max(cb, 0.0));
}

float3 blendHardLight(float3 cb, float3 cs) {
    float3 lo = 2.0 * cb * cs;
    float3 hi = 1.0 - 2.0 * (1.0 - cb) * (1.0 - cs);
    return mix(hi, lo, step(cs, float3(0.5)));
}

float3 blendSoftLight(float3 cb, float3 cs) {
    float3 lo = cb - (1.0 - 2.0 * cs) * cb * (1.0 - cb);
    float3 dd = float3(blendSoftD(cb.r), blendSoftD(cb.g), blendSoftD(cb.b));
    float3 hi = cb + (2.0 * cs - 1.0) * (dd - cb);
    return mix(hi, lo, step(cs, float3(0.5)));
}

float3 blendVivid(float3 cb, float3 cs) {
    float3 lo = float3(blendBurnCh(cb.r, 2.0 * cs.r), blendBurnCh(cb.g, 2.0 * cs.g), blendBurnCh(cb.b, 2.0 * cs.b));
    float3 hi = float3(blendDodgeCh(cb.r, 2.0 * cs.r - 1.0), blendDodgeCh(cb.g, 2.0 * cs.g - 1.0), blendDodgeCh(cb.b, 2.0 * cs.b - 1.0));
    return mix(hi, lo, step(cs, float3(0.5)));
}

float3 blendPin(float3 cb, float3 cs) {
    float3 lo = min(cb, 2.0 * cs);
    float3 hi = max(cb, 2.0 * cs - 1.0);
    return mix(hi, lo, step(cs, float3(0.5)));
}

float3 blendDivide(float3 cb, float3 cs) {
    return float3(
        cb.r <= 0.0 ? 0.0 : (cs.r <= 0.0 ? 1.0 : min(1.0, cb.r / cs.r)),
        cb.g <= 0.0 ? 0.0 : (cs.g <= 0.0 ? 1.0 : min(1.0, cb.g / cs.g)),
        cb.b <= 0.0 ? 0.0 : (cs.b <= 0.0 ? 1.0 : min(1.0, cb.b / cs.b))
    );
}

float3 blendRGB(int m, float3 cb, float3 cs) {
    if (m == 2) return min(cb, cs);
    if (m == 3) return cb * cs;
    if (m == 4) return float3(blendBurnCh(cb.r, cs.r), blendBurnCh(cb.g, cs.g), blendBurnCh(cb.b, cs.b));
    if (m == 5) return max(cb + cs - 1.0, 0.0);
    if (m == 6) return blendLum(cb) <= blendLum(cs) ? cb : cs;
    if (m == 7) return max(cb, cs);
    if (m == 8) return cb + cs - cb * cs;
    if (m == 9) return float3(blendDodgeCh(cb.r, cs.r), blendDodgeCh(cb.g, cs.g), blendDodgeCh(cb.b, cs.b));
    if (m == 10) return min(cb + cs, 1.0);
    if (m == 11) return blendLum(cb) >= blendLum(cs) ? cb : cs;
    if (m == 12) return blendHardLight(cs, cb); // 叠加 = 交换两参的强光
    if (m == 13) return blendSoftLight(cb, cs);
    if (m == 14) return blendHardLight(cb, cs);
    if (m == 15) return blendVivid(cb, cs);
    if (m == 16) return clamp(cb + 2.0 * cs - 1.0, 0.0, 1.0);
    if (m == 17) return blendPin(cb, cs);
    if (m == 18) return step(float3(1.0), cb + cs);
    if (m == 19) return abs(cb - cs);
    if (m == 20) return cb + cs - 2.0 * cb * cs;
    if (m == 21) return max(cb - cs, 0.0);
    if (m == 22) return blendDivide(cb, cs);
    if (m == 23) return blendSetLum(blendSetSat(cs, blendSat(cb)), blendLum(cb));
    if (m == 24) return blendSetLum(blendSetSat(cb, blendSat(cs)), blendLum(cb));
    if (m == 25) return blendSetLum(cs, blendLum(cb));
    if (m == 26) return blendSetLum(cb, blendLum(cs));
    return cs;
}

float blendHash(float2 p) {
    float3 p3 = fract(float3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

fragment float4 fs_main(VOut in [[stage_in]],
                        constant Uniforms &u [[buffer(0)]],
                        texture2d<float> photo [[texture(0)]],
                        texture2d<float> dtex  [[texture(1)]],
                        // 遮挡 mask（前景物体分割）。走独立纹理而不是 uniform 字段：
                        // Uniforms 是 112 字节的硬约束，加字段要两侧同时改、漏一个整屏错位。
                        texture2d<float> ocl   [[texture(2)]],
                        // 光照场：32px 宽的低频亮度图。同样走纹理，零 uniform 字段。
                        texture2d<float> lit   [[texture(3)]],
                        // 弧长 LUT（RGBA32F）：R=u′ G=v′ B=朝向剔除 A=唇下接触阴影。
                        // 平面时绑 2×2 恒等表，曲面时绑 Warp.swift 算出的表（深度源 B=1、A=0）。
                        // 格式/通道语义与 Android decal.frag 槽 4 一致。
                        texture2d<float> warp  [[texture(4)]],
                        sampler smp [[sampler(0)]]) {
    const float3 BG   = float3(0.043, 0.047, 0.055);
    const float3 LUMA = float3(0.2126, 0.7152, 0.0722);

    // Metal 的 position 已经是「左上原点 + 像素坐标」，不用像 GL 那样翻 y
    float2 sp = in.pos.xy;
    float2 ip = (sp - u.offset) / u.scale;
    float2 t  = ip / u.img;

    // 照片外的 letterbox 区域：填背景色（GL 版这里会拉出边缘色带）
    if (t.x < 0.0 || t.x > 1.0 || t.y < 0.0 || t.y > 1.0) return float4(BG, 1.0);

    float3 base = photo.sample(smp, t).rgb;

    // ---- 光照场 ----
    // 不透明贴纸不会透出底下的砖缝、手写字、毛孔，只跟随这块表面的整体受光。
    // 用逐像素亮度做融合 = 半透明叠加，看着就是「一张有透明度的图贴上去」。
    // 实测贴花区内的高频残差 std ≈ 0.10~0.13，浅色贴花上一眼能看出来。
    // 这张 32px 的低频图由 Editor.buildLightTex 生成（含 3×3 模糊，防稀疏采样噪点）。
    float surf = lit.sample(smp, t).r;

    // ---- 平面坐标 ----
    float3 hq = u.hinv * float3(ip, 1.0);
    if (fabs(hq.z) < 1e-7) return float4(base, 1.0);
    float2 uv = hq.xy / hq.z;

    // 到平面边界的距离（uv 单位），平面外自动不画
    float2 qd = min(uv, 1.0 - uv);
    float2 fa = max(float2(FW(uv.x), FW(uv.y)), float2(1e-5));
    float planeFade = smoothstep(0.0, fa.x, qd.x) * smoothstep(0.0, fa.y, qd.y);

    // ---- 遮挡：前景物体挡在平面之前时，贴花不该画上去。
    // 没开遮挡时绑的是 1×1 全白纹理，采样恒为 1，这一乘等于不做事 ——
    // 所以开关状态完全由绑哪张纹理决定，shader 里不需要分支，也不需要 uniform 字段。
    float occ = smoothstep(0.35, 0.65, ocl.sample(smp, t).r);
    planeFade *= occ;

    // ---- 贴花局部坐标（-1..1 为贴花框）----
    float2 d = uv - u.center;
    float c = cos(u.rot), s = sin(u.rot);
    float2 e = float2(c * d.x + s * d.y, -s * d.x + c * d.y);
    float2 n0 = e / u.halfSize;

    // ---- 弧长重映射（双向）----
    // 平面单应把贴花当成刚性板：曲面上一段弧长硬塞进屏幕的弦长，中间被压扁两侧被拉长，
    // 看起来就是「浮着的一块卡片」。真实贴纸按弧长等距贴在表面上，所以屏幕上的贴花
    // 应该中间稀、两侧密。LUT 里存的就是这个分配（平面时退化成恒等，见 Warp.swift）。
    // 与 Android decal.frag 同口径：RGBA32F + 手动双线性（texel 中心 nearest 采样 4 点），
    // 不依赖硬件对 32 位浮点纹理的过滤支持；尺寸从纹理自身拿，不占 uniform 字段。
    float2 wsize = float2(float(warp.get_width()), float(warp.get_height()));
    float2 wmax = wsize - 1.0;
    float2 wp0 = clamp(n0 * 0.5 + 0.5, 0.0, 1.0) * wmax;
    float2 wi0 = clamp(floor(wp0), float2(0.0), wmax);
    float2 wf = wp0 - wi0;
    float2 wi1 = min(wi0 + 1.0, wmax);
    constexpr sampler wsmp(coord::normalized, address::clamp_to_edge, filter::nearest);
    float4 w00 = warp.sample(wsmp, (wi0 + 0.5) / wsize);
    float4 w10 = warp.sample(wsmp, (float2(wi1.x, wi0.y) + 0.5) / wsize);
    float4 w01 = warp.sample(wsmp, (float2(wi0.x, wi1.y) + 0.5) / wsize);
    float4 w11 = warp.sample(wsmp, (wi1 + 0.5) / wsize);
    float4 wp = mix(mix(w00, w10, wf.x), mix(w01, w11, wf.x), wf.y);
    float2 n = wp.xy * 2.0 - 1.0;

    // 边界必须用**未重映射**的 n0：重映射后的值恒在 [-1,1]，拿它判边界等于永不裁剪，
    // 贴花会横向糊到背景上（第一版就踩了）。
    float m = max(fabs(n0.x), fabs(n0.y));

    // AA 带宽用 n0 的屏幕导数：边界是几何位置，跟贴花内容怎么分配无关。
    // 换成 n 的话，曲面边缘那一小段 FW 会爆大数，贴花边缘被糊成一条渐变带。
    float aa = max(FW(n0.x), FW(n0.y));
    float cov = (1.0 - smoothstep(1.0 - aa, 1.0 + aa, m)) * planeFade * wp.z;

    // ---- 接触阴影：贴花外侧一圈极窄的暗带 ----
    float wN = u.contactPx * aa;
    float dd = m - 1.0;
    float ring = (1.0 - smoothstep(0.0, max(wN, 1e-6), dd)) * smoothstep(-aa * 2.0, aa, dd);
    base *= 1.0 - u.contact * ring * occ;   // 被前景挡住的地方不该有接触阴影

    // ---- 贴花 + 表面融合 ----
    // 贴花必须 mipmap（否则缩小 5~9 倍欠采样出锯齿）；负 bias 拉回半级，避免纯 trilinear 发软
    float4 dt = dtex.sample(smp, clamp(n * 0.5 + 0.5, 0.0, 1.0), bias(-1.2));
    // CoreGraphics 解码出来的位图是预乘 alpha 的，还原成直通再算
    if (dt.a > 0.002) dt.rgb /= dt.a;

    float a = dt.a * cov;
    if (a > 0.002) {
        // 全局参考白锚点 + 128px 光照场 + 0.6 次幂压缩（下限 0.45 防暗部消失，上限 1.2 防高光烧白）
        // 常数与 shared/LightField.kt、decal.frag 一致
        float ratio = clamp(surf / max(u.anchor, 0.02), 0.15, 1.5);
        float kk = mix(1.0, clamp(pow(ratio, 0.6), 0.45, 1.2), u.shade);

        // ---- 光照层 ----
        // 顺序不能换：整体系数 → 滚降 → 降饱和。
        // 旧版先算 float3(L*kk) 再和色度相加、最后 clamp：撞顶的通道被单独削掉，
        // 色相跟着漂。实测 kk=2.5 时绿 (0.15,0.65,0.25) 被削成纯白（Δhue -132°）、
        // 洋红 -20.5°；暗部则是色度把亮度补回去，压暗不足（青 0.158 vs 应为 0.124）。
        float3 paint = dt.rgb * kk;          // 整体乘：色相与通道比例严格不变
        float mx = max(max(paint.r, paint.g), paint.b);
        if (mx > 1.0) paint /= mx;           // 过曝整体滚降，最亮通道到 1，不烧白

        // 两端降饱和：cs = min(kk,1/kk) 是「离中性多远」，对称、只降不升。
        // 旧版 pow(kk, 0.42) 在 kk<1 反而抬饱和（0.5^0.42 = 0.75 > 0.5），物理相反。
        // 此时 paint 每个分量都在 [0,1]，chroma 再乘一个 <=1 的增益，
        // 结果数学上落在 [0,1] 内 —— 所以这里不需要 clamp 兜底。
        float cs = min(kk, 1.0 / max(kk, 1e-3));
        float chromaGain = pow(cs, 0.4 * u.shade);
        float Lx = dot(paint, LUMA);
        paint = float3(Lx) + (paint - float3(Lx)) * chromaGain;

        // ---- 阴影混环境色 ----
        // 只降饱和会变灰发脏（污渍感）。阴影里真实发生的是周围表面的散射光渗进来，
        // 所以往低频表面亮度 surf 上靠（不再混逐像素 base：新锚点下暗部 kk 更低、haze
        // 权重更大，混 base 会把底图砖缝/纹理透出来）。
        float haze = clamp(1.0 - kk, 0.0, 1.0) * 0.35 * u.shade;
        paint = mix(paint, float3(surf), haze);

        // 人脸 LUT 的唇下接触阴影（A 通道，已含强度；深度/恒等源 A=0 时无效果）
        paint *= 1.0 - wp.w;

        // ---- 图层混合模式（0 正常 = 旧版；1 溶解按像素哈希做随机阈值）----
        if (u.blend == 1) {
            base = blendHash(floor(sp)) < a ? paint : base;
        } else {
            float3 blended = blendRGB(u.blend, base, paint);
            base = mix(base, blended, a);
        }
    }

    return float4(base, 1.0);
}
