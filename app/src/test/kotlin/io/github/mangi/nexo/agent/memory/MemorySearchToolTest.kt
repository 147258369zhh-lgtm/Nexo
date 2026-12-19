package io.github.mangi.nexo.agent.memory

import android.app.Application
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.AgentMemoryReadResult
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.data.repository.AgentMemorySnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MemorySearchToolTest {
    private val call = AgentToolProtocol.ToolCall("1", "memory_search", "{\"query\":\"release\"}")
    private val project = AgentMemoryScope.project("a")
    private fun read(content: String) = AgentMemoryReadResult(
        AgentMemorySnapshot(content, "rev", content.length, 1), content, 1, 1, false, 1)

    @Test fun failedSourcesReturnOtherAllowedDocumentsAndReportFailure() = runBlocking {
        val visited = mutableListOf<String>()
        val tool = createMemorySearchTool(RuntimeEnvironment.getApplication(), listOf(AgentMemoryScope.GLOBAL, project, project),
            searchReviewed = { _, _, _ -> error("database unavailable") },
            readDocument = { scope, _, _ ->
                visited += scope.key
                if (scope == AgentMemoryScope.GLOBAL) error("document unavailable") else read("release details")
            }, isEnabled = { true }, includeArchivedDocuments = true)
        val result = JSONObject(tool.execute(call).content)
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getBoolean("partial"))
        assertEquals(listOf("global", "project:a"), visited)
        assertEquals("project:a", result.getJSONArray("documents").getJSONObject(0).getString("scope"))
        assertEquals(2, result.getJSONArray("unavailable_sources").length())
        assertEquals("unavailable", result.getJSONObject("retrieval").getString("status"))
    }

    @Test fun cancellationIsPropagatedAndDisabledMemoryIsNotRead() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val cancelled = createMemorySearchTool(context, listOf(project), searchReviewed = { _, _, _ -> throw CancellationException() },
            isEnabled = { true })
        assertThrows(CancellationException::class.java) { runBlocking { cancelled.execute(call) } }
        val disabled = createMemorySearchTool(context, listOf(project), searchReviewed = { _, _, _ -> error("must not read") },
            isEnabled = { false })
        assertFalse(JSONObject(disabled.execute(call).content).getBoolean("ok"))
    }

    @Test fun runStopAndInterruptionNeverBecomePartialResults() {
        for (signal in listOf(io.github.mangi.nexo.agent.runtime.AgentRunCancelledException(), InterruptedException())) {
            val tool = createMemorySearchTool(RuntimeEnvironment.getApplication(), listOf(project),
                searchReviewed = { _, _, _ -> throw signal }, isEnabled = { true },
                includeArchivedDocuments = true, readDocument = { _, _, _ -> error("must stop") })
            val failure = runCatching { runBlocking { tool.execute(call) } }.exceptionOrNull()
            assertSame(signal, failure)
        }
    }

    @Test fun allSourcesFailIsNotReportedAsSuccess() = runBlocking {
        val tool = createMemorySearchTool(RuntimeEnvironment.getApplication(), listOf(project),
            searchReviewed = { _, _, _ -> error("database unavailable") },
            readDocument = { _, _, _ -> error("document unavailable") }, isEnabled = { true }, includeArchivedDocuments = true)
        val result = JSONObject(tool.execute(call).content)
        assertFalse(result.getBoolean("ok"))
        assertEquals(2, result.getJSONArray("unavailable_sources").length())
    }
}
