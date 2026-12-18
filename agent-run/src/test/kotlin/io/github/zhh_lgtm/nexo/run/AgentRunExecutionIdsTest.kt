package io.github.zhh_lgtm.nexo.run

import io.github.zhh_lgtm.nexo.kernel.api.RunId
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentRunExecutionIdsTest {
    @Test
    fun itemIdKeepsPersistedUnicodeHashFormat() {
        val id = AgentRunExecutionIds.item(RunId("run-42"), "approval:suspended:审批-1")

        assertEquals("item-08123c94d6506ea75c5bf296e4045ee58d8ab15822785f390ab930cd347ad077", id)
        assertEquals(id, AgentRunExecutionIds.item(RunId("run-42"), "approval:suspended:审批-1"))
    }

    @Test
    fun toolAndHostedKeyNamespacesRemainDistinct() {
        val runId = RunId("run-42")
        val toolId = AgentRunExecutionIds.item(runId, "tool:3:call-9")
        val hostedId = AgentRunExecutionIds.item(runId, "hosted:3:call-9")

        assertEquals("item-af4b91cdd221a4de439ff368e63a35136d2ec02f0df2545456de4761bb64bd0c", toolId)
        org.junit.Assert.assertNotEquals(toolId, hostedId)
    }
}
