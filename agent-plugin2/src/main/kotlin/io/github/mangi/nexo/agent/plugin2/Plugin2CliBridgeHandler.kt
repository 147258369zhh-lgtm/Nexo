package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.io.File
import org.json.JSONObject

/**
 * Stage 5B `CliBridgeHandler` (`namespace = "plugin"`) exposing `nexo plugin` commands
 * inside Nexo's Ubuntu 24.04 CLI bridge ("Stove Mode"):
 * - `nexo plugin list`
 * - `nexo plugin reload <plugin_id>`
 * - `nexo plugin inspect <plugin_id> [--page <path>]`
 * - `nexo plugin audit <plugin_id|path>`
 * - `nexo plugin invoke <plugin_id> <handler_or_tool> [--args <json>]`
 */
class Plugin2CliBridgeHandler(
    private val context: Context,
    private val runtimeManagerProvider: () -> Plugin2Runtime,
    private val artifactBus: ArtifactBus = NexoArtifactBus.shared,
    private val pageInspector: (Context, JSONObject) -> JSONObject,
) : CliBridgeHandler {

    override val namespace: String = "plugin"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand(
            namespace = namespace,
            action = "list",
            summary = "List installed Plugin 2.0 mini-apps, tools, trust tiers, and dev drafts",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.NORMAL,
        ),
        CliBridgeCommand(
            namespace = namespace,
            action = "reload",
            summary = "Hot-reload a Plugin 2.0 package from its dev/ source directory",
            effectClass = EffectClass.REVERSIBLE_WRITE,
            policyRisk = PolicyRisk.STANDARD_WRITE,
            dataSensitivity = DataSensitivity.NORMAL,
        ),
        CliBridgeCommand(
            namespace = namespace,
            action = "inspect",
            summary = "Inspect a Plugin 2.0 page DOM/console/layout and register a PLUGIN_PAGE artifact handle",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.NORMAL,
        ),
        CliBridgeCommand(
            namespace = namespace,
            action = "audit",
            summary = "Run pre-import static security audit over a Plugin 2.0 directory or installed plugin",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.NORMAL,
        ),
        CliBridgeCommand(
            namespace = namespace,
            action = "invoke",
            summary = "Invoke an operational Plugin 2.0 handler or tool through the unified invocation bus",
            effectClass = EffectClass.NON_IDEMPOTENT_WRITE,
            policyRisk = PolicyRisk.STANDARD_WRITE,
            dataSensitivity = DataSensitivity.NORMAL,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        val action = request.action.trim().lowercase()
        return try {
            when (action) {
                "list" -> handleList()
                "reload" -> handleReload(request)
                "inspect" -> handleInspect(request)
                "audit" -> handleAudit(request)
                "invoke" -> handleInvoke(request)
                else -> CliBridgeResponse.error(
                    errorCode = "PLUGIN_CLI_UNKNOWN_ACTION",
                    message = "Unsupported plugin CLI action: $action",
                    exitCode = CliBridgeResponse.EXIT_NOT_FOUND,
                )
            }
        } catch (denied: Plugin2InvocationDenied) {
            CliBridgeResponse.error(
                errorCode = denied.code,
                message = denied.message ?: denied.code,
                exitCode = CliBridgeResponse.EXIT_POLICY_DENIED,
            )
        } catch (t: Throwable) {
            CliBridgeResponse.error(
                errorCode = "PLUGIN_CLI_ERROR",
                message = t.message ?: t.javaClass.simpleName,
            )
        }
    }

    private fun handleList(): CliBridgeResponse {
        val raw = plugin2InventoryJson(runtimeManagerProvider().store)
        return CliBridgeResponse.ok(payloadJson = raw, message = "listed plugins")
    }

    private suspend fun handleReload(request: CliBridgeRequest): CliBridgeResponse {
        val pluginId = request.args["plugin_id"]
            ?: request.args["id"]
            ?: request.positional.firstOrNull()
            ?: return CliBridgeResponse.error("PLUGIN_ID_REQUIRED", "reload requires plugin_id")
        val manager = runtimeManagerProvider()
        val existing = manager.store.findRecord(pluginId)
            ?: return CliBridgeResponse.error(
                "PLUGIN2_NOT_FOUND",
                "Plugin not installed: $pluginId",
                exitCode = CliBridgeResponse.EXIT_NOT_FOUND,
            )
        manager.stopWorker(pluginId)
        val reloaded = manager.store.reload(existing.id)
        val payload = JSONObject()
            .put("ok", true)
            .put("plugin_id", reloaded.id)
            .put("version", reloaded.version)
            .put("trust_tier", reloaded.trustTier.wireValue)
            .put("reloaded_at", reloaded.updatedAt)
            .put("operational", reloaded.isOperational(manager.store.isSafeMode()))
        return CliBridgeResponse.ok(payloadJson = payload.toString(), message = "reloaded ${reloaded.id}")
    }

    private fun handleInspect(request: CliBridgeRequest): CliBridgeResponse {
        val pluginId = request.args["plugin_id"]
            ?: request.args["id"]
            ?: request.positional.firstOrNull().orEmpty()
        val path = request.args["path"].orEmpty()
        val pagePath = request.args["page"] ?: request.args["page_path"].orEmpty()
        if (pluginId.isBlank() && path.isBlank()) {
            return CliBridgeResponse.error("PLUGIN_ID_REQUIRED", "inspect requires plugin_id or path")
        }
        val inspectArgs = JSONObject()
            .put("plugin_id", pluginId)
            .put("path", path)
            .put("page_path", pagePath)
            .put("read_image", request.args["read_image"]?.toBooleanStrictOrNull() ?: false)
        val resultJson = pageInspector(context, inspectArgs)
        val resolvedPluginId = resultJson.optString("plugin_id").ifBlank { pluginId.ifBlank { File(path).name } }
        val resolvedPage = resultJson.optString("page_path").ifBlank { pagePath.ifBlank { "pages/index.html" } }
        val handle = ArtifactBusEndpointBridges.registerPluginPage(
            bus = artifactBus,
            pluginId = resolvedPluginId,
            pageRoute = resolvedPage,
            title = resultJson.optJSONObject("dom")?.optString("title").orEmpty()
                .ifBlank { "$resolvedPluginId:$resolvedPage" },
            runId = request.runId,
        )
        resultJson.put("artifact_handle_id", handle.id)
        return CliBridgeResponse.ok(payloadJson = resultJson.toString(), message = "inspected $resolvedPluginId")
    }

    private fun handleAudit(request: CliBridgeRequest): CliBridgeResponse {
        val manager = runtimeManagerProvider()
        val pluginId = request.args["plugin_id"] ?: request.args["id"] ?: request.positional.firstOrNull().orEmpty()
        val rawPath = request.args["path"].orEmpty()
        val record = pluginId.takeIf(String::isNotBlank)?.let(manager.store::findRecord)
        val dir = when {
            rawPath.isNotBlank() && File(rawPath).isDirectory -> File(rawPath)
            rawPath.isNotBlank() && File(manager.store.devRoot, rawPath).isDirectory -> File(manager.store.devRoot, rawPath)
            record != null -> File(record.installDir)
            pluginId.isNotBlank() && File(manager.store.devRoot, pluginId.replace(Regex("[^A-Za-z0-9._-]"), "_")).isDirectory ->
                File(manager.store.devRoot, pluginId.replace(Regex("[^A-Za-z0-9._-]"), "_"))
            else -> return CliBridgeResponse.error(
                "PLUGIN2_NOT_FOUND",
                "Cannot locate plugin directory for audit",
                exitCode = CliBridgeResponse.EXIT_NOT_FOUND,
            )
        }
        val sourceKind = request.args["source_kind"] ?: record?.sourceKind ?: "zip"
        val report = Plugin2SecurityAuditor.auditDirectory(dir, sourceKind, record?.manifest)
        return CliBridgeResponse.ok(
            payloadJson = Plugin2SecurityAuditor.toJson(report).put("ok", true).toString(),
            message = "audited ${report.pluginId}",
        )
    }

    private suspend fun handleInvoke(request: CliBridgeRequest): CliBridgeResponse {
        val pluginId = request.args["plugin_id"]
            ?: request.args["id"]
            ?: request.positional.getOrNull(0)
            ?: return CliBridgeResponse.error("PLUGIN_ID_REQUIRED", "invoke requires plugin_id")
        val handlerOrTool = request.args["handler"]
            ?: request.args["tool"]
            ?: request.positional.getOrNull(1)
            ?: return CliBridgeResponse.error("PLUGIN_HANDLER_REQUIRED", "invoke requires handler or tool id")
        val rawArgs = request.args["args"] ?: request.positional.getOrNull(2) ?: "{}"
        val argsJson = runCatching { JSONObject(rawArgs) }.getOrElse {
            return CliBridgeResponse.error("INVALID_ARGS_JSON", "args must be a valid JSON object")
        }
        val manager = runtimeManagerProvider()
        val out = manager.invocationBus.invokeAgentOrCli(
            pluginId = pluginId,
            handlerOrTool = handlerOrTool,
            args = argsJson,
            origin = request.origin,
        )
        return CliBridgeResponse.ok(
            payloadJson = JSONObject().put("ok", true).put("plugin_id", pluginId).put("result", out).toString(),
            message = "invoked $pluginId::$handlerOrTool",
        )
    }
}
