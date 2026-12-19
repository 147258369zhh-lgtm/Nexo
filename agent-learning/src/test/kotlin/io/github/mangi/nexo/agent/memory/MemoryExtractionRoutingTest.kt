package io.github.mangi.nexo.agent.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MemoryExtractionRoutingTest {
    private val item = ExtractedMemory("memory", "project", "project", "fact", "计划", "Nexo Core 测试", "Nexo Core 测试")
    private val decision = MemoryExtractionDecision(MemoryExtractionAction.ADD, item = item)
    private val projects = linkedMapOf("short" to "Nexo", "long" to "Nexo Core")
    private val scopes = listOf("global", "conversation:chat")

    @Test fun explicitAndBoundProjectsPrecedeNameInference() {
        fun route(keys: List<String>) = MemoryExtractionRouting.resolveDecisionTarget(decision, keys, projects)?.scope?.key
        assertEquals("project:long", route(scopes))
        assertEquals("project:short", route(scopes + "project:short"))
        val explicit = decision.copy(item = item.copy(scope = "project:long"))
        assertNull(MemoryExtractionRouting.resolveDecisionTarget(explicit, scopes + "project:short", projects))
    }

    @Test fun unrelatedContextAndPartialWordMatchesCannotBroadenTheDestination() {
        val partial = decision.copy(item = item.copy(content = "NexoAssistant"))
        val target = MemoryExtractionRouting.resolveDecisionTarget(partial, scopes, projects, "Nexo Core")
        assertEquals("conversation:chat", target?.scope?.key)
        assertNull(MemoryExtractionRouting.resolveDecisionTarget(partial, listOf("global"), projects))
    }
}
