package com.wancai.decal

import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.wancai.decal.shared.Bg
import com.wancai.decal.shared.BgKind
import com.wancai.decal.shared.DecalDoc
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * 主界面：按 output/ui-redesign.html 落地。
 * 顶栏（返回/标题/撤销重做/按住看原图/更多/导出）+ 缩放条 + 舞台（Canvas 文档绘制 + 手柄叠加 + 提示胶囊 + 圆形鼠标盘）
 * + 底部工具坞（图层/调整/效果/文字 + 完成）+ 浮动抽屉 SheetHost + 弹出菜单 + 新建项目/我的/说明页 + Toast。
 */
class MainActivity : ComponentActivity() {

    private lateinit var state: DecalState
    private lateinit var renderer: DecalRenderer
    private lateinit var model: DecalModel
    private lateinit var ctrl: EditorController

    private lateinit var root: FrameLayout
    private lateinit var stage: FrameLayout
    private lateinit var canvasView: LayerCanvasView
    private lateinit var overlay: OverlayView
    private lateinit var disc: MouseDiscView
    private lateinit var hintPill: TextView
    private lateinit var sheet: SheetHost
    private lateinit var createScreen: CreateScreen
    private lateinit var mineScreen: MineScreen
    private lateinit var authScreen: AuthScreen
    private lateinit var guide: GuideScreen

    private lateinit var undoBtn: IconView
    private lateinit var redoBtn: IconView
    private lateinit var moreBtn: IconView
    private lateinit var eyeBtn: IconView
    private lateinit var exportTop: TextView
    private lateinit var fitPill: TextView
    private lateinit var zoomSeek: SeekBar
    private lateinit var zoomVal: TextView

    private lateinit var menuScrim: View
    private lateinit var discMenu: LinearLayout
    private lateinit var moreMenu: LinearLayout
    private lateinit var moreCanvasK: TextView
    private lateinit var toastTv: TextView

    private data class DockEntry(val tab: String, val item: LinearLayout, val icon: IconView, val label: TextView, val indicator: View)
    private val dockEntries = ArrayList<DockEntry>()

    private var sheetHeightPx = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable {
        toastTv.animate().alpha(0f).setDuration(220).withEndAction {
            if (toastTv.alpha <= 0.01f) toastTv.visibility = View.INVISIBLE
        }.start()
    }

    // ---------------------------------------------------------------- 选图 / 更新权限

