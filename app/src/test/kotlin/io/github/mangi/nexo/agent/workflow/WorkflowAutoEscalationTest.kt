package io.github.mangi.nexo.agent.workflow

import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowAutoEscalationTest {
    @Test
    fun chatModeWithAutoEscalationAllowsAndPromotesPlanAndGoalWithoutPermissionElevation() {
        val emptySnapshot = { WorkflowSnapshot(scopeId = "s1") }
        val policy = WorkflowRunPolicy(
            mode = RunMode.CHAT,
            runId = "r1",
            scope = "s1",
            reviewOnly = false,
            allowAutoEscalation = true,
            snapshot = emptySnapshot,
        )

        assertTrue(policy.allows("goal_manage", EffectClass.REVERSIBLE_WRITE, JSONObject().put("action", "create")))
        assertTrue(policy.allows("plan_manage", EffectClass.REVERSIBLE_WRITE, JSONObject().put("action", "replace")))
        assertTrue(policy.escalateFromChat(RunMode.PLAN))
        assertEquals(RunMode.PLAN, policy.mode)

        // Cannot re-escalate once already out of CHAT
        assertFalse(policy.escalateFromChat(RunMode.GOAL))

        val goalPolicy = WorkflowRunPolicy(
            mode = RunMode.CHAT,
            runId = "r2",
            scope = "s1",
            reviewOnly = false,
            allowAutoEscalation = true,
            snapshot = emptySnapshot,
        )
        assertTrue(goalPolicy.escalateFromChat(RunMode.GOAL))
        assertEquals(RunMode.GOAL, goalPolicy.mode)
    }

    @Test
    fun disabledOrSimpleOrReviewOnlyNeverEscalates() {
        val emptySnapshot = { WorkflowSnapshot(scopeId = "s1") }
        val disabledPolicy = WorkflowRunPolicy(
            mode = RunMode.CHAT,
            runId = "r3",
            scope = "s1",
            reviewOnly = false,
            allowAutoEscalation = false,
            snapshot = emptySnapshot,
        )
        assertFalse(disabledPolicy.escalateFromChat(RunMode.GOAL))
        assertEquals(RunMode.CHAT, disabledPolicy.mode)
        assertTrue(disabledPolicy.allows("plan_manage", EffectClass.REVERSIBLE_WRITE, JSONObject().put("action", "set")))
        assertFalse(disabledPolicy.escalateFromChat(RunMode.PLAN))

        val reviewOnlyPolicy = WorkflowRunPolicy(
            mode = RunMode.CHAT,
            runId = "r4",
            scope = "s1",
            reviewOnly = true,
            allowAutoEscalation = true,
            snapshot = emptySnapshot,
        )
        assertFalse(reviewOnlyPolicy.escalateFromChat(RunMode.GOAL))

        val simplePolicy = WorkflowRunPolicy(
            mode = RunMode.SIMPLE,
            runId = "r5",
            scope = "s1",
            reviewOnly = false,
            allowAutoEscalation = true,
            snapshot = emptySnapshot,
        )
        assertFalse(simplePolicy.escalateFromChat(RunMode.PLAN))
        assertFalse(simplePolicy.allows("plan_manage", EffectClass.REVERSIBLE_WRITE, JSONObject().put("action", "replace")))
    }
}
