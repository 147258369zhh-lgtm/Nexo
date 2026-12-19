package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.capability.appSecretCustodian
import android.content.Context
import io.github.mangi.nexo.agent.capability.ApiConnectorSnapshot
import io.github.mangi.nexo.agent.capability.A2ARunSnapshot
import io.github.mangi.nexo.agent.capability.RunHostBinding
import io.github.mangi.nexo.agent.connector.CloudDriveRunSnapshot
import io.github.mangi.nexo.agent.connector.MailRunSnapshot
import io.github.mangi.nexo.agent.mcp.McpRunDirectory
import io.github.mangi.nexo.agent.mcp.mcpRuntime
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Optional connector catalogs are captured once and shared by route bindings and model schemas. */
internal data class RuntimeToolSnapshots(
    val mcp: McpRunDirectory,
    val api: ApiConnectorSnapshot,
    val a2a: A2ARunSnapshot,
    val mail: MailRunSnapshot = MailRunSnapshot.EMPTY,
    val cloudDrive: CloudDriveRunSnapshot = CloudDriveRunSnapshot.EMPTY,
) {
    fun bindings(context: Context): List<RunHostBinding> =
        mcpRuntime.bindings(mcp) +
            api.bindings(context) +
            a2a.bindings(context) +
            mail.bindings(context, appSecretCustodian(context), RuntimeInvocationScope::isEgressRecipientCurrent) +
            cloudDrive.bindings(appSecretCustodian(context), RuntimeInvocationScope::isEgressRecipientCurrent)

    companion object {
        suspend fun load(appContext: Context, runController: AgentRunController): RuntimeToolSnapshots {
            if (runController.isOnDeviceOnly) return RuntimeToolSnapshots(
                McpRunDirectory(emptyList()),
                ApiConnectorSnapshot.EMPTY,
                A2ARunSnapshot.EMPTY,
                MailRunSnapshot.EMPTY,
                CloudDriveRunSnapshot.EMPTY,
            )
            val mcpSnapshot = RuntimeInvocationScope.withControllerSuspend(runController) {
                runCatching { mcpRuntime.load() }.getOrElse { throwable ->
                    if (throwable is CancellationException || throwable is AgentRunCancelledException ||
                        throwable is AgentRunPauseException) throw throwable
                    runController.throwIfStopped()
                    AndroidAgentLogger.warnThrottled("agent_mcp_snapshot_failed") {
                        "MCP tool snapshot unavailable: type=${throwable.safeLogType()}"
                    }
                    McpRunDirectory(emptyList())
                }
            }
            val apiSnapshot = withContext(Dispatchers.IO) {
                runCatching { ApiConnectorSnapshot.load(appContext) }.getOrElse { throwable ->
                    if (throwable is CancellationException || throwable is AgentRunCancelledException || throwable is AgentRunPauseException) throw throwable
                    runController.throwIfStopped()
                    AndroidAgentLogger.warnThrottled("agent_api_snapshot_failed") {
                        "REST API tool snapshot unavailable: type=${throwable.safeLogType()}"
                    }
                    ApiConnectorSnapshot.EMPTY
                }
            }
            val a2aSnapshot = withContext(Dispatchers.IO) {
                runCatching { A2ARunSnapshot.load(appContext) }.getOrElse { throwable ->
                    if (throwable is CancellationException || throwable is AgentRunCancelledException || throwable is AgentRunPauseException) throw throwable
                    runController.throwIfStopped()
                    AndroidAgentLogger.warnThrottled("agent_a2a_snapshot_failed") { "A2A tool snapshot unavailable: type=${throwable.safeLogType()}" }
                    A2ARunSnapshot.EMPTY
                }
            }
            val mailSnapshot = withContext(Dispatchers.IO) {
                runCatching { MailRunSnapshot.load(appSecretCustodian(appContext)) }.getOrElse { throwable ->
                    if (throwable is CancellationException || throwable is AgentRunCancelledException || throwable is AgentRunPauseException) throw throwable
                    runController.throwIfStopped()
                    AndroidAgentLogger.warnThrottled("agent_mail_snapshot_failed") {
                        "Mail tool snapshot unavailable: type=${throwable.safeLogType()}"
                    }
                    MailRunSnapshot.EMPTY
                }
            }
            val cloudDriveSnapshot = withContext(Dispatchers.IO) {
                runCatching { CloudDriveRunSnapshot.load(appSecretCustodian(appContext)) }.getOrElse { throwable ->
                    if (throwable is CancellationException || throwable is AgentRunCancelledException || throwable is AgentRunPauseException) throw throwable
                    runController.throwIfStopped()
                    AndroidAgentLogger.warnThrottled("agent_cloud_drive_snapshot_failed") {
                        "Cloud drive tool snapshot unavailable: type=${throwable.safeLogType()}"
                    }
                    CloudDriveRunSnapshot.EMPTY
                }
            }
            return RuntimeToolSnapshots(mcpSnapshot, apiSnapshot, a2aSnapshot, mailSnapshot, cloudDriveSnapshot)
        }
    }
}
