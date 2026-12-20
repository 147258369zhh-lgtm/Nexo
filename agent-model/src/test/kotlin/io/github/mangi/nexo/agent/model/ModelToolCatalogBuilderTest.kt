package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ModelToolCatalogBuilderTest {
    private val allFeatures = ModelToolCatalogFlags(
        terminalTools = true,
        browserTools = true,
        skillGitHubDiscovery = true,
        skillGitHubInstall = true,
        memoryTools = true,
        wirelessAdbAvailable = true,
    )

    private val hooks = ModelToolCatalogHooks(
        device = { tools, direct, read, action -> tools.addTool("device:$direct:$read:$action") },
        plugin = { it.addTool("plugin") },
        connector = { it.addTool("connector") },
        automation = { it.addTool("automation") },
        file = { it.addTool("file") },
    )

    @Test
    fun projectsTheCompleteOrderedCatalogOnceAndReturnsOnlyTheProjection() {
        val projected = JSONArray()
        var projections = 0
        val result = ModelToolCatalogBuilder.build(allFeatures, hooks) { tools ->
            projections++
            assertEquals(
                listOf(
                    "get_current_context", "search_apps", "launch_app", "present_to_user", "open_uri",
                    "observe_screen", "release_gui", "phone_macro", "tap", "tap_area", "tap_element", "long_press",
                    "long_press_element", "swipe", "scroll", "scroll_element", "input_text", "type_text",
                    "set_clipboard", "get_clipboard", "press_key", "wait", "wait_for_text", "wait_for_package",
                    "open_system_panel", "device:true:false:false", "web_search", "fetch_url", "browser_use",
                    "skills_list", "skills_read", "skills_read_resource", "skills_prepare_runtime",
                    "skills_list_curated", "skills_inspect_github", "skills_install_from_github",
                    "memory_get", "knowledge_search", "knowledge_read_section", "knowledge_table_query",
                    "knowledge_table_upsert", "memory_write", "voice_synthesize", "cloud_document", "cloud_media",
                    "learning_feedback", "schedule_create", "schedule_list", "schedule_pause", "schedule_delete",
                    "goal_manage", "plan_manage", "request_user_input", "nexo_control",
                    "plugin", "connector", "automation", "read_image", "terminal", "terminal_job",
                    "terminal_daemon", "file", "project_workspace_status", "project_workspace_publish", "project_git",
                ),
                tools.functionNames(),
            )
            projected.put(tools.getJSONObject(0))
        }
        assertEquals(1, projections)
        assertSame(projected, result)
        assertEquals(listOf("get_current_context"), result.functionNames())
    }

    @Test
    fun eachGateRemovesOnlyItsOwnToolsAndKeepsTheRemainingOrder() {
        val complete = names(allFeatures)
        fun checkRemoved(flags: ModelToolCatalogFlags, vararg removed: String) {
            assertEquals(complete - removed.toSet(), names(flags))
        }

        checkRemoved(allFeatures.copy(wirelessAdbAvailable = false), "input_text")
        checkRemoved(allFeatures.copy(browserTools = false), "web_search", "fetch_url", "browser_use")
        checkRemoved(allFeatures.copy(localWebSearch = false), "web_search")
        checkRemoved(allFeatures.copy(skillGitHubDiscovery = false), "skills_list_curated", "skills_inspect_github")
        checkRemoved(allFeatures.copy(skillGitHubInstall = false), "skills_install_from_github")
        checkRemoved(allFeatures.copy(memoryWritable = false), "knowledge_table_upsert", "memory_write")
        checkRemoved(
            allFeatures.copy(memoryTools = false),
            "memory_get", "knowledge_search", "knowledge_read_section", "knowledge_table_query",
            "knowledge_table_upsert", "memory_write",
        )
        checkRemoved(allFeatures.copy(cloudTools = false), "cloud_document", "cloud_media")
        checkRemoved(
            allFeatures.copy(terminalTools = false),
            "skills_prepare_runtime", "read_image", "terminal", "terminal_job", "terminal_daemon", "file",
            "project_workspace_status", "project_workspace_publish", "project_git",
        )
    }

    @Test
    fun deviceFlagsReachTheHostIndependently() {
        fun device(flags: ModelToolCatalogFlags) = names(flags).single { it.startsWith("device:") }

        assertEquals("device:false:false:false", device(allFeatures.copy(deviceDirectTools = false)))
        assertEquals("device:true:true:false", device(allFeatures.copy(deviceSensitiveReadTools = true)))
        assertEquals("device:true:false:true", device(allFeatures.copy(deviceSensitiveActionTools = true)))
    }

    private fun names(flags: ModelToolCatalogFlags): List<String> =
        ModelToolCatalogBuilder.build(flags, hooks) { it }.functionNames()

    private fun JSONArray.addTool(name: String) {
        put(AgentToolSchema.function(name, name, JSONObject().put("type", "object")))
    }

    private fun JSONArray.functionNames(): List<String> =
        (0 until length()).map { getJSONObject(it).getJSONObject("function").getString("name") }
}
