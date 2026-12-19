package io.github.mangi.nexo.agent.model

import io.github.zhh_lgtm.nexo.kernel.api.RunArtifactReference
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolReceiptEvidenceTest {
    private val artifacts = listOf(RunArtifactReference("local", "report.txt"))

    @Test fun submissionIsNotCompletionEvenWhenAnArtifactWasCaptured() {
        for (field in listOf(
            """"status":" PENDING """", """"pending":true""", """"status":"FAILED"""",
            """"task_status":"RUNNING"""", """"task_status":"CANCELED"""", """"task_status":"UNKNOWN"""",
            """"outcome_unknown":true""", """"exit_code":1""", """"running":true""",
        )) {
            val result = AgentToolProtocol.ToolResult("""{"ok":true,$field}""")
            assertFalse(field, ToolReceiptEvidence.confirmedResult(result))
            assertFalse(field, ToolReceiptEvidence.verifiedForWorkflow(result))
            assertFalse(field, ToolReceiptEvidence.verifiedForWorkflow(result.copy(artifacts = artifacts)))
        }
    }

    @Test fun acceptsCompletedMediaAndPreservesWorkflowSpecificReceipts() {
        val media = AgentToolProtocol.ToolResult("""{"ok":true,"pending":false,"task_status":"SUCCEEDED"}""")
        assertTrue(ToolReceiptEvidence.confirmedResult(media))
        assertTrue(ToolReceiptEvidence.verifiedForWorkflow(media))
        val shell = AgentToolProtocol.ToolResult("""{"ok":true,"status":"exited","exit_code":0}""")
        assertTrue(ToolReceiptEvidence.verifiedForWorkflow(shell))
        val plain = AgentToolProtocol.ToolResult("captured", artifacts = artifacts)
        assertTrue(ToolReceiptEvidence.verifiedForWorkflow(plain))
        assertFalse(ToolReceiptEvidence.confirmedResult(plain))
    }
}
