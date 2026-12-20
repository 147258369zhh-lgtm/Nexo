package io.github.mangi.nexo.agent.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class RunToolResourcesTest {
    @Test fun failedConstructionAndCancellationStillReleaseTheDisplayHook() {
        val handles = RunToolResources()
        val order = mutableListOf<String>()
        handles.retain { order.add("display") }
        handles.retain { order.add("terminal"); throw CancellationException("stop") }
        assertThrows(CancellationException::class.java) { handles.close() }
        handles.close()
        assertEquals(listOf("terminal", "display"), order)
        assertNotEquals(RunToolAdmission.resource("terminal", true), RunToolAdmission.resource("launch_app", true))
        assertEquals(RunToolAdmission.resource("write_file", true), RunToolAdmission.resource("apply_patch", true))
    }
    @Test fun cleanupContinuesAfterCancellation() = kotlinx.coroutines.runBlocking {
        val resources = RunToolResources()
        val order = mutableListOf<String>()
        val stop = CancellationException("stop")
        val failure = resources.cleanup(
            { order.add("first"); throw stop },
            { order.add("second") },
        )
        assertSame(stop, failure)
        assertEquals(listOf("first", "second"), order)
    }

    @Test fun backgroundTerminalUsesFilesystemResource() {
        val terminal = RunToolAdmission.resource("terminal", true)
        assertEquals(terminal, RunToolAdmission.resource("terminal_job", true))
        assertEquals(terminal, RunToolAdmission.resource("terminal_daemon", true))
        assertNotEquals(terminal, RunToolAdmission.resource("launch_app", true))
    }

}
