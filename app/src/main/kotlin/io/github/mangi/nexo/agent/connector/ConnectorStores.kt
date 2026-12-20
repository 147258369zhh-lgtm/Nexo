package io.github.mangi.nexo.agent.connector

import android.content.Context
import io.github.mangi.nexo.agent.control.NexoSettingsControlPlane
import io.github.mangi.nexo.fork.a2a.A2ASecretStore

internal fun connectorConfigStore(context: Context) = ConnectorConfigStore(context, A2ASecretStore(context))

internal fun mailConnection(context: Context) = MailConnection(A2ASecretStore(context.applicationContext))

internal fun ConnectorSettingsService(context: Context, store: ConnectorConfigStore): ConnectorSettingsService {
    val app = context.applicationContext
    return ConnectorSettingsService(store) { id, parameters, source, execute ->
        NexoSettingsControlPlane.get(app).mutateOwnedSettingsFromUi(id, parameters, source, execute)
    }
}

internal fun connectorDiagnostics(context: Context) = ConnectorDiagnostics(
    secrets = { A2ASecretStore(context) },
    registry = {
        ConnectorRegistry(context, openApiTransport = { app, id, security ->
            OpenApiConnectorTransport(app, id, security)
        })
    },
    transports = connectorTransports(context),
)
