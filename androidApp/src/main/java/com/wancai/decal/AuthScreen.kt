package com.wancai.decal

import android.content.Context
import android.graphics.Typeface
import android.os.CountDownTimer
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 云端账号页：手机号 + 短信验证码 / 手机号 + 密码 登录。
 * - 验证码模式：未注册手机号验证通过后自动注册，新账号注册时必须设置登录密码；
 * - 密码模式：手机号 + 登录密码登录（适用于注册时设置过密码的账号）。
 */
class AuthScreen(context: Context, private val cb: Callbacks) : FrameLayout(context) {

    interface Callbacks {
        fun onClose()
        fun onLoggedIn()
    }

    private lateinit var phoneEt: EditText
    private lateinit var codeEt: EditText
    private lateinit var regPwEt: EditText
    private lateinit var pwEt: EditText
    private lateinit var sendBtn: TextView
    private lateinit var loginBtn: TextView
    private lateinit var errorTv: TextView
    private lateinit var infoTv: TextView
    private lateinit var modeSeg: SegmentedView
    private lateinit var otpGroup: LinearLayout
    private lateinit var regPwBlock: LinearLayout
    private lateinit var pwGroup: LinearLayout
    private lateinit var formCard: LinearLayout

    private var mode = "otp" // otp / password
    private var challenge: CloudAuth.Challenge? = null
    private var sending = false
    private var submitting = false
    private var timer: CountDownTimer? = null
    private var countdownLeft = 0

    init {
        visibility = GONE
        setBackgroundColor(UI.BG)
        isClickable = true
        build()
    }

    private fun dp(v: Float): Int = context.dp(v)

