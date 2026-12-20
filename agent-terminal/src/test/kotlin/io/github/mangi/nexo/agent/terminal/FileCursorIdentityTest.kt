package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.LocalFileToolBackend
import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 合成 Shell 回执在 Windows CI 也可验证，不依赖本机 sh 或管理员权限。 */
class FileCursorIdentityTest {
    private fun metadata(kind: String, inode: Int, mtime: Int = 10, ctime: Int = 11): String =
        "$kind\n7\n1:$inode:7:$mtime:$ctime:2026-01-01 00:00:10.000000001 +0800\n"

    private fun result(s: String = "", exit: Int = 0) = OneShotShellResult(exit, s.toByteArray(), byteArrayOf())
    private fun backend(body: (String, String) -> OneShotShellResult) =
        ShellFileToolBackend("linux", "root", "/workspace", "/root") { cmd, input, _ ->
            body(cmd, input?.decodeToString().orEmpty())
        }

    @Test fun changingCtimeDoesNotInvalidateDirectoryButStillInvalidatesFileAndNamesAreChecked() {
        var ctime = 10
        var names = listOf("a", "b")
        var inode = 12
        var denied = false
        val files = backend { cmd, _ ->
            when {
                "find " in cmd && denied -> result(exit = 43)
                "find " in cmd -> result(names.joinToString("") { "/workspace/$it\u0000" })
                cmd == "sh -s" -> result(metadata("file", 33) + '\u0000')
                "'/workspace/a'" in cmd -> result(metadata("file", 33, ctime = ++ctime))
                else -> result(metadata("directory", inode, ctime = ++ctime))
            }
        }
        val first = files.list("/workspace", 0, 1)
        assertEquals("b", files.list("/workspace", 1, 1, first.revision).entries.single().name)
        assertNotEquals(files.stat("/workspace/a").revision, files.stat("/workspace/a").revision)
        fun failure() = (runCatching { files.list("/workspace", 1, 1, first.revision) }.exceptionOrNull() as FileToolException).code
        names = listOf("b", "c")
        assertEquals("STALE_CURSOR", failure())
        names = listOf("a", "b", "c")
        assertEquals("STALE_CURSOR", failure())
        names = listOf("a")
        assertEquals("STALE_CURSOR", failure())
        names = listOf("a", "b")
        denied = true
        assertEquals("FILE_ACCESS_DENIED", failure())
        denied = false
        inode++
        assertEquals("STALE_CURSOR", failure())
    }

    @Test fun firstReadCanRecoverOnceButNeverCrossesDirectoryReplacement() {
        var count = 0
        var replaced = false
        val files = backend { cmd, _ ->
            if ("find " in cmd) result() else {
                count++
                result(metadata("directory", if (replaced && count > 1) 30 else 11, mtime = if (count == 1) 1 else 2))
            }
        }
        assertTrue(files.list("/workspace", 0, 1).entries.isEmpty())
        assertEquals(4, count)
        replaced = true
        count = 0
        assertEquals("DIRECTORY_REPLACED", (runCatching { files.list("/workspace", 0, 1) }.exceptionOrNull() as FileToolException).code)
    }

    @Test fun firstVisitToChildRevalidatesAgainstParentMetadataAndKeepsAccessErrors() {
        var deny = false
        val files = backend { cmd, script ->
            when {
                "readlink -f" in cmd -> result("\u0000/workspace\n\u0000")
                "find " in cmd && deny -> result(exit = 43)
                "find " in cmd && "'/workspace/sub'" in cmd -> result("/workspace/sub/result.md\u0000")
                "find " in cmd -> result("/workspace/sub\u0000")
                cmd == "sh -s" && "result.md" in script -> result(metadata("file", 33) + '\u0000')
                cmd == "sh -s" -> result(metadata("directory", 12, mtime = 8) + '\u0000')
                "'/workspace/sub'" in cmd -> result(metadata("directory", 12, mtime = 9))
                else -> result(metadata("directory", 10))
            }
        }
        val found = JSONObject(FileToolSearch(files).glob("/workspace", "**/*", 10, null, false))
        assertTrue(found.toString(), found.getBoolean("ok"))
        assertTrue(found.toString().contains("result.md"))
        deny = true
        val denied = JSONObject(FileToolSearch(files).glob("/workspace", "**/*", 10, null, false))
        assertFalse(denied.getBoolean("ok"))
        assertEquals("FILE_ACCESS_DENIED", denied.getString("code"))
    }

