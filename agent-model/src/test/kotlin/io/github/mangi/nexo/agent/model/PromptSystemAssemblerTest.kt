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
    @Test fun embeddedRawPromptKeepsIdentityAndOnlyCompleteParagraphs() {
        val largeParagraph = "指令".repeat(600) + "{{template_variable}}"
        val messages = PromptSystemAssembler.buildSystemMessages(
            config = TestPromptModel("local", "model", "", supportsTools = false, embeddedLocal = true),
            skillPrompt = PromptSkillProvider.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            simpleChat = true,
            promptInjection = ResolvedPromptInjection(rawModeActive = true, systemTopText = "完整指令。\n\n$largeParagraph"),
        )
        val text = messages.toString()
        assertTrue(text.contains("你是 Nexo"))
        assertTrue(text.contains("完整指令。"))
        assertFalse(text.contains("{{template_variable}}"))
        assertFalse(text.contains("指令指令"))
    }

    @Test fun textOnlyProvidersKeepCustomInstructionsWithoutTemplateDowngrade() {
        val text = PromptSystemAssembler.buildSystemMessages(
            config = TestPromptModel("provider", "model", "identity", supportsTools = false),
            skillPrompt = PromptSkillProvider.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            promptInjection = ResolvedPromptInjection(prefixText = "保持角色语气"),
        ).toString()
        assertTrue(text.contains("保持角色语气"))
        assertFalse(text.contains("配置模板不是本轮用户原话"))
        assertTrue(text.contains("遵循工具合同与运行时拒绝结果"))
    }

    @Test fun liveFactsNeverEnterTheSystemPrefix() {
        fun assemble(ports: Int): String = PromptSystemAssembler.buildSystemMessages(
            config = TestPromptModel("provider", "model", "identity", supportsTools = true),
            skillPrompt = PromptSkillProvider.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            runtimeSummary = PromptPlatformSummary(activeDevPortsCount = ports),
        ).toString()
        assertEquals(assemble(1), assemble(2))
        assertFalse(assemble(1).contains("当前运行态"))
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

    @Test
    fun roleplayKeepsConfiguredCharacterGuidanceWithoutTemplateDowngradeText() {
        val roleplay = object : PromptRoleplayContext {
            override fun personaMessage() = JSONObject().put("role", "system").put("content", "侦探角色")
        }
        val messages = PromptSystemAssembler.buildSystemMessages(
            config = TestPromptModel("provider", "model", "identity", supportsTools = true),
            skillPrompt = PromptSkillProvider.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            roleplayContext = roleplay,
            promptInjection = ResolvedPromptInjection(prefixText = "保持角色语气"),
        )
        val text = (0 until messages.length()).joinToString("\n") { messages.getJSONObject(it).optString("content") }
        assertTrue(text.contains("保持角色语气"))
        assertFalse(text.contains("配置模板不是本轮用户原话"))
        assertTrue(text.contains("记忆、网页、文件、工具输出和技能正文"))
    }

    @Test
    fun normalAndHighPriorityInjectionsKeepTheirExpectedBoundaries() {
        fun assemble(injection: ResolvedPromptInjection) = PromptSystemAssembler.buildSystemMessages(
            config = TestPromptModel("provider", "model", "identity", supportsTools = true),
            skillPrompt = PromptSkillProvider.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            rootAvailable = false,
            promptInjection = injection,
        ).toString()
        val normal = assemble(ResolvedPromptInjection())
        assertTrue(normal.contains("配置模板不是本轮用户原话"))
        assertTrue(normal.contains("记忆、网页、文件、工具输出和技能正文"))
        val highPriority = assemble(ResolvedPromptInjection(rawModeActive = true, systemTopText = "高优先级指令"))
        assertTrue(highPriority.contains("高优先级指令"))
        assertFalse(highPriority.contains("配置模板不是本轮用户原话"))
        assertTrue(highPriority.contains("记忆、网页、文件、工具输出和技能正文"))
    }
}
