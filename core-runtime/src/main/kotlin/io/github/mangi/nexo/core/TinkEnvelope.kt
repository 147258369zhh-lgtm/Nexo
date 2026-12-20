package io.github.mangi.nexo.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import com.google.crypto.tink.Aead
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.AesGcmParameters
import com.google.crypto.tink.aead.KmsEnvelopeAead
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/** Each record gets a fresh Tink DEK. Only its authenticated, hardware-wrapped form is persistent. */
class TinkEnvelope(
    private val domain: String,
    private val key: (Boolean) -> SecretKey = { create -> androidKey("nexo.tink.$domain", create) },
) {
    fun seal(alias: String, value: String, binding: ByteArray = EMPTY): String =
        PREFIX + Base64.getEncoder().encodeToString(sealBytes(alias, value.encodeToByteArray(), binding))

    fun open(alias: String, encoded: String, binding: ByteArray = EMPTY): String {
        require(encoded.startsWith(PREFIX))
        return openBytes(alias, Base64.getDecoder().decode(encoded.removePrefix(PREFIX)), binding)
            .decodeToString(throwOnInvalidSequence = true)
    }

    fun sealBytes(alias: String, value: ByteArray, binding: ByteArray = EMPTY): ByteArray {
        val aead = envelope(true)
        val aad = associatedData(alias, binding)
        val encoded = aead.encrypt(value, aad)
        val verified = aead.decrypt(encoded, aad)
        try {
            check(verified.contentEquals(value)) { "密钥库写入校验失败" }
        } finally {
            verified.fill(0)
        }
        return encoded
    }

    fun openBytes(alias: String, encoded: ByteArray, binding: ByteArray = EMPTY): ByteArray =
        envelope(false).decrypt(encoded, associatedData(alias, binding))

    fun sealRecord(alias: String, plaintext: ByteArray, binding: ByteArray = EMPTY): ByteArray =
        RECORD_VERSION + sealBytes(alias, plaintext, binding)

    fun openRecord(alias: String, encoded: ByteArray, binding: ByteArray = EMPTY): ByteArray {
        require(isRecord(encoded))
        return openBytes(alias, encoded.copyOfRange(RECORD_VERSION.size, encoded.size), binding)
    }

    private fun associatedData(alias: String, binding: ByteArray): ByteArray {
        require(domain.isNotBlank() && alias.isNotBlank())
        val scope = domain.encodeToByteArray()
        val slot = alias.encodeToByteArray()
        return ByteBuffer.allocate(8 + scope.size + slot.size + binding.size)
            .putInt(scope.size).put(scope).putInt(slot.size).put(slot).put(binding).array()
    }

    private fun envelope(create: Boolean): Aead {
        val wrappingKey = key(create)
        if (wrappingKey.format == null) {
            val info = SecretKeyFactory.getInstance("AES", PROVIDER).getKeySpec(wrappingKey, KeyInfo::class.java) as KeyInfo
            check(info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX) { "硬件密钥库暂不可用" }
        }
        return KmsEnvelopeAead.create(parameters, WrappingAead(wrappingKey))
    }

    private class WrappingAead(private val key: SecretKey) : Aead {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            check(cipher.iv.size == IV_SIZE)
            cipher.updateAAD(WRAP_DOMAIN)
            if (associatedData != null && associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
            return cipher.iv + cipher.doFinal(plaintext)
        }

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray {
            require(ciphertext.size >= IV_SIZE + 16)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ciphertext, 0, IV_SIZE))
            cipher.updateAAD(WRAP_DOMAIN)
            if (associatedData != null && associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
            return cipher.doFinal(ciphertext, IV_SIZE, ciphertext.size - IV_SIZE)
        }
    }

    companion object {
        const val PREFIX = "nexo:tink:1:"
        private val RECORD_VERSION = PREFIX.encodeToByteArray()
        fun isRecord(encoded: ByteArray): Boolean =
            encoded.size >= RECORD_VERSION.size && RECORD_VERSION.indices.all { encoded[it] == RECORD_VERSION[it] }

        /** Invoke only after authenticating the old slot. The caller must publish atomically. */
        fun migrateIfPossible(replace: () -> Unit) {
            try {
                replace()
            } catch (failure: Exception) {
                if (failure is java.util.concurrent.CancellationException || failure is InterruptedException) throw failure
                java.util.logging.Logger.getLogger("Nexo.Vault").warning("密钥库升级未完成，保留原记录并等待重试")
            }
        }

        private const val PROVIDER = "AndroidKeyStore"
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private val EMPTY = ByteArray(0)
        private val WRAP_DOMAIN = "nexo-tink-dek-v1".encodeToByteArray()
        private val parameters by lazy {
            AeadConfig.register()
            AesGcmParameters.builder().setKeySizeBytes(32).setIvSizeBytes(12).setTagSizeBytes(16)
                .setVariant(AesGcmParameters.Variant.NO_PREFIX).build()
        }

        @Synchronized
        fun androidKey(alias: String, create: Boolean): SecretKey {
            val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
            (store.getKey(alias, null) as? SecretKey)?.let { return it }
            check(create && !store.containsAlias(alias)) { "密钥不可用，原数据已保留" }
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build())
                generateKey()
            }
        }

        fun legacyGcm(payload: ByteArray, key: SecretKey, aad: ByteArray? = null): String {
            require(payload.size >= IV_SIZE + 16)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, payload, 0, IV_SIZE))
            if (aad != null) cipher.updateAAD(aad)
            return cipher.doFinal(payload, IV_SIZE, payload.size - IV_SIZE).decodeToString(throwOnInvalidSequence = true)
        }
    }
}
