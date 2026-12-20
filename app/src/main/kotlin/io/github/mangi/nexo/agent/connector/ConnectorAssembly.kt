package io.github.mangi.nexo.agent.connector

import android.content.Context
import io.github.mangi.nexo.agent.capability.UnifiedSecretCustodian
import io.github.mangi.nexo.agent.capability.appSecretCustodian
import io.github.mangi.nexo.agent.control.NexoControlPolicyAdapter
import io.github.mangi.nexo.agent.network.NexoHttpClient
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.storage.DatabaseRegistry

internal fun connectorNetwork(vault: CredentialVaultRepository) = ConnectorNetwork(
    client = { NexoHttpClient.forScope(TailscaleTrafficScope.CONNECTORS) },
    matchesUrl = vault::matchesUrl,
    readRevision = vault::revision,
    resolveHeaders = vault::resolveRequestHeadersForUrl,
    optionalCredentialFailure = {
        AndroidAgentLogger.warnThrottled("connector_optional_vault_unavailable") { "Optional connector credentials unavailable" }
    },
)

internal fun connectorTransports(context: Context) = ConnectorTransports(
    context = context,
    store = { connectorConfigStore(context) },
    database = { context.applicationContext.getDatabasePath(DatabaseRegistry.CORE_DB_NAME) },
    network = { connectorNetwork(CredentialVaultRepository(context)) },
)

internal fun connectorTool(
    context: Context,
    custodian: UnifiedSecretCustodian = appSecretCustodian(context),
) = ConnectorTool(
    requests = connectorTransports(context).requests(custodian.connectorConfigStore()),
    currentController = RuntimeInvocationScope::controller,
    currentTool = { RuntimeInvocationScope.toolInvocation?.toolName },
    authorize = { controller, protocol, capability, raw ->
        NexoControlPolicyAdapter.authorizeConnector(
            context, protocol, capability, raw, AgentPermissionPolicy.effectiveMode(controller),
        )
    },
)
