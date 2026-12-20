package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentTerminalFileToolDispatcherTest {
    private val trace = mutableListOf<String>()
    private var enabled = true
    private var onDevice = false
    private var output = "{}"
    private val dispatcher = AgentTerminalFileToolDispatcher(
        enabled = { enabled },
        checkRoot = { trace.add("root"); "{}" },
        prepareProject = { trace.add("prepare") },
        projectTool = { _, _ -> error("unexpected project operation") },
        download = { _, _ -> error("unexpected download") },
        projectArtifacts = { trace.add("project") },
        deliverFile = { _, _ -> trace.add("deliver"); "{}" },
        captureTerminal = { _, _, command -> trace.add("snapshot"); command().also { trace.add("receipt") } },
        captureFile = { _, _, action -> trace.add("capture"); action() },
        executeTool = { _, _ -> trace.add("execute"); output },
        fileTool = { _, _ -> trace.add("file"); "{}" },
        onDeviceRead = {
            if (onDevice) { { _, _ -> trace.add("restricted"); "{}" } } else null
        },
    )

    private fun invoke(name: String, args: JSONObject = JSONObject()) = runBlocking {
        dispatcher.execute(AgentToolProtocol.ToolCall("test", name, args.toString()), args)
    }

    @Test fun disabledToolsNeverProjectOrExecute() {
        enabled = false
        assertEquals("TERMINAL_TOOLS_DISABLED", JSONObject(invoke("terminal").content).getString("code"))
        assertTrue(trace.isEmpty())
    }

    @Test fun restrictedReadIsSelectedAtInvocationAndSkipsProjectPreparation() {
        invoke("read_file")
        assertEquals(listOf("project", "capture", "prepare", "file"), trace)
        trace.clear()
        onDevice = true
        invoke("read_file")
        assertEquals(listOf("project", "capture", "restricted"), trace)
    }

    @Test fun onlyDoublyVerifiedForegroundReceiptsBecomeReferences() {
        output = """{"generated_files":[
            {"artifact_id":"a","label":"accepted","delivery_verified":true,"subject_verified":true},
            {"artifact_id":"b","label":"wrong subject","delivery_verified":true},
            {"artifact_id":"c","label":"pending","subject_verified":true}
        ]}"""
        assertEquals(listOf("a"), invoke("terminal").artifacts.map { it.id })
        assertEquals(listOf("project", "prepare", "snapshot", "execute", "receipt"), trace)
        assertTrue(invoke("terminal_job", JSONObject().put("action", "start")).artifacts.isEmpty())
    }

    @Test fun rootProbeAndExplicitDeliveryBypassNormalExecution() {
        invoke("terminal", JSONObject().put("action", "CHECK_ROOT"))
        invoke("deliver_file")
        assertEquals(listOf("project", "root", "project", "deliver"), trace)
    }
}
