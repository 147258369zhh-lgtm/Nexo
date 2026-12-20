package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.core.TinkEnvelope

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class CredentialVaultCipher(
    private val keyProvider: (create: Boolean) -> SecretKey = ::vaultSecretKey,
) {
    private val envelope = TinkEnvelope("vault", keyProvider)

    fun encrypt(entryId: String, host: String, plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        return protected {
            val aad = aad(entryId, host)
            val bytes = plaintext.toByteArray(Charsets.UTF_8)
            try {
                require(bytes.size <= MAX_PLAINTEXT_BYTES)
                PREFIX + Base64.getEncoder().encodeToString(envelope.sealBytes(entryId, bytes, aad))
            } finally {
                bytes.fill(0)
                aad.fill(0)
            }
        }
    }

    fun decrypt(entryId: String, host: String, ciphertext: String): String {
        if (ciphertext.isEmpty()) return ""
        return protected {
            val aad = aad(entryId, host)
            require((ciphertext.startsWith(PREFIX) || ciphertext.startsWith(LEGACY_PREFIX)) && ciphertext.length <= MAX_ENCODED_CHARS)
            val payload = Base64.getDecoder().decode(ciphertext.substring(PREFIX.length))
            try {
                require(payload.size in (IV_BYTES + TAG_BYTES + 1)..MAX_PAYLOAD_BYTES)
                val bytes = if (ciphertext.startsWith(PREFIX)) {
                    envelope.openBytes(entryId, payload, aad)
                } else {
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, keyProvider(false), GCMParameterSpec(TAG_BITS, payload, 0, IV_BYTES))
                    cipher.updateAAD(aad)
                    cipher.doFinal(payload, IV_BYTES, payload.size - IV_BYTES)
                }
                try {
                    require(bytes.size in 1..MAX_PLAINTEXT_BYTES)
                    Charsets.UTF_8.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString()
                } finally {
                    bytes.fill(0)
                }
            } finally {
                payload.fill(0)
                aad.fill(0)
            }
        }
    }

    private fun aad(entryId: String, host: String): ByteArray {
        require(entryId.isNotBlank() && host.isNotBlank())
        return ("nexo-credential-vault-v1\u0000$entryId\u0000$host").toByteArray(Charsets.UTF_8)
    }

    private inline fun <T> protected(block: () -> T): T = try {
        block()
    } catch (stopped: java.util.concurrent.CancellationException) {
        throw stopped
    } catch (stopped: InterruptedException) {
        throw stopped
    } catch (_: Exception) {
        throw CredentialVaultUnavailable()
    }

    companion object {
        private const val PREFIX = "nexo:vault:v2:"
        const val LEGACY_PREFIX = "nexo:vault:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8
        private const val MAX_PLAINTEXT_BYTES = 131_072
        private const val MAX_PAYLOAD_BYTES = 512 + MAX_PLAINTEXT_BYTES
        private const val MAX_ENCODED_CHARS = PREFIX.length + ((MAX_PAYLOAD_BYTES + 2) / 3) * 4
    }
}

private val vaultKeyStoreLock = Any()

private fun vaultSecretKey(create: Boolean): SecretKey = synchronized(vaultKeyStoreLock) {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val alias = "nexo_credential_vault_v1"
    (keyStore.getKey(alias, null) as? SecretKey)?.let { return@synchronized it }
    check(create && !keyStore.containsAlias(alias)) { "Credential vault key unavailable" }
    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        generateKey()
    }
}
