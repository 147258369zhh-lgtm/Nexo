package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.prompt.PromptInjectionConfig
import io.github.mangi.nexo.agent.prompt.PromptMacroContext
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.agent.prompt.ResolvedPromptInjection
import io.github.mangi.nexo.agent.prompt.TestPromptModel
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelPromptInjectionResolverTest {
    @Test
    fun unreadablePreferencesLeaveTheModelRequestUsable() {
        var reads = 0
        val load: () -> PromptInjectionConfig = {
            reads++
            throw ClassCastException("Stored prompt value is not a string")
        }
        val result = ModelPromptInjectionResolver.resolve(
            loadConfig = load,
            model = TestPromptModel("fixture", "model", "system"),
            scope = PromptRunScope(),
            macros = PromptMacroContext(),
            latestUserText = "question",
            turnCount = 1,
        )
        assertEquals(1, reads)
        assertEquals(ResolvedPromptInjection(), result)
    }

    @Test(expected = java.util.concurrent.CancellationException::class)
    fun cancellingTheReadCannotStartAFallbackRequest() {
        ModelPromptInjectionResolver.resolve(
            loadConfig = { throw java.util.concurrent.CancellationException() },
            model = TestPromptModel("fixture", "model", "system"),
            scope = PromptRunScope(),
            macros = PromptMacroContext(),
            latestUserText = "question",
            turnCount = 1,
        )
    }
}
