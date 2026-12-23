package com.wancai.decal

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker

/**
 * 人脸网格（MediaPipe Face Landmarker，Apache-2.0，3.8MB）。
 * 对应 iOS 暂无（iOS 本轮只同步深度形变，不接人脸）。
 *
 * 输出 478 个归一化 3D 点（x,y ∈ [0,1]，z 与 x 同尺度、朝相机为负），
 * 以及 4×4 行主序 facialTransformationMatrix（偏航/俯仰用来挡大侧脸）。
 * 原图未检出时水平镜像再检一次（MediaPipe 对极端侧脸朝向有偏向），关键点 x 映回。
 * 只做「一张静态照片里的脸在哪、三维怎么起伏」，不跟踪、不认表情。
 */
class FaceMesh(private val context: Context) {

    companion object {
        private const val ASSET = "face_landmarker.task"
        const val N_LANDMARKS = 478
        /** 喂给模型的位图最长边上限（模型内部按 192 剪裁，4K 原图直接喂只是白烧内存） */
        private const val FEED_MAX = 1024
    }

    class Face(
        /** 478×3 交错：x,y 归一化到喂入位图（等比缩放，等价原图归一化坐标），z 同尺度 */
        val pts: FloatArray,
        /** 4×4 行主序 facialTransformationMatrix；模型没给就 null */
        val matrix: FloatArray?,
    )

    private var lm: FaceLandmarker? = null

    var initError: String? = null
        private set
    val isAvailable: Boolean get() = lm != null

    init {
        try {
            val base = BaseOptions.builder().setModelAssetPath(ASSET).build()
            val opts = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.IMAGE)
                .setNumFaces(2)
                // 中景/全身照里脸只占画面一小块，默认 0.5 太严，降到 0.3 配合裁剪重试
                .setMinFaceDetectionConfidence(0.3f)
                .setMinFacePresenceConfidence(0.3f)
                .setMinTrackingConfidence(0.3f)
                .setOutputFaceBlendshapes(false)
                .setOutputFacialTransformationMatrixes(true)
                .build()
            lm = FaceLandmarker.createFromOptions(context, opts)
            Log.i("Decal", "face model loaded: $ASSET")
        } catch (e: Exception) {
            initError = e.message ?: "人脸模型加载失败"
            lm = null
            Log.w("Decal", "face model load failed", e)
        }
    }

    private fun detectOn(f: FaceLandmarker, bmp: Bitmap): List<Face>? {
        val longest = maxOf(bmp.width, bmp.height)
        val scaled = if (longest > FEED_MAX) {
            val k = FEED_MAX.toFloat() / longest
            Bitmap.createScaledBitmap(bmp,
                maxOf(1, (bmp.width * k).toInt()), maxOf(1, (bmp.height * k).toInt()), true)
        } else bmp
        val own = if (scaled === bmp) bmp.copy(Bitmap.Config.ARGB_8888, false) else scaled
        val mp = BitmapImageBuilder(own).build()
        return try {
            val res = f.detect(mp)
            val lists = res.faceLandmarks()
            if (lists.isEmpty()) return emptyList()
            val mats = res.facialTransformationMatrixes().orElse(null)
            lists.mapIndexed { i, marks ->
                val pts = FloatArray(N_LANDMARKS * 3)
                for (j in 0 until minOf(N_LANDMARKS, marks.size)) {
                    val p = marks[j]
                    pts[j * 3] = p.x(); pts[j * 3 + 1] = p.y(); pts[j * 3 + 2] = p.z()
                }
                val m = mats?.getOrNull(i)
                Face(pts, m?.let { mat -> FloatArray(mat.size) { mat[it] } })
            }
        } catch (e: Exception) {
            Log.w("Decal", "face infer failed", e)
            null
        } finally {
            mp.close()
            if (!own.isRecycled) own.recycle()
        }
    }

    /** 检出的人脸（最多 2 张）；模型不可用/失败返回 null（和「没人脸」的空表区分开）。 */
    fun detect(bmp: Bitmap): List<Face>? {
        val f = lm ?: return null
        val direct = detectOn(f, bmp)
        if (direct == null || direct.isNotEmpty()) return direct
        // MediaPipe 对极端侧脸的左右朝向有偏向：原图未检出时水平镜像再试，
        // 关键点 x 映回 1-x；这种极端侧脸本就不参与贴花透视，matrix 置空。
        val m = android.graphics.Matrix().apply { setScale(-1f, 1f) }
        val flipped = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        val mirrored = try {
            detectOn(f, flipped)?.map { face ->
                val p = face.pts.copyOf()
                for (i in 0 until N_LANDMARKS) p[i * 3] = 1f - p[i * 3]
                Face(p, null)
            }
        } finally {
            if (!flipped.isRecycled) flipped.recycle()
        }
        if (!mirrored.isNullOrEmpty()) {
            Log.i("Decal", "face detect: recovered ${mirrored.size} by flip")
            return mirrored
        }
        // 中景/全身照里脸太小，整图缩到 1024 后低于检测器最小锚点；裁出常见人像区域再放大重试。
        // 裁图坐标按原图归一化，检测后把关键点映回整图 uv。
        val crops = listOf(
            floatArrayOf(0.00f, 0.00f, 1.00f, 0.60f), // 上半身
            floatArrayOf(0.15f, 0.02f, 0.70f, 0.55f), // 中上偏中
            floatArrayOf(0.20f, 0.08f, 0.60f, 0.48f), // 更紧的中上
            floatArrayOf(0.00f, 0.00f, 1.00f, 0.35f), // 头顶靠上
        )
        for (c in crops) {
            val left = (bmp.width * c[0]).toInt()
            val top = (bmp.height * c[1]).toInt()
            val cw = (bmp.width * c[2]).toInt().coerceAtLeast(1)
            val ch = (bmp.height * c[3]).toInt().coerceAtLeast(1)
            val crop = try {
                Bitmap.createBitmap(bmp, left, top, cw, ch)
            } catch (e: IllegalArgumentException) {
                continue
            }
            val found = try {
                detectOn(f, crop)
            } finally {
                if (!crop.isRecycled) crop.recycle()
            }
            if (!found.isNullOrEmpty()) {
                val mapped = found.map { face ->
                    val p = face.pts.copyOf()
                    for (i in 0 until N_LANDMARKS) {
                        p[i * 3] = (left + p[i * 3] * cw) / bmp.width
                        p[i * 3 + 1] = (top + p[i * 3 + 1] * ch) / bmp.height
                    }
                    // 裁剪放大后 z 的量纲已变，五官细节 z 不可靠，置零避免假浮雕
                    for (i in 0 until N_LANDMARKS) p[i * 3 + 2] = 0f
                    Face(p, null)
                }
                Log.i("Decal", "face detect: recovered ${mapped.size} by crop ${c[0]}..${c[0] + c[2]}")
                return mapped
            }
        }
        return emptyList()
    }
}
