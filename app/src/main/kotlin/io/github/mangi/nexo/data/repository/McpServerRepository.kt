package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.runtime.RuntimePhaseMetrics
import io.github.mangi.nexo.storage.NexoCoreDatabase

internal val McpServerRepository = McpServerStore(
    databaseFor = { NexoCoreDatabase.get(it) },
    serverDao = NexoCoreDatabase::mcpServerDao,
    secretStoreFor = { McpSecretStore(it) },
    missingMessage = { it.getString(R.string.mcp_credentials_missing) },
    startTimer = { app, phase -> RuntimePhaseMetrics.Timer(app, phase)::finish },
)
