package com.wancai.decal

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.wancai.decal.shared.LipGeo
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 唇红概率掩码（全图 uv 对齐，0..255），供唇色统一着色使用。
 */
class LipMask(val w: Int, val h: Int, val alpha: ByteArray) {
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
 * 唇红语义分割（EasyPortrait Face Parsing · SegFormer-B0 512，15MB，上游许可
 * "Public license with attribution and conditions reserved" / CC BY-SA 4.0 改写，可商用需署名）。
 * 端侧 LiteRT 纯 CPU 推理，复用项目已有的 litert 1.4.2 运行时。
 *
 * 全角度统一唇区来源：关键点在 90° 侧脸会结构性错位，而分割模型直接预测「哪些像素是唇红」，
 * 与姿态解耦。关键点只负责给出唇区空间门限（过滤耳环/衣饰等远处误检），不决定唇形：
 *   - 整图等比送 512×512，取 8 类人脸解析中的 lips 类（索引 6）概率，双线性映射回全图 uv
 *   - 3×3 闭运算填补 512 输入下唇纹/嘴角细孔
 *   - 换图时推理一次并缓存，拖滑杆零额外推理
 *
 * 预处理（官方 README）：uint8 RGB → BGR，(x - mean) / std，NCHW float32；输出 [1,512,512,8] NHWC。
 */
class LipSegmenter(private val context: Context) {

    companion object {
        private const val ASSET = "easyportrait_lips_512.tflite"
        const val INPUT_SIZE = 512
        private val MEAN = floatArrayOf(143.55267075f, 132.96705975f, 126.94924335f)
        private val STD = floatArrayOf(60.2625333f, 60.32740275f, 59.30988645f)
        private const val CLASSES = 8
        private const val LIP_CLASS = 6
        /** 全图唇概率峰值低于它 → 视为没有唇（风景 / 物体照） */
        private const val LIP_MIN = 0.10f
    }

    private var interp: Interpreter? = null
    private var inputBuf: ByteBuffer? = null
    private var outputBuf: ByteBuffer? = null

    var initError: String? = null
        private set
    val isAvailable: Boolean get() = interp != null

    init {
        try {
            val f = File(context.filesDir, ASSET)
            if (!f.exists() || f.length() < 1_000_000) {
                context.assets.open(ASSET).use { input ->
                    f.outputStream().use { input.copyTo(it) }
                }
            }
            interp = Interpreter(f, Interpreter.Options().setNumThreads(4))
            val plane = INPUT_SIZE * INPUT_SIZE
            inputBuf = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder())
            outputBuf = ByteBuffer.allocateDirect(plane * CLASSES * 4).order(ByteOrder.nativeOrder())
            val itp = interp!!
            Log.i(
                "Decal",
                "lip model loaded: in=${itp.getInputTensor(0).shape().toList()} " +
                    "out=${itp.getOutputTensor(0).shape().toList()}"
            )
        } catch (e: Exception) {
            initError = e.message ?: "唇部分割模型加载失败"
            interp = null
            Log.w("Decal", "lip model load failed", e)
        }
    }

