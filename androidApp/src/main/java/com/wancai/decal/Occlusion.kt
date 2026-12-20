package com.wancai.decal

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * 前景分割遮挡（MediaPipe ImageSegmenter + DeepLab-V3，Apache-2.0，2.78MB）。
 * 对应 iOS 的 VNGenerateForegroundInstanceMaskRequest：画面主体（人 / 车 / 猫狗 / 瓶子等 VOC 20 类）
 * 挡在平面前面时，那块地方不画贴花。
 *
 * 与 iOS 的差异：Vision 是实例分割（任意显著主体），DeepLab-V3 是 VOC 20 类语义分割 ——
 * 认得出的类别才挡；整张图都认不出主体就返回 null，上层明说「没分出前景」。
 * 着色器契约同 iOS：mask.r = 1 可画、0 被挡 → 这里存 1 - 前景概率（反相）。
 */
class Occlusion(private val context: Context) {

    companion object {
        private const val ASSET = "deeplab_v3.tflite"
        /** 喂给 MediaPipe 的缩放尺寸（模型内部是 257，再大只是白烧内存）；mask 输出同尺寸 */
        private const val OUT_MAX = 512
        /** 全图最大前景概率低于它 → 视为没分出前景（不返回一张全黑把贴花整个抹掉） */
        private const val FG_MIN = 0.5f
    }

    private var seg: ImageSegmenter? = null
    private var bgIndex = 0

    var initError: String? = null
        private set
    val isAvailable: Boolean get() = seg != null

    init {
        try {
            val base = BaseOptions.builder().setModelAssetPath(ASSET).build()
            val opts = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.IMAGE)
                .setOutputConfidenceMasks(true)
                .setOutputCategoryMask(false)
                .build()
            val s = ImageSegmenter.createFromOptions(context, opts)
            val labels = s.labels
            bgIndex = labels.indexOfFirst { it.equals("background", ignoreCase = true) }.coerceAtLeast(0)
            seg = s
            Log.i("Decal", "occl model loaded: labels=${labels.size} ${labels.take(24)} bg=$bgIndex")
        } catch (e: Exception) {
            initError = e.message ?: "前景模型加载失败"
            seg = null
            Log.w("Decal", "occl model load failed", e)
        }
    }

    /**
     * Bitmap → 遮挡 mask（RGBA，r=g=b=1-前景概率，a=255），尺寸 512×等比例高。
     * 没分出前景 / 失败返回 null。
     */
    fun mask(bmp: Bitmap): ImgData? {
        val s = seg ?: return null
        val w = OUT_MAX
        val h = maxOf(1, (OUT_MAX.toLong() * bmp.height / maxOf(bmp.width, 1)).toInt())
        // MediaPipe 关 MPImage 时会 recycle 传入的 Bitmap（BitmapImageContainer.close）——
        // 只喂自己缩好的副本：原图还要留给深度模型，而且 512 比 4K 喂进去更快
        val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
        val own = if (scaled === bmp) bmp.copy(Bitmap.Config.ARGB_8888, false) else scaled
        val mp = BitmapImageBuilder(own).build()
        try {
            val res = s.segment(mp)
            val masks = res.confidenceMasks().orElse(null) ?: return null
            try {
                val bg = masks.getOrNull(bgIndex) ?: return null
                val mw = bg.width
                val mh = bg.height
                val fb = ByteBufferExtractor.extract(bg).order(ByteOrder.nativeOrder()).asFloatBuffer()
                val n = mw * mh
                if (n <= 0 || fb.remaining() < n) {
                    Log.w("Decal", "occl mask short: ${fb.remaining()} < $n")
                    return null
                }
                val out = ByteArray(n * 4)
                var fgMax = 0f
                var fgCount = 0
                for (i in 0 until n) {
                    val fg = 1f - fb.get(i)
                    if (fg > fgMax) fgMax = fg
                    if (fg >= FG_MIN) fgCount++
                    val keep = ((1f - fg) * 255f).roundToInt().coerceIn(0, 255).toByte()
                    val o = i * 4
                    out[o] = keep; out[o + 1] = keep; out[o + 2] = keep; out[o + 3] = (-1).toByte()
                }
                Log.i("Decal", "occl mask ${mw}x$mh fgMax=%.3f fgPct=%.1f%%".format(fgMax, 100.0 * fgCount / n))
                return if (fgMax >= FG_MIN) ImgData(mw, mh, out) else null
            } finally {
                masks.forEach { it.close() }
            }
        } catch (e: Exception) {
            Log.w("Decal", "occl infer failed", e)
            return null
        } finally {
            mp.close()
            if (!own.isRecycled) own.recycle()
        }
    }
}
