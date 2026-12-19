package io.github.mangi.nexo.agent.connector

import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException
import okhttp3.OkHttpClient

/** Saved and ad hoc calls share the same credential checks. Only explicit bindings are mandatory. */
fun networkConnectorTransport(
    protocol: String,
    endpoint: String,
    bearerToken: String?,
    security: ConnectorSecurityManager,
    baseClient: OkHttpClient,
    bound: Boolean,
    resolveHeaders: () -> Map<String, String>,
): ConnectorTransport {
    val headers = {
        resolveHeaders().also { values ->
            if (bound) {
                check(values.isNotEmpty()) { "VAULT_CREDENTIAL_MISSING" }
                if (!bearerToken.isNullOrBlank()) {
                    check(values.none { (name, value) ->
                        name.equals("Authorization", ignoreCase = true) && value != "Bearer $bearerToken"
                    }) { "VAULT_CREDENTIAL_CONFLICT" }
                }
            }
        }
    }
    return when (protocol) {
        "rest" -> RestConnectorTransport(endpoint, bearerToken, security, baseClient,
            protectBoundHeaders = bound, extraHeadersProvider = headers)
        "websocket" -> WebSocketConnectorTransport(endpoint, security, bearerToken,
            recheckBoundSession = bound, extraHeadersProvider = headers)
        "jsonrpc" -> JsonRpcConnectorTransport(endpoint, bearerToken, security, headers)
        "graphql" -> GraphQlConnectorTransport(endpoint, bearerToken, security, headers)
        "sse" -> SseConnectorTransport(endpoint, bearerToken, security, headers)
        else -> error("不支持的连接协议：$protocol")
    }
}

internal fun Throwable.connectorProbeFailure(detail: String): ConnectorHealth {
    if (this !is Exception || this is CancellationException || this is InterruptedException || this is RunStopSignal) throw this
    return ConnectorHealth(false, message ?: detail)
}
