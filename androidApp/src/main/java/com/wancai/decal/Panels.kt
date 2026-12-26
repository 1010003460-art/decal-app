package com.wancai.decal

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.wancai.decal.shared.Bg
import com.wancai.decal.shared.BgKind
import com.wancai.decal.shared.BlendModes
import com.wancai.decal.shared.DecalDoc
import com.wancai.decal.shared.Layer
import com.wancai.decal.shared.LayerKind
import com.wancai.decal.shared.RetouchParams
import com.wancai.decal.shared.SkinTones
import com.wancai.decal.shared.TextSpec
import kotlin.math.roundToInt

/**
 * 底部工具抽屉（浮在画布上方、不挤压画布）：调整 / 效果 / 混合 / 文字 / 图层（含文件夹与背景）/ 导出。
 * 交互与 output/ui-redesign.html 对齐：点动作按钮收抽屉、滑杆/开关/分段/子视图入口保持打开。
 */
class SheetHost(
    private val host: Context,
    private val ctrl: EditorController,
    private val cb: Callbacks,
) : LinearLayout(host) {

    interface Callbacks {
        fun onPickImages()
        fun onSheetGeometry(heightPx: Int, visible: Boolean)
        fun onToast(msg: String)
        fun onRequestClose()
    }

    private fun dp(v: Float): Int = host.dp(v)
    private val density: Float = host.resources.displayMetrics.density
    private val MP = ViewGroup.LayoutParams.MATCH_PARENT
    private val WC = ViewGroup.LayoutParams.WRAP_CONTENT

    private fun lp(w: Int, h: Int, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h).apply {
            if (weight > 0f) this.weight = weight
            leftMargin = l; topMargin = t; rightMargin = r; bottomMargin = b
        }

    private fun flp(w: Int, h: Int, g: Int = Gravity.CENTER): FrameLayout.LayoutParams =
        FrameLayout.LayoutParams(w, h, g)

    private val container: FrameLayout
    private val views = LinkedHashMap<String, View>()
    private var tab: String? = null
    private var lastReportedH = -1
    private var lastReportedVisible = false
    private var exporting = false

    // ---------------- 调整 ----------------
    private lateinit var adjHu: SliderRow
    private lateinit var adjRot: SliderRow
    private lateinit var adjShade: SliderRow
    private lateinit var adjContact: SliderRow

    // ---------------- 效果 ----------------
    private lateinit var fxBlendVal: TextView
    private lateinit var swDepth: SwitchView
    private lateinit var swBlack: SwitchView
    private lateinit var swOutline: SwitchView
    private lateinit var swOccClip: SwitchView
    private lateinit var fitSubTv: TextView

    // ---------------- 混合 ----------------
    private lateinit var blendCurrentTv: TextView
    private val blendBtns = ArrayList<Pair<Int, TextView>>()

    // ---------------- 文字 ----------------
    private lateinit var txtInput: EditText
    private lateinit var fontSizeRow: SliderRow
    private lateinit var swBold: SwitchView
    private lateinit var segFill: SegmentedView
    private lateinit var segStroke: SegmentedView
    private lateinit var fillAngleRow: SliderRow
    private lateinit var strokeWRow: SliderRow
    private lateinit var strokeAngleRow: SliderRow
    private lateinit var fill2Row: View
    private lateinit var fillAngleWrap: View
    private lateinit var strokeOnlyBox: View
    private lateinit var stroke2Row: View
    private lateinit var strokeAngleWrap: View
    private val swatches = LinkedHashMap<String, MutableList<Pair<String, TextView>>>()
    private var tstate: TextSpec = TextSpec()
    private var textLoading = false
    private var textLoadedFor: String? = null
    private val palette = listOf("#FFFFFF", "#111827", "#FFD166", "#FF8A3D", "#FF5C7A", "#8C7CFF", "#31A8FF", "#5FE3F7")

    // ---------------- 图层 ----------------
    private lateinit var layerSubTv: TextView
    private lateinit var layersListBox: LinearLayout
    private lateinit var layersScroll: MaxScrollView
    private lateinit var bgPaletteBox: LinearLayout
    private lateinit var bgCurrentBox: LinearLayout
    private val actBtns = HashMap<String, TextView>()
    private val rowViews = LinkedHashMap<String, View>()
    private val rowNormalBg = HashMap<String, android.graphics.drawable.Drawable?>()
    private var renameId: String? = null
    private var confirmFolderId: String? = null
    private var bgPaletteOpen = false
    private var pendingRenameEt: EditText? = null
    private var dragHighlightId: String? = null

    // ---------------- 美颜 ----------------
    private lateinit var brSmooth: SliderRow
    private lateinit var brWhiten: SliderRow
    private lateinit var brEven: SliderRow
    private lateinit var brFace: SliderRow
    private lateinit var brEye: SliderRow
    private lateinit var brNose: SliderRow
    private lateinit var brLip: SliderRow
    private lateinit var brBrow: SliderRow
    private lateinit var brSkinTone: SliderRow
    private lateinit var brLipColor: SliderRow
    private lateinit var brSkinSwatches: LinearLayout
    private lateinit var brLipSwatches: LinearLayout
    private lateinit var brNote: TextView
    private var customLipColor = 0xFFD9557A.toInt()

    // ---------------- 导出 ----------------
    private lateinit var exResSeg: SegmentedView
    private lateinit var exFmtSeg: SegmentedView
    private lateinit var exOutNote: TextView
    private lateinit var exOutVal: TextView

    init {
        orientation = VERTICAL
        background = roundBg(0xF211141C.toInt(), 0x17FFFFFF, 1f, 22f, host)
        clipToOutline = true
        elevation = dp(14f).toFloat()

        // 把手：点击收起
        val gripWrap = FrameLayout(host).apply {
            isClickable = true
            setOnClickListener { close() }
            setPadding(0, dp(8f), 0, dp(2f))
        }
        val grip = View(host).apply {
            background = roundBg(0x2BFFFFFF, null, 0f, 2f, host)
        }
        gripWrap.addView(grip, flp(dp(34f), dp(3f)))
        addView(gripWrap, LinearLayout.LayoutParams(MP, dp(15f)))

        container = FrameLayout(host)
        addView(container, LinearLayout.LayoutParams(MP, WC))
        visibility = GONE

        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportGeometry() }
    }

    val isOpen: Boolean get() = tab != null && visibility == VISIBLE
    val currentTab: String? get() = tab

    private fun reportGeometry() {
        val visible = tab != null && visibility == VISIBLE
        if (!visible) {
            if (lastReportedVisible || lastReportedH != 0) {
                lastReportedVisible = false
                lastReportedH = 0
                cb.onSheetGeometry(0, false)
            }
            return
        }
        val h = height
        if (h > 0 && (h != lastReportedH || !lastReportedVisible)) {
            lastReportedH = h
            lastReportedVisible = true
            cb.onSheetGeometry(h, true)
        }
    }

    fun show(t: String?, force: Boolean = false) {
        if (t == null) { close(); return }
        if (!force && tab == t && visibility == VISIBLE) { close(); return }
        tab = t
        // 文字面板：当前没有可承载文字的图层（空白画布 / 选中的是导入图片）时，自动新建独立文字图层
        if (t == "text" && !ctrl.canEditTextOn(ctrl.activeElement())) ctrl.addTextLayer()
        val v = ensureView(t)
        for ((k, view) in views) view.visibility = if (k == t) VISIBLE else GONE
        refresh()
        animate().cancel()
        alpha = 0f
        translationY = dp(10f).toFloat()
        visibility = VISIBLE
        animate().alpha(1f).translationY(0f).setDuration(200).start()
        post { reportGeometry() }
    }

    fun close() {
        if (tab == null && visibility != VISIBLE) return
        tab = null
        animate().cancel()
        animate().alpha(0f).translationY(dp(8f).toFloat()).setDuration(140).withEndAction {
            if (tab == null) visibility = GONE
        }.start()
        lastReportedH = -1
        lastReportedVisible = false
        cb.onSheetGeometry(0, false)
    }

    fun refresh() {
        when (tab) {
            "adjust" -> refreshAdjust()
            "effects" -> refreshEffects()
            "beauty" -> refreshBeauty()
            "blend" -> paintBlend()
            "text" -> refreshText()
            "layers" -> refreshLayers()
            "export" -> refreshExport()
        }
    }

    private fun ensureView(t: String): View {
        views[t]?.let { return it }
        val v = when (t) {
            "adjust" -> buildAdjust()
            "effects" -> buildEffects()
            "beauty" -> buildBeauty()
            "blend" -> buildBlend()
            "text" -> buildText()
            "layers" -> buildLayers()
            else -> buildExport()
        }
        views[t] = v
        container.addView(v, FrameLayout.LayoutParams(MP, WC))
        return v
    }

    // ================================================================ 通用小组件

    private fun sheetAction(text: String, onClick: () -> Unit): TextView =
        host.tv(text, 11.5f, 0xFFA6B0C2.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(11f), dp(5f), dp(11f), dp(5f))
            background = roundBg(0x0FFFFFFF, 0x14FFFFFF, 1f, 9f, host)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun sheetHead(
        title: String, sub: String,
        action: String? = null, onAction: (() -> Unit)? = null,
        onBack: (() -> Unit)? = null,
    ): LinearLayout {
        val head = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(4f), dp(14f), dp(6f))
        }
        if (onBack != null) {
            head.addView(sheetAction("‹ 返回", onBack), lp(WC, WC, r = dp(8f)))
        }
        val textBox = LinearLayout(host).apply { orientation = VERTICAL }
        textBox.addView(host.tv(title, 14f, UI.TXT, bold = true))
        textBox.addView(host.tv(sub, 10.5f, 0xFF6E7789.toInt()), lp(WC, WC, t = dp(2f)))
        head.addView(textBox, lp(0, WC, 1f))
        if (action != null && onAction != null) {
            head.addView(sheetAction(action, onAction), lp(WC, WC, l = dp(8f)))
        }
        return head
    }

    private fun makeScroll(): Pair<MaxScrollView, LinearLayout> {
        val scroll = MaxScrollView(host, dp(226f))
        val body = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(0, dp(2f), 0, dp(8f))
        }
        scroll.addView(body, FrameLayout.LayoutParams(MP, WC))
        return scroll to body
    }

    private fun divider(): View = View(host).apply {
        setBackgroundColor(0x0EFFFFFF)
    }

    private fun listRow(
        icon: String, title: String, sub: String,
        trailing: View? = null, value: String? = null, chev: Boolean = false,
        iconTint: Int = 0xFF9BD8FF.toInt(),
        onClick: (() -> Unit)? = null,
        subOut: ((TextView) -> Unit)? = null,
    ): LinearLayout {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(46f)
            setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
            if (onClick != null) {
                isClickable = true
                setOnClickListener { onClick() }
            }
        }
        row.addView(host.iconBadge(icon, 0x1F31A8FF, iconTint, 26f), lp(dp(26f), dp(26f)))
        val tb = LinearLayout(host).apply { orientation = VERTICAL }
        tb.addView(host.tv(title, 12.5f, 0xFFEDF1F7.toInt(), bold = true))
        tb.addView(host.tv(sub, 10.5f, 0xFF6E7789.toInt()).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }.also { subOut?.invoke(it) }, lp(WC, WC, t = dp(2f)))
        row.addView(tb, lp(0, WC, 1f, l = dp(9f), r = dp(6f)))
        if (value != null) row.addView(host.valueChip(value))
        if (trailing != null) row.addView(trailing, lp(WC, WC, l = dp(4f)))
        if (chev) row.addView(host.tv("›", 16f, 0xFF566075.toInt()), lp(WC, WC, l = dp(4f)))
        return row
    }

    private fun fieldRow(label: String, content: View): LinearLayout {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(5f), dp(14f), dp(5f))
        }
        row.addView(host.tv(label, 11.5f, 0xFF9AA4B6.toInt()), lp(dp(54f), WC))
        row.addView(content, lp(0, WC, 1f))
        return row
    }

    private fun sliderWrap(row: SliderRow): LinearLayout =
        LinearLayout(host).apply {
            setPadding(dp(10f), 0, dp(14f), 0)
            addView(row, LinearLayout.LayoutParams(MP, dp(36f)))
        }

    // ================================================================ 调整

    private fun buildAdjust(): View {
        val root = LinearLayout(host).apply { orientation = VERTICAL }
        root.addView(sheetHead("调整", "拖四角自由透视 · 顶部圆点旋转 · 拖本体移动", action = "重置", onAction = {
            if (ctrl.activeElement() == null) {
                cb.onToast("画布为空 · 先添加元素再调整")
            } else {
                ctrl.endContinuous()
                ctrl.resetAdjust()
                cb.onRequestClose()
            }
        }))
        val (scroll, body) = makeScroll()
        root.addView(scroll, LinearLayout.LayoutParams(MP, WC))

        adjHu = SliderRow(host, "大小", 0, 200, 100, { "${sizeFromSeek(it)}%" },
            onChange = { v -> ctrl.setActiveHu(sizeFromSeek(v) * 0.30 / 100.0) },
            onStart = { ctrl.beginContinuous("调整「大小」", "range:hu") },
            onEnd = { ctrl.endContinuous() },
            onReset = { ctrl.endContinuous(); ctrl.resetActiveParam("hu") },
            icon = "fit", labelWidthDp = 58f)
        adjRot = SliderRow(host, "旋转", -60, 60, 0, { "$it°" },
            onChange = { v -> ctrl.setActiveRot(v.toDouble()) },
            onStart = { ctrl.beginContinuous("调整「旋转角度」", "range:rot") },
            onEnd = { ctrl.endContinuous() },
            onReset = { ctrl.endContinuous(); ctrl.resetActiveParam("rot") },
            icon = "reset", labelWidthDp = 58f)
        adjShade = SliderRow(host, "表面融合", 0, 100, 65, { "$it%" },
            onChange = { v -> ctrl.setActiveShade(v / 100.0) },
            onStart = { ctrl.beginContinuous("调整「表面融合」", "range:shade") },
            onEnd = { ctrl.endContinuous() },
            onReset = { ctrl.endContinuous(); ctrl.resetActiveParam("shade") },
            icon = "effects", labelWidthDp = 58f)
        adjContact = SliderRow(host, "接触阴影", 0, 100, 0, { "$it%" },
            onChange = { v -> ctrl.setActiveContact(v / 100.0) },
            onStart = { ctrl.beginContinuous("调整「接触阴影」", "range:contact") },
            onEnd = { ctrl.endContinuous() },
            onReset = { ctrl.endContinuous(); ctrl.resetActiveParam("contact") },
            icon = "occl", labelWidthDp = 58f)
        body.addView(sliderWrap(adjHu))
        body.addView(sliderWrap(adjRot))
        body.addView(sliderWrap(adjShade))
        body.addView(sliderWrap(adjContact))
        return root
    }

    // 内部 0..200 映射到显示 0..500%：0..100 线性，100..200 放大到 500%，让 100% 落在长条正中
    private fun sizeFromSeek(p: Int) = if (p <= 100) p else 100 + (p - 100) * 4
    private fun sizeToSeek(v: Int) = if (v <= 100) v.coerceIn(0, 100) else 100 + ((v - 100) / 4).coerceIn(0, 100)

    private fun refreshAdjust() {
        if (!::adjHu.isInitialized) return
        val l = ctrl.activeElement()
        adjHu.setValue(if (l != null) sizeToSeek((l.hu / 0.30 * 100).roundToInt()) else 100)
        adjRot.setValue(if (l != null) l.rot.roundToInt() else 0)
        adjShade.setValue(if (l != null) (l.shade * 100).roundToInt() else 65)
        adjContact.setValue(if (l != null) (l.contact * 100).roundToInt() else 0)
    }

    // ================================================================ 效果

    private fun buildEffects(): View {
        val root = LinearLayout(host).apply { orientation = VERTICAL }
        root.addView(sheetHead("效果", "混合 · 遮挡 · 深度预览 · 自动贴合"))
        val (scroll, body) = makeScroll()
        root.addView(scroll, LinearLayout.LayoutParams(MP, WC))

        fxBlendVal = host.valueChip("正常")
        fxBlendVal.isClickable = true
        fxBlendVal.setOnClickListener { show("blend", true) }
        body.addView(listRow("blend", "图层混合", "贴花与照片的叠加方式 · 27 种", trailing = fxBlendVal, chev = true) {
            show("blend", true)
        })
        body.addView(divider())

        swDepth = SwitchView(host, ctrl.depthPreviewOn) { on -> ctrl.setDepthPreview(on) }
        body.addView(listRow("depth", "深度预览", "画布图片转灰度预览立体贴合 · 仅预览，导出仍为正常照片", trailing = swDepth))
        body.addView(divider())

        swBlack = SwitchView(host, false) { on ->
            ctrl.setBlackRemoval(on)
            refreshEffects()
        }
        body.addView(listRow("black", "贴图去黑", "均匀黑底商品图 · 手动处理，透明 PNG 不受影响", trailing = swBlack))
        body.addView(divider())

        swOutline = SwitchView(host, ctrl.softOutlineOn) { on ->
            ctrl.setSoftOutline(on)
            refreshEffects()
        }
        body.addView(listRow("outline", "柔化描边", "把贴花自带深色外描边融入图案 · 不改原图，可随时关回", trailing = swOutline))
        body.addView(divider())

        swOccClip = SwitchView(host, ctrl.occClipOn) { on ->
            ctrl.setOccClip(on)
            refreshEffects()
        }
        body.addView(listRow("occclip", "遮挡", "按衣物/皮肤轮廓与折边裁掉贴花溢出 · 关掉则完整盖过衣领，仍保留光影/褶皱贴合", trailing = swOccClip))
        body.addView(divider())

        val fitBtn = host.miniButton("识别场景") {
            ctrl.autoFitLayers()
            cb.onRequestClose()
        }
        body.addView(listRow("fit", "场景贴合", fitSubText(), trailing = fitBtn, subOut = { fitSubTv = it }))
        body.addView(LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(2f), dp(14f), dp(8f))
            addView(host.tv("选中图片后可手动指定底图", 10f, 0xFF6E7789.toInt()), lp(0, WC, 1f, r = dp(6f)))
            addView(host.miniButton("设为底图") { ctrl.setBaseImage(ctrl.activeElement()?.id) }, lp(WC, WC))
        })
        return root
    }

    private fun fitSubText(): String {
        val base = ctrl.baseImageLayer()
        return if (base == null)
            "底图 = 最底层图片图层 · 导入底图照片后，再放贴图或文字"
        else
            "当前底图「${base.name}」· 文件夹内外元素都实时贴合，点「设为底图」可更换"
    }

    private fun refreshEffects() {
        if (!::fxBlendVal.isInitialized) return
        val l = ctrl.activeElement()
        val idx = (l?.blend ?: 0).coerceIn(0, BlendModes.COUNT - 1)
        fxBlendVal.text = if (l == null) "—" else BlendModes.NAMES[idx]
        swDepth.checked = ctrl.depthPreviewOn
        swBlack.checked = l != null && ctrl.isBlackOn(l.id)
        if (::swOutline.isInitialized) swOutline.checked = ctrl.softOutlineOn
        if (::swOccClip.isInitialized) swOccClip.checked = ctrl.occClipOn
        if (::fitSubTv.isInitialized) fitSubTv.text = fitSubText()
    }

    // ================================================================ 美颜与五官

    /** 一排圆形色卡；每个 cell 的 tag 存索引，便于 refresh 时高亮当前选中项。 */
    private fun swatchRow(
        items: List<Pair<String, Int>>,
        selected: Int,
        onPick: (Int) -> Unit,
        extra: Pair<String, Int>? = null,
    ): LinearLayout {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
        }
        fun addChip(idx: Int, name: String, color: Int, onClick: () -> Unit) {
            val on = idx == selected
            val cell = LinearLayout(host).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                tag = idx
                setOnClickListener { onClick() }
            }
            cell.addView(View(host).apply {
                tag = color
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    setStroke(dp(if (on) 2f else 1f), (if (on) 0xFFFFFFFF else 0x40FFFFFF).toInt())
                }
            }, lp(dp(25f), dp(25f)))
            cell.addView(host.tv(name, 9f, (if (on) 0xFFFFFFFF else 0xFF8F98AA).toInt(), bold = on).apply {
                gravity = Gravity.CENTER
            }, lp(WC, WC, t = dp(3f)))
            row.addView(cell, lp(0, WC, 1f))
        }
        items.forEachIndexed { idx, (name, color) -> addChip(idx, name, color) { onPick(idx) } }
        if (extra != null) addChip(items.size, extra.first, extra.second) { onPick(items.size) }
        return row
    }

    /** 更新色卡高亮（selected = -1 表示当前是自定义色，不在预设里）。 */
    private fun highlightSwatches(row: LinearLayout, selected: Int) {
        for (i in 0 until row.childCount) {
            val cell = row.getChildAt(i)
            val on = cell.tag == selected
            val dot = (cell as LinearLayout).getChildAt(0)
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dot.tag as? Int ?: 0xFF888888.toInt())
                setStroke(dp(if (on) 2f else 1f), (if (on) 0xFFFFFFFF else 0x40FFFFFF).toInt())
            }
            val label = cell.getChildAt(1) as TextView
            label.setTextColor((if (on) 0xFFFFFFFF else 0xFF8F98AA).toInt())
            label.setTypeface(label.typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    /** 自选纯色唇色：RGB 三滑杆实时预览，点「应用」写入文档。 */
    private fun showLipColorPicker() {
        val box = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(dp(18f), dp(8f), dp(18f), dp(4f))
        }
        var r = customLipColor ushr 16 and 0xFF
        var g = customLipColor ushr 8 and 0xFF
        var b = customLipColor and 0xFF
        val preview = View(host).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(customLipColor)
                setStroke(dp(1f), 0x66FFFFFF)
            }
        }
        box.addView(preview, lp(dp(38f), dp(38f), l = dp(78f), b = dp(6f)))
        fun updatePreview() {
            customLipColor = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            preview.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(customLipColor)
                setStroke(dp(1f), 0x66FFFFFF)
            }
        }
        val rows: List<Triple<String, Int, (Int) -> Unit>> = listOf(
            Triple("红", r) { v -> r = v },
            Triple("绿", g) { v -> g = v },
            Triple("蓝", b) { v -> b = v },
        )
        for ((label, init, setter) in rows) {
            box.addView(SliderRow(host, label, 0, 255, init, { "$it" },
                onChange = { v -> setter(v); updatePreview() }, icon = "effects", labelWidthDp = 40f),
                lp(MP, dp(36f)))
        }
        AlertDialog.Builder(host).setTitle("自选纯色唇色")
            .setView(box)
            .setPositiveButton("应用") { _, _ ->
                ctrl.endRetouch()
                ctrl.setRetouchColor("lipColor", customLipColor)
                refreshBeauty()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun buildBeauty(): View {
        val root = LinearLayout(host).apply { orientation = VERTICAL }
        root.addView(sheetHead("美颜与五官", "端侧离线识别 · 原图不改 · 可随时撤销", action = "还原", onAction = {
            ctrl.endRetouch()
            ctrl.applyRetouchPreset(RetouchParams.NONE, "还原原图")
            refreshBeauty()
        }))
        val (scroll, body) = makeScroll()
        root.addView(scroll, LinearLayout.LayoutParams(MP, WC))

        // 一键预设
        val presetRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            setPadding(dp(12f), dp(2f), dp(12f), dp(4f))
        }
        val presets = listOf(
            "原生" to RetouchParams.ORIGINAL,
            "自然" to RetouchParams.NATURAL,
            "精致" to RetouchParams.FINE,
        )
        for ((name, p) in presets) {
            presetRow.addView(host.tv(name, 11.5f, 0xFFD7E6F8.toInt(), bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(4f), dp(7f), dp(4f), dp(7f))
                background = roundBg(0x1A31A8FF, 0x3331A8FF, 1f, 10f, host)
                isClickable = true
                setOnClickListener {
                    ctrl.endRetouch()
                    ctrl.applyRetouchPreset(p, name)
                    refreshBeauty()
                }
            }, lp(0, WC, 1f, l = dp(3f), r = dp(3f)))
        }
        body.addView(presetRow, lp(MP, WC))

        brNote = host.tv("", 10.5f, 0xFF7E8899.toInt()).apply {
            setPadding(dp(14f), dp(2f), dp(14f), dp(3f))
        }
        body.addView(brNote, lp(MP, WC))

        fun section(title: String) {
            body.addView(host.tv(title, 10f, 0xFF6E7789.toInt()).apply { letterSpacing = 0.12f },
                lp(MP, WC, l = dp(14f), r = dp(14f), t = dp(6f), b = dp(1f)))
        }

        fun mk(label: String, which: String): SliderRow = SliderRow(host, label, 0, 100, 0, { "$it%" },
            onChange = { v ->
                // 无人像时控制器拒绝修改（参数不变），把滑杆拨回真实值，避免界面出现假数值
                if (!ctrl.setRetouchParam(which, v / 100f)) refreshBeauty()
            },
            onStart = { ctrl.beginRetouch(label, "retouch:$which") },
            onEnd = { ctrl.endRetouch() },
            onReset = {
                ctrl.beginRetouch(label, "retouch:$which")
                ctrl.setRetouchParam(which, 0f)
                ctrl.endRetouch()
                refreshBeauty()
            },
            icon = "effects", labelWidthDp = 44f)

        brSmooth = mk("磨皮", "smooth")
        brWhiten = mk("美白", "whiten")
        brEven = mk("匀肤", "even")
        brFace = mk("瘦脸", "faceSlim")
        brEye = mk("大眼", "eyeSize")
        brNose = mk("瘦鼻", "noseSlim")
        brLip = mk("丰唇", "lipFull")
        brBrow = mk("提眉", "browLift")
        brSkinTone = mk("换肤", "skinToneStrength")
        brLipColor = mk("唇色", "lipColorStrength")

        section("肤色")
        body.addView(sliderWrap(brSmooth))
        body.addView(sliderWrap(brWhiten))
        body.addView(sliderWrap(brEven))
        section("换肤色 · 只作用于皮肤")
        brSkinSwatches = swatchRow(SkinTones.ALL.map { it.name to it.swatch }, 0, onPick = { idx ->
            ctrl.endRetouch()
            ctrl.setRetouchColor("skinTone", SkinTones.ALL[idx].id)
            refreshBeauty()
        })
        body.addView(brSkinSwatches, lp(MP, WC))
        body.addView(sliderWrap(brSkinTone))
        section("五官")
        body.addView(sliderWrap(brFace))
        body.addView(sliderWrap(brEye))
        body.addView(sliderWrap(brNose))
        body.addView(sliderWrap(brLip))
        body.addView(sliderWrap(brBrow))
        section("换唇色 · 纯色口红")
        val lipPresets = listOf(
            "原唇" to 0,
            "豆沙" to 0xFFB56868.toInt(),
            "珊瑚" to 0xFFE8836E.toInt(),
            "正红" to 0xFFD02D3A.toInt(),
            "玫红" to 0xFFC93E82.toInt(),
            "浆果" to 0xFF8C2D55.toInt(),
            "奶茶" to 0xFFC58B7C.toInt(),
            "橘调" to 0xFFF0704A.toInt(),
        )
        brLipSwatches = swatchRow(lipPresets, 0, onPick = { idx ->
            ctrl.endRetouch()
            if (idx == lipPresets.size) {
                showLipColorPicker()
            } else {
                ctrl.setRetouchColor("lipColor", lipPresets[idx].second)
                refreshBeauty()
            }
        }, extra = "自选" to customLipColor)
        body.addView(brLipSwatches, lp(MP, WC))
        body.addView(sliderWrap(brLipColor))

        body.addView(host.tv("云端 AI 精修 · 服务端模型（上线后开放）", 10f, 0xFF6E7789.toInt()),
            lp(WC, WC, l = dp(14f), t = dp(9f)))
        val cloud = host.tv("AI 皮肤重绘 / 超分 · 即将上线", 11.5f, 0xFF8F98AA.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8f), dp(9f), dp(8f), dp(9f))
            background = roundBg(0x0FFFFFFF, 0x14FFFFFF, 1f, 10f, host)
            isClickable = true
            setOnClickListener {
                CloudRetouch.submit(CloudRetouch.Request("", emptyMap(), 4096, true, "client")) { r ->
                    cb.onToast(r.error ?: "云端 AI 精修暂不可用")
                }
            }
        }
        body.addView(cloud, lp(MP, WC, l = dp(12f), r = dp(12f), t = dp(4f), b = dp(6f)))
        return root
    }

    private fun refreshBeauty() {
        if (!::brSmooth.isInitialized) return
        ctrl.ensureBeautyAssetsForUi()
        val p = ctrl.doc.retouch
        brSmooth.setValue((p.smooth * 100).roundToInt())
        brWhiten.setValue((p.whiten * 100).roundToInt())
        brEven.setValue((p.even * 100).roundToInt())
        brFace.setValue((p.faceSlim * 100).roundToInt())
        brEye.setValue((p.eyeSize * 100).roundToInt())
        brNose.setValue((p.noseSlim * 100).roundToInt())
        brLip.setValue((p.lipFull * 100).roundToInt())
        brBrow.setValue((p.browLift * 100).roundToInt())
        brSkinTone.setValue((p.skinToneStrength * 100).roundToInt())
        brLipColor.setValue((p.lipColorStrength * 100).roundToInt())
        highlightSwatches(brSkinSwatches, SkinTones.ALL.indexOfFirst { it.id == p.skinTone })
        val lipPresetIdx = when {
            p.lipColor == 0 -> 0
            else -> listOf(
                0,
                0xFFB56868.toInt(), 0xFFE8836E.toInt(), 0xFFD02D3A.toInt(),
                0xFFC93E82.toInt(), 0xFF8C2D55.toInt(), 0xFFC58B7C.toInt(), 0xFFF0704A.toInt(),
            ).indexOf(p.lipColor)
        }
        highlightSwatches(brLipSwatches, lipPresetIdx)
        val customChip = brLipSwatches.getChildAt(brLipSwatches.childCount - 1) as? LinearLayout
        customChip?.getChildAt(0)?.let { dot ->
            dot.tag = customLipColor
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(customLipColor)
                setStroke(dp(if (lipPresetIdx == -1) 2f else 1f),
                    (if (lipPresetIdx == -1) 0xFFFFFFFF else 0x40FFFFFF).toInt())
            }
        }
        val hasFace = ctrl.hasFace()
        val layer = ctrl.beautyLayer()
        brNote.text = when {
            hasFace && layer != null -> "已识别人像 · 美颜作用在「${layer.name}」图层（导入的图片）"
            hasFace -> "已识别人像 · 换肤/磨皮只作用于皮肤，唇色只作用于嘴唇"
            else -> "未识别到人像 · 美颜需要含人物的照片"
        }
        brNote.setTextColor((if (hasFace) 0xFF7E8899 else 0xFFFFB27A).toInt())
    }

    // ================================================================ 混合模式

    private val blendGroups = listOf(
        "正常" to listOf(0, 1),
        "变暗" to listOf(2, 3, 4, 5, 6),
        "变亮" to listOf(7, 8, 9, 10, 11),
        "对比" to listOf(12, 13, 14, 15, 16, 17, 18),
        "差值" to listOf(19, 20, 21, 22),
        "色彩" to listOf(23, 24, 25, 26),
    )

    private fun buildBlend(): View {
        blendBtns.clear()
        val root = LinearLayout(host).apply { orientation = VERTICAL }
        val head = sheetHead("图层混合", "按 Photoshop 默认列表分组", onBack = { show("effects", true) })
        blendCurrentTv = host.tv("当前：正常", 10.5f, 0xFF6E7789.toInt())
        head.addView(blendCurrentTv, lp(WC, WC, l = dp(8f)))
        root.addView(head)
        val (scroll, body) = makeScroll()
        root.addView(scroll, LinearLayout.LayoutParams(MP, WC))

        for ((title, idxs) in blendGroups) {
            body.addView(host.tv(title, 10f, 0xFF6E7789.toInt()).apply { letterSpacing = 0.12f },
                lp(MP, WC, l = dp(14f), r = dp(14f), t = dp(7f), b = dp(4f)))
            for (chunk in idxs.chunked(3)) {
                val row = LinearLayout(host).apply { orientation = HORIZONTAL }
                for (idx in chunk) {
                    val b = host.tv(BlendModes.NAMES[idx], 11.5f, 0xFFC6D0DF.toInt()).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(2f), dp(6f), dp(2f), dp(6f))
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        isClickable = true
                        setOnClickListener {
                            ctrl.setActiveBlend(idx)
                            show("effects", true)
                            cb.onToast("混合模式：${BlendModes.NAMES[idx]}")
                        }
                    }
                    blendBtns.add(idx to b)
                    row.addView(b, lp(0, WC, 1f, l = dp(3f), r = dp(3f)))
                }
                while (row.childCount < 3) row.addView(View(host), lp(0, dp(1f), 1f, l = dp(3f), r = dp(3f)))
                body.addView(row, lp(MP, WC, l = dp(11f), r = dp(11f), b = dp(6f)))
            }
        }
        return root
    }

    private fun paintBlend() {
        if (!::blendCurrentTv.isInitialized) return
        val idx = (ctrl.activeElement()?.blend ?: 0).coerceIn(0, BlendModes.COUNT - 1)
        blendCurrentTv.text = "当前：${BlendModes.NAMES[idx]}"
        for ((i, b) in blendBtns) {
            val on = i == idx
            b.setTextColor(if (on) 0xFFA9DCFF.toInt() else 0xFFC6D0DF.toInt())
            b.background = if (on) roundBg(0x3331A8FF, 0x9E31A8FF.toInt(), 1f, 8f, host)
            else roundBg(0x0AFFFFFF, 0x12FFFFFF, 1f, 8f, host)
            b.setTypeface(b.typeface, if (on) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    // ================================================================ 文字

    private fun hexLong(hex: String): Long = 0xFF000000L or (Integer.parseInt(hex.substring(1), 16).toLong() and 0xFFFFFFL)

    private fun freshTextSpec(l: Layer): TextSpec {
        val content = when (l.kind) {
            LayerKind.TEXT -> "新文字"
            LayerKind.BADGE -> "NEW"
            LayerKind.SHAPE -> "色块"
            else -> "贴花"
        }
        val plain = l.kind == LayerKind.BADGE || l.kind == LayerKind.SHAPE
        return TextSpec(
            text = content, fontSize = 100.0, bold = true,
            fillGradient = !plain, fillColor = 0xFFFFFFFFL, fillColor2 = 0xFFFFD166L, fillAngle = 90.0,
            strokeMode = if (l.kind == LayerKind.TEXT) 1 else 0,
            strokeColor = 0xFF111827L, strokeColor2 = 0xFF31A8FFL, strokeAngle = 90.0, strokeWidth = 8.0,
        )
    }

    private fun buildSwatchBox(group: String): LinearLayout {
        val box = LinearLayout(host).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val list = ArrayList<Pair<String, TextView>>()
        for (hex in palette) {
            val v = TextView(host).apply {
                isClickable = true
                setOnClickListener { pickSwatch(group, hex) }
            }
            list.add(hex to v)
            box.addView(v, LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { rightMargin = dp(7f) })
        }
        swatches[group] = list
        return box
    }

    private fun buildText(): View {
        val root = LinearLayout(host).apply { orientation = VERTICAL }
        root.addView(sheetHead("文字", "独立文字图层 · 修改即预览", action = "恢复默认", onAction = {
            val l = ctrl.activeElement()
            if (l == null || !ctrl.canEditTextOn(l)) {
                cb.onToast("先点「＋ 新建文字」创建文字图层")
            } else {
                val fresh = freshTextSpec(l)
                ctrl.resetText(fresh)
                tstate = fresh
                textLoadedFor = l.id
                syncTextControls(keepInput = false)
                cb.onRequestClose()
            }
        }))
        val newRow = LinearLayout(host).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), 0, dp(14f), dp(4f))
        }
        newRow.addView(host.miniButton("＋ 新建文字") {
            ctrl.addTextLayer()
            refreshText()
        }, lp(WC, WC))
        newRow.addView(host.tv("像 PS 文字层一样可拖动 / 缩放 / 旋转 / 改层级", 10f, 0xFF6E7789.toInt()), lp(0, WC, 1f, l = dp(8f)))
        root.addView(newRow, lp(MP, WC))
        val (scroll, body) = makeScroll()
        root.addView(scroll, LinearLayout.LayoutParams(MP, WC))

        // 内容
        txtInput = EditText(host).apply {
            textSize = 13f
            setTextColor(0xFFEDF2F9.toInt())
            setHintTextColor(0xFF5B6374.toInt())
            hint = "输入文字（≤12 字）"
            filters = arrayOf(InputFilter.LengthFilter(12))
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
            background = roundBg(0x0DFFFFFF, 0x1FFFFFFF, 1f, 10f, host)
            doAfterTextChanged { s ->
                if (textLoading) return@doAfterTextChanged
                val nv = s?.toString() ?: ""
                if (nv == tstate.text) return@doAfterTextChanged
                tstate = tstate.copy(text = nv)
                pushText("修改文字内容", "text:content")
            }
        }
        val contentRow = fieldRow("内容", txtInput)
        contentRow.setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
        body.addView(contentRow, lp(MP, WC))

        // 字号
        fontSizeRow = SliderRow(host, "字号", 0, 500, 100, { "$it" },
            onChange = { v ->
                tstate = tstate.copy(fontSize = v.toDouble())
                pushText("调整文字字号", "text:size")
            },
            labelWidthDp = 54f)
        body.addView(sliderWrap(fontSizeRow), lp(MP, WC, t = dp(1f)))

        // 字重
        val boldRow = LinearLayout(host).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(5f), dp(14f), dp(5f))
        }
        boldRow.addView(host.tv("字重", 11.5f, 0xFF9AA4B6.toInt()), lp(dp(54f), WC))
        swBold = SwitchView(host, true) { on ->
            tstate = tstate.copy(bold = on)
            pushText("切换文字字重", "text:bold")
        }
        boldRow.addView(swBold, lp(WC, WC))
        boldRow.addView(host.tv("粗体", 10.5f, 0xFF6E7789.toInt()), lp(WC, WC, l = dp(8f)))
        body.addView(boldRow, lp(MP, WC))

        // 填充
        val fillBox = LinearLayout(host).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        segFill = SegmentedView(host, listOf("solid" to "单色", "gradient" to "渐变"), "solid", { v ->
            val grad = v == "gradient"
            if (tstate.fillGradient != grad) {
                tstate = tstate.copy(fillGradient = grad)
                pushText("切换填充方式", "text:fillMode")
                syncTextVisibility()
            }
        })
        fillBox.addView(segFill, lp(WC, WC))
        fillBox.addView(host.tv("选渐变后可选颜色 2 与角度", 10f, 0xFF6E7789.toInt()), lp(WC, WC, l = dp(8f)))
        body.addView(fieldRow("填充", fillBox), lp(MP, WC))

        // 填充颜色 1
        val fill1Box = buildSwatchBox("fill1")
        val fill1Row = fieldRow("颜色", fill1Box)
        body.addView(fill1Row, lp(MP, WC))

        // 颜色 2 + 角度（渐变时显示）
        val fill2Box = buildSwatchBox("fill2")
        fill2Row = fieldRow("颜色 2", fill2Box)
        body.addView(fill2Row, lp(MP, WC))
        fillAngleRow = SliderRow(host, "角度", 0, 360, 90, { "$it°" },
            onChange = { v ->
                tstate = tstate.copy(fillAngle = v.toDouble())
                pushText("调整填充角度", "text:fillAngle")
            },
            labelWidthDp = 54f)
        fillAngleWrap = sliderWrap(fillAngleRow)
        body.addView(fillAngleWrap, lp(MP, WC))

        // 描边
        val strokeBox = LinearLayout(host).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        segStroke = SegmentedView(host, listOf("none" to "无", "solid" to "单色", "gradient" to "渐变"), "none", { v ->
            val mode = when (v) { "none" -> 0; "gradient" -> 2; else -> 1 }
            if (tstate.strokeMode != mode) {
                tstate = tstate.copy(strokeMode = mode)
                pushText("切换描边方式", "text:strokeMode")
                syncTextVisibility()
            }
        })
        strokeBox.addView(segStroke, lp(WC, WC))
        body.addView(fieldRow("描边", strokeBox), lp(MP, WC, t = dp(2f)))

        // 描边详细（非「无」时显示）
        val strokeOnly = LinearLayout(host).apply { orientation = VERTICAL }
        strokeWRow = SliderRow(host, "宽度", 0, 20, 8, { "$it" },
            onChange = { v ->
                tstate = tstate.copy(strokeWidth = v.toDouble())
                pushText("调整描边粗细", "text:strokeW")
            },
            labelWidthDp = 54f)
        strokeOnly.addView(sliderWrap(strokeWRow), lp(MP, WC))
        val stroke1Row = fieldRow("颜色", buildSwatchBox("stroke1"))
        strokeOnly.addView(stroke1Row, lp(MP, WC))
        val stroke2Box = buildSwatchBox("stroke2")
        stroke2Row = fieldRow("颜色 2", stroke2Box)
        strokeOnly.addView(stroke2Row, lp(MP, WC))
        strokeAngleRow = SliderRow(host, "角度", 0, 360, 90, { "$it°" },
            onChange = { v ->
                tstate = tstate.copy(strokeAngle = v.toDouble())
                pushText("调整描边角度", "text:strokeAngle")
            },
            labelWidthDp = 54f)
        strokeAngleWrap = sliderWrap(strokeAngleRow)
        strokeOnly.addView(strokeAngleWrap, lp(MP, WC))
        strokeOnlyBox = strokeOnly
        body.addView(strokeOnlyBox, lp(MP, WC))

        // 动作按钮
        val acts = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(8f), dp(14f), dp(6f))
        }
        val cancel = host.ghostButton("取消") {
            val l = ctrl.activeElement()
            if (l == null || !ctrl.canEditTextOn(l)) { cb.onToast("先点「＋ 新建文字」创建文字图层"); return@ghostButton }
            textLoading = false
            val res = ctrl.cancelText()
            textLoadedFor = null
            tstate = res ?: freshTextSpec(l)
            syncTextControls(keepInput = false)
            cb.onRequestClose()
        }
        acts.addView(cancel, lp(0, WC, 1f, r = dp(4f)))
        val apply = host.primaryButton("应用文字") {
            val l = ctrl.activeElement()
            if (l == null || !ctrl.canEditTextOn(l)) { cb.onToast("先点「＋ 新建文字」创建文字图层"); return@primaryButton }
            if (tstate.text.trim().isEmpty()) { cb.onToast("请输入文字"); return@primaryButton }
            ctrl.applyText(tstate)
            textLoadedFor = null
            cb.onRequestClose()
        }
        acts.addView(apply, lp(0, WC, 1f, l = dp(4f)))
        body.addView(acts, lp(MP, WC))

        syncTextControls(keepInput = false)
        return root
    }

    private fun pushText(label: String, key: String) {
        if (textLoading) return
        if (!ctrl.canEditTextOn(ctrl.activeElement())) return
        ctrl.updateActiveText(tstate, label, key, live = true)
    }

    private fun loadTextFor(l: Layer) {
        textLoading = true
        tstate = ctrl.defaultSpec(l)
        txtInput.setText(tstate.text)
        textLoadedFor = l.id
        ctrl.enterTextMode()
        textLoading = false
        syncTextControls(keepInput = true)
    }

    private fun refreshText() {
        if (!::txtInput.isInitialized) return
        val l = ctrl.activeElement()
        // 当前图层不是文字载体（撤销后变回图片/空画布等）：不偷偷改写图片图层，等用户点「＋ 新建文字」
        if (l == null || !ctrl.canEditTextOn(l)) { textLoadedFor = null; return }
        if (textLoadedFor != l.id) loadTextFor(l)
        else syncTextControls(keepInput = txtInput.hasFocus())
    }

    private fun syncTextControls(keepInput: Boolean) {
        if (!::txtInput.isInitialized) return
        val prev = textLoading
        textLoading = true
        if (!keepInput) txtInput.setText(tstate.text)
        fontSizeRow.setValue(tstate.fontSize.roundToInt().coerceIn(0, 500))
        swBold.checked = tstate.bold
        segFill.select(if (tstate.fillGradient) "gradient" else "solid")
        fillAngleRow.setValue(tstate.fillAngle.roundToInt().coerceIn(0, 360))
        strokeWRow.setValue(tstate.strokeWidth.roundToInt().coerceIn(0, 20))
        strokeAngleRow.setValue(tstate.strokeAngle.roundToInt().coerceIn(0, 360))
        segStroke.select(when (tstate.strokeMode) { 0 -> "none"; 2 -> "gradient"; else -> "solid" })
        textLoading = prev
        paintSwatches()
        syncTextVisibility()
    }

    private fun syncTextVisibility() {
        if (!::fill2Row.isInitialized) return
        val fillGrad = tstate.fillGradient
        val strokeOn = tstate.strokeMode != 0
        val strokeGrad = tstate.strokeMode == 2
        fill2Row.visibility = if (fillGrad) VISIBLE else GONE
        fillAngleWrap.visibility = if (fillGrad) VISIBLE else GONE
        strokeOnlyBox.visibility = if (strokeOn) VISIBLE else GONE
        stroke2Row.visibility = if (strokeGrad) VISIBLE else GONE
        strokeAngleWrap.visibility = if (strokeGrad) VISIBLE else GONE
    }

    private fun paintSwatches() {
        for ((group, list) in swatches) {
            val cur = when (group) {
                "fill1" -> tstate.fillColor
                "fill2" -> tstate.fillColor2
                "stroke1" -> tstate.strokeColor
                else -> tstate.strokeColor2
            }
            for ((hex, v) in list) {
                val on = hexLong(hex) == cur
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(hex))
                    if (on) setStroke(dp(2.2f).coerceAtLeast(2), UI.ACCENT)
                    else setStroke(dp(1f).coerceAtLeast(1), 0x55FFFFFF)
                }
            }
        }
    }

    private fun pickSwatch(group: String, hex: String) {
        val c = hexLong(hex)
        val ns = when (group) {
            "fill1" -> tstate.copy(fillColor = c)
            "fill2" -> tstate.copy(fillColor2 = c)
            "stroke1" -> tstate.copy(strokeColor = c)
            else -> tstate.copy(strokeColor2 = c)
        }
        if (ns == tstate) return
        tstate = ns
        pushText(if (group.startsWith("fill")) "修改文字填充颜色" else "修改文字描边颜色", "text:$group")
        paintSwatches()
    }

    // ================================================================ 图层

    private fun buildLayers(): View {
        val root = LinearLayout(host).apply { orientation = VERTICAL }
        // 头部：标题 + 副标题 + 添加图片 / 文件夹
        val head = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(4f), dp(12f), dp(6f))
        }
        val tb = LinearLayout(host).apply { orientation = VERTICAL }
        tb.addView(host.tv("图层", 14f, UI.TXT, bold = true))
        layerSubTv = host.tv("2 个元素 · 图片 0/5 · 拖 ≡ 调层级", 10.5f, 0xFF6E7789.toInt())
        tb.addView(layerSubTv, lp(WC, WC, t = dp(2f)))
        head.addView(tb, lp(0, WC, 1f))
        val addImg = host.miniButton("＋ 添加图片") { cb.onPickImages() }
        head.addView(addImg, lp(WC, WC, l = dp(6f)))
        val addFolder = host.miniButton("＋ 文件夹") { ctrl.addFolder(); refreshLayersTop() }
        head.addView(addFolder, lp(WC, WC, l = dp(6f)))
        root.addView(head, lp(MP, WC))

        val scroll = MaxScrollView(host, dp(226f))
        layersScroll = scroll
        val body = LinearLayout(host).apply { orientation = VERTICAL; setPadding(0, 0, 0, dp(8f)) }
        scroll.addView(body, FrameLayout.LayoutParams(MP, WC))
        root.addView(scroll, LinearLayout.LayoutParams(MP, WC))

        layersListBox = LinearLayout(host).apply { orientation = VERTICAL; setPadding(dp(8f), 0, dp(8f), dp(2f)) }
        body.addView(layersListBox, lp(MP, WC))

        // ---- 图层操作按钮 3×3 ----
        val actWrap = LinearLayout(host).apply { orientation = VERTICAL; setPadding(dp(14f), dp(4f), dp(14f), dp(2f)) }
        fun row3(vararg btns: Pair<String, TextView?>) {
            val row = LinearLayout(host).apply { orientation = HORIZONTAL }
            for ((key, b) in btns) {
                if (b != null) {
                    actBtns[key] = b
                    row.addView(b, lp(0, WC, 1f, l = dp(3f), r = dp(3f)))
                } else {
                    row.addView(View(host), lp(0, dp(1f), 1f))
                }
            }
            actWrap.addView(row, lp(MP, WC, b = dp(6f)))
        }
        fun requireActive(): Layer? {
            val a = ctrl.activeLayer()
            if (a == null) cb.onToast("先选中一个图层或元素")
            return a
        }
        val bTop = actBtn("置顶") { if (requireActive() != null) { ctrl.moveActive(-2); cb.onRequestClose() } }
        val bUp = actBtn("上移") { if (requireActive() != null) { ctrl.moveActive(-1); cb.onRequestClose() } }
        val bDown = actBtn("下移") { if (requireActive() != null) { ctrl.moveActive(1); cb.onRequestClose() } }
        val bBottom = actBtn("置底") { if (requireActive() != null) { ctrl.moveActive(2); cb.onRequestClose() } }
        row3("top" to bTop, "up" to bUp, "down" to bDown, "bottom" to bBottom)

        val bDup = actBtn("复制") {
            if (requireActive() != null) { ctrl.duplicateActive(); cb.onRequestClose() }
        }
        val bDel = actBtn("删除", danger = true) {
            val a = requireActive() ?: return@actBtn
            if (a.isFolder) {
                confirmFolderId = a.id
                renameId = null
                refreshLayers()
            } else {
                ctrl.deleteActive()
            }
        }
        val bNewFolder = actBtn("＋ 文件夹") { ctrl.addFolder(); refreshLayersTop() }
        row3("dup" to bDup, "del" to bDel, "newFolder" to bNewFolder)

        val bGroup = actBtn("编组") { if (requireActive() != null) { ctrl.groupActive(); refreshLayersTop() } }
        val bRename = actBtn("重命名") {
            val a = requireActive() ?: return@actBtn
            renameId = a.id
            confirmFolderId = null
            refreshLayers()
        }
        row3("group" to bGroup, "rename" to bRename, "empty" to null)
        body.addView(actWrap, lp(MP, WC))

        // ---- 背景 ----
        val bgHead = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14f), dp(8f), dp(14f), dp(4f))
        }
        bgHead.addView(host.tv("背景", 11f, 0xFF9AA4B6.toInt(), bold = true), lp(0, WC, 1f))
        val addBg = host.miniButton("＋ 添加背景") {
            bgPaletteOpen = !bgPaletteOpen
            refreshBg()
        }
        bgHead.addView(addBg, lp(WC, WC))
        body.addView(bgHead, lp(MP, WC))

        bgPaletteBox = LinearLayout(host).apply {
            orientation = HORIZONTAL
            setPadding(dp(12f), dp(2f), dp(12f), dp(4f))
            visibility = GONE
        }
        val presets = listOf(
            Triple("白色", "#FFFFFF", 0xFFFFFFFFL),
            Triple("蓝色", "#2F80ED", 0xFF2F80EDL),
            Triple("绿色", "#27AE60", 0xFF27AE60L),
            Triple("黑色", "#000000", 0xFF000000L),
        )
        for ((i, p) in presets.withIndex()) {
            val item = LinearLayout(host).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6f), dp(6f), dp(4f), dp(6f))
                background = roundBg(0x0DFFFFFF, 0x14FFFFFF, 1f, 9f, host)
                isClickable = true
                setOnClickListener {
                    bgPaletteOpen = false
                    ctrl.setBg(Bg(BgKind.SOLID, p.first, p.third))
                    refreshBg()
                }
            }
            val chip = View(host).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(p.second))
                    setStroke(dp(1f).coerceAtLeast(1), 0x66FFFFFF)
                }
            }
            item.addView(chip, lp(dp(18f), dp(18f)))
            item.addView(host.tv(p.first, 11f, 0xFFDCE4F0.toInt()), lp(WC, WC, l = dp(5f)))
            bgPaletteBox.addView(item, lp(0, WC, 1f, l = dp(2f), r = dp(2f)))
        }
        body.addView(bgPaletteBox, lp(MP, WC))

        bgCurrentBox = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), dp(8f), dp(8f), dp(8f))
            background = roundBg(0x09FFFFFF, 0x14FFFFFF, 1f, 12f, host)
        }
        body.addView(bgCurrentBox, lp(MP, WC, l = dp(14f), r = dp(14f), t = dp(2f), b = dp(4f)))
        refreshBg()
        return root
    }

    private fun actBtn(text: String, danger: Boolean = false, onClick: () -> Unit): TextView =
        host.tv(text, 11.5f, if (danger) 0xFFFF8E9C.toInt() else 0xFFDDE6F2.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(4f), dp(8f), dp(4f), dp(8f))
            background = roundBg(0x0DFFFFFF, 0x14FFFFFF, 1f, 9f, host)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun layerIcon(l: Layer): String = when (l.kind) {
        LayerKind.IMAGE -> "image"
        LayerKind.TEXT -> "text"
        LayerKind.BADGE -> "star"
        LayerKind.SHAPE -> "shape"
        LayerKind.FOLDER -> "folderFill"
        else -> "sticker"
    }

    private fun refreshLayers() {
        if (!::layersListBox.isInitialized) return
        val rows = ctrl.rows()
        val elemCount = ctrl.doc.layers.count { !it.isFolder }
        layerSubTv.text = "$elemCount 个元素 · 图片 ${ctrl.doc.imageCount()}/${DecalDoc.Prefs.IMAGE_LIMIT} · 拖 ≡ 调层级"

        // 空画布提示
        layersListBox.removeAllViews()
        rowViews.clear()
        rowNormalBg.clear()
        pendingRenameEt = null

        // 操作按钮可用态
        val hasActive = ctrl.activeLayer() != null
        for ((_, b) in actBtns) {
            b.isEnabled = hasActive
            b.alpha = if (hasActive) 1f else 0.38f
        }

        if (rows.isEmpty()) {
            val empty = LinearLayout(host).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(10f), dp(20f), dp(10f), dp(18f))
            }
            empty.addView(host.tv("画布为空", 12.5f, 0xFFDCE4F0.toInt(), bold = true))
            empty.addView(host.tv("点「＋ 添加图片」开始，或点顶部撤销恢复", 10.5f, 0xFF6E7789.toInt()), lp(WC, WC, t = dp(4f)))
            layersListBox.addView(empty, lp(MP, WC))
        }

        for (r in rows) {
            val l = r.layer
            val isFolder = l.isFolder
            val isActive = l.id == ctrl.doc.activeId
            val hiddenEff = r.hiddenByParent || !l.visible
            val row = LinearLayout(host).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(40f)
                setPadding(dp(4f) + dp(14f) * r.depth, dp(3f), dp(4f), dp(3f))
            }
            val normal = if (isActive) roundBg(0x1F31A8FF, 0x4D31A8FF, 1f, 10f, host) else null
            row.background = normal
            rowNormalBg[l.id] = normal

            if (isFolder) {
                val twist = IconView(host, "down", 0xFF8793A6.toInt(), 2f).apply {
                    rotation = if (l.collapsed) -90f else 0f
                    isClickable = true
                    setOnClickListener { ctrl.toggleCollapsed(l.id) }
                }
                val twistWrap = FrameLayout(host).apply {
                    isClickable = true
                    setOnClickListener { ctrl.toggleCollapsed(l.id) }
                    addView(twist, flp(dp(16f), dp(16f)))
                }
                row.addView(twistWrap, lp(dp(24f), dp(28f)))
                row.addView(host.iconBadge("folderFill", 0x26FFC46E, 0xFFFFC46E.toInt(), 24f), lp(dp(24f), dp(24f), l = dp(2f)))
            } else {
                val accent = DocRenderer.layerAccent(l)
                val bmp = if (l.kind == LayerKind.IMAGE) ctrl.bitmapFor(l) else null
                if (bmp != null) {
                    val iv = ImageView(host).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setImageBitmap(bmp)
                        background = roundBg(0xFF1D212C.toInt(), 0x1FFFFFFF, 1f, 8f, host)
                        clipToOutline = true
                    }
                    row.addView(iv, lp(dp(26f), dp(26f), l = dp(4f)))
                } else {
                    val bg = (0x24 shl 24) or (accent and 0xFFFFFF)
                    row.addView(host.iconBadge(layerIcon(l), bg, accent, 26f), lp(dp(26f), dp(26f), l = dp(4f)))
                }
            }

            if (renameId == l.id) {
                val et = EditText(host).apply {
                    setText(l.name)
                    setSelection(text.length)
                    textSize = 12.5f
                    setTextColor(0xFFEDF2F9.toInt())
                    isSingleLine = true
                    inputType = InputType.TYPE_CLASS_TEXT
                    imeOptions = EditorInfo.IME_ACTION_DONE
                    filters = arrayOf(InputFilter.LengthFilter(24))
                    setPadding(dp(7f), dp(4f), dp(7f), dp(4f))
                    background = roundBg(0x1F31A8FF, 0x9E31A8FF.toInt(), 1f, 8f, host)
                    setOnEditorActionListener { _, actionId, _ ->
                        if (actionId == EditorInfo.IME_ACTION_DONE) {
                            commitRename(l.id, text.toString())
                            true
                        } else false
                    }
                    onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
                        if (!hasFocus && renameId == l.id) commitRename(l.id, text.toString())
                    }
                }
                pendingRenameEt = et
                row.addView(et, lp(0, WC, 1f, l = dp(7f), r = dp(4f)))
            } else {
                val nameTv = host.tv(l.name, 12.5f, if (hiddenEff) 0xFF5B6374.toInt() else if (isFolder && isActive) 0xFFFFE0AE.toInt() else 0xFFDCE6F2.toInt(), bold = isActive)
                nameTv.maxLines = 1
                nameTv.ellipsize = TextUtils.TruncateAt.END
                row.addView(nameTv, lp(0, WC, 1f, l = dp(7f), r = dp(4f)))
                if (isFolder) {
                    val cnt = ctrl.descendants(l).size
                    row.addView(host.tv("$cnt 项", 10f, 0xFF6E7789.toInt()), lp(WC, WC, r = dp(4f)))
                }
            }

            // 眼睛
            val eyeIcon = if (l.visible && !r.hiddenByParent) "eye" else "eyeOff"
            val eye = IconView(host, eyeIcon, if (hiddenEff) 0xFF5B6374.toInt() else 0xFF9BD8FF.toInt(), 1.8f).apply {
                isClickable = true
                setOnClickListener { ctrl.toggleVisible(l.id) }
            }
            val eyeWrap = FrameLayout(host).apply {
                isClickable = true
                setOnClickListener { ctrl.toggleVisible(l.id) }
                addView(eye, flp(dp(19f), dp(19f)))
            }
            row.addView(eyeWrap, lp(dp(30f), dp(30f)))

            // 拖拽握柄
            val grip = IconView(host, "grip", 0xFF69748A.toInt(), 1.8f).apply {
                setOnTouchListener(DragTouch(l.id, this))
            }
            val gripWrap = FrameLayout(host).apply {
                addView(grip, flp(dp(18f), dp(18f)))
            }
            row.addView(gripWrap, lp(dp(26f), dp(30f)))

            // 行点击：激活选中
            row.isClickable = true
            row.setOnClickListener {
                if (renameId != null && renameId != l.id) renameId = null
                ctrl.activate(l.id, true)
            }
            row.setOnLongClickListener {
                renameId = l.id
                confirmFolderId = null
                refreshLayers()
                true
            }
            rowViews[l.id] = row
            layersListBox.addView(row, lp(MP, WC, b = dp(1f)))

            // 文件夹删除确认（两态）
            if (isFolder && confirmFolderId == l.id) {
                val confirm = LinearLayout(host).apply {
                    orientation = VERTICAL
                    setPadding(dp(14f) + dp(14f) * r.depth, dp(4f), dp(8f), dp(6f))
                }
                confirm.addView(host.tv("删除文件夹「${l.name}」？", 11.5f, 0xFFFFC46E.toInt(), bold = true))
                val btns = LinearLayout(host).apply {
                    orientation = HORIZONTAL
                    setPadding(0, dp(6f), 0, 0)
                }
                fun confirmBtn(text: String, tint: Int, onClick: () -> Unit): TextView =
                    host.tv(text, 10.5f, tint, bold = true).apply {
                        gravity = Gravity.CENTER
                        setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
                        background = roundBg(0x14FFFFFF, 0x1FFFFFFF, 1f, 8f, host)
                        isClickable = true
                        setOnClickListener { onClick() }
                    }
                val bAll = confirmBtn("连同内容删除", 0xFFFF8E9C.toInt()) {
                    confirmFolderId = null
                    ctrl.deleteFolder(l.id, true)
                    refreshLayers()
                }
                val bOnly = confirmBtn("仅删文件夹", 0xFFDDE6F2.toInt()) {
                    confirmFolderId = null
                    ctrl.deleteFolder(l.id, false)
                    refreshLayers()
                }
                val bCancel = confirmBtn("取消", 0xFF9AA4B6.toInt()) {
                    confirmFolderId = null
                    refreshLayers()
                }
                btns.addView(bAll, lp(0, WC, 1f, r = dp(3f)))
                btns.addView(bOnly, lp(0, WC, 1f, l = dp(3f), r = dp(3f)))
                btns.addView(bCancel, lp(0, WC, 1f, l = dp(3f)))
                confirm.addView(btns, lp(MP, WC))
                layersListBox.addView(confirm, lp(MP, WC, b = dp(2f)))
            }
        }
        refreshBg()

        // 重命名输入框取焦弹键盘
        pendingRenameEt?.let { et ->
            et.post {
                et.requestFocus()
                et.setSelection(et.text.length)
                try {
                    val imm = host.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                    imm.showSoftInput(et, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Exception) {}
            }
        }
    }

    private fun refreshLayersTop() {
        refreshLayers()
        if (::layersScroll.isInitialized) layersScroll.post { layersScroll.scrollTo(0, 0) }
    }

    private fun commitRename(id: String, raw: String) {
        if (renameId != id) return
        renameId = null
        val name = raw.trim()
        if (name.isEmpty()) {
            cb.onToast("名称不能为空")
            refreshLayers()
            return
        }
        ctrl.rename(id, name)
        refreshLayers()
    }

    private fun refreshBg() {
        if (!::bgPaletteBox.isInitialized) return
        bgPaletteBox.visibility = if (bgPaletteOpen) VISIBLE else GONE
        bgCurrentBox.removeAllViews()
        val bg = ctrl.doc.bg
        val chip = FrameLayout(host)
        val cs = dp(34f)
        when {
            bg == null -> {
                // 透明背景：用棋盘格小图标示意，和 PS 里的透明底一致
                chip.background = roundBg(0xFFFFFFFF.toInt(), 0x40FFFFFF, 1f, 9f, host)
                val cells = LinearLayout(host).apply { orientation = VERTICAL }
                val n = 4; val cell = dp(34f) / n
                for (r in 0 until n) {
                    val row = LinearLayout(host).apply { orientation = HORIZONTAL }
                    for (c in 0 until n) {
                        row.addView(View(host).apply {
                            setBackgroundColor(if ((r + c) % 2 == 0) 0xFF4A505E.toInt() else 0xFF2A2E38.toInt())
                        }, LinearLayout.LayoutParams(cell, cell))
                    }
                    cells.addView(row)
                }
                chip.addView(cells, flp(dp(34f), dp(34f)))
            }
            bg.kind == BgKind.SCENE -> chip.background = gradientBg(intArrayOf(0xFF3C4250.toInt(), 0xFF272C38.toInt(), 0xFF151820.toInt()), 9f, host, 0x33FFFFFF)
            else -> chip.background = roundBg((0xFF000000L or (bg.color and 0xFFFFFF)).toInt(), 0x40FFFFFF, 1f, 9f, host)
        }
        bgCurrentBox.addView(chip, lp(cs, cs))
        val tb = LinearLayout(host).apply { orientation = VERTICAL }
        val title: String
        val sub: String
        if (bg == null) {
            title = "无背景"; sub = "透明画布（显示棋盘格）"
        } else if (bg.kind == BgKind.SCENE) {
            title = "场景照片"; sub = "内置场景插画 · 可删除换单色背景"
        } else {
            title = "单色背景 · ${bg.name}"
            sub = "#%06X".format(bg.color and 0xFFFFFF)
        }
        tb.addView(host.tv(title, 12f, 0xFFEDF1F7.toInt(), bold = true))
        tb.addView(host.tv(sub, 10f, 0xFF6E7789.toInt()), lp(WC, WC, t = dp(2f)))
        bgCurrentBox.addView(tb, lp(0, WC, 1f, l = dp(9f)))
        if (bg != null) {
            val del = host.iconButton("trash", 30f, 0xFFFF8E9C.toInt(), 1.8f) { ctrl.clearBg(); refreshLayers() }
            bgCurrentBox.addView(del, lp(dp(30f), dp(30f)))
        }
    }

    /** 图层拖拽握柄：上下拖动排序，拖到文件夹行中部 = 放进文件夹；否则按目标上/下半区插入前/后。 */
    private inner class DragTouch(private val id: String, private val handle: View) : View.OnTouchListener {
        private var active = false
        private var lastTarget: String? = null
        private var lastInto = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    active = true
                    lastTarget = null
                    lastInto = false
                    handle.alpha = 0.45f
                    disallowIntercept(v, true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!active) return true
                    val y = e.rawY
                    var bestId: String? = null
                    var bestInto = false
                    for ((rid, rv) in rowViews) {
                        if (rid == id) continue
                        val loc = IntArray(2)
                        rv.getLocationOnScreen(loc)
                        val top = loc[1].toFloat()
                        val bot = top + rv.height
                        if (y >= top - dp(6f) && y <= bot + dp(6f)) {
                            val l = ctrl.doc.byId(rid) ?: continue
                            val rel = ((y - top) / rv.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            bestId = rid
                            bestInto = l.isFolder && rel in 0.25f..0.75f
                            break
                        }
                    }
                    if (bestId != lastTarget || bestInto != lastInto) {
                        dragHighlightId?.let { old ->
                            rowViews[old]?.background = rowNormalBg[old]
                        }
                        lastTarget = bestId
                        lastInto = bestInto
                        dragHighlightId = bestId
                        if (bestId != null) {
                            rowViews[bestId]?.background = roundBg(
                                if (bestInto) 0x2EFFC46E else 0x2231A8FF,
                                if (bestInto) 0xB3FFC46E.toInt() else 0x9931A8FF.toInt(), 1f, 10f, host
                            )
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!active) return false
                    active = false
                    handle.alpha = 1f
                    disallowIntercept(v, false)
                    val t = lastTarget
                    val into = lastInto
                    dragHighlightId = null
                    lastTarget = null
                    lastInto = false
                    if (e.actionMasked == MotionEvent.ACTION_UP && t != null) {
                        var after = false
                        if (!into) {
                            val rv = rowViews[t]
                            if (rv != null) {
                                val loc = IntArray(2)
                                rv.getLocationOnScreen(loc)
                                after = e.rawY > loc[1] + rv.height / 2f
                            }
                        }
                        ctrl.dragDrop(id, t, into, after)
                        refreshLayers()
                    } else {
                        refreshLayers()
                    }
                    return true
                }
            }
            return false
        }

        private fun disallowIntercept(v: View, disallow: Boolean) {
            var p = v.parent
            while (p != null) {
                p.requestDisallowInterceptTouchEvent(disallow)
                p = p.parent
            }
        }
    }

    // ================================================================ 导出

    private fun buildExport(): View {
        val root = LinearLayout(host).apply { orientation = VERTICAL }
        root.addView(sheetHead("导出", "正常贴花照片 · 不含深度预览"))
        val (scroll, body) = makeScroll()
        root.addView(scroll, LinearLayout.LayoutParams(MP, WC))

        val resBox = LinearLayout(host).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        exResSeg = SegmentedView(host, listOf("4096" to "4096 上限", "2048" to "2048"), ctrl.prefs.exportRes.toString(), { v ->
            if (v == "4096" && !ctrl.isProActive()) {
                cb.onToast("4096 高清导出为 Pro 权益 · 可在「我的」用兑换码开通")
                refreshExport()
            } else {
                ctrl.updatePrefs(ctrl.prefs.copy(exportRes = v.toInt()))
                cb.onToast("默认导出分辨率已设为 $v px")
                refreshExport()
            }
        })
        resBox.addView(exResSeg, lp(WC, WC))
        resBox.addView(host.tv("长边像素", 10f, 0xFF6E7789.toInt()), lp(WC, WC, l = dp(8f)))
        body.addView(fieldRow("分辨率", resBox), lp(MP, WC, t = dp(2f)))

        val fmtBox = LinearLayout(host).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        exFmtSeg = SegmentedView(host, listOf("jpeg" to "JPEG 95%", "png" to "PNG"), if (ctrl.prefs.exportPng) "png" else "jpeg", { v ->
            ctrl.updatePrefs(ctrl.prefs.copy(exportPng = v == "png"))
            cb.onToast("默认导出格式已设为 ${if (v == "png") "PNG" else "JPEG 95%"}")
            refreshExport()
        })
        fmtBox.addView(exFmtSeg, lp(WC, WC))
        body.addView(fieldRow("格式", fmtBox), lp(MP, WC))

        // 画布与输出
        val outRow = LinearLayout(host).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(46f); setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
        }
        outRow.addView(host.iconBadge("image", 0x1F31A8FF, 0xFF9BD8FF.toInt(), 26f), lp(dp(26f), dp(26f)))
        val outTb = LinearLayout(host).apply { orientation = VERTICAL }
        outTb.addView(host.tv("画布与输出", 12.5f, 0xFFEDF1F7.toInt(), bold = true))
        exOutNote = host.tv("", 10.5f, 0xFF6E7789.toInt()).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        outTb.addView(exOutNote, lp(WC, WC, t = dp(2f)))
        outRow.addView(outTb, lp(0, WC, 1f, l = dp(9f), r = dp(6f)))
        exOutVal = host.valueChip("1080×1920")
        outRow.addView(exOutVal, lp(WC, WC))
        body.addView(outRow, lp(MP, WC))
        body.addView(divider(), lp(MP, dp(1f), l = dp(14f), r = dp(14f)))

        body.addView(listRow("download", "保存到相册", "Pictures/XiuGeXiaoTu/ · 导出完成后提示"), lp(MP, WC))

        val acts = LinearLayout(host).apply { setPadding(dp(14f), dp(8f), dp(14f), dp(4f)) }
        val saveBtn = host.primaryButton("保存到相册") {
            if (exporting) return@primaryButton
            exporting = true
            cb.onToast("正在导出 · 合成并写入相册…")
            ctrl.exportToGallery { ok, msg ->
                exporting = false
                cb.onToast(msg)
                if (ok) cb.onRequestClose()
            }
        }
        acts.addView(saveBtn, LinearLayout.LayoutParams(MP, dp(42f)))
        body.addView(acts, lp(MP, WC))
        refreshExport()
        return root
    }

    private fun refreshExport() {
        if (!::exResSeg.isInitialized) return
        val pro = ctrl.isProActive()
        exResSeg.select(if (ctrl.prefs.exportRes >= 4096 && pro) "4096" else if (ctrl.prefs.exportRes >= 4096) "2048" else "2048")
        exFmtSeg.select(if (ctrl.prefs.exportPng) "png" else "jpeg")
        val cap = if (pro) ctrl.prefs.exportRes else minOf(ctrl.prefs.exportRes, EditorController.FREE_EXPORT_CAP)
        exOutNote.text = "画布 ${ctrl.projectW} × ${ctrl.projectH} px · 输出上限 ${cap} px" +
            if (pro) "（Pro 已生效）" else "（免费版最长边 2048 · Pro 解锁 4096）"
        val (w, h) = ctrl.exportDimensions()
        exOutVal.text = "${w}×${h}"
    }
}
