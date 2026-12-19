package io.github.mangi.nexo.agent.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class McpOAuthDialogRestoreTest {
    @Test fun waitsForRestoreAndReturnsOriginalAttemptForCancel() = runBlocking {
        val restored = CompletableDeferred<Unit>()
        var status = McpOAuthAndroidStatus(McpOAuthAndroidPhase.IDLE)
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            restoredMcpDialogStatus("server", null, { status }) {
                restored.await()
                status = McpOAuthAndroidStatus(McpOAuthAndroidPhase.AWAITING_BROWSER, "server", attemptId = "original")
            }
        }
        assertFalse(result.isCompleted)
        restored.complete(Unit)
        assertTrue(result.await()!!.belongsTo("server", "original"))
    }

    @Test fun idleAllowsLaunchAndStoreFailureStopsIt() = runBlocking {
        val idle = McpOAuthAndroidStatus(McpOAuthAndroidPhase.IDLE)
        assertNull(restoredMcpDialogStatus("server", null, { idle }) {})
        val error = runCatching { restoredMcpDialogStatus("server", null, { idle }) {
            throw McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
        } }.exceptionOrNull()
        assertEquals(McpOAuthError.STORE_UNAVAILABLE, (error as McpOAuthException).reason)
        var current = idle
        val failure = restoredMcpDialogStatus("server", null, { current }) {
            current = McpOAuthAndroidStatus(McpOAuthAndroidPhase.FAILED, "server", McpOAuthError.EXPIRED_ATTEMPT, "old")
        }
        assertEquals(McpOAuthError.EXPIRED_ATTEMPT, failure?.error)
    }
}
