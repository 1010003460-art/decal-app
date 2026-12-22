#version 300 es
precision highp float;

// ============================================================================
// 贴花合成片元着色器：Decal/Shaders.metal 的逐段 GLSL ES 3.00 翻译。
//
// 契约（与 Metal 版/Web 版一致）：
//   · 6 张纹理槽位固定：0 照片 / 1 贴花(预乘) / 2 遮挡 / 3 光照场 / 4 弧长 LUT / 5 折角参数
//   · 4 号槽为 RGBA32F LUT（人脸 65×33 / 深度 33×16，尺寸由 uWarpSize 给）：
//       R = u′ 横向弧长   G = v′ 纵向弧长   B = 朝向剔除 occ   A = 唇下接触阴影
//     （深度/恒等源的 B=1、A=0，与旧 R32F 单通道行为等价）
//   · uniform 语义同名同序；矩阵按行主序存储，上传时转置成列主序（见 DecalGL.kt）
//   · 坐标：本 shader 内部统一成「左上原点像素坐标」，所以开头把 gl_FragCoord
//     的 y 翻一次（GL 原点在左下）。其余公式与 Metal 版逐行同口径。
//
// warp LUT 双端都是 RGBA32F + 手动双线性：GL 浮点纹理不可硬件线性过滤 → texelFetch 4 点；
// Metal 用 nearest 采样 4 个 texel 中心。通道语义、网格映射、双端结果逐格一致。
// ============================================================================

uniform sampler2D uPhoto;      // 原照片
uniform sampler2D uDecal;      // 贴花图（预乘 alpha）
uniform sampler2D uOccl;       // 遮挡 mask（未启用时绑 1×1 白）
uniform sampler2D uLight;      // 光照场（128px 低频亮度）
uniform highp sampler2D uWarp; // 弧长 LUT（RGBA32F：u′/v′/occ/接触阴影）
uniform sampler2D uFold;       // 折角参数（16×1 R32F；非折角时全 0）

uniform vec2  uWarpSize;       // LUT 网格尺寸 (cols, rows)
uniform vec2  uCanvas;         // 目标画布像素尺寸
uniform vec2  uImg;            // 照片像素尺寸
uniform vec2  uOffset;         // 照片原点在画布上的偏移（像素）
uniform float uScale;          // 图像像素 → 画布像素
uniform mat3  uHinv;           // 图像像素 → 平面 uv（列主序）
uniform vec2  uCenter;         // 贴花中心（uv）
uniform vec2  uHalf;           // 贴花半宽/半高（uv）
uniform float uRot;            // 贴花旋转（弧度）
uniform float uShade;          // 表面融合强度
uniform float uContact;        // 接触阴影强度
uniform float uContactPx;      // 接触阴影宽度（画布像素）
uniform float uAnchor;         // 融合基准亮度
uniform int   uBlend;          // 图层混合模式（0=正常；枚举同 shared BlendModes / PS 列表）

out vec4 fragColor;

const vec3 BG = vec3(0.043, 0.047, 0.055);
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

// 折角参数纹理（16×1 R32F）按行主序存 16 个 float
float foldAt(int i) {
    return texelFetch(uFold, ivec2(i, 0), 0).r;
}

// LUT 手动四通道双线性（浮点纹理不支持硬件线性过滤；代价只是 4 次 texelFetch）
vec4 warpAt(vec2 st) {
    vec2 wmax = uWarpSize - vec2(1.0);
    vec2 p = clamp(st, 0.0, 1.0) * wmax;
    vec2 i0 = clamp(floor(p), vec2(0.0), wmax);
    vec2 f = p - i0;
    ivec2 c0 = ivec2(i0);
    ivec2 c1 = ivec2(min(i0 + vec2(1.0), wmax));
    vec4 v00 = texelFetch(uWarp, ivec2(c0.x, c0.y), 0);
    vec4 v10 = texelFetch(uWarp, ivec2(c1.x, c0.y), 0);
    vec4 v01 = texelFetch(uWarp, ivec2(c0.x, c1.y), 0);
    vec4 v11 = texelFetch(uWarp, ivec2(c1.x, c1.y), 0);
    return mix(mix(v00, v10, f.x), mix(v01, v11, f.x), f.y);
}

// ============================================================================
// 图层混合模式（与 Photoshop / W3C Compositing 公式一致；cb=底照片，cs=贴花）
// 0 正常单独处理；1 溶解在 main 里用像素哈希做随机阈值；2..26 全在这里。
// iOS Decal/Shaders.metal 的 blendRGB() 逐行同公式；动这里必须同步改那边。
// ============================================================================
float blendLum(vec3 c) { return 0.30 * c.r + 0.59 * c.g + 0.11 * c.b; }

vec3 blendClip(vec3 c) {
    float l = blendLum(c);
    float n = min(min(c.r, c.g), c.b);
    if (n < 0.0) c = l + (c - l) * l / max(l - n, 1e-6);
    float x = max(max(c.r, c.g), c.b);
    if (x > 1.0) c = l + (c - l) * (1.0 - l) / max(x - l, 1e-6);
    return c;
}

