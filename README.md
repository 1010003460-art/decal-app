# 贴花（Decal）

把一张贴纸 / 文字 / logo 贴到照片里的**平面**上，并跟随表面的透视和明暗。

双端原生 App：iOS（SwiftUI + Metal）与 Android（原生 View + GLES 3.0），都没有 WebView。
纯算法（单应、弧长 LUT、光照场）放在 `shared/` 里用 Kotlin Multiplatform 共享，两头跑同一份数学。
iOS 自签安装（Sideloadly + 免费 Apple ID，7 天）；Android 直接装 debug APK。

---

## 它是怎么做的

```
照片 + 用户拖的四个角
        ↓
   四点单应矩阵 H（单位方 → 图像四角）        Homography.swift
        ↓
   Depth Anything V2 Small → 相对深度图       DepthModel.swift
        ↓
   逐像素逆采样：屏幕像素 → 图像像素 → 平面 uv → 贴花坐标
        ↓                                    Shaders.metal
   L1 光照融合（128px 低频光照场 + 全局参考白 + 0.6 次幂软压缩 + 两端降饱和）+ 接触阴影
        ↓
   一次 draw call 出图；导出时同样的 shader 渲到 4096 内的离屏纹理
```

**平面为什么不需要 3D**：贴花只落在用户指定的平面上，而平面→图像是一个精确的
单应变换，透视缩短由 H 自带，不需要建模。

**曲面为什么必须靠深度**：平面单应等价于**正交投影**。圆柱上的点在屏幕上位置是
`R·sinθ`，而它正交投影到切平面上的坐标也是 `R·sinθ` —— 两者线性相关，所以贴花
在曲面上**永远不变形**，不管单应算得多准。真实贴纸不可拉伸，内容按**弧长** `R·θ`
分布，投影到屏幕后边缘才会被压缩。`sinθ` vs `θ` 就是「贴了张幻灯片」和「贴纸卷上去」
的区别，这个差别平面数学给不出来。

**深度模型现状**：`apple/coreml-depth-anything-v2-small` 已接进 App（49.8MB，
输入 518×392，输出 `depth` 是 **image 类型**不是数组，相对深度 0..1）。
推理 + 可视化（画布上的「深度」开关）+ **弧长扭曲**都已接上。

**曲面/平面不分类，判据是连续的**：把贴花框内的深度场做一次二维平面拟合，
残差就是「这块表面离平面有多远」——平面在深度图上本来就是一个斜面，
去线性项后残差 ≈ 0。残差除以深度跨度得到无量纲的「弯度」，一路乘进弧长积分：

```
弯度 gate = min(1, rms(残差)/0.02)            ← 平面时自动 →0
弧长 = ∫ sqrt(1 + (gain·gate·∂残差/∂u)²) du    ← gate=0 时恒等
```

所以**没有 if、没有阈值悬崖、没有强度滑杆**：平面输出恒等映射（和没这功能一样，
实测中心拉伸 1.000），圆柱自动卷起来（实测 0.672，理论 2/π ≈ 0.637）。
连续判据的好处是拖角、换照片、部分平面部分曲面都不会跳变。

唯一的经验常数是 `gain = 0.7`：深度是相对值，数学上不知道「深度差 0.1 对应表面
转过多少弧度」。标定依据是瓶身（圆柱，可见弧接近半圆）。`test/warp_lut.py` 是同一
套公式的 Python 版，出对照图用。

LUT 只有 33×16（3KB），靠硬件双线性插值当低通 —— 深度模型的有效结构分辨率远低于
像素，细网格只会把它的块状噪声搬成贴花上的锯齿。生成时机和 anchor 一样不随拖动变：
松手/换图才重算，拖动中不动，否则贴纸会自己在「呼吸」。

**为什么用 Metal 而不是 Web**：同一套数学，原生能直接吃 CoreML（后面接深度遮挡）、
系统分享、原生手势；也不再依赖 WKWebView 的 60fps 节流与内存上限。

## 目录

```
Decal/
  Shaders.metal       全屏片元着色器（GLSL 的 1:1 翻译）
  Editor.swift        状态 + 几何 + Metal 管线 + 导出（原 decal.html 的 700 行 JS）
  Homography.swift    行主序 Mat3 + 8×8 高斯消元
  ContentView.swift   SwiftUI 面板 + Canvas 手柄 + PhotosPicker
  DepthModel.swift    深度推理（只依赖 CoreML，CI 里能直接编译跑）
  Warp.swift          双向弧长重参数化 LUT（33×16 RGBA32F u′·v′；平面时自动恒等；iOS 只接深度 B）
  DecalApp.swift      入口
  decal.html          Web 参考实现，**不进包**（旧版 WKWebView 外壳用的，留作对照/将来做安卓）
Model/                深度模型占位目录（.mlmodelc 由 CI 用 coremlcompiler 现编，不入库）
project.yml           XcodeGen 工程描述
shared/               KMP 共享纯算法（commonMain，Android 与桌面 JVM 测试共用）
  Homography.kt       行主序 Mat3 + 8×8 高斯消元 + 雅可比 + decalHalf
  Warp.kt             深度场二维平面拟合 + 弧长 LUT（33×16；lut2D 双向 u′·v′ 为 Android/iOS 深度路径，lut 单向保留兼容）
  FaceSurface.kt      人脸真 3D 披挂式 LUT（自适应 ~2px/格 ≤24000 格 RGBA：478 点相机重建 + 898 三角光栅化 → 网格坐标距整数 1e-6 内吸附取整（snapCoord）→ 脸轮廓按 Catmull-Rom 闭合样条平滑轮廓的有向距离（带内射线法判内外）抗锯齿裁剪 + 下颌以下接深度图续到脖子并按 PhotoRgba 皮肤/衣服裁切（YCbCr 暖肤色 + 脸部参考限幅含暖度下限 + 暗影桥接 + 4 连通泛洪 + BFS 边界阻断 + ≤12 格小洞回填 + 2×2 邻域皮肤边界格级 AA）→ σ=11% 脸高 z 全局平滑 + 五官（眉/眼/鼻/唇）凸包掩码（高斯羽化）内改用轻平滑细节 z（弧长斜率按掩码混合、细节偏差 ×1.7 增益，slopeMax 3.0）→ 双向 3D 弧长 u′·v′ + 朝向剔除 + 唇下/下颌接触阴影 3×3 子采样抗锯齿 + 五官阴影（竖直投影：眉→眼窝/鼻底/下唇下 + 眼窝等凹陷 AO））
  LightField.kt       128px 低频亮度场 + 3×3 模糊 + 全局参考白 anchorRef
  Fold.kt             平面驱动双单应（折角几何：左右墙各一套 pixel↔uv 单应）
  FoldDetect.kt       自动折角识别（双平面 RANSAC + 边缘吸附 + 七项判据）+ 整图自动判断链 auto()
  PlaneFit.kt         自动透视贴合：无折角时对深度做单平面 RANSAC，把四角框摆成主平面的透视梯形
  commonTest/         HomographyTest / WarpTest / Warp2DTest / LightFieldTest / FoldTest / PlaneFitTest / FaceSurfaceTest / FaceSurfaceGoldenTest / FaceSurfaceMountTest / BlendModesTest / RetouchTest / DecalDocTest（79 条，`./gradlew :shared:jvmTest`）
androidApp/           原生 Android 壳（View，无 Compose）：GLSurfaceView + Canvas 手柄 + 原生面板
  java/…/DecalRenderer.kt   GLES 3.0 渲染器（纹理槽 0..4 与 Metal 版一致；槽 5 = 折角参数 16×1 R32F）+ 4096 离屏导出；贴花纹理开 mipmap（三线性 + 支持时 8× 各向异性）
  java/…/DecalModel.kt      状态派生 / 手势 / 后台线程 / MediaStore 存图
  java/…/DecalState.kt      跨线程状态（@Volatile）
  java/…/DepthModel.kt      LiteRT 推理（686×518 NCHW，模型不入库）
  java/…/Occlusion.kt       MediaPipe ImageSegmenter + DeepLab-V3 前景分割 → 遮挡 mask（模型不入库）
  assets/decal.frag         Shaders.metal 的 GLSL ES 3.00 逐段翻译（槽 4 RGBA32F LUT 手动双线性，与 Metal 同口径）
  assets/depth_anything_v2_small_wi8_afp32.tflite  由 test/fetch_android_model.sh 下载，不入库
  assets/deeplab_v3.tflite  同上（前景分割，2.78MB，Apache-2.0）
  assets/face_landmarker.task / selfie_multiclass_256x256.tflite  同上（人脸网格 / 皮肤分割）
  assets/easyportrait_lips_512.tflite  唇部分割 15.1MB，随仓库提交；皮肤与唇部分割只在首次用美颜时按需计算
test/                 验证脚本（素材与产物已 gitignore）
  fetch_android_model.sh  下载 Android 四个模型并校验 sha256
verify_homography.mjs 单应数学自检（与 Swift 侧同算法）
```

