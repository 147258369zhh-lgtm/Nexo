package io.github.mangi.nexo.agent.tool

import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudArtifactRecoveryTest {
    private val file = ArtifactRecord("id", "previous", "out", "out", "file", ArtifactStatus.VERIFIED, 0L)

    @Test
    fun missingSubjectNeverAuthorizesRecoveryFromAnUnrelatedRun() {
        assertFalse(CloudToolExecution.mayRecover(file, "other", null, null))
        assertFalse(CloudToolExecution.mayRecover(file.copy(subjectType = "meeting"), "other", "meeting", null))
        assertTrue(CloudToolExecution.mayRecover(file, "previous", null, null))
        val owned = file.copy(subjectType = "conversation", subjectId = "chat")
        assertTrue(CloudToolExecution.mayRecover(owned, "other", "conversation", "chat"))
        assertFalse(CloudToolExecution.mayRecover(owned, "other", "meeting", "chat"))
        assertFalse(CloudToolExecution.mayRecover(owned.copy(status = ArtifactStatus.FAILED), "previous", "conversation", "chat"))
    }

    @Test
    fun recoveryDeduplicatesNestedIdsInEncounterOrderWithoutRecursing() {
        var nested = JSONObject().put("artifact_id", "second")
        repeat(4_096) { nested = JSONObject().put("child", nested) }
        val result = JSONObject().put("outputs", JSONArray()
            .put(JSONObject().put("artifact_id", "first")).put(nested).put(JSONObject().put("artifact_id", "first")))
        assertEquals(listOf("first", "second"), CloudToolExecution.recoveredArtifactIds(result).toList())
    }
}