    private val pickImages = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(5)) { uris ->
        if (uris.isNotEmpty()) ctrl.addImagesAsync(uris)
    }

    private var updateBusy = false
    private var updateDownloading = false
    private var pendingInstallApk: File? = null
    private val updateExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var destroyed = false
    private var cancelUpdateDownload: (() -> Unit)? = null

    /** 后台更新线程回主线程前先确认 Activity 还活着，避免销毁后弹窗 / 泄漏。 */
    private fun runOnUiIfAlive(block: () -> Unit) {
        mainHandler.post {
            if (!destroyed && !isFinishing && !isDestroyed) block()
        }
    }

    private val requestInstallPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val apk = pendingInstallApk
        val can = packageManager.canRequestPackageInstalls()
        if (apk != null && can) {
            pendingInstallApk = null
            installApk(apk)
        } else if (apk != null) {
            pendingInstallApk = null
            Toast.makeText(this, "未开启「允许来自此来源的应用」，安装已取消", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- 回调

    private val sheetCb = object : SheetHost.Callbacks {
        override fun onPickImages() {
            if (ctrl.doc.imageCount() >= DecalDoc.Prefs.IMAGE_LIMIT) {
                showToast("最多 ${DecalDoc.Prefs.IMAGE_LIMIT} 张图片 · 先删除已有图片")
                return
            }
            try {
                pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            } catch (e: Exception) {
                showToast("无法打开相册：${e.message ?: e.javaClass.simpleName}")
            }
        }

        override fun onSheetGeometry(heightPx: Int, visible: Boolean) = this@MainActivity.onSheetGeometry(heightPx, visible)
        override fun onToast(msg: String) { showToast(msg) }
        override fun onRequestClose() { sheet.close() }
    }

    private val mineCb = object : MineScreen.Callbacks {
        override fun onCloseMine() { mineScreen.close() }
        override fun onOpenAuth() { authScreen.open() }
        override fun onDefaultCanvas() {
            mineScreen.close()
            createScreen.open(
                ctrl.projectW, ctrl.projectH,
                "选择画布尺寸后点「创建画布」即可应用；新建将清空画布内容（空白画布）。"
            )
            showToast("选择画布尺寸后点「创建画布」即可应用")
        }
        override fun onGuide() { mineScreen.close(); guide.open() }
        override fun onCheckUpdate() { checkUpdate() }
        override fun onToast(msg: String) { showToast(msg) }
        override fun onApplyDefaultBg(v: String) {
            when (v) {
                "scene" -> ctrl.setBg(Bg(BgKind.SCENE, "场景照片"))
                "solid" -> ctrl.setBg(Bg(BgKind.SOLID, "白色", 0xFFFFFFFFL))
                else -> ctrl.clearBg()
            }
        }
        override fun onSetOccl(on: Boolean) { ctrl.setOcclusion(on) }
        override fun onSetDepth(on: Boolean) { ctrl.setDepthPreview(on) }
        override fun onSetBlack(on: Boolean) { ctrl.setBlackRemoval(on) }
        override fun onStateChanged() { refreshAllUi() }
        override fun onRefreshPro(report: (String) -> Unit) { syncProFromCloud(report) }
        override fun onEntitlementChanged() {
            if (::mineScreen.isInitialized) mineScreen.sync()
            if (::sheet.isInitialized) sheet.refresh()
            refreshAllUi()
        }
    }

    // ---------------------------------------------------------------- 云端 Pro 权益

    private fun clearProCache() {
        val p = ctrl.prefs
        if (!p.pro && !p.proLifetime && p.proExpiresAt == 0L) return
        ctrl.updatePrefs(p.copy(pro = false, proLifetime = false, proExpiresAt = 0L, plan = "year"))
        if (::mineScreen.isInitialized) mineScreen.sync()
        if (::sheet.isInitialized) sheet.refresh()
    }

    private fun applyProEntitlement(ent: CloudPro.Entitlement?) {
        val active = ent?.active() == true
        val p = ctrl.prefs
        val lifetime = active && ent?.lifetime == true
        ctrl.updatePrefs(
            p.copy(
                pro = active,
                plan = if (active) (ent?.planKey?.ifEmpty { null } ?: p.plan) else p.plan,
                proLifetime = lifetime,
                proExpiresAt = if (active && !lifetime) (ent?.expiresAtMs ?: 0L) else 0L,
            )
        )
        if (::mineScreen.isInitialized) mineScreen.sync()
        if (::sheet.isInitialized) sheet.refresh()
    }

    private fun formatProDate(ms: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(ms))

    /** 从云端同步当前账号 Pro 权益；report 文案用于「恢复购买 / 同步权益」与登录后提示。 */
    private fun syncProFromCloud(report: ((String) -> Unit)? = null) {
        if (!CloudAuth.isLoggedIn(this)) {
            clearProCache()
            report?.invoke("未登录账号，无法同步 Pro 权益")
            return
        }
        CloudPro.fetchEntitlement(this) { ent, err ->
            if (ent == null) {
                report?.invoke(err ?: "会员权益同步失败，请稍后重试")
                if (::mineScreen.isInitialized) mineScreen.sync()
                return@fetchEntitlement
            }
            applyProEntitlement(ent)
            report?.invoke(
                when {
                    ent.lifetime -> "已同步 Pro 权益 · 永久有效"
                    ent.active() -> "已同步 Pro 权益 · 有效期至 ${formatProDate(ent.expiresAtMs ?: 0L)}"
                    else -> "当前账号未开通 Pro · 可用兑换码开通"
                }
            )
        }
    }

    // ---------------------------------------------------------------- 生命周期

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = UI.BG
        window.navigationBarColor = UI.BG

        state = DecalState()
        renderer = DecalRenderer(state, applicationContext)
        model = DecalModel(state, renderer, applicationContext)
        ctrl = EditorController(applicationContext, model)

        buildUi()
        wireController()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    ::guide.isInitialized && guide.visibility == View.VISIBLE -> guide.close()
                    ::authScreen.isInitialized && authScreen.isOpen() -> authScreen.close()
                    moreMenu.visibility == View.VISIBLE || discMenu.visibility == View.VISIBLE -> closeMenus()
                    mineScreen.visibility == View.VISIBLE -> mineScreen.close()
                    createScreen.visibility == View.VISIBLE -> {
                        if (ctrl.projectCreated) createScreen.close() else showToast("先创建画布，再开始创作")
                    }
                    sheet.isOpen -> sheet.close()
                    else -> finish()
                }
            }
        })

        root.post {
            sheet.show("adjust", true)
            if (!ctrl.projectCreated) {
                createScreen.open(ctrl.projectW, ctrl.projectH)
            }
            refreshAllUi()
            // 恢复云端登录态：会话临近过期自动续期，失效则清为游客
            val wasLogged = ctrl.prefs.logged
            CloudAuth.refreshIfNeeded(applicationContext) {
                val nowLogged = CloudAuth.isLoggedIn(this)
                if (wasLogged != nowLogged) ctrl.updatePrefs(ctrl.prefs.copy(logged = nowLogged))
                if (nowLogged) {
                    if (::mineScreen.isInitialized) mineScreen.sync()
                    syncProFromCloud()
                } else {
                    clearProCache()
                    if (::mineScreen.isInitialized) mineScreen.sync()
                }
            }
        }

        // 兼容旧探针：启动即检查更新
        if (BuildConfig.DEBUG) {
            intent?.getStringExtra("probe_photo")?.let { path ->
                root.post { model.setPhotoFromFile(path) }
            }
            // 导入图片图层探针（与「图层 → + 添加图片」同一入口）：content:// 或 file:// 均可；
            // probe_layer_image2 为第二张，按导入顺序（第一张在最上层）
            val probeLayers = listOfNotNull(
                intent?.getStringExtra("probe_layer_image"),
                intent?.getStringExtra("probe_layer_image2"),
                intent?.getStringExtra("probe_layer_image3"),
            )
            if (probeLayers.isNotEmpty()) {
                root.post { ctrl.addImagesAsync(probeLayers.map { Uri.parse(it) }) }
            }
        }
        runCatching {
            val probeUrl = intent?.getStringExtra("probe_update_url")
            if (!probeUrl.isNullOrBlank()) {
                ApkUpdater.setBaseUrl(this, probeUrl)
                root.postDelayed({ checkUpdate() }, 400)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (::ctrl.isInitialized && ctrl.comparing) { ctrl.setComparing(false); updateHint() }
    }

    override fun onDestroy() {
        destroyed = true
        cancelUpdateDownload?.invoke()
        updateExecutor.shutdownNow()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ================================================================ 界面搭建

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(UI.BG) }
        setContentView(root)

        // Android 15+ 强制 edge-to-edge：统一给根容器让出状态栏 / 导航栏 / 挖孔安全区
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val mainCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(mainCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        mainCol.addView(buildTopBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        mainCol.addView(buildZoomBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 舞台
        stage = FrameLayout(this).apply {
            setBackgroundColor(UI.BG)
            clipChildren = false
            clipToPadding = false
        }
        mainCol.addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        canvasView = LayerCanvasView(this, ctrl)
        stage.addView(canvasView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay = OverlayView(this, ctrl)
        stage.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        hintPill = tv("", 10.5f, 0xFFDCEBF6.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
            background = roundBg(0xA60A0D13.toInt(), 0x1CFFFFFF, 1f, 999f, this@MainActivity)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            isClickable = false
        }
        stage.addView(hintPill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(10f)
        })

        disc = MouseDiscView(this, ctrl)
        stage.addView(disc)

        mainCol.addView(buildDock(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(74f)))

        // 浮动抽屉：绝对定位在工具坞上方，不挤压画布
        sheet = SheetHost(this, ctrl, sheetCb)
        root.addView(sheet, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = dp(8f)
            rightMargin = dp(8f)
            bottomMargin = dp(80f)
        })
        sheet.translationZ = dp(14f).toFloat()

        // 弹出菜单（遮罩 + 圆盘右键菜单 + 更多菜单）
        menuScrim = View(this).apply {
            setBackgroundColor(0x26000000)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeMenus() }
        }
        root.addView(menuScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        menuScrim.translationZ = dp(15f).toFloat()

        discMenu = buildDiscMenu()
        root.addView(discMenu, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(12f); topMargin = dp(80f)
        })
        discMenu.visibility = View.GONE

        moreMenu = buildMoreMenu()
        root.addView(moreMenu, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(12f); topMargin = dp(80f)
        })
        moreMenu.visibility = View.GONE

        // 覆盖层：新建项目 / 我的 / 说明（z 序高于抽屉与弹出菜单）
        createScreen = CreateScreen(this, { w, h -> onCreateProject(w, h) }, { openMine() })
        root.addView(createScreen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        createScreen.translationZ = dp(30f).toFloat()

        mineScreen = MineScreen(this, ctrl, mineCb)
        root.addView(mineScreen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        mineScreen.translationZ = dp(32f).toFloat()

        authScreen = AuthScreen(this, object : AuthScreen.Callbacks {
            override fun onClose() { authScreen.close() }
            override fun onLoggedIn() {
                ctrl.updatePrefs(ctrl.prefs.copy(logged = true))
                authScreen.close()
                if (::mineScreen.isInitialized) mineScreen.sync()
                showToast("登录成功 · 已绑定手机号账号")
                syncProFromCloud { msg ->
                    if (ctrl.isProActive()) showToast("登录成功 · $msg")
                }
            }
        })
        root.addView(authScreen, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        authScreen.translationZ = dp(34f).toFloat()

        guide = GuideScreen(this)
        root.addView(guide, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        guide.translationZ = dp(40f).toFloat()

        toastTv = tv("", 11.5f, 0xFFF2F6FB.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            background = roundBg(0xF21A1F2A.toInt(), 0x24FFFFFF, 1f, 999f, this@MainActivity)
            alpha = 0f
            visibility = View.INVISIBLE
        }
        root.addView(toastTv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(136f)
        })
        toastTv.translationZ = dp(50f).toFloat()
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6f), dp(2f), dp(8f), dp(4f))
            minimumHeight = dp(44f)
        }
        val back = iconButton("back", 32f, 0xFFDDE5F0.toInt(), 1.9f) { showToast("返回项目列表（演示）") }
        bar.addView(back, LinearLayout.LayoutParams(dp(32f), dp(32f)))

        val titleBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBox.addView(tv("修个小图", 14f, UI.TXT, bold = true))
        fitPill = tv("折角已贴合", 8.5f, 0xFFA9DCFF.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(5f), dp(1f), dp(5f), dp(1f))
            background = roundBg(0x1F31A8FF, 0x3331A8FF, 1f, 5f, this@MainActivity)
            maxLines = 1
        }
        titleBox.addView(fitPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(1f); gravity = Gravity.START
        })
        bar.addView(titleBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(2f) })

        undoBtn = flatTopIcon("undo") { if (ctrl.canUndo) ctrl.undo() else showToast("暂无可撤销操作") }
        bar.addView(undoBtn, LinearLayout.LayoutParams(dp(30f), dp(30f)))
        redoBtn = flatTopIcon("redo") { if (ctrl.canRedo) ctrl.redo() else showToast("暂无可重做操作") }
        bar.addView(redoBtn, LinearLayout.LayoutParams(dp(30f), dp(30f)))

        // 按住看原图
        eyeBtn = flatTopIcon("eye", null)
        eyeBtn.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    v.alpha = 0.6f
                    setCompare(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    v.alpha = 1f
                    setCompare(false)
                }
            }
            true
        }
        bar.addView(eyeBtn, LinearLayout.LayoutParams(dp(30f), dp(30f)))

        moreBtn = flatTopIcon("more") { toggleMoreMenu() }
        bar.addView(moreBtn, LinearLayout.LayoutParams(dp(30f), dp(30f)))

        val sep = View(this).apply { setBackgroundColor(0x1AFFFFFF) }
        bar.addView(sep, LinearLayout.LayoutParams(dp(1f), dp(16f)).apply { leftMargin = dp(3f); rightMargin = dp(3f) })

        exportTop = tv("导出", 12f, UI.ACCENT_INK, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
            background = gradientBg(intArrayOf(0xFF54BCFF.toInt(), 0xFF2593EC.toInt()), 10f, this@MainActivity, 0x40FFFFFF)
            isClickable = true
            setOnClickListener {
                closeMenus()
                sheet.show("export", true)
            }
        }
        bar.addView(exportTop, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return bar
    }

    private fun flatTopIcon(kind: String, onClick: (() -> Unit)?): IconView {
        val v = IconView(this, kind, 0xFFDDE5F0.toInt(), 1.5f, insetDp = 6.5f)
        if (onClick != null) {
            v.isClickable = true
            v.isFocusable = true
            v.setOnClickListener { onClick() }
        }
        return v
    }

    private fun buildZoomBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), 0, dp(12f), dp(8f))
        }
        val zoomOut = tv("−", 16f, 0xFFDDE5F0.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            background = roundBg(0x0DFFFFFF, 0x14FFFFFF, 1f, 9f, this@MainActivity)
            isClickable = true
            setOnClickListener { ctrl.zoomStep(-0.10) }
        }
        bar.addView(zoomOut, LinearLayout.LayoutParams(dp(28f), dp(26f)))

        zoomSeek = SeekBar(this).apply {
            max = 75
            splitTrack = false
            progressTintList = ColorStateList.valueOf(UI.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(0x26FFFFFF)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            // 左右留出拇指半径，避免 25% / 400% 两端的圆形滑块被裁掉一半
            setPadding(dp(12f), 0, dp(12f), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    ctrl.setZoom((25 + p * 5) / 100.0)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        bar.addView(zoomSeek, LinearLayout.LayoutParams(0, dp(30f), 1f).apply { leftMargin = dp(4f); rightMargin = dp(4f) })

        val zoomIn = tv("＋", 15f, 0xFFDDE5F0.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            background = roundBg(0x0DFFFFFF, 0x14FFFFFF, 1f, 9f, this@MainActivity)
            isClickable = true
            setOnClickListener { ctrl.zoomStep(0.10) }
        }
        bar.addView(zoomIn, LinearLayout.LayoutParams(dp(28f), dp(26f)))

        zoomVal = tv("100%", 11f, 0xFFA9DCFF.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            background = roundBg(0x1F31A8FF, 0x3331A8FF, 1f, 8f, this@MainActivity)
            isClickable = true
            setOnClickListener { ctrl.resetZoom() }
        }
        bar.addView(zoomVal, LinearLayout.LayoutParams(dp(46f), dp(26f)).apply { leftMargin = dp(4f) })
        return bar
    }

    private fun buildDock(): View {
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(4f), dp(12f), dp(8f))
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xFC07080B.toInt(), 0x8C07080B.toInt())
            )
        }
        val tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dock.addView(tools, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))

        val defs = listOf(
            Triple("layers", "图层", "layers"),
            Triple("adjust", "调整", "adjust"),
            Triple("effects", "效果", "effects"),
            Triple("beauty", "美颜", "star"),
            Triple("text", "文字", "text"),
        )
        for ((tab, label, iconKind) in defs) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener {
                    sheet.show(tab)
                    refreshDock()
                }
            }
            val indicator = View(this).apply {
                background = roundBg(UI.ACCENT, null, 0f, 2f, this@MainActivity)
                alpha = 0f
            }
            item.addView(indicator, LinearLayout.LayoutParams(dp(16f), dp(2f)))
            val icon = IconView(this, iconKind, 0xFF97A2B4.toInt(), 1.7f)
            item.addView(icon, LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { topMargin = dp(4f) })
            val labelTv = tv(label, 9.5f, 0xFF97A2B4.toInt()).apply {
                gravity = Gravity.CENTER
            }
            item.addView(labelTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
            tools.addView(item, LinearLayout.LayoutParams(0, dp(58f), 1f))
            dockEntries.add(DockEntry(tab, item, icon, labelTv, indicator))
        }

        // 完成圆按钮
        val done = FrameLayout(this).apply {
            isClickable = true
            setOnClickListener {
                if (sheet.isOpen) {
                    sheet.close()
                    showToast("已完成 · 当前调整已应用")
                } else {
                    sheet.show("export", true)
                }
            }
        }
        val circle = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF5FE3F7.toInt(), 0xFF31A8FF.toInt())).apply {
            shape = GradientDrawable.OVAL
            setStroke(dp(1f).coerceAtLeast(1), 0x66FFFFFF)
        }
        done.background = circle
        done.addView(IconView(this, "check", UI.ACCENT_INK, 2.6f), FrameLayout.LayoutParams(dp(21f), dp(21f), Gravity.CENTER))
        dock.addView(done, LinearLayout.LayoutParams(dp(46f), dp(46f)).apply { leftMargin = dp(8f) })
        return dock
    }

    // ================================================================ 弹出菜单

    private fun popupShell(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
        background = roundBg(0xFF14171F.toInt(), 0x26FFFFFF, 1f, 14f, this@MainActivity)
        elevation = dp(18f).toFloat()
        minimumWidth = dp(176f)
    }

    private fun popTitle(text: String): TextView = tv(text, 10f, 0xFF6E7789.toInt(), bold = true).apply {
        setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
    }

    private fun popItem(icon: String, text: String, key: String? = null, keyRef: ((TextView) -> Unit)? = null, onClick: () -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9f), dp(9f), dp(9f), dp(9f))
            isClickable = true
            setOnClickListener {
                closeMenus()
                onClick()
            }
        }
        row.addView(IconView(this, icon, 0xFFC9D4E3.toInt(), 1.8f), LinearLayout.LayoutParams(dp(18f), dp(18f)))
        row.addView(tv(text, 12.5f, 0xFFE6ECF5.toInt()), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(9f) })
        if (key != null) {
            val k = tv(key, 10f, 0xFF6E7789.toInt())
            row.addView(k, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10f) })
            keyRef?.invoke(k)
        }
        return row
    }

    private fun popSep(): View = View(this).apply {
        setBackgroundColor(0x1AFFFFFF)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply { topMargin = dp(4f); bottomMargin = dp(4f) }
    }

    private fun buildDiscMenu(): LinearLayout {
        val m = popupShell()
        m.addView(popTitle("鼠标右键 · 快捷"))
        m.addView(popItem("fit", "自动贴合") { ctrl.autoFitLayers() })
        m.addView(popItem("eye", "看原图") { toggleCompare() })
        m.addView(popItem("reset", "重置贴花") { ctrl.resetScene() })
        m.addView(popSep())
        m.addView(popItem("download", "导出图片") { sheet.show("export", true) })
        m.addView(popItem("info", "界面说明") { guide.open() })
        return m
    }

    private fun buildMoreMenu(): LinearLayout {
        val m = popupShell()
        m.addView(popItem("user", "我的 · 会员与设置") { openMine() })
        m.addView(popItem("newProject", "新建项目", key = "${ctrl.projectW}×${ctrl.projectH}", keyRef = { moreCanvasK = it }) {
            openCreateFromMenu()
        })
        m.addView(popItem("download", "检查更新", key = "v${BuildConfig.VERSION_NAME} · ${BuildConfig.VERSION_CODE}") { checkUpdate() })
        m.addView(popItem("info", "界面与操作说明") { guide.open() })
        m.addView(popSep())
        m.addView(popItem("reset", "重置贴花") { ctrl.resetScene() })
        return m
    }

    private fun toggleMoreMenu() {
        if (moreMenu.visibility == View.VISIBLE) { closeMenus(); return }
        closeMenus()
        moreCanvasK.text = "${ctrl.projectW}×${ctrl.projectH}"
        showPopover(moreMenu, moreBtn)
    }

    private fun toggleDiscMenu() {
        if (discMenu.visibility == View.VISIBLE) { closeMenus(); return }
        closeMenus()
        showPopover(discMenu, disc)
    }

    private fun showPopover(menu: View, anchor: View) {
        // 先让菜单完成测量，再按锚点坐标摆放（靠左/靠上避让）
        menu.visibility = View.VISIBLE
        menuScrim.visibility = View.VISIBLE
        menuScrim.bringToFront()
        menu.bringToFront()
        menu.measure(
            View.MeasureSpec.makeMeasureSpec(minOf(root.width.coerceAtLeast(dp(200f)), dp(252f)), View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(root.height.coerceAtLeast(dp(200f)), View.MeasureSpec.AT_MOST)
        )
        val mw = menu.measuredWidth
        val mh = menu.measuredHeight
        val rootLoc = IntArray(2); root.getLocationOnScreen(rootLoc)
        val aLoc = IntArray(2); anchor.getLocationOnScreen(aLoc)
        val ax = aLoc[0] - rootLoc[0]
        val ay = aLoc[1] - rootLoc[1]
        var left = ax - mw - dp(12f)
        if (left < dp(8f)) {
            left = (ax + anchor.width / 2 - mw / 2).coerceIn(dp(8f), (root.width - mw - dp(8f)).coerceAtLeast(dp(8f)))
        }
        var top = ay + anchor.height / 2 - mh / 2
        top = top.coerceIn(dp(56f), (root.height - mh - dp(86f)).coerceAtLeast(dp(8f)))
        val lp = menu.layoutParams as FrameLayout.LayoutParams
        lp.width = mw
        lp.height = mh
        lp.leftMargin = left
        lp.topMargin = top
        menu.layoutParams = lp
        menu.alpha = 0f
        menu.animate().alpha(1f).setDuration(120).start()
    }

    private fun closeMenus() {
        if (::menuScrim.isInitialized) menuScrim.visibility = View.GONE
        if (::discMenu.isInitialized) discMenu.visibility = View.GONE
        if (::moreMenu.isInitialized) moreMenu.visibility = View.GONE
    }

    // ================================================================ 控制器回调

    private fun wireController() {
        ctrl.toast = { showToast(it) }
        ctrl.onStageInvalidate = {
            canvasView.invalidate()
            overlay.invalidate()
            disc.invalidate()
        }
        ctrl.onDocChanged = {
            refreshTop()
            updateHint()
            sheet.refresh()
            if (sheet.isOpen) {
                root.post {
                    ctrl.ensureActiveVisible()
                    positionDisc()
                }
            }
        }
        ctrl.onHistoryChanged = { refreshTop() }
        ctrl.onTransformLive = { sheet.refresh() }
        ctrl.onZoomChanged = { syncZoomUI() }
        ctrl.onPrefsChanged = { sheet.refresh() }
        ctrl.onStageEmptyTap = {
            if (sheet.isOpen) sheet.close()
        }
        ctrl.onDiscLeft = {
            if (sheet.isOpen) {
                sheet.close()
                showToast("左键 · 已应用并收起当前面板")
            } else {
                showToast("左键 · 已确认当前编辑")
            }
        }
        ctrl.onDiscRight = { toggleDiscMenu() }
        ctrl.onDiscPan = { panned ->
            when {
                panned -> showToast("画布位置已调整 · 未触发左键 / 右键")
                ctrl.zoom <= 1.001 -> showToast("画布已完整适应屏幕 · 放大后可拖圆盘平移")
                else -> showToast("已到画布边缘 · 未触发左键 / 右键")
            }
        }
    }

    private fun onSheetGeometry(heightPx: Int, visible: Boolean) {
        sheetHeightPx = if (visible) heightPx else 0
        ctrl.setSheetCover(if (visible) heightPx + dp(6f).toDouble() else 0.0)
        positionDisc()
        refreshDock()
    }

    /** 圆盘摆放：抽屉打开时上移到抽屉上方；与选中元素重叠时再上移或换到左侧。 */
    private fun positionDisc() {
        if (!::disc.isInitialized || !::stage.isInitialized) return
        val sh = stage.height.toFloat()
        if (sh <= 0f) return
        val discSize = dp(112f).toFloat()
        val maxBottom = (sh - discSize - dp(6f)).coerceAtLeast(dp(16f).toFloat())
        var bottom = (if (sheetHeightPx > 0) sheetHeightPx + dp(12f) else dp(16f)).toFloat().coerceAtMost(maxBottom)
        var onLeft = false
        val b = ctrl.activeBoundsStage()
        if (sheetHeightPx > 0 && b != null) {
            val w = stage.width.toFloat()
            val rightEdge = w - dp(14f)
            val leftEdge = rightEdge - discSize
            val top = sh - bottom - discSize
            val bot = sh - bottom
            val overlapX = rightEdge > b.left - dp(6f) && leftEdge < b.right + dp(6f)
            val overlapY = bot > b.top - dp(6f) && top < b.bottom + dp(6f)
            if (overlapX && overlapY) {
                val needBottom = sh - b.top + dp(10f)
                if (needBottom <= maxBottom) bottom = maxOf(bottom, needBottom)
                else onLeft = true
            }
        }
        disc.place(bottom.roundToInt(), onLeft)
    }

    // ================================================================ 顶栏 / 缩放 / 坞 / 提示 刷新

    private fun refreshTop() {
        val cu = ctrl.canUndo
        undoBtn.alpha = if (cu) 1f else 0.32f
        undoBtn.setTintColor(if (cu) 0xFFDDE5F0.toInt() else 0xFF7C8595.toInt())
        val cr = ctrl.canRedo
        redoBtn.alpha = if (cr) 1f else 0.32f
        redoBtn.setTintColor(if (cr) 0xFFDDE5F0.toInt() else 0xFF7C8595.toInt())
    }

    private fun syncZoomUI() {
        val p = (((ctrl.zoom * 100.0) - 25.0) / 5.0).roundToInt().coerceIn(0, 75)
        if (zoomSeek.progress != p) zoomSeek.progress = p
        zoomVal.text = "${(ctrl.zoom * 100.0).roundToInt()}%"
        val fit = ctrl.zoom <= 1.001
        zoomVal.setTextColor(if (fit) 0xFFA9DCFF.toInt() else 0xFFDDE5F0.toInt())
        zoomVal.background = if (fit) roundBg(0x1F31A8FF, 0x3331A8FF, 1f, 8f, this)
        else roundBg(0x0DFFFFFF, 0x1FFFFFFF, 1f, 8f, this)
    }

    private fun refreshDock() {
        if (!::sheet.isInitialized) return
        val cur = sheet.currentTab
        for (e in dockEntries) {
            val on = e.tab == cur || (cur == "blend" && e.tab == "effects")
            e.icon.setTintColor(if (on) 0xFF5FBBFF.toInt() else 0xFF97A2B4.toInt())
            e.label.setTextColor(if (on) 0xFF5FBBFF.toInt() else 0xFF97A2B4.toInt())
            e.label.setTypeface(e.label.typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
            e.indicator.alpha = if (on) 1f else 0f
        }
    }

    private fun updateHint() {
        if (!::hintPill.isInitialized) return
        val text = when {
            ctrl.comparing -> "原图对比中 · 松手恢复编辑视图"
            ctrl.doc.layers.none { !it.isFolder } -> "画布为空 · 「图层 → ＋ 添加图片」或点撤销恢复"
            ctrl.activeLayer()?.isFolder == true -> "已选文件夹「${ctrl.activeLayer()?.name}」· 可拖动整理 / 长按重命名"
            !ctrl.doc.selected -> "点元素重新选中 · 按住可直接拖动"
            ctrl.cutBrushOn -> "遮挡笔 · 在贴花上涂抹：涂过的地方露出底图（衣领/褶皱在前）· 效果→手动遮挡笔可关"
            ctrl.isFittedLayer(ctrl.activeElement()) -> "手动贴合：拖金色控制点拽出褶皱（松手吸到明暗边）· 效果→手动遮挡笔可擦衣领"
            else -> "拖「${ctrl.activeElement()?.name ?: "元素"}」移动 · 四角变形 · 圆点旋转"
        }
        hintPill.text = text
    }

    private fun refreshAllUi() {
        refreshTop()
        syncZoomUI()
        sheet.refresh()
        refreshDock()
        updateHint()
    }

    // ================================================================ 业务动作

    private fun onCreateProject(w: Int, h: Int) {
        ctrl.createProject(w, h)
        createScreen.close()
        updateHint()
        sheet.show("adjust", true)
        refreshAllUi()
        root.postDelayed({
            refreshAllUi()
            positionDisc()
        }, 320)
    }

    private fun openCreateFromMenu() {
        closeMenus()
        val hint = if (ctrl.projectCreated) "新建将清空画布内容（空白画布）并使用上面的尺寸。" else null
        createScreen.open(ctrl.projectW, ctrl.projectH, hint)
    }

    private fun openMine() {
        closeMenus()
        mineScreen.open()
        syncProFromCloud()
    }

    private fun setCompare(on: Boolean) {
        if (ctrl.comparing == on) return
        ctrl.setComparing(on)
        updateHint()
    }

    private fun toggleCompare() {
        setCompare(!ctrl.comparing)
        showToast(if (ctrl.comparing) "原图对比中 · 贴花与框已隐藏" else "已恢复编辑视图")
    }

    // ================================================================ Toast

    fun showToast(msg: String) {
        if (!::toastTv.isInitialized) return
        toastTv.text = msg
        mainHandler.removeCallbacks(hideToastRunnable)
        toastTv.visibility = View.VISIBLE
        toastTv.alpha = 0f
        toastTv.translationY = dp(8f).toFloat()
        toastTv.animate().cancel()
        toastTv.animate().alpha(1f).translationY(0f).setDuration(160).start()
        mainHandler.postDelayed(hideToastRunnable, 1900)
    }

    // ================================================================ 检查更新（沿用原更新器）

    private fun checkUpdate() {
        if (updateBusy) return
        updateBusy = true
        val initialBase = ApkUpdater.baseUrl(this)
        Log.i("Decal", "update check $initialBase")
        showToast("正在检查更新…")
        updateExecutor.execute {
            var base = initialBase
            var autoFound = false
            val info = try {
                try {
                    ApkUpdater.fetchManifest(base)
                } catch (e: Exception) {
                    val found = ApkUpdater.discover()
                    if (found != null) {
                        base = found
                        autoFound = true
                        ApkUpdater.setBaseUrl(applicationContext, found)
                        ApkUpdater.fetchManifest(base)
                    } else throw e
                }
            } catch (e: Exception) {
                runOnUiIfAlive {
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
                return@execute
            }
            runOnUiIfAlive {
                updateBusy = false
                val tag = if (autoFound) "（自动发现）" else ""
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
        }
    }

    private fun startUpdateDownload(info: UpdateInfo) {
        if (updateDownloading) return
        updateDownloading = true
        val dest = File(cacheDir, "update.apk")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22f), dp(8f), dp(22f), dp(4f))
        }
        val tv = TextView(this).apply { text = "准备下载…"; textSize = 13f; setTextColor(UI.DIM) }
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(UI.ACCENT)
            progressBackgroundTintList = ColorStateList.valueOf(0x26FFFFFF)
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
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        cancelUpdateDownload = { cancelled.set(true) }
        dlg.getButton(DialogInterface.BUTTON_NEGATIVE)?.setOnClickListener {
            cancelled.set(true)
            updateDownloading = false
            dlg.dismiss()
        }
        updateExecutor.execute {
            try {
                ApkUpdater.download(info, dest) { done, total ->
                    if (cancelled.get()) throw RuntimeException("已取消")
                    val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                    runOnUiIfAlive {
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
                runOnUiIfAlive {
                    updateDownloading = false
                    cancelUpdateDownload = null
                    if (dlg.isShowing) dlg.dismiss()
                    installApk(dest)
                }
            } catch (e: Exception) {
                runOnUiIfAlive {
                    updateDownloading = false
                    cancelUpdateDownload = null
                    if (dlg.isShowing) dlg.dismiss()
                    if (!cancelled.get()) {
                        AlertDialog.Builder(this)
                            .setTitle("下载更新失败")
                            .setMessage(e.message ?: e.javaClass.simpleName)
                            .setPositiveButton("确定", null)
                            .show()
                    }
                }
            }
        }
    }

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
                updateExecutor.execute {
                    val found = ApkUpdater.discover()
                    runOnUiIfAlive {
                        if (found != null) {
                            Toast.makeText(this, "已找到：$found", Toast.LENGTH_SHORT).show()
                            ApkUpdater.setBaseUrl(this, found)
                            checkUpdate()
                        } else {
                            Toast.makeText(this, "没找到更新服务，请确认手机和电脑连在同一个 Wi-Fi", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
