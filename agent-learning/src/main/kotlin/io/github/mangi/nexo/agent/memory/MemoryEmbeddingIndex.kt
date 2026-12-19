package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry
import io.github.zhh_lgtm.nexo.memory.MemoryVectorCodec
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** A query vector is meaningful only for rows from the same model with a valid Int8 payload. */
class MemoryEmbeddingIndex private constructor(
    private val modelId: String,
    private val vector: FloatArray,
) {
    fun score(rowModelId: String, dimension: Int, blob: ByteArray): Double? {
        if (rowModelId != modelId || dimension != vector.size || blob.size != dimension + 4) return null
        val scale = ByteBuffer.wrap(blob, 0, 4).order(ByteOrder.BIG_ENDIAN).getFloat()
        if (!scale.isFinite() || scale <= 0f || (4 until blob.size).none { blob[it].toInt() != 0 }) return null
        val cosine = MemoryVectorCodec.cosineSimilarity(vector, blob)
        return ((cosine + 1.0) * 0.5).coerceIn(0.0, 1.0)
    }

    companion object {
        suspend fun query(provider: MemoryEmbeddingProvider, text: String): MemoryEmbeddingIndex? =
            encode(provider, text.take(1_000))

        suspend fun index(
            entry: MemoryRetrievalEntry,
            provider: MemoryEmbeddingProvider?,
            persist: suspend (String, Int, ByteArray) -> Boolean,
        ): Boolean {
            if (provider == null || entry.status != "active" || entry.content.isBlank()) return false
            val index = encode(provider, "${entry.topic}\n${entry.content}".take(1_500)) ?: return false
            val blob = MemoryVectorCodec.encode(index.vector)
            if ((4 until blob.size).none { blob[it].toInt() != 0 }) return false
            currentCoroutineContext().ensureActive()
            return persist(index.modelId, index.vector.size, blob)
        }

        private suspend fun encode(provider: MemoryEmbeddingProvider, text: String): MemoryEmbeddingIndex? {
            if (text.isBlank() || !provider.isReady()) return null
            val modelId = provider.modelId.takeIf(String::isNotBlank) ?: return null
            currentCoroutineContext().ensureActive()
            val vector = provider.embed(text) ?: return null
            currentCoroutineContext().ensureActive()
            if (provider.modelId != modelId || !vector.all(Float::isFinite) || vector.none { it != 0f }) return null
            return MemoryEmbeddingIndex(modelId, vector)
        }
    }
}
