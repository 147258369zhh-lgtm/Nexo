package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class Plugin2EffectiveCallTest {
    private val call = AgentToolProtocol.ToolCall("c1", "plugin_action", """{"target":"draft","size":1}""")

    @Test
    fun equivalentArgumentsRetainTheAuthorizedCall() {
        assertSame(call, plugin2EffectiveCall(call, JSONObject().put("size", 1).put("target", "draft")))
    }

    @Test
    fun changedDestinationRequiresAFreshAuthorization() {
        val finalCall = plugin2EffectiveCall(call, JSONObject(call.argumentsJson).put("target", "published"))
        assertNotSame(call, finalCall)
        assertEquals(call.id, finalCall.id)
        assertEquals("published", JSONObject(finalCall.argumentsJson).getString("target"))
    }

    @Test
    fun oversizeChangesNeverMatchThroughAnEmptyDigest() {
        val args = JSONObject().put("text", "a".repeat(34_000))
        val original = call.copy(argumentsJson = args.toString())
        assertNotSame(original, plugin2EffectiveCall(original, args.put("target", "other")))
    }
}
