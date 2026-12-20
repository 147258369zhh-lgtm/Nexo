package io.github.mangi.nexo.agent.capability

import android.content.Context
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.agent.plugin2.capabilityRegistration
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.McpServerRepository
import java.time.Instant

internal fun appSecretCustodian(context: Context): UnifiedSecretCustodian =
    UnifiedSecretCustodian(context, McpSecretStore(context.applicationContext))

/** Wires storage and service-backed inventories without exposing credentials to the catalog. */
internal fun appCapabilityBus(
    context: Context,
    custodian: UnifiedSecretCustodian = appSecretCustodian(context.applicationContext),
    mcpServersProvider: suspend () -> List<McpServerSetting> = { McpServerRepository.servers() },
    pluginInventoryProvider: () -> Pair<List<Plugin2Record>, Boolean> = {
        val store = Plugin2Store(context.applicationContext)
        store.listRecords() to store.isSafeMode()
    },
    now: () -> Instant = Instant::now,
): UnifiedCapabilityBusRegistry {
    val service by lazy { ApiConnectorService(context.applicationContext) }
    val vault by lazy { io.github.mangi.nexo.data.repository.CredentialVaultRepository(context.applicationContext) }
    return UnifiedCapabilityBusRegistry(
        hasSecret = custodian::hasSecret,
        secretRevision = custodian::secretRevision,
        mcpServersProvider = { mcpServersProvider().filter { io.github.mangi.nexo.agent.mcp.McpPresetServerIds.visibleToAgent(it) } },
        apiConnectorsProvider = { ApiConnectorStore(context.applicationContext).load() },
        savedConnectorsProvider = { custodian.connectorConfigStore().load() },
        pluginInventoryProvider = {
            val (records, safeMode) = pluginInventoryProvider()
            // Defer each projection so the bus checks cancellation and isolates failures per record.
            records.map { record -> { record.capabilityRegistration(safeMode) } }
        },
        mailRegistrations = { MailCapabilityBusAdapter.registrations(custodian) },
        driveRegistrations = { CloudDriveCapabilityBusAdapter.registrations(custodian, now) },
        apiToolName = { id, name -> ApiConnectorSnapshot.modelToolName(id, name) },
        apiCredentialAvailable = { service.credentialAvailable(it) },
        vaultMatches = { id, endpoint -> vault.matchesUrl(id, endpoint) },
    )
}
