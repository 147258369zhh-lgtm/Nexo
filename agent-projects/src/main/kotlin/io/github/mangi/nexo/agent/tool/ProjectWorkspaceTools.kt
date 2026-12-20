package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.fork.projects.ProjectWorkspace
import java.io.File
import org.json.JSONObject
import io.github.zhh_lgtm.nexo.workspace.files.WorkspaceLayout

class ProjectWorkspaceTools(
    private val projectWorkspace: ProjectWorkspace?,
    private val runId: () -> String?,
) {
    fun computeGuestPath(candidate: File, sharedWorkspaceRoot: File, mountedWorkspaceRoot: File): String? {
        projectWorkspace?.guestPathFor(candidate)?.let { return it }
        return ProjectWorkspace.resolveGuestPath(
            hostFile = candidate,
            mountedWorkspaceRoot = mountedWorkspaceRoot,
            guestMountRoot = WorkspaceLayout.LINUX_WORKSPACE_PATH,
            fallbackInputsRoot = sharedWorkspaceRoot,
            inputsGuestRoot = WorkspaceLayout.LINUX_INPUTS_PATH,
        )
    }

    fun execute(name: String, callId: String, args: JSONObject): String {
        val workspace = projectWorkspace ?: return JSONObject().put("ok", false).put("code", "NO_PROJECT_WORKSPACE").toString()
        workspace.ensurePrepared()
        if (name == "project_workspace_status") {
            return workspace.status(args.optInt("offset", 0), args.optInt("limit", 50)).toString()
        }
        val paths = args.getJSONArray("paths")
        return workspace.publish(
            (0 until paths.length()).map(paths::getString), args.getString("change_fingerprint"),
            "${runId()}:" + callId,
        ).toString()
    }
}
