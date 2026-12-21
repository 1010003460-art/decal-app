package com.wancai.decal

import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import kotlin.math.roundToInt

/**
 * 界面层：画布（GLSurfaceView）+ 手柄叠加（OverlayView）+ 底部面板。
 * 对应 iOS ContentView.swift。状态全在 DecalState / DecalModel，这里只负责摆放和转发。
 */
class MainActivity : ComponentActivity() {

    companion object {
        private val C_BG = 0xFF111316.toInt()
        private val C_PANEL = 0xFF1B1E23.toInt()
        private val C_CHIP = 0xFF252A31.toInt()
        private val C_LINE = 0xFF2C3138.toInt()
        private val C_DIM = 0xFF8B939F.toInt()
        private val C_ACCENT = 0xFF2FB6C8.toInt()
        private val C_ACCENT_DARK = 0xFF04222A.toInt()
        private val C_CHIP_ON = 0xFF2B3B45.toInt()
        private val C_CHIP_ON_TEXT = 0xFF8FE3F2.toInt()
        private val C_CHIP_ON_LINE = 0xFF3F6A78.toInt()
    }

    private lateinit var state: DecalState
    private lateinit var renderer: DecalRenderer
    private lateinit var model: DecalModel
    private lateinit var glView: GLSurfaceView
    private lateinit var overlay: OverlayView
    private lateinit var emptyView: View
    private lateinit var loadingView: View
    private lateinit var tvLoading: TextView
    private lateinit var pbLoading: ProgressBar
    private lateinit var controlBar: View
    private lateinit var hintView: TextView

    private var sbSize: SeekBar? = null
    private var tvSize: TextView? = null
    private var sbRot: SeekBar? = null
    private var tvRot: TextView? = null
    private var sbShade: SeekBar? = null
    private var tvShade: TextView? = null
    private var sbContact: SeekBar? = null
    private var tvContact: TextView? = null

    private var chipDecal: TextView? = null
    private var chipOccl: TextView? = null
    private var chipDepth: TextView? = null
    private var btnSave: TextView? = null

