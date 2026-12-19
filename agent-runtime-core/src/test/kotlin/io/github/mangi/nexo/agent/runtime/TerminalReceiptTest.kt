package io.github.mangi.nexo.agent.runtime

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class TerminalReceiptTest {
    @Test fun failedPublishDoesNotReturnAnUncommittedReference() {
        val context = RuntimeEnvironment.getApplication()
        val result = AgentRuntimeWire.RunResult("failed-publish", true, "value")
        val handoff = AgentRuntimeWire.EntryHandoff("entry", "xiaoai", "owner")
        val dir = java.io.File(context.noBackupFilesDir, "terminal-receipts")
        val before = dir.listFiles().orEmpty().toSet()
        AgentPendingTerminalReceipt.stage(context, handoff, result)
        val target = (dir.listFiles().orEmpty().toSet() - before).single()
        check(target.delete() && target.mkdir())
        try {
            val failed = runCatching { AgentPendingTerminalReceipt.stage(context, handoff, result) }
            assertTrue(failed.exceptionOrNull() is java.io.IOException)
            assertTrue(target.isDirectory)
            assertEquals(before + target, dir.listFiles().orEmpty().toSet())
        } finally {
            check(target.delete())
        }
    }

    @Test fun delayedCleanupCannotDeleteAReplacement() {
        val context = RuntimeEnvironment.getApplication()
        val result = AgentRuntimeWire.RunResult("receipt-replacement", true, "one")
        val handoff = AgentRuntimeWire.EntryHandoff("entry", "xiaoai", "owner")
        val original = AgentPendingTerminalReceipt.stage(context, handoff, result)
        try {
            val second = AgentPendingTerminalReceipt.stage(context, handoff, result.copy(content = "two"))
            assertEquals(second, AgentPendingTerminalReceipt.read(context, result.runId))
            AgentPendingTerminalReceipt.discardIfCurrent(context, original)
            assertEquals(second, AgentPendingTerminalReceipt.read(context, result.runId))
            AgentPendingTerminalReceipt.discardIfCurrent(context, second)
            assertNull(AgentPendingTerminalReceipt.read(context, result.runId))
        } finally {
            AgentPendingTerminalReceipt.discard(context, result.runId)
        }
    }
}
