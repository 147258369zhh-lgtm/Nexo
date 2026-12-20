package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.core.TinkEnvelope

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mangi.nexo.data.model.McpServerSetting
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

interface McpOAuthPendingStore {
    fun read(): McpOAuthHandoff?
    fun save(value: McpOAuthHandoff)
    fun clear()
}

class McpOAuthHandoff(
    val server: McpServerSetting,
    val credentialRevision: String?,
    val attemptId: String,
    val attempt: McpOAuthAttempt,
)

class EncryptedMcpOAuthPendingStore internal constructor(directory: File, private val key: (Boolean) -> SecretKey) :
    McpOAuthPendingStore {
    constructor(context: Context) : this(context.applicationContext.noBackupFilesDir.resolve("mcp-oauth-pending-v1"), ::keystoreKey)
    constructor(directory: File, key: SecretKey) : this(directory, { key })

    private val slot = directory.resolve("pending.bin").toPath()
    private val staged = slot.resolveSibling("pending.bin.new")
    private val backup = slot.resolveSibling("pending.bin.bak")
    private val envelope = TinkEnvelope(KEY_ALIAS, key)
    override fun read(): McpOAuthHandoff? = guarded {
        val input = try {
            Files.newInputStream(slot)
        } catch (_: NoSuchFileException) {
            return@guarded null
        }
        val bytes = input.use { it.readNBytes(MAX_BYTES + 1) }
        if (bytes.size !in (IV_BYTES + TAG_BYTES + 1)..MAX_BYTES) invalidRecord()
        val legacy = !TinkEnvelope.isRecord(bytes)
        val plaintext = try {
            if (legacy) {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(TAG_BYTES * 8, bytes, 0, IV_BYTES))
                cipher.updateAAD(AAD)
                cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)
            } else envelope.openRecord("pending", bytes, AAD)
        } catch (failure: java.security.GeneralSecurityException) {
            if (failure is java.security.KeyStoreException || failure is java.security.InvalidKeyException) throw failure
            invalidRecord()
        }
        try {
            val handoff = try {
                Json.decodeFromString(PendingDocument.serializer(), plaintext.decodeToString(throwOnInvalidSequence = true)).restore()
            } catch (failure: Exception) {
                if (failure is java.util.concurrent.CancellationException || failure is InterruptedException) throw failure
                invalidRecord()
            }
            if (legacy) TinkEnvelope.migrateIfPossible { save(handoff) }
            handoff
        } finally {
            plaintext.fill(0)
        }
    }

    override fun save(value: McpOAuthHandoff) = guarded<Unit> {
        val document = PendingDocument.from(value)
        val plaintext = Json.encodeToString(PendingDocument.serializer(), document).encodeToByteArray()
        val ciphertext = try {
            envelope.sealRecord("pending", plaintext, AAD)
        } finally {
            plaintext.fill(0)
        }
        check(ciphertext.size <= MAX_BYTES)
        Files.createDirectories(slot.parent)
        try {
            staged.toFile().outputStream().use { output ->
                output.write(ciphertext)
                output.fd.sync()
            }
            check(Files.readAllBytes(staged).contentEquals(ciphertext))
            Files.move(staged, slot, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    override fun clear() = guarded<Unit> {
        Files.deleteIfExists(slot)
        Files.deleteIfExists(staged)
        Files.deleteIfExists(backup)
    }

    private inline fun <T> guarded(action: () -> T): T = synchronized(lock) {
        try {
            action()
        } catch (failure: McpOAuthException) {
            throw failure
        } catch (stop: java.util.concurrent.CancellationException) {
            throw stop
        } catch (stop: InterruptedException) {
            throw stop
        } catch (_: Exception) {
            throw McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
        }
    }

    private companion object {
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val MAX_BYTES = 128 * 1024
        const val KEY_ALIAS = "nexo_mcp_oauth_pending_v1"
        val AAD = KEY_ALIAS.encodeToByteArray()
        val lock = Any()

        fun invalidRecord(): Nothing = throw McpOAuthException(McpOAuthError.INVALID_CONFIGURATION)

        fun keystoreKey(create: Boolean): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            check(create && !store.containsAlias(KEY_ALIAS))
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build())
                generateKey()
            }
        }
    }
}

