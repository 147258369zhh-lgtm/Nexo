package io.github.mangi.nexo.fork.meeting

import io.github.zhh_lgtm.nexo.run.RunStopSignal
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingHostPlanTest {
    @Test fun refreshedCatalogCannotRedirectASelectedRemoteByReusingItsName() {
        val original = MeetingProfileOption("peer", "summary", false, remoteAgentId = "alpha")
        val other = original.copy(remoteAgentId = "beta")
        val local = original.copy(remoteAgentId = null)
        val selected = setOf(original.name)
        assertTrue(sameRemoteIdentities(selected, listOf(original), listOf(original)))
        assertFalse(sameRemoteIdentities(selected, listOf(original), listOf(other)))
        assertFalse(sameRemoteIdentities(selected, listOf(original), listOf(local)))
        assertFalse(sameRemoteIdentities(selected, listOf(local), listOf(other)))
    }

    private fun recruit(count: Int): String {
        val profiles = (1..count).joinToString { """{"profile_name":"member-$it","summary":"review"}""" }
        val work = (1..count).joinToString { """{"participant":"member-$it","instruction":"work"}""" }
        return """{"mode":"delegate","create_agents":[$profiles],"tasks":[$work]}"""
    }

    @Test fun recruitmentCapIsValidatedBeforeDispatchAndNeverTruncatesTheRoster() {
        assertEquals(0, parseHostPlan(recruit(2), 1).assignments.size)
        assertEquals(2, parseHostPlan(recruit(2), 2).assignments.size)
        assertEquals(4, parseHostPlan(recruit(4), 4).createAgents.size)
        assertEquals(8, parseHostPlan(recruit(8), 8).assignments.size)
        assertEquals(0, parseHostPlan(recruit(9), 8).assignments.size)
    }

    @Test fun conflictingSoloOrNonTextTasksDoNotAuthorizeExecution() {
        for (invalid in listOf(
            recruit(1).replace("delegate", "solo"),
            recruit(1).replace("\"work\"", "true"),
            recruit(1).replace("\"review\"", "null"),
        )) {
            val rejected = parseHostPlan(invalid, 1)
            assertFalse(rejected.solo)
            assertTrue(rejected.assignments.isEmpty())
        }
        assertTrue(parseHostPlan("""{"mode":"solo","tasks":[]}""", 0).solo)
    }

    @Test fun unknownDependenciesAndCyclesAreRejected() {
        val a = MeetingHostAssignment("a", "one", listOf("b"))
        val b = MeetingHostAssignment("b", "two", listOf("a"))
        assertFalse(validPlanDependencies(listOf(a, b), listOf("a", "b")))
        assertFalse(validPlanDependencies(listOf(a), listOf("a")))
        assertTrue(validPlanDependencies(listOf(a, b.copy(dependsOn = emptyList())), listOf("a", "b")))
    }

    @Test fun stopSignalsRemainDistinguishableFromBackendErrors() {
        val stop = object : RuntimeException(), RunStopSignal {}
        for (error in listOf(CancellationException(), InterruptedException(), stop)) {
            assertSame(error, assertThrows(Exception::class.java) { error.rethrowMeetingControl() })
        }
        assertSame(stop, assertThrows(RuntimeException::class.java) {
            kotlinx.coroutines.runBlocking {
                meetingStageAttempt(onTimeout = { false }, onFailure = { false }) { throw stop }
            }
        })
        IllegalStateException("backend").rethrowMeetingControl()
    }
}
