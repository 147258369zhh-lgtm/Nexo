package io.github.mangi.nexo.agent.capability

import android.app.Application
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoControlSchema
import io.github.mangi.nexo.agent.model.AgentBrowserToolCatalog
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.AgentUiHandoffPayload
import io.github.mangi.nexo.agent.tool.AgentBrowserToolHandler
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserReadOnlyPolicyGateTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun request() = AgentRuntimeWire.RunRequest(
        runId = "browser-policy-test",
        prompt = "inspect page",
        images = emptyList(),
        config = ModelConfig(
            baseUrl = "https://fixture.invalid",
            apiKey = "fixture",
            model = "fixture",
            systemPrompt = "",
        ),
    )

    private fun planRequest() = request().copy(
        handoff = AgentRuntimeWire.EntryHandoff(
            "plan-browser-run",
            AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
            AgentUiHandoffPayload("plan-conv", workflowMode = "PLAN").toJson(),
        ),
    )

    @Test
    fun classifierSplitsReadOnlyBrowserActionsFromGuiMutationsAndExposesTabConcurrencyKeys() {
        assertEquals(EffectClass.GUI_ACTION, NexoToolEffectClassifier.classify("browser_use"))

        val readOnlyActions = listOf(
            "inspect", "get_dom_tree", "find_elements", "get_readable", "get_text",
            "get_page_info", "get_console", "get_network", "get_storage",
            "tab_list", "get_downloads", "screenshot", "list_frames",
            "wait_for_selector", "wait_for_network_idle", "wait_for_text",
            "wait_for_url", "wait_for_response",
        )
        readOnlyActions.forEach { action ->
            assertTrue(
                "Expected read-only classification for browser_use($action)",
                NexoToolEffectClassifier.isProvenReadOnlyCall("browser_use", JSONObject().put("action", action)),
            )
        }

        val mutatingActions = listOf(
            "navigate", "preview_file", "click", "type", "select_option", "hover",
            "press_key", "drag_and_drop", "scroll", "eval_js", "handle_dialog",
            "upload_file", "tab_new", "tab_switch", "tab_close", "save_archive",
            "set_viewport", "set_user_agent", "capture_network", "switch_frame",
        )
        mutatingActions.forEach { action ->
            assertFalse(
                "Mutating action browser_use($action) must NOT be read-only",
                NexoToolEffectClassifier.isProvenReadOnlyCall("browser_use", JSONObject().put("action", action)),
            )
        }

        val tab1Key = NexoToolEffectClassifier.concurrencyKeyFor("browser_use", JSONObject().put("action", "inspect").put("tab_id", "tab_1"))
        val tab2Key = NexoToolEffectClassifier.concurrencyKeyFor("browser_use", JSONObject().put("action", "inspect").put("tab_id", "tab_2"))
        assertEquals("browser.tab.tab_1", tab1Key)
        assertEquals("browser.tab.tab_2", tab2Key)
        assertNotEquals(tab1Key, tab2Key)
        assertEquals("browser.tab.tab_3", AgentBrowserToolHandler.concurrencyKeyFor(JSONObject().put("action", "click").put("tab_id", "tab_3")))
    }

    @Test
    fun planModeAndManualModeAllowReadOnlyBrowserActionsWhileGatingMutations() = runBlocking {
        SettingsDataStore.init(context)
        val originalMode = AgentPermissionPolicy.mode()
        try {
            val expiry = System.currentTimeMillis() + 60_000L
            val plan = planRequest()

            // Plan mode allows read-only browser actions without prompting.
            listOf(
                JSONObject().put("action", "inspect").put("max_items", 30),
                JSONObject().put("action", "get_readable"),
                JSONObject().put("action", "screenshot").put("annotate", true),
                JSONObject().put("action", "list_frames"),
                JSONObject().put("action", "wait_for_network_idle").put("idle_ms", 500),
            ).forEach { args ->
                assertEquals(
                    args.getString("action"),
                    CapabilityAuthorization.Allowed,
                    NexoExecutionGate.authorize(context, plan, "browser_use", args, AgentRunController(), expiry),
                )
            }
            assertNull(NexoAppControlConfirmation.pending.value)

            // Plan mode denies mutating browser actions.
            listOf(
                JSONObject().put("action", "navigate").put("url", "https://example.com"),
                JSONObject().put("action", "click").put("ref", "e1"),
                JSONObject().put("action", "type").put("ref", "e2").put("text", "hello"),
                JSONObject().put("action", "eval_js").put("script", "1+1"),
                JSONObject().put("action", "upload_file").put("ref", "e3").put("path", "/workspace/a.txt"),
            ).forEach { args ->
                val denied = NexoExecutionGate.authorize(context, plan, "browser_use", args, AgentRunController(), expiry)
                assertEquals(args.getString("action"), "PLAN_MODE_SIDE_EFFECT_DENIED", (denied as CapabilityAuthorization.Denied).code)
            }

            // Manual approval mode allows read-only browser actions without dialog, prompts on click.
            AgentPermissionPolicy.setMode(AgentPermissionMode.MANUAL_APPROVAL)
            assertEquals(
                CapabilityAuthorization.Allowed,
                NexoExecutionGate.authorize(
                    context, request(), "browser_use",
                    JSONObject().put("action", "inspect").put("limit", 25),
                    AgentRunController(), expiry,
                ),
            )
            assertNull(NexoAppControlConfirmation.pending.value)

            val clickExec = async(Dispatchers.Default) {
                NexoExecutionGate.authorize(
                    context, request(), "browser_use",
                    JSONObject().put("action", "click").put("ref", "e1").put("trusted", true),
                    AgentRunController(), expiry,
                )
            }
            try {
                val approval = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals("runtime_tool:browser_use", approval.capabilityId)
                assertTrue(NexoAppControlConfirmation.approve(approval.id))
                assertEquals(CapabilityAuthorization.Allowed, withTimeout(5_000) { clickExec.await() })
            } finally {
                clickExec.cancel()
                NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
            }
        } finally {
            AgentPermissionPolicy.setMode(originalMode)
        }
    }

    @Test
    fun browserCatalogSchemaValidatesAllNewActionsAndParameters() {
        val tools = JSONArray().also(AgentBrowserToolCatalog::appendTo)
        val schema = tools.getJSONObject(0).getJSONObject("function").getJSONObject("parameters")

        val validPayloads = listOf(
            JSONObject().put("action", "inspect").put("offset", 0).put("max_items", 40).put("limit", 20),
            JSONObject().put("action", "click").put("ref", "e5").put("trusted", true),
            JSONObject().put("action", "type").put("ref", "e6").put("text", "abc").put("clear", false),
            JSONObject().put("action", "select_option").put("ref", "e7").put("label", "China").put("checked", true),
            JSONObject().put("action", "hover").put("ref", "e8"),
            JSONObject().put("action", "press_key").put("key", "Enter").put("ctrl", true).put("shift", false),
            JSONObject().put("action", "drag_and_drop").put("ref", "e1").put("target_ref", "e2"),
            JSONObject().put("action", "scroll").put("direction", "right").put("amount", 300),
            JSONObject().put("action", "screenshot").put("annotate", true).put("full_page", true),
            JSONObject().put("action", "list_frames"),
            JSONObject().put("action", "switch_frame").put("frame", "0"),
            JSONObject().put("action", "eval_js").put("script", "document.title"),
            JSONObject().put("action", "handle_dialog").put("accept", true).put("prompt_text", "ok").put("dialog_id", "dlg_1"),
            JSONObject().put("action", "capture_network").put("enabled", true).put("url_pattern", "/api/").put("max_body_chars", 4096),
            JSONObject().put("action", "get_network").put("include_bodies", true).put("url_pattern", "/api/").put("limit", 25),
            JSONObject().put("action", "wait_for_selector").put("selector", "#app").put("state", "attached"),
            JSONObject().put("action", "wait_for_network_idle").put("idle_ms", 500).put("timeout_ms", 5000),
            JSONObject().put("action", "wait_for_text").put("text", "Ready").put("case_sensitive", true),
            JSONObject().put("action", "wait_for_url").put("url_pattern", "/dashboard"),
            JSONObject().put("action", "wait_for_response").put("url_pattern", "/graphql").put("include_bodies", true),
            JSONObject().put("action", "save_archive").put("format", "pdf").put("file_name", "report.pdf"),
            JSONObject().put("action", "set_viewport").put("preset", "desktop").put("width", 1280).put("height", 800),
            JSONObject().put("action", "set_user_agent").put("stealth", true).put("preset", "mobile"),
            JSONObject().put("action", "upload_file").put("ref", "e9").put("handle_id", "nexo-handle://workspace_file/abc"),
        )
        validPayloads.forEach { payload ->
            NexoControlSchema.validate(schema, payload)
        }
    }
}
