package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillRunSelectionTest {
    private fun entry(id: String, conflicts: List<String> = emptyList()) = SkillIndexEntry(
        id = id, name = id, description = "", rootPath = "", skillFilePath = "",
        hasScripts = false, hasAssets = false, hasReferences = false, hasEvals = false,
        declaration = SkillDeclaration(allowedTools = listOf("read_file"), conflictsWith = conflicts),
    )

    @Test fun recipesAreCheckedAfterCompatibilityAndUnavailableSelectionsAreRejected() = runBlocking {
        val seen = mutableListOf<String>()
        val skills = SkillRunSelection(listOf(entry("auto-hidden"), entry("auto-ios").copy(compatibility = "iOS"), entry("manual")))
        val result = skills.resolve("", emptyList(), { seen += it; false }) { it.name }
        assertEquals(listOf("auto-hidden"), seen)
        assertEquals(listOf("manual"), result.context.installedSkills.map { it.id })
        val failure = runCatching { skills.resolve("", listOf("auto-hidden"), { false }) { it.name } }.exceptionOrNull()
        assertEquals("UNAVAILABLE", failure?.message)
    }

    @Test fun preservesSelectionOrderAndRejectsConflictsOrDuplicateIds() = runBlocking {
        val skills = SkillRunSelection(listOf(entry("alpha", listOf("beta")), entry("beta"), entry("gamma")))
        suspend fun select(vararg ids: String) = skills.resolve("", ids.toList(), { error("not a recipe") }) { it.name }
        val selection = select("gamma", "alpha")
        assertEquals(listOf("gamma", "alpha"), selection.context.selectedSkillIds)
        assertEquals(selection.context.selectedSkillIds, selection.context.installedSkills.map { it.id })
        assertEquals("CONFLICT", runCatching { select("alpha", "beta") }.exceptionOrNull()?.message)
        assertEquals("INVALID_SELECTION", runCatching { select("alpha", "alpha") }.exceptionOrNull()?.message)
    }

    @Test fun onlySuccessfulReadReceiptsContributePublishedAndDeclaredTools() = runBlocking {
        val evidence = SkillRunEvidence()
        val context = SkillContext(installedSkills = listOf(entry("alpha")))
        for (invalid in listOf("bad", """{"ok":false,"id":"alpha"}""", """{"ok":true,"id":" "}""")) {
            evidence.readResult(invalid, context) { error("unexpected lookup") }
        }
        assertTrue(evidence.usedIds.isEmpty())
        evidence.readResult("""{"ok":true,"id":"alpha"}""", context) { "read_file\nsearch\n\nsearch" }
        assertEquals(listOf("alpha"), evidence.usedIds)
        assertEquals(listOf("read_file", "search"), evidence.evidenceTools)
    }

    private fun request(source: String) = AgentRuntimeWire.RunRequest(
        runId = "run", prompt = "", images = emptyList(),
        config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "", model = "test", systemPrompt = ""),
        handoff = AgentRuntimeWire.EntryHandoff("id", source, "scope"),
        preloadedWorkflowSkill = AgentRuntimeWire.PreloadedWorkflowSkill("alpha", listOf("read_file")),
    )

    @Test fun onlyScheduledPreloadsReceiveCreditAndLocalFailureDoesNotBlockEvolution() = runBlocking {
        val warnings = mutableListOf<String>()
        val evidence = SkillRunEvidence { warnings.add(it) }
        evidence.accept(AgentEvent.ToolStarted(1, "call", "read_file", ""))
        evidence.accept(AgentEvent.ToolFinished(1, "call", "read_file", "", 0, 0, success = true, confirmedForSkill = true))
        val recorded = mutableListOf<Pair<List<String>, Boolean?>>()
        for (source in listOf(AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE)) {
            evidence.recordUsage(
                request(source), true, { false },
                recordLocal = { _, _ -> error("local store unavailable") },
                recordEvolution = { ids, result -> recorded += ids to result },
            )
        }
        assertEquals(List(2) { "Skill usage record unavailable: IllegalStateException" }, warnings)
        assertEquals(2, recorded.size)
        assertTrue(recorded.first().first.isEmpty())
        assertNull(recorded.first().second)
        assertEquals(listOf("alpha") to true, recorded.last())
    }

    @Test fun cancelledUsageDoesNotContinueRecording() = runBlocking {
        val stop = kotlinx.coroutines.CancellationException("stop")
        val caught = runCatching {
            SkillRunEvidence().recordUsage(
                request(AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE), true, { false },
                recordLocal = { _, _ -> throw stop },
                recordEvolution = { _, _ -> throw AssertionError("recording after cancellation") },
            )
        }.exceptionOrNull()
        assertTrue(caught === stop)
    }

    @Test fun truncatedEvidenceDoesNotAttributeQuality() = runBlocking {
        val evidence = SkillRunEvidence()
        evidence.accept(AgentEvent.RunFailed("ignore"))
        repeat(101) { evidence.accept(AgentEvent.ToolStarted(it, "id", "read_file", "")) }
        assertEquals(100, evidence.events.size)
        assertEquals(1, (evidence.events.first() as AgentEvent.ToolStarted).round)
        assertTrue(evidence.truncated)
        var queried = false
        val recorded = mutableListOf<Boolean?>()
        evidence.recordUsage(
            request(AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE), true, { queried = true; false },
            recordLocal = { _, result -> recorded += result },
            recordEvolution = { _, result -> recorded += result },
        )
        assertEquals(false, queried)
        assertEquals(listOf(null, null), recorded)
    }
}
