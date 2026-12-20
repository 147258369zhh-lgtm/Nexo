package io.github.mangi.nexo.fork.projects

import android.content.Context
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** The run host invokes this only after tool policy and current permissions have been checked. */
class ProjectGitSession(
    context: Context,
    private val workspace: ProjectWorkspace,
    private val runner: ProjectCommandRunner,
    private val token: suspend () -> String?,
    private val enabled: () -> Boolean,
) {
    private val prefs = context.getSharedPreferences("project_git_snapshots", Context.MODE_PRIVATE)
    private val key = workspace.binding.id
    private val lock = locks[(key.hashCode() and Int.MAX_VALUE) % locks.size]

    suspend fun <T> beforeEdit(dispatch: suspend () -> T): T = lock.withLock {
        withContext(Dispatchers.IO) {
            check(enabled())
            workspace.ensurePrepared()
            if (gitDirectory().exists()) saveSnapshot()
        }
        dispatch()
    }

    suspend fun execute(args: JSONObject): String = withContext(Dispatchers.IO) {
        lock.withLock {
            check(enabled())
            workspace.ensurePrepared()
            val action = args.getString("action")
            val git = workbench(action)
            val prior = prefs.getString(key, null)
            if (action == "snapshot") {
                return@withLock JSONObject().put("ok", true).put("snapshot_id", saveSnapshot()).toString()
            }
            if (action in setOf("checkout", "pull") && gitDirectory().exists()) saveSnapshot()
            val result = when (action) {
                "status" -> git.status()
                "stat" -> git.stat()
                "diff" -> git.diff()
                "branches" -> git.branches()
                "init" -> git.initialize()
                "clone" -> git.clone(args.getString("url"))
                "checkout" -> git.checkout(args.getString("branch"))
                "stage" -> git.stage()
                "commit" -> git.commit(args.optString("message").ifBlank { "Update project files" })
                "restore_snapshot" -> git.restore(args.optString("snapshot_id").ifBlank { checkNotNull(prior) })
                "pull" -> git.pull()
                "push" -> git.push()
                "create_pull_request" -> git.createPullRequest(args.getString("title"), args.optString("body"))
                else -> error("Unknown project action")
            }
            JSONObject().put("ok", result.exitCode == 0).put("exit_code", result.exitCode)
                .put("stdout", result.stdout.take(32000)).put("stderr", result.stderr.take(4096))
                .put("snapshot_id", prefs.getString(key, null)).toString()
        }
    }

    private fun gitDirectory(): File {
        val git = File(workspace.binding.hostPath, ".git")
        require(!Files.isSymbolicLink(git.toPath()) && (!git.exists() || git.isDirectory))
        return git
    }

    private suspend fun saveSnapshot(): String {
        val id = workbench("snapshot").snapshot()
        check(prefs.edit().putString(key, id).commit())
        return id
    }

    private fun workbench(action: String): ProjectGitWorkbench {
        gitDirectory()
        return ProjectGitWorkbench(GUEST, runner, ProjectGitAuthorization { _, operation ->
            check(action == operation && enabled())
            workspace.ensurePrepared()
        }, "/tmp/nexo-askpass-" + java.util.UUID.randomUUID(), token)
    }

    companion object {
        const val GUEST = "/nexo-project"
        private val locks = Array(32) { Mutex() }
    }
}
