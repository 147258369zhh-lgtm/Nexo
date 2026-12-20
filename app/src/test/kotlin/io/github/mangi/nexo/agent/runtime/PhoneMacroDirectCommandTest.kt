package io.github.mangi.nexo.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneMacroDirectCommandTest {
    @Test
    fun parsesOnlyExplicitWholeCommands() {
        assertEquals("早安", PhoneMacroDirectCommand.parse("/phone-macro 早安"))
        assertEquals("my macro", PhoneMacroDirectCommand.parse("回放手机宏 my macro"))
        assertNull(PhoneMacroDirectCommand.parse("请回放手机宏 早安"))
        assertNull(PhoneMacroDirectCommand.parse("/phone-macro \n其他"))
        assertNull(PhoneMacroDirectCommand.parse("/phone-macro ${"a".repeat(81)}"))
    }

    @Test
    fun onlyActualTargetMismatchCanWakeModel() {
        val mismatch = """{"ok":false,"code":"TARGET_NOT_FOUND","fallback_to_model":true,"executed_steps":2,"total_steps":3}"""
        assertNotNull(PhoneMacroDirectCommand.outcome(mismatch).fallbackPrompt)
        for (code in listOf("TAP_FAILED", "OBSERVATION_FAILED", "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY", "UNKNOWN")) {
            val receipt = """{"ok":false,"code":"$code","fallback_to_model":true,"executed_steps":2,"total_steps":3}"""
            assertNull(PhoneMacroDirectCommand.outcome(receipt).fallbackPrompt)
        }
        assertNull(PhoneMacroDirectCommand.outcome("invalid").fallbackPrompt)
        assertNull(PhoneMacroDirectCommand.outcome("""{"ok":false,"code":"TARGET_NOT_FOUND","fallback_to_model":true}""").fallbackPrompt)
    }
}
