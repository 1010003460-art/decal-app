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
                .setMinFaceDetectionConfidence(0.5f)
                .setMinFacePresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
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

    /** 检出的人脸（最多 2 张）；模型不可用/失败返回 null（和「没人脸」的空表区分开）。 */
    fun detect(bmp: Bitmap): List<Face>? {
        val f = lm ?: return null
        // MediaPipe 关 MPImage 会 recycle 传入的 Bitmap → 只喂缩好的副本（同 Occlusion.kt）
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
            if (lists.isEmpty()) {
                Log.i("Decal", "face detect: faces=0 (${own.width}x${own.height})")
                return emptyList()
            }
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
}
