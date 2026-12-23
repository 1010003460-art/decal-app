package com.wancai.decal

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 云端账号：手机号 + 短信验证码的注册 / 登录（未注册手机号验证后自动创建账号）。
 * 直连 WorkBuddy 云服务 Auth 数据面；会话保存在本机 SharedPreferences。
 * 不记录验证码、会话令牌等敏感值到日志。
 */
object CloudAuth {
    private const val BASE = "https://decal-app.app.workbuddy.host/.cloud/auth"
    private const val DB_BASE = "https://decal-app.app.workbuddy.host/.cloud/database/rest"
    private const val PUBLISHABLE_KEY = "wbpk_FlG92cVXVuE9qfoiA2PwK1_hpimhqWo2bDL26e6ELnGX7f0hHRSf8fg"
    private const val PREFS = "decal_cloud_auth"

    private const val K_ACCESS = "access_token"
    private const val K_REFRESH = "refresh_token"
    private const val K_EXPIRES = "expires_at"
    private const val K_UID = "uid"
    private const val K_PHONE = "phone"
    private const val K_NAME = "name"

    private const val PHONE_RE = "^1\\d{10}$"

    data class Session(
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long,
        val userId: String,
        val phone: String,
        val name: String,
    )

    data class Challenge(
        val phone11: String,
        val phoneNumber: String,
        val verificationId: String,
        val existingUser: Boolean,
    )

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    // ---------------------------------------------------------------- 本地会话

    fun session(ctx: Context): Session? {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val access = sp.getString(K_ACCESS, "") ?: ""
        if (access.isEmpty()) return null
        return Session(
            access, sp.getString(K_REFRESH, "") ?: "", sp.getLong(K_EXPIRES, 0L),
            sp.getString(K_UID, "") ?: "", sp.getString(K_PHONE, "") ?: "", sp.getString(K_NAME, "") ?: ""
        )
    }

    fun isLoggedIn(ctx: Context): Boolean = session(ctx) != null

    fun maskedPhone(phone: String): String {
        val digits = phone.filter { it.isDigit() }.takeLast(11)
        return if (digits.length == 11) digits.substring(0, 3) + "****" + digits.substring(7) else phone
    }

    fun displayName(s: Session?): String {
        if (s == null) return "游客用户"
        val p = maskedPhone(s.phone)
        return p.ifEmpty { s.name.ifEmpty { "修个小图用户" } }
    }

    fun userIdShort(s: Session): String {
        val clean = s.userId.filter { it.isLetterOrDigit() }
        return when {
            clean.length > 8 -> clean.takeLast(8)
            clean.isNotEmpty() -> clean
            else -> "--------"
        }
    }

