package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.memory.StructuredMemoryTools
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MemoryToolScopeTest {
    private class Entry(override val scope: String, override val status: String) : MemoryRetrievalEntry {
        override val id = "entry"
        override val topic = "topic"
        override val content = "text"
        override val evidence = "human"
        override val source = "chat"
        override val updatedAt = 0L
        override val expiresAt: Long? = null
    }

    private fun handler(enabled: Boolean, writable: Boolean, run: AgentMemoryScope) = AgentMemoryToolHandler(
        operations = StructuredMemoryTools<Entry>(
            settings = { error("no write expected") },
            entries = { scope, _ ->
                listOf(Entry(scope.key, "active"), Entry("global", "active"), Entry(scope.key, "forgotten"))
            },
            describe = { JSONObject().put("scope", it.scope) },
            persist = { error("no write expected") },
        ),
        enabled = { enabled }, writable = writable,
        memoryScope = AgentMemoryScope.GLOBAL, allowGlobalScope = false,
        writeSource = "conversation:1", writeEvidence = "", projectScope = null, runScope = run,
    )

    @Test
    fun implicitScopeCannotBypassTheGlobalReadGuard() {
        val tools = handler(true, true, AgentMemoryScope.GLOBAL)
        assertThrows(InvalidToolArgumentException::class.java) { runBlocking { tools.read(JSONObject()) } }
    }

    @Test
    fun directCallsCannotBypassDisabledOrReadOnlyPermissions() = runBlocking {
        val run = AgentMemoryScope.conversation("1")
        val disabled = handler(false, true, run)
        assertEquals("MEMORY_DISABLED", JSONObject(disabled.read(JSONObject())).getString("code"))
        assertEquals("MEMORY_DISABLED", JSONObject(disabled.write(JSONObject())).getString("code"))
        val readOnly = handler(true, false, run)
        assertEquals("REAL_MEMORY_READ_ONLY", JSONObject(readOnly.write(JSONObject())).getString("code"))
        val rows = JSONObject(readOnly.read(JSONObject())).getJSONArray("entries")
        assertEquals(1, rows.length())
        assertEquals(run.key, rows.getJSONObject(0).getString("scope"))
    }
}
