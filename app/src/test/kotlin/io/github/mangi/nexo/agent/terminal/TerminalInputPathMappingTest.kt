package io.github.mangi.nexo.agent.terminal

import io.github.zhh_lgtm.nexo.workspace.files.FileToolException
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalInputPathMappingTest {
    @Test
    fun onlyCurrentProjectAndSharedInputsGetCandidates() {
        val shared = "/data/app/workspace"
        val current = "$shared/projects/p/run/files"
        fun path(value: String) = TerminalInputPathMapping.input(value, shared, current)?.guestPath
        assertEquals("/workspace/a b ", path("$current/a b "))
        assertEquals("/nexo-inputs/imports/文档", path("$shared/imports/文档"))
        assertNull(path("$shared/projects/p/older/files/secret"))
        assertNull(path("$shared/imports/../projects/p/run/files/doc"))
        assertNull(path("content://docs/1"))
        assertNull(path("$shared-other/input"))
    }

    @Test
    fun androidInputMappingRequiresTheExactAttachedFile() {
        val root = "/data/app/workspace"
        val path = "$root/imports/current/report.txt"
        val attached = setOf(path)
        fun map(candidate: String) = TerminalInputPathMapping.attachedInput(candidate, root, null, attached)

        assertEquals("/nexo-inputs/imports/current/report.txt", map(path)?.guestPath)
        assertNull(map("$root/imports/current"))
        assertNull(map("$root/imports/current/other.txt"))
        assertNull(map("$root/imports/previous/report.txt"))
        assertNull(map("$root/imports/current/./report.txt"))
    }

    @Test
    fun hostCheckRequiresAnExistingFileInsideTheBoundRoot() {
        val directory = java.nio.file.Files.createTempDirectory("input-mapping").toFile()
        try {
            val file = File(directory, "report.pdf").apply { writeText("test") }
            val input = TerminalInputPathMapping.Input(directory.path, "/nexo-inputs", "/nexo-inputs/report.pdf")
            assertEquals(file.canonicalFile, input.hostFile(directory))
            assertNull(input.copy(guestPath = "/nexo-inputs/missing").hostFile(directory))
            assertNull(input.hostFile(File(directory, "other")))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun guestMustConfirmBothMountAndFileBeforeReturningMetadata() {
        val input = TerminalInputPathMapping.Input("/source", "/nexo-inputs", "/nexo-inputs/a b")
        fun backend(exit: Int) = ShellFileToolBackend("linux", "user", "/workspace", "/root") { command, _, _ ->
            assertTrue(command.contains("stat -Lc '%d:%i' -- '/nexo-inputs'"))
            assertTrue(command.contains("stat -Lc '%d:%i' -- '/nexo-inputs/a b'"))
            assertTrue(command.contains("'1:10'") && command.contains("'1:11'"))
            OneShotShellResult(exit, "file\n3\n1:11:3:10:11:modified:changed\n".toByteArray(), byteArrayOf())
        }
        val stat = backend(0).statMountedInput(input, "1:10", "1:11")
        assertEquals(input.guestPath, stat.path)
        assertEquals(3L, stat.sizeBytes)
        val failure = org.junit.Assert.assertThrows(FileToolException::class.java) {
            backend(47).statMountedInput(input, "1:10", "1:11")
        }
        assertEquals("LINUX_INPUT_UNMAPPED", failure.code)
    }

    @Test
    fun boundAttachmentReadsAndPagesThroughTheVerifiedDescriptor() {
        val input = TerminalInputPathMapping.Input("/source", "/nexo-inputs", "/nexo-inputs/report.txt")
        val bound = ShellFileToolBackend.MountedInput("/source/report.txt", input, "1:10", "1:11")
        var reads = 0
        var metadata = "1:11:6:10:11:modified:changed"
        var descriptorMatches = true
        val backend = ShellFileToolBackend("linux", "user", "/workspace", "/root", mountedInput = bound) { command, _, _ ->
            assertTrue(command.contains("stat -Lc '%d:%i' -- '/nexo-inputs'"))
            if (command.contains("dd ")) {
                reads++
                val descriptorCheck = command.indexOf("stat -Lc '%d:%i' -- /proc/self/fd/0 <&3")
                assertTrue(command.indexOf("exec 3<'/nexo-inputs/report.txt'") in 0 until descriptorCheck)
                assertTrue(descriptorCheck in 0 until command.indexOf("dd "))
                assertTrue(command.contains("dd bs=4096 skip=0 count=1 <&3"))
                OneShotShellResult(if (descriptorMatches) 0 else 47, "sample".toByteArray(), byteArrayOf())
            } else OneShotShellResult(0, "file\n6\n$metadata\n".toByteArray(), byteArrayOf())
        }
        val operations = AgentFileOperations(backend)
        val first = JSONObject(operations.readFile(bound.androidPath, maxBytes = 4))
        assertEquals("samp", first.getString("content"))
        assertEquals(input.guestPath, first.getString("path"))
        val next = JSONObject(operations.readFile(bound.androidPath, offsetBytes = first.getLong("next_offset_bytes"), maxBytes = 4,
            expectedRevision = first.getString("revision")))
        assertEquals("le", next.getString("content"))
        assertEquals("LINUX_INPUT_UNMAPPED", JSONObject(operations.readFile("/source/other.txt")).getString("code"))
        assertEquals(2, reads)

        descriptorMatches = false
        val wrongDescriptor = JSONObject(operations.readFile(bound.androidPath, maxBytes = 4))
        assertEquals("LINUX_INPUT_UNMAPPED", wrongDescriptor.getString("code"))
        assertTrue(!wrongDescriptor.has("content"))

        metadata = "1:12:6:10:11:modified:changed"
        val wrongMetadata = JSONObject(operations.readFile(bound.androidPath))
        assertEquals("LINUX_INPUT_UNMAPPED", wrongMetadata.getString("code"))
        assertEquals(3, reads)
    }

    @Test
    fun sessionInputDirectoryMapsToLinuxBridge() {
        val root = "/data/user/0/com.example.app/files/terminal-user/workspace"

        assertEquals(
            "/nexo-inputs/imports/run-input/report.pdf",
            TerminalInputPathMapping.linuxPath(root, "$root/imports/run-input/report.pdf"),
        )
        assertEquals(
            "/nexo-inputs/projects/project/run/files/output.csv",
            TerminalInputPathMapping.linuxPath(root, "$root/./projects//project/run/files/output.csv"),
        )
        assertEquals("/nexo-inputs", TerminalInputPathMapping.linuxPath(root, root))
    }

    @Test
    fun phoneUrisAndForeignPathsHaveNoLinuxPath() {
        val root = "/data/user/0/com.example.app/files/terminal-user/workspace"

        assertNull(TerminalInputPathMapping.linuxPath(root, "content://com.android.providers.media.documents/document/image%3A42"))
        assertNull(TerminalInputPathMapping.linuxPath(root, "/storage/emulated/0/Download/report.pdf"))
        assertNull(TerminalInputPathMapping.linuxPath(root, "imports/run-input/report.pdf"))
        assertNull(TerminalInputPathMapping.linuxPath(root, "$root/../outside.txt"))
    }

    @Test
    fun chrootPayloadMountsSessionInputsReadableBridge() {
        // 纯字符串断言，使用 Android 命名空间的 POSIX 路径。
        val inputs = "/data/user/0/com.example.app/files/terminal-user/workspace"
        val chroot = ShellProcessSupervisor().buildLinuxPayload(
            rootfsPath = "/tree/terminal/debian/rootfs",
            command = "pwd",
            inputsWorkspace = inputs,
        )
        val inputsMount = chroot.lines().first { TerminalRuntime.LINUX_INPUTS_PATH in it }
        assertTrue(inputsMount.contains("nexo_mount_optional"))
        assertTrue(inputsMount.contains(inputs))
    }
}

