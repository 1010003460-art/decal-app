#version 300 es
precision highp float;

// ============================================================================
// 贴花合成片元着色器：Decal/Shaders.metal 的逐段 GLSL ES 3.00 翻译。
//
// 契约（与 Metal 版/Web 版一致）：
//   · 5 张纹理槽位固定：0 照片 / 1 贴花(预乘) / 2 遮挡 / 3 光照场 / 4 弧长 LUT
//   · uniform 语义同名同序；矩阵按行主序存储，上传时转置成列主序（见 DecalGL.kt）
//   · 坐标：本 shader 内部统一成「左上原点像素坐标」，所以开头把 gl_FragCoord
//     的 y 翻一次（GL 原点在左下）。其余公式与 Metal 版逐行同口径。
//
// 与 Metal 的差异只有一处：warp LUT 在 Metal 是 r32Float 硬件线性采样，
// GLES 3.0 的 R32F 纹理不可硬件线性过滤 → 改为 texelFetch 手动双线性。
// ============================================================================

uniform sampler2D uPhoto;      // 原照片
uniform sampler2D uDecal;      // 贴花图（预乘 alpha）
uniform sampler2D uOccl;       // 遮挡 mask（未启用时绑 1×1 白）
uniform sampler2D uLight;      // 光照场（32px 低频亮度）
uniform sampler2D uWarp;       // 弧长 LUT（R32F，33×16）
uniform sampler2D uFold;       // 折角参数（16×1 R32F；非折角时全 0）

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

out vec4 fragColor;

const vec3 BG = vec3(0.043, 0.047, 0.055);
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

// 与 shared Warp.cols / Warp.rows 保持同一契约（33×16）
const vec2 WARP_SIZE = vec2(33.0, 16.0);

// 折角参数纹理（16×1 R32F，与弧长 LUT 同格式）按行主序存 16 个 float
float foldAt(int i) {
    return texelFetch(uFold, ivec2(i, 0), 0).r;
}

// LUT 手动双线性（R32F 不支持硬件线性过滤；代价只是 4 次 texelFetch）
float warpAt(vec2 st) {
    vec2 wmax = WARP_SIZE - vec2(1.0);
    vec2 p = st * wmax;
    vec2 i0 = clamp(floor(p), vec2(0.0), wmax);
    vec2 f = p - i0;
    ivec2 c0 = ivec2(i0);
    ivec2 c1 = ivec2(min(i0 + vec2(1.0), wmax));
    float v00 = texelFetch(uWarp, ivec2(c0.x, c0.y), 0).r;
    float v10 = texelFetch(uWarp, ivec2(c1.x, c0.y), 0).r;
    float v01 = texelFetch(uWarp, ivec2(c0.x, c1.y), 0).r;
    float v11 = texelFetch(uWarp, ivec2(c1.x, c1.y), 0).r;
    return mix(mix(v00, v10, f.x), mix(v01, v11, f.x), f.y);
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

    // ---- 弧长重映射 ----
    float tw = warpAt(clamp(n0 * 0.5 + 0.5, 0.0, 1.0));
    vec2 n = vec2(tw * 2.0 - 1.0, n0.y);

    // 边界与 AA 带宽必须用未重映射的 n0
    float m = max(abs(n0.x), abs(n0.y));
    float aa = max(fwidth(n0.x), fwidth(n0.y));
    float cov = (1.0 - smoothstep(1.0 - aa, 1.0 + aa, m)) * planeFade;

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
        float kk = mix(1.0, clamp(surf / max(uAnchor, 0.02), 0.25, 2.5), uShade);

        // 顺序不能换：整体乘 → 滚降 → 降饱和
        vec3 paint = dt.rgb * kk;
        float mx = max(max(paint.r, paint.g), paint.b);
        if (mx > 1.0) paint /= mx;

        float cs = min(kk, 1.0 / max(kk, 1e-3));
        float chromaGain = pow(cs, 0.4 * uShade);
        float Lx = dot(paint, LUMA);
        paint = vec3(Lx) + (paint - vec3(Lx)) * chromaGain;

        // 阴影混环境色
        float haze = clamp(1.0 - kk, 0.0, 1.0) * 0.35 * uShade;
        paint = mix(paint, base, haze);

        base = mix(base, paint, a);
    }

    fragColor = vec4(base, 1.0);
}
