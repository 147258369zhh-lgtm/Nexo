package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.core.TinkEnvelope

import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import java.io.File
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpOAuthPendingStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private val client = McpOAuthClient(McpOAuthTransport { error("Unexpected network request") }, clock = { 100L })
    private val binding = McpOAuthBinding("https://mcp.example/r", "https://auth.example", "client-id",
        NEXO_MCP_OAUTH_REDIRECT_URI, "https://auth.example/token?tenant=example".toHttpUrl())
    private val provider = McpOAuthProvider(binding, "https://auth.example/auth?tenant=example".toHttpUrl(),
        listOf("files:read", "files:write"), true)
    private val server = McpServerSetting("server-id", "private-display-name", binding.resource, enabled = false,
        protocolMode = "test-version", authorizationType = McpAuthorizationType.OAUTH, stdioCommand = "cmd",
        stdioArguments = listOf("arg"), launchCommand = "launch", workingDirectory = "/work",
        executionTarget = "debian", linuxBackend = "proot", createdAt = 42,
        tools = listOf(McpToolDefinition("catalog-tool", description = "private-tool-info", inputSchemaJson = "{}")),
        enabledToolNames = setOf("catalog-tool"), lastError = "authorization-code-marker", lastCheckedAt = 75)
    private fun handoff(id: String) = McpOAuthHandoff(server, "revision", id, client.begin(provider, listOf("files:read")))
    private fun store() = EncryptedMcpOAuthPendingStore(temp.root, key)
    private fun slot() = temp.root.listFiles()!!.single()
    private fun failure(reason: McpOAuthError, action: () -> Unit) =
        assertEquals(reason, assertThrows(McpOAuthException::class.java) { action() }.reason)

    private fun cipher(mode: Int, iv: ByteArray? = null): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        if (iv == null) init(mode, key) else init(mode, key, GCMParameterSpec(128, iv))
        updateAAD("nexo_mcp_oauth_pending_v1".encodeToByteArray())
    }

    @Test fun reopenedCiphertextRestoresPkceBindingAndOnlyConnectionFields() {
        val value = handoff("attempt-id")
        assertNull(store().read())
        store().save(value)
        val bytes = slot().readBytes()
        val raw = bytes.toString(Charsets.ISO_8859_1)
        listOf(binding.issuer, value.attempt.state, value.attempt.verifier, value.attemptId).forEach { assertFalse(it in raw) }
        val domain = "nexo_mcp_oauth_pending_v1"
        val plaintext = TinkEnvelope(domain) { key }.openRecord("pending", bytes, domain.encodeToByteArray()).decodeToString()
        val fields = Json.parseToJsonElement(plaintext).jsonObject.getValue("server").jsonObject.keys
        assertEquals(setOf("id", "enabled", "createdAt", "url", "transportType", "protocolMode", "authorizationType",
            "stdioCommand", "stdioArguments", "launchCommand", "workingDirectory", "executionTarget", "linuxBackend"), fields)
        listOf("private-display-name", "private-tool-info", "authorization-code-marker").forEach { assertFalse(it in plaintext) }
        val restored = requireNotNull(store().read())
        assertEquals(value.attemptId, restored.attemptId)
        assertEquals(value.credentialRevision, restored.credentialRevision)
        assertTrue(server.sameConnectionAs(restored.server))
        assertEquals(server.id, restored.server.id)
        assertEquals(server.createdAt, restored.server.createdAt)
        assertEquals(server.enabled, restored.server.enabled)
        assertEquals(binding, restored.attempt.provider.binding)
        assertEquals(provider.authorizationEndpoint, restored.attempt.provider.authorizationEndpoint)
        assertTrue(restored.attempt.provider.requiresIssuerInCallback)
        assertEquals(provider.defaultScopes, restored.attempt.provider.defaultScopes)
        assertEquals(value.attempt.scopes, restored.attempt.scopes)
        assertEquals(value.attempt.startedAtMillis, restored.attempt.startedAtMillis)
        assertEquals(value.attempt.authorizationUrl, restored.attempt.authorizationUrl)
        assertEquals(value.attempt.state, restored.attempt.state)
        assertEquals(value.attempt.verifier, restored.attempt.verifier)
        assertFalse(restored.toString().contains(restored.attempt.verifier))
        store().save(value)
        assertFalse(bytes.contentEquals(slot().readBytes()))
    }
    @Test fun validLegacyHandoffIsRetainedOnFailedUpgradeAndMigratesOnlyOnce() {
        val value = handoff("old")
        store().save(value)
        val domain = "nexo_mcp_oauth_pending_v1"
        val clear = TinkEnvelope(domain) { key }.openRecord("pending", slot().readBytes(), domain.encodeToByteArray())
        val encoder = cipher(Cipher.ENCRYPT_MODE)
        val legacy = encoder.iv + encoder.doFinal(clear)
        slot().writeBytes(legacy)
        val blocked = EncryptedMcpOAuthPendingStore(temp.root) { create -> if (create) error("locked") else key }
        assertEquals(value.attempt.state, blocked.read()?.attempt?.state)
        assertTrue(legacy.contentEquals(slot().readBytes()))
        assertEquals(value.attempt.state, store().read()?.attempt?.state)
        val migrated = slot().readBytes()
        assertTrue(TinkEnvelope.isRecord(migrated))
        assertEquals(value.attempt.verifier, store().read()?.attempt?.verifier)
        assertTrue(migrated.contentEquals(slot().readBytes()))
    }
    @Test fun corruptedTruncatedAndAuthenticatedMalformedRecordsCanBeReplaced() {
        val first = handoff("first")
        val next = McpOAuthHandoff(server, null, "next", first.attempt)
        store().save(first)
        val file = slot()
        val encrypted = file.readBytes()
        val badTag = encrypted.clone().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        val encoder = cipher(Cipher.ENCRYPT_MODE)
        val malformed = encoder.iv + encoder.doFinal("""{"attemptId":"incomplete"}""".encodeToByteArray())
        for (bad in listOf(badTag, encrypted.copyOf(5), malformed)) {
            file.writeBytes(bad)
            failure(McpOAuthError.INVALID_CONFIGURATION) { store().read() }
            store().save(next)
            assertEquals("next", store().read()?.attemptId)
            assertNull(store().read()?.credentialRevision)
        }
    }

    @Test fun temporarilyUnavailableKeyPreservesCommittedRecordForRetry() {
        store().save(handoff("old"))
        val before = slot().readBytes()
        val locked = EncryptedMcpOAuthPendingStore(temp.root) { throw KeyStoreException("locked") }
        failure(McpOAuthError.STORE_UNAVAILABLE) { locked.read() }
        failure(McpOAuthError.STORE_UNAVAILABLE) { locked.save(handoff("replacement")) }
        assertArrayEquals(before, slot().readBytes())
        assertEquals("old", store().read()?.attemptId)
    }

    @Test fun failedStagingLeavesPreviousHandoffReadable() {
        store().save(handoff("previous"))
        val committed = slot()
        val bytes = committed.readBytes()
        val staged = File(temp.root, "${committed.name}.new")
        assertTrue(staged.mkdir())
        File(staged, "busy").writeText("busy")
        failure(McpOAuthError.STORE_UNAVAILABLE) { store().save(handoff("replacement")) }
        assertArrayEquals(bytes, committed.readBytes())
        assertEquals("previous", store().read()?.attemptId)
        failure(McpOAuthError.STORE_UNAVAILABLE) { store().clear() }
        assertNull(store().read())
    }

    @Test fun inaccessibleSlotIsReportedAsStoreUnavailable() {
        store().save(handoff("old"))
        val file = slot()
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        File(file, "child").writeText("busy")
        failure(McpOAuthError.STORE_UNAVAILABLE) { store().read() }
        failure(McpOAuthError.STORE_UNAVAILABLE) { store().clear() }
    }

    @Test fun clearErasesOldBackupAndStagingWithoutReadingTheKey() {
        store().save(handoff("old"))
        val file = slot()
        file.copyTo(File(temp.root, "${file.name}.bak"))
        file.copyTo(File(temp.root, "${file.name}.new"))
        assertTrue(file.delete())
        assertNull(store().read())
        store().save(handoff("new"))
        EncryptedMcpOAuthPendingStore(temp.root) { error("No key needed to clear") }.clear()
        assertTrue(temp.root.listFiles()!!.isEmpty())
        store().clear()
        assertNull(store().read())
    }

    @Test fun returnedCodeAndTokenAreNeverSerializedFromAnAuthorizationUrl() {
        val attempt = client.begin(provider)
        val poisoned = attempt.authorizationUrl.newBuilder().addQueryParameter("code", "private-code-marker")
            .addQueryParameter("access_token", "private-access-marker").build()
        store().save(McpOAuthHandoff(server, null, "pending", McpOAuthAttempt(poisoned, provider,
            attempt.state, attempt.verifier, attempt.scopes, attempt.startedAtMillis)))
        val bytes = slot().readBytes()
        val domain = "nexo_mcp_oauth_pending_v1"
        val plaintext = TinkEnvelope(domain) { key }.openRecord("pending", bytes, domain.encodeToByteArray()).decodeToString()
        assertFalse("private-code-marker" in plaintext)
        assertFalse("private-access-marker" in plaintext)
        assertEquals(attempt.authorizationUrl, store().read()?.attempt?.authorizationUrl)
    }
}
