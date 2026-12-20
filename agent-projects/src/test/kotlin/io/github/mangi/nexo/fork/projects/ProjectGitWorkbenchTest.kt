package io.github.mangi.nexo.fork.projects

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectGitWorkbenchTest {
    @Test fun realRepositorySnapshotRestorePreservesIndex() = runBlocking {
        val temporaryRoot = Files.createTempDirectory("nexo-git-test-")
        val directory = Files.createDirectory(temporaryRoot.resolve("repository"))
        try {
            val runner = ProcessGitRunner(directory)
            val git = ProjectGitWorkbench("/workspace", runner, ProjectGitAuthorization { _, _ -> },
                "/tmp/nexo-askpass", { null })
            assertEquals(0, git.initialize().exitCode)
            Files.writeString(directory.resolve("notes.txt"), "staged\n")
            assertEquals(0, git.stage().exitCode)
            val stagedBefore = runner.run(ProjectCommand("git", listOf("diff", "--cached"), "/workspace"))
            assertTrue(stagedBefore.stdout.contains("+staged"))
            val snapshot = git.snapshot()
            Files.writeString(directory.resolve("notes.txt"), "edited\n")
            Files.writeString(directory.resolve("later.txt"), "later\n")
            assertEquals(0, git.restore(snapshot).exitCode)
            assertEquals("staged\n", Files.readString(directory.resolve("notes.txt")))
            assertEquals("later\n", Files.readString(directory.resolve("later.txt")))
            val stagedAfter = runner.run(ProjectCommand("git", listOf("diff", "--cached"), "/workspace"))
            assertEquals(stagedBefore.stdout, stagedAfter.stdout)
        } finally {
            temporaryRoot.toFile().deleteRecursively()
        }
    }

    @Test fun diffAndStatWorkBeforeAndAfterInitialCommit() = runBlocking {
        val root = Files.createTempDirectory("nexo-git-diff-")
        try {
            val directory = Files.createDirectory(root.resolve("repository"))
            val git = ProjectGitWorkbench("/workspace", ProcessGitRunner(directory),
                ProjectGitAuthorization { _, _ -> }, "/tmp/nexo-askpass", { null })
            assertEquals(0, git.initialize().exitCode)
            val file = directory.resolve("notes.txt")
            Files.writeString(file, "first\n")
            assertEquals(0, git.stage().exitCode)
            val initial = git.diff()
            assertEquals(0, initial.exitCode)
            assertTrue(initial.stdout.contains("+first"))
            assertTrue(git.stat().stdout.contains("notes.txt"))
            assertEquals(0, git.commit("Initial notes").exitCode)
            assertTrue(git.diff().stdout.isBlank())
            Files.writeString(file, "changed\n")
            val changed = git.diff()
            assertEquals(0, changed.exitCode)
            assertTrue(changed.stdout.contains("-first") && changed.stdout.contains("+changed"))
            assertTrue(git.stat().stdout.contains("notes.txt"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun editDiffAndUndoProtectLaterChangesAndIndex() = runBlocking {
        val root = Files.createTempDirectory("nexo-edit-undo-")
        try {
            val directory = Files.createDirectory(root.resolve("repository"))
            val runner = ProcessGitRunner(directory)
            val git = ProjectGitWorkbench("/workspace", runner,
                ProjectGitAuthorization { _, _ -> }, "/tmp/nexo-askpass", { null })
            assertEquals(0, git.initialize().exitCode)
            val file = directory.resolve("notes.txt")
            Files.writeString(file, "before\n")
            assertEquals(0, git.stage().exitCode)
            val staged = runner.run(ProjectCommand("git", listOf("diff", "--cached"), "/workspace")).stdout
            val beforeId = git.snapshot()
            Files.writeString(file, "after\n")
            val afterId = git.snapshot()
            val before = git.snapshotCommit(beforeId)
            val after = git.snapshotCommit(afterId)
            val diff = git.editPatch(before, after, "notes.txt")
            assertEquals(1, diff.added)
            assertEquals(1, diff.removed)
            assertTrue(diff.patch.contains("+after"))
            Files.writeString(file, "later\n")
            try {
                git.undoFile(before, after, "notes.txt", true)
                throw AssertionError("Later edit was overwritten")
            } catch (_: IllegalStateException) {
                assertEquals("later\n", Files.readString(file))
            }
            Files.writeString(file, "after\n")
            git.undoFile(before, after, "notes.txt", true)
            assertEquals("before\n", Files.readString(file))
            assertEquals(staged, runner.run(ProjectCommand("git", listOf("diff", "--cached"), "/workspace")).stdout)
            val empty = git.snapshot()
            Files.writeString(directory.resolve("new.txt"), "new\n")
            val created = git.snapshot()
            Files.writeString(directory.resolve("new.txt"), "later\n")
            try {
                git.undoFile(git.snapshotCommit(empty), git.snapshotCommit(created), "new.txt", true)
                throw AssertionError("Later edit of a new file was deleted")
            } catch (_: IllegalStateException) {
                assertEquals("later\n", Files.readString(directory.resolve("new.txt")))
            }
            Files.writeString(directory.resolve("new.txt"), "new\n")
            git.undoFile(git.snapshotCommit(empty), git.snapshotCommit(created), "new.txt", true)
            assertFalse(Files.exists(directory.resolve("new.txt")))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun pullRequestRequiresExplicitToken() = runBlocking {
        val commands = mutableListOf<ProjectCommand>()
        val git = ProjectGitWorkbench("/workspace", ProjectCommandRunner { command ->
            commands.add(command)
            ProjectCommandResult(0, "https://github.com/owner/repo.git", "")
        }, ProjectGitAuthorization { _, _ -> }, "/tmp/nexo-askpass", { null })
        try {
            git.createPullRequest("title", "body")
            throw AssertionError("pull request accepted without token")
        } catch (_: IllegalStateException) {
            assertFalse(commands.any { it.executable == "gh" })
        }
    }

    @Test fun pullRequestTokenDoesNotReachRepositoryFiles() = runBlocking {
        val temporaryRoot = Files.createTempDirectory("nexo-git-token-test-")
        val directory = Files.createDirectory(temporaryRoot.resolve("repository"))
        try {
            val runner = ProcessGitRunner(directory)
            val git = ProjectGitWorkbench("/workspace", runner, ProjectGitAuthorization { _, _ -> },
                "/tmp/nexo-askpass", { "test-private-token" })
            assertEquals(0, git.initialize().exitCode)
            assertEquals(0, runner.run(ProjectCommand("git", listOf("remote", "add", "origin",
                "https://github.com/owner/repo.git"), "/workspace")).exitCode)
            val result = git.createPullRequest("title", "body")
            assertFalse(result.stdout.contains("test-private-token"))
            Files.walk(directory).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { path ->
                    assertFalse(Files.readAllBytes(path).toString(Charsets.ISO_8859_1).contains("test-private-token"))
                }
            }
        } finally {
            temporaryRoot.toFile().deleteRecursively()
        }
    }

    @Test fun snapshotUsesSeparateIndexAndRefs() = runBlocking {
        val commands = mutableListOf<ProjectCommand>()
        val workbench = workbench(commands)
        val id = workbench.snapshot()
        assertTrue(commands.any { it.arguments.contains("refs/nexo/snapshots/$id") })
        val add = commands.single { it.arguments.contains("add") }
        assertTrue(add.environment.getValue("GIT_INDEX_FILE").startsWith("/tmp/nexo-index-"))
        assertEquals("rm", commands.last().executable)
    }

    @Test fun restoreKeepsRealIndexAndNeverCleansLaterFiles() = runBlocking {
        val commands = mutableListOf<ProjectCommand>()
        val effects = mutableListOf<ProjectGitEffect>()
        val workbench = workbench(commands, effects)
        workbench.restore("e48d5a16-8731-4e31-9364-82996fe082fb")
        val checkout = commands.single { it.arguments.contains("checkout-index") }
        assertTrue(checkout.environment.getValue("GIT_INDEX_FILE").startsWith("/tmp/nexo-restore-"))
        assertFalse(commands.any { it.arguments.contains("clean") || it.arguments.contains("--reset") })
        assertEquals(ProjectGitEffect.RESTORE, effects.single())
    }

    @Test fun undoRequiresRestoreAuthorizationBeforeInspectingOrChangingFiles() = runBlocking {
        val commands = mutableListOf<ProjectCommand>()
        val git = ProjectGitWorkbench("/workspace", ProjectCommandRunner { command ->
            commands.add(command)
            ProjectCommandResult(0, "", "")
        }, ProjectGitAuthorization { effect, operation ->
            assertEquals(ProjectGitEffect.RESTORE, effect)
            assertEquals("restore_snapshot", operation)
            error("denied")
        }, "/tmp/nexo-askpass", { null })
        try {
            git.undoFile("a".repeat(40), "b".repeat(40), "notes.txt", true)
            throw AssertionError("Undo accepted without authorization")
        } catch (failure: IllegalStateException) {
            assertEquals("denied", failure.message)
            assertTrue(commands.isEmpty())
        }
    }

    @Test fun tokenUsesEnvironmentAndOutputIsRedacted() = runBlocking {
        val commands = mutableListOf<ProjectCommand>()
        val effects = mutableListOf<ProjectGitEffect>()
        val workbench = workbench(commands, effects)
        val result = workbench.push()
        val push = commands.last()
        assertEquals(ProjectGitEffect.REMOTE_WRITE, effects.single())
        assertEquals("private-token", push.environment["NEXO_GIT_TOKEN"])
        assertFalse(push.arguments.any { it.contains("private-token") })
        assertFalse(result.stderr.contains("private-token"))
    }

    @Test fun unsafeCloneUrlIsRejected() = runBlocking {
        val workbench = workbench(mutableListOf())
        try {
            workbench.clone("https://token@github.com/owner/repo")
            throw AssertionError("credential-bearing URL accepted")
        } catch (_: IllegalArgumentException) {
            // Rejected before launching a command.
        }
    }

    private fun workbench(
        commands: MutableList<ProjectCommand>,
        effects: MutableList<ProjectGitEffect> = mutableListOf(),
    ) = ProjectGitWorkbench("/workspace", ProjectCommandRunner { command ->
        commands.add(command)
        val out = when {
            command.arguments.contains("get-url") -> "https://github.com/owner/repo.git"
            command.arguments.contains("rev-parse") -> "a".repeat(40)
            command.arguments.contains("write-tree") -> "b".repeat(40)
            command.arguments.contains("commit-tree") -> "c".repeat(40)
            else -> ""
        }
        ProjectCommandResult(0, out, "private-token")
    }, ProjectGitAuthorization { effect, _ -> effects.add(effect) }, "/tmp/nexo-askpass", { "private-token" })
    private class ProcessGitRunner(private val directory: Path) : ProjectCommandRunner {
        override suspend fun run(command: ProjectCommand): ProjectCommandResult {
            fun mapped(path: String): Path = directory.parent.resolve(path.substringAfterLast('/'))
            if (command.executable == "rm") {
                if (command.arguments.first() == "--") {
                    Files.delete(directory.resolve(command.arguments[1]))
                } else {
                    command.arguments.drop(2).forEach { Files.deleteIfExists(mapped(it)) }
                }
                return ProjectCommandResult(0, "", "")
            }
            if (command.executable == "gh") {
                assertEquals("test-private-token", command.environment["GH_TOKEN"])
                assertFalse(command.arguments.any { it.contains("test-private-token") })
                return ProjectCommandResult(0, "test-private-token", "")
            }
            require(command.executable == "git")
            val process = ProcessBuilder(listOf("git") + command.arguments)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment().putAll(command.environment)
                    command.environment["GIT_INDEX_FILE"]?.let { environment()["GIT_INDEX_FILE"] = mapped(it).toString() }
                }.start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            return ProjectCommandResult(process.waitFor(), output, "")
        }
    }
}
