package io.github.mangi.nexo.application.metrics

import android.content.Context
import io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository
import io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.toAccountQuotaSnapshot
import io.github.mangi.nexo.agent.runtime.UpstreamAccountBillingClient
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.usesMagpieGateway
import io.github.mangi.nexo.data.repository.ProviderRepository
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/** The account list and refresh action always refer to the same provider snapshot. */
internal class MetricAccounts private constructor(
    val names: Map<String, String>,
    val supported: List<Label>,
    val hasGateway: Boolean,
    val refresh: suspend (Boolean) -> Unit,
) {
    data class Label(val id: String, val name: String)

    val snapshots = UnifiedAccountQuotaRepository.providerSnapshots
    val refreshing = UnifiedAccountQuotaRepository.isRefreshing
    val gatewayId = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID
    val gatewaySnapshots = UnifiedAccountQuotaRepository.magpieCards.map { cards ->
        cards.map { it.toAccountQuotaSnapshot() }
    }

    companion object {
        val Empty = MetricAccounts(emptyMap(), emptyList(), false) { }

        fun observe(context: Context) = flow {
            val app = context.applicationContext
            emitAll(ProviderRepository.providersFlow().map { providers ->
                MetricAccounts(
                    names = providers.associate { it.id to it.name },
                    supported = providers.filter { UpstreamAccountBillingClient.supportsBalanceQuery(it, app) }
                        .map { Label(it.id, it.name) },
                    hasGateway = providers.any { it.usesMagpieGateway || it.id == EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID },
                ) { force -> UnifiedAccountQuotaRepository.refreshAll(app, providers, force) }
            })
        }
    }
}
