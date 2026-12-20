package io.github.mangi.nexo.agent.terminal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxCliInventoryProbeTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun probesCuratedBinariesAcrossVenvUsrLocalAndUsrBin() {
        val rootfs = temporary.newFolder("ubuntu-rootfs")
        fun install(folder: String, vararg names: String) {
            val bin = File(rootfs, folder).apply { mkdirs() }
            names.forEach { name ->
                File(bin, name).apply {
                    writeText("#!/bin/sh\nexit 0\n")
                    check(setExecutable(true) || canExecute())
                }
            }
        }
        install("opt/nexo/venv/bin", "python3", "pip")
        install("usr/local/bin", "nexo", "uv", "node")
        install("usr/bin", "git", "jq", "random_ignored_tool")
        File(rootfs, "usr/bin/rg").createNewFile()
        File(rootfs, "usr/bin/curl").mkdirs()
        val disabled = File(rootfs, "usr/bin/ffmpeg").apply { writeText("disabled") }
        if (!disabled.setExecutable(false) || disabled.canExecute()) check(disabled.delete())

        val installed = LinuxCliInventoryProbe.probeInstalled(rootfs.absolutePath)
        assertEquals(listOf("nexo", "uv", "python3", "pip", "node", "git", "jq"), installed)
        assertFalse("random_ignored_tool" in installed)
    }

    @Test
    fun compactPromptLineStaysStrictlyUnder200CharsEvenWithAllCuratedBinaries() {
        val line = LinuxCliInventoryProbe.formatCompactPromptLine(LinuxCliInventoryProbe.CURATED_BINARIES)
        assertTrue("Expected non-empty line", line.isNotEmpty())
        assertTrue("Expected line length < 200 but was ${line.length}: $line", line.length < 200)
        assertTrue(line.startsWith("已装CLI: "))
        assertTrue(line.contains("nexo,uv,python3"))
        assertTrue("Expected overflow indicator when list truncated: $line", line.contains("(+") || line.contains("nginx"))

        assertEquals("", LinuxCliInventoryProbe.formatCompactPromptLine(emptyList()))
        val small = LinuxCliInventoryProbe.formatCompactPromptLine(listOf("nexo", "uv", "git"))
        assertEquals("已装CLI: nexo,uv,git", small)
    }
}
