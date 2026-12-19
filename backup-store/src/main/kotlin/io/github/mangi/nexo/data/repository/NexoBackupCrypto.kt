package io.github.mangi.nexo.data.repository

import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal val NEXO_ENCRYPTED_MAGIC: ByteArray = "NEXOBAK1".toByteArray(Charsets.US_ASCII)
private val RETIRED_ENCRYPTED_MAGIC: ByteArray = byteArrayOf(0x45, 0x54, 0x41, 0x42, 0x41, 0x4b, 0x31, 0x00)

fun isRetiredBackupContainer(prefix: ByteArray): Boolean =
    prefix.size >= RETIRED_ENCRYPTED_MAGIC.size &&
        RETIRED_ENCRYPTED_MAGIC.indices.all { prefix[it] == RETIRED_ENCRYPTED_MAGIC[it] }

/**
 * Streaming AES-256-GCM container using PBKDF2-HMAC-SHA256 (180,000 iterations) and 1 MiB frames.
 * Each frame is independently authenticated with a monotonic nonce and finalized by an EOF marker.
 */
class NexoBackupEncryptedOutputStream(
    output: OutputStream,
    password: String,
) : FilterOutputStream(output) {
    private val random = SecureRandom()
    private val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
    private val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also(random::nextBytes)
    private val key: ByteArray
    private var frame = 0
    private var finished = false
    private val pending = ByteArray(FRAME_BYTES)
    private var pendingBytes = 0

    init {
        val header = ByteBuffer.allocate(MAGIC.size + 4 + 4 + 1 + salt.size + noncePrefix.size)
            .order(ByteOrder.BIG_ENDIAN)
        header.put(MAGIC)
        header.putInt(VERSION)
        header.putInt(ITERATIONS)
        header.put(salt.size.toByte())
        header.put(salt)
        header.put(noncePrefix)
        out.write(header.array())
        key = deriveBackupKey(password, salt, ITERATIONS)
    }

    override fun write(value: Int) {
        check(!finished) { "Encrypted backup stream is finished" }
        pending[pendingBytes++] = value.toByte()
        if (pendingBytes == pending.size) flushFrame()
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        check(!finished) { "Encrypted backup stream is finished" }
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
        var consumed = 0
        while (consumed < length) {
            val count = minOf(pending.size - pendingBytes, length - consumed)
            buffer.copyInto(pending, pendingBytes, offset + consumed, offset + consumed + count)
            pendingBytes += count
            consumed += count
            if (pendingBytes == pending.size) flushFrame()
        }
    }

    private fun flushFrame() {
        if (pendingBytes == 0) return
        writeFrame(pending.copyOf(pendingBytes), final = false)
        pending.fill(0, 0, pendingBytes)
        pendingBytes = 0
    }

    override fun flush() {
        if (!finished) flushFrame()
        out.flush()
    }

    fun finish() {
        if (finished) return
        flushFrame()
        writeFrame(ByteArray(0), final = true)
        out.writeBackupInt(END_MARKER)
        out.flush()
        key.fill(0)
        finished = true
    }

    override fun close() {
        finish()
        // Deliberately do not close the caller-owned output stream.
    }

    private fun writeFrame(plain: ByteArray, final: Boolean) {
        val iv = frameIv(frame++)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, 0, KEY_BYTES, "AES"), GCMParameterSpec(TAG_BITS, iv))
        val framed = ByteArray(plain.size + 1).also {
            it[0] = if (final) 1 else 0
            plain.copyInto(it, destinationOffset = 1)
        }
        try {
            val encrypted = cipher.doFinal(framed)
            out.writeBackupInt(encrypted.size)
            out.write(encrypted)
        } finally {
            framed.fill(0)
            plain.fill(0)
        }
    }

    private fun frameIv(frame: Int): ByteArray = ByteBuffer.allocate(IV_BYTES)
        .order(ByteOrder.BIG_ENDIAN)
        .put(noncePrefix)
        .putInt(frame)
        .array()

    private companion object {
        val MAGIC = NEXO_ENCRYPTED_MAGIC
        const val VERSION = 2
        const val ITERATIONS = 180_000
        const val SALT_BYTES = 16
        const val NONCE_PREFIX_BYTES = 8
        const val IV_BYTES = 12
        const val KEY_BYTES = 32
        const val TAG_BITS = 128
        const val FRAME_BYTES = 1024 * 1024
        const val END_MARKER = -1
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

class NexoBackupEncryptedInputStream private constructor(
    input: InputStream,
    password: String,
    expectedMagic: ByteArray,
) : InputStream() {
    constructor(input: InputStream, password: String) : this(input, password, NEXO_ENCRYPTED_MAGIC)

    private val source = input
    private val key: ByteArray
    private val noncePrefix: ByteArray
    private var frame = 0
    private var current = ByteArray(0)
    private var currentOffset = 0
    private var finalFrameSeen = false
    private var ended = false

    init {
        val magic = source.readBackupExact(expectedMagic.size)
        if (!magic.contentEquals(expectedMagic)) throw NexoBackupException("加密备份文件头无效")
        val version = source.readBackupInt()
        val iterations: Int
        val salt: ByteArray
        when (version) {
            LEGACY_VERSION -> {
                source.readBackupUnsignedShort()
                salt = source.readBackupExact(LEGACY_SALT_BYTES)
                if (source.readBackupUnsignedByte() != LEGACY_SALT_BYTES) {
                    throw NexoBackupException("加密备份盐值无效")
                }
                iterations = LEGACY_ITERATIONS
            }
            VERSION -> {
                iterations = source.readBackupInt()
                if (iterations !in 1_000..1_000_000) throw NexoBackupException("加密备份参数无效")
                val saltLength = source.readBackupUnsignedByte()
                if (saltLength !in 8..64) throw NexoBackupException("加密备份盐值无效")
                salt = source.readBackupExact(saltLength)
            }
            else -> throw NexoBackupException("不支持的加密备份版本")
        }
        noncePrefix = source.readBackupExact(NONCE_PREFIX_BYTES)
        key = deriveBackupKey(password, salt, iterations)
    }

    override fun read(): Int {
        val buffer = ByteArray(1)
        return if (read(buffer, 0, 1) > 0) buffer[0].toInt() and 0xff else -1
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (currentOffset >= current.size) {
            if (ended) return -1
            loadFrame()
            if (ended) return -1
        }
        val count = minOf(length, current.size - currentOffset)
        current.copyInto(buffer, offset, currentOffset, currentOffset + count)
        currentOffset += count
        return count
    }

    private fun loadFrame() {
        val encryptedSize = try {
            source.readBackupInt()
        } catch (failure: IOException) {
            throw NexoBackupException("加密备份不完整", failure)
        }
        if (encryptedSize == END_MARKER) {
            if (!finalFrameSeen) throw NexoBackupException("加密备份缺少结束帧")
            if (source.read() != -1) throw NexoBackupException("加密备份结束标记后存在额外数据")
            ended = true
            return
        }
        if (finalFrameSeen) throw NexoBackupException("加密备份结束帧后存在额外数据")
        if (encryptedSize <= TAG_BITS / 8 || encryptedSize > FRAME_BYTES + TAG_BITS / 8 + 1) {
            throw NexoBackupException("加密备份帧长度无效")
        }
        val encrypted = source.readBackupExact(encryptedSize)
        val iv = ByteBuffer.allocate(IV_BYTES).order(ByteOrder.BIG_ENDIAN).put(noncePrefix).putInt(frame++).array()
        val final = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, 0, KEY_BYTES, "AES"), GCMParameterSpec(TAG_BITS, iv))
            val plain = cipher.doFinal(encrypted)
            val isFinal = plain.firstOrNull() == 1.toByte()
            if (isFinal && plain.size != 1) throw NexoBackupException("加密备份结束帧无效")
            current.fill(0)
            current = if (plain.isEmpty()) ByteArray(0) else plain.copyOfRange(1, plain.size)
            plain.fill(0)
            currentOffset = 0
            isFinal
        } catch (failure: Throwable) {
            throw NexoBackupException("备份密码错误或文件已损坏", failure)
        }
        finalFrameSeen = final
    }

    override fun close() {
        key.fill(0)
        current.fill(0)
        source.close()
    }

    companion object {
        private val MAGIC = NEXO_ENCRYPTED_MAGIC
        private const val LEGACY_VERSION = 1
        private const val VERSION = 2
        private const val LEGACY_ITERATIONS = 180_000
        private const val LEGACY_SALT_BYTES = 16
        private const val NONCE_PREFIX_BYTES = 8
        private const val IV_BYTES = 12
        private const val KEY_BYTES = 32
        private const val TAG_BITS = 128
        private const val FRAME_BYTES = 1024 * 1024
        private const val END_MARKER = -1
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        internal fun retired(input: InputStream, password: String): NexoBackupEncryptedInputStream =
            NexoBackupEncryptedInputStream(input, password, RETIRED_ENCRYPTED_MAGIC)

        fun hasMagic(prefix: ByteArray): Boolean = prefix.size >= MAGIC.size &&
            MAGIC.indices.all { prefix[it] == MAGIC[it] }
    }
}

internal fun deriveBackupKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
    val spec = PBEKeySpec(password.toCharArray(), salt, iterations, 256)
    return try {
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    } finally {
        spec.clearPassword()
    }
}

private fun InputStream.readBackupExact(size: Int): ByteArray {
    if (size < 0 || size > 16 * 1024 * 1024) throw NexoBackupException("加密备份长度无效")
    val output = ByteArray(size)
    var offset = 0
    while (offset < size) {
        val count = read(output, offset, size - offset)
        if (count <= 0) throw NexoBackupException("加密备份不完整")
        offset += count
    }
    return output
}

private fun InputStream.readBackupInt(): Int = ByteBuffer.wrap(readBackupExact(4)).order(ByteOrder.BIG_ENDIAN).int
private fun InputStream.readBackupUnsignedShort(): Int = ByteBuffer.wrap(readBackupExact(2)).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xffff
private fun InputStream.readBackupUnsignedByte(): Int = readBackupExact(1)[0].toInt() and 0xff
private fun OutputStream.writeBackupInt(value: Int) = write(
    ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(value).array(),
)