## 已验证的

| 项 | 方法 | 结果 |
|---|---|---|
| 单应矩阵 | `verify_homography.mjs`，6 项 | 四角误差 1.4e-14 px |
| 着色器坐标 | Web 版与 numpy SVD-DLT + CPU 双线性的独立实现逐像素比（`test/ref_check.py`） | 三张真实照片，内部区域最大差 **0.49/255** |
| 拖拽交互 | Web 版真实指针事件（`test/drag.js`） | 拖角 134.2 期望 / 134.0 实际 |
| 导出 | 4096 上限离屏渲染 | Web 版 21ms；原生版待测 |
| 光照层数学 | `test/light_check.py`（纯标准库，进 CI） | 亮度守恒 2e-16、饱和度只降不升、shade=0 完整退化、全局参考白（surf==anchor→kk=1；阴影 0.3×→kk 0.486；深阴影下限 0.45、亮部封顶 1.2）；双端 shader 常数/公式逐字一致 |
| 光照层视觉 | `test/light_demo.py` 合成侧光+窄软窗影砖墙 + 白贴纸 | 旧版(32px+中心锚点)：阴影不变暗、窄窗影凹陷 0.026；新版(128px+全局锚点+0.6次幂+下限0.45)：阴影 mean 0.779→0.566、窗影凹陷 0.229、无锐边透底（梯度p95 2.06/255） |
| Android 光照实测 | `decal_test` 模拟器 4 图 ×（表面融合 0% / 100%）探针导出，像素采样（`test/android_probe/light_new/`） | wall_crop 贴花亮度 −19.8%、bottle −38.7%、face −44.4%、building −19.5%；日志 anchor 与 Python 参照差 ≤0.001（0.930/0.840/0.611/0.964，128×103 等） |
| Android 光照暗部修正（脸上 X 变黑） | `decal_test` 模拟器 face.png 用户位置 MAX，旧/新 shader 同位置 A/B（`test/android_probe/light_fix/face_x_old_vs_new.png`） | 旧 pow(1.35) 无下限：脸部右下阴影 ratio≈0.16 → kk=0.12，X 变黑像被吞掉；改 0.6 次幂 + clamp 0.45..1.2：同位置 kk 0.45..1.09、X 保持暗青色可辨认（默认 shade 0.75）；`light_check` / `light_demo` 全 PASS |
| 深度模型 | `test/DepthBootCheck.swift`（CI，5 秒，编真源码） | 加载 652ms / 推理 675ms / 518×392 / 值域 0.033..1.000 / 瓶身 0.799 vs 背景 0.059 |
| 深度可视化 | 模拟器 UI 测试 `testDepthPreviewTurnsPhotoGrayscale` | 点「深度」后照片带饱和色比例掉到 <25%，贴花被顶掉 |
| 弧长扭曲数学 | `test/WarpCheck.swift`（CI，编真源码） | 平面 + 8bit 噪声的中心拉伸 0.9999；圆柱 0.609 且两侧斜率 1.36（中心 ×2.2）；LUT 每行严格单调 |
| 弧长扭曲视觉 | `test/warp_lut.py`（Python 参照实现，出对照图） | 白墙 1.000（不扭）/ 瓶身 0.672 / 面颊 0.791 |
| 双向弧长 LUT（深度 B） | `test/warp_lut.py` 升级 2D（u′+v′）+ `Warp2DTest` | 瓶身 u 中心 0.672 / 侧 1.350、v 恒等 dev 0.0002；面颊 u 中心 0.791、v 0.993；白墙 u 1.000（真实深度图 v 0.962，非严格共面）；合成平面恒等由 `Warp2DTest` 保证；归一化/gain/maxSlope 与 1D `Warp.lut()` 同源 |
| 2D 归一化口径复核 | `test/warp2d_norm_check.py`（同数学只切 span：raw vs 残差自身） | 合成平面：raw maxdev u 3.6e-5 / v 1.2e-5（恒等），res 8.5e-2 / 5.8e-2（假弯，契约 FAIL）；噪声平面 raw 0.0000 / res 0.0889；常数深度+1e-6 噪声 raw 判平面→null / res 仍扭出 maxdev 0.1035；真实 bottle/face 用 res 会被动把中心拉伸从 0.672→0.581、0.791→0.729（gain 标定漂移） |
| 人脸真 3D 曲面 LUT（A 方案） | `test/surface_lut.py`（numpy 镜像）↔ `FaceSurfaceGoldenTest` | 65×33 网格 LUT 与 Kotlin 逐格相等（maxDiff **0.0**，coverage 0.656876 vs 0.6569）；u′ 中心 0.591 / 两侧 1.27、v′ 0.69..1.36；occ min 0.755（无背面）；接触阴影带宽 max 16.7px、强度 max 0.685；`FaceSurfaceTest` 平面恒等/横向柱面/唇带/旋转框 |
| 网格 LUT ↔ 全分辨率 3D 原型 | `test/face_warp3d.py` ③ vs `test/surface_lut.py` ②（同框 257×131，1×） | MAE **9.60/255**（边缘/双线性差异），字形与唇下暗带观感一致（`test/surface_lut_face.png`） |
| 编译 | GitHub Actions macOS runner | 通过，`default.metallib` 已入包 |
| Android 曲面贴合接入（Phase 2） | `decal_test` 模拟器 face.png MAX（probe_corners 134,406,554,406,554,616,134,616 + `probe_dump_warp`） | `warp src=face grid=65x33 faceCov=0.732 uMid=0.601 time=24~77ms`；运行时 LUT 与 Python 镜像逐格对拍 u 4.3e-5 / v 9.3e-5 / occ 4.1e-3（夹具 5 位小数）/ sh 7.3e-4（`test/verify_phase2_lut.py`）；shader 全链路期望渲染 vs 导出 jpg：decal-only MAE 4.76/255、p50 2.4（`test/phase2_render_check.py`，`test/android_probe/phase2/`）；瓶身无人脸回退 `src=depth2d grid=33x16 uMid=0.566`、v 恒等 dev 2.6e-4；建筑折角 `warp identity (fold mode)` 2×2 恒等 LUT 正常；shader 槽 4 改 RGBA32F + `uWarpSize`：B 通道乘 alpha、A 通道乘贴花亮度（唇下接触阴影） |
| 人脸披挂式升级（1+B，离线） | `test/surface_lut.py` ↔ `FaceSurfaceGoldenTest` / `FaceSurfaceMountTest` / `FaceSurfaceTest` | 主因：唇缘逐三角 z 尖刺 + u 逐行各自归一化 → 相邻行横向比例差 2.5×（只加密网格无效）；现 σ=clamp(0.11×脸高,8,48)=39.2px 高斯平滑前景 z 后再积分弧长，目标 ~2px/格自适应网格（MAX 框 127×64、整脸 126×193），脸轮廓两侧/上方裁掉（occ=0）、下颌以下接深度图（前景门控 `fg=clamp((d−0.35·med)/(0.20·med))`、逐列接缝锚定 `zFaceJaw + 0.5·b·(d−dJaw)`，b=−52.8px/深度）+ 下颌阴影带 clamp(0.10×脸高,6,40)=35.6px、强度 0.65×(1−t)^1.5；golden maxDiff 2.66e-5、coverage 0.661294；45/45 通过（新增：上方/两侧裁掉、下颌底部保留、深度背景裁掉、下颌阴影向下单调衰减、自适应网格随框缩放） |
| Android 人脸披挂式（真实导出） | 模拟器 face.png 整脸棋盘格贴花（`decal_checker.png`，probe_corners 5,0,652,0,652,960,5,960 + `probe_dump_warp` + `probe_save`） | `warp src=face grid=126x193 faces=1 faceCov=0.405 uMid=0.551 box=(0.5,0.5,0.2892,0.3000,0.0) time=38ms`；运行时 LUT 对拍（`verify_phase2_lut.py --hu 0.30 --aspect 1.5390625` 按 App 同公式精确算 half）：u 7.2e-6 / v 5.9e-6 / occ 5.5e-3 / sh 1.7e-3 **PASS**；shader 全链路 vs 导出 `face_full_app.jpg`（`phase2_render_check.py --decal decal_checker.png --box … --crop 0,0,658,980`）：decal-only MAE 4.63/255、p50 2.0、p90 11.8（n=159923）；目视 `face_full_app.jpg`：额头/两颊/耳侧按脸轮廓裁掉、唇部字形平滑无锯齿、下颌阴影与下颌以下棋盘格随深度落到脖子（并继续覆盖到前景的毛衣至贴花框底）；MAX 框回归 `face_phase4.jpg` decal-only MAE 4.56/255、p50 2.4 |
| 人脸披挂式 Phase 4b（轮廓 AA + 阴影超采样 + 下颌按衣服区分） | `test/surface_lut.py`（`build_grid(..., photo)`）↔ `FaceSurfaceGoldenTest`/`FaceSurfaceMountTest` | 轮廓：三角网边界边（36 条）有向距离 → `faceA=clamp(0.5+sdf_px,0,1)`，`occ=faceA×朝向`；下颌阴影只沿「下颌线 y ≥ yMax−0.12×脸高」的列投（35.6px 带）；接触阴影每格 3×3 子采样；下颌以下按照片 YCbCr 肤色（warm>4 & Cr>126 & Cb<133）+ 颌线下 0.22×脸高 内暗影桥接（Y<0.22 & warm>−3）+ 4×4 子采样/3×3 均值 + 4 连通泛洪（与下颌连通）→ 衣领处裁掉，边缘格按皮肤比例 AA；golden 127×64，Kotlin maxDiff **5.96e-8**、cov 0.661294；`FaceSurfaceMountTest` 新增「下颌皮肤保留/蓝衣裁掉」；shared jvmTest 45/45 |
| Android 人脸披挂式 Phase 4b（真实导出） | 模拟器整脸棋盘格（corners 5,0,652,0,652,960,5,960）+ MAX 框回归 + bottle/building 回归 | `warp src=face grid=126x193 faceCov=0.405 uMid=0.573 box=(0.5,0.5,0.2892,0.3000,0.0) time=110ms`；LUT 对拍：u 7.3e-6 / v 7.0e-6 / occ 3.96e-3 / sh 非边界格 1.36e-3（96 个阴影 t≈0/1 边界格为 1/9 采样跨语言浮点翻面，差 0.65/9 整数倍，单独列出）**PASS**；渲染 decal-only MAE 4.60/255、p50 2.0、p90 12.0（n=125590）；目视 `face_full_app.jpg`：轮廓无像素台阶、嘴部阴影柔化、颈部贴花止于深色内搭/衣领（蓝衬衫与灰毛衣不再被盖）；MAX 框：`grid=127x43 faceCov=0.736 time=32ms`，LUT PASS（u 9.8e-5 / v 1.1e-5 / occ 5.9e-3 / sh 非边界 8.9e-4），渲染 MAE 4.49/255（p50 2.3）；bottle.png `src=depth2d 33x16 uMid=0.566`、building.png `warp identity (fold mode)` 不变 |
| **Android 人脸披挂式 Phase 4c（性能 + 轮廓样条）** | 同 Phase 4b 整脸 + MAX 框 + bottle/building 回归 | 整脸 `warp src=face grid=126x193 faceCov=0.405 uMid=0.573 time=57ms`（改前 110ms）；LUT 对拍 u 7.33e-6 / v 6.97e-6 / occ 4.05e-3 / sh 非边界 1.36e-3（96 边界格照旧单独列出）**PASS**；渲染 decal-only MAE 4.59/255、p50 2.0、p90 11.9（n=125871）；目视 `face_full_app.jpg`：脸颊/下颌角轮廓由多边形折线变圆滑曲线、无台阶、嘴部阴影柔和、颈部贴花止于衣领；MAX 框 `grid=127x43 faceCov=0.736 time=18ms`，LUT PASS（u 9.8e-5 / v 1.1e-5 / occ 5.9e-3 / sh 非边界 8.9e-4），渲染 MAE 4.49/255；bottle `depth2d 33x16 uMid=0.566`、building `warp identity (fold mode)` 不变 |
| **Android 人脸披挂式 Phase 4d（暖色衣物）** | 暖色样片 `test/warm_shirt.jpg`（984×1368，黄衬衫；probe_corners 30,24,770,24,770,770,30,770 + `decal_checker.png` + `probe_dump_warp` + `probe_save`） | 判据改为「基础 YCbCr + 脸部参考限幅」：脸内覆盖格中心皮肤像素中位色度 wRef≈29 / cRef≈115 → warm ≤ 44、Cb ≥ 103；黄衬衫（warm 51..75 / Cb 81..97）被挡。模拟器 `warp src=face grid=126x193 faceCov=0.312 uMid=0.596 box=(0.5,0.5,0.1965,0.3000,0.0) time=52ms`；导出目视 `warm_app.jpg`：棋盘只盖脸+颈+衣领上缘，黄衬衫完全未盖；App LUT 统计：衣服区 occ>0.5 = 1/699 格、V 领内胸口皮肤 occ>0.5 = 1881/1924（97.6%）；Python 离线对照（同图同框）：旧判据衣服误盖 38.6% → 新判据 0.1%，胸口皮肤 97.2%；`face.png` golden 不变（md5 相同，46/46 通过，含新单测 `warmYellowClothesAreClipped`） |
| **Android 人脸披挂式 Phase 4e（米色/浅色衣物）** | 三张样片 `test/beige1..3.jpg`（米白条纹短袖侧脸 / 米色长袖 / 米白针织衬衫；`--ef probe_hu 0.46` + 各自 `probe_corners` + `decal_checker.png` + `probe_dump_warp` + `probe_save`） | 加「BFS 边界阻断」：相邻格中心 `|ΔY|>0.10` 或 `Δ(Cb,Cr)>5` 不连通（米色衣与皮肤色度接近，靠边界亮/色跃变分开）。离线同图旧→新：衣服区覆盖 c1 28%→0、c2 45%→0、c3 44%→0，皮肤覆盖 94~97%；模拟器均走 face：c1 `grid=114x175 faceCov=0.309 time=48ms`、c2 `126x193 0.354 55ms`、c3 `126x193 0.334 61ms`（`box=(0.5,0.5,0.374,0.4600,0.0)`）；导出目视 `c1..3_app.jpg`：棋盘只盖脸+颈（c3 含领口 V 内胸口皮肤），三张米色衣均未盖；`face.png` golden md5 不变，shared 47/47（新单测 `beigeClothesAreClippedByEdge`）；新增探针 `--ef probe_hu` 设置贴花尺寸 |
| Android 共享数学 | `./gradlew :shared:jvmTest`（commonTest + jvmTest 共 79 条） | 79/79 通过，与 Swift / Python 版同口径 |
| Android 自动折角（几何对账） | `shared/FoldBuildingTest` ↔ `test/fold_proto/golden_fold.py`（建筑真图 Q1 深度） | u0 0.5658 vs 0.565931；uvL (0.3405,0.6354) vs (0.340482,0.635294)；uvR (0.7004,0.5850) vs (0.700388,0.585144)；折线上左右 uv 差 <1e-6 |
| Android 自动折角（真实导出） | 模拟器 building.png + `--es probe_corners "630,270,795,290,805,395,640,390"`；bottle.png 回归 | `fold detect ok accepted=true`、`uploadFold data=1.000,...,u0=0.566`；导出 `test/android_probe/export_fold_plane_Q1.jpg`：MAX 在转角处明显折弯、跨折痕连续；bottle.png 拒绝（accepted=false，warp slope 0.567 同改前） |
| Android 拖框（角点）交互 | building.png Q1 折角 + `input motionevent` DOWN/MOVE/UP 真拖右上手柄；bottle.png 回归 | 修前两处：① 首图后控制条出现 stage 2209→1734，`onSurfaceChanged` 只更新 GL 侧，overlay 仍按 2209 绘制 → 手柄偏移 237px、点可见手柄实际抓到别的角，框和贴花骤变（`OverlayView.onSizeChanged` 取自身尺寸后手柄回到 (694,929)/(876,952)/(887,1067)/(705,1062)，`fix1_before_c.png`）；② 拖角点清 `fold` 退回单应平面、松手再异步重检 → 贴花拉平再折回（`fix1_drag_release_c.png` vs `fix1_drag_after_c.png`）；现拖动中沿用上次折线+两平面 `FoldGeom.split` 同步重算（u0 0.566→0.533→0.508 连续上传、无 warp lut active），`fix2_grid.png` 四态贴花连续折弯不跳；bottle 回归 accepted=false、slope 0.567 不变 |
| Android 贴花框 / 命中（去虚线框） | 模拟器 building.png Q1 折角 + bottle.png 真拖贴花 | 去掉白色虚线贴花框：贴花随折角弯曲时四角直线框跟不上（`OverlayView` 不再画，`DecalState.decalQuadImage` / iOS `decalQuadScreen`、`decalQuadImage`、`pointInPoly` 一并删除）。「贴花」模式拖贴花改在 uv 空间判定（`fold.imageToUv` / `hInv.map` → 按 center/halfW/halfH/rot 转回局部判 ±1），命中区域跟着折弯后的画面走（旧四角多边形会漏掉折线附近凸起的部分）；截屏 `test/android_probe/final_nodash_c.png` 只剩青框+4 手柄、折 MAX 正常；bottle.png 真拖贴花中心 (518,996)→(619,1023) 跟手（`nodash_bottle_before/after.png`）；同步改 iOS `ContentView.swift`/`Editor.swift`（需 CI 编译） |
| Android 贴花/角点命中优先级（修选框严重偏移） | 模拟器 building.png Q1 小框（屏幕约 193×138px）+ 折角；bottle.png 回归 | 旧逻辑角点判定在前、半径 44dp≈121px，小框整块贴花都落在角点半径内 → 想拖贴花却抓到最近角点，手一落角就跳到手指下，区域选框被拽偏几十~上百像素（`off_guess_cmp.png`）。现：①「贴花」模式先在 uv 空间判贴花（命中即拖贴花，手柄在贴花外仍可拖）；②角点半径 44dp→24dp（可见手柄 r=12dp，48dp 触控目标）。实测同一点拖贴花：框不动，贴花中心 (793,1027)→(815,1018) 跟手；再拖右上手柄：角点跟到手指 (930,970)、u0 0.566→0.513 贴花连续折弯（`f1_three.png`、`r24_cmp.png`）；iOS `Editor.touchStart` 同步（需 CI 编译） |
| Android 渲染链路 | `decal_test` 模拟器（android-35 x86_64，swiftshader）真机探针 + 导出像素采样 | 底图左红右蓝、顶白条、贴花融合与透明洞全部正确 |
| Android 深度推理 | 同一模拟器（CPU 4 线程，LiteRT 1.4.2） | 模型加载 27.7MB 入 `filesDir`；bottle.png 推理 **2464ms**（模拟器软件 CPU），输出 686×518，值域 0.254..7.282 |
| Android 深度预览 | 点「深度」chip（真实 adb 触摸；`--ez probe_depth true` 同效） | 瓶亮/桌渐变/背景暗；再点一次退回正常照片 + 贴花 |
| Android 弧长扭曲 | 实测日志 `warp lut active, mid-row slope=…` | 瓶身 0.567（压缩）、纯色探针 0.990（≈恒等）、无深度时恒等 |
| Android 贴花采样（mipmap + LOD bias） | 模拟器 building.png 折角导出 + bottle.png 回归；日志 `uploadDecal 1024x340 mipmap=on aniso=… err=0` | 1024×340 贴花缩到 ~175px 框：无 mipmap 时字形呈虚线锯齿，加三线性 mipmap 后边缘平滑连续（模拟器 SwiftShader 无各向异性 aniso=1.0，真机支持则 8×）；纯三线性在缩 6~9 倍时发软，采样加负 bias −1.2（`texture(uDecal, uv, -1.2)` / Metal `bias(-1.2)`）拉回清晰度：边缘梯度 p99.9 71→82（导出 building）、75→85（bottle），无锯齿回潮；对比 `test/android_probe/mipmap_before_after.png`、`bias_cmp_3panel.png`、`bottle_bias_cmp_4x.png`；bottle 判折拒绝、warp slope 0.567 不变 |
| Android 遮挡（shader 路径） | `--ez probe_occl true` 合成 mask（左半黑/右半白）+ 导出像素采样 | 贴花橙色像素左半 **0** 个（未开 30110），边界正好落在中线，右半保留 |
| Android 遮挡（真模型） | `--ez probe_occl_on true`（MediaPipe DeepLab-V3，512 长边） | face.png fgPct 67.4% → 脸部贴花完全挡住，只露两侧背景上的端头；bottle.png fgPct 18.9% → 瓶身当 'bottle' 前景挡住（见边界） |
| Android 自动判断链（折角优先 → 单平面） | `FoldBuildingTest.autoFoldFindsCubeCrease` + 模拟器 building/bottle/wall_crop/face 整图探针（不给角点） | 载图自动贴合先判折角、无折角再判单平面：`FoldDetect.auto` 4×3 粗网格（tile 0.42×0.52、stride 3、200 次 RANSAC）找候选折痕 → 粗指标/纵向/折线有效深度预筛 → 按边缘强度排序 → 以折痕中点居中 0.30W×0.32H 框走七项门禁 → 折痕 5 点深度有效（排除外推到天空的假折线）。building.png 自动选中白立方体竖棱：`auto fold ok | cov2=0.56 ratio=0.95 lenf=0.58 pmin=0.32 cont=0.031 pur=0.98 score=30.8`，quad (587.9,223.7)-(881.9,434.3)、折线 (692.8,223.7)-(758.1,434.3)，提示「已按画面折角自动贴合」，截屏 `test/android_probe/autofold_final_final.png` 里 MAX 跨竖棱连续折弯；bottle / face 折角拒绝（bottle 1.3s，face auto no candidates），bottle/face 平面拒绝行为不变（warp slope 0.567 / 0.571）。**视觉折角（台阶式凸出体，wall_crop）**：白墙相对玻璃幕墙凸出，但深度模型把两面抹成近似同一平面（二面角仅 ~5°），深度双平面天生认不出 → `auto()` 在深度链拒绝后进 `visualAuto`：① `edgeRuns` 强竖边候选（`|gx|>1.3|gy|` 列能量全图均值 ≥9.0、平滑列最长持续段 ≥0.18 图高、间距 5% 宽去重）→ x=332.5（玻璃竖框，右侧无收敛线族→拒）、x=209.5（白墙左竖边 ✓）；② `snap` 吸附成 (213.6,173.1)-(205.4,265.9)（与白墙边界线 x=−0.0927y+228.71 一致）；③ 框内折线两侧各拟合深度平面 cov 0.48/0.45（门槛 ≥0.25）；④ 折线两侧各向图像扩展用竖缝族+横缝族两组线求消失点：右侧 V(338.3,−974.5 rms0.99 4/5)+H(1730.8,273.8 rms0.57 3/5) → 图像法线 tilt 17.0°，左侧无完整线族（L 用深度法线）；⑤ 二面角 15.2°（10°~75°）→ `FoldGeom.split(…, vp=FoldVp)` 整流双单应（折线改走「吸附线中点→竖向消失点」的像点、右侧 v 的分子 e 过横向消失点、左侧深度法线掰到 ⟂qv、两平面钉同一三维锚点）→ 折线上左右 uv 重合、u0=0.50；模拟器 wall_crop 整图探针：`auto fold ok visual ok(x=209.5) | edge=10.7 dih=15.2 cov=0.48/0.45 lenf=0.65 | L depth | R img … tilt=17.0`、`uploadFold … u0=0.500`、提示「已按画面折角自动贴合」，截屏 `test/android_probe/wallfold_final.png` / 放大 `wallfold_zoom.png`：MA 随玻璃幕墙斜线（~8°）、X 随白墙砖缝（~2°）折弯且跨缝连续（Auto 972ms 模拟器 debug）；回归 `FoldBuildingTest.autoFoldFindsStepWallEdge`（wall_crop 命中 + 折线贴合白墙边 + FoldGeom 非空 + u0/缝合/往返 + face 不误判）。模拟器 debug 包 building 自动折角 1.5s（粗搜 0.58s + 2 次门禁，真机未测）。RANSAC 打分改 ≤4096 伪随机抽样 + 紧凑数组（同口径，调试包 ART 下快数倍） |
| Android 自动透视贴合（PlaneFit） | `./gradlew :shared:jvmTest`（PlaneFitTest 6 条）+ 模拟器 wall_crop/bottle/building 真实深度 dump 与探针 | wall_crop 现由视觉折角先行命中，PlaneFit 只在无折角时用；判据：内点覆盖 cov≥0.45、中心窗口中心In≥0.45 且中心像素残差 ≤ max(3%跨度, 10%平面深度)、残差 rms≤0.05、倾角 2°~60°、画面四角无地平线，且必须有折角（折角优先）。wall_crop（360×290 玻璃幕墙斜拍）`auto plane ok tilt=27.3 cov=0.49 centerIn=0.51 rms=0.015` → quad=[(68.5,75),(302.4,88.2),(349.2,237.8),(56.6,266)] 贴花按透视梯形贴合；bottle 中心是瓶身前景 → `reject center-off-plane (centerIn=0.00 cRes=4.07 vs cTol=0.127)`、building 多平面 → `reject too-oblique (69.6°)`，均退回整图框不误贴；RANSAC 迭代在 ≤16k 抽样点上算（真机 ~几十 ms），内点/重拟合仍用全量 |
| Android 检查更新（临时局域网更新服务） | 模拟器 2→3→5→6 全链路（`probe_update` 探针）+ 日志/截图 | `publish_update.py` 发布 build 2 装进模拟器；再发布 build 3 后 App 内「检查更新」：`update latest=3 current=2` → 弹窗「发现新版本 v1.0 · build 3」（当前版本 / 102.6 MB / 更新说明 / 服务器）→「立即下载」8~9s 下完 107617249B、sha256 校验通过 → 系统安装器「Do you want to update this app?」点 Update → `versionCode=3`（`update_dialog.png` / `update_installer.png` / `update_after.png`）；升级后空态显示 `v1.0 (build 3) · 检查更新`（`update_home.png`），再点弹「已是最新版本」（`update_latest.png`）；清数据后用默认局域网地址 `http://192.168.31.82:8765/` 也通；载图后底部第 3 行 5 个 chip（照片/拍/贴图/重置/更新）不挤，点「更新」同链路（`update_chip.png` / `update_chip_dialog.png`）；无「安装未知应用」权限（appops ignore）：下载完跳系统授权页（`update4_settings.png`），授权返回回调 `update install permission result can=true apk=update.apk` → 自动拉起安装器 → `versionCode=6`。服务器 HTTP/1.0 时 Android `HttpURLConnection` 末尾偶发少收几字节报 `unexpected end of stream`，改 HTTP/1.1 后稳定；真机未测。 |
| Android 贴图去黑（手动） | 模拟器 wall_crop + 黑底苹果贴图 `apple_black.jpg`（`v7_init.png` → `v7_noblack.png`） | 底栏「去黑」chip：**用户手动点**才处理，默认原样显示上传贴图；四边 ≥85% 近黑（max≤40、低饱和且原图不透明）才从边缘泛洪把与边界连通的近黑像素 alpha 置 0（主体内部暗部不挖），再点恢复原图；已透明 PNG / 非均匀背景不处理并提示。着色器只用 dt.a 合成，预乘不变 |
| Android 图层混合模式（PS 27 种） | `./gradlew :shared:jvmTest`（BlendModesTest）+ 模拟器 wall_crop 切「正片叠底」「颜色」`v7_blend_multiply.png` / `v7_blend_color.png` + 日志 `blend mode=…` | `shared BlendModes` 27 项与 PS 默认列表同序（正常/溶解/变暗/正片叠底/颜色加深/线性加深/深色/变亮/滤色/颜色减淡/线性减淡/浅色/叠加/柔光/强光/亮光/线性光/点光/实色混合/差值/排除/减去/划分/色相/饱和度/颜色/明度）；`decal.frag uBlend` 与 iOS `Shaders.metal u.blend` 逐行同公式（W3C/PS 分离式 + 色相/饱和度/颜色/明度非分离式 setLum/setSat）；底栏「混合」chip 弹单选列表，选中 toast 提示并高亮；0 正常 = 旧版逐像素一致（表面融合/接触阴影/弧长/折角全保留，只是最后一步换成混合）；1 溶解按屏幕像素哈希做随机阈值；iOS Editor/ContentView 同步（Picker + Uniforms.blend，CI 编译） |
| Android 载图进度条 | 模拟器探针截图 `test/android_probe/progwall_*.png`（2s 间隔抓） | 相册/拍照/换贴图统一：全屏半透明遮罩 + 居中卡片（文案 + 百分比 + 水平进度条）。阶段：读取照片 5% → 分析光照 15% → 识别前景 30% → 估算深度 55% → 匹配画面透视 82% → 准备画布 96%；换贴图 20% → 70%；结束/失败清零；导出保存不显示。遮罩挡点击并压暗底下的空态文案（`progwall_5.png` 82% 截图；换贴图后自定义 MAX 贴图按透视贴合） |
| Android 文字贴花（文字 / 填充 / 渐变 / 描边 / 描边渐变） | 模拟器 wall_crop：探针 `--ez probe_text true`（渐变填充+渐变描边 `v8_text_gradient.png`）；`v8_text_dialog.png` 对话框 / `v8_color_dialog.png` 色板 / `v8_text_solid_zoom.png`（单色填充+渐变描边）/ `v8_ime_resize.png`（键盘弹出时对话框收缩、应用按钮可见）；日志 `text decal 544x362 / 528x346 / 860x346 …` | 底栏 row4 新增「文字」chip（高亮=当前贴花是文字生成）：打开对话框，实时预览 + 输入文字（可换行，≤120 字）+ 字号 40~200 / 粗体 + 填充（单色 / 渐变 + 颜色 1/2 + 0~360° 角度）+ 描边（无 / 单色 / 渐变 + 宽度 0~20 + 颜色 1/2 + 角度）；颜色选择器 = 32 色色板 + `#RRGGBB` 输入框。「应用」把透明底文字位图（2× 超采样、自动换行/缩字号）作为贴花纹理，回填 `decalAspect` 后复用透视/折角/光照/接触阴影/27 种混合/保存全链路（模拟器内改文字为 SALE、切单色填充+渐变描边后应用成功）。iOS 新增 `Decal/TextDecal.swift`（CoreGraphics mask 上色：单色/渐变填充、描边、描边渐变同公式）+ ContentView 文字编辑 sheet，CI 编译（真机未测） |

