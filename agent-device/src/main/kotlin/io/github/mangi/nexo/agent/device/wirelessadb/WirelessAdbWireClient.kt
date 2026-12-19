package io.github.mangi.nexo.agent.device.wirelessadb

import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

class WirelessAdbWireClient constructor(
    private val socket: Socket,
    private val input: DataInputStream,
    private val output: java.io.OutputStream,
    private val transportSocket: Socket = socket,
) : AutoCloseable {
    private var nextLocalId = 1
    private var lastClosedStream: ADBStream? = null

    val isOpen: Boolean
        get() = socket.isConnected && !socket.isClosed && !transportSocket.isClosed

    @Synchronized
    fun shell(command: String, admit: () -> Boolean = { true }): ShellResult =
        shell(command, admit, RunExecutionScope.current())

    // Connectivity checks must not claim dispatch or acceptance of a user action.
    @Synchronized
    internal fun probe(admit: () -> Boolean): ShellResult =
        shell("echo NEXO_WIRELESS_ADB", admit, null)

    private fun shell(command: String, admit: () -> Boolean, trace: RunExecutionScope?): ShellResult {
        if (command.length > MAX_COMMAND_CHARS) return ShellResult.failed("COMMAND_TOO_LONG")
        if (!admit()) return ShellResult.failed("WIRELESS_ADB_REVOKED")
        return runCatching {
            executeShell(command, trace).also {
                trace?.recordDeviceExecution(DeviceExecutionChannel.WIRELESS_ADB, DeviceExecutionStage.REPLY_RECEIVED)
            }
        }.getOrElse {
            close()
            ShellResult.failed("ADB_TRANSPORT_FAILED", outcomeUnknown = true)
        }
    }

    @Synchronized
    fun shellWithInput(command: String, stdin: ByteArray, admit: () -> Boolean = { true }): ShellResult {
        if (command.length > MAX_COMMAND_CHARS) return ShellResult.failed("COMMAND_TOO_LONG")
        if (stdin.size > MAX_STDIN_BYTES) return ShellResult.failed("ADB_STDIN_TOO_LARGE")
        if (!admit()) return ShellResult.failed("WIRELESS_ADB_REVOKED")
        return runCatching {
            executeShellWithInput(command, stdin).also {
                RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.WIRELESS_ADB, DeviceExecutionStage.REPLY_RECEIVED)
            }
        }.getOrElse {
            close()
            ShellResult.failed("ADB_TRANSPORT_FAILED", outcomeUnknown = true)
        }
    }

    @Synchronized
    fun execOut(command: String, maxBytes: Int, admit: () -> Boolean = { true }): ShellResult {
        if (command.length > MAX_COMMAND_CHARS || maxBytes !in 1..MAX_SCREEN_BYTES) {
            return ShellResult.failed("ADB_RAW_REQUEST_INVALID")
        }
        if (!admit()) return ShellResult.failed("WIRELESS_ADB_REVOKED")
        return runCatching {
            ShellResult(0, executeRaw(command, maxBytes)).also {
                RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.WIRELESS_ADB, DeviceExecutionStage.REPLY_RECEIVED)
            }
        }.getOrElse {
            close()
            ShellResult.failed("ADB_TRANSPORT_FAILED")
        }
    }

    override fun close() {
        // Close the transport first so a concurrent TLS read can unblock.
        runCatching { transportSocket.close() }
        if (socket !== transportSocket) runCatching { socket.close() }
    }

    private fun executeShell(command: String, trace: RunExecutionScope?): ShellResult {
        val stream = openService("shell,v2,raw:$command", trace)
        val decoder = ShellV2Decoder(MAX_OUTPUT_BYTES, MAX_PACKET_BYTES)
        while (true) {
            val packet = readPacket()
            when (packet.command) {
                WRTE -> {
                    requireStreamPacket(packet, stream)
                    decoder.accept(packet.payload)
                    writePacket(OKAY, packet.arg1, packet.arg0, EMPTY_PAYLOAD)
                }
                CLSE -> {
                    requireStreamPacket(packet, stream)
                    acknowledgeClose(stream)
                    return decoder.finish()
                }
                else -> throw IOException("Unexpected ADB stream packet")
            }
        }
    }

    private fun executeShellWithInput(command: String, stdin: ByteArray): ShellResult {
        val stream = openService("shell,v2,raw:$command")
        val decoder = ShellV2Decoder(MAX_OUTPUT_BYTES, MAX_PACKET_BYTES)
        var offset = 0
        while (offset < stdin.size) {
            val len = minOf(MAX_STDIN_CHUNK_BYTES, stdin.size - offset)
            val chunk = stdin.copyOfRange(offset, offset + len)
            val closed = sendStreamWrite(stream, encodeShellV2Frame(SHELL_V2_ID_STDIN, chunk), decoder)
            if (closed) return decoder.finish()
            offset += len
        }
        if (sendStreamWrite(stream, encodeShellV2Frame(SHELL_V2_ID_CLOSE_STDIN, EMPTY_PAYLOAD), decoder)) {
            return decoder.finish()
        }
        return drainShellStream(stream, decoder)
    }

    private fun sendStreamWrite(stream: ADBStream, payload: ByteArray, decoder: ShellV2Decoder): Boolean {
        writePacket(WRTE, stream.localId, stream.remoteId, payload)
        while (true) {
            val packet = readPacket()
            when (packet.command) {
                OKAY -> {
                    requireStreamPacket(packet, stream)
                    return false
                }
                WRTE -> {
                    requireStreamPacket(packet, stream)
                    decoder.accept(packet.payload)
                    writePacket(OKAY, packet.arg1, packet.arg0, EMPTY_PAYLOAD)
                }
                CLSE -> {
                    requireStreamPacket(packet, stream)
                    acknowledgeClose(stream)
                    return true
                }
                else -> throw IOException("Unexpected ADB stream packet")
            }
        }
    }

    private fun drainShellStream(stream: ADBStream, decoder: ShellV2Decoder): ShellResult {
        while (true) {
            val packet = readPacket()
            when (packet.command) {
                WRTE -> {
                    requireStreamPacket(packet, stream)
                    decoder.accept(packet.payload)
                    writePacket(OKAY, packet.arg1, packet.arg0, EMPTY_PAYLOAD)
                }
                CLSE -> {
                    requireStreamPacket(packet, stream)
                    acknowledgeClose(stream)
                    return decoder.finish()
                }
                else -> throw IOException("Unexpected ADB stream packet")
            }
        }
    }

    private fun executeRaw(command: String, maxBytes: Int): ByteArray {
        val stream = openService("exec:$command")
        val response = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        while (true) {
            val packet = readPacket()
            when (packet.command) {
                WRTE -> {
                    requireStreamPacket(packet, stream)
                    if (response.size().toLong() + packet.payload.size > maxBytes) {
                        throw IOException("ADB output limit exceeded")
                    }
                    response.write(packet.payload)
                    writePacket(OKAY, packet.arg1, packet.arg0, EMPTY_PAYLOAD)
                }
                CLSE -> {
                    requireStreamPacket(packet, stream)
                    acknowledgeClose(stream)
                    return response.toByteArray()
                }
                else -> throw IOException("Unexpected ADB stream packet")
            }
        }
    }

    private fun openService(service: String, trace: RunExecutionScope? = RunExecutionScope.current()): ADBStream {
        val localId = nextLocalId++
        val payload = (service + '\u0000').toByteArray(StandardCharsets.UTF_8)
        trace?.recordDeviceExecution(DeviceExecutionChannel.WIRELESS_ADB, DeviceExecutionStage.REQUEST_STARTED)
        writePacket(OPEN, localId, 0, payload)
        val packet = readOpenReply()
        if (packet.command != OKAY || packet.arg1 != localId || packet.arg0 == 0) {
            throw IOException("ADB service rejected")
        }
        trace?.recordDeviceExecution(DeviceExecutionChannel.WIRELESS_ADB, DeviceExecutionStage.REQUEST_ACCEPTED)
        return ADBStream(localId, packet.arg0)
    }

    private fun acknowledgeClose(stream: ADBStream) {
        writePacket(CLSE, stream.localId, stream.remoteId, EMPTY_PAYLOAD)
        lastClosedStream = stream
    }

    private fun readOpenReply(): AdbPacket {
        val closed = lastClosedStream ?: return readPacket()
        // adbd can send another CLSE for the completed stream before acknowledging the next OPEN.
        repeat(MAX_OPEN_REPLY_PACKETS) {
            val packet = readPacket()
            val lateClose = packet.command == CLSE && packet.arg1 == closed.localId &&
                (packet.arg0 == closed.remoteId || packet.arg0 == 0) && packet.payload.isEmpty()
            if (!lateClose) return packet
        }
        throw IOException("Too many duplicate ADB stream close packets")
    }

    private fun requireStreamPacket(packet: AdbPacket, stream: ADBStream) {
        if (packet.arg0 != stream.remoteId || packet.arg1 != stream.localId) {
            throw IOException("ADB stream identifiers do not match")
        }
    }

    private fun writePacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        if (payload.size > MAX_PACKET_BYTES) throw IOException("ADB packet too large")
        writeIntLe(output, command)
        writeIntLe(output, arg0)
        writeIntLe(output, arg1)
        writeIntLe(output, payload.size)
        writeIntLe(output, NO_CHECKSUM)
        writeIntLe(output, command xor -1)
        output.write(payload)
        output.flush()
    }

    private fun readPacket(): AdbPacket {
        val header = ByteArray(ADB_HEADER_BYTES)
        input.readFully(header)
        val command = readIntLe(header, 0)
        val arg0 = readIntLe(header, 4)
        val arg1 = readIntLe(header, 8)
        val length = readIntLe(header, 12)
        val expectedChecksum = readIntLe(header, 16)
        val magic = readIntLe(header, 20)
        if (magic != (command xor -1) || length !in 0..MAX_PACKET_BYTES) {
            throw IOException("Invalid ADB packet header")
        }
        val payload = ByteArray(length)
        input.readFully(payload)
        if (expectedChecksum != 0 && checksum(payload) != expectedChecksum) throw IOException("Invalid ADB packet checksum")
        return AdbPacket(command, arg0, arg1, payload)
    }

    private fun checksum(payload: ByteArray): Int = payload.sumOf { it.toInt() and 0xff }

    private fun writeIntLe(stream: java.io.OutputStream, value: Int) {
        stream.write(value and 0xff)
        stream.write((value ushr 8) and 0xff)
        stream.write((value ushr 16) and 0xff)
        stream.write((value ushr 24) and 0xff)
    }

    private fun readIntLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or
            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
            ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private data class ADBStream(val localId: Int, val remoteId: Int)

    private data class AdbPacket(
        val command: Int,
        val arg0: Int,
        val arg1: Int,
        val payload: ByteArray,
    )

    data class ShellResult(
        val exitCode: Int?,
        val stdout: ByteArray,
        val stderr: ByteArray = EMPTY_PAYLOAD,
        val errorCode: String = "",
        val outcomeUnknown: Boolean = false,
    ) {
        val ok: Boolean get() = exitCode == 0 && errorCode.isBlank()

        fun readFailureCode(): String = errorCode.ifBlank {
            if (ok) "ADB_READ_EMPTY" else "ADB_COMMAND_FAILED"
        }

        fun outputText(): String = stdout.toString(StandardCharsets.UTF_8)

        companion object {
            fun failed(code: String, outcomeUnknown: Boolean = false) = ShellResult(
                exitCode = null,
                stdout = EMPTY_PAYLOAD,
                errorCode = code,
                outcomeUnknown = outcomeUnknown,
            )
        }
    }

    companion object {
        private const val ADB_HEADER_BYTES = 24
        private const val MAX_PACKET_BYTES = 1024 * 1024
        private const val MAX_OUTPUT_BYTES = 256 * 1024
        private const val MAX_SCREEN_BYTES = 12 * 1024 * 1024
        private const val MAX_COMMAND_CHARS = 8192
        private const val MAX_STDIN_BYTES = 64 * 1024
        private const val MAX_STDIN_CHUNK_BYTES = 32 * 1024
        internal const val SHELL_V2_ID_STDIN = 0
        internal const val SHELL_V2_ID_CLOSE_STDIN = 4
        private const val MAX_OPEN_REPLY_PACKETS = 8

        internal fun encodeShellV2Frame(frameId: Int, payload: ByteArray): ByteArray {
            val length = payload.size
            val frame = ByteArray(5 + length)
            frame[0] = (frameId and 0xff).toByte()
            frame[1] = (length and 0xff).toByte()
            frame[2] = ((length ushr 8) and 0xff).toByte()
            frame[3] = ((length ushr 16) and 0xff).toByte()
            frame[4] = ((length ushr 24) and 0xff).toByte()
            System.arraycopy(payload, 0, frame, 5, length)
            return frame
        }
        private const val SOCKET_TIMEOUT_MS = 12_000
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val NO_CHECKSUM = 0
        private val EMPTY_PAYLOAD = ByteArray(0)

        private val CNXN = adbCommand("CNXN")
        private val STLS = adbCommand("STLS")
        private val OPEN = adbCommand("OPEN")
        private val OKAY = adbCommand("OKAY")
        private val WRTE = adbCommand("WRTE")
        private val CLSE = adbCommand("CLSE")

        fun connect(
            port: Int,
            identity: WirelessAdbIdentity,
            rawSocket: Socket,
        ): WirelessAdbWireClient {
            require(port in 1..65535)
            try {
                rawSocket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), CONNECT_TIMEOUT_MS)
                rawSocket.soTimeout = SOCKET_TIMEOUT_MS
                val plainInput = DataInputStream(rawSocket.getInputStream())
                val plainOutput = rawSocket.getOutputStream()
                val features = "host::features=shell_v2\u0000"
                    .toByteArray(StandardCharsets.UTF_8)
                val handshake = TemporaryTransport(plainInput, plainOutput)
                handshake.writePacket(CNXN, ADB_VERSION, MAX_PACKET_BYTES, features)
                val request = handshake.readPacket()
                if (request.command != STLS) throw IOException("ADB TLS upgrade unavailable")
                handshake.writePacket(STLS, request.arg0, 0, EMPTY_PAYLOAD)

                val tlsSocket = tlsSocket(rawSocket, identity)
                tlsSocket.enabledProtocols = arrayOf("TLSv1.3")
                tlsSocket.soTimeout = SOCKET_TIMEOUT_MS
                tlsSocket.startHandshake()
                val client = WirelessAdbWireClient(
                    tlsSocket,
                    DataInputStream(tlsSocket.inputStream),
                    tlsSocket.outputStream,
                    rawSocket,
                )
                // The initial CNXN is retained across STLS; adbd replies after TLS authorization.
                val accepted = client.readPacket()
                if (accepted.command != CNXN || accepted.arg1 <= 0 || !advertisesShellV2(accepted.payload)) {
                    client.close()
                    throw IOException("ADB TLS connection negotiation failed")
                }
                return client
            } catch (failure: Exception) {
                runCatching { rawSocket.close() }
                throw failure
            }
        }

        private fun tlsSocket(
            rawSocket: Socket,
            identity: WirelessAdbIdentity,
        ): SSLSocket {
            val keyManager = object : X509KeyManager {
                private val chain = arrayOf(identity.certificate)
                override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: Socket?) = WIRELESS_ADB_KEYSTORE_ALIAS
                override fun chooseServerAlias(keyType: String?, issuers: Array<out java.security.Principal>?, socket: Socket?) = null
                override fun getCertificateChain(alias: String?) = if (alias == WIRELESS_ADB_KEYSTORE_ALIAS) chain else null
                override fun getPrivateKey(alias: String?) = if (alias == WIRELESS_ADB_KEYSTORE_ALIAS) identity.privateKey else null
                override fun getClientAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = arrayOf(WIRELESS_ADB_KEYSTORE_ALIAS)
                override fun getServerAliases(keyType: String?, issuers: Array<out java.security.Principal>?) = null
            }
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                // adbd generates its own TLS key. The endpoint is located by fresh local discovery
                // using the device GUID obtained during authenticated pairing.
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    if (chain.isNullOrEmpty()) {
                        throw java.security.cert.CertificateException("ADB server certificate is missing")
                    }
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val context = SSLContext.getInstance("TLS", org.conscrypt.Conscrypt.newProvider())
            context.init(arrayOf<KeyManager>(keyManager), arrayOf(trustManager), SecureRandom())
            return (context.socketFactory.createSocket(
                rawSocket,
                rawSocket.inetAddress.hostAddress,
                rawSocket.port,
                true,
            ) as SSLSocket).apply { useClientMode = true }
        }

        private fun adbCommand(value: String): Int =
            (value[0].code and 0xff) or
                ((value[1].code and 0xff) shl 8) or
                ((value[2].code and 0xff) shl 16) or
                ((value[3].code and 0xff) shl 24)

        private const val ADB_VERSION = 0x01000001

        private fun advertisesShellV2(payload: ByteArray): Boolean {
            val banner = payload.toString(StandardCharsets.UTF_8).trimEnd('\u0000')
            val features = banner.split(';')
                .firstOrNull { it.startsWith("features=") }
                ?.removePrefix("features=")
                ?.split(',')
                .orEmpty()
            return "shell_v2" in features
        }

        private class TemporaryTransport(
            private val input: DataInputStream,
            private val output: java.io.OutputStream,
        ) {
            fun writePacket(command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
                output.writeIntLe(command)
                output.writeIntLe(arg0)
                output.writeIntLe(arg1)
                output.writeIntLe(payload.size)
                output.writeIntLe(NO_CHECKSUM)
                output.writeIntLe(command xor -1)
                output.write(payload)
                output.flush()
            }

            fun readPacket(): TemporaryPacket {
                val header = ByteArray(ADB_HEADER_BYTES)
                input.readFully(header)
                val command = readIntLe(header, 0)
                val arg0 = readIntLe(header, 4)
                val arg1 = readIntLe(header, 8)
                val length = readIntLe(header, 12)
                val checksum = readIntLe(header, 16)
                val magic = readIntLe(header, 20)
                if (magic != (command xor -1) || length !in 0..MAX_PACKET_BYTES) {
                    throw IOException("Invalid ADB handshake packet")
                }
                val payload = ByteArray(length)
                input.readFully(payload)
                if (checksum != 0 && payload.sumOf { it.toInt() and 0xff } != checksum) {
                    throw IOException("Invalid ADB handshake checksum")
                }
                return TemporaryPacket(command, arg0, arg1)
            }

            private fun java.io.OutputStream.writeIntLe(value: Int) {
                write(value and 0xff)
                write((value ushr 8) and 0xff)
                write((value ushr 16) and 0xff)
                write((value ushr 24) and 0xff)
            }

            private fun readIntLe(bytes: ByteArray, offset: Int) =
                (bytes[offset].toInt() and 0xff) or
                    ((bytes[offset + 1].toInt() and 0xff) shl 8) or
                    ((bytes[offset + 2].toInt() and 0xff) shl 16) or
                    ((bytes[offset + 3].toInt() and 0xff) shl 24)
        }

        private data class TemporaryPacket(val command: Int, val arg0: Int, val arg1: Int)
    }
}
