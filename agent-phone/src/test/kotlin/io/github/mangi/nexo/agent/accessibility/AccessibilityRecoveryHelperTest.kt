package io.github.mangi.nexo.agent.accessibility

import android.app.Application
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36, 37], application = Application::class)
class AccessibilityRecoveryHelperTest {
    @Test
    fun malformedPartialOrDuplicateHelperResultsNeverClaimARebind() {
        val marker = AccessibilityRecoveryCommandMain.MARKER
        val result = BoundedRootCommandExecutor.Result(0, marker + "{\"version\":1,\"outcome\":\"REQUESTED\"}", "", false, false)
        assertEquals(AccessibilityRebindOutcome.REQUESTED, parseOutcome(result))
        assertNull(parseOutcome(result.copy(truncated = true)))
        assertNull(parseOutcome(result.copy(timedOut = true)))
        assertNull(parseOutcome(result.copy(stdout = result.stdout + "\n" + result.stdout)))
        assertNull(parseOutcome(result.copy(stdout = marker + "{\"version\":2,\"outcome\":\"REQUESTED\"}")))
        assertNull(parseOutcome(result.copy(stdout = marker + "{}")))
    }

    @Test
    fun vendorRiskExemptionFailureForcesManualRecoveryConfirmation() {
        val marker = AccessibilityRecoveryCommandMain.MARKER
        val result = BoundedRootCommandExecutor.Result(
            0,
            marker + "{\"version\":1,\"outcome\":\"REQUESTED\",\"exemption\":\"FAILED\"}",
            "",
            false,
            false,
        )
        assertEquals(AccessibilityRebindOutcome.MANUAL_REQUIRED, parseOutcome(result))
    }

    @Test
    fun exemptionHelperResultMustBeExplicit() {
        val marker = AccessibilityRecoveryCommandMain.MARKER
        val result = BoundedRootCommandExecutor.Result(
            0,
            marker + "{\"version\":1,\"outcome\":\"REQUESTED\",\"exemption\":\"ALREADY_EXEMPT\"}",
            "",
            false,
            false,
        )
        assertEquals(
            VendorRiskCloseExemptionOutcome.ALREADY_EXEMPT,
            parseRiskExemptionOutcome(result),
        )
        assertNull(parseRiskExemptionOutcome(result.copy(truncated = true)))
        assertNull(
            parseRiskExemptionOutcome(
                result.copy(stdout = marker + "{\"version\":1,\"outcome\":\"REQUESTED\"}"),
            ),
        )
    }
}
