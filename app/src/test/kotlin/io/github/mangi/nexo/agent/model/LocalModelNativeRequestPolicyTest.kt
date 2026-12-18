package io.github.mangi.nexo.agent.model

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalModelNativeRequestPolicyTest {
    @Test
    fun `native limits use the smallest request ceiling`() {
        val config = ModelConfig(baseUrl = "http://127.0.0.1/v1", apiKey = "", model = "local", systemPrompt = "")
        val request = ProviderRequest(config, org.json.JSONArray(), org.json.JSONArray(),
            budgetOutputTokenCeiling = 32, contextOutputTokenCeiling = 16)
        assertEquals(16, request.localOutputTokenCeiling())
        assertEquals(32, request.copy(contextOutputTokenCeiling = null).localOutputTokenCeiling())
        org.junit.Assert.assertNull(request.copy(budgetOutputTokenCeiling = null, contextOutputTokenCeiling = null).localOutputTokenCeiling())
    }
}
