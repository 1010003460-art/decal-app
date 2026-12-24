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
 * 皮肤概率掩码（模型原生 256×256，整图 uv 对齐）：
 * alpha = P(face-skin) + P(body-skin)，0..255。只用于把美颜限制在皮肤上，
 * 眉毛 / 眼睛 / 嘴唇 / 牙齿 / 头发 / 衣服 / 背景 天然被排除。
 */
class SkinMask(val w: Int, val h: Int, val alpha: ByteArray) {
    /** 双线性采样（u,v ∈ [0,1]），返回 0..1。 */
    fun sample(u: Float, v: Float): Float {
        if (w <= 0 || h <= 0 || alpha.isEmpty()) return 0f
        val x = (u * (w - 1)).coerceIn(0f, (w - 1).toFloat())
        val y = (v * (h - 1)).coerceIn(0f, (h - 1).toFloat())
        val x0 = x.toInt(); val y0 = y.toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1); val y1 = (y0 + 1).coerceAtMost(h - 1)
        val fx = x - x0; val fy = y - y0
        val a00 = (alpha[y0 * w + x0].toInt() and 0xFF).toFloat()
        val a10 = (alpha[y0 * w + x1].toInt() and 0xFF).toFloat()
        val a01 = (alpha[y1 * w + x0].toInt() and 0xFF).toFloat()
        val a11 = (alpha[y1 * w + x1].toInt() and 0xFF).toFloat()
        val top = a00 + (a10 - a00) * fx
        val bot = a01 + (a11 - a01) * fx
        return ((top + (bot - top) * fy) / 255f).coerceIn(0f, 1f)
    }
}

/**
 * 皮肤语义分割（MediaPipe ImageSegmenter + Selfie Multiclass 256×256，Apache-2.0，16.37 MB）。
 * 6 类：background / hair / body-skin / face-skin / clothes / others。
 * 端侧离线推理一次（换图时跑），结果缓存给美颜引擎用。
 *
 * 与 Occlusion.kt（DeepLab-V3 前景）是两条独立模型：这里要的是「哪里是皮肤」，
 * 所以取 face-skin + body-skin 两类概率相加，而不是 1 - 背景。
 */
class SkinSegmenter(private val context: Context) {

    companion object {
        private const val ASSET = "selfie_multiclass_256x256.tflite"
        /** 全图皮肤概率峰值低于它 → 视为没有人物皮肤（风景 / 物体照） */
        private const val SKIN_MIN = 0.12f
    }

    private var seg: ImageSegmenter? = null
    private var faceIdx = 3
    private var bodyIdx = 2
    private var clothesIdx = 4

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
            val face = labels.indexOfFirst { it.contains("face", ignoreCase = true) && it.contains("skin", ignoreCase = true) }
            val body = labels.indexOfFirst { it.contains("body", ignoreCase = true) && it.contains("skin", ignoreCase = true) }
            val clothes = labels.indexOfFirst { it.contains("cloth", ignoreCase = true) }
            if (face >= 0) faceIdx = face
            if (body >= 0) bodyIdx = body
            if (clothes >= 0) clothesIdx = clothes
            seg = s
            Log.i("Decal", "skin model loaded: labels=$labels face=$faceIdx body=$bodyIdx clothes=$clothesIdx")
        } catch (e: Exception) {
            initError = e.message ?: "皮肤分割模型加载失败"
            seg = null
            Log.w("Decal", "skin model load failed", e)
        }
    }

    /** Bitmap → 皮肤掩码（256×256）。无人像皮肤 / 失败返回 null。 */
    fun skin(bmp: Bitmap): SkinMask? = skinAndClothes(bmp).first

    /** Bitmap → 衣物掩码（256×256，selfie_multiclass 的 clothes 类）。无人穿衣服 / 失败返回 null。 */
    fun clothes(bmp: Bitmap): SkinMask? = skinAndClothes(bmp).second

    /**
     * 一次推理同时取皮肤与衣物掩码（共用同一次 MediaPipe 会话，不重复加载模型）。
     * MediaPipe 关闭 MPImage 时会 recycle 传入 Bitmap，所以只喂缩好的副本。
     */
    fun skinAndClothes(bmp: Bitmap): Pair<SkinMask?, SkinMask?> {
        val s = seg ?: return null to null
        // 模型输入固定 256×256（等比压扁送入，输出与原图 uv 直接对齐）
        val scaled = Bitmap.createScaledBitmap(bmp, 256, 256, true)
        val own = if (scaled === bmp) bmp.copy(Bitmap.Config.ARGB_8888, false) else scaled
        val mp = BitmapImageBuilder(own).build()
        return try {
            val res = s.segment(mp)
            val masks = res.confidenceMasks().orElse(null) ?: return null to null
            try {
                val face = masks.getOrNull(faceIdx) ?: return null to null
                val body = masks.getOrNull(bodyIdx)
                val cloth = masks.getOrNull(clothesIdx)
                // 非皮肤类（background / hair / clothes / others）：用来压低眉毛、胡须、眼白、牙齿处的皮肤概率
                val others = masks.mapIndexedNotNull { idx, m ->
                    if (idx == faceIdx || idx == bodyIdx) null
                    else ByteBufferExtractor.extract(m).order(ByteOrder.nativeOrder()).asFloatBuffer()
                }
                val w = face.width
                val h = face.height
                val n = w * h
                val fb = ByteBufferExtractor.extract(face).order(ByteOrder.nativeOrder()).asFloatBuffer()
                val bb = body?.let { ByteBufferExtractor.extract(it).order(ByteOrder.nativeOrder()).asFloatBuffer() }
                val cb = cloth?.let { ByteBufferExtractor.extract(it).order(ByteOrder.nativeOrder()).asFloatBuffer() }
                if (fb.remaining() < n) {
                    Log.w("Decal", "skin mask short: ${fb.remaining()} < $n")
                    return null to null
                }
                val out = ByteArray(n)
                val cout = ByteArray(n)
                var maxV = 0f
                var maxC = 0f
                var cover = 0
                for (i in 0 until n) {
                    val skinP = fb.get(i) + (if (bb != null && bb.remaining() > i) bb.get(i) else 0f)
                    var otherP = 0f
                    for (ob in others) if (ob.remaining() > i) otherP = maxOf(otherP, ob.get(i))
                    // 非皮肤类概率越高，皮肤权重越低；再做软阈值去掉低概率边缘渗色
                    var v = (skinP * (1f - otherP)).coerceIn(0f, 1f)
                    v = ((v - 0.14f) / 0.72f).coerceIn(0f, 1f)
                    if (v > maxV) maxV = v
                    if (v >= 0.5f) cover++
                    out[i] = (v * 255f).roundToInt().coerceIn(0, 255).toByte()
                    val c = cb?.let { if (it.remaining() > i) it.get(i) else 0f } ?: 0f
                    val cv = ((c - 0.20f) / 0.65f).coerceIn(0f, 1f)
                    if (cv > maxC) maxC = cv
                    cout[i] = (cv * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
                Log.i("Decal", "skin mask ${w}x$h max=%.3f cover=%.1f%% nonSkin=${others.size} clothesMax=%.3f".format(maxV, 100.0 * cover / n, maxC))
                (if (maxV < SKIN_MIN) null else SkinMask(w, h, out)) to
                    (if (maxC < 0.25f) null else SkinMask(w, h, cout))
            } finally {
                masks.forEach { it.close() }
            }
        } catch (e: Exception) {
            Log.w("Decal", "skin infer failed", e)
            null to null
        } finally {
            mp.close()
            if (!own.isRecycled) own.recycle()
        }
    }
}
