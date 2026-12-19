package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpPortableImportTest {
    private val first = McpServerSetting("a", "First", "https://example.org/one")
    private val second = McpServerSetting("b", "Second", "https://example.org/two")

    @Test fun cancellationAtCommitRollsBackTheLastWriteAndStopsImport() = runBlocking {
        val inserted = mutableListOf<String>()
        val deleted = mutableListOf<String>()
        val job = launch {
            val caller = coroutineContext[Job]!!
            val service = McpPortableConfigService({ emptyList() }, { server ->
                inserted.add(server.id)
                caller.cancel()
                server
            }, { deleted += it })
            service.importJson(McpPortableCodec.encode(listOf(first, second)))
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, inserted.size)
        assertEquals(inserted, deleted)
    }

    @Test fun staleStdioUrlDoesNotDuplicateAnExistingProcess() = runBlocking {
        val stdin = first.copy(transportType = McpTransportType.STDIO, stdioCommand = "node")
        val service = McpPortableConfigService({ listOf(stdin) }, { error("duplicate") }, { error("no insert") })
        val result = service.importJson(service.exportJson())
        assertEquals(1, result.skippedDuplicates)
        assertEquals(0, result.imported)
    }
}
