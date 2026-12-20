package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.fork.a2a.A2ADao
import io.github.mangi.nexo.agent.capability.UnifiedSecretCustodian
import io.github.mangi.nexo.agent.capability.ApiConnectorService
import android.content.Context
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.A2ARunSnapshot
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.connector.CloudDriveRunSnapshot
import io.github.mangi.nexo.agent.connector.MailRunSnapshot
import io.github.mangi.nexo.agent.mcp.McpRunDirectory
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Catalogs are captured once. Binding still checks current credentials and recipients. */
class RuntimeToolSnapshots internal constructor(
    private val catalog: RuntimeToolCatalog,
    private val mcp: McpRunDirectory,
    private val api: ApiConnectorSnapshot,
    private val a2a: A2ARunSnapshot,
    private val mail: MailRunSnapshot,
    private val cloudDrive: CloudDriveRunSnapshot,
) {
    fun bindings(context: Context): List<RunHostBinding> =
        catalog.bindMcp(mcp) +
            api.bindings(catalog.apiService(context)) +
            a2a.bindings(context, catalog.dao, catalog.currentController, catalog.recipientCurrent) +
            mail.bindings(context, catalog.custodian(context), catalog.recipientCurrent) +
            cloudDrive.bindings(catalog.custodian(context), catalog.recipientCurrent)
}

class RuntimeToolCatalog(
    internal val bindMcp: (McpRunDirectory) -> List<RunHostBinding>,
    internal val currentController: () -> RunLifecycle?,
    internal val recipientCurrent: () -> Boolean,
    internal val apiService: (Context) -> ApiConnectorService,
    internal val dao: (Context) -> A2ADao,
    internal val custodian: (Context) -> UnifiedSecretCustodian,
    private val warn: (String, () -> String) -> Unit,
) {
    suspend fun load(
        context: Context,
        controller: RunLifecycle,
        loadConfiguredMcpUrls: (suspend () -> List<String>)? = null,
        onPeerUrls: ((List<String>) -> Unit)? = null,
        loadMcp: suspend () -> McpRunDirectory,
    ): RuntimeToolSnapshots {
        if (controller.isOnDeviceOnly) return RuntimeToolSnapshots(
            this, McpRunDirectory(emptyList()), ApiConnectorSnapshot.EMPTY, A2ARunSnapshot.EMPTY,
            MailRunSnapshot.EMPTY, CloudDriveRunSnapshot.EMPTY,
        )

        suspend fun <T> optional(key: String, label: String, empty: () -> T, read: suspend () -> T): T =
            try {
                read()
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is InterruptedException ||
                    failure is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw failure
                controller.throwIfStopped()
                warn("agent_${key}_snapshot_failed") { "$label 能力清单读取失败，请检查连接状态与凭据后重试。type=${failure.safeLogType()}" }
                empty()
            }

        val earlyA2a = if (onPeerUrls != null) withContext(Dispatchers.IO) {
            optional("a2a", "A2A", { A2ARunSnapshot.EMPTY }) { A2ARunSnapshot.load(dao(context)) }
        } else null
        if (onPeerUrls != null) {
            val urls = optional("mcp_presence", "MCP", { emptyList() }) {
                loadConfiguredMcpUrls?.invoke().orEmpty()
            }
            optional("peer_presence", "Peer presence", { Unit }) {
                onPeerUrls((urls + earlyA2a!!.configuredUrls).distinct())
            }
        }
        val mcp = optional("mcp", "MCP", { McpRunDirectory(emptyList()) }, loadMcp)
        val api = withContext(Dispatchers.IO) {
            optional("api", "REST API", { ApiConnectorSnapshot.EMPTY }) { ApiConnectorSnapshot.load(apiService(context)) }
        }
        val a2a = earlyA2a ?: withContext(Dispatchers.IO) {
            optional("a2a", "A2A", { A2ARunSnapshot.EMPTY }) { A2ARunSnapshot.load(dao(context)) }
        }
        val mail = withContext(Dispatchers.IO) {
            optional("mail", "Mail", { MailRunSnapshot.EMPTY }) { MailRunSnapshot.load(custodian(context)) }
        }
        val drive = withContext(Dispatchers.IO) {
            optional("cloud_drive", "Cloud drive", { CloudDriveRunSnapshot.EMPTY }) {
                CloudDriveRunSnapshot.load(custodian(context))
            }
        }
        return RuntimeToolSnapshots(this, mcp, api, a2a, mail, drive)
    }
}
