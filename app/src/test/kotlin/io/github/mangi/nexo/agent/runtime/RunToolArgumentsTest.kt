package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentTerminalToolCatalog
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class RunToolArgumentsTest {
    @Test fun oneSelectedFileFillsTheMissingReadPathAfterWireRoundTrip() {
        val path = "/sdcard/Download/fixture.csv"
        val scope = PromptRunScope(explicitFilePaths = listOf(path))
        val restored = PromptRunScope.fromJson(scope.toJson().toString())
        val call = AgentToolProtocol.ToolCall("1", "read_file", "{\"offset_bytes\":12}")

        val prepared = RunToolArguments.bindExplicitFile(call, restored.explicitFilePaths)
        assertEquals(call.id, prepared.id)
        assertEquals(path, JSONObject(prepared.argumentsJson).getString("path"))
        assertEquals(12, JSONObject(prepared.argumentsJson).getInt("offset_bytes"))
    }

    @Test fun bindingPreservesExplicitTargetsAndDoesNotGuessForWritesOrAmbiguity() {
        val paths = listOf("/sdcard/Download/one.txt", "/sdcard/Download/two.txt")
        val read = AgentToolProtocol.ToolCall("1", "read_file", "{}")
        assertSame(read, RunToolArguments.bindExplicitFile(read, paths))
        val write = read.copy(name = "write_file")
        assertSame(write, RunToolArguments.bindExplicitFile(write, paths.take(1)))
        val explicit = read.copy(argumentsJson = "{\"path\":\"/sdcard/other.txt\"}")
        assertSame(explicit, RunToolArguments.bindExplicitFile(explicit, paths.take(1)))
    }

    @Test fun terminalCommandRequirementFollowsTheSelectedAction() {
        assertEquals("command", AgentTerminalToolCatalog.missingActionParameter("terminal", JSONObject()))
        assertNull(AgentTerminalToolCatalog.missingActionParameter("terminal", JSONObject().put("action", "check_root")))
        assertNull(AgentTerminalToolCatalog.missingActionParameter("terminal", JSONObject().put("command", "fixture")))
        assertEquals("session_id", AgentTerminalToolCatalog.missingActionParameter("terminal", JSONObject().put("action", "close")))
        assertEquals("job_id", AgentTerminalToolCatalog.missingActionParameter("terminal_job", JSONObject().put("action", "wait")))
    }
}
