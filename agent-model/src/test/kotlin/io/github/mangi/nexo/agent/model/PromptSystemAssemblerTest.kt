package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.prompt.TestPromptModel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptSystemAssemblerTest {
    @Test fun liveFactsChangeOnlyAfterTheFrozenInstructions() {
        fun assemble(ports: Int): List<String> {
            val messages = PromptSystemAssembler.buildSystemMessages(
                config = TestPromptModel("provider", "model", "identity", supportsTools = true),
                skillPrompt = PromptSkillProvider.EMPTY,
                memoryContext = AgentMemoryContext.DISABLED,
                rootAvailable = false,
                runtimeSummary = PromptPlatformSummary(activeDevPortsCount = ports),
            )
            return (0 until messages.length()).map { messages.getJSONObject(it).getString("content") }
        }
        val first = assemble(1)
        val next = assemble(2)
        assertEquals(first.dropLast(1), next.dropLast(1))
        assertTrue(first.last().contains("活跃开发端口=1"))
        assertTrue(next.last().contains("活跃开发端口=2"))
        val positions = io.github.mangi.nexo.agent.prompt.PromptBlockPosition.entries
        assertEquals(14, positions.size)
        assertEquals(listOf("system_top", "system_prefix"), positions.filter { it.frozenPrefix }.map { it.wireValue })
    }

    @Test
    fun legacyMemoryMessageCarriesBreenoOriginsOnlyWhenPresent() {
        fun assemble(memory: AgentMemoryContext): JSONObject {
            val messages = PromptSystemAssembler.buildSystemMessages(
                config = TestPromptModel("provider", "model", "", supportsTools = false),
                skillPrompt = PromptSkillProvider.EMPTY,
                memoryContext = memory,
                rootAvailable = false,
                simpleChat = true,
            )
            return (0 until messages.length()).map(messages::getJSONObject)
                .first { it.optString("content").contains("<memory_core>") }
        }
        val memory = AgentMemoryContext.DISABLED.copy(enabled = true, coreContent = "背景资料")
        assertTrue(AgentConversationCodec.readOrigins(assemble(memory)).isEmpty())
        val origins = AgentConversationCodec.readOrigins(assemble(memory.copy(coreHasBreeno = true)))
        assertEquals(setOf("EXTERNAL_TOOL", "SENSITIVE_RESULT"), origins)
    }

    @Test
    fun simpleChatPreservesProviderInstructionOrderAndSkipsPlatformLookup() {
        var lookedUp = false
        val messages = PromptSystemAssembler.buildSystemMessages(
            config = TestPromptModel("provider", "model", "provider system", supportsTools = false),
            skillPrompt = PromptSkillProvider.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            promptInjection = ResolvedPromptInjection(systemTopText = "template top"),
            simpleChat = true,
            resolvePlatformSummary = { lookedUp = true; PromptPlatformSummary() },
        )
        assertEquals(2, messages.length())
        assertEquals("template top", messages.getJSONObject(0).getString("content"))
        assertEquals("provider system", messages.getJSONObject(1).getString("content"))
        assertFalse(lookedUp)
    }

    @Test
    fun skillPromptComesFromTheHostPortAtTheOriginalSystemMessageBoundary() {
        val provider = object : PromptSkillProvider {
            override val hasInstalledSkills = true
            override fun compactTaskMessage(task: String): JSONObject? = JSONObject().put("role", "system").put("content", "compact skill")
            override fun systemMessage(task: String): JSONObject? = JSONObject().put("role", "system").put("content", "skill guidance").put("required", "skills_read")
        }
        val messages = PromptSystemAssembler.buildSystemMessages(
            config = TestPromptModel("provider", "model", "provider system"),
            skillPrompt = provider,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            taskPrompt = "task",
            simpleChat = false,
            runtimeSummary = PromptPlatformSummary(linuxReady = false),
        )
        assertTrue((0 until messages.length()).map(messages::getJSONObject).any { it.optString("content") == "skill guidance" })
        assertFalse((0 until messages.length()).map(messages::getJSONObject).any { it.optString("content") == "compact skill" })
    }
}
