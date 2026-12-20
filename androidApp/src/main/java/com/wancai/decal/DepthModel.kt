package com.wancai.decal

import android.content.Context
import android.graphics.Bitmap
import com.wancai.decal.shared.DepthData
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Depth Anything V2 Small（INT8 动态权重量化，Apache-2.0）端侧推理。
 * 对应 iOS 的 DepthModel.swift（Core ML）。
 *
 * 输入契约（litert-community/depth-anything-v2-small 的 tflite/…_wi8_afp32.tflite）：
 *   固定 686×518（宽×高，拉伸不保持比例）、RGB /255、mean[0.485,0.456,0.406]、
 *   std[0.229,0.224,0.225]、NCHW float32；输出 [1,518,686] 相对深度。
 *   注意：不是米、跨图不可比，实测 bottle.png 值域 0.25..7.3（不是 0..1）；
 *   Warp 只用残差/跨度，天然无量纲。sha256 f7450942…9611（与上游 SHA256SUMS 一致）。
 */
class DepthModel(private val context: Context) {

    companion object {
        const val INPUT_W = 686
        const val INPUT_H = 518
        private const val ASSET = "depth_anything_v2_small_wi8_afp32.tflite"
        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }

    private var interp: Interpreter? = null
    private var inputBuf: ByteBuffer? = null
    private var outputBuf: ByteBuffer? = null

    var initError: String? = null
        private set

    val isAvailable: Boolean get() = interp != null

    init {
        try {
            // 模型在 assets 里；解压到 filesDir 一次，Interpreter(File) 自己 mmap
            val f = File(context.filesDir, ASSET)
            if (!f.exists() || f.length() < 1_000_000) {
                context.assets.open(ASSET).use { input ->
                    f.outputStream().use { input.copyTo(it) }
                }
            }
            interp = Interpreter(f, Interpreter.Options().setNumThreads(4))
            inputBuf = ByteBuffer.allocateDirect(3 * INPUT_H * INPUT_W * 4)
                .order(ByteOrder.nativeOrder())
            outputBuf = ByteBuffer.allocateDirect(INPUT_H * INPUT_W * 4)
                .order(ByteOrder.nativeOrder())
            val itp = interp!!
            android.util.Log.i(
                "Decal",
                "depth model loaded: in=${itp.getInputTensor(0).shape().toList()} " +
                    "dtype=${itp.getInputTensor(0).dataType()} " +
                    "out=${itp.getOutputTensor(0).shape().toList()} " +
                    "outDtype=${itp.getOutputTensor(0).dataType()}"
            )
        } catch (e: Exception) {
            initError = e.message ?: "深度模型加载失败"
            interp = null
        }
    }

    /** 返回 686×518 的相对深度（行主序，0..1 量级）；失败返回 null。 */
    fun infer(bmp: Bitmap): DepthData? {
        val itp = interp ?: return null
        val ib = inputBuf ?: return null
        val ob = outputBuf ?: return null
        try {
            val small = Bitmap.createScaledBitmap(bmp, INPUT_W, INPUT_H, true)
            val px = IntArray(INPUT_W * INPUT_H)
            small.getPixels(px, 0, INPUT_W, 0, 0, INPUT_W, INPUT_H)
            if (small !== bmp) small.recycle()

            val plane = INPUT_W * INPUT_H
            val norm = FloatArray(3 * plane)
            for (i in px.indices) {
                val c = px[i]
                val r = ((c ushr 16) and 0xFF) / 255f
                val g = ((c ushr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                norm[i] = (r - MEAN[0]) / STD[0]
                norm[plane + i] = (g - MEAN[1]) / STD[1]
                norm[2 * plane + i] = (b - MEAN[2]) / STD[2]
            }
            ib.clear()
            ib.asFloatBuffer().put(norm)
            ib.rewind()

            ob.clear()
            itp.run(ib, ob)
            ob.rewind()
            val out = FloatArray(plane)
            ob.asFloatBuffer().get(out)
            return DepthData(out, INPUT_W, INPUT_H)
        } catch (e: Exception) {
            android.util.Log.w("Decal", "depth infer failed", e)
            return null
        }
    }
}
