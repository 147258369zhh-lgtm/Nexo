package io.github.mangi.nexo.agent.connector

import android.content.Context
import io.github.mangi.nexo.agent.capability.ApiConnectorService

internal fun OpenApiConnectorTransport(
    context: Context,
    connectorId: String,
    security: ConnectorSecurityManager,
    allowPrivateEndpoints: Boolean = false,
): OpenApiConnectorTransport = OpenApiConnectorTransport(
    ApiConnectorService(context, allowPrivateEndpoints = allowPrivateEndpoints), connectorId, security,
)
