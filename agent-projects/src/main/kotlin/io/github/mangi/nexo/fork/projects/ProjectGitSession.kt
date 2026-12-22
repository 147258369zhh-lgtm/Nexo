package io.github.mangi.nexo.fork.projects

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray

data class ProjectEditDiff(val added: Int, val removed: Int, val patch: String, val undone: Boolean)

/** The run host invokes this only after tool policy and current permissions have been checked. */
class ProjectGitSession(
    context: Context,
    private val workspace: ProjectWorkspace,
    private val runner: ProjectCommandRunner,
    private val token: suspend () -> String?,
    private val enabled: () -> Boolean,
    private val identity: suspend () -> Pair<String, String>? = { null },
    private val pullRequestFallback: suspend (String, String, String, String, String) -> ProjectCommandResult = { _, _, _, _, _ -> ProjectCommandResult(127, "", "GitHub API unavailable") },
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

    suspend fun <T> beforeEdit(
        conversationId: String,
        executionId: String,
        relativePath: String,
        dispatch: suspend () -> T,
    ): T = lock.withLock {
        val path = withContext(Dispatchers.IO) {
            check(enabled())
            workspace.ensurePrepared()
            resolveEditPath(relativePath)
        }
        val before = withContext(Dispatchers.IO) {
            check(prefs.edit().remove(editKey(conversationId, executionId)).commit())
            if (gitDirectory().exists()) saveSnapshot() else null
        }
        val result = dispatch()
        withContext(Dispatchers.IO + NonCancellable) {
            try {
                if (before != null && path != null && gitDirectory().exists()) {
                    val git = workbench("snapshot")
                    val after = git.snapshot()
                    val beforeCommit = git.snapshotCommit(before)
                    val afterCommit = git.snapshotCommit(after)
                    val diff = git.editPatch(beforeCommit, afterCommit, path)
                    val record = JSONObject().put("path", path).put("before", before).put("after", after)
                        .put("before_commit", beforeCommit).put("after_commit", afterCommit)
                        .put("added", diff.added).put("removed", diff.removed).put("patch", diff.patch.take(32000))
                        .put("undone", false)
                    check(prefs.edit().putString(editKey(conversationId, executionId), record.toString()).commit())
                }
            } catch (failure: Exception) {
                Log.w("ProjectGitSession", "Could not record edit diff after tool execution", failure)
            }
        }
        result
    }

    suspend fun editDiff(conversationId: String, executionId: String): ProjectEditDiff? = lock.withLock {
        withContext(Dispatchers.IO) {
            check(enabled())
            workspace.ensurePrepared()
            val record = readEdit(conversationId, executionId) ?: return@withContext null
            if (record.has("patch") && record.has("added") && record.has("removed")) {
                return@withContext ProjectEditDiff(record.getInt("added"), record.getInt("removed"),
                    record.getString("patch"), record.getBoolean("undone"))
            }
            val git = workbench("snapshot")
            validateRecord(git, record)
            git.editPatch(record.getString("before_commit"), record.getString("after_commit"), record.getString("path"))
                .copy(undone = record.getBoolean("undone"))
        }
    }

    suspend fun undoEdit(conversationId: String, executionId: String) = lock.withLock {
        withContext(Dispatchers.IO) {
            check(enabled())
            workspace.ensurePrepared()
            val record = checkNotNull(readEdit(conversationId, executionId)) { "Edit snapshot is unavailable" }
            check(!record.getBoolean("undone")) { "Edit has already been undone" }
            val path = checkNotNull(resolveEditPath(record.getString("path")))
            check(path == record.getString("path"))
            val git = workbench("restore_snapshot")
            validateRecord(git, record)
            git.undoFile(record.getString("before_commit"), record.getString("after_commit"), path,
                Files.exists(File(workspace.binding.hostPath, path).toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            record.put("undone", true)
            check(prefs.edit().putString(editKey(conversationId, executionId), record.toString()).commit())
        }
    }

    private fun editKey(conversationId: String, executionId: String): String {
        val input = JSONArray().put(key).put(conversationId).put(executionId).toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return "edit:" + digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun readEdit(conversationId: String, executionId: String): JSONObject? =
        prefs.getString(editKey(conversationId, executionId), null)?.let(::JSONObject)

    private suspend fun validateRecord(git: ProjectGitWorkbench, record: JSONObject) {
        check(git.snapshotCommit(record.getString("before")) == record.getString("before_commit"))
        check(git.snapshotCommit(record.getString("after")) == record.getString("after_commit"))
    }

    private fun resolveEditPath(value: String): String? {
        val root = File(workspace.binding.hostPath).absoluteFile.normalize()
        val guestPrefix = "$GUEST/"
        val path = when {
            value.startsWith(guestPrefix) -> value.removePrefix(guestPrefix)
            File(value).isAbsolute -> {
                val absolute = File(value).absoluteFile.normalize().toPath()
                if (!absolute.startsWith(root.toPath())) return null
                root.toPath().relativize(absolute).toString().replace(File.separatorChar, '/')
            }
            else -> value
        }
        if (path.isBlank() || path.length > 2048 || path.startsWith('/') || '\\' in path || ':' in path ||
            path.split('/').any { it.isEmpty() || it == "." || it == ".." || it.equals(".git", true) }) return null
        var current = root
        for (part in path.split('/')) {
            current = File(current, part)
            if (Files.isSymbolicLink(current.toPath())) return null
        }
        if (current.isDirectory) return null
        return path
    }

    suspend fun viewStatus(): Pair<String, String?> {
        val result = JSONObject(execute(JSONObject().put("action", "status")))
        check(result.optBoolean("ok")) { result.optString("stderr").ifBlank { "无法读取 Git 状态" } }
        return result.getString("stdout") to (result.opt("snapshot_id") as? String)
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
                "create_branch" -> git.createBranch(args.getString("branch"))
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
        return ProjectGitWorkbench(GUEST, runner, ProjectGitAuthorization { effect, operation ->
            check(action == operation && enabled())
            if (operation == "restore_snapshot") check(effect == ProjectGitEffect.RESTORE)
            workspace.ensurePrepared()
        }, "/tmp/nexo-askpass-" + java.util.UUID.randomUUID(), token, identity, pullRequestFallback)
    }

    companion object {
        const val GUEST = "/nexo-project"
        private val locks = Array(32) { Mutex() }
    }
}
