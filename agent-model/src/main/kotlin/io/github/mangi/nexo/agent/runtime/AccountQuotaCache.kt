package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.runtime.AccountQuotaProjection.summarizeMagpieCards
import io.github.mangi.nexo.agent.runtime.AccountQuotaProjection.toQuotaSnapshot
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.github.mangi.nexo.agent.model.MagpieQuotaCard
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.usesMagpieGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Single process-wide reactive cache for provider balances and Magpie account quotas.
 * Respects a 120s TTL by default so opening Model Picker / Provider List never blocks on network.
 */
abstract class AccountQuotaCache {
    protected abstract suspend fun fetchGatewayQuotas(force: Boolean): List<MagpieQuotaCard>

    private val gatewayLock = Mutex()
    private companion object {
        const val DEFAULT_TTL_MS = 120_000L
    }

    private val _providerSnapshots = MutableStateFlow<Map<String, AccountQuotaSnapshot>>(emptyMap())
    val providerSnapshots: StateFlow<Map<String, AccountQuotaSnapshot>> = _providerSnapshots.asStateFlow()

    private val _magpieCards = MutableStateFlow<List<MagpieQuotaCard>>(emptyList())
    val magpieCards: StateFlow<List<MagpieQuotaCard>> = _magpieCards.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private var activeRefreshes = 0

    private fun changeRefreshCount(delta: Int) = synchronized(_isRefreshing) {
        activeRefreshes += delta
        _isRefreshing.value = activeRefreshes > 0
    }

    private var lastMagpieFetchMs: Long = 0L

    fun cachedBadge(providerId: String): String? =
        _providerSnapshots.value[providerId]?.primaryLabel?.takeIf { it.isNotBlank() }

    suspend fun refreshAll(
        context: Context,
        providers: List<ProviderSetting>,
        force: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        changeRefreshCount(1)
        try {
            coroutineScope {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                val hasGateway = providers.any { it.usesMagpieGateway || it.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID }
                if (hasGateway || force) {
                    jobs += async {
                        refreshMagpieInternal(force)
                        Unit
                    }
                }
                providers.filter { UpstreamAccountBillingClient.supportsBalanceQuery(it, context) }
                    .forEach { provider ->
                        val cached = _providerSnapshots.value[provider.id]
                        if (!force && cached != null && (now - cached.fetchedAtMs) < DEFAULT_TTL_MS) {
                            return@forEach
                        }
                        jobs += async {
                            try {
                                val snap = UpstreamAccountBillingClient.queryBalance(provider, context)
                                _providerSnapshots.update { current ->
                                    current + (provider.id to snap.toQuotaSnapshot())
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                if (failure is RunStopSignal) throw failure
                                currentCoroutineContext().ensureActive()
                                // Keep prior cached value if transient network error occurs.
                            }
                        }
                    }
                jobs.awaitAll()
            }
        } finally {
            changeRefreshCount(-1)
        }
    }

    suspend fun refreshProvider(
        context: Context,
        provider: ProviderSetting,
        force: Boolean = true,
    ): AccountQuotaSnapshot? = withContext(Dispatchers.IO) {
        if (provider.usesMagpieGateway || provider.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID) {
            refreshMagpie(force = force)
            return@withContext _providerSnapshots.value[EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID]
        }
        val now = System.currentTimeMillis()
        val cached = _providerSnapshots.value[provider.id]
        if (!force && cached != null && (now - cached.fetchedAtMs) < DEFAULT_TTL_MS) {
            return@withContext cached
        }
        val snap = UpstreamAccountBillingClient.queryBalance(provider, context).toQuotaSnapshot()
        _providerSnapshots.update { it + (provider.id to snap) }
        snap
    }

    suspend fun refreshMagpie(force: Boolean = false): List<MagpieQuotaCard> = withContext(Dispatchers.IO) {
        changeRefreshCount(1)
        try {
            refreshMagpieInternal(force)
        } finally {
            changeRefreshCount(-1)
        }
    }

    private suspend fun refreshMagpieInternal(force: Boolean): List<MagpieQuotaCard> = gatewayLock.withLock {
        val now = System.currentTimeMillis()
        if (!force && _magpieCards.value.isNotEmpty() && (now - lastMagpieFetchMs) < DEFAULT_TTL_MS) {
            return@withLock _magpieCards.value
        }
        val cards = try {
            fetchGatewayQuotas(force)
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is RunStopSignal) throw failure
            currentCoroutineContext().ensureActive()
            return@withLock _magpieCards.value
        }
        currentCoroutineContext().ensureActive()
        lastMagpieFetchMs = now
        _magpieCards.value = cards
        val summary = summarizeMagpieCards(cards, now)
        _providerSnapshots.update { current ->
            if (summary != null) current + (EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID to summary)
            else current - EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID
        }
        cards
    }
}
