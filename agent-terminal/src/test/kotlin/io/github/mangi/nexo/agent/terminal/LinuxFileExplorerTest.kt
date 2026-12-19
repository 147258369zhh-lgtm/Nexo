package io.github.mangi.nexo.agent.terminal

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxFileExplorerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val rootfsDir = File("/data/user/0/com.example.app/files/terminal/debian/rootfs")

    @Test
    fun resolveHostPathNormalizesRootAndBlank() {
        assertEquals(rootfsDir.path, LinuxFileExplorer.resolveHostPath(rootfsDir, "/"))
        assertEquals(rootfsDir.path, LinuxFileExplorer.resolveHostPath(rootfsDir, ""))
        assertEquals(rootfsDir.path, LinuxFileExplorer.resolveHostPath(rootfsDir, "   "))
    }

    @Test
    fun resolveHostPathRejectsEscapeAboveRoot() {
        assertNull(LinuxFileExplorer.resolveHostPath(rootfsDir, "/../escape"))
        assertNull(LinuxFileExplorer.resolveHostPath(rootfsDir, "/a/../../b"))
    }

    @Test
    fun resolveHostPathRejectsRelativeAndControlChars() {
        assertNull(LinuxFileExplorer.resolveHostPath(rootfsDir, "etc/passwd"))
        assertNull(LinuxFileExplorer.resolveHostPath(rootfsDir, "etc"))
        assertNull(LinuxFileExplorer.resolveHostPath(rootfsDir, "/etc/evil\npath"))
    }

    @Test
    fun resolveHostPathCollapsesDotsAndDuplicateSlashes() {
        assertEquals(
            File(rootfsDir, "/etc/passwd").path,
            LinuxFileExplorer.resolveHostPath(rootfsDir, "/etc//passwd"),
        )
        assertEquals(
            File(rootfsDir, "/etc/passwd").path,
            LinuxFileExplorer.resolveHostPath(rootfsDir, "/etc/./passwd"),
        )
        assertEquals(
            File(rootfsDir, "/a/c").path,
            LinuxFileExplorer.resolveHostPath(rootfsDir, "/a/b/../c"),
        )
    }

    @Test
    fun parseStatOutputReadsTypesSizesAndNames() {
        val entries = LinuxFileExplorer.parseStatOutput(
            """
            directory|4096|1700000000|etc
            regular file|123|1700000001|hello world.txt
            regular file|5|1700000002|中文名
            """.trimIndent(),
        )
        assertEquals(3, entries.size)
        val dir = entries.first { it.name == "etc" }
        assertTrue(dir.isDir)
        assertEquals(4096L, dir.sizeBytes)
        assertEquals(1700000000L, dir.mtimeEpochSeconds)
        val spaced = entries.first { it.name == "hello world.txt" }
        assertFalse(spaced.isDir)
        assertEquals(123L, spaced.sizeBytes)
        assertTrue(entries.any { it.name == "中文名" })
    }

    @Test
    fun parseStatOutputToleratesPipesInFileName() {
        val entries = LinuxFileExplorer.parseStatOutput("regular file|5|1700000003|weird|name")
        assertEquals(1, entries.size)
        assertEquals("weird|name", entries[0].name)
    }

    @Test
    fun parseStatOutputSkipsMalformedAndGlobResidueLines() {
        val entries = LinuxFileExplorer.parseStatOutput(
            """
            garbage
            directory|abc|1700000000|bad-size
            regular file|5|1700000000|*
            regular file|5|1700000000|.[!.]*
            regular file|5|1700000000|ok
            """.trimIndent(),
        )
        assertEquals(listOf("ok"), entries.map { it.name })
    }

    @Test
    fun parseStatOutputSortsDirectoriesBeforeFilesByName() {
        val entries = LinuxFileExplorer.parseStatOutput(
            """
            regular file|1|1700000000|aaa
            directory|4096|1700000000|zzz
            directory|4096|1700000000|abc
            regular file|1|1700000000|bbb
            """.trimIndent(),
        )
        assertEquals(listOf("abc", "zzz", "aaa", "bbb"), entries.map { it.name })
    }

    @Test
    fun resolveHostPathMapsChrootWorkspaceInputsAndSharedMountsDirectly() {
        val workspaceDir = tempFolder.newFolder("host-workspace")
        val inputsDir = tempFolder.newFolder("host-inputs")
        val sharedDl = tempFolder.newFolder("shared-dl")
        val mounts = listOf(SharedFolderMount(name = "dl", sourcePath = sharedDl.path))

        assertEquals(
            workspaceDir.path,
            LinuxFileExplorer.resolveHostPath(rootfsDir, "/workspace", workspaceDir, inputsDir, mounts),
        )
        assertEquals(
            File(workspaceDir, "reports/summary.md").path,
            LinuxFileExplorer.resolveHostPath(rootfsDir, "/workspace/reports/summary.md", workspaceDir, inputsDir, mounts),
        )
        assertEquals(
            File(inputsDir, "notes.txt").path,
            LinuxFileExplorer.resolveHostPath(rootfsDir, "/nexo-inputs/notes.txt", workspaceDir, inputsDir, mounts),
        )
        assertEquals(
            File(sharedDl, "photo.jpg").path,
            LinuxFileExplorer.resolveHostPath(rootfsDir, "/workspace/mounts/dl/photo.jpg", workspaceDir, inputsDir, mounts),
        )
    }

    @Test
    fun resolveHostPathResolvesGuestAbsoluteSymlinksRelativeToRootfs() {
        val rootfs = tempFolder.newFolder("rootfs")
        val usrBin = File(rootfs, "usr/bin").apply { mkdirs() }
        val nodeDir = File(rootfs, "opt/nexo/node/v26/bin").apply { mkdirs() }
        File(nodeDir, "node").writeText("#!/bin/sh\n")
        File(rootfs, "usr/local/bin").mkdirs()

        val symlinksSupported = runCatching {
            Files.createSymbolicLink(File(rootfs, "bin").toPath(), Paths.get("/usr/bin"))
            Files.createSymbolicLink(File(rootfs, "usr/local/bin/node").toPath(), Paths.get("/opt/nexo/node/v26/bin/node"))
            Files.createSymbolicLink(File(rootfs, "sdcard").toPath(), Paths.get("/storage/emulated/0"))
            Files.createSymbolicLink(File(rootfs, "loopA").toPath(), Paths.get("/loopB"))
            Files.createSymbolicLink(File(rootfs, "loopB").toPath(), Paths.get("/loopA"))
            true
        }.getOrDefault(false)
        if (!symlinksSupported) return

        assertEquals(
            File(usrBin, "sh").path,
            LinuxFileExplorer.resolveHostPath(rootfs, "/bin/sh", workspaceDir = null, inputsDir = null, sharedMounts = emptyList()),
        )
        assertEquals(
            File(nodeDir, "node").path,
            LinuxFileExplorer.resolveHostPath(rootfs, "/usr/local/bin/node", workspaceDir = null, inputsDir = null, sharedMounts = emptyList()),
        )
        assertEquals(
            File("/storage/emulated/0/Download").path,
            LinuxFileExplorer.resolveHostPath(rootfs, "/sdcard/Download", workspaceDir = null, inputsDir = null, sharedMounts = emptyList()),
        )
        assertNull(
            LinuxFileExplorer.resolveHostPath(rootfs, "/loopA", workspaceDir = null, inputsDir = null, sharedMounts = emptyList()),
        )
    }
}