@Serializable
private class PendingDocument(
    val server: JsonObject,
    val credentialRevision: String?,
    val attemptId: String,
    val resource: String,
    val issuer: String,
    val clientId: String,
    val redirectUri: String,
    val tokenEndpoint: String,
    val authorizationEndpoint: String,
    val requiresIssuerInCallback: Boolean,
    val defaultScopes: List<String>,
    val scopes: List<String>,
    val state: String,
    val verifier: String,
    val startedAtMillis: Long,
    val clientSecret: String? = null,
) {
    fun restore(): McpOAuthHandoff {
        require(server.keys == connectionFields && attemptId.isNotBlank() && state.isNotBlank() && verifier.isNotBlank())
        val connection = Json.decodeFromJsonElement(McpServerSetting.serializer(), JsonObject(server + ("name" to JsonPrimitive(""))))
        val binding = McpOAuthBinding(resource, issuer, clientId, redirectUri, mcpOAuthHttpsUrl(tokenEndpoint), clientSecret)
        val provider = McpOAuthProvider(binding, mcpOAuthHttpsUrl(authorizationEndpoint), defaultScopes, requiresIssuerInCallback)
        val url = provider.authorizationEndpoint.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("resource", resource)
            .addQueryParameter("code_challenge", oauthBase64(sha256(verifier.toByteArray(Charsets.US_ASCII))))
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("state", state)
            .apply { if (scopes.isNotEmpty()) addQueryParameter("scope", scopes.joinToString(" ")) }
            .build()
        return McpOAuthHandoff(connection, credentialRevision, attemptId,
            McpOAuthAttempt(url, provider, state, verifier, scopes, startedAtMillis))
    }

    companion object {
        private val connectionFields = setOf("id", "enabled", "createdAt", "url", "transportType", "protocolMode",
            "authorizationType", "stdioCommand", "stdioArguments", "launchCommand", "workingDirectory", "executionTarget", "linuxBackend")
        fun from(value: McpOAuthHandoff): PendingDocument {
            val attempt = value.attempt
            val provider = attempt.provider
            val binding = provider.binding
            // Endpoints can have a preconfigured query. Never persist an OAuth response parameter there.
            for (url in listOf(value.server.url, binding.resource, binding.issuer, binding.tokenEndpoint.toString(),
                    provider.authorizationEndpoint.toString())) {
                require(mcpOAuthHttpsUrl(url).queryParameterNames.none {
                    it.lowercase() in setOf("code", "access_token", "refresh_token", "id_token", "client_secret")
                })
            }
            require(java.net.URI(binding.redirectUri).let { it.rawQuery == null && it.rawFragment == null })
            val connection = with(value.server) {
                buildJsonObject {
                    put("id", id)
                    put("enabled", enabled)
                    put("createdAt", createdAt)
                    put("url", url)
                    put("transportType", transportType)
                    put("protocolMode", protocolMode)
                    put("authorizationType", authorizationType)
                    put("stdioCommand", stdioCommand)
                    put("stdioArguments", JsonArray(stdioArguments.map(::JsonPrimitive)))
                    put("launchCommand", launchCommand)
                    put("workingDirectory", workingDirectory)
                    put("executionTarget", executionTarget)
                    put("linuxBackend", linuxBackend)
                }
            }
            return PendingDocument(connection, value.credentialRevision, value.attemptId,
                binding.resource, binding.issuer, binding.clientId, binding.redirectUri, binding.tokenEndpoint.toString(),
                provider.authorizationEndpoint.toString(), provider.requiresIssuerInCallback, provider.defaultScopes,
                attempt.scopes, attempt.state, attempt.verifier, attempt.startedAtMillis, binding.clientSecret)
        }
    }
}
