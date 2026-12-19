package io.github.zhh_lgtm.nexo.run

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ControlMutationSettlementTest {
    @Test fun pendingAndBothChecksPrecedeTheEffectAndVerifiedSettlement() {
        val host = Host()
        val result = runBlocking { host.execute() }
        assertEquals(listOf("grant", "snapshot", "pending:before", "grant", "mode", "effect", "normalize", "snapshot",
            "decorate", "settle:APPLIED", "receipt"), host.trace)
        assertEquals("pending", result.auditId)
        assertEquals(true, result.changed)
        assertEquals("after", host.records.single().observed)
    }

    @Test fun revocationOrChangedApprovalAfterPendingDoesNotEnterTheEffect() {
        for (change in listOf("grant", "mode")) {
            val host = Host()
            val denied = IllegalStateException(change)
            host.denied = denied
            host.denyAfterPending = change == "grant"
            val thrown = assertThrows(IllegalStateException::class.java) { runBlocking { host.execute() } }
            assertSame(denied, thrown)
            assertFalse("effect" in host.trace)
            assertEquals(ControlMutationSettlement.Phase.FAILED, host.records.single().phase)
            assertSame(denied, host.records.single().failure)
        }
    }

    @Test fun cancellationAfterAnEffectStillRecordsUncertainAndKeepsTheOriginalException() {
        val host = Host()
        val cancellation = CancellationException("cancelled")
        var cleanupWasActive = false
        host.onEffect = {
            currentCoroutineContext()[Job]?.cancel(cancellation)
            throw cancellation
        }
        host.onSnapshot = {
            if (host.trace.contains("effect")) cleanupWasActive = currentCoroutineContext()[Job]?.isActive == true
        }
        val thrown = assertThrows(CancellationException::class.java) { runBlocking { host.execute() } }
        assertSame(cancellation, thrown)
        assertTrue(cleanupWasActive)
        assertEquals(ControlMutationSettlement.Phase.UNCERTAIN, host.records.single().phase)
        assertSame(cancellation, host.records.single().failure)
    }

    @Test fun rollbackCapableMutationRequiresBothSnapshotsAtTheirOriginalBoundaries() {
        val missingBefore = Host().apply { snapshots = arrayListOf(null) }
        val beforeFailure = assertThrows(IllegalStateException::class.java) { runBlocking { missingBefore.execute() } }
        assertEquals("SETTINGS_SNAPSHOT_UNAVAILABLE", beforeFailure.message)
        assertFalse("effect" in missingBefore.trace)
        assertTrue(missingBefore.records.isEmpty())
        assertEquals(listOf(beforeFailure), missingBefore.auditFailures)

        val missingAfter = Host().apply { snapshots = arrayListOf("before", null, "observed later") }
        val afterFailure = assertThrows(IllegalStateException::class.java) { runBlocking { missingAfter.execute() } }
        assertEquals("SETTINGS_RESULT_UNVERIFIED", afterFailure.message)
        assertTrue("effect" in missingAfter.trace)
        assertEquals(ControlMutationSettlement.Phase.UNCERTAIN, missingAfter.records.single().phase)
        assertEquals("observed later", missingAfter.records.single().observed)
    }

    @Test fun onlyScopedSkippedMutationsOmitTheObservedAuditValue() {
        val unchanged = Host().apply { snapshots = arrayListOf("same", "same") }
        assertEquals(false, runBlocking { unchanged.execute() }.changed)
        assertEquals(ControlMutationSettlement.Phase.NO_CHANGE, unchanged.records.single().phase)
        assertEquals("same", unchanged.records.single().observed)

        val skipped = Host().apply { skip = true }
        val result = runBlocking { skipped.execute() }
        assertEquals(false, result.changed)
        assertEquals("after", result.after)
        assertEquals(ControlMutationSettlement.Phase.NO_CHANGE, skipped.records.single().phase)
        assertNull(skipped.records.single().observed)
    }

    @Test fun nondurableExecutionUsesAppendAuditWithoutMutationRecord() {
        val host = Host()
        val result = runBlocking { host.execute(durable = false) }
        assertEquals("append", result.auditId)
        assertNull(result.changed)
        assertTrue(host.records.isEmpty())
        assertTrue("audit:before:after" in host.trace)
        assertFalse(host.trace.any { it.startsWith("pending") })
    }

    @Test fun secondSnapshotFailureStillSettlesPendingRecordAndKeepsOriginalCause() {
        val host = Host()
        val primary = IllegalStateException("save")
        val secondary = IllegalArgumentException("read")
        host.onEffect = { throw primary }
        host.onSnapshot = { if ("effect" in host.trace) throw secondary }
        val thrown = assertThrows(IllegalStateException::class.java) { runBlocking { host.execute() } }
        assertSame(primary, thrown)
        assertSame(secondary, thrown.suppressed.single())
        assertEquals(ControlMutationSettlement.Phase.UNCERTAIN, host.records.single().phase)
        assertNull(host.records.single().observed)
        assertSame(primary, host.records.single().failure)
    }

    private data class Result(var auditId: String? = null, var changed: Boolean? = null, var after: String? = null)

    private class Host {
        val trace = mutableListOf<String>()
        val records = mutableListOf<ControlMutationSettlement.DurableRecord<String>>()
        val auditFailures = mutableListOf<Throwable>()
        var snapshots = arrayListOf<String?>("before", "after", "after")
        var skip = false
        var denied: IllegalStateException? = null
        var denyAfterPending = false
        var onSnapshot: suspend () -> Unit = {}
        var onEffect: suspend () -> Unit = {}
        private var grantChecks = 0

        suspend fun execute(durable: Boolean = true): Result = ControlMutationSettlement.execute(
            durable = durable,
            reversible = true,
            requireLiveGrant = {
                trace += "grant"
                if (++grantChecks > 1 && denyAfterPending) denied?.let { throw it }
            },
            requireUnchangedApproval = { trace += "mode"; denied?.let { throw it } },
            snapshot = { trace += "snapshot"; onSnapshot(); snapshots.removeFirstOrNull() },
            appendPending = { trace += "pending:$it"; "pending" },
            effect = { trace += "effect"; onEffect(); Result() },
            normalizeResult = { trace += "normalize" },
            decoration = { result, _, after -> trace += "decorate"; result.after = after },
            skipChange = { skip },
            equalSnapshots = String::equals,
            settle = { trace += "settle:${it.phase}"; records += it },
            appendAudit = { before, after, failure ->
                trace += "audit:$before:$after"
                failure?.let(auditFailures::add)
                "append"
            },
            addAuditResult = { result, id, changed -> trace += "receipt"; result.auditId = id; result.changed = changed },
        )
    }
}