Android 模拟器实测读数（Windows 本机，`decal_test` AVD）：depth infer 2.46~3.4s、遮挡 infer 1.46~1.7s
（软件 CPU，真机应低一个量级）；导出 JPEG 在相册 `Pictures/Decal/`。

**未验证**：Android 已用模拟器（x86_64 软件 CPU）跑通全链路，但尚未在真实手机上实测；
iOS 端只在 CI 编译并跑模拟器 UI smoke 测试，新链路未真机验证。

## 已知边界（设计边界，不是 bug）

| 边界 | 说明 |
|---|---|
| **Android 人脸披挂式 Phase 4f（皮肤边界 AA + 小洞回填 + 暖度下限 + 网格吸附）** | 整脸棋盘格（corners 5,0,652,0,652,960,5,960，`--ef probe_hu 0.30`）+ 三样片 c1..c3（`--ef probe_hu 0.46`，各自 corners）回归 | ①小洞回填：`~comp ∩ below` 的 4 连通块若邻接 comp 且 ≤12 格并入 comp（实测 c1 1 / c2 7+1 / c3 8 格）；②皮肤边界 AA：`skin_cov` = comp 2×2 邻域均值（格级 0.25 步进）→ `belowA = skin_cov × fg`；③暖度下限 `skinWarmDrop=22`：`warm ≥ wRef−22` 挡住 c3 米色衬衫在真实探针框下经暗部颈部续上的泄漏（leak 0%）；④`snapCoord`：网格坐标距整数 <1e-6 取整（整脸均匀网格每行 y 落整数 ±1e-13，floor 方向随语言/CPU 翻行）→ 修复整脸对拍 FAIL。整脸对拍 `verify_phase2_lut.py --hu 0.30 --aspect 1.5390625`：u 7.27e-6 / v 6.91e-6 / occ 4.04e-3 / sh 非边界 1.36e-3（96 边界格 0.144 单独列出）**PASS**；渲染对拍 `decal-only MAE 4.56/255 p50 2.0 p90 11.8 (n=122211)`；三样片 `c1 grid=114x175 cov=.309 / c2 126x193 .354 / c3 126x193 .334`，App LUT 统计 c3 leak(480..560,470..540)=0.0% / neck 98.3% / face 99.9%、c2 neck 99.4%；`face.png` golden md5 不变，shared **49/49**（新单测 `collarSkinEdgeIsAntiAliased`、`smallHoleInNeckSkinIsFilled`）；导出图 `c1..3_app.jpg` 与改前逐字节相同（吸附未改这 3 框输出） |
| **Android 人脸披挂式 Phase 5b（五官：眉/眼/鼻/唇凸包掩码细节 z 弧长 ×1.7 增益 + 五官阴影）** | 整脸棋盘格（corners 5,0,652,0,652,960,5,960，`--ef probe_hu 0.30`）+ 三样片 c1..c3（`--ef probe_hu 0.46`）+ 回归 | ①五官掩码：`FEATURE_GROUPS`（双眼 16/眉 10/唇 20/鼻 36 点）各取二维凸包（单调链，图像 px），网格点落入任一凸包=1 → 高斯羽化 σ=0.03×脸高（≈10.7px）×1.15 裁剪到 0..1；②细节 z：`zDet`=zfill 以同 σ 轻平滑；弧长斜率 = 全局 σ=39px 平滑 `zs` 与 `zDet` 的斜率按掩码 `w` 混合、细节偏差 ×`FEAT_DEPTH_GAIN=1.7` 后再 clamp 到 ±slopeMax（3.0；旧 2.0 在增益后大量截顶）（平面/柔性弧面行为不变；避免掩码梯度引入假斜率）；③五官阴影（叠加到接触阴影通道）：竖直投影——本格上方 ≤0.10×脸高（夹 6~40px）内有更近表面 `z0 - zup - 0.28·j·cell` 的最大值 / 18px × 0.34 → 眉投眼窝、鼻底、下唇下；凹陷 AO——`max(0, zDet - zs)×0.025`（上限 0.35）×掩码 → 眼窝；两者与唇/下颌阴影按 `sh + ex·(1-sh)` 叠加。整脸对拍 `verify_phase2_lut.py --hu 0.30 --aspect 1.5390625`：u 7.27e-6 / v 8.08e-6 / occ 4.04e-3 / sh 非边界 1.19e-3（96 边界格 0.102 单独列出）**PASS**；渲染 `decal-only MAE 4.54/255 p50 2.0 p90 11.5 (n=122211)`（Phase 5 4.41）；App 整脸 `warp src=face grid=126x193 faceCov=0.405 uMid=0.569 time=94~120ms`（Phase 5 ~80ms）；三样片 c1 `114x175 .309 110ms` / c2 `126x193 .354 119ms` / c3 `126x193 .334 126ms`，c3 leak 0.0% / neck 98.3% / face 99.9%、c2 neck 99.4%；`face.png` golden 重写（md5 `0f9cb55c` → 五官 u/v/sh 后 Phase 5 → 增益 1.7/slope 3.0 后 `e76b99cb`），Kotlin maxDiff 1.79e-7；shared **50/50**（新单测 `facialFeaturesGetReliefWarpAndShadow`：鼻梁行 u 斜率偏离 >0.3、眼窝/鼻底投影 >0.2/0.25、鼻梁顶 <0.05、平面 z 对照 u 恒等且无投影）；目视 `face_full_app.jpg` 与三样片：鼻子/眼窝/嘴唇随五官起伏，眉下/鼻底/唇下阴影与脸部一致 |
| **Android 人脸披挂式 Phase 5c（大侧脸五官加深衰减 + 细节斜率阻尼）** | c1 3/4 侧脸（yaw 0.90）五官区棋盘格成褶皱 + 整脸/三样片回归 | 根因：Phase 5/5b 细节斜率按图像 x 直接叠加 `×1.7`；3/4 脸被透视压缩（MediaPipe 3D 点 x 向压到 1/3~1/5，基准坡度 |scG| p90≈1.0、max 3.84），细节斜率被顶到 10.9 并满贴 `slopeMax=3` → u 在压缩带饱和、棋盘成褶皱（人脸本身有识别到：`faceCov=0.309 yaw=[0.90] kept=1`）｜①细节斜率按基准坡度平方衰减：`sc = scG + wf·(scD-scG)·featEff/(1+scG²)`（垂直同式 `srG`）；②`FEAT_YAW_LO=0.25 / FEAT_YAW_HI=0.80`：偏航比 `|(x454+x234-2x1)/(x454-x234)|` 线性关闭加深（`featEff = 1+(1.7-1)·fade`；c1 yaw 0.90→fade 0，c2 0.04 / c3 -0.01 / face -0.07→fade 1，正面仍全量 ×1.7）｜c1 uMid 0.730→0.721，棋盘在脸颊均匀、仅远侧轮廓适度压缩（对比图 `output/phase5c/`，由 `test/surface_compare.py` 按 `decal.frag` 同 UV 映射出图；旧诊断脚本把 LUT 铺满四角框会假造远侧碎块）；整脸 `verify_phase2_lut.py` PASS（u 7.45e-6 / v 7.93e-6 / occ 4.04e-3 / sh 非边界 1.19e-3，96 边界格 0.102 单列）；渲染 `decal-only MAE 4.53/255 p50 2.0 p90 11.5`（5b 4.54）；三样片镜像↔App u max ≤1.7e-4；`face.png` golden 重写 md5 `942e086f`（maxDiff 1.79e-7）；shared **50/50**；App 整脸 `time=111~139ms`，c1 97ms / c2 110ms / c3 143ms |
| **纵向弧长已双向；人脸真 3D 仅 Android** | 深度路径双向（u′/v′，Android + iOS，`Warp.lut2D`）；人脸 478 点真 3D 披挂式仅 Android（需 MediaPipe Tasks Vision + 深度图 + 照片 RGBA 作下颌以下肤色判据），iOS 无人脸路径、只在深度 2D 上卷；`Warp.swift` 单测由 CI 的 `WarpCheck` 跑，真机/模拟器尚未实测 iOS 新链路 |
| **人脸披挂式的边界** | z 全局平滑 σ=11% 脸高（MAX 框≈39px）只保留额头/脸颊/嘴唇/下巴的整体弧度；五官（眉/眼/鼻/唇）凸包掩码（羽化 σ=0.03×脸高≈10.7px）内改用同 σ 轻平滑的细节 z 混合弧长斜率（细节斜率偏差 ×1.7 增益 + slopeMax 3.0、再按 (1+基准坡度²) 衰减；偏航比 0.25→0.80 线性关闭 ×1.7 加成，大侧脸不加成；鼻梁/眼窝/嘴唇起伏可见；增益只放大五官内与全局平滑的偏差，五官外仍走全局平滑；v 归一化会让五官下方（颈部/胸口）压缩变密），但五官形状来自 MediaPipe 478 点的粗 z（有效尺度≈10px 以上），更细的鼻翼沟/唇纹不做；五官阴影 = 竖直投影（光从上方：眉→眼窝、鼻底、下唇下；头明显倾斜的照片阴影方向会不贴）+ 凹陷 AO（眼窝），强度上限 0.34；掩码外的脸颊/额头仍走全局平滑；脸轮廓由 478 点网格三角网边界（36 条边/顶点）先 Catmull-Rom 闭合样条平滑（每 2.5px 采样、过原顶点不收缩）再算有向距离（带内 6px 射线法判内外，带外沿用栅格）+ 0.5px 过渡，多边形折角已变圆滑；样条在拐角处可略超出原三角网 1~2px（z 由最近脸格延拓）；头发/耳朵不单独建 3D；接触阴影 3×3 子采样（边界格最多 1/9 步进），下颌阴影只沿下颌列范围投；下颌以下只保留「与下颌连通 ∩ 照片 YCbCr 暖肤色（颌下暗部在 0.22×脸高 内桥接）∩ 深度前景」，衣领/蓝衬衫/毛衣/深色内搭被裁掉、边缘按皮肤比例过渡；皮肤判据带脸部参考限幅（warm ≤ wRef+15、warm ≥ wRef−22、Cb ≥ cRef−12，挡高饱和黄/橙与低饱和米白）+ BFS 边界阻断（相邻格 |ΔY|>0.10 或 ΔCbCr>5 不连通，挡米色/米白/浅灰等与肤色同色度的衣物）+ ≤12 格皮肤内小洞回填 + 皮肤边界按 2×2 comp 均值格级 AA（0.25/0.5/0.75 步进，约 2px，非逐像素）；衣物与皮肤完全无亮度/色度跃变或渐变过渡的极端情况仍可能漏；>12 格的大缺口（如领口被强阴影切断）仍保留；纯无深度图/无照片时退回旧行为（下颌以下按前景；无照片=按全列垂到底）；贴花框底部仍是硬边；整脸框 126×193 在主线程同步算 ~94-120ms（模拟器；五官掩码+细节 z+投影阴影；Phase 5 ~80ms，Phase 4f ~57ms，原 110ms：SDF 改按图像桶局部更新、4×4 肤色子采样只算下颌行及以下；首调含 JIT 预热可达 ~200ms，拖框仍可能掉帧）；MAX 小框仍是最佳体验 |
| **强度和真实弧度有偏差** | `gain=0.7` 是按瓶身标的经验值。极粗的柱子（可见弧小于半圆）会略弱，极细的管子会略强 |
| **遮挡只认前景实例** | `VNGenerateForegroundInstanceMaskRequest` 能挡人/车/箱子；细小的前景物（管道、桌角）会漏，墙上的海报本身可能被判前景。默认关闭，可一键退回 |
| **Android 遮挡是语义分割（DeepLab-V3）** | MediaPipe 的 20 类 VOC 语义分割：人/车/猫狗/瓶子等认得出的类别算前景；认不出的不挡。**目标平面本身常是这些类**（比如瓶身 = bottle），开了遮挡贴花会被自己挡掉 → 默认关闭、可一键退回，贴瓶身时别开。整张图前景概率 <0.5 视为没分出来（返回空并提示）。mask 512 长边，边界比 iOS 的实例 mask 软 1~2px |
| **深度模型口径与 iOS 不同** | Android 用 LiteRT 版 `depth_anything_v2_small_wi8_afp32.tflite`（Apache-2.0，27.7MB，输入 686×518，输出相对深度实测 0.25~7.3 而非 0..1）；Warp 只看残差/跨度，不受量纲影响 |
| **自动折角只支持一条纵向折线** | 折线须穿过贴花框的上下两条边（横折/切角不折，按单平面处理）；两侧透视由深度平面决定（`f=0.8×宽` 是经验内参），两平面法线会朝吸附线「一致化」7~8° 以保证折痕处纹理不撕裂；折角模式下贴花不再画四角虚线框（折弯后四角直线框跟不上），拖动/命中按 uv 空间判定（整张 uv 矩形都在命中范围内）；整图自动模式只找 4×3 粗网格覆盖的竖向折痕，多折角时取边缘最强且通过门禁的一个，命中后默认框 0.30W×0.32H 居中在折痕中点；**视觉折角（深度二面角过小）**：深度双平面认不出的台阶式凸出体（白墙贴玻璃幕墙），改由「强竖边 + 一侧竖缝/横缝两组线消失点」求图像法线并走 `FoldGeom.split(…, vp=FoldVp)` 整流，要求两侧深度平面覆盖各 ≥0.25、恰一侧两组线各 ≥3 条收敛（rms<1.5px、VP 距中心 <25W）、单侧法线倾角 2°~65°、最终二面角 10°~75°；只认有直线网格的表面（幕墙/砖墙/瓷砖），无纹理或曲面（脸、瓶）不触发；另一侧法线会被掰到垂直于折线方向（偏差几度）；`FoldDetect` 目前只有 Kotlin（Android）版，iOS `Shaders.metal`/`Editor.swift` 尚未同步 |
| **自动透视贴合只认单主平面** | 多平面场景（建筑、街景）、中心被前景挡住（瓶子/人脸/灯柱）、曲面（圆柱/球面）都会拒绝并退回整图默认框（用户自己拖角）；只处理平面倾斜 2°~60°（正对画面不扭、掠射地平线进画面不贴）；`PlaneFit` 目前只有 Kotlin（Android）版，iOS 的自动框仍是 Vision `VNDetectRectanglesRequest` 找矩形（找不到就默认框），**iOS 尚无深度版自动透视**；Android 载图进度条 iOS 尚未同步（iOS 只有 busy `…`） |
| **街景地面自动贴合（GroundFit）** | Android 在 `FoldDetect.auto` 折角拒绝、`PlaneFit` 单平面拒绝后才走 `PlaneFit.detectGround`：只用下半部（y≥0.42H）深度 RANSAC 主平面（c1>0 朝下且水平消失线倾角≤20°、余差≤6%、覆盖≥35%、内点最大连通域≥6% 画面且触底 ≥82%、地平线离内点上沿 −0.06~+0.24 图高才认），把最大连通域轮廓四角当贴花框（无需平面 uv 矩形，允许地平线入画）；人像胸像这类「朝下倾斜但零深度线远在图外」的平面被 gap 门禁拒；只认朝下地面/桌面，不认墙、脸、瓶、建筑立面（`PlaneFitTest` 合成街景/人像 + `FoldBuildingTest.groundFitRejectsPortraitBottleAndFacade` 真素材；真实街景照片待用手机原图实测） |
| **图层混合模式** | 27 种按 PS 默认列表实现（公式取 W3C Compositing 与 PS 一致口径；溶解是屏幕像素随机阈值，不是矢量随机）；只做贴花↔照片之间的混合，不影响「表面融合」先算出的贴花受光色，也没有单独的「不透明度」滑杆（不透明度仍来自贴图 alpha × 平面边界）；iOS 仅同步了混合模式，去黑与 GroundFit 仍只有 Android 版（iOS 还是 Vision 矩形自动框） |
| **文字贴花** | 系统默认无衬线字体（粗体/常规二态；无字库选择、斜体、字距/行距/对齐控件）；填充与描边渐变都是双色线性渐变，整块文字共用一个外接框（不能每个字单独渐变）；描边是圆角连接的中心描边（填充盖住内侧，可见外描边 ≈ 设置宽度），无阴影/外发光/3D 斜角；文字替换当前贴花位图为单张纹理（改回图片点「贴图」重选）；「去黑」对文字不生效；Android 与 iOS 同公式实现，iOS 真机未验证 |
| **光照是低频的** | 贴花跟随 128px 光照场（对 4K 约 32px 粒度），能跟上软阴影/明暗过渡，但比这更细的硬边影（窗棂细线、树叶碎影）不会精确落到笔画上；128px 场仍可能带一点砖块/大色块级的低频明暗起伏（实测平均渗入 4.8/255、无锐边），不会透出砖缝锐线 |
| **参考白是整张照片的 90 分位** | 用亮度而非色度：高饱和深色表面（红墙、深蓝瓶身）自身亮度低，贴花会被整体压暗；均匀白墙/棚拍保持原色不变；只跟亮度不做色温/彩色光跟随 |
| **暗部有可见性下限** | `kk` 下限 0.45：深阴影里贴花最暗只压到 45% 亮度（不再继续变黑/消失），亮部封顶 1.2；极暗处会比纯乘法亮一些，是为可读性做的取舍 |
| **只处理漫反射** | 玻璃、金属这类高频反射表面，乘法算不出来 |
| **单张静态照片** | 不做实时相机 |
| **检查更新是局域网临时服务** | 仅 Android debug 包：更新服务器是开发电脑上的 `test/publish_update.py` / `test/update_server.py`（端口 8765，后台运行），手机与电脑必须同一 Wi-Fi 且电脑开机、服务在跑；不走外网/应用商店，没有灰度、差分包与回滚（每次整包 ~143MB，局域网 8~9s）；覆盖安装要求同包名同 debug 签名；iOS 无此功能（iOS 仍走 CI 出未签名 ipa） |

