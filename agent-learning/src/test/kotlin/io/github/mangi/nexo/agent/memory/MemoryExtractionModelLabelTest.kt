package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelRoleSettings
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class MemoryExtractionModelLabelTest {
    @Test
    fun resolvesInternalOrRemoteIdsAndUsesTheOriginalRoleOrder() = runBlocking {
        val provider = OpenAiCompatibleProviderSetting(
            id = "p", name = "p", baseUrl = "", models = listOf(Model("local", "remote", "Display")),
        )
        val config = ModelConfig(providerId = "p", model = "local", baseUrl = "", apiKey = "", systemPrompt = "")
        val roles = ModelRoleSettings(memoryModelId = "local", auxiliaryModelId = "other")
        assertEquals("Display · 专属", resolveMemoryExtractionModelLabel(roles, listOf(provider)) { config })
        val auxiliary = roles.copy(memoryModelId = null)
        assertEquals("Display · 辅助", resolveMemoryExtractionModelLabel(auxiliary, listOf(provider)) {
            config.copy(model = "remote")
        })
        assertEquals("local · 主模型", resolveMemoryExtractionModelLabel(ModelRoleSettings(), emptyList()) { config })
        assertEquals("未配置", resolveMemoryExtractionModelLabel(roles, emptyList()) { null })
    }
}
