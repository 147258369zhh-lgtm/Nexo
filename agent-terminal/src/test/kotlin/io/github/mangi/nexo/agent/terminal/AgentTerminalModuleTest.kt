package io.github.mangi.nexo.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTerminalModuleTest {
    @Test fun fileReadersShareTheSameDefaultLimits() {
        val defaults = io.github.mangi.nexo.data.repository.AgentRuntimeLimits.DEFAULT
        assertEquals(defaults.fileReadMaxKb * 1024, FileToolTextReader.maxReadLimitBytes())
        assertEquals(defaults.fileWriteMaxKb * 1024, RuntimeFileTransferLimits.writeBytes)
    }

    @Test
    fun shellQuoteAndGlobContractsWorkCleanly() {
        assertEquals("'hello'\\''world'", shellQuote("hello'world"))
        assertEquals("proot", LinuxExecutionBackend.PROOT.wireName)
        val mount = SharedFolderMount(name = "docs", sourcePath = "/sdcard/Documents")
        assertEquals("docs", mount.name)
        assertTrue(FileToolGlob("src/**/*.kt").matches("src/main/App.kt"))
    }
}