vec3 blendSetLum(vec3 c, float l) { return blendClip(c + (l - blendLum(c))); }

float blendSat(vec3 c) { return max(max(c.r, c.g), c.b) - min(min(c.r, c.g), c.b); }

vec3 blendSetSat(vec3 c, float s) {
    float mn = min(min(c.r, c.g), c.b);
    float mx = max(max(c.r, c.g), c.b);
    float md = c.r + c.g + c.b - mn - mx;
    float d = mx - mn;
    if (d <= 1e-6) return vec3(0.0);
    vec3 r;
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

vec3 blendHardLight(vec3 cb, vec3 cs) {
    vec3 lo = 2.0 * cb * cs;
    vec3 hi = 1.0 - 2.0 * (1.0 - cb) * (1.0 - cs);
    return mix(hi, lo, step(cs, vec3(0.5)));
}

vec3 blendSoftLight(vec3 cb, vec3 cs) {
    vec3 lo = cb - (1.0 - 2.0 * cs) * cb * (1.0 - cb);
    // 逐通道套 D(cb)：写成 vec3 分量分别算，避免数组/循环依赖
    vec3 dd = vec3(blendSoftD(cb.r), blendSoftD(cb.g), blendSoftD(cb.b));
    vec3 hi = cb + (2.0 * cs - 1.0) * (dd - cb);
    return mix(hi, lo, step(cs, vec3(0.5)));
}

vec3 blendVivid(vec3 cb, vec3 cs) {
    vec3 lo = vec3(blendBurnCh(cb.r, 2.0 * cs.r), blendBurnCh(cb.g, 2.0 * cs.g), blendBurnCh(cb.b, 2.0 * cs.b));
    vec3 hi = vec3(blendDodgeCh(cb.r, 2.0 * cs.r - 1.0), blendDodgeCh(cb.g, 2.0 * cs.g - 1.0), blendDodgeCh(cb.b, 2.0 * cs.b - 1.0));
    return mix(hi, lo, step(cs, vec3(0.5)));
}

vec3 blendPin(vec3 cb, vec3 cs) {
    vec3 lo = min(cb, 2.0 * cs);
    vec3 hi = max(cb, 2.0 * cs - 1.0);
    return mix(hi, lo, step(cs, vec3(0.5)));
}

vec3 blendDivide(vec3 cb, vec3 cs) {
    return vec3(
        cb.r <= 0.0 ? 0.0 : (cs.r <= 0.0 ? 1.0 : min(1.0, cb.r / cs.r)),
        cb.g <= 0.0 ? 0.0 : (cs.g <= 0.0 ? 1.0 : min(1.0, cb.g / cs.g)),
        cb.b <= 0.0 ? 0.0 : (cs.b <= 0.0 ? 1.0 : min(1.0, cb.b / cs.b))
    );
}

vec3 blendRGB(int m, vec3 cb, vec3 cs) {
    if (m == 2) return min(cb, cs);
    if (m == 3) return cb * cs;
    if (m == 4) return vec3(blendBurnCh(cb.r, cs.r), blendBurnCh(cb.g, cs.g), blendBurnCh(cb.b, cs.b));
    if (m == 5) return max(cb + cs - 1.0, 0.0);
    if (m == 6) return blendLum(cb) <= blendLum(cs) ? cb : cs;
    if (m == 7) return max(cb, cs);
    if (m == 8) return cb + cs - cb * cs;
    if (m == 9) return vec3(blendDodgeCh(cb.r, cs.r), blendDodgeCh(cb.g, cs.g), blendDodgeCh(cb.b, cs.b));
    if (m == 10) return min(cb + cs, 1.0);
    if (m == 11) return blendLum(cb) >= blendLum(cs) ? cb : cs;
    if (m == 12) return blendHardLight(cs, cb); // 叠加 = 交换两参的强光
    if (m == 13) return blendSoftLight(cb, cs);
    if (m == 14) return blendHardLight(cb, cs);
    if (m == 15) return blendVivid(cb, cs);
    if (m == 16) return clamp(cb + 2.0 * cs - 1.0, 0.0, 1.0);
    if (m == 17) return blendPin(cb, cs);
    if (m == 18) return step(vec3(1.0), cb + cs);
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

// 溶解用的像素哈希（整数像素坐标 → [0,1)）：GLSL/MSL 用同一条公式
float blendHash(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

void main() {
    // GL 的 gl_FragCoord 原点在左下（FBO 同理）；翻成左上后与 Metal 版一致
    vec2 sp = vec2(gl_FragCoord.x, uCanvas.y - gl_FragCoord.y);
    vec2 ip = (sp - uOffset) / uScale;
    vec2 t  = ip / uImg;

    // 照片外的 letterbox 区域
    if (t.x < 0.0 || t.x > 1.0 || t.y < 0.0 || t.y > 1.0) {
        fragColor = vec4(BG, 1.0);
        return;
    }

    vec3 base = texture(uPhoto, t).rgb;

    // 低频光照场（不是逐像素亮度：否则是半透明叠加，会透出底下的纹理）
    float surf = texture(uLight, t).r;

    // ---- 平面坐标 ----
    // 普通模式：uHinv 直接把图像像素映射到贴花框 uv。
    // 折角模式（平面驱动）：uHinv 换成左平面逆单应，右侧用 uFold 里的右平面逆单应。
    // 两套都直接输出「原贴花框 uv」，且折线上 u==u0、v 同值（天然连续，无需重映射）。
    vec3 hq = uHinv * vec3(ip, 1.0);
    if (abs(hq.z) < 1e-7) {
        fragColor = vec4(base, 1.0);
        return;
    }
    vec2 uv = hq.xy / hq.z;
    if (foldAt(0) > 0.5 && uv.x > foldAt(10)) {
        mat3 hR = mat3(foldAt(1), foldAt(2), foldAt(3),
                       foldAt(4), foldAt(5), foldAt(6),
                       foldAt(7), foldAt(8), foldAt(9));
        vec3 rq = hR * vec3(ip, 1.0);
        if (abs(rq.z) < 1e-7) {
            fragColor = vec4(base, 1.0);
            return;
        }
        uv = rq.xy / rq.z;
    }

    vec2 qd = min(uv, 1.0 - uv);
    vec2 fa = max(vec2(fwidth(uv.x), fwidth(uv.y)), vec2(1e-5));
    float planeFade = smoothstep(0.0, fa.x, qd.x) * smoothstep(0.0, fa.y, qd.y);

    // ---- 遮挡（开关只换绑哪张纹理，shader 无分支）----
    float occ = smoothstep(0.35, 0.65, texture(uOccl, t).r);
    planeFade *= occ;

    // ---- 贴花局部坐标 ----
    vec2 d = uv - uCenter;
    float c = cos(uRot), s = sin(uRot);
    vec2 e = vec2(c * d.x + s * d.y, -s * d.x + c * d.y);
    vec2 n0 = e / uHalf;

    // ---- 弧长重映射（RGBA：u′ / v′ / 朝向剔除 / 唇下接触阴影）----
    vec4 wp = warpAt(n0 * 0.5 + 0.5);
    vec2 n = wp.xy * 2.0 - 1.0;

    // 边界与 AA 带宽必须用未重映射的 n0
    float m = max(abs(n0.x), abs(n0.y));
    float aa = max(fwidth(n0.x), fwidth(n0.y));
    float cov = (1.0 - smoothstep(1.0 - aa, 1.0 + aa, m)) * planeFade * wp.z;

    // ---- 接触阴影 ----
    float wN = uContactPx * aa;
    float dd = m - 1.0;
    float ring = (1.0 - smoothstep(0.0, max(wN, 1e-6), dd)) * smoothstep(-aa * 2.0, aa, dd);
    base *= 1.0 - uContact * ring * occ;

    // ---- 贴花 + 表面融合 ----
    // mipmap 必开（否则缩小 5~9 倍欠采样出锯齿），但纯 trilinear 的 LOD 偏保守：
    // 贴花常斜贴，u/v 压缩不等比 + 模拟器无各向异性过滤时按最压缩轴选级 → 字边发软。
    // 负 bias 拉回半级偏向细一级（真机另有 8× 各向异性兜底）。
    vec4 dt = texture(uDecal, clamp(n * 0.5 + 0.5, 0.0, 1.0), -1.2);
    if (dt.a > 0.002) dt.rgb /= dt.a;      // 预乘 alpha → 直通

    float a = dt.a * cov;
    if (a > 0.002) {
        // 全局参考白锚点 + 128px 光照场 + 0.6 次幂压缩（下限 0.45 防暗部消失，上限 1.2 防高光烧白）
        // 常数与 shared/LightField.kt、Shaders.metal 一致
        float ratio = clamp(surf / max(uAnchor, 0.02), 0.15, 1.5);
        float kk = mix(1.0, clamp(pow(ratio, 0.6), 0.45, 1.2), uShade);

        // 顺序不能换：整体乘 → 滚降 → 降饱和
        vec3 paint = dt.rgb * kk;
        float mx = max(max(paint.r, paint.g), paint.b);
        if (mx > 1.0) paint /= mx;

        float cs = min(kk, 1.0 / max(kk, 1e-3));
        float chromaGain = pow(cs, 0.4 * uShade);
        float Lx = dot(paint, LUMA);
        paint = vec3(Lx) + (paint - vec3(Lx)) * chromaGain;

        // 阴影混环境色（混低频表面亮度，不混逐像素 base —— 暗部 haze 权重大时不会透出底图纹理）
        float haze = clamp(1.0 - kk, 0.0, 1.0) * 0.35 * uShade;
        paint = mix(paint, vec3(surf), haze);

        // 人脸 LUT 的唇下接触阴影（A 通道，已含强度；深度/恒等源 A=0 时无效果）
        paint *= 1.0 - wp.w;

        // ---- 图层混合模式（0 正常 = 旧版行为逐像素一致；1 溶解按像素哈希做随机阈值）----
        if (uBlend == 1) {
            base = blendHash(floor(sp)) < a ? paint : base;
        } else {
            vec3 blended = blendRGB(uBlend, base, paint);
            base = mix(base, blended, a);
        }
    }

    fragColor = vec4(base, 1.0);
}
