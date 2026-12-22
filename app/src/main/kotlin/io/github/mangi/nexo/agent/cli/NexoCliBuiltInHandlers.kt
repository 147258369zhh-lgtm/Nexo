package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.core.notification.NexoNotificationChannels
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.artifact.projectActiveVirtualDisplay
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.browser.BrowserLocalPreviewResolver
import io.github.mangi.nexo.agent.browser.BrowserSessionRegistry
import io.github.mangi.nexo.agent.capability.appCapabilityDirectory
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.MemoryWriteOrigin
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.tool.BrowserSessionArtifactWiring
import io.github.mangi.nexo.agent.tool.WorkspaceLocalPreviewResolver
import io.github.mangi.nexo.appBrowserSessions
import io.github.mangi.nexo.application.memory.MemoryGraphReads
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.memory.MemoryGraphTriple
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * 宿主内置 `nexo` CLI 命名空间处理器：
 * `capabilities`、`memory`、`browser`、`artifact`、`notify`，以及在 Stage 5B 未注册前的 `plugin` 兜底提示。
 */
internal object NexoCliBuiltInHandlers {
    private val defaultsRegistered = AtomicBoolean(false)

    fun registerDefaults(
        context: Context,
        registry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
        artifactBus: ArtifactBus = NexoArtifactBus.shared,
    ) {
        if (registry === NexoCliBridgeRegistryImpl.shared && !defaultsRegistered.compareAndSet(false, true)) {
            return
        }
        val app = context.applicationContext
        if (registry.resolve("capabilities") == null) {
            registry.register(CapabilitiesCliBridgeHandler(registry) { query ->
                appCapabilityDirectory(app).list(query).map { item ->
                    JSONObject()
                        .put("id", item.id)
                        .put("namespace", item.namespace)
                        .put("description", item.description)
                        .put("effect_class", item.effectClass.name)
                        .put("available", item.available)
                }
            })
        }
        if (registry.resolve("memory") == null) {
            val host = CliMemoryHost(app)
            registry.register(MemoryCliBridgeHandler(host::read, host::appendToHostMemory) { includeArchived ->
                MemoryGraphReads.loadGraph(app, scopeNames = emptyMap(), includeArchived = includeArchived)
            })
        }
        if (registry.resolve("browser") == null) {
            registry.register(BrowserCliBridgeHandler(app))
        }
        if (registry.resolve("artifact") == null) {
            registry.register(ArtifactCliBridgeHandler(artifactBus) {
                if (artifactBus === NexoArtifactBus.shared) {
                    projectActiveVirtualDisplay(artifactBus)
                }
            })
        }
        if (registry.resolve("notify") == null) {
            registry.register(NotifyCliBridgeHandler(listNotifications = { request ->
                registry.resolve("personal")?.handle(request.copy(namespace = "personal", action = "notifications"))
                    ?: CliBridgeResponse.error("NOTIFICATION_HISTORY_UNAVAILABLE", "Notification history is unavailable")
            }) { title, body -> postLocalNotification(app, title, body) })
        }
        // 仅当 Stage 5B 的 Plugin2CliBridgeHandler 尚未注册时挂载兜底提示，绝不覆盖 5B 处理器。
        if (registry.resolve("plugin") == null) {
            registry.register(PluginFallbackCliBridgeHandler())
        }
        NexoCliHostSuperpowers.registerAll(app, registry, artifactBus)
    }

    private fun postLocalNotification(ctx: Context, title: String, body: String): Boolean {
        val manager = ctx.getSystemService(NotificationManager::class.java) ?: return false
        NexoNotificationChannels.ensure(manager)
        if (!manager.areNotificationsEnabled()) return false
        val notification = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title.take(120))
            .setContentText(body.take(500))
            .setAutoCancel(true)
            .build()
        manager.notify("nexo-cli-${System.currentTimeMillis()}", NOTIFICATION_ID, notification)
        return true
    }

    private const val CHANNEL_ID = NexoNotificationChannels.BACKGROUND
    private const val NOTIFICATION_ID = 1190
}

