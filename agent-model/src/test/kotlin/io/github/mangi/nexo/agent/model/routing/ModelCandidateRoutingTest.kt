package io.github.mangi.nexo.agent.model.routing

import io.github.zhh_lgtm.nexo.application.api.ModelCandidatePurpose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelCandidateRoutingTest {
    @Test
    fun keepsPrimaryFirstThenOrdersEligibleCandidatesByPriorityAndIdentity() {
        val primary = option("primary", source = AgentModelCandidateSource.PRIMARY, priority = 99)
        val later = option("later", priority = 9)
        val first = option("first", priority = 1)

        val result = AgentModelCandidateSelector.select(
            primary = primary,
            candidates = listOf(later, first),
            request = request(),
            capabilities = ::capabilities,
        )

        assertEquals("primary", result.selected?.modelId)
        assertEquals(emptyList<AgentModelCandidateRejection>(), result.rejections)
    }

    @Test
    fun rejectsDisabledUnauthorizedPurposeAndMissingCapabilitiesInStableOrder() {
        val result = AgentModelCandidateSelector.select(
            primary = option("primary", tools = false),
            candidates = listOf(
                option("disabled", enabled = false),
                option("unauthorized", authorized = false, priority = 1),
                option("wrong-purpose", purpose = ModelCandidatePurpose.MEETING, priority = 2),
                option("no-tools", tools = false, priority = 3),
                option("eligible", tools = true, priority = 4),
            ),
            request = request(requiredTools = true),
            capabilities = ::capabilities,
        )

        assertEquals("eligible", result.selected?.modelId)
        assertEquals(
            listOf("tools_required", "disabled", "unauthorized", "purpose_mismatch", "tools_required"),
            result.rejections.map { it.reason },
        )
    }

    @Test
    fun enforcesVisionMinimumWindowAndUsableInputBudget() {
        val request = request(requiredVision = true, estimatedInputTokens = 8_001)
        assertEquals(
            "vision_required",
            AgentModelCandidateSelector.capabilityRejection(
                capabilities("tools" to true, "vision" to false, "window" to 64_000, "usable" to 60_000),
                request,
                minimumContextWindow = 32_000,
            ),
        )
        assertEquals(
            "context_window_below_minimum",
            AgentModelCandidateSelector.capabilityRejection(
                capabilities("tools" to true, "vision" to true, "window" to 24_000, "usable" to 20_000),
                request,
                minimumContextWindow = 32_000,
            ),
        )
        assertEquals(
            "input_exceeds_context",
            AgentModelCandidateSelector.capabilityRejection(
                capabilities("tools" to true, "vision" to true, "window" to 64_000, "usable" to 8_000),
                request,
            ),
        )
    }

    @Test
    fun orderedSelectionPreservesInputOrderAndDeduplicatesUsingCallerIdentity() {
        val first = option("first", config = "shared")
        val duplicateConfig = option("duplicate", config = "shared")
        val distinct = option("distinct", config = "other")

        val eligible = AgentModelCandidateSelector.eligibleInOrder(
            listOf(first, duplicateConfig, distinct),
            request(),
            ::capabilities,
            configIdentity = { it },
        )
        val decision = AgentModelCandidateSelector.selectInOrder(
            listOf(distinct, first),
            request(),
            ::capabilities,
        )

        assertEquals(listOf("first", "distinct"), eligible.map { it.modelId })
        assertEquals("distinct", decision.selected?.modelId)
        assertEquals("unavailable", AgentModelCandidateSelector.capabilityRejection(null, request()))
    }

    private fun option(
        id: String,
        config: String = id,
        source: AgentModelCandidateSource = AgentModelCandidateSource.USER_CANDIDATE,
        tools: Boolean = true,
        enabled: Boolean = true,
        authorized: Boolean = true,
        purpose: ModelCandidatePurpose = ModelCandidatePurpose.ALL,
        requiresTools: Boolean = false,
        priority: Int = 0,
    ) = AgentModelCandidateRouteOption(
        providerId = "provider-$id",
        modelId = id,
        config = config,
        source = source,
        authorized = authorized,
        enabled = enabled,
        purpose = purpose,
        requiredTools = requiresTools,
        priority = priority,
    )

    private fun request(
        requiredTools: Boolean = false,
        requiredVision: Boolean = false,
        estimatedInputTokens: Int = 100,
    ) = AgentModelCandidateRouteRequest(
        estimatedInputTokens = estimatedInputTokens,
        requiredTools = requiredTools,
        requiredVision = requiredVision,
    )

    private fun capabilities(config: String): AgentModelCandidateCapabilities = when (config) {
        "no-vision" -> AgentModelCandidateCapabilities(true, false, 64_000, 60_000)
        "no-tools", "primary" -> AgentModelCandidateCapabilities(false, true, 64_000, 60_000)
        else -> AgentModelCandidateCapabilities(true, true, 64_000, 60_000)
    }

    private fun capabilities(values: Map<String, Any>): AgentModelCandidateCapabilities = AgentModelCandidateCapabilities(
        supportsTools = values.getValue("tools") as Boolean,
        supportsImageInput = values.getValue("vision") as Boolean,
        knownContextWindow = values.getValue("window") as Int,
        usableInputTokens = values.getValue("usable") as Int,
    )

    private fun capabilities(vararg values: Pair<String, Any>) = capabilities(mapOf(*values))
}
