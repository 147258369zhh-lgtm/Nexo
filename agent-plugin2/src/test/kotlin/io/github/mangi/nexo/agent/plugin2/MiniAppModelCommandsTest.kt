package io.github.mangi.nexo.agent.plugin2

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniAppModelCommandsTest {
    @Test fun overrideCanGenerateWithoutAdvertisingAConfiguredModel() = runBlocking {
        val commands = MiniAppModelCommands({ null }, { _, _ -> error("unexpected host invocation") }) { request, emit ->
            assertEquals("hello", request.userPrompt)
            assertEquals(MiniAppModelImages.MAX_OUTPUT_TOKENS, request.maxTokens)
            emit("a")
            emit("b")
            ""
        }
        assertTrue(commands.isAvailable())
        assertFalse(commands.list().getBoolean("available"))
        val chunks = mutableListOf<String>()
        val result = commands.generate(JSONObject().put("prompt", " hello ").put("maxTokens", 50000)) {
            chunks.add(it)
        }
        assertEquals(listOf("a", "b"), chunks)
        assertEquals("ab", result.getString("text"))
    }

    @Test fun hostFinalTextTakesPriorityOverStreamFallback() = runBlocking {
        val commands = MiniAppModelCommands({ null }, { _, emit -> emit("delta"); "final" })
        assertFalse(commands.isAvailable())
        assertEquals("final", commands.generate(JSONObject().put("prompt", "test"), null).getString("text"))
    }
}