internal class BrowserCliBridgeHandler(
    private val context: Context? = null,
    private val executor: ((sessionKey: String, args: JSONObject, runId: String) -> String)? = null,
    private val localPreviewResolver: BrowserLocalPreviewResolver? = null,
    private val previewAwareExecutor: ((sessionKey: String, args: JSONObject, runId: String, resolver: BrowserLocalPreviewResolver?) -> String)? = null,
) : CliBridgeHandler {
    override val namespace: String = "browser"

    override fun commands() = CliBrowserCommands.commands()

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        val sessionKey = request.args["session"]
            ?: request.sessionKey
            ?: BrowserSessionRegistry.MANUAL_SESSION_KEY
        val runId = request.runId ?: "cli-browser"
        val argsJson = CliBrowserCommands.arguments(request)
            ?: return CliBridgeResponse.error(
                "UNKNOWN_ACTION",
                "Unsupported browser action: ${request.action}",
                CliBridgeResponse.EXIT_NOT_FOUND,
            )
        if (argsJson.has("_cli_error")) {
            return CliBridgeResponse.error(
                argsJson.getString("_cli_error"),
                argsJson.getString("_cli_message"),
            )
        }
        val jobContext = kotlinx.coroutines.currentCoroutineContext()
        jobContext.ensureActive()
        val resolver: BrowserLocalPreviewResolver? = localPreviewResolver ?: context?.let(::defaultLocalPreviewResolver)
        return cliResult {
            val content = previewAwareExecutor?.invoke(sessionKey, argsJson, runId, resolver)
                ?: executor?.invoke(sessionKey, argsJson, runId)
                ?: run {
                    val ctx = context ?: error("Browser context unavailable")
                    BrowserSessionArtifactWiring.executeBound(
                        context = ctx,
                        session = appBrowserSessions.get(sessionKey),
                        args = argsJson,
                        runId = runId,
                        toolCallId = "cli-${UUID.randomUUID()}",
                        checkCancellation = { jobContext.ensureActive() },
                        localPreviewResolver = resolver,
                    ).content
                }
            val tokens = org.json.JSONTokener(content)
            val receipt = tokens.nextValue() as JSONObject
            require(tokens.nextClean() == '\u0000' && '\u0000' !in content)
            require(receipt.opt("ok") is Boolean)
            CliDeviceResponse.toCliResponse(receipt, "BROWSER_ERROR")
        }.getOrElse {
            CliBridgeResponse.error("BROWSER_ERROR", "Browser action failed")
        }
    }

    internal companion object {
        fun defaultLocalPreviewResolver(context: Context): BrowserLocalPreviewResolver {
            val workspaceRoot = TerminalPrivateStorage.workspace(context.applicationContext.filesDir)
            return { requestedPath ->
                WorkspaceLocalPreviewResolver.resolve(
                    requestedPath = requestedPath,
                    androidWorkspaceRoot = workspaceRoot,
                    linuxWorkspacePath = TerminalRuntime.LINUX_WORKSPACE_PATH,
                    linuxHostWorkspacePath = workspaceRoot.absolutePath,
                    projectHostPath = null,
                )
            }
        }
    }
}

private class CliMemoryHost(private val context: Context) {
    fun read(query: String, maxChars: Int): JSONObject {
        val result = AgentMemoryRepository.read(query = query, maxChars = maxChars)
        return JSONObject()
            .put("query", query)
            .put("matched_lines", result.matchedLines)
            .put("has_more", result.hasMore)
            .put("revision", result.snapshot.revision)
            .put("content", result.content)
    }

    suspend fun appendToHostMemory(input: MemoryAppendInput): JSONObject {
        if (!AgentMemoryRepository.isEnabled()) {
            return JSONObject().put("ok", false).put("code", "MEMORY_DISABLED").put("message", "记忆功能已关闭")
        }
        val tagTriples = input.tags.map { tag ->
            MemoryGraphTriple(
                source = input.topic,
                sourceType = "topic",
                relation = "tag",
                target = tag,
                targetType = "concept",
            )
        }
        val contentWithTags = if (input.tags.isEmpty()) {
            input.text
        } else {
            val suffix = input.tags.joinToString(" ") { "#$it" }
            if (input.text.length + suffix.length + 1 <= 1_200) "${input.text}\n$suffix" else input.text
        }
        val saved = NexoBackupOperations.exclusive {
            MemoryReviewRepository.open(context).writeActive(
                scope = input.scope,
                layer = input.layer,
                topic = input.topic,
                content = contentWithTags,
                evidence = input.text,
                source = "nexo_cli",
                origin = MemoryWriteOrigin.USER,
                explicitDomain = input.domain,
                extraTriples = tagTriples,
            )
        } ?: return JSONObject()
            .put("ok", false)
            .put("code", "MEMORY_NOT_SAVED")
            .put("message", "内容不符合记忆安全规则或包含敏感凭据，未写入")
        return JSONObject()
            .put("ok", true)
            .put("id", saved.id)
            .put("scope", saved.scope)
            .put("layer", saved.layer)
            .put("topic", saved.topic)
            .put("domain", saved.domain)
            .put("tags", JSONArray(input.tags))
            .put("status", saved.status)
    }
}
