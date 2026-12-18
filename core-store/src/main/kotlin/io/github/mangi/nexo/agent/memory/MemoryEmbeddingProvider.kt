package io.github.mangi.nexo.agent.memory

/** Pluggable text embedding seam (local ONNX/llama.cpp/LiteRT-LM or configured cloud embedding provider). */
interface MemoryEmbeddingProvider {
    val modelId: String
    fun isReady(): Boolean = true
    suspend fun embed(text: String): FloatArray?
}
