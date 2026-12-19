package io.github.mangi.nexo.agent.device.wirelessadb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAdbShellWithInputTest {

    @Test
    fun shellWithInputEncodesStdinAndCloseStdinWithoutLeakingTokenInCommandLine() {
        val secretToken = "super_secret_256bit_token_never_in_argv_9f8e7d6c"
        val bootstrapJson = """{"token":"$secretToken","socket_name":"nexo_priv_test"}"""
        val stdinBytes = bootstrapJson.toByteArray(StandardCharsets.UTF_8)
        val stdoutReply = "NEXO_PRIV_READY:{\"uid\":2000,\"pid\":9001,\"tier\":\"tier2_wireless_adb\",\"transport\":\"loopback_tcp\",\"tcp_port\":44123}\n"

        // Server responds: OKAY (for OPEN), OKAY (for WRTE ID_STDIN), OKAY (for WRTE ID_CLOSE_STDIN),
        // WRTE (stdout + exit), CLSE.
        val incoming = packet("OKAY", 41, 1) +
            packet("OKAY", 41, 1) +
            packet("OKAY", 41, 1) +
            shellOutputPacket(41, 1, stdoutReply) +
            packet("CLSE", 41, 1)
        val outgoing = ByteArrayOutputStream()

        WirelessAdbWireClient(
            Socket(),
            DataInputStream(ByteArrayInputStream(incoming)),
            outgoing,
        ).use { client ->
            val command = "cat > '/data/local/tmp/nexo_priv_boot_1.json'"
            val result = client.shellWithInput(command, stdinBytes)
            assertTrue(result.ok)
            assertEquals(stdoutReply, result.outputText())
        }

        val sentPackets = parseAdbPackets(outgoing.toByteArray())
        val openPacket = sentPackets.first { it.command == "OPEN" }
        val openService = openPacket.payload.toString(StandardCharsets.UTF_8)
        assertTrue(openService.startsWith("shell,v2,raw:"))
        assertFalse("Secret token MUST NOT appear in ADB command line", openService.contains(secretToken))

        val wrtePackets = sentPackets.filter { it.command == "WRTE" }
        assertEquals(2, wrtePackets.size)

        // First WRTE: shell_v2 ID_STDIN (0) + little-endian length + stdin bytes
        val stdinFrame = wrtePackets[0].payload
        assertEquals(WirelessAdbWireClient.SHELL_V2_ID_STDIN, stdinFrame[0].toInt() and 0xff)
        assertEquals(stdinBytes.size, readIntLe(stdinFrame, 1))
        assertArrayEquals(stdinBytes, stdinFrame.copyOfRange(5, stdinFrame.size))

        // Second WRTE: shell_v2 ID_CLOSE_STDIN (4) + length 0
        val closeFrame = wrtePackets[1].payload
        assertEquals(5, closeFrame.size)
        assertEquals(WirelessAdbWireClient.SHELL_V2_ID_CLOSE_STDIN, closeFrame[0].toInt() and 0xff)
        assertEquals(0, readIntLe(closeFrame, 1))
    }

    @Test
    fun emptyStdinStillSendsCloseStdinAndRevokedAdmitWritesZeroBytes() {
        val incoming = packet("OKAY", 51, 1) +
            packet("OKAY", 51, 1) +
            shellOutputPacket(51, 1, "done") +
            packet("CLSE", 51, 1)
        val outgoing = ByteArrayOutputStream()
        WirelessAdbWireClient(Socket(), DataInputStream(ByteArrayInputStream(incoming)), outgoing).use { client ->
            val result = client.shellWithInput("cat", ByteArray(0))
            assertTrue(result.ok)
            assertEquals("done", result.outputText())
        }
        val wrtePackets = parseAdbPackets(outgoing.toByteArray()).filter { it.command == "WRTE" }
        assertEquals(1, wrtePackets.size)
        assertEquals(WirelessAdbWireClient.SHELL_V2_ID_CLOSE_STDIN, wrtePackets[0].payload[0].toInt() and 0xff)

        val revokedOut = ByteArrayOutputStream()
        WirelessAdbWireClient(Socket(), DataInputStream(ByteArrayInputStream(byteArrayOf())), revokedOut).use { client ->
            val revoked = client.shellWithInput("cat", "hi".toByteArray()) { false }
            assertEquals("WIRELESS_ADB_REVOKED", revoked.errorCode)
            assertEquals(0, revokedOut.size())

            val tooLarge = client.shellWithInput("cat", ByteArray(65 * 1024))
            assertEquals("ADB_STDIN_TOO_LARGE", tooLarge.errorCode)
        }
    }

    private data class ParsedPacket(val command: String, val arg0: Int, val arg1: Int, val payload: ByteArray)

    private fun parseAdbPackets(bytes: ByteArray): List<ParsedPacket> {
        val out = mutableListOf<ParsedPacket>()
        var offset = 0
        while (offset + 24 <= bytes.size) {
            val cmd = String(bytes, offset, 4, StandardCharsets.US_ASCII)
            val arg0 = readIntLe(bytes, offset + 4)
            val arg1 = readIntLe(bytes, offset + 8)
            val len = readIntLe(bytes, offset + 12)
            val payload = bytes.copyOfRange(offset + 24, offset + 24 + len)
            out += ParsedPacket(cmd, arg0, arg1, payload)
            offset += 24 + len
        }
        return out
    }

    private fun shellOutputPacket(remote: Int, local: Int, text: String): ByteArray {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        val body = ByteBuffer.allocate(5 + bytes.size + 6).order(ByteOrder.LITTLE_ENDIAN)
            .put(1.toByte()).putInt(bytes.size).put(bytes)
            .put(3.toByte()).putInt(1).put(0.toByte()).array()
        return packet("WRTE", remote, local, body)
    }

    private fun packet(name: String, remote: Int, local: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        val command = ByteBuffer.wrap(name.encodeToByteArray()).order(ByteOrder.LITTLE_ENDIAN).int
        return ByteBuffer.allocate(24 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(remote).putInt(local).putInt(payload.size)
            .putInt(0).putInt(command.inv()).put(payload).array()
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)
}
