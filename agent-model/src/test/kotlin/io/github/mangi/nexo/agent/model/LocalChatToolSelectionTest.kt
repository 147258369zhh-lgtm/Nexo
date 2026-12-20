package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSettings
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalChatToolSelectionTest {
    private val config = ModelConfig(providerId = "nexo-local-model-runtime-builtin",
        baseUrl = "", apiKey = "", model = "first", systemPrompt = "", supportsTools = true)

    @Test fun onlyEmbeddedOrdinaryChatsReadThePerModelSwitch() {
        var reads = 0
        val preference = { id: String -> reads++; id == "first" }
        val normal = PromptRunScope()
        assertTrue(LocalChatToolSchemaSelection.enabled(config, RunMode.CHAT, normal, false, preference))
        assertFalse(LocalChatToolSchemaSelection.enabled(config.copy(model = "second"), RunMode.CHAT, normal, false, preference))
        RunMode.entries.filter { it != RunMode.CHAT }.forEach {
            assertFalse(LocalChatToolSchemaSelection.enabled(config, it, normal, false, preference))
        }
        assertFalse(LocalChatToolSchemaSelection.enabled(config, RunMode.CHAT, normal, true, preference))
        assertFalse(LocalChatToolSchemaSelection.enabled(config, RunMode.CHAT, normal.copy(meetingRoomId = "m"), false, preference))
        assertFalse(LocalChatToolSchemaSelection.enabled(config, RunMode.CHAT, normal.copy(automationId = "a"), false, preference))
        assertFalse(LocalChatToolSchemaSelection.enabled(config, RunMode.CHAT, normal.copy(subagentName = "s"), false, preference))
        assertFalse(LocalChatToolSchemaSelection.enabled(config.copy(providerId = "remote"), RunMode.CHAT, normal, false, preference))
        assertFalse(LocalChatToolSchemaSelection.enabled(config.copy(supportsTools = false), RunMode.CHAT, normal, false, preference))
        assertEquals(2, reads)
    }

    @Test fun weeklyReportKeepsRequiredToolsAndAllParameterConstraintsWithoutEscalation() {
        val available = listOf("tool_search", "tool_activate", "read_file", "list_directory", "fetch_url", "write_file",
            "deliver_file", "named_tool", "preset_tool", "activated", "observe_screen", "unrelated_plugin")
        val params = JSONObject("""{"type":"object","required":["path"],"properties":{"path":{"type":"string","minLength":2}}}""")
        val all = JSONArray(available.map { AgentToolSchema.function(it, "详细说明".repeat(50), params) })
        val initial = all.toString()
        val selected = LocalChatToolSchemaSelection.select(all, "请用 named_tool 生成周报", listOf("preset_tool", "unavailable"),
            setOf("activated"), false)
        val (messages, names) = LocalTextToolProtocol.projectMessages(
            JSONArray().put(JSONObject().put("role", "user").put("content", "周报")), selected, 4096,
        )
        assertEquals(available.dropLast(2).toSet(), names)
        assertEquals(initial, all.toString())
        assertTrue(messages.toString().contains("minLength"))
        assertTrue(messages.toString().contains("required"))
        assertFalse(messages.toString().contains("unavailable"))
        assertEquals(available.toSet(), LocalTextToolProtocol.projectMessages(
            JSONArray().put(JSONObject().put("role", "user").put("content", "周报")), all, 4096,
        ).second)
    }

    @Test fun ordinaryChatCoversGenerateVerifyDeliverAndPlanningWithoutAddingDeniedTools() {
        val tools = listOf("list_directory", "read_file", "write_file", "stat_file", "deliver_file", "plan_manage",
            "goal_manage", "tool_search", "tool_describe", "tool_activate", "nexo_control", "browser_use", "terminal")
        fun selected(input: String, allowed: List<String> = tools): Set<String> {
            val schemas = JSONArray(allowed.map { AgentToolSchema.function(it, it, JSONObject().put("type", "object")) })
            val result = LocalChatToolSchemaSelection.select(schemas, input, emptyList(), emptySet(), false)
            return (0 until result.length()).mapTo(mutableSetOf()) { result.getJSONObject(it).getJSONObject("function").getString("name") }
        }
        val fileTask = selected("帮我生成一个文件并发给我")
        assertTrue(fileTask.containsAll(listOf("write_file", "read_file", "stat_file", "deliver_file",
            "tool_search", "tool_describe", "tool_activate")))
        assertFalse("terminal" in fileTask)
        assertTrue("terminal" in selected("把这份表去重，生成 Excel 发给我"))
        assertTrue("plan_manage" in selected("先做计划给我看"))
        assertTrue("nexo_control" in selected("用 NEXO_CONTROL.doctor 诊断一下"))
        assertFalse("deliver_file" in selected("生成文件并发给我", tools - "deliver_file"))
    }

    @Test fun recentToolWindowExcludesOlderCallsAndKeepsBothSources() {
        fun tool(name: String) = JSONObject().put("role", "tool").put("name", name)
        val messages = JSONArray().put(tool("old-message")).put(tool("current"))
        repeat(19) { messages.put(JSONObject()) }
        val transcript = JSONArray().put(tool("old-call")).put(JSONObject().put("tool_calls",
            JSONArray().put(JSONObject().put("function", JSONObject().put("name", "active")))))
        repeat(15) { transcript.put(JSONObject()) }
        assertEquals(setOf("current", "active"), LocalChatToolSchemaSelection.recentlyUsed(messages, transcript))
    }

    @Test fun preferenceIsPerModelAndSurvivesSettingsRoundTrip() {
        val defaults = Json.decodeFromString(LocalModelRuntimeSettings.serializer(), "{}")
        assertTrue(defaults.lightweightChatTools)
        val disabled = defaults.copy(lightweightChatTools = false)
        val saved = Json.encodeToString(LocalModelRuntimeSettings.serializer(), disabled)
        assertFalse(Json.decodeFromString(LocalModelRuntimeSettings.serializer(), saved).validated().lightweightChatTools)
        assertTrue(defaults.lightweightChatTools)
    }
}
