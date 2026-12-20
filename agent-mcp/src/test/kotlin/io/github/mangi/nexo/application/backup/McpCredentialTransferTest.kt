package io.github.mangi.nexo.application.backup

import android.app.Application
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.repository.McpSecretStore
import javax.crypto.KeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class McpCredentialTransferTest {
    @get:Rule val files = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val store = McpSecretStore(RuntimeEnvironment.getApplication(), { "unavailable" }) { key }
    private val transfer by lazy { McpCredentialTransfer(store, McpOAuthCredentialStore(files.root) { key }) }

    @Test fun oauthKeepsOriginalEndpointsAndBinding() {
        val server = McpServerSetting(
            "one", "example", "https://mcp.example", authorizationType = McpAuthorizationType.OAUTH, createdAt = 42,
        )
        transfer.writeOAuth(
            server.id, server.createdAt, server.url, "https://issuer.example", "client", "app://callback",
            "https://AUTH.example", "https://token.example", "fixture-access", "fixture-refresh", 1000, listOf("read"),
        )
        assertNotNull(store.credentialGeneration(server.id))
        val credential = checkNotNull(transfer.readOAuth(server) { value, authorization, token ->
            assertEquals("https://AUTH.example", authorization)
            assertEquals("https://token.example", token)
            value
        })
        assertEquals(server.url, credential.binding.resource)
        assertEquals("fixture-refresh", credential.refreshToken)
        assertEquals(1000L, credential.expiresAtMillis)
        assertEquals(listOf("read"), credential.scopes)
        assertNull(transfer.readOAuth(server.copy(authorizationType = McpAuthorizationType.NONE)) { v, _, _ -> v })
    }

    @Test fun malformedUrlKeyAndUnknownTypeDoNotRotateOrReplaceCredential() {
        val type = McpAuthorizationType.URL_KEY
        val url = "https://mcp.example/service"
        transfer.writeProtected("two", url, type, emptyMap(), "param", "fixture")
        val generation = checkNotNull(store.credentialGeneration("two"))
        transfer.writeProtected("two", url, type, emptyMap(), " ", "replacement")
        transfer.writeProtected("two", url, "unknown", emptyMap(), "other", "replacement")
        assertEquals(generation, store.credentialGeneration("two"))
        val stored = store.protectedCredential("two", type, url) as McpCredential.UrlKey
        assertEquals("param", stored.parameterName)
        assertEquals("fixture", stored.value)
    }
}
