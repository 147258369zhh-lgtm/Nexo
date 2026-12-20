package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.model.ProviderAuthModes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class RuntimeRequestModelsTest {
    private val config = ModelConfig(
        providerId = "provider", baseUrl = "https://example.invalid", apiKey = "",
        model = "model", systemPrompt = "",
    )
    private val request = AgentRuntimeWire.RunRequest("id", "prompt", config, emptyList())
    private val calls = mutableListOf<String>()
    private val models = RuntimeRequestModels(
        oem = { provider, auth, model -> calls.add("oem/$provider/$auth/$model"); null },
        oauth = { provider, auth, model -> calls.add("oauth/$provider/$auth/$model"); null },
        primary = { calls.add("primary"); null },
        floatingAssistant = { calls.add("voice"); null },
    )

    @Test fun directMediaAndLocalApiKeyAvoidCredentialLookups() = runBlocking {
        val direct = request.copy(operation = AgentRuntimeWire.OP_DIRECT_MEDIA)
        assertSame(direct, models.resolve(direct, false))
        assertSame(request, models.resolve(request, true))
        assertEquals(emptyList<String>(), calls)
    }

    @Test fun externalSourceNeverSelectsTheInternalPrimaryAndMissingConnectionsFailClosed() {
        val a2a = request.copy(handoff = AgentRuntimeWire.EntryHandoff("id", AgentRuntimeWire.A2A_HANDOFF_SOURCE, "{}"))
        val voice = request.copy(handoff = AgentRuntimeWire.EntryHandoff("id", AgentRuntimeWire.NEXO_VOICE_HANDOFF_SOURCE, "{}"))
        val oauth = request.copy(config = config.copy(authMode = ProviderAuthModes.OPENAI_CHATGPT))
        for ((entry, local) in listOf(a2a to false, a2a to true, voice to true, oauth to true)) {
            assertThrows(RuntimeRequestModels.RuntimeConfigUnavailableException::class.java) {
                runBlocking { models.resolve(entry, local) }
            }
        }
        assertEquals(listOf(
            "oem/provider/${config.authMode}/model", "primary", "voice",
            "oauth/provider/${oauth.config.authMode}/model",
        ), calls)
    }
}
