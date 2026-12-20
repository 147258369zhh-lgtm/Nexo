package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.auth.CodexOAuth
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.cloud.OnlineMusicGeneration
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.EmbeddedMagpieDaemon
import io.github.mangi.nexo.agent.model.ProviderRequestPurpose
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.provider.modelsUrl
import io.github.mangi.nexo.data.provider.requireRequestTarget
import okhttp3.Request

internal val RemoteModelFetcher = RemoteCatalogReader(
    newController = { AgentRunController() },
    httpClient = { AgentHttpClient.client },
    storedCredentials = StoredCredentials,
    modelsUrl = { it.modelsUrl },
    validateTarget = { profile, url -> profile.requireRequestTarget(url) },
    accountId = CodexOAuth::accountId,
    approvePlugin = { Plugin2Store.requireApprovedProvider(SettingsDataStore.applicationContext(), it.id, it.baseUrl) },
    gatewayCall = {
        val session = EmbeddedMagpieDaemon.ensureRunning()
        val httpClient = EmbeddedMagpieDaemon.modelHttpClient(
            ProviderRequestPurpose.CHAT,
            session,
        )
        val request = Request.Builder()
            .url(session.modelsUrl)
            .header("Authorization", "Bearer ${session.capability}")
            .header("Accept", "application/json")
            .get()
            .build()
        httpClient.newCall(request)
    },
    musicCatalog = OnlineMusicGeneration::catalog,
    supportsImageCatalog = OnlineImageGeneration::supportsOpenAiImageCatalog,
    logger = AndroidAgentLogger,
)

private object StoredCredentials : CatalogCredentials<AgentRunController> {
    override fun binding(providerId: String, authMode: String) = ProviderCredentialRepository.binding(providerId, authMode)
    override fun isCurrent(binding: ProviderCredentialBinding) = ProviderCredentialRepository.isCurrent(binding)
    override fun accessToken(binding: ProviderCredentialBinding, controller: AgentRunController, rejected: String?) =
        ProviderCredentialRepository.accessToken(binding, controller, rejected)
}
