package com.wancai.decal

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.OffsetDateTime

/**
 * Pro 订阅云端权益：
 * - 方案价格来自云端 pro_plans（公开只读）；
 * - 用户权益来自 pro_subscriptions（RLS 仅本人可读），由服务端 RPC pro_redeem_code 核销兑换码后写入；
 * - 订单记录来自 pro_orders（RLS 仅本人可读）。
 * 客户端不保存/发送用户 id，身份完全由登录会话决定。
 */
object CloudPro {

    data class Plan(
        val key: String,
        val name: String,
        val priceCents: Int,
        val priceLabel: String,
        val durationDays: Int?,
        val sub: String,
        val badge: String?,
        val note: String,
    )

    data class Entitlement(
        val planKey: String,
        val lifetime: Boolean,
        val expiresAtMs: Long?,
        val startedAtMs: Long?,
        val source: String,
    ) {
        fun active(now: Long = System.currentTimeMillis()): Boolean = lifetime || (expiresAtMs ?: 0L) > now
    }

    data class Order(
        val orderNo: String,
        val planKey: String,
        val amountCents: Int,
        val channel: String,
        val status: String,
        val paidAtMs: Long?,
    )

    data class RedeemResult(
        val ok: Boolean,
        val planKey: String? = null,
        val planName: String? = null,
        val lifetime: Boolean = false,
        val expiresAtMs: Long? = null,
        val renewed: Boolean = false,
        val orderNo: String? = null,
        val amountCents: Int = 0,
        val msg: String? = null,
    )

    /** 云端不可达时的兜底价格（与数据库 pro_plans 保持一致）。 */
    val fallbackPlans: List<Plan> = listOf(
        Plan("month", "月付", 1800, "¥18", 30, "/ 月 · 30 天", null, "¥18 开通 30 天 Pro；有效期内可继续用兑换码续费，时长顺延。"),
        Plan("year", "年付", 12800, "¥128", 372, "/ 年 · 含 7 天赠送", "推荐", "¥128 开通 372 天（365 天 + 赠送 7 天）；有效期内续费时长顺延。"),
        Plan("life", "永久", 29800, "¥298", null, "买断 · 一次付费", null, "一次付费长期有效，含后续同版本更新；不再需要续费。"),
    )

    fun planName(key: String?): String =
        fallbackPlans.firstOrNull { it.key == key }?.name ?: "Pro"

    // ---------------------------------------------------------------- 方案

