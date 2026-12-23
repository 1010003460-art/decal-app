package com.wancai.decal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import com.wancai.decal.shared.CanvasPreset
import com.wancai.decal.shared.CanvasPresets
import kotlin.math.max
import kotlin.math.roundToInt

/** 新建项目页：首次启动先定画布像素（6 个常用预设 + 自定义宽高 / 锁定比例 / 交换）。 */
class CreateScreen(
    context: Context,
    private val onCreated: (Int, Int) -> Unit,
    private val onMine: () -> Unit,
) : FrameLayout(context) {

    private val etW: EditText
    private val etH: EditText
    private val msgTv: TextView
    private val ratioChip: TextView
    private val hintTv: TextView
    private val createBtn: LinearLayout
    private val createDim: TextView
    private val lockBtn: FrameLayout
    private val lockIcon: IconView
    private val swapBtn: FrameLayout
    private val cards = LinkedHashMap<String, Pair<LinearLayout, FrameLayout>>()
    private val glyphShapes = HashMap<String, View>()

    private var locked = true
    private var ratio = 9.0 / 16.0
    private var updating = false
    private var closed = false

    init {
        visibility = GONE
        background = gradientBg(intArrayOf(0xFF0F1B2C.toInt(), 0xFF0A0C12.toInt(), 0xFF0A0C12.toInt()), 0f, context)

        val scroll = ScrollView(context).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER }
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(42f), dp(18f), dp(18f))
        }
        scroll.addView(content, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // ---- 顶部：Logo + 标题 + 「我的」 ----
        val top = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP }
        val logo = ImageView(context).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        top.addView(logo, LinearLayout.LayoutParams(dp(40f), dp(40f)))
        val titleBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        titleBox.addView(context.tv("新建项目", 20f, UI.TXT, bold = true))
        titleBox.addView(context.tv("先定画布像素大小，再开始修图创作", 11f, 0xFF8490A4.toInt()), LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
        top.addView(titleBox, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(11f) })
        val mineBtn = context.tv("我的", 10f, 0xFF9FE8F5.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = roundBg(0x1F2FB6C8, 0x3D5FE3F7, 1f, 999f, context)
            isClickable = true
            setOnClickListener { onMine() }
        }
        top.addView(mineBtn)
        content.addView(top, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14f) })

        // ---- 常用预设 ----
        val secHead = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        secHead.addView(context.tv("常用预设", 12f, 0xFFDCE4F0.toInt(), bold = true))
        secHead.addView(context.tv("点一下直接套用尺寸", 10f, 0xFF657084.toInt()), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.END
        })
        content.addView(secHead, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(7f) })

        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (rowIdx in 0 until 3) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (col in 0 until 2) {
                val idx = rowIdx * 2 + col
                if (idx >= CanvasPresets.ALL.size) break
                val p = CanvasPresets.ALL[idx]
                val card = buildPresetCard(p)
                row.addView(card, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = if (col == 1) dp(4f) else 0
                    rightMargin = if (col == 0) dp(4f) else 0
                })
            }
            grid.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8f) })
        }
        content.addView(grid)

        // ---- 自定义尺寸 ----
        val custom = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(11f))
            background = roundBg(0x09FFFFFF, 0x14FFFFFF, 1f, 16f, context)
        }
        val cHead = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        cHead.addView(context.tv("自定义尺寸", 12f, 0xFFDCE4F0.toInt(), bold = true))
        ratioChip = context.tv("9:16 · 竖版", 10f, 0xFF9BD8FF.toInt(), bold = true).apply {
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f)); background = roundBg(0x1A31A8FF, 0x3831A8FF, 1f, 999f, context)
        }
        cHead.addView(ratioChip, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8f); gravity = Gravity.CENTER_VERTICAL })
        cHead.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        custom.addView(cHead, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(9f) })

        val sizeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        etW = buildDimInput("宽", "1080")
        etH = buildDimInput("高", "1920")
        sizeRow.addView(etW.parent as View, LinearLayout.LayoutParams(0, dp(42f), 1f))
        sizeRow.addView(context.tv("×", 12f, 0xFF66738A.toInt()).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(dp(15f), dp(42f)))
        sizeRow.addView(etH.parent as View, LinearLayout.LayoutParams(0, dp(42f), 1f))
        swapBtn = smallIconBtn("swap") {
            val a = etW.text.toString(); val b = etH.text.toString()
            updating = true
            etW.setText(b); etH.setText(a)
            if (locked) ratio = if (ratio > 0) 1.0 / ratio else 1.0
            updating = false
            refresh()
            onToast("已交换宽高")
        }
        sizeRow.addView(swapBtn, LinearLayout.LayoutParams(dp(34f), dp(42f)).apply { leftMargin = dp(7f) })
        lockBtn = FrameLayout(context)
        lockIcon = IconView(context, "lock", UI.CYAN, 1.8f)
        lockBtn.addView(lockIcon, FrameLayout.LayoutParams(dp(16f), dp(16f), Gravity.CENTER))
        lockBtn.isClickable = true
        lockBtn.setOnClickListener {
            locked = !locked
            if (locked) {
                val w = etW.text.toString().toIntOrNull() ?: 0
                val h = etH.text.toString().toIntOrNull() ?: 0
                if (w > 0 && h > 0) ratio = w.toDouble() / h
            }
            refresh()
            onToast(if (locked) "已锁定宽高比 · 改一边自动算另一边" else "已解锁比例 · 宽高可独立设置")
        }
        sizeRow.addView(lockBtn, LinearLayout.LayoutParams(dp(34f), dp(42f)).apply { leftMargin = dp(6f) })
        custom.addView(sizeRow)

        msgTv = context.tv("", 10.5f, 0xFF6E7789.toInt()).apply {
            minHeight = dp(16f)
            setPadding(dp(2f), dp(7f), dp(2f), 0)
        }
        custom.addView(msgTv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content.addView(custom, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 占位把底部按钮推下去
        content.addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))

        // ---- 底部创建 ----
        createBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            background = gradientBg(intArrayOf(0xFF6CC6FF.toInt(), 0xFF31A8FF.toInt()), 15f, context, 0x55FFFFFF)
            isClickable = true
            setOnClickListener { submit() }
        }
        createBtn.addView(context.tv("创建画布", 15f, UI.ACCENT_INK, bold = true))
        createDim = context.tv("1080 × 1920", 11.5f, 0x9E03131F.toInt(), bold = true).apply {
            setPadding(dp(8f), 0, 0, 0)
        }
        createBtn.addView(createDim)
        content.addView(createBtn, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(50f)).apply { topMargin = dp(14f) })
        hintTv = context.tv("画布尺寸决定构图比例与导出上限 · 创建后可在「⋯ 更多」重新新建", 10f, 0xFF5F6B7E.toInt()).apply {
            gravity = Gravity.CENTER
            setPadding(dp(2f), dp(8f), dp(2f), 0)
        }
        content.addView(hintTv, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun dp(v: Float): Int = context.dp(v)

    private fun onToast(msg: String) {
        (context as? MainActivity)?.showToast(msg)
    }

    private fun buildDimInput(label: String, init: String): EditText {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), 0, dp(8f), 0)
            background = roundBg(0x52000000, 0x1AFFFFFF, 1f, 11f, context)
        }
        box.addView(context.tv(label, 10f, 0xFF6E7A8E.toInt()))
        val et = EditText(context).apply {
            setText(init); setTextColor(Color.WHITE); textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(5))
            gravity = Gravity.CENTER
            background = null; setPadding(0, 0, 0, 0)
            isSingleLine = true
            includeFontPadding = false
        }
        box.addView(et, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        box.addView(context.tv("px", 9.5f, 0xFF5E6A7E.toInt()))
        et.doAfterTextChanged { s ->
            if (updating) return@doAfterTextChanged
            onDimChanged(et, s?.toString() ?: "")
        }
        return et
    }

    private fun onDimChanged(et: EditText, input: String) {
        val whichW = et === etW
        val cleaned = input.filter { it.isDigit() }.trimStart('0').take(5)
        if (cleaned != input) {
            updating = true
            et.setText(cleaned); et.setSelection(cleaned.length)
            updating = false
        }
        val n = cleaned.toIntOrNull()
        if (locked && cleaned.isNotEmpty() && n != null && n > 0 && ratio > 0) {
            updating = true
            if (whichW) {
                val h = (n / ratio).roundToInt().coerceIn(1, 99999)
                etH.setText(h.toString())
            } else {
                val w = (n * ratio).roundToInt().coerceIn(1, 99999)
                etW.setText(w.toString())
            }
            updating = false
        }
        refresh()
    }

    private fun buildPresetCard(p: CanvasPreset): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9f), dp(9f), dp(8f), dp(9f))
        }
        val glyph = FrameLayout(context).apply { background = roundBg(0x52000000, 0x12FFFFFF, 1f, 9f, context) }
        val r = p.w.toDouble() / p.h
        val gw = if (r >= 1) 24 else max(8, (24 * r).roundToInt())
        val gh = if (r >= 1) max(8, (24 / r).roundToInt()) else 24
        val shape = View(context)
        glyph.addView(shape, FrameLayout.LayoutParams(dp(gw.toFloat()), dp(gh.toFloat()), Gravity.CENTER))
        card.addView(glyph, LinearLayout.LayoutParams(dp(34f), dp(34f)))
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(context.tv(p.name, 12f, 0xFFEEF3FA.toInt(), bold = true).apply { maxLines = 1 })
        texts.addView(context.tv("${p.w} × ${p.h}", 10f, 0xFF7D8A9E.toInt()).apply { maxLines = 1 }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2f) })
        texts.addView(context.tv(p.tag, 9.5f, 0xFF5F6C80.toInt()).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(1f) })
        card.addView(texts, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(9f) })
        card.isClickable = true
        card.setOnClickListener {
            updating = true
            etW.setText(p.w.toString()); etH.setText(p.h.toString())
            ratio = p.w.toDouble() / p.h
            updating = false
            refresh()
            onToast("已套用「${p.name}」预设 · ${p.w} × ${p.h} px")
        }
        cards[p.key] = card to glyph
        glyphShapes[p.key] = shape
        return card
    }

    private fun smallIconBtn(kind: String, onClick: () -> Unit): FrameLayout {
        val box = FrameLayout(context)
        val iv = IconView(context, kind, 0xFFB9C4D4.toInt(), 1.8f)
        box.addView(iv, FrameLayout.LayoutParams(dp(16f), dp(16f), Gravity.CENTER))
        box.isClickable = true
        box.setOnClickListener { onClick() }
        return box
    }

    // ---------------------------------------------------------------- 打开 / 刷新 / 提交

    fun open(w: Int, h: Int, closingHint: String? = null) {
        closed = false
        updating = true
        etW.setText(w.toString()); etH.setText(h.toString())
        ratio = w.toDouble() / h.coerceAtLeast(1)
        locked = true
        updating = false
        hintTv.text = closingHint ?: "画布尺寸决定构图比例与导出上限 · 创建后可在「⋯ 更多」重新新建"
        refresh()
        visibility = VISIBLE
        alpha = 0f; translationY = -dp(14f).toFloat()
        animate().alpha(1f).translationY(0f).setDuration(240).start()
    }

    fun close() {
        if (closed) return
        closed = true
        animate().alpha(0f).translationY(-dp(10f).toFloat()).setDuration(180).withEndAction {
            if (closed) visibility = GONE
        }.start()
    }

    private fun refresh() {
        val ws = etW.text.toString(); val hs = etH.text.toString()
        val w = ws.toIntOrNull(); val h = hs.toIntOrNull()
        val allow = ws.isNotEmpty() && hs.isNotEmpty() && w != null && h != null && w >= 64 && h >= 64
        val selectedKey = if (w != null && h != null) CanvasPresets.ALL.firstOrNull { it.w == w && it.h == h }?.key else null

        for ((key, pair) in cards) {
            val (card, glyph) = pair
            val on = key == selectedKey
            val r = CanvasPresets.ALL.first { it.key == key }.let { it.w.toDouble() / it.h }
            card.background = if (on) roundBg(0x2231A8FF, 0x9E31A8FF.toInt(), 1f, 14f, context)
            else roundBg(0x0AFFFFFF, 0x14FFFFFF, 1f, 14f, context)
            val shape = glyphShapes[key]
            shape?.background = gradientBg(
                if (on) intArrayOf(0xFF5FE3F7.toInt(), 0xFF31A8FF.toInt()) else intArrayOf(0xFF5FBBFF.toInt(), 0xFF8C7CFF.toInt()),
                2.5f, context, 0x47FFFFFF
            )
        }

        val err: String = when {
            ws.isEmpty() -> "请输入画布宽度（64–8192 px）"
            w == null || w < 64 || w > 8192 -> "宽度需在 64–8192 px 之间"
            hs.isEmpty() -> "请输入画布高度（64–8192 px）"
            h == null || h < 64 || h > 8192 -> "高度需在 64–8192 px 之间"
            else -> CanvasPresets.validate(w, h) ?: ""
        }
        val ok = err.isEmpty()
        if (!ok) {
            ratioChip.text = "—"
            msgTv.text = err
            msgTv.setTextColor(0xFFFF93A2.toInt())
            createDim.text = "${ws.ifEmpty { "?" }} × ${hs.ifEmpty { "?" }}"
            createBtn.alpha = 0.36f
            createBtn.isEnabled = false
        } else {
            val ww = w!!; val hh = h!!
            ratioChip.text = "${CanvasPresets.ratioLabel(ww, hh)} · ${if (ww > hh) "横版" else if (ww < hh) "竖版" else "方图"}"
            msgTv.setTextColor(if (selectedKey != null) 0xFF6E7789.toInt() else 0xFF8FD9FF.toInt())
            val hit = CanvasPresets.ALL.firstOrNull { it.key == selectedKey }
            msgTv.text = if (hit != null) "已套用「${hit.name}」预设 · ${hit.w} × ${hit.h} px"
            else "自定义画布 · ${ww} × ${hh} px（%.1f 百万像素）".format(ww * hh / 1e6)
            createBtn.alpha = 1f
            createBtn.isEnabled = true
            createDim.text = "$ww × $hh"
        }
        // 比例锁按钮样式
        lockBtn.background = if (locked) roundBg(0x212FB6C8, 0x6B5FE3F7, 1f, 11f, context)
        else roundBg(0x0DFFFFFF, 0x1AFFFFFF, 1f, 11f, context)
        lockIcon.setTintColor(if (locked) UI.CYAN else 0xFFB9C4D4.toInt())
        swapBtn.background = roundBg(0x0DFFFFFF, 0x1AFFFFFF, 1f, 11f, context)
    }

    private fun submit() {
        val w = etW.text.toString().toIntOrNull()
        val h = etH.text.toString().toIntOrNull()
        if (w == null || h == null) { onToast("请输入画布尺寸"); return }
        val err = CanvasPresets.validate(w, h)
        if (err != null) { onToast(err); return }
        onCreated(w, h)
    }
}
