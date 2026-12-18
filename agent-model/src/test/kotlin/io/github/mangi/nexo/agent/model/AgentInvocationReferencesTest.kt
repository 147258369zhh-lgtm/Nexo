package io.github.mangi.nexo.agent.model

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentModelInvocationReferencesTest {
    @Test fun currentNexoReferencesRoundTripAndLegacyNexaReferencesRemainPlainText() {
        val current = AgentModelInvocationReferences.token("MCP", "server id", "Local server")
        val parsed = AgentModelInvocationReferences.parse(current).single()
        assertEquals("MCP", parsed.kind)
        assertEquals("server id", parsed.id)
        assertEquals("Local server", parsed.label)

        for (legacy in listOf(
            "@MCP[Local server](nexa-mcp:server%20id)",
            "@MCP[Local server](NEXA-mcp:server%20id)",
            "@Skill[Local skill](nExA-SkIlL:skill%20id)",
        )) assertTrue(legacy, AgentModelInvocationReferences.parse(legacy).isEmpty())
        assertEquals("Local server", AgentModelInvocationReferences.parse("@MCP[Local server]").single().label)
    }
}
