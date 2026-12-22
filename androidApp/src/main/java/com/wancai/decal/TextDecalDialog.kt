package com.wancai.decal

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * 「文字」编辑对话框（Android 版）：
 * 实时预览 + 文字输入 + 字号/粗体 + 填充（单色/渐变 + 两色 + 角度）+ 描边（无/单色/渐变 + 宽度 + 颜色 + 角度）。
 * 颜色选择器：常用色板 + 十六进制输入。iOS 的 ContentView 文字面板做同样的事。
 */
class TextDecalDialog(
    private val activity: Activity,
    initial: TextDecalStyle,
    private val onApply: (TextDecalStyle) -> Unit,
) {
    private val style = initial.copy()
    private var preview: ImageView? = null
    private var fillColor2Row: View? = null
    private var fillAngleRow: View? = null
    private var strokeWidthRow: View? = null
    private var strokeColor1Row: View? = null
    private var strokeColor2Row: View? = null
    private var strokeAngleRow: View? = null

    fun show() {
        val ctx = activity
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(10f), dp(18f), dp(4f))
        }
        val scroll = ScrollView(ctx).apply { addView(content) }

        val pv = ImageView(ctx).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackground(roundRect(0xFF14171B.toInt(), C_LINE, 10f))
            setPadding(dp(8f), dp(8f), dp(8f), dp(8f))
        }
        preview = pv
        content.addView(
            pv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(110f)).apply {
                bottomMargin = dp(10f)
            },
        )

        val edit = EditText(ctx).apply {
            setText(style.text)
            hint = "输入文字（可换行）"
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF6E7782.toInt())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setSingleLine(false)
            minLines = 1
            maxLines = 3
            filters = arrayOf(InputFilter.LengthFilter(120))
            setBackground(roundRect(0xFF12151A.toInt(), C_LINE, 8f))
            setPadding(dp(10f), dp(8f), dp(10f), dp(8f))
        }
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                style.text = s?.toString() ?: ""
                refreshPreview()
            }
        })
        content.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 字号 + 粗体
        val sizeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sizeBox = sliderBox(
            "字号", 160, (style.fontSize - 40f).roundToInt().coerceIn(0, 160), { p -> "${p + 40}" },
        ) { p ->
            style.fontSize = (p + 40).toFloat()
            refreshPreview()
        }
        sizeRow.addView(sizeBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val boldChip = TextView(ctx).apply {
            text = "粗体"
            textSize = 12f
            gravity = Gravity.CENTER
            isClickable = true
        }
        fun paintBold() {
            val on = style.bold
            boldChip.background = roundRect(if (on) C_ON else C_CHIP, if (on) C_ON_LINE else C_LINE, 8f)
            boldChip.setTextColor(if (on) C_ON_TEXT else Color.WHITE)
        }
        boldChip.setOnClickListener {
            style.bold = !style.bold
            paintBold()
            refreshPreview()
        }
        paintBold()
        sizeRow.addView(boldChip, LinearLayout.LayoutParams(dp(56f), dp(36f)).apply { leftMargin = dp(8f) })
        content.addView(sizeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8f)
        })

        // 填充
        content.addView(sectionTitle("填充颜色"), topMargin(12f))
        content.addView(
            seg(listOf("单色", "渐变"), style.fillMode) { v ->
                style.fillMode = v
                updateVisibility()
                refreshPreview()
            },
            topMargin(4f),
        )
        content.addView(
            colorRow("填充颜色 1", { style.fillColor }, { style.fillColor = it }) { refreshPreview() },
            topMargin(6f),
        )
        val f2 = colorRow("填充颜色 2", { style.fillColor2 }, { style.fillColor2 = it }) { refreshPreview() }
        fillColor2Row = f2
        content.addView(f2, topMargin(2f))
        val fAngle = sliderBox(
            "填充渐变角度", 360, style.fillAngle.roundToInt().coerceIn(0, 360), { v -> "$v°" },
        ) { p ->
            style.fillAngle = p.toFloat()
            refreshPreview()
        }
        fillAngleRow = fAngle
        content.addView(fAngle, topMargin(6f))

        // 描边
        content.addView(sectionTitle("文字描边"), topMargin(12f))
        content.addView(
            seg(listOf("无", "单色", "渐变"), style.strokeMode) { v ->
                style.strokeMode = v
                updateVisibility()
                refreshPreview()
            },
            topMargin(4f),
        )
        val swRow = sliderBox(
            "描边宽度", 20, style.strokeWidth.roundToInt().coerceIn(0, 20), { v -> "$v" },
        ) { p ->
            style.strokeWidth = p.toFloat()
            refreshPreview()
        }
        strokeWidthRow = swRow
        content.addView(swRow, topMargin(6f))
        val s1 = colorRow("描边颜色 1", { style.strokeColor }, { style.strokeColor = it }) { refreshPreview() }
        strokeColor1Row = s1
        content.addView(s1, topMargin(4f))
        val s2 = colorRow("描边颜色 2", { style.strokeColor2 }, { style.strokeColor2 = it }) { refreshPreview() }
        strokeColor2Row = s2
        content.addView(s2, topMargin(2f))
        val sAngle = sliderBox(
            "描边渐变角度", 360, style.strokeAngle.roundToInt().coerceIn(0, 360), { v -> "$v°" },
        ) { p ->
            style.strokeAngle = p.toFloat()
            refreshPreview()
        }
        strokeAngleRow = sAngle
        content.addView(sAngle, topMargin(6f))

        updateVisibility()
        refreshPreview()

        val dlg = AlertDialog.Builder(ctx)
            .setTitle("文字贴花")
            .setView(scroll)
            .setPositiveButton("应用", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            // 键盘弹出时让对话框缩短（ScrollView 内滚动），「应用」按钮始终能点到
            dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val t = edit.text.toString().trim()
                if (t.isEmpty()) {
                    Toast.makeText(ctx, "请输入文字", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                style.text = t
                onApply(style.copy())
                dlg.dismiss()
            }
        }
        dlg.show()
    }

    private fun updateVisibility() {
        val grad = style.fillMode == TextDecalStyle.FILL_GRADIENT
        fillColor2Row?.visibility = if (grad) View.VISIBLE else View.GONE
        fillAngleRow?.visibility = if (grad) View.VISIBLE else View.GONE
        val on = style.strokeMode != TextDecalStyle.STROKE_NONE
        val sgrad = style.strokeMode == TextDecalStyle.STROKE_GRADIENT
        strokeWidthRow?.visibility = if (on) View.VISIBLE else View.GONE
        strokeColor1Row?.visibility = if (on) View.VISIBLE else View.GONE
        strokeColor2Row?.visibility = if (sgrad) View.VISIBLE else View.GONE
        strokeAngleRow?.visibility = if (sgrad) View.VISIBLE else View.GONE
    }

    private fun refreshPreview() {
        val pv = preview ?: return
        if (style.text.isBlank()) {
            pv.setImageDrawable(null)
            return
        }
        pv.setImageBitmap(TextDecal.render(style.copy(), preview = true))
    }

    private fun sectionTitle(text: String): View = TextView(activity).apply {
        this.text = text
        textSize = 12.5f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(0xFFCFD6DE.toInt())
    }

    private fun topMargin(top: Float): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(top)
        }

    private fun seg(labels: List<String>, initial: Int, onSelect: (Int) -> Unit): View {
        val ctx = activity
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val views = ArrayList<TextView>()
        for (i in labels.indices) {
            val tv = TextView(ctx).apply {
                text = labels[i]
                textSize = 12f
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(dp(4f), dp(8f), dp(4f), dp(8f))
            }
            row.addView(tv, LinearLayout.LayoutParams(0, dp(34f), 1f).apply {
                leftMargin = if (i > 0) dp(4f) else 0
            })
            views.add(tv)
        }
        fun paint(sel: Int) {
            for (i in views.indices) {
                val tv = views[i]
                val on = i == sel
                tv.background = roundRect(if (on) C_ON else C_CHIP, if (on) C_ON_LINE else C_LINE, 8f)
                tv.setTextColor(if (on) C_ON_TEXT else Color.WHITE)
            }
        }
        for (i in views.indices) {
            views[i].setOnClickListener {
                paint(i)
                onSelect(i)
            }
        }
        paint(initial)
        return row
    }

    private fun sliderBox(
        title: String,
        max: Int,
        init: Int,
        fmt: (Int) -> String,
        onProgress: (Int) -> Unit,
    ): View {
        val ctx = activity
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val t = TextView(ctx).apply {
            text = title
            textSize = 11.5f
            setTextColor(C_DIM)
        }
        val v = TextView(ctx).apply {
            text = fmt(init)
            textSize = 11.5f
            setTextColor(Color.WHITE)
            gravity = Gravity.END
        }
        head.addView(t)
        head.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.END
        })
        val sb = SeekBar(ctx).apply {
            this.max = max
            progress = init.coerceIn(0, max)
            progressTintList = ColorStateList.valueOf(C_ACCENT)
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                    v.text = fmt(p)
                    if (fromUser) onProgress(p)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        box.addView(head)
        box.addView(
            sb,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        return box
    }

    private fun colorRow(
        label: String,
        get: () -> Int,
        set: (Int) -> Unit,
        onChanged: () -> Unit,
    ): View {
        val ctx = activity
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setPadding(0, dp(6f), 0, dp(6f))
        }
        val tv = TextView(ctx).apply {
            text = label
            textSize = 12f
            setTextColor(Color.WHITE)
        }
        val sw = View(ctx)
        val hex = TextView(ctx).apply {
            textSize = 11f
            setTextColor(C_DIM)
        }
        fun paint() {
            val c = get()
            sw.background = roundRect(c, 0xFF6B7480.toInt(), 7f)
            hex.text = "#%06X".format(0xFFFFFF and c)
        }
        paint()
        row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw, LinearLayout.LayoutParams(dp(30f), dp(22f)).apply { rightMargin = dp(8f) })
        row.addView(hex)
        row.setOnClickListener {
            chooseColor(label, get()) { c ->
                set(c)
                paint()
                onChanged()
            }
        }
        return row
    }

    private fun chooseColor(title: String, initial: Int, onPicked: (Int) -> Unit) {
        val ctx = activity
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(8f), dp(16f), dp(4f))
        }
        val hex = EditText(ctx).apply {
            setText("#%06X".format(0xFFFFFF and initial))
            hint = "#RRGGBB"
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(C_DIM)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(9))
            setSingleLine()
        }
        root.addView(hex)
        val palette = intArrayOf(
            0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFD9D9D9.toInt(), 0xFF9E9E9E.toInt(),
            0xFF424242.toInt(), 0xFFF44336.toInt(), 0xFFFF5722.toInt(), 0xFFFF9800.toInt(),
            0xFFFFC107.toInt(), 0xFFFFEB3B.toInt(), 0xFFCDDC39.toInt(), 0xFF8BC34A.toInt(),
            0xFF4CAF50.toInt(), 0xFF009688.toInt(), 0xFF00BCD4.toInt(), 0xFF03A9F4.toInt(),
            0xFF2196F3.toInt(), 0xFF3F51B5.toInt(), 0xFF9C27B0.toInt(), 0xFF673AB7.toInt(),
            0xFFE91E63.toInt(), 0xFFFF4081.toInt(), 0xFF795548.toInt(), 0xFF607D8B.toInt(),
            0xFFFFD700.toInt(), 0xFFFF7F50.toInt(), 0xFF40E0D0.toInt(), 0xFF98FF98.toInt(),
            0xFF87CEEB.toInt(), 0xFFB57EDC.toInt(), 0xFFDC143C.toInt(), 0xFF808000.toInt(),
        )
        val dlg = AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(root)
            .setPositiveButton("使用输入颜色", null)
            .setNegativeButton("取消", null)
            .create()
        val cols = 8
        val rows = (palette.size + cols - 1) / cols
        for (r in 0 until rows) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until cols) {
                val idx = r * cols + c
                val cell = View(ctx)
                if (idx < palette.size) {
                    val color = palette[idx]
                    cell.background = roundRect(color, 0xFF3B424C.toInt(), 6f)
                    cell.isClickable = true
                    cell.setOnClickListener {
                        onPicked(color)
                        dlg.dismiss()
                    }
                }
                row.addView(
                    cell,
                    LinearLayout.LayoutParams(0, dp(34f), 1f).apply {
                        leftMargin = dp(3f)
                        rightMargin = dp(3f)
                        topMargin = dp(6f)
                    },
                )
            }
            root.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        dlg.show()
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val c = parseHexColor(hex.text.toString())
            if (c == null) {
                Toast.makeText(ctx, "颜色格式如 #FF5E7E", Toast.LENGTH_SHORT).show()
            } else {
                onPicked(c)
                dlg.dismiss()
            }
        }
    }

    private fun parseHexColor(s: String): Int? {
        var t = s.trim().removePrefix("#")
        if (t.length == 3) t = t.map { "$it$it" }.joinToString("")
        if (t.length == 6) t = "FF$t"
        if (t.length != 8) return null
        return t.toLongOrNull(16)?.toInt()
    }

    private fun dp(v: Float): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun roundRect(bg: Int, stroke: Int?, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(bg)
            if (stroke != null) setStroke(dp(1f), stroke)
        }

    companion object {
        private val C_CHIP = 0xFF252A31.toInt()
        private val C_LINE = 0xFF2C3138.toInt()
        private val C_DIM = 0xFF8B939F.toInt()
        private val C_ACCENT = 0xFF2FB6C8.toInt()
        private val C_ON = 0xFF2B3B45.toInt()
        private val C_ON_TEXT = 0xFF8FE3F2.toInt()
        private val C_ON_LINE = 0xFF3F6A78.toInt()
    }
}