    private fun build() {
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        // 顶部栏
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(6f), dp(12f), dp(8f))
        }
        val back = context.iconButton("back", 34f, 0xFFDDE5F0.toInt(), 1.9f) {
            hideKeyboard()
            cb.onClose()
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(34f), dp(34f)))
        bar.addView(context.tv("登录 / 注册", 16f, UI.TXT, bold = true), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(4f) })
        col.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(8f), dp(16f), dp(28f))
        }
        scroll.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // 品牌卡
        val hero = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16f), dp(22f), dp(16f), dp(22f))
            background = gradientBg(
                intArrayOf(0xFF1E3350.toInt(), 0xFF1B2440.toInt(), 0xFF141826.toInt()),
                18f, context, 0x1AFFFFFF
            )
        }
        val logo = ImageView(context).apply {
            setImageResource(R.drawable.brand_badge)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        hero.addView(logo, LinearLayout.LayoutParams(dp(72f), dp(72f)))
        hero.addView(context.tv("手机号登录 / 注册", 18f, UI.TXT, bold = true), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12f) })
        hero.addView(context.tv("短信验证码或密码登录 · 新手机号自动注册", 10.5f, 0xFF9FB0C6.toInt()), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6f) })
        content.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 表单卡
        formCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(14f), dp(14f), dp(16f))
            background = roundBg(0xFF141822.toInt(), 0x14FFFFFF, 1f, 16f, context)
        }

        // 登录方式切换
        val segRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        segRow.addView(context.tv("登录方式", 11f, 0xFFB8C4D6.toInt(), bold = true), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        modeSeg = SegmentedView(
            context,
            listOf("otp" to "验证码登录", "password" to "密码登录"),
            "otp",
            { v ->
                mode = v
                onModeChanged()
            },
            compact = true
        )
        segRow.addView(modeSeg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        formCard.addView(segRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        formCard.addView(fieldLabel("手机号").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14f) }
        })
        val phoneBox = inputBox()
        phoneBox.addView(context.tv("+86", 14f, 0xFFB8C4D6.toInt(), bold = true).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(dp(42f), ViewGroup.LayoutParams.MATCH_PARENT))
        phoneBox.addView(dividerV(), LinearLayout.LayoutParams(dp(1f), dp(20f)))
        phoneEt = EditText(context).apply {
            background = null
            setTextColor(UI.TXT)
            setHintTextColor(0xFF6F7B8E.toInt())
            textSize = 15f
            hint = "请输入 11 位手机号"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_PHONE
            filters = arrayOf(InputFilter.LengthFilter(11), InputFilter { src, _, _, _, _, _ ->
                src?.filter { it.isDigit() } ?: ""
            })
            setPadding(dp(10f), 0, dp(8f), 0)
            includeFontPadding = false
        }
        phoneBox.addView(phoneEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        formCard.addView(phoneBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46f)).apply { topMargin = dp(6f) })

        // ---------------- 验证码方式 ----------------
        otpGroup = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        otpGroup.addView(fieldLabel("验证码").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14f) }
        })
        val codeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val codeBox = inputBox()
        codeEt = EditText(context).apply {
            background = null
            setTextColor(UI.TXT)
            setHintTextColor(0xFF6F7B8E.toInt())
            textSize = 15f
            hint = "6 位短信验证码"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            setPadding(dp(12f), 0, dp(8f), 0)
            includeFontPadding = false
            imeOptions = EditorInfo.IME_ACTION_NEXT
        }
        codeBox.addView(codeEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        codeRow.addView(codeBox, LinearLayout.LayoutParams(0, dp(46f), 1f))

        sendBtn = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF9BEAFF.toInt())
            text = "获取验证码"
            background = roundBg(0x1F31A8FF, 0x4D5FE3F7, 1f, 11f, context)
            isClickable = true
            isFocusable = true
            setPadding(dp(8f), 0, dp(8f), 0)
            setOnClickListener { onSendClicked() }
        }
        codeRow.addView(sendBtn, LinearLayout.LayoutParams(dp(108f), dp(46f)).apply { leftMargin = dp(8f) })
        otpGroup.addView(codeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })

        // 新账号注册密码（验证码发送后确认是新手机号时显示）
        regPwBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        regPwBlock.addView(fieldLabel("设置登录密码").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14f) }
        })
        val regPwBox = inputBox()
        regPwEt = passwordField("8–32 位，含字母和数字")
        regPwBox.addView(regPwEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        regPwBlock.addView(regPwBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46f)).apply { topMargin = dp(6f) })
        regPwBlock.addView(context.tv("新手机号验证后自动注册并设置此密码，之后可直接用手机号 + 密码登录。", 9.5f, 0xFF76849A.toInt()).apply {
            setLineSpacing(dp(2f).toFloat(), 1f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
        otpGroup.addView(regPwBlock, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        formCard.addView(otpGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // ---------------- 密码方式 ----------------
        pwGroup = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        pwGroup.addView(fieldLabel("登录密码").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14f) }
        })
        val pwBox = inputBox()
        pwEt = passwordField("请输入登录密码")
        pwBox.addView(pwEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pwGroup.addView(pwBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46f)).apply { topMargin = dp(6f) })
        pwGroup.addView(context.tv("忘记密码可直接用「验证码登录」；登录后可在「我的 → 修改登录密码」更换。", 9.5f, 0xFF76849A.toInt()).apply {
            setLineSpacing(dp(2f).toFloat(), 1f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
        formCard.addView(pwGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        errorTv = context.tv("", 10.5f, 0xFFFF8E9C.toInt()).apply {
            visibility = View.GONE
            setLineSpacing(dp(2f).toFloat(), 1f)
        }
        formCard.addView(errorTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f) })
        infoTv = context.tv("", 10.5f, 0xFF9BEAFF.toInt()).apply { visibility = View.GONE }
        formCard.addView(infoTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })

        loginBtn = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(UI.ACCENT_INK)
            text = "登录 / 注册"
            background = gradientBg(intArrayOf(0xFF54BCFF.toInt(), 0xFF2593EC.toInt()), 13f, context, 0x40FFFFFF)
            isClickable = true
            isFocusable = true
            isEnabled = false
            alpha = 0.45f
            setOnClickListener { onSubmitClicked() }
        }
        formCard.addView(loginBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { topMargin = dp(18f) })

        formCard.addView(context.tv("登录即代表你已阅读并同意《用户协议》与《隐私政策》", 9.5f, 0xFF76849A.toInt()).apply {
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12f) })

        content.addView(formCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14f) })

        // 提示卡
        val tips = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = roundBg(0x0FFFFFFF, 0x14FFFFFF, 1f, 14f, context)
        }
        tips.addView(context.tv("说明", 11f, 0xFFDCE5F1.toInt(), bold = true))
        tips.addView(context.tv("· 验证码由云端发送到你的手机，5 分钟内有效，请勿泄露给他人。\n· 新手机号验证通过后自动注册，注册时需设置登录密码（8–32 位，含字母和数字）。\n· 密码登录仅适用于已设置密码的账号；注册过但未设密码的老账号请使用验证码登录。\n· 登录后账号会话保留在本机，换机后需重新登录。", 10.5f, 0xFF93A2B8.toInt()).apply {
            setLineSpacing(dp(4f).toFloat(), 1f)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })
        content.addView(tips, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12f) })

        // 输入联动
        phoneEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { onPhoneChanged(s?.toString() ?: "") }
        })
        codeEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                hideError()
                updateLoginBtn()
            }
        })
        regPwEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                hideError()
                updateLoginBtn()
            }
        })
        pwEt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                hideError()
                updateLoginBtn()
            }
        })
        codeEt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_NEXT) {
                val ch = challenge
                if (ch != null && !ch.existingUser) regPwEt.requestFocus()
                else if (canSubmit()) onSubmitClicked()
                true
            } else false
        }
        regPwEt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                if (canSubmit()) onSubmitClicked()
                true
            } else false
        }
        pwEt.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                if (canSubmit()) onSubmitClicked()
                true
            } else false
        }
    }

    private fun fieldLabel(text: String): TextView = context.tv(text, 11f, 0xFFB8C4D6.toInt(), bold = true)

    private fun inputBox(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundBg(0x14FFFFFF, 0x1FFFFFFF, 1f, 11f, context)
    }

    private fun dividerV(): View = View(context).apply { setBackgroundColor(0x26FFFFFF) }

    private fun passwordField(hint: String): EditText = EditText(context).apply {
        background = null
        setTextColor(UI.TXT)
        setHintTextColor(0xFF6F7B8E.toInt())
        textSize = 15f
        this.hint = hint
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        filters = arrayOf(InputFilter.LengthFilter(64))
        setPadding(dp(12f), 0, dp(12f), 0)
        includeFontPadding = false
        imeOptions = EditorInfo.IME_ACTION_DONE
    }

    // ---------------------------------------------------------------- 交互

    private fun onModeChanged() {
        hideError()
        hideKeyboard()
        updateModeUi()
        renderInfo()
        updateLoginBtn()
    }

    private fun updateModeUi() {
        val pw = mode == "password"
        otpGroup.visibility = if (pw) View.GONE else View.VISIBLE
        pwGroup.visibility = if (pw) View.VISIBLE else View.GONE
        regPwBlock.visibility = if (!pw && challenge != null && challenge?.existingUser == false) View.VISIBLE else View.GONE
    }

    private fun onPhoneChanged(phone: String) {
        hideError()
        val ch = challenge
        if (ch != null && ch.phone11 != phone) {
            challenge = null
            timer?.cancel()
            timer = null
            countdownLeft = 0
            sending = false
            if (codeEt.text.isNotEmpty()) codeEt.setText("")
            if (regPwEt.text.isNotEmpty()) regPwEt.setText("")
            updateModeUi()
            if (mode == "otp") showInfo("手机号已修改，请重新获取验证码") else hideInfo()
            resetSendBtn()
        }
        updateLoginBtn()
    }

    private fun updateLoginBtn() {
        val ok = canSubmit() && !submitting
        loginBtn.isEnabled = ok
        loginBtn.alpha = if (ok) 1f else 0.45f
        if (submitting) {
            loginBtn.text = "正在验证…"
        } else {
            loginBtn.text = when {
                mode == "password" -> "密码登录"
                challenge != null && challenge?.existingUser == false -> "注册并登录"
                else -> "登录 / 注册"
            }
        }
    }

    private fun canSubmit(): Boolean {
        val phone = phoneEt.text.toString()
        if (!CloudAuth.isValidPhone(phone)) return false
        if (mode == "password") return pwEt.text.toString().isNotEmpty()
        val ch = challenge ?: return false
        if (ch.phone11 != phone) return false
        if (codeEt.text.toString().length != 6) return false
        if (!ch.existingUser && CloudAuth.passwordProblem(regPwEt.text.toString()) != null) return false
        return true
    }

    private fun onSendClicked() {
        if (sending || countdownLeft > 0) return
        val phone = phoneEt.text.toString().trim()
        if (!CloudAuth.isValidPhone(phone)) {
            showError("请输入正确的 11 位手机号")
            return
        }
        hideError()
        hideInfo()
        sending = true
        sendBtn.isEnabled = false
        sendBtn.alpha = 0.6f
        sendBtn.text = "发送中…"
        CloudAuth.sendCode(context, phone) { ok, ch, msg ->
            sending = false
            if (!ok || ch == null) {
                showError(msg ?: "验证码发送失败，请稍后重试")
                resetSendBtn()
                return@sendCode
            }
            // 当前输入未变化才接纳这次结果
            if (phoneEt.text.toString() != phone) {
                resetSendBtn()
                return@sendCode
            }
            challenge = ch
            updateModeUi()
            renderInfo()
            startCountdown()
            codeEt.requestFocus()
            updateLoginBtn()
        }
    }

    private fun renderInfo() {
        if (mode != "otp") {
            hideInfo()
            return
        }
        val ch = challenge
        if (ch == null) {
            hideInfo()
            return
        }
        val masked = CloudAuth.maskedPhone(ch.phone11)
        showInfo(
            if (ch.existingUser) "验证码已发送至 $masked，5 分钟内有效"
            else "验证码已发送至 $masked · 新手机号验证后自动注册，请在下方设置登录密码"
        )
    }

    private fun startCountdown() {
        timer?.cancel()
        countdownLeft = 60
        sendBtn.isEnabled = false
        sendBtn.alpha = 0.6f
        sendBtn.text = "${countdownLeft}s 后重发"
        timer = object : CountDownTimer(60_000L, 1_000L) {
            override fun onTick(msUntilFinished: Long) {
                countdownLeft = ((msUntilFinished + 999) / 1000).toInt().coerceAtLeast(0)
                if (countdownLeft > 0) sendBtn.text = "${countdownLeft}s 后重发"
            }
            override fun onFinish() {
                countdownLeft = 0
                resetSendBtn()
            }
        }.start()
    }

    private fun resetSendBtn() {
        countdownLeft = 0
        sending = false
        sendBtn.isEnabled = true
        sendBtn.alpha = 1f
        sendBtn.text = if (challenge != null) "重新获取" else "获取验证码"
    }

    private fun onSubmitClicked() {
        if (submitting) return
        val phone = phoneEt.text.toString()
        if (!CloudAuth.isValidPhone(phone)) {
            showError("请输入正确的 11 位手机号")
            return
        }
        if (mode == "password") {
            val pw = pwEt.text.toString()
            if (pw.isEmpty()) {
                showError("请输入登录密码")
                return
            }
            hideError()
            hideKeyboard()
            submitting = true
            updateLoginBtn()
            CloudAuth.signInWithPassword(context, phone, pw) { ok, msg ->
                submitting = false
                if (!ok) {
                    showError(msg ?: "登录失败，请重试")
                    updateLoginBtn()
                    return@signInWithPassword
                }
                clearAfterSuccess()
                cb.onLoggedIn()
            }
            return
        }
        val ch = challenge
        if (ch == null) {
            showError("请先获取短信验证码")
            return
        }
        if (ch.phone11 != phone) {
            showError("手机号已修改，请重新获取验证码")
            return
        }
        val code = codeEt.text.toString().trim()
        if (code.length != 6) {
            showError("请输入 6 位短信验证码")
            return
        }
        val regPw = if (ch.existingUser) null else regPwEt.text.toString()
        if (!ch.existingUser) {
            val prob = CloudAuth.passwordProblem(regPw ?: "")
            if (prob != null) {
                showError(prob)
                return
            }
        }
        hideError()
        hideKeyboard()
        submitting = true
        updateLoginBtn()
        CloudAuth.verifyAndSignIn(context, ch, code, regPw) { ok, msg ->
            submitting = false
            if (!ok) {
                showError(msg ?: "登录失败，请重试")
                updateLoginBtn()
                return@verifyAndSignIn
            }
            clearAfterSuccess()
            cb.onLoggedIn()
        }
    }

    private fun clearAfterSuccess() {
        challenge = null
        timer?.cancel()
        timer = null
        countdownLeft = 0
        codeEt.setText("")
        regPwEt.setText("")
        pwEt.setText("")
        hideError()
        hideInfo()
        resetSendBtn()
        updateModeUi()
        updateLoginBtn()
    }

    private fun showError(msg: String) {
        errorTv.text = msg
        if (errorTv.visibility != View.VISIBLE) errorTv.visibility = View.VISIBLE
    }

    private fun hideError() {
        if (errorTv.visibility != View.GONE) errorTv.visibility = View.GONE
    }

    private fun showInfo(msg: String) {
        infoTv.text = msg
        if (infoTv.visibility != View.VISIBLE) infoTv.visibility = View.VISIBLE
    }

    private fun hideInfo() {
        if (infoTv.visibility != View.GONE) infoTv.visibility = View.GONE
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
        phoneEt.clearFocus()
        codeEt.clearFocus()
        regPwEt.clearFocus()
        pwEt.clearFocus()
    }

    // ---------------------------------------------------------------- 开关

    fun open() {
        // 每次打开重置表单状态
        mode = "otp"
        modeSeg.select("otp")
        challenge = null
        sending = false
        submitting = false
        timer?.cancel()
        timer = null
        countdownLeft = 0
        phoneEt.setText("")
        codeEt.setText("")
        regPwEt.setText("")
        pwEt.setText("")
        hideError()
        hideInfo()
        resetSendBtn()
        updateModeUi()
        updateLoginBtn()
        visibility = VISIBLE
        alpha = 0f
        animate().alpha(1f).setDuration(180).start()
    }

    fun close() {
        hideKeyboard()
        timer?.cancel()
        timer = null
        visibility = GONE
    }

    fun isOpen(): Boolean = visibility == View.VISIBLE
}
