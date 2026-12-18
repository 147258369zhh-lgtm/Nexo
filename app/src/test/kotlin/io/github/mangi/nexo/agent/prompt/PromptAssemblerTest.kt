package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.memory.SelectedMemoryTrace
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.AgentPromptBuilder
import io.github.mangi.nexo.agent.model.ModelRequestProjector
import io.github.mangi.nexo.agent.model.LocalTextToolProtocol
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.data.model.ProviderTypes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PromptAssemblerTest {
    private val model = ModelConfig(providerId = "p", baseUrl = "https://example.invalid",
        apiKey = "private-test-key", model = "m", systemPrompt = "provider", supportsTools = true, contextWindow = 32_768)
    private fun message(role: String, text: String) = JSONObject().put("role", role).put("content", text)
    private fun resolve(template: PromptTemplate): ResolvedPromptInjection =
        PromptInjectionResolver.resolve(PromptInjectionConfig(listOf(template),
            listOf(PromptScopeBinding(template.id, PromptTarget.GLOBAL))), model, PromptRunScope())
    private fun tool(name: String, fields: Int = 1) = JSONObject().put("type", "function")
        .put("function", JSONObject().put("name", name).put("description", "test").put("parameters",
            JSONObject().put("type", "object").put("properties", JSONObject().apply {
                repeat(fields) { put("property_$it", JSONObject().put("type", "string")) }
            })))

    @Test fun roundTripAnchorsAndCustomOrderPreserveToolPairsWithoutChangingHistory() {
        val pair = PromptBlock(title = "示例", content = "", position = PromptBlockPosition.DIALOGUE_PAIR,
            dialogueTurns = listOf(PromptDialogueTurn("user", "demo-user"), PromptDialogueTurn("assistant", "demo-assistant")))
        val after = PromptBlock(title = "末尾", content = "custom-after")
        val blocks = listOf(pair, after)
        val plan = PromptComposition().normalized(blocks)
        val moved = plan.move(PromptSlot.block(after).key, plan.slots.lastIndex)
        val template = PromptTemplate(name = "排版", blocks = blocks, composition = moved)
        val restored = PromptInjectionConfig.fromJson(PromptImportCodec.exportNative(template))!!.templates.single()
        assertEquals(moved, restored.composition)
        val resolved = resolve(restored)
        val items = JSONArray().put(message("system", "system-rule")).put(message("user", "old-user"))
            .put(message("assistant", "past")).put(message("user", "live-input"))
            .put(message("assistant", "tool-request").put("tool_calls", JSONArray().put(JSONObject().put("id", "id1"))))
            .put(message("tool", "tool-response").put("tool_call_id", "id1"))
        val original = items.toString()
        val output = ModelRequestProjector.forRequest(ProviderRequest(model, items, JSONArray()), resolved)
        val text = output.messages.toString()
        assertEquals(original, items.toString())
        assertTrue(text.indexOf("demo-user") < text.indexOf("demo-assistant"))
        assertTrue(text.indexOf("demo-assistant") < text.indexOf("old-user"))
        assertTrue(text.indexOf("live-input") < text.indexOf("custom-after"))
        assertTrue(text.indexOf("custom-after") < text.indexOf("tool-request"))
        assertEquals("id1", output.messages.getJSONObject(output.messages.length() - 1).getString("tool_call_id"))
        assertFalse(text.contains("_nexo_composer_"))
        assertEquals(1, Regex("custom-after").findAll(text).count())
    }

    @Test fun twoKWindowDropsOnlyOptionalAndPreservesCompletePinnedMemory() {
        val local = model.copy(providerId = "nexo-local-model-runtime-builtin", contextWindow = 2048)
        val pin = "置顶的完整事实".repeat(90)
        val optional = "低优先级参考".repeat(500)
        val memory = AgentMemoryContext.DISABLED.copy(enabled = true, selectedEntries = listOf(pin, optional),
            selectedTrace = listOf(SelectedMemoryTrace("1", "global", "core", "reviewed"),
                SelectedMemoryTrace("2", "project:test", "project", "reviewed")))
        val resolved = resolve(PromptTemplate(name = "test", composition = PromptComposition()))
        val initial = AgentPromptBuilder.buildInitialMessages(local, "保留用户输入", emptyList(), emptyList(),
            SkillContext.EMPTY, memory, promptInjection = resolved)
        val request = ModelRequestProjector.forRequest(ProviderRequest(local, initial.messages, JSONArray()), resolved)
        assertTrue(request.messages.toString().contains(pin))
        assertFalse(request.messages.toString().contains(optional))
        assertTrue(request.messages.toString().contains("保留用户输入"))
        assertTrue(request.assembly!!.blocks.any { it.reason.contains("超窗") && it.priority == PromptPriority.OPTIONAL })
        assertTrue(request.assembly!!.input <= request.assembly!!.limit)
    }

    @Test fun requiredAndFlexibleAreNeverSilentlyDropped() {
        listOf(PromptPriority.REQUIRED, PromptPriority.FLEXIBLE).forEach { priority ->
            val block = PromptBlock(title = "保留", content = "必须完整".repeat(1000))
            val composition = PromptComposition(listOf(PromptSlot.block(block).copy(priority = priority))).normalized(listOf(block))
            val resolved = resolve(PromptTemplate(name = "test", blocks = listOf(block), composition = composition))
            val fail = assertThrows(AgentModelFailure::class.java) {
                ModelRequestProjector.forRequest(ProviderRequest(model.copy(contextWindow = 2048),
                    JSONArray().put(message("user", "问题")), JSONArray()), resolved)
            }
            assertEquals("PROMPT_WINDOW_EXCEEDED", fail.code)
            assertTrue(fail.message.orEmpty().contains("保留"))
        }
    }

    @Test fun aFullToolCatalogueOverBudgetFailsBeforeAnyFirstTurnCompression() {
        val large = JSONArray((1..30).map { tool("long_tool_$it", 60) })
        val failure = assertThrows(AgentModelFailure::class.java) {
            ModelRequestProjector.forRequest(ProviderRequest(model.copy(contextWindow = 16000),
                JSONArray().put(message("user", "本轮")), large))
        }
        assertEquals("PROMPT_WINDOW_EXCEEDED", failure.code)
        assertTrue(failure.message.orEmpty().contains("工具参数"))
        assertEquals(30, large.length())
    }

    @Test fun recommendationsNeverGrantToolsAndFullLongSchemaSurvivesFourAndThirtyTwoK() {
        val resolved = resolve(PromptTemplate(name = "工具", composition = PromptComposition(),
            preset = PromptPresetResources(recommendedTools = listOf("named_tool", "forbidden"))))
        listOf(4096, 32768).forEach { window ->
            val local = model.copy(providerId = "nexo-local-model-runtime-builtin", contextWindow = window)
            val request = ModelRequestProjector.forRequest(ProviderRequest(local, JSONArray().put(message("user", "named_tool")),
                JSONArray().put(tool("other")).put(tool("named_tool", 50))), resolved)
            assertEquals("named_tool", request.effectiveTools.getJSONObject(0).getJSONObject("function").getString("name"))
            val (native, names) = LocalTextToolProtocol.projectMessages(request.messages, request.effectiveTools, window)
            assertTrue("named_tool" in names)
            assertFalse("forbidden" in names)
            assertTrue(native.toString().contains("property_49"))
            assertTrue(native.toString().contains("\"content\":\"named_tool\""))
            assertTrue(request.assembly!!.notes.any { it.contains("forbidden") })
        }
    }

    @Test fun wireSummaryOmitsPrivateInputAndMatchesWireRolesAcrossProtocols() {
        val block = PromptBlock(title = "用户后", content = "后置要求", position = PromptBlockPosition.USER_SUFFIX)
        val resolved = resolve(PromptTemplate(name = "多协议", blocks = listOf(block), composition = PromptComposition()))
        listOf(ProviderTypes.OPENAI_COMPATIBLE, ProviderTypes.ANTHROPIC, ProviderTypes.GEMINI).forEach { provider ->
            val request = ModelRequestProjector.forRequest(ProviderRequest(model.copy(providerType = provider,
                reasoningEffort = io.github.mangi.nexo.data.model.ReasoningEffort.DEFAULT),
                JSONArray().put(message("user", "private-conversation")), JSONArray()), resolved)
            val preview = PromptWirePreviewBuilder.fromRequest(request, resolved)
            val summary = PromptAssemblyAuditStore.wireSummary(request)
            assertEquals(preview.protocolLabel, summary.getString("protocol"))
            assertTrue(summary.getJSONArray("roles").length() > 0)
            assertTrue(preview.payloadJson.contains("后置要求"))
            assertFalse(summary.toString().contains("private-conversation"))
            assertFalse(summary.toString().contains("private-test-key"))
        }
    }

    @Test fun knowledgeSnippetsMoveOnlyFromPastTurnsWithoutBreakingAnActiveRead() {
        fun call(id: String) = message("assistant", "").put("tool_calls", JSONArray().put(JSONObject()
            .put("id", id).put("function", JSONObject().put("name", "knowledge_search"))))
        fun answer(id: String, body: String) = message("tool", JSONObject().put("ok", true)
            .put("hits", JSONArray().put(JSONObject().put("excerpt", body))).toString()).put("tool_call_id", id)
        val raw = JSONArray().put(message("user", "历史")).put(call("a")).put(answer("a", "旧资料"))
            .put(message("user", "本轮")).put(call("b")).put(answer("b", "新资料"))
        val layout = PromptComposition(listOf(PromptSlot.builtin(PromptSource.KNOWLEDGE).copy(enabled = false)))
        val result = ModelRequestProjector.forRequest(ProviderRequest(model, raw, JSONArray()),
            resolve(PromptTemplate(name = "test", composition = layout)))
        assertFalse(result.messages.toString().contains("旧资料"))
        assertTrue(result.messages.toString().contains("新资料"))
        assertTrue(raw.toString().contains("旧资料"))
        assertEquals("a", result.messages.getJSONObject(2).getString("tool_call_id"))
        assertEquals("b", result.messages.getJSONObject(5).getString("tool_call_id"))
    }

    @Test fun importedCompositionCannotDisableDuplicateOrDropAnchors() {
        val slot = PromptSlot.builtin(PromptSource.INPUT).copy(enabled = false, priority = PromptPriority.OPTIONAL)
        val plan = PromptComposition(listOf(slot, slot)).normalized(emptyList())
        assertEquals(1, plan.slots.count { it.source == PromptSource.INPUT && it.enabled && it.priority == PromptPriority.REQUIRED })
        assertEquals(1, plan.slots.count { it.source == PromptSource.HISTORY })
        assertTrue(PromptConflictAnalyzer.analyzeTemplate(PromptTemplate(name = "无自定义块", composition = plan)).canSave)
    }
}
