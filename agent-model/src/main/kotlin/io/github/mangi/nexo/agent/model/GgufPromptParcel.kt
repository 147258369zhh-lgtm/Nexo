package io.github.mangi.nexo.agent.model

import android.os.SharedMemory
import android.system.OsConstants
import java.nio.ByteBuffer

/** Long chat histories can exceed Binder's shared transaction buffer. */
object GgufPromptParcel {
    fun encode(roles: Array<ByteArray>, contents: Array<ByteArray>): SharedMemory {
        require(roles.size == contents.size)
        val bytes = Int.SIZE_BYTES + roles.size * 8L +
            roles.sumOf { it.size.toLong() } + contents.sumOf { it.size.toLong() }
        val memory = SharedMemory.create("gguf-turns", Math.toIntExact(bytes))
        try {
            val buffer = memory.mapReadWrite()
            try {
                write(buffer, roles, contents)
            } finally {
                SharedMemory.unmap(buffer)
            }
            check(memory.setProtect(OsConstants.PROT_READ))
            return memory
        } catch (failure: Throwable) {
            memory.close()
            throw failure
        }
    }

    internal fun write(buffer: ByteBuffer, roles: Array<ByteArray>, contents: Array<ByteArray>) {
        buffer.putInt(roles.size)
        for (i in roles.indices) {
            buffer.putInt(roles[i].size).put(roles[i])
            buffer.putInt(contents[i].size).put(contents[i])
        }
    }

    fun decode(buffer: ByteBuffer): Pair<Array<ByteArray>, Array<ByteArray>> {
        val count = buffer.int
        require(count in 0..buffer.remaining() / 8)
        fun readField(): ByteArray {
            val size = buffer.int
            require(size in 0..buffer.remaining())
            return ByteArray(size).also { buffer.get(it) }
        }
        val roles = ArrayList<ByteArray>(count)
        val contents = ArrayList<ByteArray>(count)
        repeat(count) {
            roles.add(readField())
            contents.add(readField())
        }
        require(!buffer.hasRemaining())
        return roles.toTypedArray() to contents.toTypedArray()
    }
}
