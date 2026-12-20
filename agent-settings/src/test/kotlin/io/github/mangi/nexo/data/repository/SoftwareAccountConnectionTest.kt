package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.agent.model.SimpleModelCallControl
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAccountSummary
import io.github.mangi.nexo.data.model.ProviderAuthException
import io.github.mangi.nexo.data.model.ProviderCredentialBinding
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SoftwareAccountConnectionTest {
    private val profile = ProviderConnectionProfile.OPENAI_CODEX
    private val draft = OpenAiCompatibleProviderSetting(
        id = "draft", name = "account", baseUrl = profile.baseUrl, sourceType = profile.sourceType,
        endpointMode = profile.endpointMode, authMode = profile.authMode,
    )
    private val binding = ProviderCredentialBinding(draft.id, draft.authMode, 1)
    private val first = Model(id = "one", modelId = "gpt-4o", displayName = "One")
    private val second = Model(id = "two", modelId = "gpt-4.1", displayName = "Two")
    private var current = true
    private var saved: ProviderSetting? = null
    private val forgotten = mutableListOf<String>()
    private var evidence = false

    private suspend fun connect(
        afterProbe: () -> Unit = {},
        afterPublish: () -> Unit = {},
    ): SoftwareConnectionResult {
        val connection = SoftwareAccountConnection<SimpleModelCallControl>(
            load = { saved },
            authorize = { _, _, _, _ -> ProviderAccountSummary(null, "Test", false, true) },
            fetch = { RemoteModelCatalog(listOf(first, second), it, binding) },
            probe = { _, model -> assertEquals(second.id, model.id); afterProbe() },
            bindingCurrent = { it == binding && current },
            publish = { saved = it; afterPublish() },
            forget = { forgotten += it },
            recordVerification = { _, _, _ -> evidence = true },
        )
        return connection.connect(draft, SimpleModelCallControl(), {}) { candidates ->
            candidates.last().id
        }
    }

    @Test fun onlyVerifiedModelBecomesSelectable() = runBlocking {
        assertEquals(second.id, connect().verifiedModelId)
        assertEquals(listOf(false, true), saved!!.models.map { it.isEnabled })
        assertTrue(evidence)
        assertTrue(forgotten.isEmpty())
    }

    @Test fun changedAccountAfterProbeRejectsPublication() = runBlocking {
        val failure = runCatching { connect(afterProbe = { current = false }) }.exceptionOrNull()
        assertEquals("software_session_changed", (failure as ProviderAuthException).code)
        assertNull(saved)
        assertFalse(evidence)
        assertEquals(listOf(draft.id), forgotten)
    }

    @Test fun cancellationAfterPublicationKeepsCredentials() = runBlocking {
        val cancelled = CancellationException("after publish")
        assertSame(cancelled, runCatching { connect(afterPublish = { throw cancelled }) }.exceptionOrNull())
        assertNotNull(saved)
        assertTrue(forgotten.isEmpty())
    }

    @Test fun sameAgentOnMultipleAccountsNeedsExpandedCatalog() {
        val agents = listOf("OpenAI", "openai")
        val legacy = draft.copy(models = listOf(first))
        val named = first.copy(upstreamProviderName = "OpenAI")
        assertTrue(needsGatewayRefresh(legacy, emptyList()))
        assertFalse(needsGatewayRefresh(draft.copy(models = listOf(named)), listOf("OpenAI")))
        assertTrue(needsGatewayRefresh(draft.copy(models = listOf(named)), agents))
        assertFalse(needsGatewayRefresh(draft.copy(models = listOf(named.copy(modelId = "ai@one/gpt"))), agents))
    }
}
