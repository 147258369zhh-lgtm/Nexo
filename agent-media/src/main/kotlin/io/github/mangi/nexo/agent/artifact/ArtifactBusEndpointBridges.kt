package io.github.mangi.nexo.agent.artifact

import android.content.Context
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.data.repository.NexoArtifactLedger
import io.github.mangi.nexo.data.repository.SubjectFileStore
import io.github.mangi.nexo.data.repository.verifiedLocalArtifact
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import java.util.concurrent.CancellationException
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactFilter
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleIds
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactInspectionMethod
import java.io.File
import java.security.MessageDigest

/**
 * 跨运行时端点桥接工具：把终端文件/守护端口、浏览器标签页/下载文件、插件页面、
 * Android 附件统一投影到 [ArtifactBus]，不向 `data/` 反向引入 `agent/` 依赖。
 */
object ArtifactBusEndpointBridges {
    private val URL_LOOPBACK_REGEX = Regex(
        """https?://(?:127\.0\.0\.1|localhost|0\.0\.0\.0|\[::1\]|\[::\]):(\d{2,5})(/[^\s'"`<>)]*)?""",
        RegexOption.IGNORE_CASE,
    )
    private val HOST_PORT_LISTEN_REGEX = Regex(
        """(?:listening\s+on|serving\s+http\s+on|running\s+on|bound\s+to)\s+(?:https?://)?(?:127\.0\.0\.1|localhost|0\.0\.0\.0|\[::1\]|\*)?(?::|\s+port\s+)(\d{2,5})\b""",
        RegexOption.IGNORE_CASE,
    )

    fun registerWorkspaceFile(
        bus: ArtifactBus = NexoArtifactBus.shared,
        hostPath: String,
        guestPath: String? = null,
        label: String? = null,
        runId: String? = null,
        subjectType: String? = null,
        subjectId: String? = null,
        mimeType: String? = null,
        sizeBytes: Long? = null,
        metadata: Map<String, String> = emptyMap(),
        workspaceRoot: String = TerminalRuntime.userWorkspacePath,
    ): ArtifactHandle {
        val resolvedGuest = guestPath ?: mapHostToWorkspaceGuestPath(hostPath, workspaceRoot)
        val file = File(hostPath)
        val effectiveLabel = label?.takeIf(String::isNotBlank) ?: file.name.ifBlank { "workspace-file" }
        val handle = ArtifactHandle(
            id = ArtifactHandleIds.format(ArtifactHandleKind.WORKSPACE_FILE, stableDigestId(resolvedGuest ?: hostPath)),
            kind = ArtifactHandleKind.WORKSPACE_FILE,
            label = effectiveLabel,
            runId = runId,
            subjectType = subjectType,
            subjectId = subjectId,
            uriOrPath = resolvedGuest ?: hostPath,
            hostPath = hostPath,
            guestPath = resolvedGuest,
            mimeType = mimeType,
            sizeBytes = sizeBytes ?: file.takeIf(File::isFile)?.length(),
            preferredInspection = ArtifactInspectionMethod.STRUCTURED_TEXT,
            metadata = metadata,
        )
        return bus.register(handle)
    }

    fun registerAndroidAttachment(
        bus: ArtifactBus = NexoArtifactBus.shared,
        hostPath: String,
        displayName: String,
        runId: String? = null,
        subjectType: String? = null,
        subjectId: String? = null,
        mimeType: String? = null,
        sizeBytes: Long? = null,
        userWorkspaceRoot: String = TerminalRuntime.userWorkspacePath,
    ): ArtifactHandle {
        val guestPath = mapHostToInputsGuestPath(hostPath, userWorkspaceRoot)
        val handle = ArtifactHandle(
            id = ArtifactHandleIds.format(ArtifactHandleKind.ANDROID_ATTACHMENT, stableDigestId(hostPath)),
            kind = ArtifactHandleKind.ANDROID_ATTACHMENT,
            label = displayName.ifBlank { File(hostPath).name.ifBlank { "attachment" } },
            runId = runId,
            subjectType = subjectType,
            subjectId = subjectId,
            uriOrPath = hostPath,
            hostPath = hostPath,
            guestPath = guestPath,
            mimeType = mimeType,
            sizeBytes = sizeBytes ?: File(hostPath).takeIf(File::isFile)?.length(),
            preferredInspection = ArtifactInspectionMethod.STRUCTURED_TEXT,
            metadata = mapOf("source" to "android_attachment"),
        )
        return bus.register(handle)
    }

