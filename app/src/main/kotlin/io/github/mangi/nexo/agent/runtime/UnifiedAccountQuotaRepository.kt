package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon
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
 * Unified quota / credits / balance model shared across both regular API/relay providers
 * and embedded Magpie multi-account gateway entries.
 */
internal enum class AccountQuotaKind {
    BALANCE,
    POINTS,
    WINDOW_QUOTA,
    UNLIMITED,
    UNSUPPORTED,
}

internal data class AccountQuotaSnapshot(
    val id: String,
    val providerId: String,
    val providerName: String,
    val accountLabel: String? = null,
    val kind: AccountQuotaKind = AccountQuotaKind.BALANCE,
    val primaryLabel: String? = null,
    val secondaryLabel: String? = null,
    val usedPercent: Float? = null,
    val lowWarning: Boolean = false,
    val error: String? = null,
    val fetchedAtMs: Long = System.currentTimeMillis(),
    val source: String = "",
    val magpieCard: MagpieQuotaCard? = null,
) {
    val hasData: Boolean get() = !primaryLabel.isNullOrBlank()
}

/**
 * Single process-wide reactive cache for provider balances and Magpie account quotas.
 * Respects a 120s TTL by default so opening Model Picker / Provider List never blocks on network.
 */
internal object UnifiedAccountQuotaRepository {
    private const val DEFAULT_TTL_MS = 120_000L

    private val _providerSnapshots = MutableStateFlow<Map<String, AccountQuotaSnapshot>>(emptyMap())
    val providerSnapshots: StateFlow<Map<String, AccountQuotaSnapshot>> = _providerSnapshots.asStateFlow()

    private val _magpieCards = MutableStateFlow<List<MagpieQuotaCard>>(emptyList())
    val magpieCards: StateFlow<List<MagpieQuotaCard>> = _magpieCards.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    @Volatile
    private var lastMagpieFetchMs: Long = 0L

    fun cachedBadge(providerId: String): String? =
        _providerSnapshots.value[providerId]?.primaryLabel?.takeIf { it.isNotBlank() }

    suspend fun refreshAll(
        context: Context,
        providers: List<ProviderSetting>,
        force: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        _isRefreshing.value = true
        try {
            coroutineScope {
                val jobs = mutableListOf<kotlinx.coroutines.Deferred<Unit>>()
                val hasGateway = providers.any { it.usesMagpieGateway || it.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID }
                if (hasGateway || force) {
                    jobs += async {
                        runCatching { refreshMagpieInternal(force) }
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
                            } catch (_: Exception) {
                                // Keep prior cached value if transient network error occurs.
                            }
                        }
                    }
                jobs.awaitAll()
            }
        } finally {
            _isRefreshing.value = false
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
        _isRefreshing.value = true
        try {
            refreshMagpieInternal(force)
        } finally {
            _isRefreshing.value = false
        }
    }

    private suspend fun refreshMagpieInternal(force: Boolean): List<MagpieQuotaCard> {
        val now = System.currentTimeMillis()
        if (!force && _magpieCards.value.isNotEmpty() && (now - lastMagpieFetchMs) < DEFAULT_TTL_MS) {
            return _magpieCards.value
        }
        val cards = runCatching { EmbeddedMagpieDaemon.fetchQuotas(refresh = force) }
            .getOrElse { return _magpieCards.value }
        lastMagpieFetchMs = now
        _magpieCards.value = cards
        val summary = summarizeMagpieCards(cards, now)
        _providerSnapshots.update { current ->
            if (summary != null) current + (EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID to summary)
            else current - EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID
        }
        return cards
    }

    internal fun summarizeMagpieCards(cards: List<MagpieQuotaCard>, nowMs: Long = System.currentTimeMillis()): AccountQuotaSnapshot? {
        if (cards.isEmpty()) return null
        val activeWithPrimary = cards.filter { it.primaryLabel.isNotBlank() }
        val warningCount = cards.count { it.lowWarning }
        val primaryText = when {
            activeWithPrimary.size == 1 -> {
                val c = activeWithPrimary.first()
                "${c.name} ${c.primaryLabel}".take(28)
            }
            activeWithPrimary.isNotEmpty() -> {
                val first = activeWithPrimary.first()
                if (warningCount > 0) "${cards.size}账号 · ${warningCount}预警"
                else "${cards.size}账号 · ${first.primaryLabel}".take(28)
            }
            else -> "${cards.size} 个已连账号"
        }
        val secondary = activeWithPrimary.take(3).joinToString(" · ") { c ->
            val label = c.alias.ifBlank { c.name }
            "$label ${c.primaryLabel}"
        }.takeIf { it.isNotBlank() }
        return AccountQuotaSnapshot(
            id = "magpie_gateway_summary",
            providerId = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
            providerName = "账号网关",
            kind = AccountQuotaKind.WINDOW_QUOTA,
            primaryLabel = primaryText,
            secondaryLabel = secondary,
            lowWarning = warningCount > 0,
            fetchedAtMs = nowMs,
            source = "账号网关聚合",
        )
    }

    internal fun MagpieQuotaCard.toAccountQuotaSnapshot(): AccountQuotaSnapshot {
        val firstWin = windows.firstOrNull()
        val usedPct = when {
            firstWin == null -> null
            firstWin.unlimited -> 0f
            firstWin.limit > 0.0 -> ((firstWin.amount / firstWin.limit) * 100.0).toFloat().coerceIn(0f, 100f)
            firstWin.used > 0.0 -> firstWin.used.toFloat().coerceIn(0f, 100f)
            else -> null
        }
        val kind = when {
            firstWin?.unlimited == true -> AccountQuotaKind.UNLIMITED
            primaryLabel.contains("积分") || primaryLabel.contains("点") -> AccountQuotaKind.POINTS
            balance.isNotBlank() -> AccountQuotaKind.BALANCE
            firstWin != null -> AccountQuotaKind.WINDOW_QUOTA
            else -> AccountQuotaKind.UNSUPPORTED
        }
        val label = alias.ifBlank { user.ifBlank { uid } }.takeIf { it.isNotBlank() }
        return AccountQuotaSnapshot(
            id = "magpie:${provider}:${pin.ifBlank { user.ifBlank { uid } }}",
            providerId = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
            providerName = name.ifBlank { provider },
            accountLabel = label,
            kind = kind,
            primaryLabel = primaryLabel.ifBlank { balance.ifBlank { null } },
            secondaryLabel = secondaryLabel.ifBlank { plan.ifBlank { null } },
            usedPercent = usedPct,
            lowWarning = lowWarning,
            error = error.takeIf { it.isNotBlank() },
            fetchedAtMs = fetchedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            source = "账号网关 · ${name.ifBlank { provider }}",
            magpieCard = this,
        )
    }

    private fun UpstreamAccountBillingClient.BalanceSnapshot.toQuotaSnapshot(): AccountQuotaSnapshot {
        val kind = when {
            primaryBalance == null -> AccountQuotaKind.UNSUPPORTED
            primaryBalance.contains("不限") -> AccountQuotaKind.UNLIMITED
            primaryBalance.contains("积分") || primaryBalance.contains("额度单位") -> AccountQuotaKind.POINTS
            else -> AccountQuotaKind.BALANCE
        }
        return AccountQuotaSnapshot(
            id = "provider:$providerId",
            providerId = providerId,
            providerName = providerName,
            kind = kind,
            primaryLabel = primaryBalance,
            secondaryLabel = secondaryMetric,
            error = note.takeIf { primaryBalance == null },
            fetchedAtMs = fetchedAt,
            source = source,
        )
    }
}
