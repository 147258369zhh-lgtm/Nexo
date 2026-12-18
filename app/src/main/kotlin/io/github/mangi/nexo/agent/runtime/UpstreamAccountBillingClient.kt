package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderEndpoint
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.repository.CommunityCatalogRepository
import io.github.mangi.nexo.data.repository.RelayAccountInfo
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import java.io.IOException
import java.math.BigDecimal
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/**
 * Manual-refresh client for reading upstream account balances and live per-model pricing across
 * OpenRouter, DeepSeek, Sub2API, New API, and models.dev community reference pricing.
 * Never logs credentials, never follows cross-origin redirects, and strictly uses HTTPS.
 */
internal object UpstreamAccountBillingClient {
    data class BalanceSnapshot(
        val providerId: String,
        val providerName: String,
        val source: String,
        val primaryBalance: String?,
        val secondaryMetric: String?,
        val fields: List<RelayAccountInfo.Field>,
        val note: String? = null,
        val fetchedAt: Long = System.currentTimeMillis(),
        // A key may have its own spending limit even when the account wallet is unknown.
        val keyQuota: String? = null,
        val balanceCalculated: Boolean = false,
        // Only an explicit upstream actual_cost is a charge. Token price tables are estimates.
        val actualKeyCharge: String? = null,
    ) {
        val hasData: Boolean get() = primaryBalance != null || keyQuota != null || fields.isNotEmpty()
    }

    data class PriceSyncSummary(
        val updatedCount: Int,
        val skippedCustomCount: Int,
        val sources: List<String>,
        val note: String? = null,
    )

    private data class HttpReply(val code: Int, val body: String?)

    private val client by lazy {
        AgentHttpClient.client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
    }

    private val MILLION = BigDecimal("1000000")

    fun supportsBalanceQuery(provider: ProviderSetting, context: Context? = null): Boolean {
        if (!provider.isEnabled || provider.authMode != ProviderAuthModes.API_KEY) {
            return false
        }
        val customCfg = context?.let { CustomBalanceConfigStore.get(it, provider.id) }
        if (customCfg != null && CustomBalanceConfigStore.isAllowedUrl(customCfg.url, provider.allowInsecureHttp)) {
            return customCfg.token.isNotBlank() || provider.apiKey.isNotBlank()
        }
        if (provider.apiKey.isBlank()) return false
        val trimmed = provider.baseUrl.trim()
        val url = trimmed.toHttpUrlOrNull() ?: return false
        val schemeOk = url.isHttps || (provider.allowInsecureHttp && ProviderEndpoint.isLocalOrPrivate(trimmed))
        if (!schemeOk) return false
        val host = url.host.lowercase()
        return isKnownBalanceHost(host) || RelayAccountInfo.supports(provider)
    }

    private fun isKnownBalanceHost(host: String): Boolean =
        host.contains("openrouter.ai") ||
            host.contains("deepseek.com") ||
            host.contains("moonshot.cn") ||
            host.contains("moonshot.ai") ||
            host.contains("siliconflow.cn") ||
            host.contains("siliconflow.com") ||
            host.contains("stepfun.com") ||
            host.contains("stepfun.ai") ||
            host.contains("xiaomimimo.com") ||
            host.contains("ai-gateway.vercel.sh") ||
            host.contains("bigmodel.cn") ||
            host.contains("api.z.ai") ||
            host.contains("aihubmix.com")

