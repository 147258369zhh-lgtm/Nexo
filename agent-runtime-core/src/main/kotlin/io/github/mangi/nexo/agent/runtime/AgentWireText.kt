package io.github.mangi.nexo.agent.runtime

import android.os.Binder
import android.os.Message
import android.os.Messenger
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 大文本通过已取消目录链接的只读文件传输；Binder 只携带描述符与长度。 */
object AgentWireText {
    private const val INLINE_CHARS = 16_384
    private const val FD_SUFFIX = "_nexo_text_fd"
    private const val SIZE_SUFFIX = "_nexo_text_bytes"
    private const val CLEANUP_PATH_SUFFIX = "_nexo_text_cleanup_path"
    // 单次物化的内存保护，超过时拒绝交付，不截断已落盘的历史。
    private const val MAX_TRANSFER_BYTES = 64L * 1024 * 1024
    // Windows host tests cannot unlink an open FD. Never put a deletion path on the wire:
    // only the process that created a transfer can resolve this unguessable cleanup token.
    private val localCleanupFiles = ConcurrentHashMap<String, File>()

    fun put(bundle: Bundle, key: String, text: String, directory: File?) {
        if (directory == null || text.length <= INLINE_CHARS) {
            bundle.putString(key, text)
            return
        }
        require(text.length <= MAX_TRANSFER_BYTES) { "历史传输超过单次内存预算，原始记录仍保留" }
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_TRANSFER_BYTES) { "历史传输超过单次内存预算，原始记录仍保留" }
        val file = File.createTempFile("nexo-context-", ".json", directory)
        try {
            file.outputStream().use { it.write(bytes) }
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            bundle.putParcelable(key + FD_SUFFIX, descriptor)
            bundle.putLong(key + SIZE_SUFFIX, bytes.size.toLong())
        } finally {
            // Android/Linux keeps the descriptor valid after unlinking.
            if (!file.delete()) {
                val token = UUID.randomUUID().toString()
                localCleanupFiles[token] = file
                bundle.putString(key + CLEANUP_PATH_SUFFIX, token)
            }
        }
    }

    fun hasDescriptor(bundle: Bundle, key: String): Boolean = bundle.containsKey(key + FD_SUFFIX)

    /** Never flatten a live file descriptor just to estimate the size of a transport envelope.
     * Reserve more than the flat Binder object and its parcelable class name together.
     */
    internal fun measureEnvelopeBytes(bundle: Bundle, key: String): Int {
        if (!hasDescriptor(bundle, key)) return AgentRuntimeWire.measureBundleBytes(bundle)
        val envelope = Bundle(bundle)
        envelope.putByteArray(key + FD_SUFFIX, ByteArray(256))
        return AgentRuntimeWire.measureBundleBytes(envelope)
    }

    fun read(bundle: Bundle, key: String): String? {
        val descriptor = bundle.getParcelable(key + FD_SUFFIX, ParcelFileDescriptor::class.java)
            ?: return bundle.getString(key)
        val size = bundle.getLong(key + SIZE_SUFFIX, -1)
        val cleanupPath = bundle.getString(key + CLEANUP_PATH_SUFFIX)
        bundle.remove(key + FD_SUFFIX)
        bundle.remove(key + SIZE_SUFFIX)
        bundle.remove(key + CLEANUP_PATH_SUFFIX)
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                require(size in 0..MAX_TRANSFER_BYTES && descriptor.statSize == size) {
                    "Invalid history transfer descriptor"
                }
                val bytes = ByteArray(size.toInt())
                var offset = 0
                while (offset < bytes.size) {
                    val read = input.read(bytes, offset, bytes.size - offset)
                    check(read > 0) { "Incomplete history transfer" }
                    offset += read
                }
                check(input.read() == -1) { "History transfer size mismatch" }
                bytes.toString(Charsets.UTF_8)
            }
        } finally {
            cleanupTransferFile(cleanupPath)
        }
    }

    /** 同进程 Messenger 不经过 Parcel；必须显式复制接收端的描述符所有权。 */
    fun send(target: Messenger?, message: Message, beforeSend: () -> Unit = {}) {
        val original = message.data
        var localCopy: Bundle? = null
        try {
            if (target == null) return
            beforeSend()
            if (target.binder is Binder) {
                val copy = Bundle(original)
                localCopy = copy
                original.keySet().filter { it.endsWith(FD_SUFFIX) }.forEach { key ->
                    copy.putParcelable(key, original.getParcelable(key, ParcelFileDescriptor::class.java)!!.dup())
                }
                message.data = copy
            }
            target.send(message)
            localCopy = null
        } finally {
            localCopy?.let(::close)
            close(original)
        }
    }

    fun close(bundle: Bundle) {
        val keys = runCatching { bundle.keySet().toList() }.getOrDefault(emptyList())
        keys.filter { it.endsWith(FD_SUFFIX) }.forEach { key ->
            // A malformed parcel must not turn rejection/cleanup into an app crash or
            // prevent a later, valid descriptor from being closed.
            runCatching { bundle.getParcelable(key, ParcelFileDescriptor::class.java)?.close() }
            runCatching { bundle.remove(key) }
            runCatching { bundle.remove(key.removeSuffix(FD_SUFFIX) + SIZE_SUFFIX) }
            val cleanupKey = key.removeSuffix(FD_SUFFIX) + CLEANUP_PATH_SUFFIX
            val token = runCatching { bundle.getString(cleanupKey) }.getOrNull()
            runCatching { bundle.remove(cleanupKey) }
            cleanupTransferFile(token)
        }
    }

    private fun cleanupTransferFile(token: String?) {
        if (token.isNullOrBlank()) return
        localCleanupFiles.computeIfPresent(token) { _, file ->
            // The sender can close its copy while a same-process receiver still owns an FD.
            // Keep the registered file for that receiver to retry after closing its copy.
            if (runCatching { !file.exists() || file.delete() }.getOrDefault(false)) null else file
        }
    }

    private const val TRUNCATED_SUFFIX = "...(truncated)..."

    fun boundedText(value: String, maxChars: Int): String =
        if (value.length <= maxChars) value else {
            val available = (maxChars - TRUNCATED_SUFFIX.length).coerceAtLeast(2)
            val headChars = available * 3 / 5
            val tailChars = available - headChars
            value.take(headChars) + TRUNCATED_SUFFIX + value.takeLast(tailChars)
        }
}