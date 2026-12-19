package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CliWorkflowHandlersTest {
    @Test
    fun invalidOrUnreadableRevisionNeverDispatchesAnAppend() = runBlocking {
        var calls = 0
        var reads = 0
        val handler = WorkflowCliBridgeHandler(
            runner = { _, _, _ -> calls++; JSONObject().put("ok", true) },
            notepadRevision = { reads++; error("store unavailable") },
        )
        val request = CliBridgeRequest("workflow", "note-append", positional = listOf("text"))
        for (revision in listOf("", "-1", "NaN", "9223372036854775808")) {
            val invalid = request.copy(args = mapOf("expected_revision" to revision))
            assertEquals("INVALID_REVISION", handler.handle(invalid).errorCode)
        }
        assertEquals(0, reads)
        assertEquals("WORKFLOW_NOTEPAD_WRITE_FAILED", handler.handle(request).errorCode)
        assertEquals(1, reads)
        assertEquals(0, calls)
    }

    @Test
    fun revisionsUseLongWithoutReplacingTheCallersExpectedRevision() = runBlocking {
        val seen = mutableListOf<Long>()
        var reads = 0
        val handler = WorkflowCliBridgeHandler(
            runner = { scope, tool, args ->
                assertEquals("session", scope)
                assertEquals("notepad_manage", tool)
                seen.add(args.getLong("expected_revision"))
                JSONObject().put("ok", true)
            },
            notepadRevision = { reads++; 19L },
        )
        val request = CliBridgeRequest("workflow", "note-append", positional = listOf("text"), sessionKey = "session")
        assertTrue(handler.handle(request.copy(args = mapOf("expected_revision" to "3000000000"))).ok)
        assertTrue(handler.handle(request.copy(args = mapOf("expected-revision" to "12"))).ok)
        assertTrue(handler.handle(request).ok)
        assertEquals(1, reads)
        assertEquals(listOf(3_000_000_000L, 12L, 19L), seen)
    }

    @Test
    fun partialFailureStopsAggregateAndKeepsTheSpecificError() = runBlocking {
        val tools = mutableListOf<String>()
        val handler = WorkflowCliBridgeHandler(
            runner = { _, tool, _ ->
                tools.add(tool)
                if (tool == "goal_manage") JSONObject().put("ok", false).put("code", "STORE_FAILURE")
                else JSONObject().put("ok", true)
            },
            notepadRevision = { error("unexpected") },
        )
        val response = handler.handle(CliBridgeRequest("workflow", "status"))
        assertEquals("STORE_FAILURE", response.errorCode)
        assertEquals(listOf("plan_manage", "goal_manage"), tools)
    }

    @Test
    fun readsValidateToolEnvelopesAndPreserveCommandBounds() = runBlocking {
        val web = WebCliBridgeHandler { tool, args ->
            assertEquals("web_search", tool)
            assertEquals(20, args.getInt("max_results"))
            JSONObject().put("ok", true)
        }
        val knowledge = KnowledgeCliBridgeHandler { tool, args ->
            assertEquals("knowledge_read_section", tool)
            assertEquals(10, args.getInt("chunk_count"))
            JSONObject().put("content", "missing ok")
        }
        assertTrue(web.handle(CliBridgeRequest("web", "search", mapOf("query" to "x", "limit" to "80"))).ok)
        val read = CliBridgeRequest("knowledge", "read", mapOf("id" to "x", "chunk-count" to "42"))
        assertEquals("KNOWLEDGE_READ_FAILED", knowledge.handle(read).errorCode)
        val schedule = ScheduleCliBridgeHandler { active ->
            assertTrue(active)
            JSONArray().put(JSONObject())
        }
        val result = schedule.handle(CliBridgeRequest("schedule", "list", mapOf("active-only" to "true")))
        assertEquals(1, JSONObject(result.payloadJson).getInt("count"))
    }

    @Test
    fun cancellationDuringRevisionLookupEscapesWithoutWrite() {
        val signal = CancellationException("stop")
        val handler = WorkflowCliBridgeHandler({ _, _, _ -> error("unexpected write") }, { throw signal })
        assertSame(signal, assertThrows(CancellationException::class.java) {
            runBlocking { handler.handle(CliBridgeRequest("workflow", "note-append", positional = listOf("text"))) }
        })
    }
}
