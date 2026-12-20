package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.VerifiedFileDelivery
import java.io.File
import java.util.Locale
import org.json.JSONObject
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import io.github.mangi.nexo.data.repository.NexoArtifactLedger

/** File mutation, receipt capture and bus registration share the existing delivery lock. */
class WorkspaceFileDelivery(
    private val run: RunWorkspaceArtifacts,
    private val delivery: VerifiedFileDelivery,
    private val computeGuestPath: (File, File, File) -> String?,
    private val requiredPath: (JSONObject) -> String,
) {
    fun execute(call: AgentToolProtocol.ToolCall, args: JSONObject, action: () -> String): String {
        if (call.name in setOf("write_file", "edit_file", "move_file", "copy_file", "delete_file")) {
            return delivery.locked(args.optString("destination").ifBlank { args.optString("path") }) {
                captureFile(call, args, action())
            }
        }
        return captureFile(call, args, action())
    }

    private fun captureFile(call: AgentToolProtocol.ToolCall, args: JSONObject, rawResult: String): String {
        val isLinux = args.optString("environment", "android").equals("linux", ignoreCase = true)
        val wrapped = run.capture.fileResult(
            run.context,
            call,
            rawResult,
            run.artifactSubjectType,
            run.artifactSubjectId,
            isLinux.takeIf { it }?.let { WorkspaceLayout.LINUX_WORKSPACE_PATH to run.mountedPath },
            linuxRootfsPath = if (isLinux) run.linuxRootfs() else null,
        )
        registerFileToolBusHandleIfPresent(call.name, args, wrapped)
        return wrapped
    }

    private fun registerFileToolBusHandleIfPresent(toolName: String, args: JSONObject, wrappedJson: String) {
        val json = runCatching { JSONObject(wrappedJson) }.getOrNull() ?: return
        if (!json.optBoolean("ok", false)) return
        val runId = run.identity()?.runId?.value
        if (args.optBoolean("android_input", false)) {
            val androidPath = json.optString("android_path").ifBlank { args.optString("path") }.trim()
            if (androidPath.isNotEmpty()) {
                runCatching {
                    run.endpoints.registerAndroidAttachment(
                        bus = run.bus(),
                        hostPath = androidPath,
                        displayName = File(androidPath).name.ifBlank { androidPath },
                        runId = runId,
                        subjectType = run.artifactSubjectType.takeIf { run.artifactSubjectId != null },
                        subjectId = run.artifactSubjectId,
                    )
                }.onFailure { if (it is java.util.concurrent.CancellationException) throw it }
            }
            return
        }
        val artifactId = json.optString("artifact_id").trim()
        if (artifactId.isEmpty()) return
        val root = WorkspaceLayout.workspace(run.context.filesDir).canonicalFile
        val mountedRoot = File(run.mountedPath).canonicalFile
        val record = NexoArtifactLedger(run.context).find(artifactId) ?: return
        val candidate = delivery.inRoot(root, File(root, record.path)) ?: return
        val guestPath = computeGuestPath(candidate, root, mountedRoot)
        runCatching {
            run.endpoints.registerWorkspaceFile(
                bus = run.bus(),
                hostPath = candidate.absolutePath,
                guestPath = guestPath,
                label = candidate.name,
                runId = runId,
                subjectType = run.artifactSubjectType.takeIf { run.artifactSubjectId != null },
                subjectId = run.artifactSubjectId,
                metadata = mapOf("artifactId" to artifactId, "source" to toolName),
                workspaceRoot = mountedRoot.absolutePath,
            )
        }.onFailure { if (it is java.util.concurrent.CancellationException) throw it }
    }

    fun deliverFile(toolCall: AgentToolProtocol.ToolCall, args: JSONObject): String {
        val owner = run.identity()
            ?: return JSONObject().put("ok", false).put("code", "RUN_CONTEXT_REQUIRED").put("message", "当前没有可记录的运行上下文").toString()
        val root = WorkspaceLayout.workspace(run.context.filesDir).canonicalFile
        val mountedRoot = File(run.mountedPath).canonicalFile
        val raw = requiredPath(args)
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
        val checked = delivery.register(run.context, candidate,
            VerifiedFileDelivery.Owner(owner.runId.value, owner.projectId, run.artifactSubjectType.takeIf { run.artifactSubjectId != null }, run.artifactSubjectId),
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
            val snapshot = NexoArtifactLedger(run.context)
                .find(checked.getString("artifact_id")) ?: return@runCatching
            val file = File(root, snapshot.path)
            val handle = run.endpoints.registerWorkspaceFile(
                bus = run.bus(), hostPath = file.absolutePath,
                guestPath = guestPath, label = snapshot.label,
                runId = owner.runId.value, subjectType = snapshot.subjectType, subjectId = snapshot.subjectId,
                mimeType = snapshot.mediaType, sizeBytes = snapshot.sizeBytes,
                metadata = mapOf("artifactId" to snapshot.id, "source" to toolCall.name),
                workspaceRoot = mountedRoot.absolutePath,
            )
            checked.put("handle_id", handle.id)
        }.onFailure { if (it is java.util.concurrent.CancellationException) throw it }
        return checked.toString()
    }

}

internal fun resolveDeliverCandidate(
    raw: String,
    environment: String,
    sharedWorkspaceRoot: File,
    mountedWorkspaceRoot: File,
): File? {
    val linuxWsPrefix = WorkspaceLayout.LINUX_WORKSPACE_PATH.trimEnd('/')
    val inputsPrefix = WorkspaceLayout.LINUX_INPUTS_PATH.trimEnd('/')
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
