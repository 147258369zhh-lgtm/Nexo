package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.capability.NexoLazyToolCatalog
import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import io.github.mangi.nexo.agent.model.AgentToolCatalog
import io.github.zhh_lgtm.nexo.application.api.InMemoryCapabilityDirectory
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SkillExecutionScopeTest {
    private fun skill(id: String, vararg tools: String) = SkillIndexEntry(
        id = id, name = id, description = "", rootPath = "/fixture", skillFilePath = "/fixture/SKILL.md",
        hasScripts = false, hasReferences = false, hasAssets = false, hasEvals = false,
        declaration = SkillDeclaration(allowedTools = tools.toList()),
    )

    @Test fun lookupLeavesParentAloneAndAnExplicitSkillCannotOutliveItsScope() {
        val terminal = skill("terminal-guide", "terminal")
        val parent = AgentToolPolicy(allowedTools = listOf("terminal", "skills_read", "nexo_control", "deliver_file"))
        val reference = SkillContext(installedSkills = listOf(terminal))
        fun scoped(context: SkillContext) = parent.intersect(SkillCoordination.executionPolicy(context))
        val ordinary = scoped(reference)
        assertTrue(ordinary.isAllowed("nexo_control"))
        assertTrue(ordinary.isAllowed("deliver_file"))
        val step = scoped(reference.copy(selectedSkillIds = listOf(terminal.id)))
        assertTrue(step.isAllowed("terminal"))
        assertTrue(step.isAllowed("skills_read"))
        assertFalse(step.isAllowed("nexo_control"))
        assertFalse(step.isAllowed("deliver_file"))
        assertFalse(step.isAllowed("release_gui"))
        assertTrue(scoped(reference).isAllowed("deliver_file"))
        assertFalse(step.intersect(AgentToolPolicy(disallowedTools = listOf("terminal"))).isAllowed("terminal"))
        val stepOnly = SkillCoordination.executionPolicy(reference, terminal.id)
        assertTrue(stepOnly.isAllowed("terminal"))
        assertFalse(stepOnly.isAllowed("deliver_file"))
        assertFalse(SkillCoordination.executionPolicy(SkillContext.EMPTY, terminal.id).isAllowed("terminal"))
        assertFalse(SkillCoordination.executionPolicy(reference.copy(installedSkills = listOf(
            terminal.copy(declaration = SkillDeclaration(compatibilityProblems = listOf("unsupported"))),
        )), terminal.id).isAllowed("terminal"))
    }

    @Test fun simultaneousSelectionsNeverCombineDistinctPermissionsOrInheritAnotherRun() {
        val a = skill("a", "read_file", "terminal")
        val b = skill("b", "read_*", "write_file")
        val context = SkillContext(listOf(a, b), listOf(a.id, b.id))
        val both = SkillCoordination.executionPolicy(context)
        assertTrue(both.isAllowed("read_file"))
        assertFalse(both.isAllowed("terminal"))
        assertFalse(both.isAllowed("write_file"))
        assertFalse(both.isAllowed("read_image"))
        assertFalse(SkillCoordination.executionPolicy(context.copy(installedSkills = listOf(a))).isAllowed("read_file"))
        val other = SkillCoordination.executionPolicy(context.copy(selectedSkillIds = listOf(b.id)))
        assertTrue(other.isAllowed("write_file"))
        assertFalse(other.isAllowed("terminal"))
    }

    @Test fun readingTwoGuidesDoesNotReplaceTheActivatedButlerOrTheDeliverySchema() {
        val first = skill("terminal-guide", "terminal")
        val second = skill("file-guide", "read_file")
        val context = SkillContext(listOf(first, second))
        val policy = SkillCoordination.executionPolicy(context)
        val model = AgentToolCatalog.build(terminalTools = true, browserTools = true)
        val directory = InMemoryCapabilityDirectory(NexoToolDescriptors.byId.values.toList())
        val catalog = NexoLazyToolCatalog(directory, policy::isAllowed, { true })
        catalog.updateModelSchemas(model, JSONArray())
        fun lookup(name: String): String {
            val response = catalog.execute("tool_search", JSONObject().put("query", name))!!
            return response.getJSONArray("tools").getJSONObject(0).getString("tool_id")
        }
        val butler = JSONObject().put("tool_id", "nexo_control")
        assertEquals("nexo_control", lookup("nexo_control doctor"))
        assertTrue(catalog.execute("tool_activate", butler)!!.getBoolean("ok"))
        for (guide in context.installedSkills) {
            val recommended = guide.declaration.allowedTools
            val projected = catalog.localSchemas(model, recommended)
            val names = (0 until projected.length()).map { projected.getJSONObject(it).getJSONObject("function").getString("name") }
            assertTrue("nexo_control" in names)
            assertTrue(catalog.execute("tool_describe", butler)!!.getBoolean("active"))
            for (name in listOf("deliver_file", "plan_manage", "goal_manage", "browser_use", "observe_screen")) {
                assertEquals(name, lookup(name))
            }
        }
        assertTrue(catalog.execute("tool_activate", JSONObject().put("tool_id", "deliver_file"))!!.getBoolean("ok"))
        assertEquals(setOf("nexo_control", "deliver_file"), catalog.activeToolIds())
    }
}
