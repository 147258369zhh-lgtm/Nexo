package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.skill.SkillContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelSpeedAndMetricsTest {
    @Test
    fun pureChatLocalPromptIsUltraCompact() {
        val config = ModelConfig(
            providerId = "nexo-local-model-runtime-gguf",
            providerName = "Gemma Local",
            baseUrl = "local://",
            apiKey = "",
            model = "gemma-3-1b",
            systemPrompt = "",
            supportsTools = false,
        )
        val initial = AgentPromptBuilder.buildInitialMessages(
            config = config,
            prompt = "你好",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            roleplayContext = null,
            promptInjection = ResolvedPromptInjection(),
        )
        assertEquals(1, initial.systemCount)
        val systemContent = initial.messages.getJSONObject(0).getString("content")
        assertTrue("Expected compact prompt <= 80 chars, was ${systemContent.length}", systemContent.length <= 80)
    }
}
