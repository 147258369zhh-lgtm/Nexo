package io.github.mangi.nexo.agent.model

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolFailureCircuitTest {
    @Test fun opensAfterThreeFailuresAndKeepsOtherToolsAvailable() = runBlocking {
        val circuit = ToolFailureCircuit()
        var calls = 0
        repeat(3) {
            circuit.execute("cloud_media") {
                calls++
                AgentToolProtocol.ToolResult("""{"ok":false}""")
            }
        }
        val blocked = circuit.execute("cloud_media") {
            calls++
            AgentToolProtocol.ToolResult("""{"ok":true}""")
        }
        assertEquals(3, calls)
        assertEquals("TOOL_FAILURE_CIRCUIT_OPEN", JSONObject(blocked.content).getString("code"))
        assertEquals(false, JSONObject(blocked.content).getBoolean("retryable"))
        circuit.execute("other") { calls++; AgentToolProtocol.ToolResult("""{"ok":true}""") }
        assertEquals(4, calls)
    }

    @Test fun successResetsFailures() = runBlocking {
        val circuit = ToolFailureCircuit()
        suspend fun result(ok: Boolean) = circuit.execute("tool") {
            AgentToolProtocol.ToolResult("""{"ok":$ok}""")
        }
        result(false)
        result(false)
        result(true)
        result(false)
        result(false)
        assertEquals(true, JSONObject(result(true).content).getBoolean("ok"))
    }

    @Test fun sameToolConcurrentCallsStopAtThreeFailures() = runBlocking {
        val circuit = ToolFailureCircuit()
        var calls = 0
        val results = List(6) {
            async {
                circuit.execute("tool") {
                    calls++
                    AgentToolProtocol.ToolResult("""{"ok":false}""")
                }
            }
        }.awaitAll()
        assertEquals(3, calls)
        assertEquals(3, results.count { JSONObject(it.content).optString("code") == "TOOL_FAILURE_CIRCUIT_OPEN" })
    }
    @Test fun lateReadSuccessDoesNotReopenTheCircuit() = runBlocking {
        val circuit = ToolFailureCircuit()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val late = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            circuit.execute("read_file", parallel = true) {
                release.await()
                AgentToolProtocol.ToolResult("""{"ok":true}""")
            }
        }
        repeat(3) {
            circuit.execute("read_file", parallel = true) { AgentToolProtocol.ToolResult("""{"ok":false}""") }
        }
        release.complete(Unit)
        late.await()
        val blocked = circuit.execute("read_file", parallel = true) { error("must not run") }
        assertEquals("TOOL_FAILURE_CIRCUIT_OPEN", JSONObject(blocked.content).getString("code"))
    }
}