    suspend fun queryBalance(provider: ProviderSetting, context: Context? = null): BalanceSnapshot = withContext(Dispatchers.IO) {
        if (!provider.isEnabled) {
            return@withContext BalanceSnapshot(
                providerId = provider.id,
                providerName = provider.name,
                source = "未查询",
                primaryBalance = null,
                secondaryMetric = null,
                fields = emptyList(),
                note = "服务商已停用",
            )
        }
        val customCfg = context?.let { CustomBalanceConfigStore.get(it, provider.id) }
        if (customCfg != null && customCfg.isConfigured) {
            return@withContext queryCustomBalance(provider, customCfg)
        }
        val trimmed = provider.baseUrl.trim()
        val url = trimmed.toHttpUrlOrNull()
        val schemeOk = url != null && (url.isHttps || (provider.allowInsecureHttp && ProviderEndpoint.isLocalOrPrivate(trimmed)))
        if (provider.apiKey.isBlank() || url == null || !schemeOk) {
            return@withContext BalanceSnapshot(
                providerId = provider.id,
                providerName = provider.name,
                source = "未查询",
                primaryBalance = null,
                secondaryMetric = null,
                fields = emptyList(),
                note = "需要已启用提供商、有效地址与 API Key",
            )
        }
        val host = url.host.lowercase()
        when {
            host.contains("openrouter.ai") -> queryOpenRouterBalance(provider, url)
            host.contains("deepseek.com") -> queryDeepSeekBalance(provider, url)
            host.contains("moonshot.cn") || host.contains("moonshot.ai") -> queryMoonshotBalance(provider, url, host)
            host.contains("siliconflow.cn") || host.contains("siliconflow.com") -> querySiliconFlowBalance(provider, url, host)
            host.contains("stepfun.com") || host.contains("stepfun.ai") -> queryStepFunBalance(provider, url, host)
            host.contains("xiaomimimo.com") -> queryMiMoBalance(provider, url)
            host.contains("ai-gateway.vercel.sh") -> queryVercelGatewayBalance(provider, url)
            host.contains("bigmodel.cn") || host.contains("api.z.ai") -> queryZhipuBalance(provider, url, host)
            RelayAccountInfo.supports(provider) -> queryRelayBalance(provider)
            else -> BalanceSnapshot(
                providerId = provider.id,
                providerName = provider.name,
                source = "不支持余额接口",
                primaryBalance = null,
                secondaryMetric = null,
                fields = emptyList(),
                note = "可在服务商配置中填写自定义余额接口与 JSONPath",
            )
        }
    }

    suspend fun syncPricesForProviders(
        context: Context,
        providers: List<ProviderSetting>,
    ): PriceSyncSummary = withContext(Dispatchers.IO) {
        var updated = 0
        var skippedCustom = 0
        val sources = linkedSetOf<String>()
        val today = LocalDate.now().toString()
        val dao = AgentMetricsDatabase.get(context).dao()

        fun canOverwrite(providerId: String, modelId: String): Boolean {
            if (CustomPriceScheduleStore.get(context, providerId, modelId) != null) {
                skippedCustom++
                return false
            }
            val current = dao.price(providerId, modelId)?.price ?: return true
            val autoOwned = current.revision.startsWith("official:") ||
                current.revision.startsWith("upstream:") ||
                current.revision.startsWith("models.dev:")
            if (!autoOwned) skippedCustom++
            return autoOwned
        }

        for (provider in providers) {
            if (!provider.isEnabled) continue
            val url = provider.baseUrl.trim().toHttpUrlOrNull()
            val host = url?.host?.lowercase().orEmpty()
            var providerHandledUpstream = false

            if (url != null && url.isHttps && host.contains("openrouter.ai")) {
                val synced = syncOpenRouterPrices(context, provider, url, today, ::canOverwrite)
                if (synced > 0) {
                    updated += synced
                    sources += "OpenRouter 实时接口"
                    providerHandledUpstream = true
                }
            } else if (url != null && url.isHttps && provider.apiKey.isNotBlank() && RelayAccountInfo.supports(provider)) {
                val synced = syncNewApiPrices(context, provider, url, today, ::canOverwrite)
                if (synced > 0) {
                    updated += synced
                    sources += "${provider.name} 站方价目"
                    providerHandledUpstream = true
                }
            }

            // Fill remaining unpriced models from local/bundled models.dev catalog for EVERY provider.
            for (model in provider.models) {
                if (!model.isEnabled) continue
                val keyModelId = model.modelId.ifBlank { model.id }
                if (providerHandledUpstream && dao.price(provider.id, keyModelId) != null) continue
                if (!canOverwrite(provider.id, keyModelId)) continue
                val ref = CommunityCatalogRepository.referencePrice(context, keyModelId) ?: continue
                AgentTokenPriceStore(context).save(provider.id, keyModelId, ref)
                updated++
                sources += "models.dev 公开参考价"
            }
        }
        PriceSyncSummary(
            updatedCount = updated,
            skippedCustomCount = skippedCustom,
            sources = sources.toList(),
            note = if (updated == 0 && skippedCustom == 0) "未发现可同步的新价格，可点击「复制管家查价指令」" else null,
        )
    }

