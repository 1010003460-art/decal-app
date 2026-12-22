package com.wancai.decal.shared

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 用 test/surface_lut.py 产出的 golden 校验 Kotlin FaceSurface（A+B）与 numpy 镜像逐格一致。
 * fixture 已入库（test/fixtures/face_surface_input.bin / face_surface_lut.bin），
 * 深度用仓库里的 test/fold_proto/face.bin（大端 w,h + float32），CI 可跑。
 */
class FaceSurfaceGoldenTest {

    private fun find(rel: String): File? =
        listOf(File("../$rel"), File(rel), File("../../$rel")).firstOrNull { it.exists() }

    private fun floats(f: File): FloatArray {
        val b = f.readBytes()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.size / 4) { bb.getFloat() }
    }

    private fun readDepth(): DepthData? {
        val f = find("test/fold_proto/face.bin") ?: return null
        val b = f.readBytes()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN)
        val w = bb.int
        val h = bb.int
        val v = FloatArray(w * h) { bb.float }
        return DepthData(v, w, h)
    }

    private fun readPhoto(): PhotoRgba? {
        val f = find("test/face.png") ?: return null
        val img = javax.imageio.ImageIO.read(f) ?: return null
        val w = img.width
        val h = img.height
        val rgba = ByteArray(w * h * 4)
        val row = IntArray(w)
        for (y in 0 until h) {
            img.getRGB(0, y, w, 1, row, 0, w)
            for (x in 0 until w) {
                val p = row[x]
                val o = (y * w + x) * 4
                rgba[o] = ((p shr 16) and 255).toByte()
                rgba[o + 1] = ((p shr 8) and 255).toByte()
                rgba[o + 2] = (p and 255).toByte()
                rgba[o + 3] = 255.toByte()
            }
        }
        return PhotoRgba(rgba, w, h)
    }

    @Test
    fun matchesPythonPrototypeGridLut() {
        val inF = find("test/fixtures/face_surface_input.bin") ?: return
        val lutF = find("test/fixtures/face_surface_lut.bin") ?: return
        val pts = floats(inF)
        val golden = floats(lutF)
        val depth = readDepth() ?: return
        val photo = readPhoto() ?: return
        assertTrue(pts.size == FaceSurface.nLandmarks * 3, "input size ${pts.size}")

        val imgW = 658.0
        val imgH = 980.0
        val x0 = 218.0
        val y0 = 448.0
        val x1 = 470.0
        val y1 = 574.0
        val ident = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
        val lut = FaceSurface.lut(
            listOf(FaceLandmarks(pts)), ident,
            Pt((x0 + x1) / 2, (y0 + y1) / 2), (x1 - x0) / 2, (y1 - y0) / 2, 0.0, imgW, imgH,
            depth, photo,
        )
        assertNotNull(lut)
        assertTrue(lut.cols == 127 && lut.rows == 64, "adaptive grid ${lut.cols}x${lut.rows}")
        assertTrue(golden.size == lut.cols * lut.rows * 4, "lut size ${golden.size} vs ${lut.cols}x${lut.rows}")
        assertTrue(lut.usable, "coverage=${lut.coverage}")
        assertTrue(abs(lut.coverage - 0.661294) < 0.002, "coverage=${lut.coverage}")

        var maxDiff = 0.0
        var worst = ""
        val names = arrayOf("u", "v", "occ", "contact")
        for (k in golden.indices) {
            val d = abs(golden[k].toDouble() - lut.rgba[k])
            if (d > maxDiff) {
                maxDiff = d
                val cell = k / 4
                worst = "${names[k % 4]} r=${cell / lut.cols} c=${cell % lut.cols} " +
                    "golden=${golden[k]} kt=${lut.rgba[k]}"
            }
        }
        assertTrue(maxDiff < 2e-4, "FaceSurface 与 Python 镜像不一致: maxDiff=$maxDiff $worst")
        println("FaceSurface golden OK: maxDiff=$maxDiff coverage=${lut.coverage}")
    }

    @Test
    fun emptyOrTooShortInputsReturnNull() {
        val ident = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
        assertTrue(FaceSurface.lut(emptyList(), ident, Pt(329.0, 490.0), 60.0, 50.0, 0.0, 658.0, 980.0) == null)
        assertTrue(
            FaceSurface.lut(
                listOf(FaceLandmarks(FloatArray(30))), ident, Pt(329.0, 490.0), 60.0, 50.0, 0.0, 658.0, 980.0,
            ) == null
        )
    }
}
