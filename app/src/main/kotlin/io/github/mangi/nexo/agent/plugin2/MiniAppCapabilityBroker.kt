package io.github.mangi.nexo.agent.plugin2

import android.content.Context
import io.github.mangi.nexo.agent.approval.pluginBridgeAudit
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.browser.webViewAssetMimeType
import io.github.mangi.nexo.agent.control.NexoControlException
import io.github.mangi.nexo.agent.control.NexoControlSchema
import io.github.mangi.nexo.agent.runtime.RunInvocationContext
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.web.WebHttpResponse
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import java.io.File
import okhttp3.HttpUrl
import org.json.JSONObject

internal fun interface MiniAppModelInvoker {
    suspend fun generate(
        systemPrompt: String,
        userPrompt: String,
        onChunk: (String) -> Unit,
    ): String
}

internal class MiniAppCapabilityBroker(
    appContext: Context,
    store: Plugin2Store,
    storage: MiniAppStorageEngine,
    permissions: MiniAppPermissionStore,
    toolInvoker: suspend (target: Plugin2ToolEntry, args: JSONObject, isolatedExport: Boolean) -> JSONObject = { _, _, _ ->
        error("TOOL_INVOKER_UNBOUND")
    },
    customModelInvoker: MiniAppModelInvoker? = null,
    customVisionModelInvoker: MiniAppVisionModelInvoker? = null,
    fetchResource: suspend (HttpUrl) -> WebHttpResponse = Plugin2HttpsResource::get,
    checkToolRuntime: suspend (Plugin2ToolEntry, isolatedExport: Boolean) -> Unit = { _, _ -> },
    fetchNetwork: (suspend (record: Plugin2Record, url: String, method: String, headers: Map<String, String>, body: String?) -> JSONObject)? = null,
    workspaceRootProvider: () -> File = { File(TerminalRuntime.userWorkspacePath) },
    artifactBusProvider: () -> ArtifactBus = { NexoArtifactBus.shared },
    embeddingInvoker: MiniAppEmbeddingInvoker = MiniAppBrokerExtensionDefaults.defaultEmbeddingInvoker(appContext),
    asrInvoker: MiniAppAsrInvoker = MiniAppBrokerExtensionDefaults.defaultAsrInvoker(appContext),
    ttsInvoker: MiniAppTtsInvoker = MiniAppBrokerExtensionDefaults.defaultTtsInvoker(appContext),
    busRegistryProvider: MiniAppBusRegistryProvider = MiniAppBusRegistryProvider {
        io.github.mangi.nexo.agent.capability.appCapabilityBus(appContext).registrationsSuspend()
    },
    busToolExecutor: MiniAppBusToolExecutor = MiniAppBrokerExtensionDefaults.defaultBusToolExecutor(appContext),
    locationProvider: MiniAppLocationProvider = MiniAppLocationProvider(appContext),
    mapLauncher: MiniAppMapLauncher = MiniAppMapLauncher(appContext),
    mediaCapabilities: MiniAppMediaCapabilities = MiniAppMediaCapabilities(appContext),
    internal val locationTaintTracker: MiniAppLocationTaintTracker = MiniAppLocationTaintTracker(),
    workspaceTools: MiniAppWorkspaceTools = MiniAppWorkspaceTools(workspaceRootProvider, artifactBusProvider, ::webViewAssetMimeType),
) : Plugin2Capabilities(
    appContext = appContext,
    store = store,
    storage = storage,
    permissions = permissions,
    policy = MiniAppPolicyAdapter,
    locationTaintTracker = locationTaintTracker,
    workspaceTools = workspaceTools,
    extensions = MiniAppBrokerExtensions(
        store = store,
        permissions = permissions,
        workspaceTools = workspaceTools,
        embeddingInvoker = embeddingInvoker,
        asrInvoker = asrInvoker,
        ttsInvoker = ttsInvoker,
        busRegistryProvider = busRegistryProvider,
        busToolExecutor = busToolExecutor,
    ),
    models = MiniAppModelCommands(
        resolveConfig = pluginModels::resolvePrimaryOrFallbackConfig,
        hostModel = pluginModels,
        overrideModel = customVisionModelInvoker ?: customModelInvoker?.let { text ->
            MiniAppVisionModelInvoker { request, onChunk ->
                text.generate(request.systemPrompt, request.userPrompt, onChunk)
            }
        },
    ),
    locationProvider = locationProvider,
    mapLauncher = mapLauncher,
    mediaCapabilities = mediaCapabilities,
    currentRun = { RunInvocationContext.current()?.takeIf { it.controller != null } },
    appendAudit = { pluginBridgeAudit(appContext).append(it, legacyAudit = null) },
    validateSchema = { schema, arguments ->
        try {
            NexoControlSchema.validate(schema, arguments)
        } catch (_: NexoControlException) {
            throw Plugin2InvocationDenied("工具参数不符合目标契约", "PLUGIN2_TOOL_ARGUMENT_INVALID")
        }
    },
    toolInvoker = toolInvoker,
    checkToolRuntime = checkToolRuntime,
    fetchResource = fetchResource,
    fetchNetwork = fetchNetwork,
)
