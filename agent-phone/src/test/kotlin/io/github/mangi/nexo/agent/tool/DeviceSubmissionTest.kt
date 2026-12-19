package io.github.mangi.nexo.agent.tool

import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import java.util.concurrent.CancellationException
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceSubmissionTest {
    @Test
    fun cancellationIsNeverReportedAsAnUnknownSubmission() {
        for (stop in listOf(AgentRunCancelledException(), CancellationException(), InterruptedException())) {
            val thrown = assertThrows(Exception::class.java) { submitReceipt { throw stop } }
            assertSame(stop, thrown)
        }
    }

    @Test
    fun submissionNeedsAValidReceiptAndIsNeverRetried() {
        var calls = 0
        assertNull(submitReceipt { calls++; error("lost receipt") })
        assertTrue(calls == 1)
        assertNull(submitReceipt { "not json" })
        assertTrue(submitReceipt { """{"ok":true}""" }!!.getBoolean("ok"))
    }
}
