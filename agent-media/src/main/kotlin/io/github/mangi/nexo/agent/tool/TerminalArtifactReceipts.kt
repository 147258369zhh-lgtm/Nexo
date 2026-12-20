package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.RunArtifactCapture
import java.io.File
import io.github.mangi.nexo.agent.artifact.SubjectArtifactProjection
import org.json.JSONObject
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout
import io.github.mangi.nexo.data.repository.SubjectFileStore

/** Captures only the current command's outputs and projects the subject once per run. */
class TerminalArtifactReceipts(
    private val run: RunWorkspaceArtifacts,
    private val projectPath: String?,
    private val attachedAndroidPaths: Set<String>,
    private val subjectFiles: () -> SubjectFileStore,
) {
    private val subjectProjection = SubjectArtifactProjection()

    suspend fun ensureSubjectArtifactsProjected() {
        subjectProjection.ensureProjected {
            val runId = run.identity()?.runId?.value
            if (attachedAndroidPaths.isNotEmpty()) {
                run.endpoints.registerRunAttachments(
                    attachedPaths = attachedAndroidPaths,
                    runId = runId,
                    subjectType = run.artifactSubjectType.takeIf { run.artifactSubjectId != null },
                    subjectId = run.artifactSubjectId,
                    bus = run.bus(),
                )
            }
            val subjectType = run.artifactSubjectType?.takeIf(String::isNotBlank) ?: return@ensureProjected
            val subjectId = run.artifactSubjectId?.takeIf(String::isNotBlank) ?: return@ensureProjected
            run.endpoints.projectSubjectFiles(
                store = subjectFiles(),
                context = run.context,
                bus = run.bus(),
                subjectType = subjectType,
                subjectId = subjectId,
                runId = runId,
            )
        }
    }

    fun execute(call: AgentToolProtocol.ToolCall, args: JSONObject, command: () -> String): String {
        val name = call.name
        val roots = terminalScanRoots()
        val startedAt = System.currentTimeMillis()
        val snapshot = if (
            (name == "terminal" && args.optString("action", "exec") == "exec") ||
            (name == "terminal_job" && args.optString("action") == "start")
        ) {
            run.capture.snapshotTerminalRoots(roots)
        } else null
        val output = command()
        if (name == "terminal_daemon") {
            val runId = run.identity()?.runId?.value
            val taskId = runCatching { JSONObject(output).optString("task_id").ifBlank { args.optString("task_id") } }.getOrNull()
            run.endpoints.detectAndRegisterLocalPorts(
                bus = run.bus(),
                text = listOf(args.optString("command"), output).joinToString("\n"),
                taskId = taskId?.takeIf(String::isNotBlank),
                runId = runId,
            )
        }
        val captured = run.capture.terminalResult(name, args, output, startedAt, roots, snapshot)
        return run.capture.autoRegisterTerminalFiles(
            context = run.context,
            call = call,
            wrappedRaw = captured,
            roots = roots,
            subjectType = run.artifactSubjectType,
            subjectId = run.artifactSubjectId,
        )
    }

    private fun terminalScanRoots(): List<RunArtifactCapture.TerminalScanRoot> = buildList {
        run.identity()?.runId?.value?.let { id ->
            val relative = WorkspaceLayout.outputRelative(id)
            add(RunArtifactCapture.TerminalScanRoot("linux", File(run.mountedPath, relative),
                "${WorkspaceLayout.LINUX_WORKSPACE_PATH}/$relative", ownedByRun = id))
        }
        val workspace = WorkspaceLayout.workspace(run.context.filesDir)
        add(RunArtifactCapture.TerminalScanRoot("android", workspace,
            workspace.absolutePath.takeIf { projectPath != null }))
        projectPath?.takeIf(String::isNotBlank)?.let {
            add(RunArtifactCapture.TerminalScanRoot("android", File(it), it))
        }
        run.mountedPath.takeIf(String::isNotBlank)?.let {
            add(RunArtifactCapture.TerminalScanRoot("linux", File(it), WorkspaceLayout.LINUX_WORKSPACE_PATH))
        }
        val rootfsPath = run.linuxRootfs()
        if (!rootfsPath.isNullOrBlank()) {
            val rootfs = File(rootfsPath)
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
}
