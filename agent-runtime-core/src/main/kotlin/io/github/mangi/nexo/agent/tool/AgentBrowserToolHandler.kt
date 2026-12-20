package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.browser.webViewAssetMimeType
import android.content.Context
import androidx.core.content.FileProvider
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.browser.BrowserLocalPreviewFile
import io.github.mangi.nexo.agent.browser.BrowserLocalPreviewPolicy
import io.github.mangi.nexo.agent.browser.BrowserLocalPreviewResolver
import io.github.mangi.nexo.agent.browser.BrowserToolResult
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

object WorkspaceLocalPreviewResolver {
    private const val MAX_PREVIEW_BYTES = 8 * 1024 * 1024L

    fun resolve(
        requestedPath: String,
        androidWorkspaceRoot: File,
        linuxWorkspacePath: String,
        linuxHostWorkspacePath: String,
        projectHostPath: String?,
    ): BrowserLocalPreviewFile? {
        val raw = requestedPath.trim()
        if (raw.isEmpty() || BrowserLocalPreviewPolicy.splitBaseAndEntry(raw) == null) return null
        val allowedRoots = buildList {
            add(androidWorkspaceRoot.canonicalFile)
            linuxHostWorkspacePath.takeIf(String::isNotBlank)?.let { add(File(it).canonicalFile) }
            projectHostPath?.takeIf(String::isNotBlank)?.let { add(File(it).canonicalFile) }
        }.distinct()

        val candidates = buildList {
            val cleanLinuxRoot = linuxWorkspacePath.trimEnd('/')
            if (cleanLinuxRoot.isNotEmpty() && linuxHostWorkspacePath.isNotBlank()) {
                when {
                    raw == cleanLinuxRoot -> add(File(linuxHostWorkspacePath))
                    raw.startsWith("$cleanLinuxRoot/") -> add(
                        File(linuxHostWorkspacePath, raw.removePrefix("$cleanLinuxRoot/")),
                    )
                }
            }
            val cleanInputsRoot = TerminalRuntime.LINUX_INPUTS_PATH.trimEnd('/')
            when {
                raw == cleanInputsRoot -> add(androidWorkspaceRoot)
                raw.startsWith("$cleanInputsRoot/") -> add(
                    File(androidWorkspaceRoot, raw.removePrefix("$cleanInputsRoot/")),
                )
            }
            val direct = File(raw)
            if (direct.isAbsolute) {
                add(direct)
            } else {
                projectHostPath?.takeIf(String::isNotBlank)?.let { add(File(it, raw)) }
                linuxHostWorkspacePath.takeIf(String::isNotBlank)?.let { add(File(it, raw)) }
                add(File(androidWorkspaceRoot, raw))
            }
        }

        for (candidate in candidates) {
            if (Files.isSymbolicLink(candidate.toPath())) continue
            val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: continue
            val inAllowedRoot = allowedRoots.any { root ->
                canonical != root && canonical.toPath().startsWith(root.toPath())
            }
            if (!inAllowedRoot) continue
            if (!canonical.isFile || Files.isSymbolicLink(canonical.toPath())) continue
            val length = canonical.length()
            if (length <= 0L || length > MAX_PREVIEW_BYTES) continue
            val bytes = try {
                Files.newInputStream(canonical.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS).use {
                    it.readNBytes(MAX_PREVIEW_BYTES.toInt() + 1)
                }
            } catch (_: java.io.IOException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
            if (bytes.isEmpty() || bytes.size > MAX_PREVIEW_BYTES) continue
            return BrowserLocalPreviewFile(
                mimeType = webViewAssetMimeType(canonical.name),
                bytes = bytes,
            )
        }
        return null
    }
}

/** Binds workspace download/upload roots & ArtifactBus callbacks on an [AgentBrowserSession]. */
object BrowserSessionArtifactWiring {
    fun executeBound(
        context: Context,
        session: AgentBrowserSession,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit,
        localPreviewResolver: BrowserLocalPreviewResolver?,
        extraAllowedRoots: List<File> = emptyList(),
        bus: ArtifactBus = NexoArtifactBus.shared,
    ): BrowserToolResult {
        val workspaceRoot = TerminalPrivateStorage.workspace(context.filesDir)
        session.setWorkspaceRootDir(workspaceRoot)
        session.setDownloadRootDir(File(workspaceRoot, "downloads"))
        session.setAllowedUploadRoots((listOf(workspaceRoot) + extraAllowedRoots).distinct())
        session.setUploadUriProvider { file ->
            runCatching { FileProvider.getUriForFile(context, "${context.packageName}.files", file) }.getOrNull()
        }
        session.setOnDownloadCompletedListener { record ->
            if (record.status.equals("completed", ignoreCase = true) && record.filePath.isNotBlank()) {
                ArtifactBusEndpointBridges.registerBrowserDownload(
                    bus = bus,
                    hostPath = record.filePath,
                    fileName = record.fileName,
                    sourceUrl = record.url,
                    mimeType = record.mimeType.takeIf(String::isNotBlank),
                    sizeBytes = record.sizeBytes.takeIf { it >= 0L },
                    runId = runId,
                    workspaceRoot = workspaceRoot.absolutePath,
                )
            }
        }
        return session.execute(context, args, runId, toolCallId, checkCancellation, localPreviewResolver)
    }
}

/** Executes the browser session and adapts its content/images to the model tool result. */
class AgentBrowserToolHandler(
    private val context: Context,
    private val enabled: () -> Boolean,
    private val executeBrowser: (Context, JSONObject, String, String, () -> Unit, BrowserLocalPreviewResolver?) -> BrowserToolResult,
    private val runId: String,
    private val checkCancellation: () -> Unit,
    private val localPreviewResolver: BrowserLocalPreviewResolver? = null,
    private val otpVault: OtpPlaceholderVault = OtpPlaceholderVault.Default,
    private val artifactBus: ArtifactBus = NexoArtifactBus.shared,
    private val otpRunIdProvider: () -> String = { runId },
) {
    constructor(
        context: Context,
        enabled: () -> Boolean,
        executeBrowser: (Context, JSONObject, String, String, () -> Unit) -> BrowserToolResult,
        runId: String,
        checkCancellation: () -> Unit,
    ) : this(
        context = context,
        enabled = enabled,
        executeBrowser = { ctx, args, rId, tcId, cancel, _ -> executeBrowser(ctx, args, rId, tcId, cancel) },
        runId = runId,
        checkCancellation = checkCancellation,
        localPreviewResolver = null,
    )
    fun execute(args: JSONObject, toolCallId: String): AgentToolProtocol.ToolResult {
        if (!enabled()) {
            return AgentToolProtocol.ToolResult(
                JSONObject().put("ok", false).put("code", "BROWSER_TOOLS_DISABLED")
                    .put("message", "请先启用网页浏览工具").toString(),
            )
        }
        val resolvedArgs = resolveArtifactHandleArguments(args)
        val isTypeAction = resolvedArgs.optString("action").trim().equals("type", ignoreCase = true)
        val rawText = if (isTypeAction) resolvedArgs.optString("text") else ""
        val otpRunKey = SmsCodeResult.runKey(otpRunIdProvider())
        val resolution = otpVault.resolveForKeystroke(otpRunKey, rawText)
        if (resolution.expiredPlaceholders.isNotEmpty()) {
            return AgentToolProtocol.ToolResult(
                JSONObject().put("ok", false).put("code", "OTP_PLACEHOLDER_EXPIRED")
                    .put("message", "验证码占位符已过期或不存在，请重新调用 read_sms_code 获取最新验证码").toString(),
            )
        }
        val effectiveArgs = if (resolution.containedOtpPlaceholder) {
            JSONObject(resolvedArgs.toString()).put("text", resolution.resolvedText)
        } else resolvedArgs
        val result = executeBrowser(context, effectiveArgs, runId, toolCallId, checkCancellation, localPreviewResolver)
        registerTabHandleIfPresent(effectiveArgs.optString("action"), result.content, otpRunKey)
        // Subsequent DOM reads may echo a code after the original type action has finished.
        val safeContent = otpVault.redactForPersistence(resolution.redactEcho(result.content), otpRunKey)
        return AgentToolProtocol.ToolResult(
            content = safeContent,
            images = result.images.map { image ->
                AgentToolProtocol.ModelImage(
                    reference = image.dataUrl,
                    mimeType = image.mimeType,
                    bytes = image.bytes,
                    width = image.width,
                    height = image.height,
                    source = "agent_browser",
                    preserveOriginal = true,
                )
            },
        )
    }

    private fun resolveArtifactHandleArguments(args: JSONObject): JSONObject {
        val rawId = args.optString("handle_id").trim().ifEmpty { args.optString("artifact_id").trim() }
        if (rawId.isEmpty()) return args
        val handle = ArtifactBusEndpointBridges.resolveHandleByIdOrLegacyArtifactId(
            bus = artifactBus,
            rawId = rawId,
            context = context,
        ) ?: return args
        val action = args.optString("action").trim().lowercase()
        val copy = JSONObject(args.toString())
        when (action) {
            "preview_file", "upload_file" -> {
                if (copy.optString("path").isBlank()) {
                    val resolvedPath = handle.hostPath ?: handle.guestPath ?: handle.uriOrPath
                    copy.put("path", resolvedPath)
                }
            }
            "navigate", "tab_new" -> {
                if (copy.optString("url").isBlank()) {
                    val route = artifactBus.resolveForTarget(handle.id, ArtifactHandleKind.BROWSER_TAB)
                    val targetUrl = route?.targetUriOrPath ?: handle.uriOrPath
                    copy.put("url", targetUrl)
                }
            }
        }
        return copy
    }

    private fun registerTabHandleIfPresent(action: String, content: String, otpRunKey: String) {
        if (action.trim().lowercase() !in setOf("navigate", "preview_file", "inspect", "tab_new", "tab_switch", "switch_frame")) return
        val json = runCatching { JSONObject(content) }.getOrNull() ?: return
        if (!json.optBoolean("ok", false)) return
        val url = json.optString("url").trim()
        if (url.isEmpty()) return
        val tabId = json.optString("tab_id").ifBlank { json.optString("active_tab_id").ifBlank { "tab_1" } }
        val title = json.optString("title").trim()
        ArtifactBusEndpointBridges.registerBrowserTab(
            bus = artifactBus,
            sessionKey = runId,
            tabId = tabId,
            url = otpVault.redactForPersistence(url, otpRunKey),
            title = otpVault.redactForPersistence(title, otpRunKey),
            runId = runId,
        )
    }

    companion object {
        /** Exposes a tab-aware concurrency key so independent browser tabs can execute in parallel. */
        fun concurrencyKeyFor(args: JSONObject): String {
            val action = args.optString("action").trim().lowercase()
            if (action in setOf(
                    "tab_list", "tab_new", "tab_switch", "tab_close", "open_for_user",
                    "profile_save", "profile_switch", "profile_list", "profile_delete", "export_cookies",
                )
            ) {
                return "browser.registry"
            }
            val tabId = args.optString("tab_id").trim()
            return if (tabId.isNotEmpty()) "browser.tab.$tabId" else "browser.active"
        }
    }
}
