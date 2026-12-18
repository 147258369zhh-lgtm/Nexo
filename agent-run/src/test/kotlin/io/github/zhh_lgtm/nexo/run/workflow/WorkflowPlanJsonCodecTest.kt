package io.github.zhh_lgtm.nexo.run.workflow

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PlanStep
import io.github.zhh_lgtm.nexo.kernel.api.PlanStepState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowPlanJsonCodecTest {
    @Test
    fun parsesStepDefaultsAndTreatsIrreversibleWritesAsHighRisk() {
        val parsed = WorkflowPlanJsonCodec.parsePlanSteps(
            JSONArray()
                .put(JSONObject()
                    .put("id", " ")
                    .put("title", "First")
                    .put("effect", "reversible_write")
                    .put("reversible", false)
                    .put("depends_on", JSONArray().put(" upstream ").put(" ").put("upstream"))
                    .put("required_capabilities", JSONArray().put("shell"))
                    .put("estimated_cost", " ")
                    .put("verification", " "))
                .put(JSONObject().put("title", "Second").put("effect", "read"))
                .put(JSONObject().put("title", "Third").put("effect", "unknown_effect")),
        )

        assertEquals("s1", parsed[0].id)
        assertEquals(EffectClass.HIGH_RISK, parsed[0].effectClass)
        assertEquals(false, parsed[0].reversible)
        assertEquals(setOf("upstream"), parsed[0].dependsOn)
        assertEquals(setOf("shell"), parsed[0].requiredCapabilities)
        assertNull(parsed[0].estimatedCost)
        assertEquals("核对执行结果", parsed[0].verification)
        assertEquals("s2", parsed[1].id)
        assertEquals(EffectClass.READ, parsed[1].effectClass)
        assertTrue(parsed[1].reversible)
        assertEquals(EffectClass.HIGH_RISK, parsed[2].effectClass)
        assertEquals(false, parsed[2].reversible)
    }

    @Test
    fun parsesRecognizedInlineProgressAndBoundsDetails() {
        val steps = listOf(step("first"), step("second"), step("third"))
        val longDetail = "x".repeat(1_500)
        val progress = WorkflowPlanJsonCodec.parseInlineStepProgress(
            JSONArray()
                .put(JSONObject().put("status", "completed").put("detail", " checked "))
                .put(JSONObject().put("status", "unknown").put("detail", "ignored"))
                .put(JSONObject().put("status", "failed").put("detail", longDetail)),
            steps,
        )

        assertEquals(PlanStepState.DONE, progress.getValue("first").state)
        assertEquals("checked", progress.getValue("first").detail)
        assertEquals(PlanStepState.BLOCKED, progress.getValue("third").state)
        assertEquals(1_000, progress.getValue("third").detail.length)
        assertEquals(2, progress.size)
    }

    private fun step(id: String) = PlanStep(id, id, "", verification = "check", reversible = true)
}
