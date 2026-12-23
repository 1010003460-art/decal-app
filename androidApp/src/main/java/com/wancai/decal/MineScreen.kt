package com.wancai.decal

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.wancai.decal.shared.DecalDoc
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** 「我的」页：云端账号 Pro 订阅（方案 / 兑换开通 / 恢复 / 订单）+ 账号安全 + 用户设置。 */
class MineScreen(
    context: Context,
    private val ctrl: EditorController,
    private val cb: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun onCloseMine()
        fun onOpenAuth()
        fun onDefaultCanvas()
        fun onGuide()
        fun onCheckUpdate()
        fun onToast(msg: String)
        fun onApplyDefaultBg(v: String)
        fun onSetOccl(on: Boolean)
        fun onSetDepth(on: Boolean)
        fun onSetBlack(on: Boolean)
        fun onStateChanged()
        /** 从云端重新拉取当前账号 Pro 权益；完成后回调提示文案。 */
        fun onRefreshPro(report: (String) -> Unit)
        /** 权益/登录态变化后通知主界面刷新导出面板等。 */
        fun onEntitlementChanged()
    }

    private var plans: List<CloudPro.Plan> = CloudPro.fallbackPlans
    private var selectedPlanKey = "year"
    private var orderCount = -1 // -1 未知 / -2 未登录 / >=0 数量
    private var redeeming = false

    private val scroll: ScrollView
    private val content: LinearLayout

    private lateinit var nameTv: TextView
    private lateinit var subTv: TextView
    private lateinit var loginTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var proTag: TextView
    private lateinit var proCta: TextView
    private lateinit var planBox: LinearLayout
    private lateinit var planNote: TextView
    private lateinit var planBuy: TextView
    private lateinit var planCodeEt: EditText
    private lateinit var planValueTv: TextView
    private lateinit var expireValueTv: TextView
    private lateinit var orderValueTv: TextView
    private lateinit var phoneValueTv: TextView
    private lateinit var quotaTv: TextView
    private lateinit var defCanvasTv: TextView
    private lateinit var cacheNoteTv: TextView
    private lateinit var swGrid: SwitchView
    private lateinit var swAutoSave: SwitchView
    private lateinit var swStats: SwitchView
    private lateinit var swOccl: SwitchView
    private lateinit var swDepth: SwitchView
    private lateinit var swBlack: SwitchView
    private lateinit var segDefBg: SegmentedView
    private lateinit var segRes: SegmentedView
    private lateinit var segFmt: SegmentedView
    private val planCards = HashMap<String, LinearLayout>()
    private val planSubTvs = HashMap<String, TextView>()
    private val planNameTvs = HashMap<String, TextView>()
    private val planPriceTvs = HashMap<String, TextView>()

    private var cacheMb = 12.4
    private var loggingOut = false

    init {
        visibility = GONE
        background = roundBg(0xFF0A0C12.toInt(), null, 0f, 0f, context)
        scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(12f), dp(16f), dp(26f))
        }
        scroll.addView(content, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        build()
    }

    private fun dp(v: Float): Int = context.dp(v)

    private val tight: (Pair<Int, Int>) -> Unit = {}

    private fun build() {
        // ---------------- 用户卡 ----------------
        val headWrap = FrameLayout(context)
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(14f))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                0xFF253A55.toInt(), 0xFF24243F.toInt(), 0xFF181C28.toInt()
            )).apply { cornerRadius = dp(18f).toFloat(); setStroke(dp(1f), 0x1AFFFFFF) }
        }
        val userRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, dp(52f), 0) }
        val avatar = ImageView(context).apply {
            setImageResource(R.mipmap.ic_launcher)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        userRow.addView(avatar, LinearLayout.LayoutParams(dp(44f), dp(44f)))
        val userTxt = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        nameTv = context.tv("游客用户", 15f, UI.TXT, bold = true)
        subTv = context.tv("未登录 · 作品仅存本机", 10f, 0xFF8895A9.toInt())
        userTxt.addView(nameTv)
        userTxt.addView(subTv, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3f) })
        userRow.addView(userTxt, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(10f) })
        loginTv = context.tv("登录 / 注册", 10.5f, 0xFFB6ECFF.toInt(), bold = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
            background = roundBg(0x242FB6C8, 0x665FE3F7, 1f, 999f, context)
            isClickable = true
            setOnClickListener {
                if (CloudAuth.isLoggedIn(context)) {
                    if (!loggingOut) {
                        loggingOut = true
                        loginTv.text = "退出中…"
                        CloudAuth.signOut(context) {
                            loggingOut = false
                            ctrl.updatePrefs(
                                ctrl.prefs.copy(
                                    logged = false, pro = false, proLifetime = false,
                                    proExpiresAt = 0L, plan = "year",
                                )
                            )
                            orderCount = -2
                            sync()
                            cb.onEntitlementChanged()
                            cb.onToast("已退出登录 · Pro 权益已从本机清除")
                        }
                    }
                } else {
                    cb.onOpenAuth()
                }
            }
        }
        userRow.addView(loginTv)
        head.addView(userRow)
        statusTv = TextView(context).apply {
            textSize = 10f; setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
            setLineSpacing(0f, 1f)
        }
        head.addView(statusTv, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(11f) })
        headWrap.addView(head, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val back = context.tv("返回 ›", 11f, 0xFFDCE5F1.toInt(), bold = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(9f), dp(5f), dp(9f), dp(5f))
            background = roundBg(0x17FFFFFF, null, 0f, 9f, context)
            isClickable = true
            setOnClickListener { cb.onCloseMine() }
        }
        headWrap.addView(back, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            topMargin = dp(10f); rightMargin = dp(10f)
        })
        content.addView(headWrap, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content.addView(secTitle("商业化", "云端账号权益 · 已接入"))

        // ---------------- Pro 卡 ----------------
        val proCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(13f), dp(14f), dp(13f))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(
                0xFF3A3328.toInt(), 0xFF382A33.toInt(), 0xFF24253E.toInt()
            )).apply { cornerRadius = dp(16f).toFloat(); setStroke(dp(1f), 0x4DFFC46E) }
        }
        val proTop = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val crown = FrameLayout(context).apply {
            background = gradientBg(intArrayOf(0xFFFFD479.toInt(), 0xFFFF8A5B.toInt()), 9f, context)
        }
        crown.addView(IconView(context, "crown", 0xFF2A1602.toInt(), 1.2f), FrameLayout.LayoutParams(dp(15f), dp(15f), Gravity.CENTER))
        proTop.addView(crown, LinearLayout.LayoutParams(dp(28f), dp(28f)))
        proTop.addView(context.tv("修个小图 Pro · 专业版", 14f, 0xFFFFE6BC.toInt(), bold = true), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8f) })
        proTag = context.tv("免费体验中", 9.5f, 0xFFFFD79C.toInt(), bold = true).apply {
            setPadding(dp(7f), dp(3f), dp(7f), dp(3f)); background = roundBg(0x29FFC46E, 0x4DFFC46E, 1f, 999f, context)
        }
        proTop.addView(proTag)
        proCard.addView(proTop)

        val perks = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val perkList = listOf("4096 高清导出 · 免费版 2048", "云端权益同步 · 换机可恢复", "续费时长顺延 · 永久免续费", "支持独立开发与持续更新")
        for (r in 0 until 2) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 2) {
                val p = perkList[r * 2 + c]
                val item = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                item.addView(context.tv("✓", 10f, UI.GOLD, bold = true))
                item.addView(context.tv(p, 10.5f, 0xFFD7DCE8.toInt()), LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(5f) })
                row.addView(item, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            perks.addView(row, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = if (r == 0) dp(10f) else dp(5f) })
        }
        proCard.addView(perks, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(11f) })

        proCta = context.tv("立即开通 Pro", 12f, 0xFF2A1602.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            background = gradientBg(intArrayOf(0xFFFFD98E.toInt(), 0xFFFFB055.toInt()), 10f, context, 0x66FFFFFF)
            isClickable = true
            setOnClickListener {
                if (ctrl.isProActive() && ctrl.prefs.proLifetime) {
                    cb.onToast("当前已是永久 Pro · 无需续费")
                } else {
                    togglePlanBox()
                }
            }
        }
        proCard.addView(proCta, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(34f)))
        content.addView(proCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        // ---------------- 订阅方案 ----------------
        planBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
            background = roundBg(0x0AFFFFFF, 0x17FFFFFF, 1f, 14f, context)
            visibility = GONE
        }
        val planHead = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2f), 0, dp(2f), 0)
        }
        planHead.addView(context.tv("选择方案", 11f, 0xFFDCE5F1.toInt(), bold = true), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        planHead.addView(context.tv("云端实时价格", 9f, 0xFF6F7B8E.toInt()))
        planBox.addView(planHead, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(7f) })

        val planRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (pl in plans) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(6f), dp(12f), dp(6f), dp(8f))
                isClickable = true
                setOnClickListener {
                    selectedPlanKey = pl.key
                    sync()
                }
            }
            val nm = context.tv(pl.name, 10.5f, 0xFFDCE5F1.toInt(), bold = true)
            card.addView(nm)
            val price = context.tv(pl.priceLabel, 16f, 0xFFFFE0AE.toInt(), bold = true).apply {
                setPadding(0, dp(5f), 0, dp(2f))
            }
            card.addView(price)
            val sub = context.tv(pl.sub, 9f, 0xFF7E8A9E.toInt())
            card.addView(sub)
            planCards[pl.key] = card
            planSubTvs[pl.key] = sub
            planNameTvs[pl.key] = nm
            planPriceTvs[pl.key] = price
            planRow.addView(card, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = if (pl.key == "month") 0 else dp(3f); rightMargin = if (pl.key == "life") 0 else dp(3f)
            })
        }
        planBox.addView(planRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        planNote = context.tv("", 9.5f, 0xFF6F7B8E.toInt()).apply {
            setLineSpacing(dp(1.5f).toFloat(), 1f)
            setPadding(dp(1f), dp(7f), dp(1f), dp(8f))
        }
        planBox.addView(planNote, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        planBox.addView(context.tv("兑换码", 10f, 0xFFB8C4D6.toInt(), bold = true).apply {
            setPadding(dp(2f), 0, 0, 0)
        }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5f) })
        val codeBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = roundBg(0x14FFFFFF, 0x1FFFFFFF, 1f, 10f, context)
            setPadding(dp(10f), 0, dp(10f), 0)
        }
        planCodeEt = EditText(context).apply {
            background = null
            setTextColor(UI.TXT)
            setHintTextColor(0xFF6F7B8E.toInt())
            textSize = 12.5f
            hint = "输入兑换码，如 DECAL-XXXX-XXXX"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(24), InputFilter.AllCaps())
            setPadding(0, 0, 0, 0)
            includeFontPadding = false
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        planCodeEt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                if (!redeeming) onRedeemClicked()
                true
            } else false
        }
        codeBox.addView(planCodeEt, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        planBox.addView(codeBox, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(42f)))

        planBuy = context.tv("立即兑换开通", 12f, 0xFF2A1602.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
            background = gradientBg(intArrayOf(0xFFFFD98E.toInt(), 0xFFFFB055.toInt()), 10f, context, 0x66FFFFFF)
            isClickable = true
            setOnClickListener { onRedeemClicked() }
        }
        planBox.addView(planBuy, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(38f)).apply { topMargin = dp(8f) })
        planBox.addView(context.tv("兑换码由官方 / 开发者发放，每个兑换码仅可使用一次；开通后权益绑定当前账号，换机登录自动恢复。", 9f, 0xFF6F7B8E.toInt()).apply {
            setLineSpacing(dp(1.5f).toFloat(), 1f); setPadding(dp(1f), dp(7f), dp(1f), 0)
        }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        content.addView(planBox, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        // ---------------- 订阅与权益 ----------------
        val quotaCard = newCard("订阅与权益")
        addRow(quotaCard, row("当前方案", "Pro 权益由云端账号校验", value = "未开通", captureValue = { planValueTv = it }))
        addRow(quotaCard, row("有效期至", "月付 30 天 · 年付 372 天 · 永久买断", value = "—", captureValue = { expireValueTv = it }))
        addRow(quotaCard, row("订单记录", "云端保存的 Pro 开通 / 续费订单", value = "—", arrow = true, captureValue = { orderValueTv = it }, onClick = { showOrdersDialog() }))
        addRow(quotaCard, row("恢复购买 / 同步权益", "从云端重新校验当前账号的 Pro 权益", value = "同步", arrow = true, onClick = {
            if (!CloudAuth.isLoggedIn(context)) {
                cb.onToast("请先登录账号")
                cb.onOpenAuth()
            } else {
                cb.onToast("正在从云端同步权益…")
                cb.onRefreshPro { msg ->
                    cb.onToast(msg)
                    sync()
                }
            }
        }))
        addRow(quotaCard, row("高清导出上限", "免费版最长边 2048 px · Pro 解锁 4096 px", value = "2048 px", captureValue = { quotaTv = it }))
        content.addView(quotaCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        // ---------------- 账号与安全 ----------------
        content.addView(secTitle("账号与安全", "手机号与登录密码"))
        val cSec = newCard("登录凭据")
        addRow(cSec, row("登录手机号", "用于登录、同步 Pro 权益与恢复购买", value = "未登录", captureValue = { phoneValueTv = it }))
        addRow(cSec, row("修改登录密码", "需验证原密码 · 仅对设置过密码的账号生效", arrow = true, onClick = { showPasswordDialog() }))
        content.addView(cSec, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        // ---------------- 用户设置 ----------------
        content.addView(secTitle("用户设置", "改动即时生效"))
        val c1 = newCard("创作默认")
        val redrawBtn = context.miniButton("重设") { cb.onDefaultCanvas() }
        val defCanvasRow = row("默认画布尺寸", "新建项目沿用上次的画布像素", value = "${ctrl.projectW} × ${ctrl.projectH}", trailing = redrawBtn, captureValue = { defCanvasTv = it })
        addRow(c1, defCanvasRow)
        val bgRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44f); setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
        }
        bgRow.addView(textBlock("默认背景", "当前画布即时生效，并作为新建默认"), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        segDefBg = SegmentedView(context, listOf("scene" to "照片", "solid" to "单色", "none" to "透明"), ctrl.prefs.defaultBg, { v ->
            ctrl.updatePrefs(ctrl.prefs.copy(defaultBg = v))
            cb.onApplyDefaultBg(v)
            sync()
        }, compact = true)
        bgRow.addView(segDefBg, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6f) })
        addRow(c1, bgRow)
        addRow(c1, row("图片层上限", "单次创作最多添加 5 张图片", value = "5 张"))
        addRow(c1, row("撤销历史步数", "上一步 / 下一步最大记录", value = "60 步"))
        content.addView(c1, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        val c2 = newCard("画布与操作")
        swGrid = SwitchView(context, ctrl.prefs.grid) { on ->
            ctrl.updatePrefs(ctrl.prefs.copy(grid = on))
            cb.onStateChanged()
            cb.onToast(if (on) "参考网格已开启" else "参考网格已关闭")
        }
        addRow(c2, switchRow("显示参考网格", "在工作区显示对齐网格", swGrid))
        val resRow = segRow("默认导出分辨率", "免费版最长边 2048 · Pro 支持 4096", "4096" to "4096", "2048" to "2048") { v ->
            if (v == "4096" && !ctrl.isProActive()) {
                cb.onToast("4096 高清导出为 Pro 权益 · 请先兑换开通")
                sync()
            } else {
                ctrl.updatePrefs(ctrl.prefs.copy(exportRes = v.toInt()))
                cb.onToast("默认导出分辨率已设为 $v px")
                sync()
            }
        }
        segRes = resRow.second
        addRow(c2, resRow.first)
        val fmtRow = segRow("默认导出格式", "导出面板初始值", "jpeg" to "JPEG", "png" to "PNG") { v ->
            ctrl.updatePrefs(ctrl.prefs.copy(exportPng = v == "png"))
            cb.onToast("默认导出格式已设为 " + if (v == "png") "PNG" else "JPEG 95%")
            sync()
        }
        segFmt = fmtRow.second
        addRow(c2, fmtRow.first)
        addRow(c2, row("圆形鼠标盘", "拖动 ≥ 8px 平移画布 · 不触发左右键", value = "已启用"))
        swAutoSave = SwitchView(context, ctrl.prefs.autoSave) { on ->
            ctrl.updatePrefs(ctrl.prefs.copy(autoSave = on))
            cb.onToast(if (on) "导出后自动保存到相册" else "已关闭自动保存")
        }
        addRow(c2, switchRow("导出后自动存相册", "保存至 Pictures/XiuGeXiaoTu", swAutoSave))
        content.addView(c2, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        val c3 = newCard("智能贴合默认")
        swOccl = SwitchView(context, ctrl.prefs.defaultOccl) { on ->
            ctrl.updatePrefs(ctrl.prefs.copy(defaultOccl = on))
            cb.onSetOccl(on)
            sync()
        }
        addRow(c3, switchRow("遮挡蒙版", "前景物遮挡贴花 · 默认关避免误挡主体", swOccl))
        swDepth = SwitchView(context, ctrl.prefs.defaultDepth) { on ->
            ctrl.updatePrefs(ctrl.prefs.copy(defaultDepth = on))
            cb.onSetDepth(on)
            sync()
        }
        addRow(c3, switchRow("深度预览", "仅预览立体贴合效果 · 默认关", swDepth))
        swBlack = SwitchView(context, ctrl.prefs.defaultBlack) { on ->
            ctrl.updatePrefs(ctrl.prefs.copy(defaultBlack = on))
            cb.onSetBlack(on)
            sync()
        }
        addRow(c3, switchRow("去黑处理", "改善暗光照片贴花亮度 · 默认关", swBlack))
        content.addView(c3, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        val c4 = newCard("隐私与数据")
        addRow(c4, row("照片仅本地处理", "不上传原图与贴花内容 · 离线可用", value = "本地"))
        swStats = SwitchView(context, ctrl.prefs.stats) { on ->
            ctrl.updatePrefs(ctrl.prefs.copy(stats = on))
            cb.onToast(if (on) "已允许匿名使用统计" else "已关闭匿名使用统计")
        }
        addRow(c4, switchRow("匿名使用统计", "仅用于修复崩溃与改进功能", swStats))
        addActionRow(c4, "清除缓存", "临时渲染缓存 12.4 MB") {
            cacheMb = 0.0
            sync()
            cb.onToast("临时缓存已清空")
        }
        // 保存 cacheNote 文本引用
        cacheNoteTv = ((c4.getChildAt(c4.childCount - 1) as LinearLayout).getChildAt(0) as LinearLayout).getChildAt(1) as TextView
        addActionRow(c4, "清除当前撤销历史", "仅清空本次编辑的操作记录") {
            ctrl.clearHistory()
        }
        content.addView(c4, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        val c5 = newCard("关于与支持")
        c5.addView(ImageView(context).apply {
            setImageResource(R.drawable.brand_badge)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }, LinearLayout.LayoutParams(dp(96f), dp(96f)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(4f); bottomMargin = dp(4f)
        })
        addActionRow(c5, "检查更新", "当前 v${BuildConfig.VERSION_NAME} · 构建 ${BuildConfig.VERSION_CODE}") { cb.onCheckUpdate() }
        addActionRow(c5, "界面与操作说明", "手势 / 圆盘 / 文件夹 / 撤销重做") { cb.onGuide() }
        addActionRow(c5, "意见反馈", "提交问题与建议") { cb.onToast("意见反馈入口 · 原生端接入邮件/工单") }
        addActionRow(c5, "给个好评", "在应用商店支持我们") { cb.onToast("感谢支持 · 原生端跳转应用商店评分") }
        addActionRow(c5, "隐私政策 / 用户协议", "本地处理说明与订阅条款") {
            AlertDialog.Builder(context)
                .setTitle("隐私政策 / 用户协议（摘要）")
                .setMessage("· 照片与贴花素材仅在本机处理，不上传原图与贴花内容。\n· 导出文件保存至本机相册 Pictures/XiuGeXiaoTu；免费版导出最长边上限 2048 px，Pro 解锁至 4096 px。\n· Pro 会员为云端账号权益：通过兑换码开通，权益与当前登录手机号账号绑定，可在「订阅与权益」查看有效期与订单，换机登录同一账号自动恢复。\n· 兑换码由官方 / 开发者发放，每个兑换码仅可使用一次，已使用的兑换码不可重复兑换。\n· 匿名使用统计可在「我的」中随时关闭。\n· 端侧唇部分割模型：EasyPortrait（hukenovs/easyportrait），按「Public license with attribution and conditions reserved」许可署名使用，详见 github.com/hukenovs/easyportrait。")
                .setPositiveButton("知道了", null)
                .show()
        }
        content.addView(c5, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        content.addView(context.tv("修个小图 · v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\nPro 权益由云端账号校验 · 通过兑换码开通，权益绑定账号，换机登录自动恢复", 9.5f, 0xFF5B6678.toInt()).apply {
            gravity = Gravity.CENTER; setLineSpacing(dp(2f).toFloat(), 1f); setPadding(dp(4f), dp(14f), dp(4f), 0)
        })
    }

    // ---------------------------------------------------------------- 小工具：卡片 / 行 / 标题

    private fun secTitle(title: String, note: String?): LinearLayout {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val bar = View(context).apply { background = roundBg(UI.ACCENT, null, 0f, 2f, context) }
        row.addView(bar, LinearLayout.LayoutParams(dp(3f), dp(11f)))
        row.addView(context.tv(title, 11f, UI.ACCENT2, bold = true), LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6f) })
        if (note != null) {
            row.addView(context.tv(note, 9.5f, 0xFF626E82.toInt()), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { gravity = Gravity.END })
        }
        return row.also { it.layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(15f); bottomMargin = dp(7f) } }
    }

    private fun newCard(header: String): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundBg(0x09FFFFFF, 0x14FFFFFF, 1f, 14f, context)
        }
        card.addView(context.tv(header, 10f, 0xFF6E7A8E.toInt(), bold = true).apply {
            setPadding(dp(12f), dp(8f), dp(12f), dp(4f))
        })
        card.tag = 0
        return card
    }

    private fun addRow(card: LinearLayout, v: View) {
        val n = (card.tag as? Int) ?: 0
        if (n > 0) {
            card.addView(View(context).apply { setBackgroundColor(0x0EFFFFFF) }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 1))
        }
        card.addView(v, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.tag = n + 1
    }

    private fun textBlock(title: String, sub: String): LinearLayout {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        box.addView(context.tv(title, 11.5f, 0xFFE6ECF5.toInt(), bold = true).apply { maxLines = 1 })
        box.addView(context.tv(sub, 10f, 0xFF7A8699.toInt()).apply {
            setLineSpacing(dp(1.2f).toFloat(), 1f); setPadding(0, dp(2f), 0, 0)
        })
        return box
    }

    private fun row(
        title: String, sub: String, value: String? = null, arrow: Boolean = false,
        trailing: View? = null, captureValue: ((TextView) -> Unit)? = null,
        onClick: (() -> Unit)? = null,
    ): LinearLayout {
        val r = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40f); setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
        }
        r.addView(textBlock(title, sub), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        if (value != null) {
            val v = context.tv(value, 10.5f, 0xFF9FB0C6.toInt()).apply { setPadding(dp(8f), 0, 0, 0) }
            captureValue?.invoke(v)
            r.addView(v)
        }
        if (trailing != null) {
            r.addView(trailing, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8f) })
        }
        if (arrow) {
            r.addView(context.tv("›", 15f, 0xFF566075.toInt()), LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(4f) })
        }
        if (onClick != null) {
            r.isClickable = true
            r.setOnClickListener { onClick() }
        }
        return r
    }

    private fun addActionRow(card: LinearLayout, title: String, sub: String, value: String? = null, onClick: () -> Unit) {
        addRow(card, row(title, sub, value, arrow = true, onClick = onClick))
    }

    private fun switchRow(title: String, sub: String, sw: SwitchView): LinearLayout {
        val r = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40f); setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
        }
        r.addView(textBlock(title, sub), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        r.addView(sw, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8f) })
        return r
    }

    private fun segRow(title: String, sub: String, vararg opts: Pair<String, String>, onPick: (String) -> Unit): Pair<LinearLayout, SegmentedView> {
        val r = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44f); setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
        }
        r.addView(textBlock(title, sub), LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val initial = when {
            title.contains("背景") -> ctrl.prefs.defaultBg
            title.contains("分辨率") -> if (ctrl.prefs.exportRes >= 4096 && !ctrl.isProActive()) "2048" else ctrl.prefs.exportRes.toString()
            else -> if (ctrl.prefs.exportPng) "png" else "jpeg"
        }
        val seg = SegmentedView(context, opts.toList(), initial, onPick, compact = true)
        r.addView(seg, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6f) })
        return r to seg
    }

    // ---------------------------------------------------------------- 云端操作

    private fun togglePlanBox() {
        val show = planBox.visibility != View.VISIBLE
        planBox.visibility = if (show) View.VISIBLE else View.GONE
        sync()
        if (show) planBox.post { scroll.smoothScrollTo(0, maxOf(0, planBox.top - dp(16f))) }
    }

    private fun loadRemotePlans() {
        CloudPro.fetchPlans(context) { list ->
            if (list.isNotEmpty()) {
                plans = list
                for (pl in list) {
                    planNameTvs[pl.key]?.text = pl.name
                    planPriceTvs[pl.key]?.text = pl.priceLabel
                    planSubTvs[pl.key]?.text = pl.sub
                }
                sync()
            }
        }
    }

    private fun refreshOrders() {
        if (!CloudAuth.isLoggedIn(context)) {
            orderCount = -2
            return
        }
        CloudPro.fetchOrders(context) { list, _ ->
            if (list != null) orderCount = list.size
            sync()
        }
    }

    private fun onRedeemClicked() {
        if (redeeming) return
        if (!CloudAuth.isLoggedIn(context)) {
            cb.onToast("请先登录账号，再兑换开通 Pro")
            cb.onOpenAuth()
            return
        }
        val code = planCodeEt.text.toString().trim()
        if (code.isEmpty()) {
            cb.onToast("请输入兑换码")
            return
        }
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(planCodeEt.windowToken, 0)
        planCodeEt.clearFocus()
        redeeming = true
        planBuy.isEnabled = false
        planBuy.alpha = 0.6f
        planBuy.text = "正在兑换…"
        CloudPro.redeem(context, code) { r ->
            redeeming = false
            planBuy.isEnabled = true
            planBuy.alpha = 1f
            if (!r.ok) {
                cb.onToast(r.msg ?: "兑换失败，请稍后重试")
                sync()
                return@redeem
            }
            val p = ctrl.prefs
            ctrl.updatePrefs(
                p.copy(
                    pro = true,
                    plan = r.planKey ?: p.plan,
                    proLifetime = r.lifetime,
                    proExpiresAt = if (r.lifetime) 0L else (r.expiresAtMs ?: 0L),
                )
            )
            planCodeEt.setText("")
            planBox.visibility = View.GONE
            orderCount = -1
            refreshOrders()
            sync()
            cb.onEntitlementChanged()
            val detail = if (r.lifetime) "永久有效" else "有效期至 ${fmtDate(r.expiresAtMs ?: 0L)}"
            val action = if (r.renewed) "续费成功" else "开通成功"
            cb.onToast("Pro ${r.planName ?: CloudPro.planName(r.planKey)} $action · $detail")
        }
    }

    private fun showOrdersDialog() {
        if (!CloudAuth.isLoggedIn(context)) {
            cb.onToast("请先登录账号查看订单")
            cb.onOpenAuth()
            return
        }
        cb.onToast("正在读取云端订单…")
        CloudPro.fetchOrders(context) { list, err ->
            if (list == null) {
                cb.onToast(err ?: "订单读取失败")
                return@fetchOrders
            }
            orderCount = list.size
            sync()
            if (list.isEmpty()) {
                cb.onToast("当前账号暂无 Pro 订单")
                return@fetchOrders
            }
            val sb = StringBuilder()
            for (o in list.take(10)) {
                val pname = plans.firstOrNull { it.key == o.planKey }?.name ?: CloudPro.planName(o.planKey)
                sb.append("· ${fmtDate(o.paidAtMs ?: 0L)}  $pname  ${yuan(o.amountCents)}\n  订单号 ${o.orderNo}\n")
            }
            AlertDialog.Builder(context)
                .setTitle("Pro 订单记录")
                .setMessage(sb.toString().trimEnd())
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    private fun showPasswordDialog() {
        if (!CloudAuth.isLoggedIn(context)) {
            cb.onToast("请先登录账号")
            cb.onOpenAuth()
            return
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20f), dp(8f), dp(20f), dp(4f))
        }
        fun field(hint: String): EditText = EditText(context).apply {
            this.hint = hint
            textSize = 14f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(64))
        }
        box.addView(context.tv("修改后下次登录请使用新密码；仅对已设置登录密码的账号生效（老验证码账号请继续使用验证码登录）。", 10f, 0xFF7A8699.toInt()).apply {
            setLineSpacing(dp(2f).toFloat(), 1f)
        })
        val oldEt = field("原密码")
        val newEt = field("新密码（8–32 位，含字母和数字）")
        box.addView(oldEt, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f) })
        box.addView(newEt, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f) })
        val dlg = AlertDialog.Builder(context)
            .setTitle("修改登录密码")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认修改", null)
            .create()
        dlg.setOnShowListener {
            val okBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
            okBtn.setOnClickListener {
                val old = oldEt.text.toString()
                val nw = newEt.text.toString()
                if (old.isEmpty()) { cb.onToast("请输入原密码"); return@setOnClickListener }
                val prob = CloudAuth.passwordProblem(nw)
                if (prob != null) { cb.onToast(prob); return@setOnClickListener }
                if (nw == old) { cb.onToast("新密码不能与原密码相同"); return@setOnClickListener }
                okBtn.isEnabled = false
                okBtn.text = "正在修改…"
                CloudAuth.changePassword(context, old, nw) { ok, msg ->
                    if (ok) {
                        dlg.dismiss()
                        cb.onToast("登录密码已修改 · 下次登录请使用新密码")
                    } else {
                        okBtn.isEnabled = true
                        okBtn.text = "确认修改"
                        cb.onToast(msg ?: "修改失败，请重试")
                    }
                }
            }
        }
        dlg.show()
    }

    private fun fmtDate(ms: Long): String {
        if (ms <= 0L) return "—"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(ms))
    }

    private fun yuan(cents: Int): String =
        if (cents % 100 == 0) "¥${cents / 100}" else "¥%.2f".format(cents / 100.0)

    // ---------------------------------------------------------------- 同步

    fun open() {
        planBox.visibility = View.GONE
        orderCount = if (CloudAuth.isLoggedIn(context)) -1 else -2
        sync()
        visibility = VISIBLE
        scroll.scrollTo(0, 0)
        alpha = 0f
        animate().alpha(1f).setDuration(180).start()
        cb.onStateChanged()
        loadRemotePlans()
        refreshOrders()
    }

    fun close() {
        visibility = GONE
    }

    fun sync() {
        if (!::nameTv.isInitialized) return
        val p = ctrl.prefs
        val session = CloudAuth.session(context)
        val logged = session != null
        nameTv.text = CloudAuth.displayName(session)
        subTv.text = if (session != null) "ID ${CloudAuth.userIdShort(session)} · 已登录" else "未登录 · 作品仅存本机"
        loginTv.text = if (logged) "退出登录" else "登录 / 注册"
        if (::phoneValueTv.isInitialized) {
            phoneValueTv.text = if (session != null) CloudAuth.maskedPhone(session.phone).ifEmpty { "已绑定" } else "未登录"
        }

        val pro = ctrl.isProActive()
        val isLifetime = pro && p.proLifetime
        val activeKey = when {
            isLifetime -> "life"
            pro -> p.plan.ifEmpty { "year" }
            else -> selectedPlanKey
        }
        val curPlan = plans.firstOrNull { it.key == activeKey }
            ?: plans.firstOrNull { it.key == "year" }
            ?: plans.firstOrNull()
            ?: CloudPro.fallbackPlans[1]
        val shownPlan = plans.firstOrNull { it.key == selectedPlanKey } ?: curPlan

        statusTv.text = when {
            isLifetime -> "● Pro 永久会员 · 长期有效"
            pro -> "● Pro 会员 · ${curPlan.name} · 到期 ${fmtDate(p.proExpiresAt)}"
            !logged -> "● 免费版 · 登录后可开通 Pro"
            else -> "● 免费版 · 用兑换码开通 Pro"
        }
        statusTv.setTextColor(if (pro) 0xFFFFE4AD.toInt() else 0xFFB9C6D8.toInt())
        statusTv.background = if (pro) gradientBg(intArrayOf(0x33FFB84D, 0x24FF78B4), 999f, context, 0x6BFFC46E)
        else roundBg(0x12FFFFFF, 0x1AFFFFFF, 1f, 999f, context)
        proTag.text = when {
            isLifetime -> "永久有效"
            pro -> "已开通"
            else -> "未开通"
        }
        proCta.text = when {
            isLifetime -> "已永久开通 · 无需续费"
            pro -> "续费 / 升级 Pro"
            else -> "立即开通 Pro"
        }
        proCta.background = if (pro) roundBg(0x14FFFFFF, 0x1FFFFFFF, 1f, 10f, context)
        else gradientBg(intArrayOf(0xFFFFD98E.toInt(), 0xFFFFB055.toInt()), 10f, context, 0x66FFFFFF)
        proCta.setTextColor(if (pro) 0xFFDCE5F1.toInt() else 0xFF2A1602.toInt())

        planValueTv.text = when {
            isLifetime -> "永久 Pro"
            pro -> "${curPlan.name} Pro"
            else -> "未开通"
        }
        expireValueTv.text = when {
            isLifetime -> "永久有效"
            pro -> fmtDate(p.proExpiresAt)
            else -> "—"
        }
        orderValueTv.text = when {
            !logged -> "—"
            orderCount > 0 -> "$orderCount 笔"
            orderCount == 0 -> "暂无订单"
            else -> "查看"
        }
        quotaTv.text = if (pro) "4096 px" else "2048 px"

        defCanvasTv.text = "${ctrl.projectW} × ${ctrl.projectH}"
        cacheNoteTv.text = if (cacheMb > 0) "临时渲染缓存 %.1f MB".format(cacheMb) else "缓存已清空 · 0 MB"

        for (pl in plans) {
            val card = planCards[pl.key] ?: continue
            val on = pl.key == activeKey
            card.background = if (on) roundBg(0x1FFFC46E, 0xBFFFC46E.toInt(), 1f, 11f, context) else roundBg(0x47000000, 0x1AFFFFFF, 1f, 11f, context)
            planNameTvs[pl.key]?.setTextColor(if (on) 0xFFFFE0AE.toInt() else 0xFFDCE0EA.toInt())
            planPriceTvs[pl.key]?.setTextColor(if (on) 0xFFFFE0AE.toInt() else 0xFFFFD79C.toInt())
            planSubTvs[pl.key]?.text = pl.sub
        }
        planNote.text = shownPlan.note + "\n· 兑换码由官方 / 开发者发放，每个兑换码仅可使用一次。"
        planBuy.text = when {
            isLifetime -> "永久 Pro 已开通 · 无需续费"
            pro -> "立即兑换续费 · ${shownPlan.name} ${shownPlan.priceLabel}"
            else -> "立即兑换开通 · ${shownPlan.name} ${shownPlan.priceLabel}"
        }
        if (!redeeming) {
            planBuy.isEnabled = !isLifetime
            planBuy.alpha = if (isLifetime) 0.5f else 1f
        }

        segDefBg.select(p.defaultBg)
        segRes.select(if (p.exportRes >= 4096 && !pro) "2048" else p.exportRes.toString())
        segFmt.select(if (p.exportPng) "png" else "jpeg")
        swGrid.checked = p.grid
        swAutoSave.checked = p.autoSave
        swStats.checked = p.stats
        swOccl.checked = p.defaultOccl
        swDepth.checked = p.defaultDepth
        swBlack.checked = p.defaultBlack
    }
}
