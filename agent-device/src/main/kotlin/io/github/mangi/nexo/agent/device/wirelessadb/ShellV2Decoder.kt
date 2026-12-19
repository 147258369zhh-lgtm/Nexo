package io.github.mangi.nexo.agent.device.wirelessadb

import java.io.ByteArrayOutputStream
import java.io.IOException

internal class ShellV2Decoder(
    private val maxOutputBytes: Int,
    private val maxFrameBytes: Int,
) {
    private val header = ByteArray(HEADER_BYTES)
    private val stdout = ByteArrayOutputStream()
    private val stderr = ByteArrayOutputStream()
    private var headerBytes = 0
    private var frameId = 0
    private var frameBytesRemaining = 0
    private var exitCode: Int? = null

    init {
        require(maxOutputBytes > 0)
        require(maxFrameBytes > 0)
    }

    @Throws(IOException::class)
    fun accept(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            if (exitCode != null) throw IOException("Shell v2 data received after exit")

            if (headerBytes < HEADER_BYTES) {
                val count = minOf(HEADER_BYTES - headerBytes, bytes.size - offset)
                System.arraycopy(bytes, offset, header, headerBytes, count)
                headerBytes += count
                offset += count
                if (headerBytes < HEADER_BYTES) continue
                beginFrame()
                if (frameBytesRemaining == 0) finishFrame()
                continue
            }

            val count = minOf(frameBytesRemaining, bytes.size - offset)
            when (frameId) {
                STDOUT -> stdout.writeBounded(bytes, offset, count, maxOutputBytes)
                STDERR -> stderr.writeBounded(bytes, offset, count, maxOutputBytes)
                EXIT -> exitCode = bytes[offset].toInt() and 0xff
            }
            offset += count
            frameBytesRemaining -= count
            if (frameBytesRemaining == 0) finishFrame()
        }
    }

    @Throws(IOException::class)
    fun finish(): WirelessAdbWireClient.ShellResult {
        if (headerBytes != 0 || frameBytesRemaining != 0) {
            throw IOException("Incomplete Shell v2 frame")
        }
        val exit = exitCode ?: throw IOException("ADB exit status is missing")
        return WirelessAdbWireClient.ShellResult(exit, stdout.toByteArray(), stderr.toByteArray())
    }

    private fun beginFrame() {
        frameId = header[0].toInt() and 0xff
        val frameLength = (header[1].toLong() and 0xff) or
            ((header[2].toLong() and 0xff) shl 8) or
            ((header[3].toLong() and 0xff) shl 16) or
            ((header[4].toLong() and 0xff) shl 24)
        if (frameLength > maxFrameBytes) throw IOException("Shell v2 frame is too large")
        if (frameId != STDOUT && frameId != STDERR && frameId != EXIT) {
            throw IOException("Unknown Shell v2 frame type")
        }
        if (frameId == EXIT && (frameLength != 1L || exitCode != null)) {
            throw IOException("Invalid Shell v2 exit frame")
        }
        frameBytesRemaining = frameLength.toInt()
    }

    private fun finishFrame() {
        if (frameId == EXIT) exitCode = exitCode ?: 0
        headerBytes = 0
        frameId = 0
    }

    private fun ByteArrayOutputStream.writeBounded(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        limit: Int,
    ) {
        val available = limit - size()
        if (available > 0) write(bytes, offset, minOf(length, available))
    }

    private companion object {
        const val HEADER_BYTES = 5
        const val STDOUT = 1
        const val STDERR = 2
        const val EXIT = 3
    }
}
