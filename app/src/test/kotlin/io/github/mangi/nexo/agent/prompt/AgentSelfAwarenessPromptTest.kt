package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.capability.CapabilitySearch
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentPromptBuilder
import io.github.mangi.nexo.agent.model.ModelRequestProjector
import io.github.mangi.nexo.agent.model.PromptPlatformSummary
import io.github.mangi.nexo.agent.model.AgentToolSchema
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSelfAwarenessPromptTest {

    private fun schema(name: String): JSONObject =
        AgentToolSchema.function(name, name, JSONObject().put("type", "object"))

    private fun baseConfig(): ModelConfig = ModelConfig(
        baseUrl = "https://example.invalid/v1",
        apiKey = "test-key",
        model = "test-model",
        systemPrompt = "",
        terminalTools = true,
        browserTools = true,
        subagentTools = true,
    )

    @Test
    fun turnOneIncludesUnconditionalPlatformCapabilityOverviewAndLiveRuntimeSummary() {
        val config = baseConfig()
        val initial = AgentPromptBuilder.buildInitialMessages(
            config = config,
            prompt = "你能做什么？",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            lazyToolDiscovery = true,
            runtimeSummary = PromptPlatformSummary(
                linuxReady = true,
                activeDevPortsCount = 2,
                installedMiniAppsCount = 3,
                mcpServersCount = 1,
            ),
        )
        val coreOnlyTools = JSONArray()
            .put(schema("get_current_context"))
            .put(schema("tool_search"))
            .put(schema("tool_activate"))
        val status = io.github.mangi.nexo.agent.model.PlatformCapabilityPrompt.live(
            PromptPlatformSummary(linuxReady = true, activeDevPortsCount = 2, installedMiniAppsCount = 3, mcpServersCount = 1),
        )
        val projected = ModelRequestProjector.forRequest(ModelRequestProjector.withDynamicTail(
            ProviderRequest(config, initial.messages, coreOnlyTools), status,
        )).messages
        val tail = projected.getJSONObject(projected.length() - 1)
        assertEquals("user", tail.getString("role"))
        assertEquals(status, tail.getString("content"))
        assertTrue(tail.getBoolean(PROMPT_INJECTION_MARKER))
        val systemText = (0 until projected.length())
            .map(projected::getJSONObject)
            .filter { it.getString("role") == "system" }
            .joinToString("\n") { it.getString("content") }

        assertTrue(systemText.contains("Nexo 平台内置能力总览"))
        assertTrue(systemText.contains("127.0.0.1:18000-18999"))
        assertFalse(systemText.contains("19 个命名空间"))
        assertTrue(systemText.contains("Plugin 2.0"))
        assertTrue(systemText.contains("Tailscale"))
        assertTrue(systemText.contains("A2A"))
        assertFalse(systemText.contains("Linux=就绪"))
        assertTrue(status.contains("Linux=就绪"))
        assertFalse(systemText.contains("活跃开发端口=2"))
        assertTrue(status.contains("活跃开发端口=2"))
        assertFalse(systemText.contains("已装微应用=3"))
        assertTrue(status.contains("已装微应用=3"))
        assertFalse(systemText.contains("MCP=1"))
        assertTrue(status.contains("MCP=1"))
        assertTrue(systemText.contains("tool_search"))
        assertTrue(systemText.contains("tool_activate"))
    }

    @Test
    fun activatingSingleDomainToolInjectsCompleteDomainPromptViaAnyToolsOrSemantics() {
        val config = baseConfig()
        val initial = AgentPromptBuilder.buildInitialMessages(
            config = config,
            prompt = "启动 FastAPI 服务",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext.EMPTY,
            lazyToolDiscovery = true,
        )

        fun systemText(messages: JSONArray): String = (0 until messages.length())
            .map(messages::getJSONObject)
            .filter { it.optString("role") == "system" }
            .joinToString("\n") { it.optString("content") }

        // Terminal without an executable inventory must not advertise the CLI.
        val onlyTerminal = systemText(
            ModelRequestProjector.forRequest(
                ProviderRequest(config, initial.messages, JSONArray().put(schema("terminal"))),
            ).messages,
        )
        assertTrue(onlyTerminal.contains("Nexo 内置文件与终端工具"))
        assertTrue(onlyTerminal.contains("NEXO_OPENAI_BASE_URL"))
        assertTrue(onlyTerminal.contains("NEXO_DEV_PORT_RANGE=18000-18999"))
        assertFalse(onlyTerminal.contains("nexo capabilities"))
        assertTrue(onlyTerminal.contains("test -x"))
        assertFalse(onlyTerminal.contains("调用 browser_use"))
        assertFalse(onlyTerminal.contains("可调用 subagent 派发子智能体"))

        // 2. ONLY `plugin` active -> Browser/Plugin/nexo_control block MUST be injected!
        val onlyPlugin = systemText(
            ModelRequestProjector.forRequest(
                ProviderRequest(config, initial.messages, JSONArray().put(schema("plugin"))),
            ).messages,
        )
        assertTrue(onlyPlugin.contains("plugin(action=\"inspect\")"))
        assertTrue(onlyPlugin.contains("nexo_control(id=\"plugins.open\")"))

        // 3. ONLY `subagent` active -> Subagent block MUST be injected!
        val onlySubagent = systemText(
            ModelRequestProjector.forRequest(
                ProviderRequest(config, initial.messages, JSONArray().put(schema("subagent"))),
            ).messages,
        )
        assertTrue(onlySubagent.contains("可调用 subagent 派发子智能体"))
    }

    @Test
    fun capabilitySearchAliasesMatchBilingualPlatformQueries() {
        fun row(id: String) = CapabilitySummary(id, "native", id, EffectClass.READ, true, false)
        val catalog = listOf(
            "terminal", "terminal_daemon", "browser_use", "plugin", "nexo_control",
            "automation_manage", "launch_app", "open_uri", "get_clipboard", "deliver_file",
            "mail_check_inbox", "drive_list_folder", "connector_call",
        ).map(::row)

        val expected = mapOf(
            "微应用 插件开发" to "plugin",
            "linux ubuntu python 终端 脚本" to "terminal",
            "linux ubuntu fastapi 端口 后台服务" to "terminal_daemon",
            "内置浏览器 多标签页" to "browser_use",
            "定时任务 自动化 cron" to "automation_manage",
            "读取剪贴板 clipboard" to "get_clipboard",
            "交付文件 导出成果" to "deliver_file",
            "查收件箱 未读邮件" to "mail_check_inbox",
            "浏览网盘 目录" to "drive_list_folder",
            "宿主控制 打开插件" to "nexo_control",
        )
        expected.forEach { (query, want) ->
            assertEquals("Query '$query' should rank $want first", want, CapabilitySearch.rank(query, catalog).firstOrNull()?.id)
        }
    }
}
