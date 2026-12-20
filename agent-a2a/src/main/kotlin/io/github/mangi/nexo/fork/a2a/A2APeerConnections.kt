package io.github.mangi.nexo.fork.a2a

/** Use a dedicated, origin-bound client for each connection edit or discovery. */
class A2APeerConnections(private val repositoryFor: (A2AHttpClient) -> A2AAgentRepository) {
    val repository = repositoryFor(A2AHttpClient(A2APeerPolicy(allowedHosts = emptySet())))

    suspend fun save(
        editing: A2AAgentEntity?,
        displayName: String,
        cardUrl: String,
        endpointOverride: String,
        bearerToken: String,
    ): A2AAgentEntity = withPeer(cardUrl) { connectionRepository ->
        if (editing != null) connectionRepository.updateAgentConnection(
            agentId = editing.id,
            displayName = displayName,
            endpointOverride = endpointOverride.takeIf(String::isNotBlank),
            bearerToken = bearerToken.takeIf(String::isNotBlank),
        ) else connectionRepository.discoverAndAddAgent(
            displayName = displayName,
            cardUrl = cardUrl,
            bearerToken = bearerToken.takeIf(String::isNotBlank),
            endpointOverride = endpointOverride.takeIf(String::isNotBlank),
        )
    }

    suspend fun refresh(agent: A2AAgentEntity): A2AAgentEntity =
        withPeer(agent.cardUrl) { it.refreshAgentCard(agent.id) }

    private suspend fun withPeer(
        cardUrl: String,
        operation: suspend (A2AAgentRepository) -> A2AAgentEntity,
    ): A2AAgentEntity = A2AHttpClient(a2aPeerPolicyForManualEndpoint(cardUrl)).use { client ->
        operation(repositoryFor(client))
    }
}
