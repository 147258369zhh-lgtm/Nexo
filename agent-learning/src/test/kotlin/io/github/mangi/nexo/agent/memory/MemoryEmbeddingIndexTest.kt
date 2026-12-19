package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryVectorCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MemoryEmbeddingIndexTest {
    private class Provider(private val onEmbed: Provider.() -> FloatArray) : MemoryEmbeddingProvider {
        override var modelId = "first"
        override suspend fun embed(text: String): FloatArray = onEmbed()
    }

    @Test
    fun changingModelDuringInferenceProducesNoScore() = runBlocking {
        val provider = Provider { modelId = "second"; floatArrayOf(1f) }
        assertNull(MemoryEmbeddingIndex.query(provider, "query"))
    }

    @Test
    fun unusableRowsAreNotReportedAsNeutralMatches() = runBlocking {
        val vector = floatArrayOf(1f, 0f)
        val index = requireNotNull(MemoryEmbeddingIndex.query(Provider { vector }, "query"))
        val blob = MemoryVectorCodec.encode(vector)
        assertEquals(1.0, index.score("first", 2, blob)!!, 1e-8)
        assertNull(index.score("second", 2, blob))
        assertNull(index.score("first", 1, blob))
        assertNull(index.score("first", 2, blob.copyOf(5)))
        assertNull(index.score("first", 2, MemoryVectorCodec.encode(FloatArray(2))))
        assertNull(index.score("first", 2, blob.apply { fill(0, 0, 4) }))
        assertNull(MemoryEmbeddingIndex.query(Provider { floatArrayOf(Float.NaN) }, "query"))
    }

    @Test
    fun cancellationIsNotDowngradedToAnEmptyScore() {
        assertThrows(CancellationException::class.java) {
            runBlocking { MemoryEmbeddingIndex.query(Provider { throw CancellationException("cancelled") }, "query") }
        }
    }
}
