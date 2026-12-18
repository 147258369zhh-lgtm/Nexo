package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentModelToolCatalogTest {
    @Test
    fun schemaCatalogsComposeIntoValidUniqueProviderFunctions() {
        val tools = JSONArray().put(AgentModelConversationToolCatalog.schema())
        AgentModelProjectToolCatalog.appendTo(tools)
        AgentModelLearningToolCatalog.appendTo(tools)
        AgentModelFileVisionToolCatalog.appendTo(tools)
        AgentModelVoiceToolCatalog.appendTo(tools)
        AgentModelScheduleToolCatalog.appendTo(tools)
        AgentModelMemoryToolCatalog.appendTo(tools)
        AgentModelWebToolCatalog.appendTo(tools)
        AgentModelNexoAppControlToolCatalog.appendTo(tools)

        val names = tools.functionNames()
        assertEquals(names.size, names.toSet().size)
        assertEquals(names.toSet(), AgentToolSchema.sanitizeFunctionCatalog(tools).functionNames().toSet())
        assertTrue(names.containsAll(setOf(
            "conversation_history", "project_workspace_status", "project_workspace_publish", "learning_feedback",
            "read_image", "voice_synthesize", "schedule_create", "schedule_list", "schedule_pause", "schedule_delete",
            "memory_get", "knowledge_search", "knowledge_read_section", "knowledge_table_query", "knowledge_table_upsert",
            "memory_write", "web_search", "fetch_url", "nexo_control",
        )))
    }

    @Test
    fun memoryAndWebCatalogFlagsOnlyChangeTheirOptionalToolGroups() {
        val readOnlyMemory = JSONArray().also { AgentModelMemoryToolCatalog.appendTo(it, writable = false) }
        assertTrue("memory_get" in readOnlyMemory.functionNames())
        assertTrue("knowledge_search" in readOnlyMemory.functionNames())
        assertFalse("knowledge_table_upsert" in readOnlyMemory.functionNames())
        assertFalse("memory_write" in readOnlyMemory.functionNames())

        val staticWeb = JSONArray().also { AgentModelWebToolCatalog.appendTo(it, includeSearch = false) }
        assertEquals(listOf("fetch_url"), staticWeb.functionNames())
    }

    @Test
    fun toolSchemasKeepTheirRequiredConfirmationAndIdentityFields() {
        val projectPublish = JSONArray().also(AgentModelProjectToolCatalog::appendTo)
            .function("project_workspace_publish")
        assertEquals(setOf("paths", "change_fingerprint"), projectPublish.requiredNames())

        val scheduleCreate = JSONArray().also(AgentModelScheduleToolCatalog::appendTo)
            .function("schedule_create")
        assertEquals(setOf("title", "prompt", "kind", "start_at", "confirmed"), scheduleCreate.requiredNames())

        val nexoControl = JSONArray().also(AgentModelNexoAppControlToolCatalog::appendTo)
            .function("nexo_control")
        assertEquals(setOf("action"), nexoControl.requiredNames())
    }

    @Test
    fun skillCatalogFlagsOnlyExposeTheirOwnOptionalToolGroups() {
        val defaults = JSONArray().also { AgentModelSkillToolCatalog.appendTo(it) }
        assertEquals(listOf("skills_list", "skills_read", "skills_read_resource"), defaults.functionNames())

        val allFeatures = JSONArray().also {
            AgentModelSkillToolCatalog.appendTo(
                it,
                githubDiscovery = true,
                githubInstall = true,
                runtimePreparation = true,
            )
        }
        assertEquals(
            listOf(
                "skills_list", "skills_read", "skills_read_resource", "skills_prepare_runtime",
                "skills_list_curated", "skills_inspect_github", "skills_install_from_github",
            ),
            allFeatures.functionNames(),
        )
        assertEquals(
            allFeatures.functionNames(),
            AgentToolSchema.sanitizeFunctionCatalog(allFeatures).functionNames(),
        )
    }

    @Test
    fun terminalCatalogReportsOnlyMissingActionSpecificTextArguments() {
        assertEquals(setOf("terminal", "terminal_job", "terminal_daemon"), AgentModelTerminalToolCatalog.names)
        assertEquals("command", AgentModelTerminalToolCatalog.missingActionParameter("terminal", JSONObject()))
        assertEquals(
            "session_id",
            AgentModelTerminalToolCatalog.missingActionParameter("terminal", JSONObject().put("action", "close")),
        )
        assertEquals(
            "job_id",
            AgentModelTerminalToolCatalog.missingActionParameter("terminal_job", JSONObject().put("action", "wait")),
        )
        assertEquals(
            "task_id",
            AgentModelTerminalToolCatalog.missingActionParameter("terminal_daemon", JSONObject().put("action", "logs")),
        )
        assertNull(AgentModelTerminalToolCatalog.missingActionParameter("terminal", JSONObject().put("action", "check_root")))
        assertNull(AgentModelTerminalToolCatalog.missingActionParameter("unknown_tool", JSONObject()))
    }

    private fun JSONArray.functionNames(): List<String> =
        (0 until length()).map { getJSONObject(it).getJSONObject("function").getString("name") }

    private fun JSONArray.function(name: String): JSONObject =
        (0 until length()).map { getJSONObject(it) }
            .first { it.getJSONObject("function").getString("name") == name }
            .getJSONObject("function")

    private fun JSONObject.requiredNames(): Set<String> =
        getJSONObject("parameters").getJSONArray("required").let { required ->
            (0 until required.length()).mapTo(mutableSetOf(), required::getString)
        }
}
