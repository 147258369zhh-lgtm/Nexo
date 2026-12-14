package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.model.runtimeProviderType
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Explicit manual refresh only, with no cross-origin redirects or remote executable templates. */
internal object RelayAccountInfo {
    const val ACTUAL_COST_LABEL = "此 Key 站方累计实扣"
    data class Field(val label: String, val value: String)
    data class Result(
        val source: String,
        val balances: List<Field> = emptyList(),
        val usage: List<Field> = emptyList(),
        val note: String? = null,
    ) {
        val hasData: Boolean get() = balances.isNotEmpty() || usage.isNotEmpty()
    }
    private data class Reply(val status: Int, val json: JSONObject?)
    private val client by lazy {
        AgentHttpClient.client.newBuilder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(6, TimeUnit.SECONDS).build()
    }
    fun supports(provider: ProviderSetting): Boolean {
        if (provider.authMode != ProviderAuthModes.API_KEY) return false
        if (provider.runtimeProviderType != ProviderTypes.OPENAI_COMPATIBLE) return false
        if (provider.sourceType == ProviderSourceTypes.CUSTOM) return true
        val host = provider.baseUrl.trim().toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        return host.contains("aihubmix.com")
    }

    internal fun endpoints(base: String, allowInsecureHttp: Boolean = false): List<HttpUrl> {
        val trimmed = base.trim()
        val url = trimmed.toHttpUrlOrNull() ?: return emptyList()
        val schemeOk = url.isHttps || (allowInsecureHttp && ProviderEndpoint.isLocalOrPrivate(trimmed))
        if (!schemeOk || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return emptyList()
        val path = url.encodedPath.trimEnd('/').removeSuffix("/chat/completions").removeSuffix("/responses")
            .removeSuffix("/models").removeSuffix("/v1")
        return listOf(
            "$path/v1/usage",
            "$path/api/usage/token/",
            "$path/v1/dashboard/billing/subscription",
        ).map { url.newBuilder().encodedPath(it).build() }
    }

    suspend fun query(provider: ProviderSetting): Result {
        val targets = endpoints(provider.baseUrl, provider.allowInsecureHttp)
        if (!supports(provider) || !provider.isEnabled || provider.apiKey.isBlank() || targets.isEmpty()) {
            return Result("未查询", note = "需要已启用的提供商、有效地址和 API Key")
        }
        var denied = false
        var unavailable = false
        for ((index, url) in targets.withIndex()) {
            val reply = read(url, provider.apiKey)
            denied = denied || reply.status in setOf(401, 403)
            unavailable = unavailable || reply.status == 0 || reply.status == 429 || reply.status >= 500
            val body = reply.json ?: continue
            when (index) {
                0 -> parse(body, sub2 = true)?.let { return it }
                1 -> parse(body, sub2 = false)?.let { return it }
                2 -> parseBillingSubscription(body, url, provider.apiKey)?.let { return it }
            }
        }
        return Result("暂无站方用量", note = when {
            denied -> "站方拒绝当前 Key 查询；不代表推理也不可用"
            unavailable -> "站方接口暂不可用，请稍后重试"
            else -> "未返回已知的 Sub2API / New API / One API 用量格式"
        })
    }

    private suspend fun parseBillingSubscription(subJson: JSONObject, subUrl: HttpUrl, apiKey: String): Result? {
        val hardLimit = (subJson.opt("hard_limit_usd") as? Number)?.toDouble()
            ?: (subJson.opt("system_hard_limit_usd") as? Number)?.toDouble()
            ?: return null
        if (!hardLimit.isFinite() || hardLimit < 0.0) return null
        val usageUrl = subUrl.newBuilder()
            .encodedPath(subUrl.encodedPath.removeSuffix("/subscription") + "/usage")
            .build()
        val usageJson = read(usageUrl, apiKey).json
        val totalUsageCents = (usageJson?.opt("total_usage") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }
        val totalUsageUsd = totalUsageCents?.div(100.0)
        val remainingUsd = if (totalUsageUsd != null) (hardLimit - totalUsageUsd).coerceAtLeast(0.0) else null
        val balances = buildList {
            if (hardLimit >= 100_000_000.0) {
                add(Field("Key 额度", "不限"))
            } else {
                remainingUsd?.let { formatBalanceMaxTwoDecimals(it.toString()) }
                    ?.let { add(Field("账户剩余", "$$it USD")) }
                formatBalanceMaxTwoDecimals(hardLimit.toString())
                    ?.let { add(Field("总额度", "$$it USD")) }
            }
        }
        val usage = buildList {
            totalUsageUsd?.let { formatBalanceMaxTwoDecimals(it.toString()) }
                ?.let { add(Field("累计已用", "$$it USD")) }
        }
        if (balances.isEmpty() && usage.isEmpty()) return null
        return Result("One API / 中转站", balances, usage)
    }

    /** Formats balance/money numbers with at most 2 decimal places (HALF_UP, no trailing zeros). */
    internal fun formatBalanceMaxTwoDecimals(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 48) return null
        val dec = trimmed.toBigDecimalOrNull() ?: return null
        if (dec.abs() > BigDecimal("1e24") || dec.scale() !in -24..24) return null
        val rounded = dec.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros()
        return if (rounded.signum() == 0) "0" else rounded.toPlainString()
    }