    private fun save(ctx: Context, s: Session) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(K_ACCESS, s.accessToken)
            .putString(K_REFRESH, s.refreshToken)
            .putLong(K_EXPIRES, s.expiresAt)
            .putString(K_UID, s.userId)
            .putString(K_PHONE, s.phone)
            .putString(K_NAME, s.name)
            .apply()
    }

    private fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    // ---------------------------------------------------------------- 发码 / 验码

    fun isValidPhone(phone11: String): Boolean = Regex(PHONE_RE).matches(phone11)

    /** 密码规则：8–32 位，至少包含字母和数字，不含空白字符。返回 null 表示通过。 */
    fun passwordProblem(pw: String): String? = when {
        pw.length < 8 || pw.length > 32 -> "密码需为 8–32 位"
        pw.any { it.isWhitespace() } -> "密码不能包含空格"
        !pw.any { it.isLetter() } || !pw.any { it.isDigit() } -> "密码需同时包含字母和数字"
        else -> null
    }

    private fun normalized(phone11: String): String = "+86 $phone11"

    /** 发送短信验证码；成功返回 Challenge（含 verificationId 与是否老用户）。 */
    fun sendCode(ctx: Context, phone11: String, cb: (ok: Boolean, challenge: Challenge?, msg: String?) -> Unit) {
        if (!isValidPhone(phone11)) {
            post { cb(false, null, "请输入正确的 11 位手机号") }
            return
        }
        io.execute {
            val body = JSONObject().apply {
                put("phone_number", normalized(phone11))
                put("target", "ANY")
            }
            val r = request("POST", "/v1/verification", body, null)
            if (r.ok) {
                val verificationId = r.json?.optString("verification_id") ?: ""
                if (verificationId.isEmpty()) {
                    post { cb(false, null, "服务返回异常，请稍后重试") }
                } else {
                    val existing = r.json?.optBoolean("is_user", false) == true
                    post { cb(true, Challenge(phone11, normalized(phone11), verificationId, existing), null) }
                }
            } else {
                post { cb(false, null, friendly(r.message, "验证码发送失败，请稍后重试")) }
            }
        }
    }

    /**
     * 校验验证码并完成登录 / 注册：
     * 老用户 → signin；新用户 → signup（自动注册，必须同时设置登录密码）→ 建立会话。
     */
    fun verifyAndSignIn(
        ctx: Context,
        challenge: Challenge,
        code: String,
        password: String?,
        cb: (ok: Boolean, msg: String?) -> Unit,
    ) {
        if (code.length != 6 || code.any { !it.isDigit() }) {
            post { cb(false, "请输入 6 位短信验证码") }
            return
        }
        if (challenge.phone11 != challenge.phoneNumber.filter { it.isDigit() }.takeLast(11)) {
            post { cb(false, "手机号已变更，请重新获取验证码") }
            return
        }
        if (!challenge.existingUser) {
            val prob = passwordProblem(password ?: "")
            if (prob != null) {
                post { cb(false, prob) }
                return
            }
        }
        val app = ctx.applicationContext
        io.execute {
            val verified = request(
                "POST", "/v1/verification/verify",
                JSONObject().apply {
                    put("verification_id", challenge.verificationId)
                    put("verification_code", code.trim())
                }, null
            )
            if (!verified.ok) {
                post { cb(false, friendly(verified.message, "验证码不正确或已过期")) }
                return@execute
            }
            val vToken = verified.json?.optString("verification_token") ?: ""
            if (vToken.isEmpty()) {
                post { cb(false, "服务返回异常，请稍后重试") }
                return@execute
            }
            val sessionRes = if (challenge.existingUser) {
                request(
                    "POST", "/v1/signin",
                    JSONObject().apply {
                        put("username", challenge.phoneNumber)
                        put("verification_token", vToken)
                    }, null
                )
            } else {
                request(
                    "POST", "/v1/signup",
                    JSONObject().apply {
                        put("phone_number", challenge.phoneNumber)
                        put("verification_token", vToken)
                        put("password", password ?: "")
                    }, null
                )
            }
            val parsed = if (sessionRes.ok) parseSession(sessionRes.json) else null
            if (parsed == null) {
                post { cb(false, friendly(sessionRes.message, "登录失败，请重试")) }
                return@execute
            }
            save(app, parsed.copy(phone = parsed.phone.ifEmpty { challenge.phone11 }))
            post { cb(true, null) }
        }
    }

    /** 手机号 + 密码登录。 */
    fun signInWithPassword(ctx: Context, phone11: String, password: String, cb: (ok: Boolean, msg: String?) -> Unit) {
        if (!isValidPhone(phone11)) {
            post { cb(false, "请输入正确的 11 位手机号") }
            return
        }
        if (password.isEmpty()) {
            post { cb(false, "请输入登录密码") }
            return
        }
        val app = ctx.applicationContext
        io.execute {
            val r = request("POST", "/v1/signin", JSONObject().apply {
                put("username", normalized(phone11))
                put("password", password)
            }, null)
            val parsed = if (r.ok) parseSession(r.json) else null
            if (parsed == null) {
                val msg = if (r.ok) "服务返回异常，请稍后重试" else friendly(r.message, "登录失败，请重试")
                post { cb(false, msg) }
                return@execute
            }
            save(app, parsed.copy(phone = parsed.phone.ifEmpty { phone11 }))
            post { cb(true, null) }
        }
    }

    /** 已登录后修改登录密码：先用原密码换取 sudo_token，再更新密码。 */
    fun changePassword(ctx: Context, oldPassword: String, newPassword: String, cb: (ok: Boolean, msg: String?) -> Unit) {
        if (oldPassword.isEmpty()) {
            post { cb(false, "请输入原密码") }
            return
        }
        val prob = passwordProblem(newPassword)
        if (prob != null) {
            post { cb(false, prob) }
            return
        }
        if (newPassword == oldPassword) {
            post { cb(false, "新密码不能与原密码相同") }
            return
        }
        val app = ctx.applicationContext
        io.execute {
            val s = refreshSync(app, force = false)
            if (s == null) {
                post { cb(false, "请先登录账号") }
                return@execute
            }
            val sudo = request("POST", "/v1/user/sudo", JSONObject().apply {
                put("password", oldPassword)
            }, s.accessToken)
            if (!sudo.ok) {
                post { cb(false, passwordError(sudo.message, "原密码不正确")) }
                return@execute
            }
            val sudoToken = sudo.json?.optString("sudo_token", "") ?: ""
            if (sudoToken.isEmpty()) {
                post { cb(false, "服务返回异常，请稍后重试") }
                return@execute
            }
            val upd = request("PATCH", "/v1/user/password", JSONObject().apply {
                put("sudo_token", sudoToken)
                put("new_password", newPassword)
            }, s.accessToken)
            if (!upd.ok) {
                post { cb(false, passwordError(upd.message, "修改密码失败，请重试")) }
                return@execute
            }
            post { cb(true, null) }
        }
    }

    // ---------------------------------------------------------------- 续期 / 退出

    /**
     * 同步获取可用会话（io 线程调用）：
     * - 未过期（含 60 秒余量）直接返回；
     * - 临近过期 / force 时用 refresh_token 续期，并保留旧会话中缺失的手机号、uid、name；
     * - 刷新被服务端拒绝（400/401/403）则清除本地会话；网络异常保留旧会话（若未硬过期）。
     */
    private fun refreshSync(app: Context, force: Boolean): Session? {
        val cur = session(app) ?: return null
        val now = System.currentTimeMillis()
        if (!force && cur.expiresAt - now > 60_000L) return cur
        if (cur.refreshToken.isEmpty()) {
            if (cur.expiresAt > now) return cur
            clear(app)
            return null
        }
        val r = request(
            "POST", "/v1/token",
            JSONObject().apply {
                put("grant_type", "refresh_token")
                put("refresh_token", cur.refreshToken)
            }, null
        )
        if (r.ok) {
            val s = parseSession(r.json)
            if (s == null) {
                clear(app)
                return null
            }
            val merged = s.copy(
                refreshToken = s.refreshToken.ifEmpty { cur.refreshToken },
                phone = s.phone.ifEmpty { cur.phone },
                userId = s.userId.ifEmpty { cur.userId },
                name = s.name.ifEmpty { cur.name },
                expiresAt = if (s.expiresAt > 0) s.expiresAt else cur.expiresAt,
            )
            save(app, merged)
            return merged
        }
        if (r.status == 400 || r.status == 401 || r.status == 403) {
            clear(app)
            return null
        }
        // 网络异常：未硬过期时继续用旧 token 尝试
        return if (cur.expiresAt > now) cur else null
    }

    /** 启动时调用：会话临近过期则用 refresh_token 续期；失效则清除本地会话，网络异常保留。 */
    fun refreshIfNeeded(ctx: Context, done: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        val cur = session(app)
        if (cur == null) {
            done?.let { post(it) }
            return
        }
        if (cur.expiresAt - System.currentTimeMillis() > 5 * 60 * 1000L) {
            done?.let { post(it) }
            return
        }
        io.execute {
            refreshSync(app, force = true)
            done?.let { post(it) }
        }
    }

    /** 退出登录：先清本地（断网也能退出），同时通知服务端注销会话。 */
    fun signOut(ctx: Context, done: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        val cur = session(app)
        clear(app)
        if (cur != null && cur.accessToken.isNotEmpty()) {
            io.execute {
                request("POST", "/v1/user/signout", JSONObject(), cur.accessToken)
                done?.let { post(it) }
            }
        } else {
            done?.let { post(it) }
        }
    }

    // ---------------------------------------------------------------- 数据库（PostgREST）

    data class DbResp(val ok: Boolean, val status: Int, val text: String)

    /** 携带当前登录会话调用云数据库 REST（PostgREST）；无会话返回 status=401。 */
    fun dbRequest(ctx: Context, method: String, path: String, body: JSONObject?, cb: (DbResp) -> Unit) {
        val app = ctx.applicationContext
        io.execute {
            var s = refreshSync(app, force = false)
            if (s == null) {
                post { cb(DbResp(false, 401, "")) }
                return@execute
            }
            var resp = dbHttp(method, path, body, s.accessToken)
            if (resp.status == 401) {
                val s2 = refreshSync(app, force = true)
                if (s2 != null) resp = dbHttp(method, path, body, s2.accessToken)
            }
            post { cb(resp) }
        }
    }

    /** 无需登录的公开读（如 Pro 方案价格）。 */
    fun dbPublicGet(ctx: Context, path: String, cb: (DbResp) -> Unit) {
        io.execute {
            post { cb(dbHttp("GET", path, null, null)) }
        }
    }

    private fun dbHttp(method: String, path: String, body: JSONObject?, token: String?): DbResp {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(DB_BASE + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 12000
                readTimeout = 15000
                doInput = true
                setRequestProperty("x-wb-webapp-access-key", PUBLISHABLE_KEY)
                setRequestProperty("Accept", "application/json")
                if (token != null) setRequestProperty("Authorization", "Bearer $token")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                conn.outputStream.use { os: OutputStream -> os.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            } ?: ""
            return DbResp(code in 200..299, code, text)
        } catch (e: Exception) {
            return DbResp(false, 0, "")
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------------------------------------------------------- HTTP

    private data class Resp(val ok: Boolean, val status: Int, val json: JSONObject?, val message: String)

    private fun request(method: String, path: String, body: JSONObject?, token: String?): Resp {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 12000
                readTimeout = 15000
                doInput = true
                setRequestProperty("x-wb-webapp-access-key", PUBLISHABLE_KEY)
                setRequestProperty("Accept", "application/json")
                if (token != null) setRequestProperty("Authorization", "Bearer $token")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                conn.outputStream.use { os: OutputStream -> os.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
            } ?: ""
            val json = runCatching { if (text.isBlank()) null else JSONObject(text) }.getOrNull()
            if (code in 200..299) return Resp(true, code, json, "")
            val raw = json?.let { j ->
                listOf("error_description", "message", "msg", "error").firstNotNullOfOrNull { k ->
                    j.optString(k, "").takeIf { it.isNotEmpty() && it != "null" }
                }
            } ?: ""
            return Resp(false, code, json, raw)
        } catch (e: Exception) {
            return Resp(false, 0, null, "NETWORK")
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseSession(json: JSONObject?): Session? {
        if (json == null) return null
        val access = json.optString("access_token", "")
        if (access.isEmpty()) return null
        val expiresIn = json.optLong("expires_in", 3600L).let { if (it <= 0) 3600L else it }
        val nested = json.optJSONObject("user") ?: json.optJSONObject("user_metadata")
        fun pick(obj: JSONObject?, keys: List<String>): String {
            if (obj == null) return ""
            for (k in keys) {
                val v = obj.optString(k, "")
                if (v.isNotEmpty() && v != "null") return v
            }
            return ""
        }
        val phone = pick(json, listOf("phone_number", "phone")).ifEmpty { pick(nested, listOf("phone_number", "phone")) }
        val name = pick(json, listOf("name")).ifEmpty { pick(nested, listOf("name")) }
        return Session(
            accessToken = access,
            refreshToken = json.optString("refresh_token", ""),
            expiresAt = System.currentTimeMillis() + expiresIn * 1000L,
            userId = json.optString("sub", "").ifEmpty { json.optString("uid", "") },
            phone = phone,
            name = name,
        )
    }

    /** 归一网络与服务端错误，避免把英文原始报错直接抛给用户。 */
    private fun friendly(raw: String, fallback: String): String {
        if (raw == "NETWORK" || raw.isEmpty()) return "网络连接失败，请检查网络后重试"
        val lower = raw.lowercase()
        return when {
            lower.contains("limitexceeded") || lower.contains("daily limit") || lower.contains("upper limit") ->
                "该手机号今日发送次数已达上限，请明天再试"
            lower.contains("too many") || lower.contains("throttl") || lower.contains("frequent") || lower.contains("频繁") ->
                "发送过于频繁，请稍后再试"
            lower.contains("invalid_username_or_password") || lower.contains("username or password") ||
                lower.contains("invalid login credentials") || lower.contains("invalid_credentials") ->
                "手机号或密码不正确"
            lower.contains("already") && (lower.contains("registered") || lower.contains("exists") || lower.contains("signup")) ->
                "该手机号已注册，请直接登录"
            (lower.contains("password") && (lower.contains("too short") || lower.contains("weak") || lower.contains("at least") || lower.contains("characters") || lower.contains("should"))) ->
                "密码不符合要求（8–32 位，需含字母和数字）"
            lower.contains("invalid") && (lower.contains("code") || lower.contains("token") || lower.contains("otp") || lower.contains("verification")) ->
                "验证码不正确或已过期，请重新获取"
            lower.contains("expired") -> "验证码已过期，请重新获取"
            lower.contains("not found") || lower.contains("not exist") || lower.contains("no user") ->
                fallback
            else -> raw.take(80)
        }
    }

    /** 改密相关错误归一（原密码错误 / 新密码不合规 / 网络异常）。 */
    private fun passwordError(raw: String, fallback: String): String {
        if (raw == "NETWORK" || raw.isEmpty()) return "网络连接失败，请检查网络后重试"
        val l = raw.lowercase()
        return when {
            l.contains("same") && l.contains("password") -> "新密码不能与原密码相同"
            l.contains("weak") || l.contains("too short") || l.contains("strength") || l.contains("at least") || (l.contains("password") && l.contains("should")) ->
                "新密码不符合要求（8–32 位，需含字母和数字）"
            l.contains("password") && (l.contains("invalid") || l.contains("incorrect") || l.contains("wrong") || l.contains("mismatch") || l.contains("current") || l.contains("old")) ->
                fallback
            (l.contains("not") && (l.contains("support") || l.contains("allowed"))) -> "当前账号不支持密码修改，请使用验证码登录"
            else -> raw.take(80)
        }
    }

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}