    @Test fun readOnlyChrootSkipsOwnershipAndSelinuxRepairWhileWritesRetainIt() {
        val supervisor = ShellProcessSupervisor()
        fun payload(readOnly: Boolean) = supervisor.buildLinuxPayload(
            rootfsPath = "/data/user/0/io.github.zhh_lgtm.nexo/files/terminal-user/ubuntu/rootfs",
            command = "echo ok", linuxBackend = LinuxExecutionBackend.CHROOT, readOnlyFileQuery = readOnly,
        )
        val read = payload(true)
        val write = payload(false)
        for (marker in listOf("chown -h", "chcon -hR", "restorecon -RF")) {
            assertFalse(marker in read)
            assertTrue(marker in write)
        }
    }

    @Test fun reusedTerminalRefreshesOrClearsOutputEvenWhenTaskChanges() {
        val a = TerminalTaskOutput.command("pwd", "run-1", "/workspace")
        val b = TerminalTaskOutput.command("pwd", "run-2", "/workspace")
        assertTrue(a.contains(TerminalTaskOutput.relative("run-1")))
        assertFalse(b.contains(TerminalTaskOutput.relative("run-1")))
        assertTrue(b.contains(TerminalTaskOutput.relative("run-2")))
        assertTrue(TerminalTaskOutput.command("pwd", null, "/workspace").startsWith("unset NEXO_OUTPUT_DIR"))
    }

