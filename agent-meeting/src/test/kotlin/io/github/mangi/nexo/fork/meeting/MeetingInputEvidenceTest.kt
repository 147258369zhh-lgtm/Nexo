package io.github.mangi.nexo.fork.meeting

import io.github.zhh_lgtm.nexo.application.api.ExecutionCommit
import io.github.zhh_lgtm.nexo.application.api.ExecutionFact
import io.github.zhh_lgtm.nexo.kernel.api.ExecutionEvent
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MeetingInputEvidenceTest {
    private val id = RunId("meeting-test")
    private val request = commit(1, RunEventType.USER_INPUT_REQUIRED)
    private val resolution = commit(2, RunEventType.USER_INPUT_RESOLVED, true, "ref")

    private fun commit(seq: Long, type: RunEventType, ok: Boolean? = null, ref: String? = null) =
        ExecutionCommit(
            "event-$seq", ExecutionEvent(id, seq, type, RunSource.MEETING_PARTICIPANT, HostId("host"), seq),
            ExecutionFact("key-$seq", type, seq, success = ok, payloadRef = ref),
        )

    private fun body(owner: String = id.value, status: String = "answered", question: String = "confirm") =
        JSONObject().put("run_id", owner).put("question", question).put("result", JSONObject().put("status", status))

    private fun collect(vararg events: ExecutionCommit, payload: () -> JSONObject = { body() }) =
        committedMeetingAnswers(id.value, { run, after, limit ->
            assertEquals(id, run)
            assertEquals(200, limit)
            events.filter { it.event.sequence > after }.take(1)
        }) { ref ->
            assertEquals("ref", ref)
            payload()
        }

    @Test fun pairsAcrossPagesAndRejectsIncompleteOrUnmatchedEvents() {
        val answers = JSONArray(requireNotNull(collect(request, resolution)))
        assertEquals(1, answers.length())
        assertEquals("confirm", answers.getJSONObject(0).getString("question"))
        assertNull(collect(request))
        assertNull(collect(resolution))
        assertNull(collect(request, commit(2, RunEventType.USER_INPUT_RESOLVED, false)))
        assertNull(collect(request, commit(2, RunEventType.USER_INPUT_RESOLVED, true)))
    }

    @Test fun rejectsMismatchedOwnerStatusAndOversizeEvidence() {
        assertNull(collect(request, resolution) { body(owner = "other") })
        assertNull(collect(request, resolution) { body(status = "pending") })
        assertNull(collect(request, resolution) { body(question = "x".repeat(12_000)) })
    }

    @Test fun repeatedPageDoesNotLoopAndCancellationEscapes() {
        assertNull(committedMeetingAnswers(id.value, { _, _, _ -> listOf(request) }) { error("unexpected payload") })
        assertThrows(CancellationException::class.java) {
            collect(request, resolution) { throw CancellationException("stop") }
        }
    }
}