    private var camUri: Uri? = null
    private var pendingAutoSave = false
    private var pendingDepth = false
    private var pendingOcclProbe = false
    private var pendingOcclOn = false
    /** 探针：首图就绪后切到贴花模式 / 再换一张图（回归「换图后拖不动贴花」）。 */
    private var pendingDecalMode = false
    private var pendingPhoto2: String? = null
    /** 探针：首图就绪后按 "x1,y1,x2,y2,x3,y3,x4,y4" 摆四角。 */
    private var pendingCorners: String? = null
    /** 探针：把深度模型原始输出落盘（files/depth_dump.bin），给离线折角识别原型用。 */
    private var pendingDumpDepth = false
    /** 探针：首图就绪后再换贴图（loadDecal 现在有 busy 守卫，不能和载图同时抢跑）。 */
    private var pendingProbeDecal: String? = null

    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) model.setPhotoFromUri(uri)
    }
    private val pickDecal = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) model.setDecalFromUri(uri)
    }
    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = camUri
        if (ok && u != null) model.setPhotoFromUri(u)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        state = DecalState()
        renderer = DecalRenderer(state, applicationContext)
        model = DecalModel(state, renderer, applicationContext)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_BG)
        }

        val stage = FrameLayout(this)
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
            isClickable = false
        }
        overlay = OverlayView(this, model, state)
        stage.addView(glView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        hintView = TextView(this).apply {
            textSize = 12.5f
            setTextColor(0xFFE3E8EE.toInt())
            gravity = Gravity.CENTER
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            setPadding(dp(18f), dp(10f), dp(18f), dp(6f))
            isClickable = false
        }
        stage.addView(
            hintView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        )

        emptyView = buildEmpty()
        stage.addView(emptyView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 载图进度（相册/拍照/换贴图）：盖在空态与画布之上，加载期间显示阶段 + 百分比
        loadingView = buildLoading()
        stage.addView(
            loadingView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        root.addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        controlBar = buildControlBar()
        root.addView(controlBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        model.onUI = { syncUI() }
        model.onToast = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        model.requestRender = { glView.requestRender() }
        model.exportOnGl = { cb ->
            glView.queueEvent {
                val bmp = renderer.exportBitmap(state)
                glView.requestRender()
                runOnUiThread { cb(bmp) }
            }
        }

        // Debug 探针（对应 iOS 的 -probe-photo 启动参数）：
        //   am start ... --es probe_photo /sdcard/... [--es probe_decal ...] [--ez probe_save true]
        // 走和正常选图完全相同的链路（解码 → 光照场 → 单应 → shader → 导出存相册）。
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            intent.getStringExtra("probe_photo")?.let { path ->
                pendingAutoSave = intent.getBooleanExtra("probe_save", false)
                pendingDepth = intent.getBooleanExtra("probe_depth", false)
                pendingOcclProbe = intent.getBooleanExtra("probe_occl", false)
                pendingOcclOn = intent.getBooleanExtra("probe_occl_on", false)
                pendingDecalMode = intent.getBooleanExtra("probe_decal_mode", false)
                pendingPhoto2 = intent.getStringExtra("probe_photo2")
                pendingCorners = intent.getStringExtra("probe_corners")
                pendingDumpDepth = intent.getBooleanExtra("probe_dump_depth", false)
                model.setPhotoFromFile(path)
            }
            intent.getStringExtra("probe_decal")?.let { path -> pendingProbeDecal = path }
        }

        syncUI()
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
    }

    override fun onPause() {
        super.onPause()
        glView.onPause()
    }

    // ---------------------------------------------------------------- 状态同步

    private fun syncUI() {
        val s = state
        overlay.invalidate()

        val err = renderer.initError
        if (err != null) {
            hintView.text = err
        } else if (s.hasPhoto) {
            hintView.text = when {
                s.mode == Tool.DECAL -> "拖贴花挪位置 · 四个角点也随时能拖"
                s.autoFitted && s.fold != null -> "已按画面折角自动贴合 · 拖角点可微调"
                s.autoFitted -> "已按画面透视自动贴合 · 拖角点可微调"
                else -> "四个角在画面边缘，先拖到你要贴的那个平面上"
            }
        } else {
            hintView.text = ""
        }

        if (model.busy && model.progressLabel.isNotEmpty()) {
            loadingView.visibility = View.VISIBLE
            tvLoading.text = "${model.progressLabel} ${model.progress}%"
            pbLoading.progress = model.progress
        } else {
            loadingView.visibility = View.GONE
        }

        controlBar.visibility = if (s.hasPhoto) View.VISIBLE else View.GONE
        emptyView.visibility = if (s.hasPhoto) View.GONE else View.VISIBLE
        if (!s.hasPhoto) return

        sbSize?.progress = ((s.hu - 0.06) * 100).roundToInt().coerceIn(0, 40)
        tvSize?.text = (s.hu * 100).roundToInt().toString()
        sbRot?.progress = (s.rot.roundToInt() + 60).coerceIn(0, 120)
        tvRot?.text = "${s.rot.roundToInt()}°"
        sbShade?.progress = (s.shade * 100).roundToInt().coerceIn(0, 100)
        tvShade?.text = "${(s.shade * 100).roundToInt()}%"
        sbContact?.progress = (s.contact * 100).roundToInt().coerceIn(0, 100)
        tvContact?.text = "${(s.contact * 100).roundToInt()}%"
        chipDecal?.let { setChipOn(it, s.mode == Tool.DECAL) }
        chipOccl?.let { setChipOn(it, s.occlEnabled) }
        chipDepth?.let { setChipOn(it, s.showingDepth) }
        btnSave?.text = if (model.busy) "…" else "保存"

        if (pendingOcclProbe && !model.busy) {
            pendingOcclProbe = false
            model.setProbeOcclusion()
        }
        pendingProbeDecal?.let { path ->
            if (!model.busy) {
                pendingProbeDecal = null
                model.setDecalFromFile(path)
            }
        }
        if (pendingOcclOn && !model.busy) {
            pendingOcclOn = false
            model.toggleOcclusion()
        }
        if (pendingDecalMode && !model.busy) {
            pendingDecalMode = false
            model.setMode(Tool.DECAL)
        }
        if (pendingCorners != null && !model.busy) {
            val raw = pendingCorners!!
            pendingCorners = null
            val v = raw.split(",").mapNotNull { it.trim().toDoubleOrNull() }
            if (v.size == 8) {
                model.setProbeCorners(listOf(
                    com.wancai.decal.shared.Pt(v[0], v[1]),
                    com.wancai.decal.shared.Pt(v[2], v[3]),
                    com.wancai.decal.shared.Pt(v[4], v[5]),
                    com.wancai.decal.shared.Pt(v[6], v[7]),
                ))
            }
        }
        if (pendingPhoto2 != null && !model.busy) {
            val p2 = pendingPhoto2!!
            pendingPhoto2 = null
            model.setPhotoFromFile(p2)
        }
        if (pendingDepth && !model.busy) {
            pendingDepth = false
            model.toggleDepth()
        }
        if (pendingDumpDepth && !model.busy) {
            pendingDumpDepth = false
            val d = state.depth
            if (d != null) try {
                java.io.DataOutputStream(
                    java.io.FileOutputStream(java.io.File(filesDir, "depth_dump.bin"))
                ).use { o ->
                    o.writeInt(d.width)
                    o.writeInt(d.height)
                    for (v in d.values) o.writeFloat(v)
                }
                android.util.Log.i("Decal", "depth dumped ${d.width}x${d.height}")
            } catch (e: Exception) {
                android.util.Log.w("Decal", "depth dump failed", e)
            }
        }
        if (pendingAutoSave && !model.busy) {
            pendingAutoSave = false
            controlBar.postDelayed({ model.exportAndSave() }, 400)
        }
    }

    // ---------------------------------------------------------------- 空态

    private fun buildLoading(): View {
        // 整块遮罩（挡点击 + 压暗底下的空态文案，免得文字透出来跟进度条叠在一起）
        val scrim = FrameLayout(this).apply {
            background = android.graphics.drawable.ColorDrawable(0x99000000.toInt())
            isClickable = true
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = roundRect(0xFF1B1E23.toInt(), C_LINE, 12f)
            setPadding(dp(20f), dp(16f), dp(20f), dp(16f))
        }
        tvLoading = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        box.addView(tvLoading)
        pbLoading = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(C_ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(C_LINE)
        }
        box.addView(pbLoading, LinearLayout.LayoutParams(dp(200f), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10f)
        })
        scrim.addView(
            box,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        )
        return scrim
    }

    private fun buildEmpty(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(26f), dp(26f), dp(26f), dp(26f))
        }
        box.addView(TextView(this).apply {
            text = "▣"; textSize = 38f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); alpha = 0.85f
        })
        box.addView(TextView(this).apply {
            text = "选一张有平面的照片"; textSize = 17f
            setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12f)
        })
        box.addView(TextView(this).apply {
            text = "墙、海报、包装、纸箱、屏幕都行。\n把四个角拖到那个平面的四个角上，再贴。"
            textSize = 13f; setTextColor(C_DIM); gravity = Gravity.CENTER
            setLineSpacing(dp(4f).toFloat(), 1f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10f)
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val pick = TextView(this).apply {
            text = "选择照片"; textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(C_ACCENT_DARK)
            background = roundRect(C_ACCENT, null, 10f)
            setPadding(dp(26f), dp(12f), dp(26f), dp(12f))
            isClickable = true
            setOnClickListener {
                pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }
        row.addView(pick)

        val cam = TextView(this).apply {
            text = "拍一张"; textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = roundRect(Color.TRANSPARENT, C_LINE, 10f)
            setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
            isClickable = true
            setOnClickListener { openCamera() }
        }
        row.addView(cam, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(10f)
        })

        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16f)
        })
        return box
    }

    // ---------------------------------------------------------------- 面板

    private fun buildControlBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C_PANEL)
            setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
        }

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(
            buildSlider("大小", 40, 30, { p -> model.setHu(0.06 + p * 0.01) }) { b, l ->
                sbSize = b; tvSize = l
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10f) }
        )
        row1.addView(
            buildSlider("旋转", 120, 60, { p -> model.setRot((p - 60).toDouble()) }) { b, l ->
                sbRot = b; tvRot = l
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        bar.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(
            buildSlider("表面融合", 100, 75, { p -> model.setShade(p / 100.0) }) { b, l ->
                sbShade = b; tvShade = l
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(10f) }
        )
        row2.addView(
            buildSlider("接触阴影", 100, 0, { p -> model.setContact(p / 100.0) }) { b, l ->
                sbContact = b; tvContact = l
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        bar.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4f)
        })

        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6f), 0, 0)
        }
        row3.addView(makeChip("照片") {
            pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }, chipParams())
        row3.addView(makeChip("拍") { openCamera() }, chipParams())
        row3.addView(makeChip("贴图") {
            pickDecal.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }, chipParams())
        row3.addView(makeChip("重置") { model.reset() }, chipParams())
        bar.addView(row3)

        val row4 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val decal = makeChip("贴花") {
            model.setMode(if (state.mode == Tool.DECAL) Tool.CORNER else Tool.DECAL)
        }
        chipDecal = decal
        row4.addView(decal, chipParams())
        val occlChip = makeChip("遮挡") { model.toggleOcclusion() }
        chipOccl = occlChip
        row4.addView(occlChip, chipParams())
        val depthChip = makeChip("深度") { model.toggleDepth() }
        chipDepth = depthChip
        row4.addView(depthChip, chipParams())

        btnSave = TextView(this).apply {
            text = "保存"; textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(C_ACCENT_DARK)
            background = roundRect(C_ACCENT, null, 9f)
            isClickable = true
            setOnClickListener { model.exportAndSave() }
        }
        row4.addView(btnSave, chipParams())
        bar.addView(row4)

        return bar
    }

    private fun chipParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, dp(44f), 1f).apply {
            leftMargin = dp(2f); rightMargin = dp(2f)
        }

    private fun buildSlider(
        title: String,
        max: Int,
        init: Int,
        onProgress: (Int) -> Unit,
        onMount: (SeekBar, TextView) -> Unit,
    ): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val t = TextView(this).apply { text = title; textSize = 11f; setTextColor(C_DIM) }
        val v = TextView(this).apply { textSize = 11f; setTextColor(Color.WHITE) }
        row.addView(t)
        row.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(4f); gravity = Gravity.END
        })
        val sb = SeekBar(this).apply {
            this.max = max
            progress = init
            progressTintList = ColorStateList.valueOf(C_ACCENT)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    if (fromUser) onProgress(p)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        box.addView(row)
        box.addView(sb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        onMount(sb, v)
        return box
    }

    private fun makeChip(text: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = roundRect(C_CHIP, C_LINE, 9f)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun setChipOn(tv: TextView, on: Boolean) {
        tv.background = roundRect(
            if (on) C_CHIP_ON else C_CHIP,
            if (on) C_CHIP_ON_LINE else C_LINE,
            9f
        )
        tv.setTextColor(if (on) C_CHIP_ON_TEXT else Color.WHITE)
    }

    // ---------------------------------------------------------------- 选图 / 拍照

    private fun openCamera() {
        try {
            val f = File(cacheDir, "cam_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            camUri = uri
            takePicture.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(this, "这台设备没有可用相机", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- 小工具

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundRect(bg: Int, stroke: Int?, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(bg)
            if (stroke != null) setStroke(dp(1f), stroke)
        }
}