    @Test fun ordinaryBackendRejectsRenamedMembersEvenWhenDirectoryTimestampWasRestored() {
        val root = java.nio.file.Files.createTempDirectory("nexo-member-version")
        try {
            java.nio.file.Files.createFile(root.resolve("a.txt"))
            java.nio.file.Files.createFile(root.resolve("b.txt"))
            val backend = LocalFileToolBackend(RuntimeFileTransferLimits, root.toFile())
            val before = backend.list(root.toString(), 0, 1)
            val time = java.nio.file.Files.getLastModifiedTime(root)
            java.nio.file.Files.move(root.resolve("a.txt"), root.resolve("c.txt"))
            java.nio.file.Files.setLastModifiedTime(root, time)
            val failure = runCatching { backend.list(root.toString(), 1, 1, before.revision) }.exceptionOrNull()
            assertEquals("STALE_CURSOR", (failure as FileToolException).code)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun expiredSearchCursorRescansOriginalQueryAndKeepsQueryBinding() {
        val root = java.nio.file.Files.createTempDirectory("nexo-cursor-replay")
        try {
            java.nio.file.Files.writeString(root.resolve("a.txt"), "needle one\nneedle two\nneedle three\n")
            val search = FileToolSearch(LocalFileToolBackend(RuntimeFileTransferLimits, root.toFile()))
            val first = JSONObject(search.grep(root.toString(), "needle", "**/*", 1, null, false, true))
            val cursor = first.getString("next_cursor")
            java.nio.file.Files.writeString(root.resolve("a.txt"), "prefix\nneedle one\nneedle two\nneedle three\n")
            val resumed = JSONObject(search.grep(root.toString(), "needle", "**/*", 1, cursor, false, true))
            assertTrue(resumed.toString(), resumed.getBoolean("ok"))
            assertTrue(resumed.getBoolean("cursor_rescanned"))
            assertEquals(3, resumed.getJSONArray("matches").getJSONObject(0).getInt("line"))
            val wrongQuery = JSONObject(search.grep(root.toString(), "other", "**/*", 1, cursor, false, true))
            assertEquals("INVALID_CURSOR", wrongQuery.getString("code"))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun changedFileReadRealignsLinesAndEditPreservesConcurrentChanges() {
        val root = java.nio.file.Files.createTempDirectory("nexo-file-retry")
        try {
            val path = root.resolve("a.txt")
            java.nio.file.Files.writeString(path, "one\ntarget\n")
            val delegate = LocalFileToolBackend(RuntimeFileTransferLimits, root.toFile())
            val oldRevision = delegate.stat(path.toString()).revision
            java.nio.file.Files.writeString(path, "added\none\ntarget\n")
            val ops = AgentFileOperations(delegate)
            val read = JSONObject(ops.readFile(path.toString(), startLine = 2, expectedRevision = oldRevision))
            assertTrue(read.toString(), read.getBoolean("ok"))
            assertTrue(read.getBoolean("revision_refreshed"))
            assertTrue(read.getString("content").startsWith("one\n"))
            val changed = object : io.github.zhh_lgtm.nexo.workspace.files.FileToolBackend by delegate {
                override val supportsGuardedEditRetry = true
                override fun editTargetIdentity(path: String) = "fixture:unchanged-inode"
                var firstWrite = true
                override fun write(path: String, bytes: ByteArray, append: Boolean, expectedRevision: String?, expectedSha256: String?): io.github.zhh_lgtm.nexo.workspace.files.FileToolWriteResult {
                    if (firstWrite) {
                        firstWrite = false
                        java.nio.file.Files.writeString(root.resolve("a.txt"), "concurrent\nadded\none\ntarget\n")
                        throw FileToolException("FILE_CHANGED", "changed", retryableUnwrittenChange = true)
                    }
                    return delegate.write(path, bytes, append, expectedRevision, expectedSha256)
                }
            }
            val edit = JSONObject(AgentFileOperations(changed).editFile(path.toString(), "target", "done"))
            assertTrue(edit.toString(), edit.getBoolean("ok"))
            assertEquals("concurrent\nadded\none\ndone\n", java.nio.file.Files.readString(path))
            val ambiguous = JSONObject(ops.editFile(path.toString(), "n", "x", expectedRevision = oldRevision))
            assertEquals("AMBIGUOUS_MATCH", ambiguous.getString("code"))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun staleRevisionOnRealBackendRealignsOnlyUniqueExactText() {
        val root = java.nio.file.Files.createTempDirectory("nexo-edit-realign")
        try {
            val path = root.resolve("a.txt")
            java.nio.file.Files.writeString(path, "target\n")
            val backend = LocalFileToolBackend(RuntimeFileTransferLimits, root.toFile())
            val revision = backend.stat(path.toString()).revision
            java.nio.file.Files.writeString(path, "new line\ntarget\n")
            val ops = AgentFileOperations(backend)
            val result = JSONObject(ops.editFile(path.toString(), "target", "done", expectedRevision = revision))
            assertTrue(result.toString(), result.getBoolean("revision_refreshed"))
            assertEquals("new line\ndone\n", java.nio.file.Files.readString(path))
            val rejected = JSONObject(ops.editFile(path.toString(), "n", "x", replaceAll = true, expectedRevision = revision))
            assertEquals("AMBIGUOUS_MATCH", rejected.getString("code"))
            assertEquals("new line\ndone\n", java.nio.file.Files.readString(path))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun editDoesNotRetryAfterTargetReplacement() {
        val root = java.nio.file.Files.createTempDirectory("nexo-edit-replaced")
        try {
            val path = root.resolve("a.txt")
            val replacement = root.resolve("replacement.txt")
            java.nio.file.Files.writeString(path, "target")
            java.nio.file.Files.writeString(replacement, "target")
            val delegate = LocalFileToolBackend(RuntimeFileTransferLimits, root.toFile())
            val changed = object : io.github.zhh_lgtm.nexo.workspace.files.FileToolBackend by delegate {
                override val supportsGuardedEditRetry = true
                override fun editTargetIdentity(path: String) = if (writes == 0) "old-inode" else "new-inode"
                var writes = 0
                override fun write(path: String, bytes: ByteArray, append: Boolean, expectedRevision: String?, expectedSha256: String?): io.github.zhh_lgtm.nexo.workspace.files.FileToolWriteResult {
                    writes++
                    java.nio.file.Files.move(replacement, root.resolve("a.txt"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    throw FileToolException("FILE_CHANGED", "changed", retryableUnwrittenChange = true)
                }
            }
            val result = JSONObject(AgentFileOperations(changed).editFile(path.toString(), "target", "done"))
            assertEquals("FILE_CHANGED", result.getString("code"))
            assertEquals(1, changed.writes)
            assertEquals("target", java.nio.file.Files.readString(path))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun oldAndSkippedCursorsRestartFromBeginningWhenStale() {
        val root = java.nio.file.Files.createTempDirectory("nexo-old-cursor")
        try {
            java.nio.file.Files.writeString(root.resolve("a.txt"), "needle one\nneedle two\n")
            val search = FileToolSearch(LocalFileToolBackend(RuntimeFileTransferLimits, root.toFile()))
            val first = JSONObject(search.grep(root.toString(), "needle", "**/*", 1, null, false, true))
            val original = first.getString("next_cursor")
            for (skipped in listOf(false, true)) {
                val state = JSONObject(String(java.util.Base64.getUrlDecoder().decode(original), Charsets.UTF_8))
                if (skipped) state.put("skipped", 1) else state.remove("emitted")
                val cursor = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(state.toString().toByteArray(Charsets.UTF_8))
                java.nio.file.Files.writeString(root.resolve("a.txt"), "prefix $skipped\nneedle one\nneedle two\n")
                val result = JSONObject(search.grep(root.toString(), "needle", "**/*", 1, cursor, false, true))
                assertTrue(result.toString(), result.getBoolean("ok"))
                assertTrue(result.getBoolean("rescan_from_start"))
                assertEquals(2, result.getJSONArray("matches").getJSONObject(0).getInt("line"))
                val wrong = JSONObject(search.grep(root.toString(), "other", "**/*", 1, cursor, false, true))
                assertEquals("INVALID_CURSOR", wrong.getString("code"))
            }
        } finally { root.toFile().deleteRecursively() }
    }

}
