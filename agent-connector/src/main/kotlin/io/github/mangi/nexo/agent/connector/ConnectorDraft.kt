package io.github.mangi.nexo.agent.connector

/** Clear protocol-specific fields without losing the saved identity, enabled state or revisions. */
fun connectorDraft(
    editing: SavedConnectorConfig?,
    name: String,
    protocol: String,
    endpoint: String,
    socketPath: String,
    vaultEntryId: String?,
    token: String,
): Pair<SavedConnectorConfig, String?> {
    val network = protocol in SavedConnectorConfig.NETWORK_PROTOCOLS
    val config = (editing ?: SavedConnectorConfig("", name, protocol)).copy(
        name = name,
        protocol = protocol,
        endpoint = if (network) endpoint else "",
        socketPath = if (protocol == "unix_socket") socketPath else "",
        vaultEntryId = if (network) vaultEntryId else null,
    )
    return config to token.takeIf { network && it.isNotBlank() }
}
