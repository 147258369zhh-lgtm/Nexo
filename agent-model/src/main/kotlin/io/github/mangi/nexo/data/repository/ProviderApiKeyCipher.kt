package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.core.TinkEnvelope

import android.content.Context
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

/** A versioned, provider-bound value that can be committed atomically with its Room row. */
class ProviderApiKeyCipher(
    private val keyProvider: (create: Boolean) -> SecretKey,
) {
    constructor(context: Context) : this(::providerApiKeySecretKey) {
        // Do not retain an Activity context or open a second secret store outside Room.
        context.applicationContext
    }

    private val envelope = TinkEnvelope("provider-api-key", keyProvider)

    fun encrypt(providerId: String, plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        return protectedOperation {
            val aad = aad(providerId)
            require(plaintext.length <= MAX_PLAINTEXT_BYTES)
            val bytes = plaintext.toByteArray(Charsets.UTF_8)
            try {
                require(bytes.size <= MAX_PLAINTEXT_BYTES)
                PREFIX + Base64.getEncoder().encodeToString(envelope.sealBytes(providerId, bytes, aad))
            } finally {
                bytes.fill(0)
                aad.fill(0)
            }
        }
    }

    fun decrypt(providerId: String, ciphertext: String): String {
        if (ciphertext.isEmpty()) return ""
        return protectedOperation {
            val aad = aad(providerId)
            require((ciphertext.startsWith(PREFIX) || ciphertext.startsWith(LEGACY_PREFIX)) && ciphertext.length <= MAX_ENCODED_CHARS)
            val payload = Base64.getDecoder().decode(ciphertext.substring(PREFIX.length))
            try {
                require(payload.size in (IV_BYTES + TAG_BYTES + 1)..MAX_PAYLOAD_BYTES)
                val bytes = if (ciphertext.startsWith(PREFIX)) {
                    envelope.openBytes(providerId, payload, aad)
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
                        .decode(ByteBuffer.wrap(bytes)).toString()
                } finally {
                    bytes.fill(0)
                }
            } finally {
                payload.fill(0)
                aad.fill(0)
            }
        }
    }

    private fun aad(providerId: String): ByteArray {
        require(providerId.isNotBlank() && providerId.length <= 1_024 && providerId.none(Char::isISOControl))
        return ("nexo-provider-api-key-v1\u0000" + providerId).toByteArray(Charsets.UTF_8)
    }

    private inline fun <T> protectedOperation(block: () -> T): T = try {
        block()
    } catch (cancelled: java.util.concurrent.CancellationException) {
        throw cancelled
    } catch (interrupted: InterruptedException) {
        throw interrupted
    } catch (_: Exception) {
        // Never retain an upstream crypto/provider exception: it may contain supplied secrets.
        throw ProviderApiKeyUnavailable()
    }

    companion object {
        internal const val PREFIX = "nexo:provider-api-key:v2:"
        const val LEGACY_PREFIX = "nexo:provider-api-key:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8
        private const val MAX_PLAINTEXT_BYTES = 65_536
        private const val MAX_PAYLOAD_BYTES = 512 + MAX_PLAINTEXT_BYTES
        private const val MAX_ENCODED_CHARS = PREFIX.length + ((MAX_PAYLOAD_BYTES + 2) / 3) * 4
    }
}

class ProviderApiKeyUnavailable : IllegalStateException("Provider API 密钥不可用，请重新配置或从加密备份恢复") {
    val code: String = "PROVIDER_API_KEY_UNAVAILABLE"
}

private val providerApiKeyStoreLock = Any()

private fun providerApiKeySecretKey(create: Boolean): SecretKey = synchronized(providerApiKeyStoreLock) {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val alias = "nexo_provider_api_key_v1"
    (keyStore.getKey(alias, null) as? SecretKey)?.let { return@synchronized it }
    check(create && !keyStore.containsAlias(alias)) { "Provider credential key unavailable" }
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
