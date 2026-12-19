package io.github.mangi.nexo.agent.artifact

import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.data.repository.verifiedLocalArtifact
import io.github.zhh_lgtm.nexo.application.api.ArtifactRecord
import io.github.zhh_lgtm.nexo.application.api.ArtifactStatus
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubjectArtifactProjectionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun ledgerPathsMustBeVerifiedReadableAndInsideTheWorkspace() {
        val root = temp.newFolder("workspace")
        temp.newFile("secret")
        val file = File(root, "report").apply { writeText("ok") }
        val record = ArtifactRecord("id", "run", "report", "report", "text", ArtifactStatus.VERIFIED, 0L)
        assertEquals(file.canonicalFile, verifiedLocalArtifact(record, root))
        assertNull(verifiedLocalArtifact(record.copy(path = "../secret"), root))
        assertNull(verifiedLocalArtifact(record.copy(status = ArtifactStatus.PENDING), root))
        assertNull(verifiedLocalArtifact(record.copy(status = ArtifactStatus.FAILED), root))
    }

    @Test
    fun cancellationLeavesProjectionRetryable() {
        val projection = SubjectArtifactProjection()
        assertThrows(AgentRunCancelledException::class.java) {
            runBlocking { projection.ensureProjected { throw AgentRunCancelledException() } }
        }
        var calls = 0
        runBlocking { repeat(2) { projection.ensureProjected { calls++ } } }
        assertEquals(1, calls)
    }

    @Test
    fun concurrentCallsWaitForTheFirstProjection() = runBlocking {
        val done = CompletableDeferred<Unit>()
        val projection = SubjectArtifactProjection()
        val first = async(start = CoroutineStart.UNDISPATCHED) { projection.ensureProjected { done.await() } }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            projection.ensureProjected { error("duplicate projection") }
        }
        try {
            assertFalse(second.isCompleted)
        } finally {
            done.complete(Unit)
        }
        first.await()
        second.await()
    }
}
