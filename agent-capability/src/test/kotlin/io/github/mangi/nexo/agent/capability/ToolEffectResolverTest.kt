package io.github.mangi.nexo.agent.capability

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolEffectResolverTest {
    @Test
    fun controlExecutionChecksTheCurrentRegistryAndOnlyForExecute() {
        var allowed = false
        val queried = mutableListOf<String>()
        val resolver = ToolEffectResolver { id ->
            queried += id
            allowed && id == "test.read"
        }
        val args = JSONObject().put("action", "execute").put("id", " test.read ")
        assertFalse(resolver.isProvenReadOnlyCall("nexo_control", args))
        allowed = true
        assertTrue(resolver.isProvenReadOnlyCall("nexo_control", args))
        assertFalse(resolver.isProvenReadOnlyCall("nexo_control", args.put("id", "unknown")))
        assertFalse(resolver.isProvenReadOnlyCall("nexo_control", args.put("action", "undo")))
        assertTrue(resolver.isProvenReadOnlyCall("plugin", args.put("action", "inspect")))
        assertFalse(resolver.isProvenReadOnlyCall("plugin", args.put("action", "install")))
        assertEquals(listOf("test.read", "test.read", "unknown"), queried)
    }
}
