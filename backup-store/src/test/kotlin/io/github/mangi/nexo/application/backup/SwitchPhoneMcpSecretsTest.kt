package io.github.mangi.nexo.application.backup

import io.github.mangi.nexo.core.AgentLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class SwitchPhoneMcpSecretsTest {
    private val layout = SwitchPhoneLayout(SwitchPhoneArchive("approvals"), "media", "drafts") { it }
    private val warnings = mutableListOf<String>()
    private val logger = object : AgentLogger {
        override fun debug(message: () -> String) = kotlin.error("unexpected debug")
        override fun info(message: String) = kotlin.error("unexpected info")
        override fun warn(message: String) { warnings.add(message) }
        override fun error(message: String, throwable: Throwable?) = kotlin.error("unexpected error")
    }

    @Test fun damagedSlotsDoNotBlockOtherServersOrCustodianAliases() = runBlocking {
        val result = PortableSecretsBundle().withMcpSecrets(
            layout = layout,
            servers = { listOf("bad", "ok") },
            id = { it },
            bearer = { if (it == "bad") error("private") else "test-value" },
            readProtected = { if (it == "bad") error("private") else PortableMcpProtectedCredential("headers", "url") },
            readOAuth = { null },
            preferenceKeys = { setOf("unrelated", "bearer_oauth_custodian_ ", "bearer_oauth_custodian_ok") },
            logger = logger,
        )
        assertEquals(setOf("ok"), result.mcpBearerTokens.keys)
        assertEquals(setOf("ok"), result.mcpProtectedCredentials.keys)
        assertFalse(warnings.single().contains("private"))
        val written = mutableMapOf<String, String>()
        result.restoreMcpOAuth(layout, { _, _ -> error("unexpected OAuth") }) { id, secret -> written[id] = secret }
        assertEquals(mapOf("oauth_custodian_ok" to "test-value"), written)
    }

    @Test fun cancellationDuringCaptureAbortsBeforeReadingPreferences() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                PortableSecretsBundle().withMcpSecrets(
                    layout, { listOf("one") }, { it }, { null }, { null }, { throw CancellationException() },
                    { error("unexpected preferences") }, logger,
                )
            }
        }
    }
}