    /** Registers all Android attachment paths attached to the current run on [bus]. */
    fun registerRunAttachments(
        attachedPaths: Collection<String>,
        runId: String? = null,
        subjectType: String? = null,
        subjectId: String? = null,
        bus: ArtifactBus = NexoArtifactBus.shared,
        userWorkspaceRoot: String = TerminalRuntime.userWorkspacePath,
    ): List<ArtifactHandle> = attachedPaths
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.contains("://") }
        .distinct()
        .map { path ->
            registerAndroidAttachment(
                bus = bus,
                hostPath = path,
                displayName = File(path).name.ifBlank { path },
                runId = runId,
                subjectType = subjectType,
                subjectId = subjectId,
                userWorkspaceRoot = userWorkspaceRoot,
            )
        }

    /**
     * Resolves either a canonical `nexo-handle://...` URI or a legacy `artifact-...` ledger ID
     * (via bus metadata first, falling back to [NexoArtifactLedger] when [context] is available).
     */
    fun resolveHandleByIdOrLegacyArtifactId(
        bus: ArtifactBus = NexoArtifactBus.shared,
        rawId: String,
        context: Context? = null,
    ): ArtifactHandle? {
        val trimmed = rawId.trim()
        if (trimmed.isEmpty()) return null
        bus.get(trimmed)?.let { return it }
        val byMetadata = bus.list(ArtifactFilter(query = trimmed, limit = ArtifactFilter.MAX_LIMIT))
            .firstOrNull { handle ->
                handle.metadata["artifactId"] == trimmed || handle.id.endsWith("/$trimmed")
            }
        if (byMetadata != null) return byMetadata
        val ctx = context ?: return null
        val record = try {
            NexoArtifactLedger(ctx).find(trimmed)
        } catch (failure: Exception) {
            if (failure is RunStopSignal || failure is CancellationException || failure is InterruptedException) throw failure
            null
        } ?: return null
        val workspaceRoot = TerminalPrivateStorage.workspace(ctx.filesDir).canonicalFile
        val hostFile = verifiedLocalArtifact(record, workspaceRoot) ?: return null
        return registerWorkspaceFile(
            bus = bus,
            hostPath = hostFile.absolutePath,
            label = record.label,
            runId = record.runId,
            subjectType = record.subjectType,
            subjectId = record.subjectId,
            mimeType = record.mediaType,
            sizeBytes = record.sizeBytes,
            metadata = mapOf("artifactId" to record.id, "source" to "ledger_lookup"),
            workspaceRoot = workspaceRoot.absolutePath,
        )
    }

    /**
     * 从 `terminal_daemon` 启动命令或日志尾部提取本机监听端口，注册 `LOCAL_PORT` 句柄。
     */
    fun detectAndRegisterLocalPorts(
        bus: ArtifactBus = NexoArtifactBus.shared,
        text: String,
        taskId: String? = null,
        runId: String? = null,
    ): List<ArtifactHandle> {
        if (text.isBlank()) return emptyList()
        val discovered = linkedMapOf<Int, String>()
        URL_LOOPBACK_REGEX.findAll(text).forEach { match ->
            val port = match.groupValues[1].toIntOrNull() ?: return@forEach
            if (port in 1024..65535) {
                val path = match.groupValues.getOrNull(2).orEmpty()
                discovered.putIfAbsent(port, "http://127.0.0.1:$port$path")
            }
        }
        HOST_PORT_LISTEN_REGEX.findAll(text).forEach { match ->
            val port = match.groupValues[1].toIntOrNull() ?: return@forEach
            if (port in 1024..65535) {
                discovered.putIfAbsent(port, "http://127.0.0.1:$port")
            }
        }
        return discovered.map { (port, url) ->
            val metadata = buildMap {
                put("port", port.toString())
                put("host", "127.0.0.1")
                if (!taskId.isNullOrBlank()) put("daemonTaskId", taskId)
            }
            bus.register(
                ArtifactHandle(
                    id = ArtifactHandleIds.format(ArtifactHandleKind.LOCAL_PORT, "port-$port"),
                    kind = ArtifactHandleKind.LOCAL_PORT,
                    label = "Local server :$port",
                    runId = runId,
                    uriOrPath = url,
                    preferredInspection = ArtifactInspectionMethod.HTTP_PROBE,
                    metadata = metadata,
                ),
            )
        }
    }

    fun registerBrowserTab(
        bus: ArtifactBus = NexoArtifactBus.shared,
        sessionKey: String,
        tabId: String,
        url: String,
        title: String,
        runId: String? = null,
    ): ArtifactHandle {
        val rawId = "${sessionKey.take(24)}-$tabId"
        return bus.register(
            ArtifactHandle(
                id = ArtifactHandleIds.format(ArtifactHandleKind.BROWSER_TAB, rawId),
                kind = ArtifactHandleKind.BROWSER_TAB,
                label = title.ifBlank { url.ifBlank { tabId } },
                runId = runId,
                uriOrPath = url.ifBlank { "about:blank" },
                preferredInspection = ArtifactInspectionMethod.DOM_AND_CONSOLE,
                metadata = mapOf(
                    "sessionKey" to sessionKey,
                    "tabId" to tabId,
                ),
            ),
        )
    }

    fun registerBrowserDownload(
        bus: ArtifactBus = NexoArtifactBus.shared,
        hostPath: String,
        fileName: String,
        sourceUrl: String,
        mimeType: String? = null,
        sizeBytes: Long? = null,
        runId: String? = null,
        workspaceRoot: String = TerminalRuntime.userWorkspacePath,
    ): ArtifactHandle = registerWorkspaceFile(
        bus = bus,
        hostPath = hostPath,
        label = fileName,
        runId = runId,
        mimeType = mimeType,
        sizeBytes = sizeBytes,
        metadata = mapOf(
            "source" to "browser_download",
            "sourceUrl" to sourceUrl,
        ),
        workspaceRoot = workspaceRoot,
    )

    fun registerPluginPage(
        bus: ArtifactBus = NexoArtifactBus.shared,
        pluginId: String,
        pageRoute: String,
        title: String,
        runId: String? = null,
    ): ArtifactHandle = bus.register(
        ArtifactHandle(
            id = ArtifactHandleIds.format(ArtifactHandleKind.PLUGIN_PAGE, "${pluginId}-${stableDigestId(pageRoute)}"),
            kind = ArtifactHandleKind.PLUGIN_PAGE,
            label = title.ifBlank { "$pluginId:$pageRoute" },
            runId = runId,
            uriOrPath = pageRoute.ifBlank { "plugin://$pluginId" },
            preferredInspection = ArtifactInspectionMethod.PLUGIN_INSPECTOR,
            metadata = mapOf("pluginId" to pluginId, "route" to pageRoute),
        ),
    )

    /** 按需只读投影会话附件与工作区已验证制品到总线（零 `data -> agent` 依赖）。 */
    suspend fun projectSubjectFiles(
        store: SubjectFileStore,
        context: Context,
        bus: ArtifactBus = NexoArtifactBus.shared,
        subjectType: String,
        subjectId: String,
        runId: String? = null,
    ): List<ArtifactHandle> {
        val items = store.files(context, subjectType, subjectId)
        val workspaceRoot = TerminalPrivateStorage.workspace(context.filesDir).canonicalFile
        return items.filter { it.readable && !it.directory }.mapNotNull { item ->
            val record = item.artifact
            val path = when (record.location) {
                "content" -> record.path.takeIf(String::isNotBlank)
                else -> verifiedLocalArtifact(record, workspaceRoot)?.absolutePath
            } ?: return@mapNotNull null
            if (item.input) {
                registerAndroidAttachment(
                    bus = bus,
                    hostPath = path,
                    displayName = item.artifact.label,
                    userWorkspaceRoot = workspaceRoot.absolutePath,
                    runId = runId,
                    subjectType = subjectType,
                    subjectId = subjectId,
                    mimeType = item.artifact.mediaType,
                    sizeBytes = item.artifact.sizeBytes,
                )
            } else {
                registerWorkspaceFile(
                    bus = bus,
                    hostPath = path,
                    label = item.artifact.label,
                    workspaceRoot = workspaceRoot.absolutePath,
                    runId = runId,
                    subjectType = subjectType,
                    subjectId = subjectId,
                    mimeType = item.artifact.mediaType,
                    sizeBytes = item.artifact.sizeBytes,
                    metadata = mapOf("source" to item.source),
                )
            }
        }
    }

    private fun mapHostToWorkspaceGuestPath(hostPath: String, workspaceRoot: String): String? =
        guestPath(hostPath, workspaceRoot, TerminalRuntime.LINUX_WORKSPACE_PATH)

    internal fun mapHostToInputsGuestPath(hostPath: String, workspaceRoot: String): String? =
        guestPath(hostPath, workspaceRoot, TerminalRuntime.LINUX_INPUTS_PATH)

    private fun guestPath(hostPath: String, workspaceRoot: String, guestRoot: String): String? {
        val root = runCatching { File(workspaceRoot).canonicalFile }.getOrNull() ?: return null
        val target = runCatching { File(hostPath).canonicalFile }.getOrNull() ?: return null
        if (!target.toPath().startsWith(root.toPath())) return null
        if (root == target) return guestRoot
        return "$guestRoot/${target.relativeTo(root).invariantSeparatorsPath}"
    }

    private fun stableDigestId(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.take(8).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
