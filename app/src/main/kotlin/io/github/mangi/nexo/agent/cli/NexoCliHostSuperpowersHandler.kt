package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.terminal.WorkspaceFilePublisher
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.mcp.McpServerManager
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayChannelStatus
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Registers all P0-① host AI, hardware, connector bus, clipboard, share, and schedule CLI namespaces.
 */
internal object NexoCliHostSuperpowers {
    fun registerAll(
        context: Context,
        registry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
        artifactBus: ArtifactBus = NexoArtifactBus.shared,
    ) {
        val app = context.applicationContext
        val paths = CliWorkspacePaths(
            workspace = { TerminalPrivateStorage.workspace(app.filesDir) },
            guestWorkspace = TerminalRuntime.LINUX_WORKSPACE_PATH,
            guestInputs = TerminalRuntime.LINUX_INPUTS_PATH,
        )
        val models = NexoCliModelBridge { app }
        if (registry.resolve("llm") == null) {
            registry.register(
                LlmCliBridgeHandler(
                    userMessage = AgentConversationCodec::userTextMessage,
                    completer = models::completeChat,
                    modelLister = models::listModels,
                ),
            )
        }
        if (registry.resolve("embed") == null) {
            registry.register(
                EmbedCliBridgeHandler(
                    embedder = { text, localOnly, id -> models.embed(text, id, localOnly) },
                    workspaceFile = paths::resolveExistingWorkspaceFile,
                ),
            )
        }
        val media = CliMediaHost(app, artifactBus, paths, models::completeChat)
        if (registry.resolve("speech") == null) {
            registry.register(SpeechCliBridgeHandler(media::runHostAsr, media::runHostTts))
        }
        if (registry.resolve("vision") == null) {
            registry.register(VisionCliBridgeHandler(media::runHostOcr, media::runHostVisionAsk))
        }
        if (registry.resolve("bus") == null) registry.register(CliBusHost(app).handler())
        if (registry.resolve("device") == null) {
            registry.register(DeviceCliBridgeHandler(context = app, virtualDisplayStatus = VirtualDisplayChannelStatus::forRun) { tool, args, runId ->
                CliStructuredDeviceHost.execute(app, tool, args, runId)
            })
        }
        if (registry.resolve("clipboard") == null) registry.register(ClipboardCliBridgeHandler(context = app))
        if (registry.resolve("share") == null) {
            val host = CliShareHost(app, paths, artifactBus, WorkspaceFilePublisher(app.filesDir))
            registry.register(ShareCliBridgeHandler(host::executeHostShare))
        }
        if (registry.resolve("schedule") == null) {
            registry.register(ScheduleCliBridgeHandler { activeOnly -> loadSchedules(app, activeOnly) })
        }
        if (registry.resolve("app") == null) registry.register(AppCliBridgeHandler(context = app))
        if (registry.resolve("intent") == null) registry.register(IntentCliBridgeHandler(context = app))
        NexoCliExpandedHandlers.registerAll(context = app, registry = registry)
    }

    private suspend fun loadSchedules(ctx: Context, activeOnly: Boolean): JSONArray = withContext(Dispatchers.IO) {
        val dao = AgentTaskDatabase.get(ctx).agentTaskDao()
        val definitions = dao.definitionsNow().associateBy { it.id }
        val schedules = dao.schedulesNow().filter { !activeOnly || !it.paused }
        JSONArray().apply {
            schedules.forEach { schedule ->
                put(
                    JSONObject()
                        .put("schedule_id", schedule.id)
                        .put("definition_id", schedule.definitionId)
                        .put("title", definitions[schedule.definitionId]?.title.orEmpty())
                        .put("kind", schedule.kind.name)
                        .put("paused", schedule.paused)
                        .put("next_run_at", schedule.nextRunAt ?: JSONObject.NULL),
                )
            }
        }
    }

    fun wrapMcpHandlerWithCall(
        context: Context,
        baseMcpHandler: CliBridgeHandler,
    ): CliBridgeHandler = McpWithCallCliBridgeHandler(
        delegate = baseMcpHandler,
        mcpCaller = { serverId, toolName, args ->
            McpServerManager.callTool(serverId, toolName, args)
        },
    )
}

private class CliShareHost(
    private val ctx: Context,
    private val paths: CliWorkspacePaths,
    private val artifactBus: ArtifactBus,
    private val publisher: WorkspaceFilePublisher,
) {
    fun executeHostShare(target: String, label: String?, launchIntent: Boolean, runId: String?): JSONObject {
        val existingFile = paths.resolveExistingWorkspaceFile(target)
        if (existingFile != null) {
            val effectiveLabel = label ?: existingFile.name
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(existingFile.extension.lowercase(Locale.ROOT))
                ?: "application/octet-stream"
            val guestPath = paths.toGuestPath(existingFile) ?: target
            val handle = ArtifactBusEndpointBridges.registerWorkspaceFile(
                bus = artifactBus,
                hostPath = existingFile.absolutePath,
                guestPath = guestPath,
                label = effectiveLabel,
                runId = runId,
                mimeType = mime,
                sizeBytes = existingFile.length(),
                metadata = mapOf("source" to "nexo_cli_share"),
                workspaceRoot = paths.root.absolutePath,
            )
            val contentUri = cliResult {
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", existingFile)
            }.getOrNull()
            var intentLaunched = false
            if (launchIntent && contentUri != null) {
                intentLaunched = cliResult {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, contentUri)
                        putExtra(Intent.EXTRA_TITLE, effectiveLabel)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(send, effectiveLabel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
            }
            return JSONObject()
                .put("kind", "file")
                .put("handle_id", handle.id)
                .put("label", effectiveLabel)
                .put("guest_path", guestPath)
                .put("host_path", existingFile.absolutePath)
                .put("mime_type", mime)
                .put("bytes", existingFile.length())
                .put("content_uri", contentUri?.toString() ?: JSONObject.NULL)
                .put("shared_via_intent", intentLaunched)
        }

        val fileName = cliShareFileName(label)
        val outFile = publisher.publishShared(fileName, target.toByteArray(Charsets.UTF_8))
        val guestPath = requireNotNull(paths.toGuestPath(outFile))
        val handle = ArtifactBusEndpointBridges.registerWorkspaceFile(
            bus = artifactBus,
            hostPath = outFile.absolutePath,
            guestPath = guestPath,
            label = label ?: fileName,
            runId = runId,
            mimeType = "text/plain",
            sizeBytes = outFile.length(),
            metadata = mapOf("source" to "nexo_cli_share_text"),
            workspaceRoot = paths.root.absolutePath,
        )
        var intentLaunched = false
        if (launchIntent) {
            intentLaunched = cliResult {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, target)
                    label?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
                }
                ctx.startActivity(Intent.createChooser(send, label ?: "Nexo Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.getOrDefault(false)
        }
        return JSONObject()
            .put("kind", "text")
            .put("handle_id", handle.id)
            .put("label", label ?: fileName)
            .put("guest_path", guestPath)
            .put("text_length", target.length)
            .put("shared_via_intent", intentLaunched)
    }
}
