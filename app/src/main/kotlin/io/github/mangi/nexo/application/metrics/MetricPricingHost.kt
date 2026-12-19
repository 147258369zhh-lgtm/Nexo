package io.github.mangi.nexo.application.metrics

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AgentDeepSeekPriceSchedule
import io.github.mangi.nexo.agent.runtime.AgentOfficialPriceCatalog
import io.github.mangi.nexo.agent.runtime.AgentOfficialPriceRefresh
import io.github.mangi.nexo.agent.runtime.CustomPriceScheduleStore
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.mangi.nexo.agent.runtime.UpstreamPriceSync
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.zhh_lgtm.nexo.metrics.PriceModel
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import io.github.zhh_lgtm.nexo.metrics.CustomModelPriceRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal class MetricPricingHost(private val context: Context) {
    class Directory(
        val models: List<PriceModel>,
        val sync: (suspend () -> UpstreamPriceSync.PriceSyncSummary)?,
    )

    class Entry(val model: PriceModel?, val price: AgentTokenPrice?, val rule: CustomModelPriceRule?)

    private val priceStore = AgentTokenPriceStore(context.applicationContext)
    val prices: io.github.zhh_lgtm.nexo.metrics.RunMetricsPrices = priceStore
    val automatic get() = AgentOfficialPriceRefresh.enabled(context)
    val status get() = AgentOfficialPriceRefresh.status(context)

    suspend fun setAutomatic(enabled: Boolean) = withContext(Dispatchers.IO) {
        AgentOfficialPriceRefresh.setEnabled(context, enabled)
    }

    fun directory() = ProviderRepository.providersFlow().map { providers ->
        val models = providers.flatMap { provider ->
            provider.models.map { model ->
                PriceModel(provider.id, model.modelId, model.displayName.ifBlank { model.modelId }, provider.name)
            }
        }
        Directory(models, if (providers.isEmpty()) null else suspend {
            UpstreamPriceSync(priceStore).syncPricesForProviders(context, providers)
        })
    }

    fun rules() = CustomPriceScheduleStore.listAll(context).associateBy { it.providerId to it.modelId }
    fun verifiedOn(price: AgentTokenPrice) = AgentOfficialPriceCatalog.verifiedOn(price)
    fun scheduledPrice(provider: String, model: String) = AgentDeepSeekPriceSchedule.currentPrice(context, provider, model)

    suspend fun load(providerId: String, modelId: String) = withContext(Dispatchers.IO) {
        val rule = CustomPriceScheduleStore.get(context, providerId, modelId)
        val price = prices.resolve(providerId, modelId)
        val provider = try {
            ProviderRepository.allProviders().firstOrNull { it.id == providerId }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // Keep the stored price editable if the separate provider directory is unavailable.
        }
        val display = provider?.let {
            val name = it.models.firstOrNull { model -> model.modelId == modelId }?.displayName.orEmpty()
            PriceModel(providerId, modelId, name.ifBlank { modelId }, it.name)
        }
        Entry(display, price, rule)
    }

    suspend fun save(provider: String, model: String, price: AgentTokenPrice, rule: CustomModelPriceRule?) =
        withContext(Dispatchers.IO) {
            if (rule != null) CustomPriceScheduleStore.save(context, rule)
            else CustomPriceScheduleStore.remove(context, provider, model)
            prices.save(provider, model, price)
        }
}