## 构建

### iOS（不需要 Mac）

GitHub Actions 用 macOS runner 编译，产出未签名 ipa：

```
push → Actions「iOS Build」→ Artifacts「Decal-unsigned-ipa」
```

本地真机安装用 Sideloadly + 免费 Apple ID（7 天有效）。iOS 17 必须先打开
「设置 → 隐私与安全性 → 开发者模式」并重启，否则装了会闪退。

### Android

```
push → Actions「Android Build」→ Artifacts「Decal-android-debug-apk」
```

跑 `:shared:jvmTest` → `:androidApp:assembleDebug` → 校验 APK 内含模型、着色器与 MediaPipe 原生库，不含 `decal.html`。
模型不入库（深度 27.7MB + DeepLab-V3 2.78MB），CI 用 `test/fetch_android_model.sh` 现下并缓存。

本地构建（Windows / macOS / Linux 均可，需 JDK 17+ 与 Android SDK）：

```bash
bash test/fetch_android_model.sh          # 首次：下模型（带 sha256 校验）
./gradlew :shared:jvmTest                 # 共享数学 79 条
./gradlew :androidApp:assembleDebug       # 产物 androidApp/build/outputs/apk/debug/androidApp-debug.apk
adb install -r androidApp/build/outputs/apk/debug/androidApp-debug.apk
```


