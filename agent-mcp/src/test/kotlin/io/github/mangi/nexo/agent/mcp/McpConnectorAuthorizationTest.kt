package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class McpConnectorAuthorizationTest {
    private val endpoint = McpConnectorAuthorization.TENCENT_MEETING_ENDPOINT
    private val server = McpServerSetting("tencent", "Tencent", endpoint, authorizationType = McpAuthorizationType.BEARER)

    @Test fun protectedEditsKeepSeparatorsAndRejectDuplicateKeys() {
        val parse = McpConnectorAuthorization::parseProtectedInput
        val env = McpAuthorizationType.STDIO_ENV
        val headers = McpAuthorizationType.HEADERS
        assertNull(parse(headers, "  "))
        assertNull(parse(env, ""))
        assertEquals(mapOf("X" to " a=b"), (parse(env, "X= a=b\nY=") as McpCredential.StdioEnvironment).values)
        assertEquals(mapOf("X" to "a:b"), (parse(headers, " X : a:b ") as McpCredential.Headers).headers)
        assertThrows(IllegalArgumentException::class.java) { parse(headers, "X:a\nx:b") }
        assertThrows(IllegalArgumentException::class.java) { parse(env, "X=a\nX=b") }
    }

    @Test fun officialPageIsPinnedToTheRemoteTencentEndpointAndSupportedCredentialModes() {
        for (mode in listOf(McpAuthorizationType.NONE, McpAuthorizationType.BEARER,
            McpAuthorizationType.OAUTH, McpAuthorizationType.HEADERS)) {
            assertEquals("https://meeting.tencent.com/ai-skill.html",
                McpConnectorAuthorization.officialCredentialPage(server.copy(authorizationType = mode)))
        }
        for (untrusted in listOf(
            server.copy(url = "https://mcp.meeting.tencent.com.invalid/mcp/wemeet-open/v1"),
            server.copy(url = "$endpoint?key=fixture"),
            server.copy(url = "$endpoint#fragment"),
            server.copy(url = endpoint.replace("://", "://fixture@")),
            server.copy(url = "https://mcp.meeting.tencent.com/mcp/another-service"),
            server.copy(launchCommand = "local"),
            server.copy(transportType = McpTransportType.STDIO),
            server.copy(authorizationType = McpAuthorizationType.URL_KEY),
        )) assertNull(McpConnectorAuthorization.officialCredentialPage(untrusted))
    }

    @Test fun officialPersonalTokenUsesDocumentedHeaderPairAndLegacyBearerStillUsesAuthorization() {
        val personalToken = "synthetic-token.1_~+/-=="
        val headers = McpConnectorAuthorization.personalTokenCredential(personalToken)
        val personal = McpHttpAuthorization.create(server.copy(authorizationType = McpAuthorizationType.HEADERS),
            null, headers).applyTo(Request.Builder()).build()
        assertEquals(endpoint, personal.url.toString())
        assertEquals(personalToken, personal.header("X-Tencent-Meeting-Token"))
        assertEquals("v1.0.1", personal.header("X-Skill-Version"))
        assertNull(personal.header("Authorization"))

        val bearer = McpHttpAuthorization.create(server, "different-bearer", null).applyTo(Request.Builder()).build()
        assertEquals("Bearer different-bearer", bearer.header("Authorization"))
        assertNull(bearer.header("X-Tencent-Meeting-Token"))
        for (bad in listOf("", "Bearer synthetic-token", "synthetic-token\nInjected: value", "curl script")) {
            val failure = assertThrows(IllegalArgumentException::class.java) { McpConnectorAuthorization.personalTokenCredential(bad) }
            assertFalse(failure.message.orEmpty().contains("synthetic-token"))
        }
    }
}
