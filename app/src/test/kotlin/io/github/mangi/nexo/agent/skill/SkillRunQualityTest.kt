package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.junit.Assert.*
import org.junit.Test

class SkillRunQualityTest {
    private val read = AgentEvent.ToolFinished(2, "skill", "skills_read", "", 0, 0, true, confirmedForSkill = true)
    private val work = read.copy(round = 3, toolCallId = "action", name = "read_file")
    private val declared = listOf("read_file")

    private fun paired(result: AgentEvent.ToolFinished): List<AgentEvent> = listOf(
        AgentEvent.ToolStarted(result.round, result.toolCallId, result.name, ""), result,
    )

    private fun quality(vararg results: AgentEvent.ToolFinished, completed: Boolean = true,
        interrupted: Boolean = false, preloaded: Boolean = false, tools: List<String> = declared) =
        SkillRunQuality.outcome(completed, interrupted, results.flatMap(::paired), preloaded, tools)

    @Test fun textGuidanceAndControlCallsRecordUseWithoutGradingTheSkill() {
        assertNull(quality(read))
        assertNull(quality(preloaded = true))
        assertNull(quality(read, work, tools = emptyList()))
        assertNull(quality(read, work, tools = listOf("deliver_file")))
        for (name in listOf("skills_read_resource", "tool_activate", "memory_get", "learning_feedback", "plan_manage")) {
            assertNull(quality(read, work.copy(name = name), tools = listOf(name)))
        }
    }

    @Test fun onlyWorkAfterLoadingCanSupportSuccess() {
        assertNull(quality(work))
        assertNull(quality(work.copy(round = 1), read))
        assertNull(quality(read, work.copy(round = read.round)))
        assertEquals(true, quality(read, work))
        assertEquals(true, quality(work.copy(round = 1), preloaded = true))
    }

    @Test fun aFinalAnswerDoesNotConfirmFailedOrUnsettledWork() {
        val failed = work.copy(success = false, confirmedForSkill = false, failureCode = "INVALID_ARGUMENT")
        assertNull(quality(read, failed))
        assertNull(quality(read, work.copy(confirmedForSkill = false)))
        assertNull(quality(read, work.copy(effectUnknown = true)))
        assertNull(quality(read, work.copy(success = null)))
        assertNull(quality(read, work, interrupted = true))
        assertEquals(false, quality(read, failed, completed = false))
        assertNull(quality(read, failed.copy(failureCode = "PERMISSION_DENIED"), completed = false))
        assertNull(quality(read, failed.copy(failureCode = "TIMEOUT"), completed = false))
        assertNull(quality(read, work, completed = false))
    }

    @Test fun incompleteMismatchedOrDuplicateReceiptsCannotVerifyWork() {
        val events = paired(read) + paired(work)
        assertNull(SkillRunQuality.outcome(true, false, events.dropLast(1), false, declared))
        assertNull(SkillRunQuality.outcome(true, false, paired(read) + work, false, declared))
        assertNull(SkillRunQuality.outcome(true, false, events.dropLast(1) + work.copy(name = "write_file"), false, declared))
        assertNull(SkillRunQuality.outcome(true, false, events + paired(work), false, declared))
    }

    @Test fun receiptRequiresExplicitSettledSuccess() {
        fun confirmed(content: String) = io.github.mangi.nexo.agent.model.ToolReceiptEvidence.confirmedResult(AgentToolProtocol.ToolResult(content))
        assertTrue(confirmed("""{"ok":true,"exit_code":0}"""))
        for (content in listOf("done", "{}", """{"ok":false}""", """{"ok":true,"running":true}""",
            """{"ok":true,"status":"submitted"}""", """{"ok":true,"status":"failed"}""",
            """{"ok":true,"outcome_unknown":true}""", """{"ok":true,"exit_code":1}""")) {
            assertFalse(content, confirmed(content))
        }
    }
}