    private suspend fun queryOpenRouterBalance(provider: ProviderSetting, base: HttpUrl): BalanceSnapshot {
        // Prefer /api/v1/credits for account-wide remaining credit balance, then fall back to /api/v1/auth/key.
        val creditsUrl = base.newBuilder().encodedPath("/api/v1/credits").query(null).fragment(null).build()
        val creditsReply = httpGet(creditsUrl, provider.apiKey)
        if (creditsReply.code in 200..299 && !creditsReply.body.isNullOrBlank()) {
            parseOpenRouterCredits(provider.id, provider.name, creditsReply.body)?.let { return it }
        }
        val target = base.newBuilder().encodedPath("/api/v1/auth/key").query(null).fragment(null).build()
        val reply = httpGet(target, provider.apiKey)
        val root = reply.body?.let { runCatching { JSONObject(it) }.getOrNull() }
        val data = root?.optJSONObject("data")
        if (reply.code !in 200..299 || data == null) {
            return BalanceSnapshot(
                providerId = provider.id,
                providerName = provider.name,
                source = "OpenRouter",
                primaryBalance = null,
                secondaryMetric = null,
                fields = emptyList(),
                note = when (reply.code) {
                    401, 403 -> "OpenRouter 拒绝查询当前 Key（HTTP ${reply.code}）"
                    0 -> "网络不可达或请求超时"
                    else -> "OpenRouter 未返回余额数据（HTTP ${reply.code}）"
                },
            )
        }
        return parseOpenRouterKey(provider.id, provider.name, data)
    }

