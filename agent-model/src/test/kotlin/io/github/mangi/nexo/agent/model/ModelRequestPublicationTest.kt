package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRequestPublicationTest {
    private val config = ModelConfig(
        providerId = "fixture-provider",
        providerType = ProviderTypes.OPENAI_COMPATIBLE,
        providerSourceType = ProviderSourceTypes.CUSTOM,
        baseUrl = "https://fixture.invalid/v1",
        apiKey = "fixture-key",
        model = "fixture-model",
        systemPrompt = "fixture",
    )

    private fun tool(name: String) = AgentToolSchema.function(
        name, "fixture", JSONObject().put("type", "object").put("properties", JSONObject()),
    )

    @Test
    fun toolsBecomePublishedOnlyAtRequestStartAndTraceOncePerAttempt() {
        val traces = mutableListOf<Pair<Int, Set<String>>>()
        val publication = ModelRequestPublication(3) { round, names -> traces += round to names }
        val request = ProviderRequest(config, JSONArray(), JSONArray().put(tool("lookup")))
        val record = publication.recorder(request)

        assertFalse(publication.wasPublished("lookup"))
        record()
        assertTrue(publication.wasPublished("lookup"))
        record()
        assertEquals(listOf(3 to setOf("lookup")), traces)

        publication.beginRound(4)
        val nextAttempt = publication.recorder(request.copy(tools = JSONArray().put(tool("search"))))
        assertFalse(publication.wasPublished("search"))
        nextAttempt()
        assertTrue(publication.wasPublished("search"))
        assertFalse(publication.wasPublished("lookup"))
        assertEquals(listOf(3 to setOf("lookup"), 4 to setOf("search")), traces)
    }

    @Test
    fun nonToolRequestDoesNotPublishOrTraceSchemas() {
        val traces = mutableListOf<Pair<Int, Set<String>>>()
        val publication = ModelRequestPublication(1) { round, names -> traces += round to names }
        val record = publication.recorder(
            ProviderRequest(config, JSONArray(), JSONArray().put(tool("lookup")), purpose = ProviderRequestPurpose.FALLBACK),
        )
        record()
        assertFalse(publication.wasPublished("lookup"))
        assertTrue(traces.isEmpty())
    }
}
