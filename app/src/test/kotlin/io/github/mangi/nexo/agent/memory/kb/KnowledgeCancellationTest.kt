package io.github.mangi.nexo.agent.memory.kb

import android.app.Application
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingProvider
import io.github.mangi.nexo.agent.memory.MemoryEmbeddingRegistry
import io.github.mangi.nexo.storage.NexoCoreDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class KnowledgeCancellationTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val previous = MemoryEmbeddingRegistry.provider
    private val cancelled = object : MemoryEmbeddingProvider {
        override val modelId = "cancelled"
        override suspend fun embed(text: String): FloatArray = throw CancellationException("cancelled")
    }

    @After fun reset() {
        MemoryEmbeddingRegistry.provider = previous
        NexoCoreDatabase.closeForTests()
    }

    @Test fun cancelledEmbeddingDoesNotPersistAnImport() {
        MemoryEmbeddingRegistry.provider = cancelled
        assertThrows(CancellationException::class.java) {
            runBlocking {
                KnowledgeBaseRepository.ingestMarkdown(context, "test", "entry", "file", existingId = "cancelled")
            }
        }
        runBlocking { assertNull(KnowledgeBaseRepository.getDocument(context, "cancelled")) }
    }

    @Test fun cancelledQueryDoesNotReturnLexicalResults() {
        MemoryEmbeddingRegistry.provider = null
        runBlocking { KnowledgeBaseRepository.ingestMarkdown(context, "test", "entry", "file") }
        MemoryEmbeddingRegistry.provider = cancelled
        assertThrows(CancellationException::class.java) {
            runBlocking { KnowledgeBaseRepository.search(context, "entry") }
        }
    }
}