### 检查更新（临时局域网更新服务）

App 空态页底部「v1.0 (build N) · 检查更新」和载图后底部面板的「更新」chip 都能检查更新：
拉 `<服务器>/update.json` → 对比 `BuildConfig.VERSION_CODE` → 有新版本弹窗（版本号 / 安装包大小 / 更新说明）→
「立即下载」显示 MB + 百分比进度（下载到 `cache/update.apk`，按 sha256 校验）→ 拉起系统安装器安装；
已是最新则弹「已是最新版本」。首次安装要允许「安装未知应用」，授权返回后自动继续装（不用重下 100MB）。
服务器地址默认在打包时写入（`dist/update_base.txt` → `BuildConfig.UPDATE_BASE_URL`），
也能在更新弹窗里点「服务器地址」改成任意 URL（存 SharedPreferences；缺 `http://` 会自动补全）。
直连失败时 App 会发 UDP 广播 `DECAL_DISCOVER_V1` 到 8765 端口找局域网里的更新服务（电脑换 Wi-Fi / IP 变了自动切到新地址并记住），
报错弹窗同时显示手机 IP、当前服务器地址与异常原因。

发布一次更新（自增版本号 → 打包 → 写 manifest → 确保服务在跑）：

```bash
python test/publish_update.py -m "这次改了什么"     # Windows / macOS，Python 3.8+
```

