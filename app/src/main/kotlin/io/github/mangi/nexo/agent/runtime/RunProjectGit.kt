package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.terminal.DefaultUbuntuSubprocessRunner
import io.github.mangi.nexo.data.repository.CredentialVaultRepository
import io.github.mangi.nexo.fork.projects.ProjectCommand
import io.github.mangi.nexo.fork.projects.ProjectCommandResult
import io.github.mangi.nexo.fork.projects.ProjectGitSession
import io.github.mangi.nexo.fork.projects.ProjectWorkspace
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import java.io.File
import java.nio.file.Files

/** Called only by local account settings. Agent tool arguments never select a credential. */
internal object ProjectGitAccounts {
    private const val STORE = "project_github_vault_bindings"

    fun currentId(context: Context, projectId: String): String? =
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(projectId, null)
            ?.split('\n', limit = 2)?.getOrNull(1)

    fun isCurrent(context: Context, projectId: String, id: String, revision: String): Boolean =
        context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(projectId, null) == "$revision\n$id"

    fun available(context: Context, vault: CredentialVaultRepository = CredentialVaultRepository(context)) =
        vault.findByHost("github.com").filter { entry ->
            entry.host == "github.com" && entry.kind == io.github.mangi.nexo.data.repository.CredentialVaultKind.API_TOKEN &&
                runCatching {
                    val revision = vault.revision(entry.id) ?: return@runCatching false
                    vault.resolveRequestHeadersForUrl("https://github.com", entry.id, revision)
                        .entries.singleOrNull { it.key.equals("Authorization", true) }?.value
                        ?.let { it.startsWith("Bearer ", true) && it.length > 7 } == true
                }.getOrDefault(false)
        }

    fun bind(context: Context, projectId: String, entryId: String?, vault: CredentialVaultRepository = CredentialVaultRepository(context)) {
        val edit = context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit()
        if (entryId == null) {
            edit.remove(projectId)
        } else {
            require(vault.findById(entryId)?.let { it.host == "github.com" && it.kind == io.github.mangi.nexo.data.repository.CredentialVaultKind.API_TOKEN } == true) { "GITHUB_CREDENTIAL_REQUIRED" }
            val revision = requireNotNull(vault.revision(entryId))
            val headers = vault.resolveRequestHeadersForUrl("https://github.com", entryId, revision)
            val authorization = headers.entries.singleOrNull { it.key.equals("Authorization", true) }?.value
            require(authorization?.startsWith("Bearer ", true) == true && authorization.length > 7) {
                "GITHUB_BEARER_REQUIRED"
            }
            edit.putString(projectId, "$revision\n$entryId")
        }
        check(edit.commit())
    }

    fun token(context: Context, projectId: String, vault: CredentialVaultRepository = CredentialVaultRepository(context)): String? {
        val binding = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)
            .getString(projectId, null) ?: return null
        val (revision, id) = binding.split('\n', limit = 2)
        val headers = vault.resolveRequestHeadersForUrl("https://github.com", id, revision)
        val auth = headers.entries.single { it.key.equals("Authorization", true) }.value
        require(auth.startsWith("Bearer ", true))
        return auth.substring(7).also { require(it.isNotBlank()) }
    }
}

internal fun runProjectGit(context: Context, workspace: ProjectWorkspace, enabled: () -> Boolean): ProjectGitSession {
    val runner = DefaultUbuntuSubprocessRunner(context)
    return ProjectGitSession(context, workspace, { command ->
        workspace.ensurePrepared()
        check(enabled())
        val host = workspace.binding.hostPath
        val args = projectGitCommand(command, host)
        val result = runner.run(UbuntuSubprocessRequest(
            command = args, workDir = command.directory, env = command.environment,
            extraWritableMounts = mapOf(host to command.directory),
            isolateFromHostStorage = true, requireRootless = true, timeoutMs = 120_000L, maxOutputBytes = 96 * 1024,
        ))
        ProjectCommandResult(if (result.timedOut) 124 else result.exitCode, result.stdout, result.stderr)
    }, { ProjectGitAccounts.token(context, workspace.binding.projectId) }, enabled,
        identity = { GitHubLoginService(context).identity(workspace.binding.projectId) },
        pullRequestFallback = { origin, branch, title, body, token ->
            GitHubLoginService(context).createPullRequest(origin, branch, title, body, token)
        },
    )
}

internal fun projectGitCommand(command: ProjectCommand, host: String): List<String> {
    require(command.directory == ProjectGitSession.GUEST && command.executable in setOf("git", "gh", "rm"))
    val args = listOf("/usr/bin/" + command.executable) + command.arguments
    val askpass = command.environment["GIT_ASKPASS"] ?: return args
    require(askpass.matches(Regex("/tmp/nexo-askpass-[0-9a-f-]{36}")))
    // Credentials may only enter repositories that have no custom transports, helpers or hooks.
    val git = File(host, ".git")
    val config = File(git, "config")
    require(!Files.isSymbolicLink(git.toPath()) && !Files.isSymbolicLink(config.toPath()))
    if (git.exists()) {
        require(config.isFile && config.length() in 1..65536 && File(git, "commondir").exists().not())
        var userSection = false
        config.forEachLine { raw ->
            val line = raw.trim().lowercase()
            if (line.isEmpty() || line.startsWith('#')) return@forEachLine
            if (line.startsWith('[')) {
                userSection = line == "[user]"
                require(userSection || line in setOf("[core]", "[remote \"origin\"]") ||
                    line.matches(Regex("""\[branch "[a-z0-9._/-]+"\]""")))
                return@forEachLine
            }
            if (userSection) {
                require(line.matches(Regex("""(name|email)\s*=\s*[^\\]+""")) && '\u0000' !in line)
                return@forEachLine
            }
            require(
                line.matches(Regex("""(repositoryformatversion|filemode|bare|logallrefupdates|ignorecase|precomposeunicode|remote|merge|fetch)\s*=\s*[^\\]+""")) ||
                line.matches(Regex("""url\s*=\s*https://github[.]com/[a-z0-9_.-]+/[a-z0-9_.-]+""")))
        }
    }
    return listOf("/bin/sh", "-c", ASKPASS, "nexo-git") + args
}

private const val ASKPASS = "set -eu\numask 077\n" +
    "tmp=\$(mktemp -d)\nexport GH_CONFIG_DIR=\"\$tmp\" GH_PROMPT_DISABLED=1\n" +
    "trap 'rm -f -- \"\$GIT_ASKPASS\"; rmdir -- \"\$tmp\" 2>/dev/null || :' EXIT\n" +
    "set -C\ncat >\"\$GIT_ASKPASS\" <<'NEXO_EOF'\n#!/bin/sh\n" +
    "case \"\$1\" in *Username*) echo x-access-token;; *Password*) printf '%s\\n' \"\$NEXO_GIT_TOKEN\";; *) exit 1;; esac\n" +
    "NEXO_EOF\nchmod 700 \"\$GIT_ASKPASS\"\n\"\$@\""
