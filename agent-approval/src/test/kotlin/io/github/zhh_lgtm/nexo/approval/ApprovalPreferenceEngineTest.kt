package io.github.zhh_lgtm.nexo.approval

import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalPreferenceEngineTest {
    private val digestA = "a".repeat(64)
    private val digestB = "b".repeat(64)

    private fun sampleScope(tool: String = "file_write", learnable: Boolean = true) = ApprovalActionScope(
        tool = tool,
        hostIdentity = "native-android",
        schemaDigest = digestA,
        effect = EffectClass.REVERSIBLE_WRITE,
        project = "proj-1",
        argumentsDigest = digestB,
        learnable = learnable,
        targetLabel = "notes.md",
    )

    @Test
    fun canonicalJsonHashIsOrderIndependentAndRedactsSecrets() {
        val left = JSONObject().put("b", 1.0).put("a", "ok")
        val right = JSONObject().put("a", "ok").put("b", 1)
        assertTrue(ApprovalJsonDigest.equal(left, right))
        assertEquals(ApprovalJsonDigest.hash(left), ApprovalJsonDigest.hash(right))

        val redacted = ApprovalJsonDigest.protectReason(
            "failed with api_key sk-secret123",
            JSONObject().put("api_key", "sk-secret123"),
        )
        assertFalse(redacted.contains("sk-secret123"))
        assertTrue(redacted.contains("[已保护]"))
    }

    @Test
    fun preferenceLearningRequiresThreeApprovalsAndResetsOnRefusalOrRevoke() {
        val scope = sampleScope()
        var rows = JSONArray()
        val now = 1_700_000_000_000L

        rows = ApprovalPreferenceEngine.applyLocalUserDecision(rows, scope, approved = true, nowMs = now, validityDays = 7)
        rows = ApprovalPreferenceEngine.applyLocalUserDecision(rows, scope, approved = true, nowMs = now + 1, validityDays = 7)
        val afterTwo = ApprovalPreferenceEngine.matching(rows, scope, now + 2, learningEnabled = true)
        assertNotNull(afterTwo)
        assertFalse(afterTwo!!.isCandidate)

        rows = ApprovalPreferenceEngine.applyLocalUserDecision(rows, scope, approved = true, nowMs = now + 3, validityDays = 7)
        val afterThree = ApprovalPreferenceEngine.matching(rows, scope, now + 4, learningEnabled = true)
        assertTrue(afterThree!!.isCandidate)

        // Refusal clears approvals and blocks reuse.
        rows = ApprovalPreferenceEngine.applyLocalUserDecision(rows, scope, approved = false, nowMs = now + 5, validityDays = 7)
        val refused = ApprovalPreferenceEngine.matching(rows, scope, now + 6, learningEnabled = true)
        assertEquals(0, refused!!.approvals)
        assertEquals(1, refused.refusals)
        assertFalse(refused.isCandidate)

        // Revocation creates tombstone even when learning is disabled.
        val (revoked, updated) = ApprovalPreferenceEngine.revoke(rows, scope.key, now + 7)
        assertTrue(revoked)
        val tombstone = ApprovalPreferenceEngine.matching(updated, scope, now + 8, learningEnabled = false)
        assertNotNull(tombstone)
        assertTrue(tombstone!!.revoked)
    }

    @Test
    fun restoredPositiveEvidenceNeverAutoQualifiesAndPreservesLocalBlockers() {
        val scope = sampleScope()
        val now = 1_700_000_000_000L
        var rows = JSONArray()
        repeat(3) {
            rows = ApprovalPreferenceEngine.applyLocalUserDecision(rows, scope, approved = true, nowMs = now + it, validityDays = 7)
        }
        val exported = ApprovalPreferenceEngine.exportEvidence(rows, validityDays = 7, nowMs = now + 10)
        val restored = ApprovalPreferenceEngine.mergeRestoreEvidence(
            existing = JSONArray(),
            backup = exported,
            clearRuntimeState = true,
        )
        assertNull(ApprovalPreferenceEngine.matching(restored, scope, now + 20, learningEnabled = true))
        val decoded = ApprovalPreferenceEngine.list(restored).single()
        assertEquals(0, decoded.approvals)
        assertTrue(decoded.restoredPending)
    }

    @Test
    fun runSessionGrantsAreScopedPerRunAndConsumeOnceAtomically() {
        RunSessionApprovalGrants.clearAllForTests()
        RunSessionApprovalGrants.grantForRun("run-1", "file_write", "scope-a")
        assertTrue(RunSessionApprovalGrants.isGrantedForRun("run-1", "file_write"))
        assertTrue(RunSessionApprovalGrants.isGrantedForRun("run-1", "other", "scope-a"))
        assertFalse(RunSessionApprovalGrants.isGrantedForRun("run-2", "file_write"))

        RunSessionApprovalGrants.grantOnce("run-1", "appr-1", "shell", "digest-1")
        RunSessionApprovalGrants.grantOnce("run-1", "appr-1", "shell", "digest-1")
        assertFalse(RunSessionApprovalGrants.consumeOnce("run-1", "shell", null))
        assertFalse(RunSessionApprovalGrants.consumeOnce("run-1", "shell", "digest-2"))
        assertTrue(RunSessionApprovalGrants.consumeOnce("run-1", "shell", "digest-1"))
        assertFalse(RunSessionApprovalGrants.consumeOnce("run-1", "shell", "digest-1"))
        RunSessionApprovalGrants.clearRun("run-1")
        assertFalse(RunSessionApprovalGrants.isGrantedForRun("run-1", "file_write"))
    }
}
