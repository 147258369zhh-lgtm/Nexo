package io.github.mangi.nexo.agent.model

/** Default capabilities inferred from model metadata when upstream /models omits them. */
data class InferredModelCapabilities(
    val contextWindow: Int? = null,
    val supportsTools: Boolean? = null,
    val supportsReasoning: Boolean? = null,
    val supportsVisionInput: Boolean? = null,
    val supportsImageOutput: Boolean? = null,
)

/** Infers sane baseline capabilities for catalog & relay models without overriding explicit upstream flags. */
object ModelCapabilityInference {
    private val NON_CHAT_MARKERS = listOf(
        "embedding", "rerank", "asr", "whisper", "paraformer", "sensevoice", "gummy",
        "tts", "speech", "voice", "cosyvoice", "sambert", "video", "veo-", "music",
        "moderation", "ocr",
    )

    private val DEDICATED_IMAGE_PREFIXES = listOf(
        "dall-e", "gpt-image", "flux", "stable-diffusion", "wanx", "hidream",
        "wan2.6-t2i", "wan2.6-image", "qwen-image", "doubao-seedream", "grok-imagine-image", "imagen",
    )

    private val IMAGE_OUTPUT_MODELS = listOf(
        "gpt-image", "dall-e", "imagen", "flux", "wan2.6-t2i", "wan2.6-image",
        "qwen-image", "doubao-seedream", "grok-imagine-image",
        "gemini-2.0-flash-exp-image", "gemini-2.5-flash-image", "gemini-3-pro-image",
    )

    private val REASONING_MARKERS = listOf(
        "r1", "reasoner", "thinking", "qwq", "qvq",
        "o1", "o3", "o4", "gpt-5", "gpt-6",
        "claude-3-7", "claude-3.7", "claude-4", "claude-5", "claude-sonnet-4", "claude-opus-4", "claude-fable",
        "gemini-2.5", "gemini-3", "gemini-4",
        "qwen3", "deepseek-v3.2", "deepseek-v4", "glm-4.5", "glm-5",
        "kimi-k2", "kimi-k3", "grok-3-mini", "grok-4", "mimo", "step-3", "step-5",
    )

    private val VISION_MARKERS = listOf(
        "gpt-4o", "gpt-4.1", "gpt-5", "gpt-6", "o3", "o4",
        "claude-3", "claude-4", "claude-5", "claude-sonnet", "claude-opus", "claude-fable",
        "gemini-", "qwen-vl", "qwen2.5-vl", "qwen3-vl", "qwen3.7", "qwen3.8", "qvq",
        "glm-4v", "glm-4.5v", "glm-5", "kimi-k2.5", "kimi-k3",
        "grok-2-vision", "grok-3", "grok-4", "vision", "-vl", "pixtral", "llava",
        "gemma-3", "gemma-4", "minicpm-v",
    )

    fun medianContextWindow(windows: List<Int>): Int? {
        val sorted = windows.filter { it >= 8_192 }.sorted()
        if (sorted.isEmpty()) return null
        return sorted[sorted.size / 2]
    }

    fun infer(
        modelId: String,
        ownedBy: String? = null,
        isLocal: Boolean = false,
        catalogMedianContext: Int? = null,
    ): InferredModelCapabilities {
        val id = modelId.trim().lowercase()
        val owner = ownedBy?.trim()?.lowercase().orEmpty()
        if (id.isBlank()) return InferredModelCapabilities()

        val imageOutput = IMAGE_OUTPUT_MODELS.any { marker -> marker in id }
        val dedicatedMedia = NON_CHAT_MARKERS.any { it in id } ||
            DEDICATED_IMAGE_PREFIXES.any { id.startsWith(it) || "/$it" in id }
        if (dedicatedMedia) {
            return InferredModelCapabilities(
                supportsTools = false,
                supportsImageOutput = if (imageOutput) true else null,
            )
        }

        val contextWindow = inferContextWindow(id, owner, isLocal, catalogMedianContext)
        val supportsReasoning = REASONING_MARKERS.any { matchesToken(id, it) }
        val supportsVision = VISION_MARKERS.any { matchesToken(id, it) }

        return InferredModelCapabilities(
            contextWindow = contextWindow,
            supportsTools = true,
            supportsReasoning = if (supportsReasoning) true else null,
            supportsVisionInput = if (supportsVision) true else null,
            supportsImageOutput = if (imageOutput) true else null,
        )
    }

    private fun inferContextWindow(
        id: String,
        owner: String,
        isLocal: Boolean,
        catalogMedianContext: Int?,
    ): Int {
        return when {
            id.contains("gemini-2") || id.contains("gemini-3") || id.contains("gemini-4") -> 1_048_576
            id.contains("grok-4-fast") || id.contains("grok-4.1-fast") -> 2_000_000
            id.contains("claude-5") || id.contains("claude-fable") || id.contains("claude-opus-4-8") ||
                id.contains("claude-sonnet-5") || id.contains("claude-opus-5") ||
                id.contains("claude-sonnet-4-6") || id.contains("claude-opus-4-6") -> 1_000_000
            id.contains("claude-3-5") || id.contains("claude-3.5") ||
                id.contains("claude-3-7") || id.contains("claude-3.7") ||
                id.contains("claude-4") || id.contains("claude-sonnet-4") ||
                id.contains("claude-opus-4") || id.contains("claude-haiku-4") -> 200_000
            id.contains("gpt-4.1") || id.contains("gpt-5") || id.contains("gpt-6") -> 1_000_000
            id.contains("deepseek-v4") || id.contains("deepseek-flash") || id.contains("deepseek-r2") -> 1_048_576
            id.contains("kimi-k3") -> 1_048_576
            id.contains("qwen3.7") || id.contains("qwen3.8") || id.contains("qwen3-7") || id.contains("qwen3-8") ||
                id.contains("qwen-long") -> 1_000_000
            id.contains("mimo-v2.5") || id.contains("mimo-v2.6") || id.contains("mimo-v2-5") || id.contains("mimo-v2-6") -> 1_000_000
            id.contains("minimax-m3") || id.contains("minimax-m2") || id.contains("minimax-01") -> 1_000_000
            id.contains("step-5") -> 1_000_000
            id.contains("kimi-k2") || id.contains("step-3.7") || id.contains("step-3-7") ||
                id.contains("grok-4") -> 256_000
            matchesToken(id, "o3") || matchesToken(id, "o4") || id.contains("glm-5") -> 200_000
            matchesToken(id, "o1") || id.contains("gpt-4o") || id.contains("gpt-4-turbo") -> 128_000
            id.contains("qwen") || id.contains("qwq") || id.contains("deepseek") ||
                id.contains("glm-4") ||
                id.contains("kimi") || id.contains("moonshot") || owner == "moonshot" ||
                id.contains("grok-2") || id.contains("grok-3") ||
                id.contains("mimo") || id.contains("step-") -> 131_072
            catalogMedianContext != null && catalogMedianContext >= 8_192 -> catalogMedianContext
            isLocal -> 32_768
            else -> 128_000
        }
    }

    private fun matchesToken(id: String, marker: String): Boolean {
        if (marker.length <= 3 && !marker.endsWith("-")) {
            return Regex("(^|[-_/:.])${Regex.escape(marker)}($|[-_/:.])").containsMatchIn(id)
        }
        return marker in id
    }
}
