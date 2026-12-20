package io.github.mangi.nexo.agent.connector

import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Pin a bound credential before creating the transport, and revalidate it on each request. */
class ConnectorNetwork(
    private val client: () -> OkHttpClient,
    private val matchesUrl: (String, String) -> Boolean,
    private val readRevision: (String) -> String?,
    private val resolveHeaders: (String, String?, String?) -> Map<String, String>,
    private val optionalCredentialFailure: () -> Unit,
) {
    suspend fun open(
        protocol: String,
        endpoint: String,
        bearerToken: String?,
        security: ConnectorSecurityManager,
        vaultEntryId: String?,
    ): ConnectorTransport {
        val id = vaultEntryId?.trim()?.takeIf(String::isNotEmpty)
        val revision = if (id == null) null else withContext(Dispatchers.IO) {
            check(matchesUrl(id, endpoint)) { "VAULT_CREDENTIAL_MISSING" }
            checkNotNull(readRevision(id)) { "VAULT_CREDENTIAL_MISSING" }
        }
        return networkConnectorTransport(protocol, endpoint, bearerToken, security, client(), id != null) {
            try {
                resolveHeaders(endpoint, id, revision)
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is InterruptedException || failure is RunStopSignal) throw failure
                if (id != null) error("VAULT_CREDENTIAL_MISSING")
                optionalCredentialFailure()
                emptyMap()
            }
        }
    }
}