产物在 `dist/update/`（gitignore）：`update.json`（versionCode / versionName / apk / size / sha256 / notes）、
`decal-latest.apk`、`index.html`（浏览器直下页）、`server.log`；服务是 `test/update_server.py`
（`SimpleHTTPRequestHandler`，默认端口 8765，HTTP/1.1 + `Cache-Control: no-store`，
`publish_update.py` 会在后台拉起它，已在监听就复用）。版本号在根目录 `version.properties`（`VERSION_CODE` / `VERSION_NAME`）。
手机和电脑连同一 Wi-Fi：浏览器打开 `http://<电脑IP>:8765/` 装第一次，之后 App 里点「检查更新」即可。
连不上多半是 Windows 防火墙拦了 Python（弹窗点允许，或管理员执行
`netsh advfirewall firewall add rule name="decal update 8765" dir=in action=allow protocol=TCP localport=8765`）。
换 Wi-Fi / 电脑 IP 变了：App 直连失败会自动广播发现新地址（`update_server.py` 同端口 UDP 应答当前 IP 与最新 build），
也可在弹窗点「服务器地址」→「自动发现」或手填新地址；重跑发布脚本会把新默认地址写进 `dist/update_base.txt` 并打进新包。
服务日志 `server.log` 每行带访问方 IP（排查手机是否真的连到电脑）。
探针：`--es probe_update_url http://10.0.2.2:8765/ --ez probe_update true`（模拟器用 10.0.2.2 访问宿主机）。