    internal fun parseOpenRouterKey(providerId: String, providerName: String, data: JSONObject): BalanceSnapshot {
        val fields = buildList {
            val remaining = data.optDecimal("limit_remaining")
            val limit = data.optDecimal("limit")
            val usage = data.optDecimal("usage")
            val usageDaily = data.optDecimal("usage_daily")
            val usageMonthly = data.optDecimal("usage_monthly")
            val freeTier = data.optBoolean("is_free_tier", false)
            remaining?.let { add(RelayAccountInfo.Field("Key 剩余", "$$it USD")) }
            limit?.let { add(RelayAccountInfo.Field("Key 限额", "$$it USD")) }
            usage?.let { add(RelayAccountInfo.Field("累计已用", "$$it USD")) }
            usageDaily?.let { add(RelayAccountInfo.Field("今日已用", "$$it USD")) }
            usageMonthly?.let { add(RelayAccountInfo.Field("本月已用", "$$it USD")) }
            if (freeTier) add(RelayAccountInfo.Field("账户等级", "免费层"))
        }
        val secondary = data.optDecimal("usage")?.let { "Key 累计已用 $$it USD" }
            ?: data.optDecimal("usage_monthly")?.let { "Key 本月已用 $$it USD" }
            ?: fields.firstOrNull { it.label != "Key 剩余" }?.let { "${it.label} ${it.value}" }
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = "OpenRouter · Key 用量",
            primaryBalance = null,
            keyQuota = data.optDecimal("limit_remaining")?.let { "$$it USD" },
            secondaryMetric = secondary,
            fields = fields,
            note = "站方未返回账户余额".takeIf { fields.isEmpty() },
        )
    }

    internal fun parseOpenRouterCredits(providerId: String, providerName: String, body: String): BalanceSnapshot? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: root
        val total = data.optDecimal("total_credits") ?: return null
        val used = data.optDecimal("total_usage") ?: return null
        // Validate both operands before subtracting, then round the result once.
        val remainingRaw = data.get("total_credits").toString().trim().toBigDecimal()
            .subtract(data.get("total_usage").toString().trim().toBigDecimal())
        val remaining = RelayAccountInfo.formatBalanceMaxTwoDecimals(remainingRaw.toString()) ?: return null
        val fields = buildList {
            add(RelayAccountInfo.Field("账户剩余（计算值）", "$$remaining USD"))
            add(RelayAccountInfo.Field("累计充值", "$$total USD"))
            add(RelayAccountInfo.Field("累计已用", "$$used USD"))
        }
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = "OpenRouter · 总额度减已用",
            primaryBalance = "$$remaining USD",
            balanceCalculated = true,
            secondaryMetric = "已用 $$used / 总计 $$total",
            fields = fields,
        )
    }

    private suspend fun queryMoonshotBalance(provider: ProviderSetting, base: HttpUrl, host: String): BalanceSnapshot {
        val target = base.newBuilder().encodedPath("/v1/users/me/balance").query(null).fragment(null).build()
        val reply = httpGet(target, provider.apiKey)
        val currency = if (host.endsWith(".ai")) "USD" else "CNY"
        if (reply.code in 200..299 && !reply.body.isNullOrBlank()) {
            parseMoonshotBalance(provider.id, provider.name, reply.body, currency)?.let { return it }
        }
        return errorSnapshot(provider, "Moonshot / Kimi", reply.code)
    }

    internal fun parseMoonshotBalance(
        providerId: String,
        providerName: String,
        body: String,
        currency: String = "CNY",
    ): BalanceSnapshot? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: root
        val available = data.optDecimal("available_balance") ?: return null
        val cash = data.optDecimal("cash_balance")
        val voucher = data.optDecimal("voucher_balance")
        val symbol = if (currency == "USD") "$" else "¥"
        val fields = buildList {
            add(RelayAccountInfo.Field("可用余额", "$symbol$available $currency"))
            cash?.let { add(RelayAccountInfo.Field("现金余额", "$symbol$it $currency")) }
            voucher?.let { add(RelayAccountInfo.Field("代金券余额", "$symbol$it $currency")) }
        }
        val secondary = listOfNotNull(
            cash?.let { "现金 $symbol$it" },
            voucher?.takeIf { it != "0" }?.let { "代金券 $symbol$it" },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = "Moonshot · 官方余额",
            primaryBalance = "$symbol$available $currency",
            secondaryMetric = secondary,
            fields = fields,
        )
    }

    private suspend fun querySiliconFlowBalance(provider: ProviderSetting, base: HttpUrl, host: String): BalanceSnapshot {
        val target = base.newBuilder().encodedPath("/v1/user/info").query(null).fragment(null).build()
        val reply = httpGet(target, provider.apiKey)
        val currency = if (host.endsWith(".com")) "USD" else "CNY"
        if (reply.code in 200..299 && !reply.body.isNullOrBlank()) {
            parseSiliconFlowBalance(provider.id, provider.name, reply.body, currency)?.let { return it }
        }
        return errorSnapshot(provider, "SiliconFlow", reply.code)
    }

    internal fun parseSiliconFlowBalance(
        providerId: String,
        providerName: String,
        body: String,
        currency: String = "CNY",
    ): BalanceSnapshot? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: root
        val total = data.optDecimal("totalBalance")
            ?: data.optDecimal("total_balance")
            ?: data.optDecimal("balance")
            ?: return null
        val charge = data.optDecimal("chargeBalance") ?: data.optDecimal("charge_balance")
        val gift = data.optDecimal("balance")?.takeIf { it != total }
        val symbol = if (currency == "USD") "$" else "¥"
        val fields = buildList {
            add(RelayAccountInfo.Field("总余额", "$symbol$total $currency"))
            charge?.let { add(RelayAccountInfo.Field("充值余额", "$symbol$it $currency")) }
            gift?.let { add(RelayAccountInfo.Field("赠送余额", "$symbol$it $currency")) }
        }
        val secondary = listOfNotNull(
            charge?.let { "充值 $symbol$it" },
            gift?.let { "赠送 $symbol$it" },
        ).joinToString(" · ").takeIf { it.isNotBlank() }
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = "硅基流动 · 官方余额",
            primaryBalance = "$symbol$total $currency",
            secondaryMetric = secondary,
            fields = fields,
        )
    }

    private suspend fun queryStepFunBalance(provider: ProviderSetting, base: HttpUrl, host: String): BalanceSnapshot {
        val currency = if (host.endsWith(".ai")) "USD" else "CNY"
        val symbol = if (currency == "USD") "$" else "¥"
        val paths = listOf("/v1/billing/balance", "/v1/accounts")
        var lastCode = 0
        for (path in paths) {
            val target = base.newBuilder().encodedPath(path).query(null).fragment(null).build()
            val reply = httpGet(target, provider.apiKey)
            lastCode = reply.code
            if (reply.code in 200..299 && !reply.body.isNullOrBlank()) {
                parseGenericBalance(provider.id, provider.name, reply.body, "阶跃星辰 · 官方余额", symbol, currency)?.let { return it }
            }
        }
        return errorSnapshot(provider, "阶跃星辰", lastCode)
    }

    private suspend fun queryMiMoBalance(provider: ProviderSetting, base: HttpUrl): BalanceSnapshot {
        val paths = listOf("/v1/platform/balance", "/v1/user/balance")
        var lastCode = 0
        for (path in paths) {
            val target = base.newBuilder().encodedPath(path).query(null).fragment(null).build()
            val reply = httpGet(target, provider.apiKey)
            lastCode = reply.code
            if (reply.code in 200..299 && !reply.body.isNullOrBlank()) {
                parseGenericBalance(provider.id, provider.name, reply.body, "小米 MiMo · 官方余额", "¥", "CNY")?.let { return it }
            }
        }
        return errorSnapshot(provider, "小米 MiMo", lastCode)
    }

    private suspend fun queryVercelGatewayBalance(provider: ProviderSetting, base: HttpUrl): BalanceSnapshot {
        val target = base.newBuilder().encodedPath("/v1/credits").query(null).fragment(null).build()
        val reply = httpGet(target, provider.apiKey)
        if (reply.code in 200..299 && !reply.body.isNullOrBlank()) {
            parseVercelCredits(provider.id, provider.name, reply.body)?.let { return it }
        }
        return errorSnapshot(provider, "Vercel AI Gateway", reply.code)
    }

    internal fun parseVercelCredits(providerId: String, providerName: String, body: String): BalanceSnapshot? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: root
        val balance = data.optDecimal("balance") ?: data.optDecimal("remaining") ?: return null
        val used = data.optDecimal("total_used") ?: data.optDecimal("used")
        val fields = buildList {
            add(RelayAccountInfo.Field("剩余额度", "$$balance USD"))
            used?.let { add(RelayAccountInfo.Field("累计已用", "$$it USD")) }
        }
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = "Vercel AI Gateway",
            primaryBalance = "$$balance USD",
            secondaryMetric = used?.let { "已用 $$it USD" },
            fields = fields,
        )
    }

    private suspend fun queryZhipuBalance(provider: ProviderSetting, base: HttpUrl, host: String): BalanceSnapshot {
        val currency = if (host.contains("z.ai")) "USD" else "CNY"
        val symbol = if (currency == "USD") "$" else "¥"
        val paths = listOf("/api/monitor/usage/quota/limit", "/api/paas/v4/billing/balance")
        var lastCode = 0
        for (path in paths) {
            val target = base.newBuilder().encodedPath(path).query(null).fragment(null).build()
            val reply = httpGet(target, provider.apiKey)
            lastCode = reply.code
            if (reply.code in 200..299 && !reply.body.isNullOrBlank()) {
                parseGenericBalance(provider.id, provider.name, reply.body, "智谱 · 额度查询", symbol, currency)?.let { return it }
            }
        }
        return errorSnapshot(provider, "智谱 / Z.ai", lastCode)
    }

    private suspend fun queryCustomBalance(provider: ProviderSetting, config: CustomBalanceConfig): BalanceSnapshot {
        if (!CustomBalanceConfigStore.isAllowedUrl(config.url, provider.allowInsecureHttp)) {
            return BalanceSnapshot(
                providerId = provider.id,
                providerName = provider.name,
                source = "自定义余额接口",
                primaryBalance = null,
                secondaryMetric = null,
                fields = emptyList(),
                note = "自定义余额 URL 需为 HTTPS（或已允许局域网 HTTP）",
            )
        }
        val target = config.url.trim().toHttpUrlOrNull() ?: return errorSnapshot(provider, "自定义余额接口", 0)
        val bearer = config.token.ifBlank { provider.apiKey }
        val reply = httpGet(target, bearer)
        if (reply.code !in 200..299 || reply.body.isNullOrBlank()) {
            return errorSnapshot(provider, "自定义余额接口", reply.code)
        }
        return parseCustomBalance(provider.id, provider.name, reply.body, config)
            ?: BalanceSnapshot(
                providerId = provider.id,
                providerName = provider.name,
                source = "自定义余额接口",
                primaryBalance = null,
                secondaryMetric = null,
                fields = emptyList(),
                note = "未按路径 ${config.jsonPath} 提取到数值",
            )
    }

    internal fun parseCustomBalance(
        providerId: String,
        providerName: String,
        body: String,
        config: CustomBalanceConfig,
    ): BalanceSnapshot? {
        val root: Any = runCatching {
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) org.json.JSONArray(trimmed) else JSONObject(trimmed)
        }.getOrNull() ?: return null
        val extracted = CustomBalanceConfigStore.extractJsonPath(root, config.jsonPath) ?: return null
        val formattedNumber = RelayAccountInfo.formatBalanceMaxTwoDecimals(extracted) ?: return null
        val primary = if (config.unit.isNotBlank()) "$formattedNumber ${config.unit}" else formattedNumber
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = "自定义余额接口",
            primaryBalance = primary,
            secondaryMetric = config.jsonPath,
            fields = listOf(RelayAccountInfo.Field("余额", primary)),
        )
    }

    internal fun parseGenericBalance(
        providerId: String,
        providerName: String,
        body: String,
        source: String,
        symbol: String,
        currency: String,
    ): BalanceSnapshot? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = root.optJSONObject("data") ?: root
        val money = data.optDecimal("available_balance")
            ?: data.optDecimal("total_balance")
            ?: data.optDecimal("balance")
        val raw = money ?: data.optDecimal("remaining") ?: data.optDecimal("remain_quota") ?: return null
        val unit = data.optString("currency").trim().uppercase().takeIf { it.matches(Regex("[A-Z]{3}")) }
        val formatted = when {
            unit == "USD" -> "$$raw USD"
            unit == "CNY" -> "¥$raw CNY"
            unit != null -> "$raw $unit"
            money != null -> "$symbol$raw $currency"
            else -> "$raw 额度单位"
        }
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = source,
            primaryBalance = formatted,
            secondaryMetric = null,
            fields = listOf(RelayAccountInfo.Field(if (money == null) "剩余额度" else "余额", formatted)),
        )
    }

    private fun errorSnapshot(provider: ProviderSetting, source: String, code: Int): BalanceSnapshot =
        BalanceSnapshot(
            providerId = provider.id,
            providerName = provider.name,
            source = source,
            primaryBalance = null,
            secondaryMetric = null,
            fields = emptyList(),
            note = when (code) {
                401, 403 -> "$source 拒绝当前 Key 查询余额（HTTP $code）"
                404 -> "$source 未开放该余额接口（HTTP 404）"
                0 -> "网络不可达或请求超时"
                else -> "$source 余额查询失败（HTTP $code）"
            },
        )

    private suspend fun queryDeepSeekBalance(provider: ProviderSetting, base: HttpUrl): BalanceSnapshot {
        val target = base.newBuilder().encodedPath("/user/balance").query(null).fragment(null).build()
        val reply = httpGet(target, provider.apiKey)
        if (reply.code in 200..299 && !reply.body.isNullOrBlank()) {
            parseDeepSeekBalance(provider.id, provider.name, reply.body)?.let { return it }
        }
        return errorSnapshot(provider, "DeepSeek", reply.code)
    }

    internal fun parseDeepSeekBalance(providerId: String, providerName: String, body: String): BalanceSnapshot? {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val infos = root.optJSONArray("balance_infos") ?: return null
        val fields = mutableListOf<RelayAccountInfo.Field>()
        var primary: String? = null
        var secondary: String? = null
        for (i in 0 until infos.length()) {
            val item = infos.optJSONObject(i) ?: continue
            val currency = item.optString("currency").trim().uppercase().takeIf { it in setOf("CNY", "USD") } ?: continue
            val total = RelayAccountInfo.formatBalanceMaxTwoDecimals(item.optString("total_balance")).orEmpty()
            val granted = RelayAccountInfo.formatBalanceMaxTwoDecimals(item.optString("granted_balance")).orEmpty()
            val toppedUp = RelayAccountInfo.formatBalanceMaxTwoDecimals(item.optString("topped_up_balance")).orEmpty()
            if (total.isNotEmpty()) {
                val formatted = "$total $currency"
                if (primary == null) {
                    primary = formatted
                    secondary = listOfNotNull(
                        toppedUp.takeIf { it.isNotEmpty() }?.let { "充值 $it $currency" },
                        granted.takeIf { it.isNotEmpty() }?.let { "赠送 $it $currency" },
                    ).joinToString(" · ").ifBlank { null }
                }
                fields += RelayAccountInfo.Field("总余额 ($currency)", formatted)
            }
            if (toppedUp.isNotEmpty()) {
                fields += RelayAccountInfo.Field("充值余额 ($currency)", "$toppedUp $currency")
            }
            if (granted.isNotEmpty()) {
                fields += RelayAccountInfo.Field("赠送余额 ($currency)", "$granted $currency")
            }
        }
        if (primary == null) return null
        val available = root.optBoolean("is_available", true)
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = "DeepSeek · 官方余额",
            primaryBalance = primary,
            secondaryMetric = secondary,
            fields = fields,
            note = if (!available) "账户当前余额不足或暂不可用" else null,
        )
    }

    private suspend fun queryRelayBalance(provider: ProviderSetting): BalanceSnapshot =
        parseRelayBalance(provider.id, provider.name, RelayAccountInfo.query(provider))

    internal fun parseRelayBalance(providerId: String, providerName: String, result: RelayAccountInfo.Result): BalanceSnapshot {
        val primary = result.balances.firstOrNull { it.label in setOf("钱包余额", "账户剩余", "站方剩余") }?.value
        val keyQuota = result.balances.firstOrNull { it.label == "Key 剩余" || it.label == "Key 额度" }?.value
        val charge = result.usage.firstOrNull { it.label == RelayAccountInfo.ACTUAL_COST_LABEL }?.value
        val secondary = charge?.let { "Key 累计实扣 $it" }
            ?: keyQuota?.takeIf { primary != null }?.let { "Key 剩余 $it" }
            ?: result.usage.firstOrNull()?.let { "${it.label} ${it.value}" }
            ?: result.balances.firstOrNull { it.label == "总额度" }?.let { "${it.label} ${it.value}" }
        return BalanceSnapshot(
            providerId = providerId,
            providerName = providerName,
            source = result.source,
            primaryBalance = primary,
            keyQuota = keyQuota,
            actualKeyCharge = charge,
            balanceCalculated = primary != null && result.source == "One API / 中转站",
            secondaryMetric = secondary,
            fields = result.balances + result.usage,
            note = result.note,
        )
    }

    private suspend fun syncOpenRouterPrices(
        context: Context,
        provider: ProviderSetting,
        base: HttpUrl,
        today: String,
        canOverwrite: (String, String) -> Boolean,
    ): Int {
        val target = base.newBuilder().encodedPath("/api/v1/models").query(null).fragment(null).build()
        val reply = httpGet(target, provider.apiKey.takeIf(String::isNotBlank))
        val data = reply.body?.let { runCatching { JSONObject(it).optJSONArray("data") }.getOrNull() } ?: return 0
        val configuredIds = provider.models.map { it.modelId.ifBlank { it.id } }.toSet()
        if (configuredIds.isEmpty()) return 0
        val remoteById = hashMapOf<String, JSONObject>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val id = item.optString("id").trim()
            if (id.isNotEmpty() && id in configuredIds) remoteById[id] = item
        }
        var saved = 0
        for ((modelId, item) in remoteById) {
            if (!canOverwrite(provider.id, modelId)) continue
            val pricing = item.optJSONObject("pricing") ?: continue
            val input = perTokenToPerMillion(pricing.optString("prompt")) ?: continue
            val output = perTokenToPerMillion(pricing.optString("completion")) ?: continue
            val cacheRead = perTokenToPerMillion(pricing.optString("input_cache_read")).orEmpty()
            val cacheWrite = perTokenToPerMillion(pricing.optString("input_cache_write")).orEmpty()
            val price = runCatching {
                AgentTokenPrice.create(
                    currency = "USD",
                    input = input,
                    output = output,
                    cacheRead = cacheRead,
                    cacheWrite = cacheWrite,
                    revision = "upstream:openrouter:$today",
                )
            }.getOrNull() ?: continue
            AgentTokenPriceStore(context).save(provider.id, modelId, price)
            saved++
        }
        return saved
    }

    private suspend fun syncNewApiPrices(
        context: Context,
        provider: ProviderSetting,
        base: HttpUrl,
        today: String,
        canOverwrite: (String, String) -> Boolean,
    ): Int {
        val rootPath = base.encodedPath.trimEnd('/')
            .removeSuffix("/chat/completions")
            .removeSuffix("/responses")
            .removeSuffix("/models")
            .removeSuffix("/v1")
        val target = base.newBuilder().encodedPath("$rootPath/api/pricing").query(null).fragment(null).build()
        val reply = httpGet(target, provider.apiKey)
        val data = reply.body?.let { runCatching { JSONObject(it).optJSONArray("data") }.getOrNull() } ?: return 0
        val configuredIds = provider.models.map { it.modelId.ifBlank { it.id } }.toSet()
        if (configuredIds.isEmpty()) return 0
        var saved = 0
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val modelName = item.optString("model_name").trim()
            if (modelName !in configuredIds) continue
            if (!canOverwrite(provider.id, modelName)) continue
            val quotaType = item.optInt("quota_type", 0)
            if (quotaType != 0) continue // 0 = pay-per-token; skip flat-per-call models
            val modelRatio = item.optDouble("model_ratio", -1.0)
            val completionRatio = item.optDouble("completion_ratio", 1.0).takeIf { it.isFinite() && it >= 0.0 } ?: 1.0
            if (!modelRatio.isFinite() || modelRatio < 0.0) continue
            // New API convention: model_ratio 1.0 == $2.00 / 1M input tokens.
            val inputUsd = BigDecimal.valueOf(modelRatio).multiply(BigDecimal("2")).stripTrailingZeros().toPlainString()
            val outputUsd = BigDecimal.valueOf(modelRatio).multiply(BigDecimal("2"))
                .multiply(BigDecimal.valueOf(completionRatio)).stripTrailingZeros().toPlainString()
            val price = runCatching {
                AgentTokenPrice.create(
                    currency = "USD",
                    input = inputUsd,
                    output = outputUsd,
                    revision = "upstream:newapi:$today",
                )
            }.getOrNull() ?: continue
            AgentTokenPriceStore(context).save(provider.id, modelName, price)
            saved++
        }
        return saved
    }

    private fun perTokenToPerMillion(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val value = trimmed.toBigDecimalOrNull() ?: return null
        if (value.signum() < 0) return null
        val perMillion = value.multiply(MILLION).stripTrailingZeros()
        return if (perMillion.signum() == 0) "0" else perMillion.toPlainString()
    }

    private fun JSONObject.optDecimal(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val raw = opt(key) ?: return null
        return RelayAccountInfo.formatBalanceMaxTwoDecimals(raw.toString())
    }

    private suspend fun httpGet(url: HttpUrl, bearerToken: String?): HttpReply =
        suspendCancellableCoroutine { cont ->
            val builder = Request.Builder().url(url).header("Accept", "application/json").get()
            if (!bearerToken.isNullOrBlank()) {
                builder.header("Authorization", "Bearer $bearerToken")
            }
            val call = client.newCall(builder.build())
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resume(HttpReply(0, null))
                }

                override fun onResponse(call: Call, response: Response) {
                    val reply = response.use { res ->
                        val body = if (res.isSuccessful) {
                            runCatching {
                                val src = res.body.source()
                                require(!src.request(2 * 1024 * 1024L + 1))
                                src.readUtf8()
                            }.getOrNull()
                        } else null
                        HttpReply(res.code, body)
                    }
                    cont.resume(reply)
                }
            })
        }
}