    /**
     * Bitmap + 478 点归一化关键点 → 全图唇红概率掩码。失败 / 无人脸返回 null。
     */
    fun lips(bmp: Bitmap, facePts: FloatArray?): LipMask? {
        val itp = interp ?: return null
        val ib = inputBuf ?: return null
        val ob = outputBuf ?: return null
        val w = bmp.width; val h = bmp.height
        if (w <= 0 || h <= 0) return null

        val scaled = Bitmap.createScaledBitmap(bmp, INPUT_SIZE, INPUT_SIZE, true)
        val px = IntArray(INPUT_SIZE * INPUT_SIZE)
        scaled.getPixels(px, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        if (scaled !== bmp) scaled.recycle()

        // ---- 预处理：BGR 通道顺序 + 官方 mean/std，NCHW ----
        val plane = INPUT_SIZE * INPUT_SIZE
        val input = FloatArray(3 * plane)
        for (i in px.indices) {
            val c = px[i]
            val r = ((c ushr 16) and 0xFF).toFloat()
            val g = ((c ushr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()
            input[i] = (b - MEAN[0]) / STD[0]
            input[plane + i] = (g - MEAN[1]) / STD[1]
            input[2 * plane + i] = (r - MEAN[2]) / STD[2]
        }
        ib.clear()
        ib.asFloatBuffer().put(input)
        ib.rewind()
        ob.clear()
        return try {
            itp.run(ib, ob)
            ob.rewind()
            val logits = FloatArray(plane * CLASSES)
            ob.asFloatBuffer().get(logits)

            // 输出 [1,512,512,8] NHWC：逐像素 softmax，只留唇类（索引 6）
            val clsBuf = FloatArray(plane)
            for (i in 0 until plane) {
                val o = i * CLASSES
                var maxL = Float.NEGATIVE_INFINITY
                for (c in 0 until CLASSES) {
                    val l = logits[o + c]
                    if (l > maxL) maxL = l
                }
                var sum = 0f
                var lip = 0f
                for (c in 0 until CLASSES) {
                    val v = exp(logits[o + c] - maxL)
                    sum += v
                    if (c == LIP_CLASS) lip = v
                }
                clsBuf[i] = lip / sum
            }

            // 映射回原图全图 uv（双线性）+ 关键点门限挡掉耳环等远处误检
            val full = ByteArray(w * h)
            val sx = INPUT_SIZE.toFloat() / w
            val sy = INPUT_SIZE.toFloat() / h
            val gate = lipGate(facePts, w, h)
            var maxV = 0f
            for (y in 0 until h) {
                val iy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, INPUT_SIZE - 1f)
                val y0 = iy.toInt(); val y1 = min(y0 + 1, INPUT_SIZE - 1); val fy = iy - y0
                for (x in 0 until w) {
                    val ix = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, INPUT_SIZE - 1f)
                    val x0 = ix.toInt(); val x1 = min(x0 + 1, INPUT_SIZE - 1); val fx = ix - x0
                    val top = clsBuf[y0 * INPUT_SIZE + x0] + (clsBuf[y0 * INPUT_SIZE + x1] - clsBuf[y0 * INPUT_SIZE + x0]) * fx
                    val bot = clsBuf[y1 * INPUT_SIZE + x0] + (clsBuf[y1 * INPUT_SIZE + x1] - clsBuf[y1 * INPUT_SIZE + x0]) * fx
                    val v = (top + (bot - top) * fy).coerceIn(0f, 1f)
                    val sv = ((v - 0.12f) / 0.76f).coerceIn(0f, 1f) * gate(x, y)
                    if (sv > maxV) maxV = sv
                    full[y * w + x] = (sv * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
            }
            val closed = close3(full, w, h)
            Log.i("Decal", "lip infer max=%.3f".format(maxV))
            if (maxV < LIP_MIN) null else LipMask(w, h, closed)
        } catch (e: Exception) {
            Log.w("Decal", "lip infer failed", e)
            null
        }
    }

    /** 3×3 灰度闭运算（先膨胀后腐蚀），填补 512 输入下的唇纹高亮与嘴角细孔。 */
    private fun close3(src: ByteArray, w: Int, h: Int): ByteArray {
        val dil = ByteArray(src.size)
        for (y in 0 until h) {
            val y0 = max(0, y - 1); val y1 = min(h - 1, y + 1)
            for (x in 0 until w) {
                val x0 = max(0, x - 1); val x1 = min(w - 1, x + 1)
                var m = 0
                for (yy in y0..y1) {
                    val row = yy * w
                    for (xx in x0..x1) {
                        val v = src[row + xx].toInt() and 0xFF
                        if (v > m) m = v
                    }
                }
                dil[y * w + x] = m.toByte()
            }
        }
        val out = ByteArray(src.size)
        for (y in 0 until h) {
            val y0 = max(0, y - 1); val y1 = min(h - 1, y + 1)
            for (x in 0 until w) {
                val x0 = max(0, x - 1); val x1 = min(w - 1, x + 1)
                var m = 255
                for (yy in y0..y1) {
                    val row = yy * w
                    for (xx in x0..x1) {
                        val v = dil[row + xx].toInt() and 0xFF
                        if (v < m) m = v
                    }
                }
                out[y * w + x] = m.toByte()
            }
        }
        return out
    }

    /**
     * 以唇关键点质心为中心的椭圆软门限：只保留唇附近像素，挡掉耳环、衣饰等远处误检。
     * 半轴取 0.45×脸宽 / 0.40×脸宽，足以容纳侧脸关键点上漂与下唇偏移。
     * 无人脸关键点时返回全 1（不额外限制）。
     */
    private fun lipGate(facePts: FloatArray?, w: Int, h: Int): (Int, Int) -> Float {
        if (facePts == null || facePts.size < 478 * 3) return { _, _ -> 1f }
        val ids = LipGeo.OUTER + LipGeo.INNER
        var lx = 0f; var ly = 0f
        for (id in ids) { lx += facePts[id * 3]; ly += facePts[id * 3 + 1] }
        val cx = lx / ids.size * w
        val cy = ly / ids.size * h
        var fx0 = 1f; var fx1 = 0f
        for (i in 0 until 478) {
            val x = facePts[i * 3]
            if (x < fx0) fx0 = x; if (x > fx1) fx1 = x
        }
        val faceW = max(80f, (fx1 - fx0) * w)
        val rx = faceW * 0.45f
        val ry = faceW * 0.40f
        return { x, y ->
            val dx = (x - cx) / rx
            val dy = (y - cy) / ry
            val d2 = dx * dx + dy * dy
            if (d2 >= 1.28f) 0f
            else if (d2 <= 0.82f) 1f
            else (1.28f - d2) / 0.46f
        }
    }
}
