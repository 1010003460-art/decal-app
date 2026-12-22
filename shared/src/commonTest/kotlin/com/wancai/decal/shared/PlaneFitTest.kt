package com.wancai.decal.shared

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaneFitTest {
    private val W = 800.0
    private val H = 600.0
    private val quad = listOf(Pt(32.0, 24.0), Pt(768.0, 24.0), Pt(768.0, 576.0), Pt(32.0, 576.0))

    private fun depthOf(dw: Int = 160, dh: Int = 120, fn: (Double, Double) -> Double): DepthData {
        val v = FloatArray(dw * dh)
        for (yy in 0 until dh) for (xx in 0 until dw) {
            val x = (xx + 0.5) * W / dw
            val y = (yy + 0.5) * H / dh
            v[yy * dw + xx] = fn(x, y).toFloat()
        }
        return DepthData(v, dw, dh)
    }

    private fun qx(x: Double) = (x - W * 0.5) / (0.8 * W)
    private fun qy(y: Double) = (y - H * 0.5) / (0.8 * W)

    /** d = n·q（n 单位向量，nz>0） */
    private fun planeDepth(nx: Double, ny: Double, nz: Double): DepthData {
        val l = sqrt(nx * nx + ny * ny + nz * nz)
        val ax = nx / l; val ay = ny / l; val az = nz / l
        return depthOf { x, y -> ax * qx(x) + ay * qy(y) + az }
    }

    @Test
    fun frontoParallelRejected() {
        val r = PlaneFit.detect(planeDepth(0.0, 0.0, 1.0), W, H, quad)
        assertNull(r.fit, "正对画面的平面不需要透视变形: ${r.message}")
        assertTrue(r.message.contains("flat"), r.message)
    }

    @Test
    fun tiltedPlaneFitsPerspectiveQuad() {
        // 法线朝右（+x）→ 右侧 n·q 更大 = 更近 → 右边比左边高
        val nx = 0.35; val nz = sqrt(1.0 - nx * nx)
        val r = PlaneFit.detect(planeDepth(nx, 0.0, nz), W, H, quad)
        val fit = r.fit
        assertNotNull(fit, r.message)
        assertTrue(abs(fit.tiltDeg - Math.toDegrees(kotlin.math.acos(nz))) < 1.0, "tilt=${fit.tiltDeg}")
        assertTrue(fit.cov > 0.95 && fit.rms < 0.01, "cov=${fit.cov} rms=${fit.rms}")

        val q = fit.quad
        assertNotNull(Homography.solve(q), "quad 必须能解单应")
        for (p in q) {
            assertTrue(p.x in (0.0)..W && p.y in (0.0)..H, "corner out of frame: $p")
        }
        // 顺序 TL,TR,BR,BL
        assertTrue(q[0].x < q[1].x && q[3].x < q[2].x && q[0].y < q[3].y && q[1].y < q[2].y, "order $q")
        // 右侧（近）边比左侧（远）边长：透视缩短方向正确
        val rightLen = hypot(q[2].x - q[1].x, q[2].y - q[1].y)
        val leftLen = hypot(q[3].x - q[0].x, q[3].y - q[0].y)
        assertTrue(rightLen > leftLen + 1.0, "left=$leftLen right=$rightLen")

        // 四个角在平面坐标里必须构成轴对齐矩形（真正按 3D 透视投影的矩形，不是随手梯形）
        val n = fit.normal
        val eUp = doubleArrayOf(0.0, -1.0, 0.0)
        val nd = n[0] * eUp[0] + n[1] * eUp[1] + n[2] * eUp[2]
        val vd = doubleArrayOf(eUp[0] - n[0] * nd, eUp[1] - n[1] * nd, eUp[2] - n[2] * nd)
        val vl = sqrt(vd[0] * vd[0] + vd[1] * vd[1] + vd[2] * vd[2])
        vd[0] /= vl; vd[1] /= vl; vd[2] /= vl
        val ud = doubleArrayOf(
            n[1] * vd[2] - n[2] * vd[1],
            n[2] * vd[0] - n[0] * vd[2],
            n[0] * vd[1] - n[1] * vd[0],
        )
        fun uv(p: Pt): Pair<Double, Double> {
            val qq = doubleArrayOf(qx(p.x), qy(p.y), 1.0)
            val den = n[0] * qq[0] + n[1] * qq[1] + n[2] * qq[2]
            val u = (ud[0] * qq[0] + ud[1] * qq[1] + ud[2] * qq[2]) / den
            val v = (vd[0] * qq[0] + vd[1] * qq[1] + vd[2] * qq[2]) / den
            return u to v
        }
        val u00 = uv(q[0]); val u10 = uv(q[1]); val u11 = uv(q[2]); val u01 = uv(q[3])
        assertTrue(abs(u00.second - u10.second) < 1e-6, "top edge not plane-horizontal: $u00 $u10")
        assertTrue(abs(u01.second - u11.second) < 1e-6, "bottom edge not plane-horizontal")
        assertTrue(abs(u00.first - u01.first) < 1e-6, "left edge not plane-vertical")
        assertTrue(abs(u10.first - u11.first) < 1e-6, "right edge not plane-vertical")
        assertTrue(abs((u10.first - u00.first) - (u11.first - u01.first)) < 1e-6, "width mismatch")
    }

    @Test
    fun obliqueAndCurvedRejected() {
        // 76° 掠射角：地平线进画面
        val r1 = PlaneFit.detect(planeDepth(0.97, 0.0, 0.24), W, H, quad)
        assertNull(r1.fit, "掠射平面不该自动贴合")
        // 圆柱面（绕 y 轴）：平面覆盖不够
        val cyl = depthOf { x, _ -> 1.0 - 1.2 * qx(x) * qx(x) }
        val r2 = PlaneFit.detect(cyl, W, H, quad)
        assertNull(r2.fit, "圆柱面不该自动贴合: ${r2.message}")
        // 球面
        val sph = depthOf { x, y -> 1.0 - 0.6 * (qx(x) * qx(x) + qy(y) * qy(y)) }
        val r3 = PlaneFit.detect(sph, W, H, quad)
        assertNull(r3.fit, "球面不该自动贴合: ${r3.message}")
    }

    @Test
    fun foregroundAtCenterRejected() {
        // 背景是倾斜平面，但画面中心有一块更近的前景物体（像瓶子/人脸挡在中间）
        val nx = 0.25; val nz = sqrt(1.0 - nx * nx)
        val d = depthOf { x, y ->
            val base = (nx * qx(x) + nz) / 1.0
            val dx = (x - W * 0.5) / (W * 0.5)
            val dy = (y - H * 0.5) / (H * 0.5)
            if (dx * dx + dy * dy < 0.18) base * 1.6 else base
        }
        val r = PlaneFit.detect(d, W, H, quad)
        assertNull(r.fit, "中心被前景挡住时不该按背景平面贴: ${r.message}")
        assertTrue(r.message.contains("center"), r.message)
    }

    @Test
    fun noiseDoesNotBreakTiltEstimate() {
        // 深度量化噪声 ±0.004（相对模型块状噪声的乐观值）下仍能贴合
        var seed = 12345L
        val nx = -0.30; val nz = sqrt(1.0 - nx * nx)
        val d = depthOf { x, y ->
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val noise = ((seed ushr 40) % 1000L - 500L) / 500.0 * 0.004
            nx * qx(x) + nz + noise
        }
        val r = PlaneFit.detect(d, W, H, quad)
        val fit = r.fit
        assertNotNull(fit, r.message)
        assertTrue(abs(fit.tiltDeg - Math.toDegrees(kotlin.math.acos(nz))) < 1.5, "tilt=${fit.tiltDeg}")
    }

    @Test
    fun deviceLikeSceneAutoFits() {
        // 真机深度同款场景（对照 wall_crop 设备 dump）：倾斜玻璃幕墙为主平面 70%，
        // 左上角天空 d=0（无效），右下角一块更近的白墙 ×1.3，右侧一根灯柱 ×2.2，
        // 叠加 ±0.4% 噪声。平面残差 ~2–3% 平面深度 → 旧 1.5% 跨度容差会 low-cov 误拒。
        val dw = 240; val dh = 180
        val nx = -0.24; val ny = 0.33; val nz = sqrt(1.0 - nx * nx - ny * ny)
        val v = FloatArray(dw * dh)
        var seed = 987654321L
        for (yy in 0 until dh) for (xx in 0 until dw) {
            val x = (xx + 0.5) * W / dw
            val y = (yy + 0.5) * H / dh
            val u = qx(x); val vv = qy(y)
            var p = nx * u + ny * vv + nz
            if (u + vv < -0.40) p = 0.0            // 天空
            else {
                if (u > 0.10 && vv > 0.10) p *= 1.30        // 更近的白墙
                if (abs((x - 0.78 * W) / (0.025 * W)) < 1.0 && y > 0.6 * H) p *= 2.2  // 灯柱
                seed = seed * 6364136223846793005L + 1442695040888963407L
                p *= 1.0 + 0.008 * (((seed ushr 40) % 1000L) / 1000.0 - 0.5)
            }
            v[yy * dw + xx] = p.toFloat()
        }
        val r = PlaneFit.detect(DepthData(v, dw, dh), W, H, quad)
        val fit = r.fit
        assertNotNull(fit, r.message)
        assertTrue(fit.tiltDeg in 20.0..30.0, "tilt=${fit.tiltDeg}")
        assertTrue(fit.cov >= 0.45, "cov=${fit.cov}")
        assertNotNull(Homography.solve(fit.quad), "quad 必须能解单应")
        for (p in fit.quad) {
            assertTrue(p.x in 0.0..W && p.y in 0.0..H, "corner out of frame: $p")
        }
    }

    @Test
    fun groundPlaneWithHorizonInFrameFitsLowerQuad() {
        // 街景地面：地平线在 0.46H（入画），下方路面深度朝下递增；上方是天空/远处杂物，路面中间有辆车（遮挡块）
        val dw = 200; val dh = 150
        val yh = 0.46
        val v = FloatArray(dw * dh)
        var seed = 123456789L
        for (yy in 0 until dh) for (xx in 0 until dw) {
            val X = (xx + 0.5) / dw
            val Y = (yy + 0.5) / dh
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val noise = 0.01 * (((seed ushr 40) % 1000L) / 1000.0 - 0.5)
            // 透视路面在画面里是梯形：远处（靠地平线）窄、近处（靠底边）宽
            val roadHalf = 0.12 + 0.5 * ((Y - yh) / (1.0 - yh)).coerceIn(0.0, 1.0)
            val d = when {
                Y < yh + 0.01 -> 1.5 + noise                      // 天空/远处
                X in 0.32..0.52 && Y in 0.56..0.66 -> 0.45 + noise // 近处车辆挡住路面
                kotlin.math.abs(X - 0.5) < roadHalf -> (Y - yh) + noise // 路面
                else -> 1.8 + noise                               // 路两侧（绿化/店面）
            }
            v[yy * dw + xx] = d.toFloat()
        }
        val r = PlaneFit.detectGround(DepthData(v, dw, dh), W, H)
        val fit = r.fit
        assertNotNull(fit, "street ground rejected: ${r.message}")
        assertTrue(fit.tiltDeg > 60.0, "ground tilt should be large: ${fit.tiltDeg}")
        val q = fit.quad
        assertNotNull(Homography.solve(q), "ground quad 必须能解单应")
        for (p in q) assertTrue(p.x in 0.0..W && p.y in 0.0..H, "ground corner out of frame: $p")
        // 路面透视：上窄下宽，且贴到底边附近
        val topW = q[1].x - q[0].x
        val botW = q[2].x - q[3].x
        assertTrue(botW > topW * 1.15, "road should widen toward camera: top=$topW bot=$botW")
        assertTrue(q[3].y > 0.9 * H && q[2].y > 0.9 * H, "quad should reach bottom: ${q[3].y},${q[2].y}")
        assertTrue(q[0].y in 0.42 * H..0.62 * H, "quad top should start near horizon: ${q[0].y}")
    }

    @Test
    fun portraitBodyPlaneRejectedByFarHorizon() {
        // 人像胸像：下半部是「朝下倾斜」的毛衣平面，但它的水平零深度线远在画面上方（yh≈0.02H），
        // 与内点块上沿（0.5H）差 0.48 图高 → 是近景主体不是地面，必须拒绝
        val dw = 200; val dh = 150
        val yh = 0.02
        val v = FloatArray(dw * dh)
        var seed = 555L
        for (yy in 0 until dh) for (xx in 0 until dw) {
            val Y = (yy + 0.5) / dh
            seed = seed * 6364136223846793005L + 1442695040888963407L
            val noise = 0.008 * (((seed ushr 40) % 1000L) / 1000.0 - 0.5)
            val d = if (Y > 0.5) (Y - yh) + noise else 2.5 + noise   // 上半部：背景/人脸
            v[yy * dw + xx] = d.toFloat()
        }
        val r = PlaneFit.detectGround(DepthData(v, dw, dh), W, H)
        assertNull(r.fit, "portrait torso must not be treated as ground: ${r.message}")
    }
}
