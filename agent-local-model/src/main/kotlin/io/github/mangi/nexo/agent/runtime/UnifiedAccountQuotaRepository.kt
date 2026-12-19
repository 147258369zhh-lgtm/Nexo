package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon

object UnifiedAccountQuotaRepository : AccountQuotaCache() {
    override suspend fun fetchGatewayQuotas(force: Boolean) = EmbeddedMagpieDaemon.fetchQuotas(refresh = force)
}
