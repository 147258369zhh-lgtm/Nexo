package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCapabilityInferenceTest {
    @Test
    fun infersReasoningVisionToolsAndContextForFlagshipChatModels() {
        val gemini = ModelCapabilityInference.infer("gemini-2.5-pro")
        assertEquals(1_048_576, gemini.contextWindow)
        assertEquals(true, gemini.supportsTools)
        assertEquals(true, gemini.supportsReasoning)
        assertEquals(true, gemini.supportsVisionInput)

        val relayQwen = ModelCapabilityInference.infer("qwen3-235b-a22b")
        assertEquals(131_072, relayQwen.contextWindow)
        assertEquals(true, relayQwen.supportsTools)
        assertEquals(true, relayQwen.supportsReasoning)

        val unknownRelay = ModelCapabilityInference.infer("my-custom-chat-v2", catalogMedianContext = 200_000)
        assertEquals(200_000, unknownRelay.contextWindow)
        assertEquals(true, unknownRelay.supportsTools)

        assertEquals(1_048_576, ModelCapabilityInference.infer("deepseek/deepseek-v4-pro").contextWindow)
        assertEquals(1_000_000, ModelCapabilityInference.infer("qwen3.8-max").contextWindow)
        assertEquals(1_048_576, ModelCapabilityInference.infer("kimi-k3").contextWindow)
        assertEquals(1_000_000, ModelCapabilityInference.infer("MiniMax-M3").contextWindow)
        assertEquals(1_000_000, ModelCapabilityInference.infer("mimo-v2.6-pro").contextWindow)
        assertEquals(1_000_000, ModelCapabilityInference.infer("step-5-preview").contextWindow)
    }

    @Test
    fun excludesDedicatedNonChatAndImageOnlyModelsFromTools() {
        val embedding = ModelCapabilityInference.infer("text-embedding-3-large")
        assertFalse(embedding.supportsTools ?: true)
        assertNull(embedding.contextWindow)

        val img = ModelCapabilityInference.infer("gpt-image-1")
        assertEquals(false, img.supportsTools)
        assertEquals(true, img.supportsImageOutput)
    }
}
