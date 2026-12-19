package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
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

class AgentTokenPriceStore(
    private val context: Context,
    private val resolveWireId: (providerId: String, modelId: String) -> String,
) : RunMetricsPrices, PriceSyncTarget {
    override fun observe() = flow {
        ensureOfficialSeeds(context)
        emitAll(NexoMetricsDatabase.get(context).dao().pricesFlow().map { rows ->
            rows.map { MetricPrice(it.providerId, it.modelId, it.price) }
        })
    }.flowOn(Dispatchers.IO)

    /** Called on the execution worker / IO dispatcher before the model attempt, never on Main. */
    override fun resolve(providerId: String, modelId: String): AgentTokenPrice? {
        ensureOfficialSeeds(context)
        CustomPriceScheduleStore.resolveNow(context, providerId, modelId)?.let { return it }
        val stored = NexoMetricsDatabase.get(context).dao().price(providerId, modelId)?.price
        if (stored != null && !stored.revision.startsWith("official:")) return stored
        if (isTombstoned(context, providerId, modelId)) return null
        return AgentDeepSeekPriceSchedule.currentPrice(context, providerId, modelId) ?: stored ?: run {
            val wireId = resolveWireId(providerId, modelId)
            io.github.mangi.nexo.data.repository.CommunityCatalogRepository.referencePrice(context, wireId)
        }
    }

    override suspend fun save(providerId: String, modelId: String, price: AgentTokenPrice) = withContext(Dispatchers.IO) {
        require(providerId.isNotBlank() && providerId.length <= 128 && modelId.isNotBlank() && modelId.length <= 128)
        synchronized(Companion) {
            NexoMetricsDatabase.get(context).dao().putPrice(AgentTokenPriceEntity(providerId, modelId, price))
            check(tombstones(context).edit().remove(tombstoneKey(providerId, modelId)).commit()) {
                "PRICE_TOMBSTONE_UNAVAILABLE"
            }
        }
    }

    override suspend fun remove(providerId: String, modelId: String) = withContext(Dispatchers.IO) {
        synchronized(Companion) {
            check(tombstones(context).edit().putBoolean(tombstoneKey(providerId, modelId), true).commit()) {
                "PRICE_TOMBSTONE_UNAVAILABLE"
            }
            CustomPriceScheduleStore.remove(context, providerId, modelId)
            NexoMetricsDatabase.get(context).dao().deletePrice(providerId, modelId)
        }
    }

    override fun updatePrice(
        providerId: String,
        modelId: String,
        price: AgentTokenPrice?,
        onlyIfAbsent: Boolean,
    ): PriceSyncTarget.Result = synchronized(Companion) {
        val dao = NexoMetricsDatabase.get(context).dao()
        val current = dao.price(providerId, modelId)?.price
        when {
            onlyIfAbsent && current != null -> PriceSyncTarget.Result.SKIPPED
            isTombstoned(context, providerId, modelId) ||
                CustomPriceScheduleStore.get(context, providerId, modelId) != null ||
                current != null && !current.isAutomatic() -> PriceSyncTarget.Result.PROTECTED
            price == null -> PriceSyncTarget.Result.SKIPPED
            else -> {
                require(providerId.isNotBlank() && providerId.length <= 128 && modelId.isNotBlank() && modelId.length <= 128)
                dao.putPrice(AgentTokenPriceEntity(providerId, modelId, price))
                PriceSyncTarget.Result.UPDATED
            }
        }
    }

    private fun AgentTokenPrice.isAutomatic() = revision.startsWith("official:") ||
        revision.startsWith("upstream:") || revision.startsWith("models.dev:")

    companion object {
        private const val TOMBSTONE_PREFERENCES = "official_token_price_tombstones"
        private val seeded = AtomicBoolean(false)

        @Synchronized private fun ensureOfficialSeeds(context: Context) {
            if (!seeded.compareAndSet(false, true)) return
            try {
                val dao = NexoMetricsDatabase.get(context).dao()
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

        suspend fun applyOfficialPrices(context: Context, entries: List<OfficialTokenPrice>) = withContext(Dispatchers.IO) {
            applyOfficialLocked(context, entries)
        }

        @Synchronized
        private fun applyOfficialLocked(context: Context, entries: List<OfficialTokenPrice>) {
            val dao = NexoMetricsDatabase.get(context).dao()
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

        @androidx.annotation.VisibleForTesting
        fun resetForTests() {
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
