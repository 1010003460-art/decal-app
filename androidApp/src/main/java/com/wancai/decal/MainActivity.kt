package com.wancai.decal

import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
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
    private var chipBlack: TextView? = null
    private var chipBlend: TextView? = null
    private var chipText: TextView? = null
    private var btnSave: TextView? = null

    /** 检查更新/下载中，防重复点。 */
    private var updateBusy = false
    private var updateDownloading = false
    /** 下载完但还没拿到「安装未知应用」权限：记住安装包，授权回来直接拉起安装器（不用重新下 100MB）。 */
    private var pendingInstallApk: File? = null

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
    /** 探针：首图就绪后设置贴花尺寸 hu（>0 才生效），用于让大留白竖图的人脸能完整入框。 */
    private var pendingHu = -1f
    /** 探针：首图就绪后再换贴图（loadDecal 现在有 busy 守卫，不能和载图同时抢跑）。 */
    private var pendingProbeDecal: String? = null
    /** 探针：首图就绪后直接应用一张渐变填充 + 渐变描边的文字贴花（验渲染/着色/导出）。 */
    private var pendingText = false
    /** 探针：首图就绪后设「表面融合」强度（0..1），用于 0% vs 100% 导出对比。 */
    private var pendingShade: String? = null
    /** 探针：把当前 LUT（cols/rows/RGBA floats）写到 files/warp_dump.bin，供与 Python 逐格对拍。 */
    private var pendingDumpWarp = false
    /** 探针：对指定图片跑人脸网格并落盘（files/face_landmarks.json），给离线形变原型用。 */
    private var pendingFaceDump: String? = null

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
    /** 从「安装未知应用」授权页回来：拿到权限就直接装刚才下好的包，不用再下一次。 */
    private val requestInstallPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val apk = pendingInstallApk
        val can = packageManager.canRequestPackageInstalls()
        Log.i("Decal", "update install permission result can=$can apk=${apk?.name}")
        if (apk != null && can) {
            pendingInstallApk = null
            installApk(apk)
        } else if (apk != null) {
            pendingInstallApk = null
            Toast.makeText(this, "未开启「允许来自此来源的应用」，安装已取消", Toast.LENGTH_LONG).show()
        }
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
                pendingHu = intent.getFloatExtra("probe_hu", -1f)
                pendingOcclProbe = intent.getBooleanExtra("probe_occl", false)
                pendingOcclOn = intent.getBooleanExtra("probe_occl_on", false)
                pendingDecalMode = intent.getBooleanExtra("probe_decal_mode", false)
                pendingPhoto2 = intent.getStringExtra("probe_photo2")
                pendingCorners = intent.getStringExtra("probe_corners")
                pendingDumpDepth = intent.getBooleanExtra("probe_dump_depth", false)
                pendingText = intent.getBooleanExtra("probe_text", false)
                pendingShade = intent.getStringExtra("probe_shade")
                pendingDumpWarp = intent.getBooleanExtra("probe_dump_warp", false)
                model.setPhotoFromFile(path)
            }
            intent.getStringExtra("probe_decal")?.let { path -> pendingProbeDecal = path }
            pendingFaceDump = intent.getStringExtra("probe_face_dump")
            // 检查更新探针：--es probe_update_url http://10.0.2.2:8765/ --ez probe_update true
            intent.getStringExtra("probe_update_url")?.let { u -> ApkUpdater.setBaseUrl(this, u) }
            if (intent.getBooleanExtra("probe_update", false)) {
                root.postDelayed({ checkUpdate() }, 400)
            }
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

        pendingFaceDump?.let { path ->
            pendingFaceDump = null
            Thread {
                try {
                    val bmp = android.graphics.BitmapFactory.decodeFile(path)
                        ?: throw IllegalArgumentException("decode failed: $path")
                    val fm = FaceMesh(this)
                    val faces = fm.detect(bmp)
                    val root = org.json.JSONObject()
                    root.put("width", bmp.width)
                    root.put("height", bmp.height)
                    root.put("available", fm.isAvailable)
                    val arr = org.json.JSONArray()
                    faces?.forEach { fc ->
                        val fo = org.json.JSONObject()
                        val pts = org.json.JSONArray()
                        for (i in 0 until FaceMesh.N_LANDMARKS) {
                            val p = org.json.JSONArray()
                            for (k in 0 until 3) {
                                val v = fc.pts[i * 3 + k].toDouble()
                                p.put(Math.round(v * 1e5) / 1e5)
                            }
                            pts.put(p)
                        }
                        fo.put("pts", pts)
                        fc.matrix?.let { m -> fo.put("matrix", org.json.JSONArray(m.toList())) }
                        arr.put(fo)
                    }
                    root.put("faces", arr)
                    java.io.File(filesDir, "face_landmarks.json")
                        .writeText(root.toString(), Charsets.UTF_8)
                    android.util.Log.i("Decal", "face dump ok: faces=${faces?.size ?: -1} ${bmp.width}x${bmp.height}")
                } catch (e: Exception) {
                    android.util.Log.w("Decal", "face dump failed", e)
                }
            }.start()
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
        chipBlack?.let { setChipOn(it, s.decalBlackRemoved) }
        chipBlend?.let { setChipOn(it, s.blend != 0) }
        chipText?.let { setChipOn(it, s.decalIsText) }
        btnSave?.text = if (model.busy) "…" else "保存"

        if (pendingText && !model.busy && s.hasPhoto) {
            pendingText = false
            val st = TextDecalStyle().apply {
                text = "贴花"
                fillMode = TextDecalStyle.FILL_GRADIENT
                fillColor = 0xFFFFD166.toInt()
                fillColor2 = 0xFFFF3D7F.toInt()
                fillAngle = 90f
                strokeMode = TextDecalStyle.STROKE_GRADIENT
                strokeColor = 0xFF7CF5FF.toInt()
                strokeColor2 = 0xFF7C5CFF.toInt()
                strokeAngle = 90f
                strokeWidth = 10f
            }
            model.applyTextDecal(st)
        }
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
        if (pendingHu > 0f && !model.busy) {
            val v = pendingHu.toDouble()
            pendingHu = -1f
            model.setHu(v)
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
        pendingShade?.let { raw ->
            if (!model.busy) {
                pendingShade = null
                val v = raw.toDoubleOrNull()
                if (v != null) {
                    model.setShade(v)
                    android.util.Log.i("Decal", "probe shade=${state.shade}")
                }
            }
        }
        if (pendingDumpWarp && !model.busy) {
            pendingDumpWarp = false
            val l = renderer.warpLut
            if (l != null) try {
                java.io.DataOutputStream(
                    java.io.FileOutputStream(java.io.File(filesDir, "warp_dump.bin"))
                ).use { o ->
                    o.writeInt(l.cols)
                    o.writeInt(l.rows)
                    for (v in l.rgba) o.writeFloat(v)
                }
                android.util.Log.i(
                    "Decal", "warp dumped ${l.cols}x${l.rows} bytes=${l.rgba.size * 4}"
                )
            } catch (e: Exception) {
                android.util.Log.w("Decal", "warp dump failed", e)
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
        // 空态页也能检查更新：显示当前版本，点一下就走检查更新
        box.addView(TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) · 检查更新"
            textSize = 12.5f
            setTextColor(C_ACCENT)
            gravity = Gravity.CENTER
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            isClickable = true
            setOnClickListener { checkUpdate() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12f)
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
        row3.addView(makeChip("更新") { checkUpdate() }, chipParams())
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
        val blendChip = makeChip("混合") { chooseBlend() }
        chipBlend = blendChip
        row4.addView(blendChip, chipParams())
        val blackChip = makeChip("去黑") { model.toggleBlackBg() }
        chipBlack = blackChip
        row4.addView(blackChip, chipParams())
        val textChip = makeChip("文字") { openTextDialog() }
        chipText = textChip
        row4.addView(textChip, chipParams())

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

    /** 打开「文字」编辑对话框（文字 + 填充颜色/渐变 + 描边颜色/渐变），应用后替换贴花。 */
    private fun openTextDialog() {
        TextDecalDialog(this, model.textStyle) { st ->
            model.applyTextDecal(st)
        }.show()
    }

    private fun chooseBlend() {
        val names = com.wancai.decal.shared.BlendModes.NAMES.toTypedArray()
        val cur = state.blend.coerceIn(0, names.size - 1)
        AlertDialog.Builder(this)
            .setTitle("图层混合模式（当前：${names[cur]}）")
            .setSingleChoiceItems(names, cur) { d, which ->
                model.setBlend(which)
                Toast.makeText(this, "混合模式：${names[which]}", Toast.LENGTH_SHORT).show()
                d.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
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

    // ---------------------------------------------------------------- 检查更新

    private fun checkUpdate() {
        if (updateBusy) return
        updateBusy = true
        val initialBase = ApkUpdater.baseUrl(this)
        Log.i("Decal", "update check $initialBase")
        Toast.makeText(this, "正在检查更新…", Toast.LENGTH_SHORT).show()
        Thread {
            var base = initialBase
            var autoFound = false
            val info = try {
                try {
                    ApkUpdater.fetchManifest(base)
                } catch (e: Exception) {
                    Log.w("Decal", "update direct failed: ${e.javaClass.simpleName}: ${e.message}")
                    // 电脑换了 Wi-Fi / IP 变化时，广播自动找局域网里的更新服务并记住新地址
                    val found = ApkUpdater.discover()
                    if (found != null) {
                        Log.i("Decal", "update server auto-discovered: $found")
                        base = found
                        autoFound = true
                        ApkUpdater.setBaseUrl(this, found)
                        ApkUpdater.fetchManifest(base)
                    } else {
                        throw e
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    updateBusy = false
                    Log.w("Decal", "update check failed: ${e.javaClass.simpleName}: ${e.message}")
                    val myIp = ApkUpdater.localIpv4().ifBlank { "未知" }
                    AlertDialog.Builder(this)
                        .setTitle("检查更新失败")
                        .setMessage("连不上更新服务器：\n$base\n${e.message ?: e.javaClass.simpleName}\n\n手机 IP：$myIp\n已自动搜索局域网更新服务但没找到。\n请确认手机和电脑连在同一个 Wi-Fi，且电脑上的更新服务在运行（发布脚本会自动启动）。")
                        .setPositiveButton("确定", null)
                        .setNeutralButton("服务器地址") { _, _ -> editServerUrl() }
                        .show()
                }
                return@Thread
            }
            runOnUiThread {
                updateBusy = false
                val tag = if (autoFound) "（自动发现）" else ""
                Log.i("Decal", "update latest=${info.versionCode} current=${BuildConfig.VERSION_CODE} name=${info.versionName} base=$base auto=$autoFound")
                if (info.versionCode > BuildConfig.VERSION_CODE) {
                    val mb = if (info.size > 0) "%.1f MB".format(info.size / 1048576.0) else "未知"
                    AlertDialog.Builder(this)
                        .setTitle("发现新版本 v${info.versionName} · build ${info.versionCode}")
                        .setMessage(
                            "当前版本 v${BuildConfig.VERSION_NAME} · build ${BuildConfig.VERSION_CODE}\n" +
                                "安装包大小 $mb\n\n" +
                                info.notes.ifBlank { "（无更新说明）" } +
                                "\n\n更新服务器：$base$tag"
                        )
                        .setPositiveButton("立即下载") { _, _ -> startUpdateDownload(info) }
                        .setNegativeButton("稍后", null)
                        .setNeutralButton("服务器地址") { _, _ -> editServerUrl() }
                        .show()
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("已是最新版本")
                        .setMessage("当前 v${BuildConfig.VERSION_NAME} · build ${BuildConfig.VERSION_CODE}\n更新服务器：$base$tag")
                        .setPositiveButton("确定", null)
                        .setNeutralButton("服务器地址") { _, _ -> editServerUrl() }
                        .show()
                }
            }
        }.start()
    }

    private fun startUpdateDownload(info: UpdateInfo) {
        if (updateDownloading) return
        updateDownloading = true
        val dest = File(cacheDir, "update.apk")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22f), dp(8f), dp(22f), dp(4f))
        }
        val tv = TextView(this).apply { text = "准备下载…"; textSize = 13f; setTextColor(C_DIM) }
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(C_ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(C_LINE)
        }
        box.addView(tv)
        box.addView(pb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10f)
        })
        val dlg = AlertDialog.Builder(this)
            .setTitle("正在下载更新 v${info.versionName} · build ${info.versionCode}")
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("取消", null)
            .create()
        dlg.show()
        var cancelled = false
        dlg.getButton(DialogInterface.BUTTON_NEGATIVE)?.setOnClickListener {
            cancelled = true
            updateDownloading = false
            dlg.dismiss()
        }
        Log.i("Decal", "update download ${info.apkUrl} -> ${dest.absolutePath}")
        Thread {
            try {
                ApkUpdater.download(info, dest) { done, total ->
                    if (cancelled) throw RuntimeException("已取消")
                    val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                    runOnUiThread {
                        if (dlg.isShowing) {
                            pb.progress = pct
                            tv.text = if (total > 0) {
                                "%.1f / %.1f MB · %d%%".format(done / 1048576.0, total / 1048576.0, pct)
                            } else {
                                "%.1f MB".format(done / 1048576.0)
                            }
                        }
                    }
                }
                runOnUiThread {
                    updateDownloading = false
                    if (dlg.isShowing) dlg.dismiss()
                    Log.i("Decal", "update download done ${dest.length()}B")
                    installApk(dest)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    updateDownloading = false
                    if (dlg.isShowing) dlg.dismiss()
                    Log.w("Decal", "update download failed: ${e.message}")
                    if (!cancelled) {
                        AlertDialog.Builder(this)
                            .setTitle("下载更新失败")
                            .setMessage(e.message ?: e.javaClass.simpleName)
                            .setPositiveButton("确定", null)
                            .show()
                    }
                }
            }
        }.start()
    }

    /** 拉起系统安装器；没给「安装未知应用」权限时先跳到授权页。 */
    private fun installApk(apk: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            pendingInstallApk = apk
            Toast.makeText(this, "请打开「允许来自此来源的应用」，返回后会自动继续安装", Toast.LENGTH_LONG).show()
            try {
                requestInstallPermission.launch(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                Log.w("Decal", "open unknown-source settings failed: ${e.message}")
                Toast.makeText(this, "打不开授权页，请到系统设置里允许本应用安装未知应用", Toast.LENGTH_LONG).show()
            }
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
            val it = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            Log.i("Decal", "update install $uri")
            startActivity(it)
        } catch (e: Exception) {
            Log.w("Decal", "update install failed: ${e.message}")
            Toast.makeText(this, "拉起安装器失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun editServerUrl() {
        val et = EditText(this).apply {
            setText(ApkUpdater.baseUrl(this@MainActivity))
            hint = "http://192.168.1.10:8765/"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(22f), dp(8f), dp(22f), 0)
            addView(et)
        }
        AlertDialog.Builder(this)
            .setTitle("更新服务器地址")
            .setMessage("一般留空不用管：连不上时 App 会自动在局域网搜索。也可手填电脑的地址，如 http://192.168.5.3:8765/")
            .setView(box)
            .setPositiveButton("保存并检查") { _, _ ->
                val v = et.text.toString().trim()
                if (v.isNotEmpty()) ApkUpdater.setBaseUrl(this, v)
                checkUpdate()
            }
            .setNeutralButton("自动发现") { _, _ ->
                Toast.makeText(this, "正在搜索电脑上的更新服务…", Toast.LENGTH_SHORT).show()
                Thread {
                    val found = ApkUpdater.discover()
                    runOnUiThread {
                        if (found != null) {
                            Toast.makeText(this, "已找到：$found", Toast.LENGTH_SHORT).show()
                            ApkUpdater.setBaseUrl(this, found)
                            checkUpdate()
                        } else {
                            Toast.makeText(this, "没找到更新服务，请确认手机和电脑连在同一个 Wi-Fi", Toast.LENGTH_LONG).show()
                        }
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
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
