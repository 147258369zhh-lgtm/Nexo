package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.RunMetricsPrices
import io.github.zhh_lgtm.nexo.metrics.MetricPrice
import kotlinx.coroutines.flow.map
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal class AgentTokenPriceStore(private val context: Context) : RunMetricsPrices {
    override fun observe() = flow {
        ensureOfficialSeeds(context)
        emitAll(AgentMetricsDatabase.get(context).dao().pricesFlow().map { rows ->
            rows.map { MetricPrice(it.providerId, it.modelId, it.price) }
        })
    }.flowOn(Dispatchers.IO)

    /** Called on the execution worker / IO dispatcher before the model attempt, never on Main. */
    override fun resolve(providerId: String, modelId: String): AgentTokenPrice? {
        ensureOfficialSeeds(context)
        CustomPriceScheduleStore.resolveNow(context, providerId, modelId)?.let { return it }
        val stored = AgentMetricsDatabase.get(context).dao().price(providerId, modelId)?.price
        if (stored != null && !stored.revision.startsWith("official:")) return stored
        if (isTombstoned(context, providerId, modelId)) return null
        return AgentDeepSeekPriceSchedule.currentPrice(context, providerId, modelId) ?: stored ?: run {
            val repository = io.github.mangi.nexo.data.repository.ProviderRepository
            val wireId = if (repository.isInitialized()) {
                val provider = repository.providerByIdSync(providerId)
                provider?.models?.firstOrNull { it.id == modelId || it.modelId == modelId }?.modelId ?: modelId
            } else {
                modelId
            }
            io.github.mangi.nexo.data.repository.CommunityCatalogRepository.referencePrice(context, wireId)
        }
    }

    override suspend fun save(providerId: String, modelId: String, price: AgentTokenPrice) = withContext(Dispatchers.IO) {
        require(providerId.isNotBlank() && providerId.length <= 128 && modelId.isNotBlank() && modelId.length <= 128)
        tombstones(context).edit().remove(tombstoneKey(providerId, modelId)).commit()
        AgentMetricsDatabase.get(context).dao().putPrice(AgentTokenPriceEntity(providerId, modelId, price))
    }

    override suspend fun remove(providerId: String, modelId: String) = withContext(Dispatchers.IO) {
        check(tombstones(context).edit().putBoolean(tombstoneKey(providerId, modelId), true).commit()) {
            "PRICE_TOMBSTONE_UNAVAILABLE"
        }
        CustomPriceScheduleStore.remove(context, providerId, modelId)
        AgentMetricsDatabase.get(context).dao().deletePrice(providerId, modelId)
    }

    companion object {
        private const val TOMBSTONE_PREFERENCES = "official_token_price_tombstones"
        private val seeded = AtomicBoolean(false)

        @Synchronized private fun ensureOfficialSeeds(context: Context) {
            if (!seeded.compareAndSet(false, true)) return
            try {
                val dao = AgentMetricsDatabase.get(context).dao()
                val removed = tombstones(context)
                AgentOfficialPriceCatalog.entries.forEach { entry ->
                    if (removed.getBoolean(tombstoneKey(entry.providerId, entry.modelId), false)) return@forEach
                    val existing = dao.price(entry.providerId, entry.modelId)?.price
                    val official = AgentOfficialPriceCatalog.asTokenPrice(entry)
                    if (existing == null || existing.revision.startsWith("official:") && existing != official) {
                        dao.putPrice(AgentTokenPriceEntity(entry.providerId, entry.modelId, official))
                    }
                }
            } catch (failure: Throwable) {
                seeded.set(false)
                throw failure
            }
        }

        internal suspend fun applyOfficialPrices(context: Context, entries: List<OfficialTokenPrice>) = withContext(Dispatchers.IO) {
            val dao = AgentMetricsDatabase.get(context).dao()
            val removed = tombstones(context)
            entries.forEach { entry ->
                if (removed.getBoolean(tombstoneKey(entry.providerId, entry.modelId), false)) return@forEach
                val existing = dao.price(entry.providerId, entry.modelId)?.price
                if (existing == null || existing.revision.startsWith("official:")) {
                    dao.putPrice(AgentTokenPriceEntity(
                        entry.providerId,
                        entry.modelId,
                        AgentOfficialPriceCatalog.asTokenPrice(entry),
                    ))
                }
            }
        }

        internal fun resetForTests() {
            seeded.set(false)
        }

        private fun tombstones(context: Context) = context.applicationContext
            .getSharedPreferences(TOMBSTONE_PREFERENCES, Context.MODE_PRIVATE)

        private fun tombstoneKey(providerId: String, modelId: String): String =
            providerId.replace("\u0000", "_") + "\u0000" + modelId.replace("\u0000", "_")

        private fun isTombstoned(context: Context, providerId: String, modelId: String): Boolean =
            tombstones(context).getBoolean(tombstoneKey(providerId, modelId), false)
    }
}