Debug 包支持启动探针（和 iOS `-probe-photo` 同链路，仅 debuggable 生效）：

```bash
adb shell am start -n com.wancai.decal/.MainActivity \
  --es probe_photo /data/user/0/com.wancai.decal/files/bottle.png \
  --es probe_decal /data/user/0/com.wancai.decal/files/decal.png \
  --ez probe_depth true --ez probe_save true
```

遮挡探针：`--ez probe_occl true` 用合成 mask（左半黑右半白）只验 shader 那一段；
`--ez probe_occl_on true` 开真模型（MediaPipe）的遮挡，与点「遮挡」chip 同路。
换图回归探针：`--ez probe_decal_mode true` 首图进「贴花」模式，`--es probe_photo2 <path>`
再换一张图（换图保留模式，贴花仍可拖动）。
角点探针：`--es probe_corners "x1,y1,x2,y2,x3,y3,x4,y4"` 直接给四个图像像素角点（左上→逆时针），
用来在固定位置看透视/曲面效果。
深度落盘探针：`--ez probe_dump_depth true` 把深度模型原始输出写到 `files/depth_dump.bin`
（`adb exec-out run-as com.wancai.decal cat files/depth_dump.bin > x.bin`，必须用 exec-out，
普通 shell 重定向在 Windows 上会按文本模式把 0x0A 改成 0D 0A 损坏二进制）。

## 许可提醒

后续若接深度模型：MoGe 代码与权重 MIT；Depth-Anything-3 只有 Small / Base 是
Apache-2.0 可商用，Large / Giant 是 CC BY-NC 4.0 禁商用。
