package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import io.github.mangi.nexo.data.repository.SubagentConfigSource
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentInvocationTest {
    private val resolved = ResolvedSubagentConfig(
        ModelConfig(baseUrl = "", apiKey = "", model = "m", systemPrompt = ""),
        SubagentConfigSource.PRIMARY, SubagentConfigSource.EXPLICIT, toolsOverride = listOf("*"), maxToolCalls = 3,
    )
    private val args = JSONObject().put("prompt", " task ").put("description", "one   two")
    private fun call() = AgentToolProtocol.ToolCall("id", "subagent", args.toString())

    @Test fun resumeClaimsOnlyItsOwnAttemptAndReleasesOnCancellation() = runBlocking {
        val store = SubagentSessionStore
        val key = "cancel-attempt"
        val previous = store.create(key, SubagentProfile.CODER)
        store.releaseRunning(key, previous)
        args.put("resume", previous.subagentId).put("tools", org.json.JSONArray())
        val cancellation = CancellationException("cancelled")
        val failure = runCatching {
            store.withInvocation(key, call(), { true }, { error("resume read catalog") }) { current ->
                assertTrue(current.readOnly && current.isResume)
                assertFalse(current.profile(resolved) { listOf("read_file") }.isToolAllowed("read_file"))
                val duplicate = store.withInvocation(key, call(), { false }, { emptyList() }) { error("double claim") }
                assertEquals("SUBAGENT_ALREADY_RUNNING", JSONObject(duplicate.content).getString("code"))
                throw cancellation
            }
        }.exceptionOrNull()
        assertEquals(cancellation, failure)
        assertFalse(requireNotNull(store.get(key, previous.subagentId)).running.get())
    }

    @Test fun invalidInputsDoNotClaimSessionsOrReadProfiles() = runBlocking {
        suspend fun reject(code: String) {
            val result = SubagentSessionStore.withInvocation(
                "invalid", call(), { error("unexpected policy read") }, { error("unexpected catalog read") },
            ) { error("unexpected execution") }
            assertEquals(code, JSONObject(result.content).getString("code"))
        }
        args.put("tools", 2)
        reject("INVALID_ARGUMENTS")
        args.remove("tools")
        args.put("resume", "previous").put("subagent_type", "coder")
        reject("RESUME_WITH_TYPE_UNAVAILABLE")
    }

    @Test fun sharedMetadataKeepsResumeAndTerminalFieldsDistinct() = runBlocking {
        SubagentSessionStore.withInvocation("report", call(), { false }, { listOf(SubagentProfile.EXPLORE) }) {
            val profile = it.profile(resolved) { error("not a read-only workflow") }
            val report = SubagentReport(it, profile, resolved) { 12345 }
            assertTrue(report.modelConfig(io.github.mangi.nexo.agent.prompt.PromptRunScope(), "parent prefix")
                .systemPrompt.startsWith("parent prefix\n\n"))
            val success = report.success("full output", 5, "command")
            val completed = JSONObject(success.content)
            assertEquals("command", success.command)
            assertEquals("one two", completed.getString("description"))
            assertEquals(12345, completed.getInt("context_window"))
            assertEquals(5, completed.getInt("tool_calls"))
            assertEquals("full output", completed.getString("summary"))
            val failed = JSONObject(report.failure(false, "failed", "partial", null).content)
            assertEquals(it.subagentId, failed.getString("subagent_id"))
            assertEquals("partial", failed.getString("partial_output"))
            assertTrue(failed.has("resume_hint"))
            val longFailure = JSONObject(report.failure(false, "e".repeat(700), "p".repeat(2000), null).content)
            assertEquals(500, longFailure.getString("message").length)
            assertEquals(1000, longFailure.getString("partial_output").length)
            val cancelled = JSONObject(report.failure(true, "stopped", "", null).content)
            assertFalse(cancelled.has("partial_output") || cancelled.has("resume_hint"))
            success
        }
        Unit
    }

    @Test fun postApprovalRecheckConsumesBudgetButForbiddenNamesDoNot() = runBlocking {
        var allowed = true
        val events = mutableListOf<String>()
        val gate = SubagentToolGate(
            SubagentProfile.CODER, 1, { true }, { _, _ -> allowed },
            authorize = { events.add("authorize"); allowed = false; null },
            checked = { _, ok -> events.add("checked:$ok") },
            rejected = { events.add("rejected") },
            starting = { error("unexpected start") },
            executor = { error("unexpected dispatch") },
        )
        suspend fun code(name: String) = JSONObject(gate.execute(call().copy(name = name)).content).getString("code")
        assertEquals("SUBAGENT_TOOL_FORBIDDEN", code("subagent"))
        assertEquals("SUBAGENT_TOOL_FORBIDDEN", code("read_file"))
        allowed = true
        assertEquals("SUBAGENT_TOOL_BUDGET_EXCEEDED", code("read_file"))
        assertEquals(listOf("checked:false", "rejected", "authorize", "checked:false", "rejected",
            "checked:false", "rejected"), events)
    }
}
