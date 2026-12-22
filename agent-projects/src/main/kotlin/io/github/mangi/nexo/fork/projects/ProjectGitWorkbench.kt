package io.github.mangi.nexo.fork.projects

import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Executes argv directly inside the bound Ubuntu workspace. Secrets must never be logged. */
fun interface ProjectCommandRunner {
    suspend fun run(command: ProjectCommand): ProjectCommandResult
}

data class ProjectCommand(
    val executable: String,
    val arguments: List<String>,
    val directory: String,
    val environment: Map<String, String> = emptyMap(),
    val stdin: String? = null,
)

data class ProjectCommandResult(val exitCode: Int, val stdout: String, val stderr: String)

enum class ProjectGitEffect { LOCAL_WRITE, RESTORE, REMOTE_WRITE }

/** The caller must route each effect through the same PolicyEngine as all other tools. */
fun interface ProjectGitAuthorization {
    suspend fun authorize(effect: ProjectGitEffect, operation: String)
}

/**
 * Commands use a managed guest directory, never a SAF URI. The runner supplies a temporary
 * askpass executable which reads NEXO_GIT_TOKEN from its environment and must not persist it.
 */
class ProjectGitWorkbench(
    private val directory: String,
    private val runner: ProjectCommandRunner,
    private val authorization: ProjectGitAuthorization,
    private val askpassPath: String,
    private val token: suspend () -> String?,
    private val identity: suspend () -> Pair<String, String>? = { null },
    private val pullRequestFallback: suspend (String, String, String, String, String) -> ProjectCommandResult = { _, _, _, _, _ -> ProjectCommandResult(127, "", "GitHub API unavailable") },
) {
    private val mutex = Mutex()

    init {
        require(directory.startsWith('/') && !directory.startsWith("content://") && '\u0000' !in directory)
        require(askpassPath.startsWith('/') && '\u0000' !in askpassPath)
    }

    suspend fun status(): ProjectCommandResult = git(listOf("status", "--short", "--branch", "--untracked-files=all"))
    suspend fun diff(): ProjectCommandResult = changes(statOnly = false)
    suspend fun stat(): ProjectCommandResult = changes(statOnly = true)

    private suspend fun changes(statOnly: Boolean): ProjectCommandResult {
        val head = git(listOf("rev-parse", "--verify", "--quiet", "HEAD"))
        // Before the first commit Git compares the staged index against an empty tree.
        val base = when (head.exitCode) {
            0 -> "HEAD"
            1 -> "--cached"
            else -> return head
        }
        return git(buildList {
            add("diff")
            add("--no-ext-diff")
            add("--no-textconv")
            if (statOnly) add("--stat")
            add(base)
        })
    }

    suspend fun stage(): ProjectCommandResult = write("stage") { git(listOf("add", "--all", "--", ".")) }
    suspend fun branches(): ProjectCommandResult = git(listOf("branch", "--all", "--no-color"))

    suspend fun initialize(): ProjectCommandResult = write("init") { git(listOf("init")) }

    suspend fun clone(url: String): ProjectCommandResult = write("clone") {
        requireGithubUrl(url)
        authenticated { env -> git(listOf("clone", "--", url, "."), env) }
    }

    suspend fun checkout(branch: String): ProjectCommandResult = write("checkout") {
        requireBranch(branch)
        git(listOf("switch", "--", branch))
    }

    suspend fun createBranch(branch: String): ProjectCommandResult = write("create_branch") {
        requireBranch(branch)
        git(listOf("switch", "-c", branch))
    }

    suspend fun commit(message: String): ProjectCommandResult = write("commit") {
        require(message.isNotBlank() && message.length <= 16384 && '\u0000' !in message)
        val account = identity()?.takeIf { validIdentity(it) } ?: configuredIdentity()
        val (name, email) = account ?: ("Nexo" to "agent@nexo.invalid")
        git(listOf("-c", "user.name=$name", "-c", "user.email=$email", "commit", "-m", message))
    }

    private suspend fun configuredIdentity(): Pair<String, String>? {
        suspend fun read(key: String): String? {
            val result = git(listOf("config", "--local", "--no-includes", "--get", key))
            if (result.exitCode == 1) return null
            return checked(result).stdout.removeSuffix("\n").removeSuffix("\r")
        }
        val name = read("user.name")
        val email = read("user.email")
        return if (name != null && email != null) (name to email).takeIf { validIdentity(it) } else null
    }

    private fun validIdentity(identity: Pair<String, String>): Boolean {
        val (name, email) = identity
        return name.isNotBlank() && name.none(Char::isISOControl) &&
            email.none(Char::isISOControl) && email.matches(Regex("[^\\s@<>]+@[^\\s@<>]+\\.[^\\s@<>]+"))
    }

    suspend fun pull(): ProjectCommandResult = write("pull") {
        requireGithubOrigin()
        authenticated { env -> git(listOf("pull", "--ff-only", "origin"), env) }
    }

    suspend fun push(): ProjectCommandResult = remote("push") {
        requireGithubOrigin()
        authenticated { env -> git(listOf("push", "origin"), env) }
    }

    suspend fun createPullRequest(title: String, body: String): ProjectCommandResult = remote("create_pull_request") {
        require(title.isNotBlank() && title.length <= 1024 && body.length <= 65536 && '\u0000' !in title && '\u0000' !in body)
        val origin = requireGithubOrigin()
        authenticated(requireToken = true) { env ->
            val result = command("gh", listOf("pr", "create", "--title", title, "--body", body), env)
            if (result.exitCode != 127) result else {
                val branch = checked(git(listOf("branch", "--show-current"))).stdout.trim()
                requireBranch(branch)
                pullRequestFallback(origin, branch, title, body, env.getValue("NEXO_GIT_TOKEN"))
            }
        }
    }

    /** Captures tracked and non-ignored untracked files without changing the real index. */
    suspend fun snapshot(): String = mutex.withLock {
        authorization.authorize(ProjectGitEffect.LOCAL_WRITE, "snapshot")
        val id = UUID.randomUUID().toString()
        val index = "/tmp/nexo-index-$id"
        val env = mapOf("GIT_INDEX_FILE" to index)
        try {
            val head = git(listOf("rev-parse", "--verify", "HEAD"))
            val base = if (head.exitCode == 0) listOf("read-tree", "HEAD") else listOf("read-tree", "--empty")
            checked(git(base, env))
            checked(git(listOf("add", "-A", "--", "."), env))
            val tree = checked(git(listOf("write-tree"), env)).stdout.trim()
            requireObjectId(tree)
            val identity = env + mapOf(
                "GIT_AUTHOR_NAME" to "Nexo Snapshot", "GIT_AUTHOR_EMAIL" to "snapshot@nexo.invalid",
                "GIT_COMMITTER_NAME" to "Nexo Snapshot", "GIT_COMMITTER_EMAIL" to "snapshot@nexo.invalid",
            )
            val args = mutableListOf("commit-tree", tree, "-m", "Nexo workspace snapshot")
            if (head.exitCode == 0) {
                val parent = head.stdout.trim()
                requireObjectId(parent)
                args.addAll(listOf("-p", parent))
            }
            val commit = checked(git(args, identity)).stdout.trim()
            requireObjectId(commit)
            checked(git(listOf("update-ref", "refs/nexo/snapshots/$id", commit)))
            id
        } finally {
            withContext(NonCancellable) { checked(command("rm", listOf("-f", "--", index, "$index.lock"))) }
        }
    }

    /** Restores snapshot files while preserving the real index and later-created files. */
    suspend fun restore(snapshotId: String): ProjectCommandResult = mutex.withLock {
        require(runCatching { UUID.fromString(snapshotId).toString() == snapshotId }.getOrDefault(false))
        authorization.authorize(ProjectGitEffect.RESTORE, "restore_snapshot")
        val ref = "refs/nexo/snapshots/$snapshotId"
        val tree = checked(git(listOf("rev-parse", "--verify", "$ref^{tree}"))).stdout.trim()
        requireObjectId(tree)
        val index = "/tmp/nexo-restore-${UUID.randomUUID()}"
        val env = mapOf("GIT_INDEX_FILE" to index)
        try {
            checked(git(listOf("read-tree", tree), env))
            git(listOf("checkout-index", "--all", "--force"), env)
        } finally {
            withContext(NonCancellable) { checked(command("rm", listOf("-f", "--", index, "$index.lock"))) }
        }
    }

    internal suspend fun snapshotCommit(id: String): String {
        require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
        return checked(git(listOf("rev-parse", "--verify", "refs/nexo/snapshots/$id^{commit}")))
            .stdout.trim().also(::requireObjectId)
    }

    internal suspend fun editPatch(before: String, after: String, path: String): ProjectEditDiff {
        requireObjectId(before)
        requireObjectId(after)
        val args = listOf("--no-ext-diff", "--no-textconv", "--no-renames")
        val literalPath = ":(literal)$path"
        val patch = checked(git(listOf("diff") + args + listOf(before, after, "--", literalPath))).stdout
        val stats = checked(git(listOf("diff", "--numstat") + args + listOf(before, after, "--", literalPath))).stdout
        val counts = stats.lineSequence().firstOrNull()?.split('\t')
        return ProjectEditDiff(counts?.getOrNull(0)?.toIntOrNull() ?: 0,
            counts?.getOrNull(1)?.toIntOrNull() ?: 0, patch, false)
    }

    internal suspend fun undoFile(before: String, after: String, path: String, exists: Boolean) {
        authorization.authorize(ProjectGitEffect.RESTORE, "restore_snapshot")
        requireObjectId(before)
        requireObjectId(after)
        require(path.isNotBlank() && path.length <= 2048 && !path.startsWith('/') && '\\' !in path && ':' !in path &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." || it.equals(".git", true) })
        val literalPath = ":(literal)$path"
        var beforeExists = false
        var afterExists = false
        var afterIsRegularFile = false
        for (commit in listOf(before, after)) {
            val entry = checked(git(listOf("ls-tree", "-z", commit, "--", literalPath))).stdout
            check(entry.isEmpty() || entry.startsWith("100644 blob ") || entry.startsWith("100755 blob ") ||
                entry.startsWith("120000 blob ")) { "Edit path is not a file" }
            if (commit == before) beforeExists = entry.isNotEmpty()
            if (commit == after) {
                afterExists = entry.isNotEmpty()
                afterIsRegularFile = entry.startsWith("100644 blob ") || entry.startsWith("100755 blob ")
            }
        }
        check(afterExists || !exists) { "File has changed since the edit" }
        if (!beforeExists && !afterExists) return
        val index = "/tmp/nexo-undo-${UUID.randomUUID()}"
        val env = mapOf("GIT_INDEX_FILE" to index)
        try {
            checked(git(listOf("read-tree", after), env))
            val refreshed = git(listOf("--literal-pathspecs", "update-index", "--really-refresh", "--", path), env)
            check(refreshed.exitCode == 0) { "File has changed since the edit" }
            val unchanged = git(listOf("diff-files", "--quiet", "--no-ext-diff", "--no-textconv", "--", literalPath), env)
            check(unchanged.exitCode == 0) { "File has changed since the edit" }
            if (!beforeExists && afterExists) {
                check(afterIsRegularFile) { "Edit path is not a regular file" }
                checked(command("rm", listOf("--", path)))
            } else {
                checked(git(listOf("restore", "--source=$before", "--worktree", "--", literalPath), env))
            }
        } finally {
            withContext(NonCancellable) { checked(command("rm", listOf("-f", "--", index, "$index.lock"))) }
        }
    }

    private suspend fun write(name: String, action: suspend () -> ProjectCommandResult): ProjectCommandResult = mutex.withLock {
        authorization.authorize(ProjectGitEffect.LOCAL_WRITE, name)
        action()
    }

    private suspend fun remote(name: String, action: suspend () -> ProjectCommandResult): ProjectCommandResult = mutex.withLock {
        authorization.authorize(ProjectGitEffect.REMOTE_WRITE, name)
        action()
    }

    private suspend fun authenticated(requireToken: Boolean = false, action: suspend (Map<String, String>) -> ProjectCommandResult): ProjectCommandResult {
        val secret = token()
        check(!requireToken || !secret.isNullOrBlank()) { "A GitHub token is required to create a pull request" }
        val env = mutableMapOf("GIT_TERMINAL_PROMPT" to "0", "GIT_CONFIG_NOSYSTEM" to "1", "GIT_CONFIG_GLOBAL" to "/dev/null")
        if (!secret.isNullOrBlank()) {
            require('\u0000' !in secret && '\n' !in secret && '\r' !in secret)
            env["NEXO_GIT_TOKEN"] = secret
            env["GH_TOKEN"] = secret
            env["GIT_ASKPASS"] = askpassPath
        }
        val result = try {
            action(env)
        } finally {
            env.clear()
        }
        return if (secret.isNullOrEmpty()) result else result.copy(
            stdout = result.stdout.replace(secret, "[redacted]"), stderr = result.stderr.replace(secret, "[redacted]"),
        )
    }

    private suspend fun git(args: List<String>, env: Map<String, String> = emptyMap()) =
        command("git", listOf("-c", "core.quotePath=false", "-c", "credential.helper=", "-c", "core.hooksPath=/dev/null", "-c", "protocol.allow=never",
            "-c", "protocol.https.allow=always", "-c", "http.followRedirects=false",
            "-c", "core.fsmonitor=false", "-c", "commit.gpgSign=false") + args, env)

    private suspend fun command(executable: String, args: List<String>, env: Map<String, String> = emptyMap()) =
        runner.run(ProjectCommand(executable, args, directory,
            mapOf("GIT_CONFIG_NOSYSTEM" to "1", "GIT_CONFIG_GLOBAL" to "/dev/null", "GIT_TERMINAL_PROMPT" to "0") + env))

    private fun checked(result: ProjectCommandResult): ProjectCommandResult {
        check(result.exitCode == 0) { "Project command failed (${result.exitCode}): ${result.stderr.take(2048)}" }
        return result
    }

    private fun requireObjectId(value: String) {
        require(value.matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}"))) { "Invalid Git object ID" }
    }

    private fun requireBranch(value: String) {
        require(value.isNotBlank() && value.length <= 255 && !value.startsWith('-') && value.none { it.isISOControl() })
    }

    private suspend fun requireGithubOrigin(): String {
        val remote = checked(git(listOf("remote", "get-url", "origin"))).stdout.trim()
        requireGithubUrl(remote)
        val push = checked(git(listOf("remote", "get-url", "--push", "--all", "origin"))).stdout.trim()
        require(push == remote) { "Git push URL must match the GitHub origin" }
        return remote
    }

    private fun requireGithubUrl(value: String) {
        require(value.matches(Regex("https://github[.]com/[A-Za-z0-9_-][A-Za-z0-9_.-]*/[A-Za-z0-9_-][A-Za-z0-9_.-]*")))
        val uri = java.net.URI(value)
        require(uri.scheme == "https" && uri.host.equals("github.com", ignoreCase = true) && uri.userInfo == null &&
            uri.port == -1 && uri.query == null && uri.fragment == null && uri.path.matches(Regex("/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:\\.git)?")))
    }
}
