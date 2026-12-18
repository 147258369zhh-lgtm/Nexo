package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.GoalState
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowDocumentCodecTest {
    private val codec = WorkflowDocumentCodec

    @Test
    fun legacyGoalAndCurrentBudgetKeepTheirMeaning() {
        val legacy = JSONObject("""{"goal_id":"g","session_id":"s","objective":"整理"}""")
        val first = codec.parseGoal(legacy)
        assertEquals(GoalState.DRAFT, first.state)
        assertNull(first.executionRunId)
        assertEquals(first, codec.parseGoal(codec.goalJson(first)))
        val running = codec.parseGoal(legacy.put("revision", 3).put("execution_run_id", "r")
            .put("state", "RUNNING").put("budget", JSONObject().put("cost_limit_micros", 12345678901L)
                .put("cost_currency", "CNY").put("soft_rounds", 2).put("hard_rounds", 4)))
        assertEquals(12345678901L, running.budget.costLimitMicros)
        assertEquals(running, codec.parseGoal(codec.goalJson(running)))
    }

    @Test
    fun partialPlanRetainsProgressAndRecoveryEvidence() {
        val plan = codec.parsePlan(JSONObject("""{
            "plan_id":"p","goal_id":"g","revision":2,"execution_run_id":"r","review_only":true,
            "proposal":"确认范围","original_request":"整理",
            "steps":[{"id":"s1","title":"读取","effect":"READ"}],
            "progress":{"s1":{"state":"RUNNING","detail":"读取中","evidence_ref":"e1","recovery_verification":true}}
        }"""))
        assertEquals(PlanStepState.RUNNING, plan.progress.getValue("s1").state)
        assertTrue(plan.progress.getValue("s1").recoveryVerification)
        assertEquals(plan, codec.parsePlan(codec.planJson(plan)))
    }

    @Test
    fun notepadKeepsUnicodeAndTimestamp() {
        val json = JSONObject().put("revision", 3).put("content", "记录：第一项").put("created_at", 12345L).put("author", "user")
        val note = codec.parseNotepad(json)
        assertEquals("记录：第一项", note.content)
        assertEquals(note, codec.parseNotepad(codec.notepadJson(note)))
    }
}
