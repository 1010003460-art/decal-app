package com.wancai.decal

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** 已解码成 RGBA 字节的纹理数据（贴花为预乘 alpha，照片/光照为直通）。 */
class ImgData(val w: Int, val h: Int, val rgba: ByteArray)

/**
 * 弧长/曲面 LUT（行主序 RGBA32F，cols×rows）：
 *   R = u′   G = v′   B = 朝向剔除 occ   A = 唇下接触阴影
 * 人脸 3D 源 65×33（FaceSurface），深度 2D 源 33×16（Warp.lut2D，B=1/A=0），恒等 2×2。
 */
class WarpLutData(val cols: Int, val rows: Int, val rgba: FloatArray)

/**
 * GLES 3.0 渲染器：对应 iOS 的 Editor.draw / exportImage。
 *
 * 纹理槽位契约与 Shaders.metal 一致：0 照片 / 1 贴花 / 2 遮挡 / 3 光照场 / 4 弧长 LUT / 5 折角参数。
 * 遮挡未启用（或这张图没分前景）时槽 2 绑 1×1 全白（采样恒为 1，等于不做事）。
 */
class DecalRenderer(
    private val state: DecalState,
    private val context: Context,
) : GLSurfaceView.Renderer {

    // ---- 由 UI 线程写入的 CPU 侧纹理数据（GL 线程懒上传）----
    @Volatile var photoData: ImgData? = null
    @Volatile var decalData: ImgData? = null
    @Volatile var lightData: ImgData? = null
    /** 深度预览灰度图（模型自身尺寸，归一化 uv 采样与照片对齐）。 */
    @Volatile var depthPreviewData: ImgData? = null
    /** 遮挡 mask（1=可画 / 0=被前景挡；归一化 uv 采样与照片对齐）。null = 没分出来。 */
    @Volatile var occlData: ImgData? = null

    /** 弧长 LUT（RGBA32F 行主序）；平面时由 model 写恒等表。null 表示尚未设置。 */
    @Volatile var warpLut: WarpLutData? = null

    /** 折角参数（FoldGeom.shaderData() 的 16 个 float）；null = 普通单平面。 */
    @Volatile var foldData: FloatArray? = null

    var initError: String? = null

    private var glReady = false
    private var prog = 0
    private var vbo = 0
    private var aPos = 0
    private var photoTex = 0
    private var decalTex = 0
    private var lightTex = 0
    private var whiteTex = 0
    private var warpTex = 0
    private var foldTex = 0
    private var depthTex = 0
    private var transparentTex = 0
    private var occlTex = 0

    private var uPhoto = 0
    private var uDecal = 0
    private var uOccl = 0
    private var uLight = 0
    private var uWarp = 0
    private var uFold = 0
    private var uWarpSize = 0
    private var uCanvas = 0
    private var uImg = 0
    private var uOffset = 0
    private var uScale = 0
    private var uHinv = 0
    private var uCenter = 0
    private var uHalf = 0
    private var uRot = 0
    private var uShade = 0
    private var uContact = 0
    private var uContactPx = 0
    private var uAnchor = 0
    private var uBlend = 0

    // 已上传过的引用（换了数据才重传；上下文重建后全部置 null 强制重传）
    private var uploadedPhoto: ImgData? = null
    private var uploadedDecal: ImgData? = null
    private var uploadedLight: ImgData? = null
    private var uploadedWarp: WarpLutData? = null
    private var uploadedFold: FloatArray? = null
    private var uploadedDepth: ImgData? = null
    private var uploadedOccl: ImgData? = null

    // ---------------------------------------------------------------- 生命周期

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        uploadedPhoto = null
        uploadedDecal = null
        uploadedLight = null
        uploadedWarp = null
        uploadedFold = null
        uploadedDepth = null
        uploadedOccl = null
        try {
            initGl()
            glReady = true
            initError = null
        } catch (e: Exception) {
            glReady = false
            initError = e.message ?: "GL 初始化失败"
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        state.stageW = width.toDouble()
        state.stageH = height.toDouble()
        GLES20.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (!glReady) {
            GLES20.glClearColor(0.043f, 0.047f, 0.055f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            return
        }
        ensureUploads()
        val w = state.stageW.toInt()
        val h = state.stageH.toInt()
        if (w <= 0 || h <= 0) return
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glClearColor(0.043f, 0.047f, 0.055f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        if (!state.hasPhoto || state.hInv == null ||
            photoData == null || decalData == null || lightData == null || warpLut == null
        ) return

        val (k, ox, oy) = state.layout()
        drawScene(w, h, ox, oy, k, preview = true)
    }

    // ---------------------------------------------------------------- GL 初始化

    private fun asset(name: String): String =
        context.assets.open(name).bufferedReader().use { it.readText() }

    private fun initGl() {
        val vert = asset("decal.vert")
        val frag = asset("decal.frag")
        prog = link(vert, frag)
        if (prog == 0) throw RuntimeException("着色器编译失败（见 logcat）")

        aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val fb = ByteBuffer.allocateDirect(3 * 2 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f)).position(0)
        val ids = IntArray(1)
        GLES20.glGenBuffers(1, ids, 0)
        vbo = ids[0]
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 24, fb, GLES20.GL_STATIC_DRAW)

        photoTex = newTex(GL_LINEAR)
        decalTex = newTex(GL_LINEAR)
        lightTex = newTex(GL_LINEAR)
        whiteTex = newTex(GL_LINEAR)
        warpTex = newTex(GL_NEAREST)    // 手动双线性，纹理本身用最近邻
        foldTex = newTex(GL_NEAREST)
        depthTex = newTex(GL_LINEAR)
        transparentTex = newTex(GL_LINEAR)
        occlTex = newTex(GL_LINEAR)

        // 1×1 全白：遮挡未启用时的占位（shader 采样恒为 1）
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, whiteTex)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
            ByteBuffer.wrap(byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()))
        )
        // 1×1 全透明：深度预览时绑到贴花槽，把贴花整块抹掉
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, transparentTex)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE,
            ByteBuffer.wrap(byteArrayOf(0, 0, 0, 0))
        )
        uploadFold(null)

        uPhoto = GLES20.glGetUniformLocation(prog, "uPhoto")
        uDecal = GLES20.glGetUniformLocation(prog, "uDecal")
        uOccl = GLES20.glGetUniformLocation(prog, "uOccl")
        uLight = GLES20.glGetUniformLocation(prog, "uLight")
        uWarp = GLES20.glGetUniformLocation(prog, "uWarp")
        uFold = GLES20.glGetUniformLocation(prog, "uFold")
        uWarpSize = GLES20.glGetUniformLocation(prog, "uWarpSize")
        android.util.Log.i("Decal", "uFold loc=$uFold foldTex=$foldTex")
        uCanvas = GLES20.glGetUniformLocation(prog, "uCanvas")
        uImg = GLES20.glGetUniformLocation(prog, "uImg")
        uOffset = GLES20.glGetUniformLocation(prog, "uOffset")
        uScale = GLES20.glGetUniformLocation(prog, "uScale")
        uHinv = GLES20.glGetUniformLocation(prog, "uHinv")
        uCenter = GLES20.glGetUniformLocation(prog, "uCenter")
        uHalf = GLES20.glGetUniformLocation(prog, "uHalf")
        uRot = GLES20.glGetUniformLocation(prog, "uRot")
        uShade = GLES20.glGetUniformLocation(prog, "uShade")
        uContact = GLES20.glGetUniformLocation(prog, "uContact")
        uContactPx = GLES20.glGetUniformLocation(prog, "uContactPx")
        uAnchor = GLES20.glGetUniformLocation(prog, "uAnchor")
        uBlend = GLES20.glGetUniformLocation(prog, "uBlend")
        val mu = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_IMAGE_UNITS, mu, 0)
        android.util.Log.i(
            "Decal",
            "locs photo=$uPhoto decal=$uDecal occl=$uOccl light=$uLight warp=$uWarp fold=$uFold " +
                "canvas=$uCanvas img=$uImg hinv=$uHinv units=${mu[0]}"
        )
    }

    private fun compile(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(sh)
            GLES20.glDeleteShader(sh)
            throw RuntimeException("着色器编译失败: $log")
        }
        return sh
    }

    private fun link(vert: String, frag: String): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, vert)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, frag)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        val log = GLES20.glGetProgramInfoLog(p)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (ok[0] == 0) {
            GLES20.glDeleteProgram(p)
            throw RuntimeException("着色器链接失败: $log")
        }
        return p
    }

    private fun newTex(filter: Int): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    // ---------------------------------------------------------------- 上传

    private fun uploadRgba(tex: Int, d: ImgData) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, d.w, d.h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(d.rgba)
        )
    }

    /**
     * 贴花纹理上传：必须带 mipmap。
     * 贴花图通常 1024px 宽，贴到图上只有 150~200px（缩 5~6 倍）；无 mipmap 时
     * texture() 只做 2×2 双线性，欠采样 → 字形边缘重锯齿/断线。GLES 3.0 支持 NPOT mipmap。
     * 有各向异性过滤就开到 8×（斜贴的墙面更稳），不支持则跳过。
     */
    private fun uploadDecal(d: ImgData) {
        uploadRgba(decalTex, d)   // 内部已绑定 decalTex
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR_MIPMAP_LINEAR
        )
        val ext = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
        var aniso = 1f
        if (ext.contains("GL_EXT_texture_filter_anisotropic")) {
            val maxA = FloatArray(1)
            GLES20.glGetFloatv(0x84FF, maxA, 0)   // GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT
            aniso = minOf(8f, maxA[0]).coerceAtLeast(1f)
            GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, 0x84FE, aniso)
        }
        GLES30.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        android.util.Log.i("Decal", "uploadDecal ${d.w}x${d.h} mipmap=on aniso=$aniso err=${GLES20.glGetError()}")
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun uploadWarp(lut: WarpLutData) {
        val fb = ByteBuffer.allocateDirect(lut.cols * lut.rows * 4 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(lut.rgba).position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, warpTex)
        GLES30.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, lut.cols, lut.rows, 0,
            GLES20.GL_RGBA, GLES20.GL_FLOAT, fb
        )
    }

    private fun uploadFold(data: FloatArray?) {
        val fb = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        fb.put(if (data != null && data.size >= 16) data else FloatArray(16)).position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, foldTex)
        GLES30.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES30.GL_R32F, 16, 1, 0,
            GLES30.GL_RED, GLES20.GL_FLOAT, fb
        )
        android.util.Log.i(
            "Decal",
            "uploadFold tex=$foldTex data=" + (data?.take(14)?.joinToString(",") { "%.3f".format(it) } ?: "null") +
                " err=" + GLES20.glGetError()
        )
    }

    private fun ensureUploads() {
        val p = photoData
        if (p != null && p !== uploadedPhoto) {
            uploadRgba(photoTex, p)
            uploadedPhoto = p
        }
        val d = decalData
        if (d != null && d !== uploadedDecal) {
            uploadDecal(d)
            uploadedDecal = d
        }
        val l = lightData
        if (l != null && l !== uploadedLight) {
            uploadRgba(lightTex, l)
            uploadedLight = l
        }
        val w = warpLut
        if (w != null && w !== uploadedWarp) {
            uploadWarp(w)
            uploadedWarp = w
        }
        val fd = foldData
        if (fd !== uploadedFold) {
            uploadFold(fd)
            uploadedFold = fd
        }
        val dp = depthPreviewData
        if (dp != null && dp !== uploadedDepth) {
            uploadRgba(depthTex, dp)
            uploadedDepth = dp
        }
        val oc = occlData
        if (oc != null && oc !== uploadedOccl) {
            uploadRgba(occlTex, oc)
            uploadedOccl = oc
        }
    }

    // ---------------------------------------------------------------- 绘制

    private fun bindTex(unit: Int, tex: Int, loc: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glUniform1i(loc, unit)
    }

    private fun drawScene(canvasW: Int, canvasH: Int, ox: Double, oy: Double, scale: Double, preview: Boolean) {
        val hInv = state.hInv ?: return
        val depthOn = preview && state.showingDepth && depthPreviewData != null
        GLES20.glUseProgram(prog)
        bindTex(0, if (depthOn) depthTex else photoTex, uPhoto)
        bindTex(1, if (depthOn) transparentTex else decalTex, uDecal)
        bindTex(2, if (state.occlEnabled && occlData != null) occlTex else whiteTex, uOccl)
        bindTex(3, lightTex, uLight)
        bindTex(4, warpTex, uWarp)
        bindTex(5, foldTex, uFold)
        val wl = warpLut ?: return
        GLES20.glUniform2f(uWarpSize, wl.cols.toFloat(), wl.rows.toFloat())

        GLES20.glUniform2f(uCanvas, canvasW.toFloat(), canvasH.toFloat())
        GLES20.glUniform2f(uImg, state.imgW.toFloat(), state.imgH.toFloat())
        GLES20.glUniform2f(uOffset, ox.toFloat(), oy.toFloat())
        GLES20.glUniform1f(uScale, scale.toFloat())
        // 行主序 → 列主序（与 decal.html 的 toGL 一致）；折角模式上传左子框逆单应
        val m = (state.fold?.leftInv ?: hInv).m
        val col = floatArrayOf(
            m[0].toFloat(), m[3].toFloat(), m[6].toFloat(),
            m[1].toFloat(), m[4].toFloat(), m[7].toFloat(),
            m[2].toFloat(), m[5].toFloat(), m[8].toFloat(),
        )
        GLES20.glUniformMatrix3fv(uHinv, 1, false, col, 0)
        GLES20.glUniform2f(uCenter, state.center.x.toFloat(), state.center.y.toFloat())
        GLES20.glUniform2f(uHalf, state.halfW.toFloat(), state.halfH.toFloat())
        GLES20.glUniform1f(uRot, (state.rot * Math.PI / 180.0).toFloat())
        GLES20.glUniform1f(uShade, state.shade.toFloat())
        GLES20.glUniform1f(uContact, state.contact.toFloat())
        GLES20.glUniform1f(
            uContactPx,
            (4.0 * maxOf(state.imgW, state.imgH) / 1000.0 * scale).toFloat()
        )
        GLES20.glUniform1f(uAnchor, state.anchor.toFloat())
        GLES20.glUniform1i(uBlend, state.blend)

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
        GLES20.glDisableVertexAttribArray(aPos)
    }

    // ---------------------------------------------------------------- 导出

    /**
     * 离屏渲染到最长边 4096 内的 RGBA 纹理并读回 Bitmap（行序翻回上到下）。
     * 只能在 GL 线程调用（Activity 通过 glView.queueEvent 进来）。
     */
    fun exportBitmap(s: DecalState): Bitmap? {
        if (!glReady || !s.hasPhoto || s.hInv == null) return null
        if (photoData == null || decalData == null || lightData == null || warpLut == null) return null

        var w = s.imgW.toInt()
        var h = s.imgH.toInt()
        if (w <= 0 || h <= 0) return null
        val maxD = 4096
        if (maxOf(w, h) > maxD) {
            val f = maxD.toDouble() / maxOf(w, h)
            w = (w * f).toInt()
            h = (h * f).toInt()
        }
        ensureUploads()

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )

        val fbo = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, tex[0], 0
        )
        val st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, fbo, 0)
            GLES20.glDeleteTextures(1, tex, 0)
            return null
        }

        GLES20.glViewport(0, 0, w, h)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glClearColor(0.043f, 0.047f, 0.055f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        drawScene(w, h, 0.0, 0.0, w.toDouble() / s.imgW, preview = false)

        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 1)
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDeleteFramebuffers(1, fbo, 0)
        GLES20.glDeleteTextures(1, tex, 0)

        // glReadPixels 是下往上 → 翻成上往下写进 Bitmap
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val sy = h - 1 - y
            for (x in 0 until w) {
                val i = (sy * w + x) * 4
                val r = buf.get(i).toInt() and 0xFF
                val g = buf.get(i + 1).toInt() and 0xFF
                val b = buf.get(i + 2).toInt() and 0xFF
                px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    companion object {
        const val GL_LINEAR = GLES20.GL_LINEAR
        const val GL_NEAREST = GLES20.GL_NEAREST
    }
}
