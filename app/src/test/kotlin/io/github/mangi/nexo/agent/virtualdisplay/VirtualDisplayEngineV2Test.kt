package io.github.mangi.nexo.agent.virtualdisplay

import android.app.Application
import io.github.mangi.nexo.agent.capability.CapabilitySearch
import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentPromptBuilder
import io.github.mangi.nexo.agent.model.ModelRequestProjector
import io.github.mangi.nexo.agent.model.AgentTraceFormatter
import io.github.mangi.nexo.agent.model.ProviderRequest
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.zhh_lgtm.nexo.application.api.CapabilitySummary
import io.github.zhh_lgtm.nexo.application.api.InMemoryCapabilityDirectory
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class VirtualDisplayEngineV2Test {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun rpcCommandParserAndReplyFormatterWorkCleanly() {
        val parsed = VirtualDisplayCommandMain.parseRpcCommand("""{"id":"r1","cmd":"paste_text","text":"晚安"}""")
        assertNotNull(parsed)
        assertEquals("r1", parsed!!.id)
        assertEquals("paste_text", parsed.cmd)
        assertEquals("晚安", parsed.raw.getString("text"))

        val reply = VirtualDisplayCommandMain.formatRpcReply("r1", true, extra = JSONObject().put("package_name", "com.tencent.mm"))
        assertTrue(reply.startsWith(VirtualDisplayCommandMain.CMD_PREFIX))
        val json = JSONObject(reply.removePrefix(VirtualDisplayCommandMain.CMD_PREFIX))
        assertTrue(json.getBoolean("ok"))
        assertEquals("com.tencent.mm", json.getString("package_name"))
    }

    @Test
    fun bridgeSeparatesUnsentInputFromAnAmbiguousPartialCommand() {
        assertEquals(VirtualDisplayBridgeInput.NOT_SENT, null.inputOutcome())
        assertEquals(VirtualDisplayBridgeInput.SENT, VirtualDisplayBridgeReply(JSONObject().put("ok", true)).inputOutcome())
        assertEquals(VirtualDisplayBridgeInput.NOT_SENT,
            VirtualDisplayBridgeReply(JSONObject().put("ok", false).put("code", "UNKNOWN_CMD")).inputOutcome())
        assertEquals(VirtualDisplayBridgeInput.UNKNOWN, VirtualDisplayBridgeReply(null).inputOutcome())
        assertEquals(VirtualDisplayBridgeInput.UNKNOWN,
            VirtualDisplayBridgeReply(JSONObject().put("ok", false).put("code", "CMD_FAILED")).inputOutcome())
    }

    @Test
    fun nativeGuiToolsOutrankPluginToolsAndActivateCompanions() {
        val results = CapabilitySearch.rank(
            query = "微信 虚拟屏 打开应用 输入文本",
            rows = listOf(
                CapabilitySummary("plugin__third_party__ui", "plugin", "点击 虚拟屏 微信", available = true, effectClass = EffectClass.HIGH_RISK, active = false),
                CapabilitySummary("launch_app", "device", "打开应用", available = true, effectClass = EffectClass.GUI_ACTION, active = false),
                CapabilitySummary("type_text", "device", "输入文本", available = true, effectClass = EffectClass.GUI_ACTION, active = false),
            ),
        )
        assertTrue(results.isNotEmpty())
        assertFalse(results.first().id.startsWith("plugin__"))

        val guiNames = listOf("launch_app", "observe_screen", "tap_element", "tap", "type_text", "press_key", "scroll", "present_to_user", "release_gui")
        val descriptors = guiNames.map {
            ToolDescriptor(
                id = it,
                namespace = "device",
                shortDescription = it,
                modelDescription = it,
                inputSchemaRef = "nexo://tool/$it",
                effectClass = EffectClass.GUI_ACTION,
                replayPolicy = ReplayPolicy.REQUIRE_USER,
                timeoutMs = 10_000L,
                hostKind = HostKind.NATIVE_ANDROID,
            )
        }
        val catalog = NexoLazyToolCatalog(
            directory = InMemoryCapabilityDirectory(descriptors),
            toolAllowed = { true },
            discoveryAllowed = { true },
        )
        val activated = catalog.execute("tool_activate", JSONObject().put("tool_id", "launch_app"))!!
        assertTrue(activated.getBoolean("ok"))
        assertTrue("observe_screen" in catalog.activeToolIds())
        assertTrue("type_text" in catalog.activeToolIds())
        assertTrue("press_key" in catalog.activeToolIds())
    }

    @Test
    fun partialGuiToolsStillInjectVirtualDisplayPromptAndFormatterSurfacesNestedErrors() {
        val cfg = ModelConfig(
            providerId = "p",
            baseUrl = "https://example.invalid",
            apiKey = "k",
            model = "m",
            systemPrompt = "",
            contextWindow = 8192,
            supportsTools = true,
        )
        val init = AgentPromptBuilder.buildInitialMessages(
            config = cfg,
            prompt = "打开微信发晚安",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext(emptyList()),
        )
        val launchOnlyTools = JSONArray().put(
            JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", "launch_app").put("description", "launch").put("parameters", JSONObject().put("type", "object"))),
        )
        val filtered = ModelRequestProjector.forRequest(
            ProviderRequest(cfg, init.messages, launchOnlyTools),
        )
        val joined = (0 until filtered.messages.length()).joinToString("\n") {
            filtered.messages.getJSONObject(it).optString("content")
        }
        assertTrue(joined.contains("observe_screen"))
        assertTrue(joined.contains("type_text"))

        val formatter = AgentTraceFormatter()
        val summary = formatter.summarizeResult(
            "plugin__fixture__tap",
            AgentToolProtocol.ToolResult("""{"done":true,"ok":false,"value":{"success":false,"message":"节点无响应"}}"""),
        )
        assertTrue(summary.contains("节点无响应"))
    }
}
