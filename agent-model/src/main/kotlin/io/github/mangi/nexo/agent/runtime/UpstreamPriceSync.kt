package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.repository.CommunityCatalogRepository
import io.github.mangi.nexo.data.repository.RelayAccountInfo
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import java.math.BigDecimal
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** The host checks current ownership and publishes the candidate in the same critical section. */
fun interface PriceSyncTarget {
    enum class Result { UPDATED, PROTECTED, SKIPPED }
    fun updatePrice(providerId: String, modelId: String, price: AgentTokenPrice?, onlyIfAbsent: Boolean): Result
}

class UpstreamPriceSync(private val target: PriceSyncTarget) {
    private val transport = BillingHttp(maxBytes = 2 * 1024 * 1024L, timeoutSeconds = 8)
    private val million = BigDecimal("1000000")

    data class PriceSyncSummary(
        val updatedCount: Int,
        val skippedCustomCount: Int,
        val sources: List<String>,
        val note: String? = null,
    )

    suspend fun syncPricesForProviders(
        context: Context,
        providers: List<ProviderSetting>,
    ): PriceSyncSummary = withContext(Dispatchers.IO) {
        var updated = 0
        var skippedCustom = 0
        val sources = linkedSetOf<String>()
        val today = LocalDate.now().toString()
        suspend fun save(providerId: String, modelId: String, price: AgentTokenPrice?, onlyIfAbsent: Boolean): Boolean {
            currentCoroutineContext().ensureActive()
            return when (target.updatePrice(providerId, modelId, price, onlyIfAbsent)) {
                PriceSyncTarget.Result.UPDATED -> true
                PriceSyncTarget.Result.PROTECTED -> {
                    skippedCustom++
                    false
                }
                PriceSyncTarget.Result.SKIPPED -> false
            }
        }

        for (provider in providers) {
            if (!provider.isEnabled) continue
            val url = provider.baseUrl.trim().toHttpUrlOrNull()
            val host = url?.host?.lowercase().orEmpty()
            var providerHandledUpstream = false

            if (url != null && url.isHttps && host.isBillingDomain("openrouter.ai")) {
                val synced = syncOpenRouterPrices(provider, url, today, ::save)
                if (synced > 0) {
                    updated += synced
                    sources += "OpenRouter 实时接口"
                    providerHandledUpstream = true
                }
            } else if (url != null && url.isHttps && provider.apiKey.isNotBlank() && RelayAccountInfo.supports(provider)) {
                val synced = syncNewApiPrices(provider, url, today, ::save)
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
                val ref = CommunityCatalogRepository.referencePrice(context, keyModelId)
                if (!save(provider.id, keyModelId, ref, providerHandledUpstream)) continue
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

    private suspend fun syncOpenRouterPrices(
        provider: ProviderSetting,
        base: HttpUrl,
        today: String,
        save: suspend (String, String, AgentTokenPrice, Boolean) -> Boolean,
    ): Int {
        val target = base.newBuilder().encodedPath("/api/v1/models").query(null).fragment(null).build()
        val reply = transport.get(target, provider.apiKey.takeIf { provider.authMode == ProviderAuthModes.API_KEY && it.isNotBlank() })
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
            if (save(provider.id, modelId, price, false)) saved++
        }
        return saved
    }

    private suspend fun syncNewApiPrices(
        provider: ProviderSetting,
        base: HttpUrl,
        today: String,
        save: suspend (String, String, AgentTokenPrice, Boolean) -> Boolean,
    ): Int {
        val rootPath = base.encodedPath.trimEnd('/')
            .removeSuffix("/chat/completions")
            .removeSuffix("/responses")
            .removeSuffix("/models")
            .removeSuffix("/v1")
        val target = base.newBuilder().encodedPath("$rootPath/api/pricing").query(null).fragment(null).build()
        val reply = transport.get(target, provider.apiKey)
        val data = reply.body?.let { runCatching { JSONObject(it).optJSONArray("data") }.getOrNull() } ?: return 0
        val configuredIds = provider.models.map { it.modelId.ifBlank { it.id } }.toSet()
        if (configuredIds.isEmpty()) return 0
        var saved = 0
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val modelName = item.optString("model_name").trim()
            if (modelName !in configuredIds) continue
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
            if (save(provider.id, modelName, price, false)) saved++
        }
        return saved
    }

    internal fun perTokenToPerMillion(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 48) return null
        val value = trimmed.toBigDecimalOrNull() ?: return null
        if (value.signum() < 0 || value.scale() !in -24..24 || value > BigDecimal.ONE) return null
        val perMillion = value.multiply(million).stripTrailingZeros()
        return if (perMillion.signum() == 0) "0" else perMillion.toPlainString()
    }
}