    fun fetchPlans(ctx: Context, cb: (List<Plan>) -> Unit) {
        CloudAuth.dbPublicGet(
            ctx,
            "/pro_plans?select=key,name,price_cents,price_label,duration_days,sub,badge,note&active=eq.true&order=sort_order.asc"
        ) { resp ->
            if (!resp.ok) {
                cb(fallbackPlans)
                return@dbPublicGet
            }
            val out = ArrayList<Plan>()
            try {
                val arr = JSONArray(resp.text)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val key = o.optString("key", "")
                    if (key.isEmpty()) continue
                    val name = o.optString("name", "").ifEmpty { planName(key) }
                    out.add(
                        Plan(
                            key = key,
                            name = name,
                            priceCents = o.optInt("price_cents", 0),
                            priceLabel = o.optString("price_label", ""),
                            durationDays = if (o.isNull("duration_days")) null else o.optInt("duration_days"),
                            sub = o.optString("sub", ""),
                            badge = if (o.isNull("badge")) null else o.optString("badge", ""),
                            note = o.optString("note", ""),
                        )
                    )
                }
            } catch (e: Exception) {
                cb(fallbackPlans)
                return@dbPublicGet
            }
            cb(if (out.isEmpty()) fallbackPlans else out)
        }
    }

    // ---------------------------------------------------------------- 权益

    /** 读取当前登录账号的云端 Pro 权益；无记录返回 active=false 的 Entitlement；未登录/网络错误返回 err。 */
    fun fetchEntitlement(ctx: Context, cb: (Entitlement?, String?) -> Unit) {
        CloudAuth.dbRequest(
            ctx, "GET",
            "/pro_subscriptions?select=plan_key,expires_at,started_at,source&limit=1", null
        ) { resp ->
            if (resp.status == 401) {
                cb(null, "请先登录账号")
                return@dbRequest
            }
            if (!resp.ok) {
                cb(null, dbError(resp))
                return@dbRequest
            }
            try {
                val arr = JSONArray(resp.text)
                if (arr.length() == 0) {
                    cb(Entitlement("", false, null, null, ""), null)
                    return@dbRequest
                }
                val o = arr.getJSONObject(0)
                val expires = parseMs(o.optString("expires_at", ""))
                cb(
                    Entitlement(
                        planKey = o.optString("plan_key", "year"),
                        lifetime = o.isNull("expires_at"),
                        expiresAtMs = expires,
                        startedAtMs = parseMs(o.optString("started_at", "")),
                        source = o.optString("source", "redeem"),
                    ),
                    null
                )
            } catch (e: Exception) {
                cb(null, "权益数据解析失败，请稍后重试")
            }
        }
    }

    // ---------------------------------------------------------------- 兑换

    /** 服务端核销兑换码并写入订阅与订单。 */
    fun redeem(ctx: Context, rawCode: String, cb: (RedeemResult) -> Unit) {
        val code = rawCode.trim().uppercase()
        if (code.isEmpty()) {
            cb(RedeemResult(false, msg = "请输入兑换码"))
            return
        }
        CloudAuth.dbRequest(
            ctx, "POST", "/rpc/pro_redeem_code",
            JSONObject().apply { put("p_code", code) }
        ) { resp ->
            if (!resp.ok) {
                cb(RedeemResult(false, msg = mapRedeemError(resp)))
                return@dbRequest
            }
            try {
                val o = JSONObject(resp.text)
                if (o.optBoolean("ok", false)) {
                    val planKey = o.optString("plan_key", "year")
                    cb(
                        RedeemResult(
                            ok = true,
                            planKey = planKey,
                            planName = o.optString("plan_name", "").ifEmpty { planName(planKey) },
                            lifetime = o.optBoolean("lifetime", false),
                            expiresAtMs = if (o.isNull("expires_at_ms")) null else o.optLong("expires_at_ms"),
                            renewed = o.optBoolean("renewed", false),
                            orderNo = o.optString("order_no", ""),
                            amountCents = o.optInt("amount_cents", 0),
                        )
                    )
                } else {
                    cb(RedeemResult(false, msg = "兑换失败，请稍后重试"))
                }
            } catch (e: Exception) {
                cb(RedeemResult(false, msg = "兑换结果解析失败，请稍后重试"))
            }
        }
    }

    // ---------------------------------------------------------------- 订单

    fun fetchOrders(ctx: Context, cb: (List<Order>?, String?) -> Unit) {
        CloudAuth.dbRequest(
            ctx, "GET",
            "/pro_orders?select=order_no,plan_key,amount_cents,channel,status,paid_at&order=created_at.desc&limit=20", null
        ) { resp ->
            if (resp.status == 401) {
                cb(null, "请先登录账号")
                return@dbRequest
            }
            if (!resp.ok) {
                cb(null, dbError(resp))
                return@dbRequest
            }
            try {
                val arr = JSONArray(resp.text)
                val out = ArrayList<Order>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    out.add(
                        Order(
                            orderNo = o.optString("order_no", ""),
                            planKey = o.optString("plan_key", ""),
                            amountCents = o.optInt("amount_cents", 0),
                            channel = o.optString("channel", "redeem"),
                            status = o.optString("status", "paid"),
                            paidAtMs = parseMs(o.optString("paid_at", "")),
                        )
                    )
                }
                cb(out, null)
            } catch (e: Exception) {
                cb(null, "订单数据解析失败，请稍后重试")
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    fun parseMs(s: String): Long? {
        if (s.isBlank() || s == "null") return null
        return try {
            OffsetDateTime.parse(s).toInstant().toEpochMilli()
        } catch (e: Exception) {
            null
        }
    }

    private fun dbError(resp: CloudAuth.DbResp): String = when {
        resp.status == 0 -> "网络连接失败，请检查网络后重试"
        resp.status == 401 || resp.status == 403 -> "登录状态已失效，请重新登录"
        resp.status == 404 -> "服务暂不可用，请稍后重试"
        else -> "服务繁忙，请稍后重试"
    }

    private fun mapRedeemError(resp: CloudAuth.DbResp): String {
        if (resp.status == 0) return "网络连接失败，请检查网络后重试"
        val raw = try {
            JSONObject(resp.text).optString("message", "")
        } catch (e: Exception) {
            ""
        }.lowercase()
        return when {
            raw.contains("not_authenticated") -> "请先登录账号后再兑换"
            raw.contains("code_required") -> "请输入兑换码"
            raw.contains("code_not_found") -> "兑换码不存在，请核对后重试"
            raw.contains("code_disabled") -> "该兑换码已停用"
            raw.contains("code_used") -> "该兑换码已被使用"
            raw.contains("code_expired") -> "该兑换码已过期"
            raw.contains("already_lifetime") -> "当前账号已是永久 Pro，无需重复兑换"
            raw.contains("plan_not_found") -> "该方案已下架，请稍后再试"
            raw.contains("permission denied") || resp.status == 401 || resp.status == 403 -> "请先登录账号后再兑换"
            resp.status == 404 -> "兑换服务暂不可用，请稍后重试"
            else -> "兑换失败，请稍后重试"
        }
    }
}
