package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.artifact.ArtifactBusEndpointBridges
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentTerminalToolCatalog
import io.github.mangi.nexo.agent.model.AgentFileToolCatalog
import io.github.mangi.nexo.agent.terminal.OnDeviceWorkspaceRead
import io.github.mangi.nexo.agent.terminal.RootShellTerminalController
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.agent.terminal.TerminalTaskOutput
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import io.github.mangi.nexo.data.repository.VerifiedFileDelivery
import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import io.github.mangi.nexo.fork.projects.ProjectWorkspace
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import java.io.File
import java.util.Locale
import io.github.mangi.nexo.data.repository.SubjectFilesRepository
import io.github.mangi.nexo.agent.artifact.SubjectArtifactProjection
import org.json.JSONObject

/** Executes terminal and workspace tools through the controller selected for this run. */
internal class AgentTerminalFileToolDispatcher(
    private val context: Context,
    private val enabled: () -> Boolean,
    private val terminalController: RootShellTerminalController,
    private val terminalContext: TerminalExecutionContext,
    private val projectWorkspace: ProjectWorkspace?,
    private val artifactSubjectType: String?,
    private val artifactSubjectId: String?,
    private val checkRoot: suspend () -> String,
) {
    private val subjectProjection = SubjectArtifactProjection()

    suspend fun execute(call: AgentToolProtocol.ToolCall, args: JSONObject): AgentToolProtocol.ToolResult {
        if (!enabled()) return AgentToolProtocol.ToolResult(terminalToolsDisabled())
        ensureSubjectArtifactsProjected()
        if (call.name == "download_media") {
            return AgentMediaDownloadTool.execute(context, call, args, artifactSubjectType, artifactSubjectId)
        }
        val raw = when {
            call.name == "deliver_file" -> deliverFile(call, args)
            call.name in AgentTerminalToolCatalog.names -> executeTerminal(call, args)
            call.name in setOf("write_file", "edit_file", "move_file", "copy_file") ->
                VerifiedFileDelivery.locked(args.optString("destination").ifBlank { args.optString("path") }) {
                    executeFile(call, args)
                }
            call.name in AgentFileToolCatalog.names -> executeFile(call, args)
            call.name == "project_workspace_status" || call.name == "project_workspace_publish" -> projectTool(call, args)
            else -> return AgentToolProtocol.ToolResult(unknownTool(call.name))
        }
        val references = if (call.name == "terminal") runCatching {
            val payload = JSONObject(raw)
            val files = payload.optJSONArray("generated_files")
            (0 until (files?.length() ?: 0)).mapNotNull { index ->
                val item = files!!.getJSONObject(index)
                if (!item.optBoolean("delivery_verified") || !item.optBoolean("subject_verified")) null
                else RunArtifactReference(item.getString("artifact_id"), item.getString("label"), item.optString("mime_type"))
            }
        }.getOrDefault(emptyList()) else emptyList()
        return AgentToolProtocol.ToolResult(raw, artifacts = references)
    }

    private suspend fun executeTerminal(call: AgentToolProtocol.ToolCall, args: JSONObject): String {
        val name = call.name
        if (name == "terminal" && args.optString("action").equals("check_root", ignoreCase = true)) {
            return checkRoot()
        }
        if (name == "terminal" && args.optString("action", "exec") in setOf("open", "exec") ||
            name != "terminal" && args.optString("action") == "start") {
            projectWorkspace?.ensurePrepared()
        }
        val roots = terminalScanRoots()
        val startedAt = System.currentTimeMillis()
        val snapshot = if (
            (name == "terminal" && args.optString("action", "exec") == "exec") ||
            (name == "terminal_job" && args.optString("action") == "start")
        ) {
            RunArtifactCapture.snapshotTerminalRoots(roots)
        } else null
        val output = terminalController.executeTool(name, args)
        if (name == "terminal_daemon") {
            val runId = RuntimeInvocationScope.controller?.executionIdentity?.runId?.value
            val taskId = runCatching { JSONObject(output).optString("task_id").ifBlank { args.optString("task_id") } }.getOrNull()
            ArtifactBusEndpointBridges.detectAndRegisterLocalPorts(
                bus = NexoArtifactBus.shared,
                text = listOf(args.optString("command"), output).joinToString("\n"),
                taskId = taskId?.takeIf(String::isNotBlank),
                runId = runId,
            )
        }
        val captured = RunArtifactCapture.terminalResult(name, args, output, startedAt, roots, snapshot)
        return RunArtifactCapture.autoRegisterTerminalFiles(
            context = context,
            call = call,
            wrappedRaw = captured,
            roots = roots,
            subjectType = artifactSubjectType,
            subjectId = artifactSubjectId,
        )
    }

    private suspend fun ensureSubjectArtifactsProjected() {
        subjectProjection.ensureProjected {
            val runId = RuntimeInvocationScope.controller?.executionIdentity?.runId?.value
            if (terminalContext.attachedAndroidPaths.isNotEmpty()) {
                ArtifactBusEndpointBridges.registerRunAttachments(
                    attachedPaths = terminalContext.attachedAndroidPaths,
                    runId = runId,
                    subjectType = artifactSubjectType.takeIf { artifactSubjectId != null },
                    subjectId = artifactSubjectId,
                    bus = NexoArtifactBus.shared,
                )
            }
            val subjectType = artifactSubjectType?.takeIf(String::isNotBlank) ?: return@ensureProjected
            val subjectId = artifactSubjectId?.takeIf(String::isNotBlank) ?: return@ensureProjected
            ArtifactBusEndpointBridges.projectSubjectFiles(
                store = SubjectFilesRepository,
                context = context,
                bus = NexoArtifactBus.shared,
                subjectType = subjectType,
                subjectId = subjectId,
                runId = runId,
            )
        }
    }

    private fun executeFile(call: AgentToolProtocol.ToolCall, args: JSONObject): String {
        val rawResult = executeFileRaw(call.name, args)
        val isLinux = args.optString("environment", "android").equals("linux", ignoreCase = true)
        val wrapped = RunArtifactCapture.fileResult(
            context,
            call,
            rawResult,
            artifactSubjectType,
            artifactSubjectId,
            isLinux.takeIf { it }?.let { terminalContext.linuxWorkspacePath to terminalContext.linuxHostWorkspacePath },
            linuxRootfsPath = isLinux.takeIf { it && terminalContext.linuxReady }?.let { terminalContext.linuxRootfsPath },
        )
        registerFileToolBusHandleIfPresent(call.name, args, wrapped)
        return wrapped
    }

    private fun registerFileToolBusHandleIfPresent(toolName: String, args: JSONObject, wrappedJson: String) {
        val json = runCatching { JSONObject(wrappedJson) }.getOrNull() ?: return
        if (!json.optBoolean("ok", false)) return
        val runId = RuntimeInvocationScope.controller?.executionIdentity?.runId?.value
        if (args.optBoolean("android_input", false)) {
            val androidPath = json.optString("android_path").ifBlank { args.optString("path") }.trim()
            if (androidPath.isNotEmpty()) {
                runCatching {
                    ArtifactBusEndpointBridges.registerAndroidAttachment(
                        bus = NexoArtifactBus.shared,
                        hostPath = androidPath,
                        displayName = File(androidPath).name.ifBlank { androidPath },
                        runId = runId,
                        subjectType = artifactSubjectType.takeIf { artifactSubjectId != null },
                        subjectId = artifactSubjectId,
                    )
                }
            }
            return
        }
        val artifactId = json.optString("artifact_id").trim()
        if (artifactId.isEmpty()) return
        val root = TerminalPrivateStorage.workspace(context.filesDir).canonicalFile
        val mountedRoot = File(terminalContext.linuxHostWorkspacePath).canonicalFile
        val record = io.github.mangi.nexo.data.repository.NexoArtifactLedger(context).find(artifactId) ?: return
        val candidate = VerifiedFileDelivery.inRoot(root, File(root, record.path)) ?: return
        val guestPath = computeGuestPath(candidate, root, mountedRoot)
        runCatching {
            ArtifactBusEndpointBridges.registerWorkspaceFile(
                bus = NexoArtifactBus.shared,
                hostPath = candidate.absolutePath,
                guestPath = guestPath,
                label = candidate.name,
                runId = runId,
                subjectType = artifactSubjectType.takeIf { artifactSubjectId != null },
                subjectId = artifactSubjectId,
                metadata = mapOf("artifactId" to artifactId, "source" to toolName),
                workspaceRoot = mountedRoot.absolutePath,
            )
        }
    }

    private fun executeFileRaw(name: String, args: JSONObject): String {
        val owner = RuntimeInvocationScope.controller
        if (owner?.isOnDeviceOnly == true) {
            return OnDeviceWorkspaceRead.execute(
                context.filesDir,
                projectWorkspace?.binding?.hostPath,
                name,
                args,
                owner::throwIfCancelled,
            )
        }
        projectWorkspace?.ensurePrepared()
        return terminalController.fileTool(name, args)
    }

    private fun deliverFile(toolCall: AgentToolProtocol.ToolCall, args: JSONObject): String {
        val owner = RuntimeInvocationScope.controller?.executionIdentity
            ?: return JSONObject().put("ok", false).put("code", "RUN_CONTEXT_REQUIRED").put("message", "当前没有可记录的运行上下文").toString()
        val root = TerminalPrivateStorage.workspace(context.filesDir).canonicalFile
        val mountedRoot = File(terminalContext.linuxHostWorkspacePath).canonicalFile
        val raw = args.requiredText("path")
        val environment = args.optString("environment", "android").trim().lowercase(Locale.ROOT)
        if (environment !in setOf("android", "linux")) {
            throw InvalidToolArgumentException("environment 必须是 android 或 linux")
        }
        val candidate = resolveDeliverCandidate(
            raw = raw,
            environment = environment,
            sharedWorkspaceRoot = root,
            mountedWorkspaceRoot = mountedRoot,
        ) ?: return JSONObject().put("ok", false).put("code", "DELIVERY_AMBIGUOUS_PATH")
            .put("delivery_verified", false).put("subject_verified", false)
            .put("message", "项目和共享工作区都有同名文件，请用完整路径指定要交付的文件。").toString()

        val receipt = JSONObject().put("ok", true)
            .put("label", args.optString("label").ifBlank { candidate.name })
        val checked = VerifiedFileDelivery.register(context, candidate,
            VerifiedFileDelivery.Owner(owner.runId.value, owner.projectId, artifactSubjectType.takeIf { artifactSubjectId != null }, artifactSubjectId),
            receipt, automatic = false, explicit = true)
        if (!checked.optBoolean("delivery_verified")) {
            return checked.put("message", when (checked.optString("code")) {
                "DELIVERY_SUBJECT_MISMATCH" -> "这个文件版本属于其他会话，未交付。请确认本任务的原始输出位置。"
                "DELIVERY_OUTSIDE_WORKSPACE" -> "请确认该普通文件存在于当前工作区内，且路径未经过符号链接。"
                "DELIVERY_EMPTY", "DELIVERY_INVALID_CONTENT" -> "文件为空或格式无效，原文件已保留。"
                else -> "无法核实该文件版本或读回附件，原文件已保留。"
            }).toString()
        }
        val guestPath = computeGuestPath(candidate, root, mountedRoot)
        guestPath?.let { checked.put("guest_path", it) }
        runCatching {
            val snapshot = io.github.mangi.nexo.data.repository.NexoArtifactLedger(context)
                .find(checked.getString("artifact_id")) ?: return@runCatching
            val file = File(root, snapshot.path)
            val handle = ArtifactBusEndpointBridges.registerWorkspaceFile(
                bus = NexoArtifactBus.shared, hostPath = file.absolutePath,
                guestPath = guestPath, label = snapshot.label,
                runId = owner.runId.value, subjectType = snapshot.subjectType, subjectId = snapshot.subjectId,
                mimeType = snapshot.mediaType, sizeBytes = snapshot.sizeBytes,
                metadata = mapOf("artifactId" to snapshot.id, "source" to toolCall.name),
                workspaceRoot = mountedRoot.absolutePath,
            )
            checked.put("handle_id", handle.id)
        }
        return checked.toString()
    }

    private fun resolveDeliverCandidate(
        raw: String,
        environment: String,
        sharedWorkspaceRoot: File,
        mountedWorkspaceRoot: File,
    ): File? {
        val linuxWsPrefix = terminalContext.linuxWorkspacePath.trimEnd('/')
        val inputsPrefix = TerminalRuntime.LINUX_INPUTS_PATH.trimEnd('/')
        val file = when {
            environment == "linux" && raw == linuxWsPrefix -> mountedWorkspaceRoot
            environment == "linux" && raw.startsWith("$linuxWsPrefix/") ->
                File(mountedWorkspaceRoot, raw.removePrefix("$linuxWsPrefix/"))
            environment == "linux" && raw == inputsPrefix -> sharedWorkspaceRoot
            environment == "linux" && raw.startsWith("$inputsPrefix/") ->
                File(sharedWorkspaceRoot, raw.removePrefix("$inputsPrefix/"))
            File(raw).isAbsolute -> File(raw)
            else -> {
                val inMounted = File(mountedWorkspaceRoot, raw)
                val inShared = File(sharedWorkspaceRoot, raw)
                if (mountedWorkspaceRoot != sharedWorkspaceRoot && inMounted.exists() && inShared.exists()) return null
                if (inMounted.exists()) inMounted else inShared
            }
        }
        return file.absoluteFile
    }

    private fun computeGuestPath(candidate: File, sharedWorkspaceRoot: File, mountedWorkspaceRoot: File): String? {
        projectWorkspace?.guestPathFor(candidate)?.let { return it }
        return ProjectWorkspace.resolveGuestPath(
            hostFile = candidate,
            mountedWorkspaceRoot = mountedWorkspaceRoot,
            guestMountRoot = terminalContext.linuxWorkspacePath,
            fallbackInputsRoot = sharedWorkspaceRoot,
            inputsGuestRoot = TerminalRuntime.LINUX_INPUTS_PATH,
        )
    }

    private fun projectTool(toolCall: AgentToolProtocol.ToolCall, args: JSONObject): String {
        val workspace = projectWorkspace ?: return JSONObject().put("ok", false).put("code", "NO_PROJECT_WORKSPACE").toString()
        workspace.ensurePrepared()
        if (toolCall.name == "project_workspace_status") {
            return workspace.status(args.optInt("offset", 0), args.optInt("limit", 50)).toString()
        }
        val paths = args.getJSONArray("paths")
        return workspace.publish(
            (0 until paths.length()).map(paths::getString), args.getString("change_fingerprint"),
            "${RuntimeInvocationScope.controller?.executionIdentity?.runId?.value}:" + toolCall.id,
        ).toString()
    }

    private fun terminalScanRoots(): List<RunArtifactCapture.TerminalScanRoot> = buildList {
        RuntimeInvocationScope.controller?.executionIdentity?.runId?.value?.let { run ->
            val relative = TerminalTaskOutput.relative(run)
            add(RunArtifactCapture.TerminalScanRoot("linux", File(terminalContext.linuxHostWorkspacePath, relative),
                "${terminalContext.linuxWorkspacePath}/$relative", ownedByRun = run))
        }
        val workspace = TerminalPrivateStorage.workspace(context.filesDir)
        add(RunArtifactCapture.TerminalScanRoot("android", workspace,
            workspace.absolutePath.takeIf { projectWorkspace != null }))
        projectWorkspace?.binding?.hostPath?.takeIf(String::isNotBlank)?.let {
            add(RunArtifactCapture.TerminalScanRoot("android", File(it), it))
        }
        terminalContext.linuxHostWorkspacePath.takeIf(String::isNotBlank)?.let {
            add(RunArtifactCapture.TerminalScanRoot("linux", File(it), terminalContext.linuxWorkspacePath))
        }
        if (terminalContext.linuxReady && !terminalContext.linuxRootfsPath.isNullOrBlank()) {
            val rootfs = File(terminalContext.linuxRootfsPath)
            listOf("tmp" to "/tmp", "root" to "/root").forEach { (sub, guest) ->
                val dir = File(rootfs, sub)
                if (dir.isDirectory) {
                    add(
                        RunArtifactCapture.TerminalScanRoot(
                            environment = "linux",
                            directory = dir,
                            deliveryBasePath = guest,
                            mirrorToWorkspace = true,
                            deliverableExtensionsOnly = true,
                        ),
                    )
                }
            }
        }
    }

    private fun terminalToolsDisabled(): String = JSONObject()
        .put("ok", false).put("code", "TERMINAL_TOOLS_DISABLED").put("message", "请先启用终端/文件工具").toString()

    private fun unknownTool(name: String): String = JSONObject()
        .put("ok", false).put("code", "UNKNOWN_TOOL").put("message", "未知工具：$name").toString()

    companion object {
        val names = AgentTerminalToolCatalog.names + AgentFileToolCatalog.names +
            setOf("project_workspace_status", "project_workspace_publish")
    }
}

