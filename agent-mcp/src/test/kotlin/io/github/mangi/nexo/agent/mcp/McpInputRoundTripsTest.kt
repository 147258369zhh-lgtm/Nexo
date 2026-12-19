package io.github.mangi.nexo.agent.mcp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class McpInputRoundTripsTest {
    private fun prompt(index: Int) = JSONObject().put("resultType", "input_required").put("requestState", "state-$index")

    @Test fun acceptsCompletedEighthExchangeWithoutReplayingIt() {
        var count = 0
        val completed = JSONObject().put("resultType", "complete")
        val result = McpInputRoundTrips.complete(prompt(0), JSONObject(), null) { retry ->
            assertEquals("state-$count", retry.getString("requestState"))
            if (++count == 8) completed else prompt(count)
        }
        assertEquals(8, count)
        assertSame(completed, result)
    }

    @Test fun ninthExchangeStillRejected() {
        var count = 0
        val failure = assertThrows(IllegalStateException::class.java) {
            McpInputRoundTrips.complete(prompt(0), JSONObject(), null) { prompt(++count) }
        }
        assertEquals("MCP_INPUT_ROUND_TRIP_LIMIT", failure.message)
        assertEquals(8, count)
    }
}