    internal fun parse(root: JSONObject, sub2: Boolean): Result? {
        fun JSONObject.amount(key: String): String? = (opt(key) as? Number)?.toString()
            ?.takeIf { it.length <= 48 }?.toBigDecimalOrNull()
            ?.takeIf { it.abs() <= BigDecimal("1e24") && it.scale() in -24..24 }?.stripTrailingZeros()?.toPlainString()
        fun JSONObject.moneyAmount(key: String): String? = (opt(key) as? Number)?.toString()
            ?.let(::formatBalanceMaxTwoDecimals)
        if (!sub2) {
            val data = root.optJSONObject("data") ?: return null
            if (!(root.optBoolean("code") || root.optBoolean("success")) || data.optString("object") != "token_usage") return null
            val balances = buildList {
                if (data.optBoolean("unlimited_quota")) add(Field("Key 额度", "不限"))
                else data.moneyAmount("total_available")?.let { add(Field("Key 剩余", "$it 额度单位")) }
                data.optJSONObject("user_quota")?.moneyAmount("total_available")?.let { add(Field("账户剩余", "$it 额度单位")) }
            }
            val usage = listOfNotNull(data.moneyAmount("total_used")?.let { Field("Key 已用", "$it 额度单位") })
            return Result("New API · 站方返回", balances, usage,
                note = "未返回额度值".takeIf { balances.isEmpty() && usage.isEmpty() })
        }
        val mode = root.optString("mode")
        if (mode !in setOf("unrestricted", "quota_limited") || root.opt("isValid") !is Boolean) return null
        val quota = root.optJSONObject("quota")
        fun JSONObject.unit(): String = optString("unit").takeIf { it in setOf("USD", "CNY", "EUR") } ?: "站方单位"
        val balances = buildList {
            quota?.moneyAmount("remaining")?.let { add(Field("Key 剩余", "$it ${quota.unit()}")) }
            if (mode == "unrestricted") root.moneyAmount("balance")?.let { add(Field("钱包余额", "$it ${root.unit()}")) }
            if (isEmpty()) root.moneyAmount("remaining")?.let { add(Field("站方剩余", "$it ${root.unit()}")) }
        }
        val usage = buildList {
            quota?.moneyAmount("used")?.let { add(Field("Key 已用", "$it ${quota.unit()}")) }
            val reportedUsage = root.optJSONObject("usage")
            reportedUsage?.optJSONObject("today")?.let { today ->
                today.amount("requests")?.let { add(Field("今日请求", it)) }
                today.amount("total_tokens")?.let { add(Field("今日 Token", it)) }
            }
            reportedUsage?.optJSONObject("total")?.let { total ->
                total.amount("requests")?.let { add(Field("累计请求", it)) }
                total.amount("total_tokens")?.let { add(Field("累计 Token", it)) }
                total.moneyAmount("actual_cost")?.let { add(Field(ACTUAL_COST_LABEL, "$it ${root.unit()}")) }
            }
            root.optJSONArray("model_stats")?.length()?.let { add(Field("有用量记录的模型", it.toString())) }
        }
        val note = when {
            !root.optBoolean("isValid") -> "站方标记当前 Key 无效"
            root.optJSONObject("subscription") != null -> "站方返回订阅账户"
            balances.isEmpty() && usage.isEmpty() -> "当前 Key 没有可显示的余额或用量"
            else -> null
        }
        return Result("Sub2API · 站方返回", balances, usage, note)
    }

    private suspend fun read(url: HttpUrl, token: String): Reply = suspendCancellableCoroutine { continuation ->
        val request = try {
            Request.Builder().url(url).header("Accept", "application/json").header("Authorization", "Bearer $token").get().build()
        } catch (_: IllegalArgumentException) {
            continuation.resume(Reply(0, null))
            return@suspendCancellableCoroutine
        }
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resume(Reply(0, null)) }
            override fun onResponse(call: Call, response: Response) {
                val reply = response.use {
                    Reply(it.code, if (it.isSuccessful) runCatching {
                        val source = it.body.source()
                        require(!source.request(256 * 1024L + 1))
                        JSONObject(source.readUtf8())
                    }.getOrNull() else null)
                }
                continuation.resume(reply)
            }
        })
    }
}
