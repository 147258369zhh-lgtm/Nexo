package io.github.mangi.nexo.agent.skill

import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowSkillSelectionTest {
    private val entry = SkillIndexEntry(
        id = "auto-1", name = "guide", description = "guide",
        declaration = SkillDeclaration(allowedTools = listOf("read", "write", "delete")),
        rootPath = "", skillFilePath = "", hasScripts = false, hasReferences = false, hasAssets = false, hasEvals = false,
    )
    private val recipe = SkillRecipe(
        entry.id, "task:def", "title", "", "", "old\nread\n\nold", state = "active", updatedAt = 1,
    )
    private val parent = AgentToolPolicy(listOf("read", "delete", "old"), listOf("delete"))

    @Test fun recipeEvidenceCannotGrantToolsAndBodyIsBounded() = runBlocking {
        for (scope in listOf("global", "task:def", "conversation:1")) {
            val selection = WorkflowSkillSelection({ listOf(entry) }, { recipe.copy(scope = scope) }) { skill, reason ->
                assertEquals("自动任务明确选择的 Skill", reason)
                ResolvedSkillContext(skill.id, emptyMap(), bodyMarkdown = "a".repeat(24000) + "tail", triggerReason = reason)
            }
            val ready = selection.resolve(entry.id, "def", "conversation:1", parent) as WorkflowSkillSelection.Ready
            assertTrue(ready.policy.isAllowed("read"))
            for (tool in listOf("write", "delete", "old")) assertFalse(ready.policy.isAllowed(tool))
            assertEquals(entry.id, ready.preloaded.id)
            assertEquals(listOf("read", "write", "delete", "old"), ready.preloaded.tools)
            assertTrue(ready.prompt.endsWith("<selected_skill>\n" + "a".repeat(24000) + "\n</selected_skill>"))
        }
    }

    @Test fun deniedSelectionsNeverReadSkillContent() = runBlocking {
        suspend fun denied(candidate: SkillIndexEntry, current: SkillRecipe?): String {
            val selection = WorkflowSkillSelection({ listOf(candidate) }, { current }) { _, _ -> error("unexpected load") }
            return (selection.resolve(entry.id, "def", null, parent) as WorkflowSkillSelection.Denied).code
        }
        assertEquals("SKILL_UNAVAILABLE", denied(entry.copy(enabled = false), recipe))
        assertEquals("SKILL_UNAVAILABLE", denied(entry, null))
        assertEquals("SKILL_SCOPE_DENIED", denied(entry.copy(compatibility = "homekit"), recipe))
        assertEquals("SKILL_SCOPE_DENIED", denied(entry, recipe.copy(scope = "task:another")))
        for (state in listOf("paused", "rejected")) {
            assertEquals("SKILL_SCOPE_DENIED", denied(entry, recipe.copy(state = state)))
        }
    }

    @Test fun manualSkillMayLackRecipeButStillNeedsReadableBody() = runBlocking {
        val manual = entry.copy(id = "manual")
        val selection = WorkflowSkillSelection({ listOf(manual) }, { null }) { _, _ -> null }
        val denied = selection.resolve(manual.id, "def", null, parent) as WorkflowSkillSelection.Denied
        assertEquals("SKILL_READ_FAILED", denied.code)
    }
}
