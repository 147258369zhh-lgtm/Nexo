package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.core.TinkEnvelope

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** One encrypted slot per local MCP server record. Never export these files or this key. */
class McpOAuthCredentialStore(
    private val directory: File,
    private val keyProvider: (create: Boolean) -> SecretKey,
) {
    constructor(context: Context) : this(File(context.applicationContext.noBackupFilesDir, "mcp-oauth-v1"), ::secretKey)
    private val envelope = TinkEnvelope(KEY_ALIAS, keyProvider)
    fun load(serverId: String, provider: McpOAuthProvider): McpOAuthCredential? = synchronized(lock) {
        guarded { read(slot(serverId), bindingData(serverId, provider), provider.binding) }
    }

    /** Non-secret mutation fingerprint for the repository; works even if the Keystore key is unavailable. */
    fun revision(serverId: String): String? = synchronized(lock) {
        guarded { readPayload(slot(serverId))?.let { oauthBase64(sha256(it)) } }
    }

    /** An explicit authorization replaces the slot. Repository must check its server still exists and matches. */
    fun save(serverId: String, provider: McpOAuthProvider, credential: McpOAuthCredential) = synchronized(lock) {
        oauthCheck(provider.binding == credential.binding, McpOAuthError.BINDING_MISMATCH)
        guarded { write(slot(serverId), bindingData(serverId, provider), credential) }
    }

    /** A stale refresh must not overwrite a later login or recreate a removed credential. */
    fun replaceIfCurrent(serverId: String, provider: McpOAuthProvider, previous: McpOAuthCredential,
        replacement: McpOAuthCredential): Boolean = synchronized(lock) {
        oauthCheck(provider.binding == previous.binding && provider.binding == replacement.binding, McpOAuthError.BINDING_MISMATCH)
        guarded {
            val file = slot(serverId)
            val aad = bindingData(serverId, provider)
            val current = read(file, aad, provider.binding)
            if (!matches(current, previous)) false
            else {
                write(file, aad, replacement)
                true
            }
        }
    }

    /** Clear invalid_grant/failed rotation without erasing a concurrent successful sign-in. */
    fun removeIfCurrent(serverId: String, provider: McpOAuthProvider, previous: McpOAuthCredential): Boolean = synchronized(lock) {
        oauthCheck(provider.binding == previous.binding, McpOAuthError.BINDING_MISMATCH)
        guarded {
            val file = slot(serverId)
            if (!matches(read(file, bindingData(serverId, provider), provider.binding), previous)) false
            else {
                delete(file)
                true
            }
        }
    }

    /** Store an opaque OAuth secret payload under this server slot using the same AES-GCM Keystore file. */
    fun saveOpaque(serverId: String, secret: String) = synchronized(lock) {
        oauthCheck(secret.isNotBlank(), McpOAuthError.INVALID_CONFIGURATION)
        guarded { writeRaw(slot(serverId), custodianBindingData(serverId), secret.toByteArray(Charsets.UTF_8)) }
    }

    /** Read an opaque OAuth secret payload written via [saveOpaque], returning null if absent or provider-bound. */
    fun loadOpaque(serverId: String): String? = synchronized(lock) {
        guarded { readRaw(slot(serverId), custodianBindingData(serverId))?.toString(Charsets.UTF_8) }
    }

    /** Remove on unlink, server removal or intentional binding change; no decryption required. */
    fun remove(serverId: String): Unit = synchronized(lock) { guarded { delete(slot(serverId)) } }

    private fun matches(current: McpOAuthCredential?, previous: McpOAuthCredential): Boolean =
        current != null && current.accessToken == previous.accessToken && current.refreshToken == previous.refreshToken &&
            current.expiresAtMillis == previous.expiresAtMillis && current.scopes == previous.scopes

    private fun delete(file: Path) {
        Files.deleteIfExists(file.sidecar(".new"))
        Files.deleteIfExists(file.sidecar(".bak"))
        Files.deleteIfExists(file)
    }

    private fun readPayload(file: Path): ByteArray? {
        recoverLegacyBackup(file)
        val input = try { Files.newInputStream(file) } catch (_: NoSuchFileException) { return null }
        return input.use { it.readNBytes(MAX_BYTES + 1) }.also { check(it.size in HEADER_BYTES + IV_BYTES + 16..MAX_BYTES) }
    }

    private fun readRaw(file: Path, aad: ByteArray): ByteArray? {
        val payload = readPayload(file) ?: return null
        val expectedHeader = sha256(aad)
        // Clean miss for a different binding; the same header is authenticated as AAD below.
        if (!payload.copyOfRange(0, HEADER_BYTES).contentEquals(expectedHeader)) return null
        val record = payload.copyOfRange(HEADER_BYTES, payload.size)
        if (TinkEnvelope.isRecord(record)) return envelope.openRecord(file.fileName.toString(), record, aad)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(false), GCMParameterSpec(128, payload, HEADER_BYTES, IV_BYTES))
        cipher.updateAAD(aad)
        val clear = cipher.doFinal(payload, HEADER_BYTES + IV_BYTES, payload.size - HEADER_BYTES - IV_BYTES)
        TinkEnvelope.migrateIfPossible { writeRaw(file, aad, clear) }
        return clear
    }

    private fun read(file: Path, aad: ByteArray, binding: McpOAuthBinding): McpOAuthCredential? {
        val decrypted = readRaw(file, aad) ?: return null
        val json = parseOAuthJson(decrypted.toString(Charsets.UTF_8))
        val expiry = json["expires_at"]?.let { (it as? JsonPrimitive)?.longOrNull ?: error("Invalid expiry") }
        return oauthCredential(binding, json.oauthString("access"), json.oauthString("refresh"), expiry,
            json.oauthString("scope")?.let(::parseScopes).orEmpty())
    }

    private fun write(file: Path, aad: ByteArray, credential: McpOAuthCredential) {
        val tokenPayload = buildJsonObject {
            put("access", credential.accessToken)
            credential.refreshToken?.let { put("refresh", it) }
            credential.expiresAtMillis?.let { put("expires_at", it) }
            if (credential.scopes.isNotEmpty()) put("scope", credential.scopes.joinToString(" "))
        }.toString().toByteArray(Charsets.UTF_8)
        writeRaw(file, aad, tokenPayload)
    }

    private fun writeRaw(file: Path, aad: ByteArray, plaintext: ByteArray) {
        check(directory.isDirectory || directory.mkdirs())
        val encrypted = sha256(aad) + envelope.sealRecord(file.fileName.toString(), plaintext, aad)
        check(encrypted.size <= MAX_BYTES)
        recoverLegacyBackup(file)
        val staged = file.sidecar(".new")
        try {
            staged.toFile().outputStream().use { output ->
                output.write(encrypted)
                output.fd.sync()
            }
            check(Files.readAllBytes(staged).contentEquals(encrypted))
            // Framework AtomicFile uses File.renameTo, which cannot replace an existing file on Windows.
            // Keep staging on the same filesystem and never delete the committed slot to force a move.
            Files.move(staged, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (failure: Exception) {
            runCatching { Files.deleteIfExists(staged) }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun recoverLegacyBackup(file: Path) {
        val backup = file.sidecar(".bak")
        if (!Files.notExists(backup)) Files.move(backup, file, ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun Path.sidecar(suffix: String): Path = resolveSibling("$fileName$suffix")

    private fun slot(serverId: String): Path {
        oauthCheck(serverId.isNotBlank() && serverId.length <= 512, McpOAuthError.INVALID_CONFIGURATION)
        return File(directory, "${oauthBase64(sha256(serverId.toByteArray(Charsets.UTF_8)))}.bin").toPath()
    }

    private fun bindingData(serverId: String, provider: McpOAuthProvider): ByteArray = with(provider.binding) {
        JsonArray(listOf("nexo-mcp-oauth-v1", serverId, resource, issuer, clientId, redirectUri, tokenEndpoint.toString())
            .map { JsonPrimitive(it) }).toString().toByteArray(Charsets.UTF_8)
    }

    private fun custodianBindingData(serverId: String): ByteArray =
        JsonArray(listOf("nexo-mcp-oauth-custodian-v1", serverId).map { JsonPrimitive(it) })
            .toString()
            .toByteArray(Charsets.UTF_8)

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (stop: java.util.concurrent.CancellationException) {
        throw stop
    } catch (stop: InterruptedException) {
        throw stop
    } catch (_: Exception) {
        throw McpOAuthException(McpOAuthError.STORE_UNAVAILABLE)
    }

    private companion object {
        const val KEY_ALIAS = "nexo_mcp_oauth_credentials_v1"
        const val HEADER_BYTES = 32
        const val IV_BYTES = 12
        const val MAX_BYTES = 48 * 1024
        val lock = Any()

        fun secretKey(create: Boolean): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            check(create && !store.containsAlias(KEY_ALIAS))
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build())
                generateKey()
            }
        }
    }
}
