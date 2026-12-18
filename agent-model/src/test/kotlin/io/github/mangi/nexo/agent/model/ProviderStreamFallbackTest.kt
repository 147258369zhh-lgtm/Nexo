package io.github.mangi.nexo.agent.model

import java.io.IOException
import java.io.InterruptedIOException
import javax.net.ssl.SSLException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderStreamFallbackTest {
    @Test
    fun retriesOnlyRetryableTransportFailuresFromTheExplicitAllowlist() {
        assertTrue(AgentModelProviderStreamFallback.canRetryAsNonStreaming(IOException("connection reset")))
        assertTrue(AgentModelProviderStreamFallback.canRetryAsNonStreaming(InterruptedIOException("timed out")))
        assertTrue(AgentModelProviderStreamFallback.canRetryAsNonStreaming(AgentModelFailure.incompleteStream("truncated")))
    }

    @Test
    fun rejectsNonRetryableAndUnclassifiedFailures() {
        assertFalse(AgentModelProviderStreamFallback.canRetryAsNonStreaming(
            AgentModelFailure("STREAM_INCOMPLETE", false, "already emitted content"),
        ))
        assertFalse(AgentModelProviderStreamFallback.canRetryAsNonStreaming(SSLException("certificate failure")))
        assertFalse(AgentModelProviderStreamFallback.canRetryAsNonStreaming(IllegalArgumentException("invalid request")))
        assertFalse(AgentModelProviderStreamFallback.canRetryAsNonStreaming(Throwable("not an Exception")))
    }
}
