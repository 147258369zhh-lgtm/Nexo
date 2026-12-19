package io.github.mangi.nexo.application.backup

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mangi.nexo.data.repository.NexoBackupException
import io.github.mangi.nexo.data.repository.NexoBackupFileTree
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps staged portable credentials in Android Keystore AES-256-GCM (`nexo_restore_staging_v1`)
 * before writing `secrets.enc` to disk, ensuring plaintext credentials never touch disk during
 * switch-phone restore staging or startup re-encryption.
 */
class RestoreSecretsKeystoreWrapper(
    private val keyProvider: (create: Boolean) -> SecretKey = ::defaultKey,
) {
    fun wrapToFile(plaintext: ByteArray, destination: File) {
        require(plaintext.size <= MAX_STAGED_SECRETS_BYTES) { "迁移凭据条目超过大小限制" }
        destination.parentFile?.mkdirs()
        val temporary = File(destination.parentFile, ".${destination.name}.${System.nanoTime()}.tmp")
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider(true))
            val iv = cipher.iv
            require(iv.size == IV_BYTES) { "Invalid GCM IV length" }
            cipher.updateAAD(AAD)
            val encrypted = cipher.doFinal(plaintext)
            val packed = ByteArray(MAGIC.size + 2 + iv.size + encrypted.size)
            try {
                MAGIC.copyInto(packed, destinationOffset = 0)
                packed[MAGIC.size] = FORMAT_VERSION.toByte()
                packed[MAGIC.size + 1] = iv.size.toByte()
                iv.copyInto(packed, destinationOffset = MAGIC.size + 2)
                encrypted.copyInto(packed, destinationOffset = MAGIC.size + 2 + iv.size)
                temporary.outputStream().use { out ->
                    out.write(packed)
                    out.fd.sync()
                }
                NexoBackupFileTree.moveReplacing(temporary, destination)
            } finally {
                packed.fill(0)
            }
        } catch (failure: Exception) {
            if (failure is NexoBackupException) throw failure
            throw NexoBackupException("无法使用本机密钥加密暂存凭据", failure)
        } finally {
            temporary.delete()
        }
    }

    fun unwrapFromFile(source: File): ByteArray {
        if (!source.isFile) throw NexoBackupException("暂存凭据文件不存在")
        if (source.length() > MAX_STAGED_SECRETS_BYTES + 1024L) {
            throw NexoBackupException("迁移凭据条目超过大小限制")
        }
        val packed = source.readBytes()
        return try {
            val headerSize = MAGIC.size + 2
            if (packed.size <= headerSize + IV_BYTES + TAG_BYTES) {
                throw NexoBackupException("暂存凭据密文格式无效")
            }
            if (!MAGIC.indices.all { packed[it] == MAGIC[it] }) {
                throw NexoBackupException("暂存凭据文件头无效")
            }
            val version = packed[MAGIC.size].toInt() and 0xFF
            if (version != FORMAT_VERSION) {
                throw NexoBackupException("不支持的暂存凭据密文版本：$version")
            }
            val ivLength = packed[MAGIC.size + 1].toInt() and 0xFF
            if (ivLength != IV_BYTES || packed.size <= headerSize + ivLength + TAG_BYTES) {
                throw NexoBackupException("暂存凭据初始向量无效")
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                keyProvider(false),
                GCMParameterSpec(TAG_BITS, packed, headerSize, ivLength),
            )
            cipher.updateAAD(AAD)
            cipher.doFinal(packed, headerSize + ivLength, packed.size - headerSize - ivLength)
        } catch (failure: Exception) {
            if (failure is NexoBackupException) throw failure
            throw NexoBackupException("暂存凭据解密失败，请重新导入备份", failure)
        } finally {
            packed.fill(0)
        }
    }

    companion object {
        const val KEY_ALIAS: String = "nexo_restore_staging_v1"
        const val MAX_STAGED_SECRETS_BYTES: Int = 6 * 1024 * 1024
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FORMAT_VERSION = 1
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8
        private val MAGIC = "NXSEC1".toByteArray(Charsets.US_ASCII)
        private val AAD = "nexo-restore-staging-v1".toByteArray(Charsets.UTF_8)
        private val keyLock = Any()

        fun default(): RestoreSecretsKeystoreWrapper = RestoreSecretsKeystoreWrapper(::defaultKey)

        private fun defaultKey(create: Boolean): SecretKey = synchronized(keyLock) {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
            check(create) { "Restore staging key unavailable" }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
                init(
                    KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                        .setKeySize(256)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true)
                        .build(),
                )
                generateKey()
            }
        }
    }
}
