package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import org.junit.Assert.*
import org.junit.Test

class PlanReviewAdmissionTest {
    @Test fun recoveryNeverImpliesConsent() {
        for (hasCommand in listOf(false, true)) {
            assertTrue(requiresPlanReview(RunMode.PLAN, false, hasCommand, true, false))
            assertTrue(requiresPlanReview(RunMode.PLAN, false, hasCommand, false, true))
        }
        assertTrue(requiresPlanReview(RunMode.PLAN, false, false, false, false))
        assertFalse(requiresPlanReview(RunMode.PLAN, false, true, false, false))
        assertTrue(requiresPlanReview(RunMode.PLAN, true, true, false, false))
        assertFalse(requiresPlanReview(RunMode.CHAT, false, false, false, false))
    }
}
