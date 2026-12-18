package io.github.mangi.nexo.agent.gateway

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Gateway credentials stay separate from outbound provider keys and are excluded from backups. */
class NexoGatewayAccess(
    private val file: File,
    private val encrypt: (aad: String, plaintext: String) -> String,
    private val decrypt: (aad: String, ciphertext: String) -> String,
) {
    fun token(rotate: Boolean = false): String = synchronized(lock) {
        if (file.isFile && !rotate) {
            val encrypted = file.readText(Charsets.UTF_8)
            return@synchronized decrypt(AAD_ID, encrypted)
        }
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        val next = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        bytes.fill(0)
        val encrypted = encrypt(AAD_ID, next).toByteArray(Charsets.UTF_8)
        val parent = requireNotNull(file.parentFile)
        parent.mkdirs()
        val temp = File.createTempFile("gateway-", ".new", parent)
        try {
            temp.outputStream().use { output -> output.write(encrypted); output.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            check(file.readBytes().contentEquals(encrypted))
        } finally {
            encrypted.fill(0)
            temp.delete()
        }
        next
    }

    companion object {
        const val TOKEN_FILENAME = "nexo-gateway-access.v1"

        fun authorized(expected: String, supplied: String): Boolean {
            if (expected.isBlank() || supplied.isBlank() || supplied.length > 256) return false
            val left = expected.toByteArray(Charsets.UTF_8)
            val right = supplied.toByteArray(Charsets.UTF_8)
            return try { MessageDigest.isEqual(left, right) } finally { left.fill(0); right.fill(0) }
        }

        private const val AAD_ID = "nexo_inbound_model_gateway_v1"
        private const val TOKEN_BYTES = 32
        private val random = SecureRandom()
        private val lock = Any()
    }
}
