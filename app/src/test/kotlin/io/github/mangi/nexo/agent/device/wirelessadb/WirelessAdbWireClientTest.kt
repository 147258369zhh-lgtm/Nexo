package io.github.mangi.nexo.agent.device.wirelessadb

import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WirelessAdbWireClientTest {
    @Test
    fun sessionPublishesOnlyAfterExpectedShellReplyAndNotifiesWhenClosed() {
        var changes = 0
        val session = WirelessAdbSession { changes++ }
        client(shellReply(41, 1, "unexpected")).use { transport ->
            assertEquals(WirelessAdbRuntime.ConnectionResult.ConnectionFailed, session.verifyAndPublish(transport))
            assertEquals(null, session.client)
            assertEquals(0, changes)
        }
        client(shellReply(41, 1, "NEXO_WIRELESS_ADB\n")).use { transport ->
            assertEquals(WirelessAdbRuntime.ConnectionResult.Connected, session.verifyAndPublish(transport))
            assertEquals(transport, session.client)
            assertEquals(1, changes)
            session.closeConnection()
            assertEquals(null, session.client)
            assertEquals(2, changes)
            session.closeConnection()
            assertEquals(2, changes)
        }
    }

    @Test
    fun successfulProbeCannotPublishIntoSessionRevokedDuringDispatch() {
        val session = WirelessAdbSession { error("Unpublished connections must not report a change") }
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                session.revoke()
                super.write(bytes, offset, length)
            }
        }
        WirelessAdbWireClient(Socket(),
            DataInputStream(ByteArrayInputStream(shellReply(41, 1, "NEXO_WIRELESS_ADB"))), output).use { transport ->
            assertEquals(WirelessAdbRuntime.ConnectionResult.Revoked, session.verifyAndPublish(transport))
            assertEquals(null, session.client)
        }
    }

    @Test
    fun manualCheckReplacesAStaleConnectionWithoutRecordingProbeAsDeviceAction() {
        val trace = DeviceExecutionTrace()
        var changes = 0
        val session = WirelessAdbSession { changes++ }
        val staleSocket = object : Socket() {
            override fun isConnected() = true
        }
        client(byteArrayOf(), staleSocket).use { stale ->
            // The local socket still looks connected, but the peer will not answer a probe.
            assertTrue(session.publish(stale))
            assertTrue(stale.isOpen)
            client(shellReply(41, 1, "NEXO_WIRELESS_ADB\n") + shellReply(42, 2, "done")).use { replacement ->
                val connection = RuntimeInvocationScope.withDeviceExecutionTrace(trace) {
                    session.ensureConnection(verifyExisting = true) {
                        assertTrue(staleSocket.isClosed)
                        assertEquals(null, session.client)
                        session.verifyAndPublish(replacement)
                    }
                }
                assertEquals(WirelessAdbRuntime.ConnectionResult.Connected, connection)
                assertEquals(replacement, session.client)
                assertEquals(3, changes)
                assertTrue(trace.snapshot().isEmpty())

                RuntimeInvocationScope.withDeviceExecutionTrace(trace) {
                    assertEquals("done", replacement.shell("fixture").outputText())
                }
                assertEquals(listOf(
                    DeviceExecutionStage.REQUEST_STARTED, DeviceExecutionStage.REQUEST_ACCEPTED, DeviceExecutionStage.REPLY_RECEIVED,
                ), trace.snapshot().map { it.stage })
            }
        }
    }

    @Test
    fun revocationDuringExistingProbePreventsReconnect() {
        val session = WirelessAdbSession()
        val socket = object : Socket() {
            override fun isConnected() = true
        }
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                session.revoke()
                super.write(bytes, offset, length)
            }
        }
        WirelessAdbWireClient(socket,
            DataInputStream(ByteArrayInputStream(shellReply(41, 1, "NEXO_WIRELESS_ADB"))), output).use { transport ->
            assertTrue(session.publish(transport))
            val result = session.ensureConnection(verifyExisting = true) { error("Revoked session must not reconnect") }
            assertEquals(WirelessAdbRuntime.ConnectionResult.Revoked, result)
            assertEquals(null, session.client)
        }
    }

    @Test
    fun auditSeparatesRejectedUnconfirmedAndCompletedAdbRequests() {
        fun stages(replies: ByteArray, admit: () -> Boolean = { true }): List<DeviceExecutionStage> {
            val trace = DeviceExecutionTrace()
            client(replies).use { transport ->
                RuntimeInvocationScope.withDeviceExecutionTrace(trace) { transport.shell("fixture", admit) }
            }
            assertTrue(trace.snapshot().all { it.channel == DeviceExecutionChannel.WIRELESS_ADB })
            return trace.snapshot().map { it.stage }
        }
        val accepted = packet("OKAY", 41, 1)
        assertEquals(emptyList<DeviceExecutionStage>(), stages(accepted) { false })
        assertEquals(listOf(DeviceExecutionStage.REQUEST_STARTED), stages(byteArrayOf()))
        assertEquals(listOf(DeviceExecutionStage.REQUEST_STARTED, DeviceExecutionStage.REQUEST_ACCEPTED), stages(accepted))
        assertEquals(listOf(
            DeviceExecutionStage.REQUEST_STARTED, DeviceExecutionStage.REQUEST_ACCEPTED, DeviceExecutionStage.REPLY_RECEIVED,
        ), stages(shellReply(41, 1, "done")))
    }

    @Test
    fun duplicateCloseFromPreviousStreamDoesNotRejectNextService() {
        val replies = shellReply(41, 1, "first") +
            packet("CLSE", 41, 1) +
            shellReply(42, 2, "second")

        client(replies).use { transport ->
            assertEquals("first", transport.shell("echo first").outputText())
            val next = transport.shell("echo second")
            assertTrue(next.ok)
            assertEquals("second", next.outputText())
        }
    }

    @Test
    fun closeForTheServiceBeingOpenedStillRejectsIt() {
        val replies = shellReply(41, 1, "first") +
            packet("CLSE", 41, 1) +
            packet("CLSE", 0, 2)

        client(replies).use { transport ->
            assertTrue(transport.shell("echo first").ok)
            assertEquals("ADB_TRANSPORT_FAILED", transport.shell("echo second").errorCode)
        }
    }

    @Test
    fun rawReadDistinguishesEmptyStreamFromTransportFailure() {
        val emptyReply = packet("OKAY", 41, 1) + packet("CLSE", 41, 1)
        client(emptyReply).use { transport ->
            val result = transport.execOut("fixture", 64)
            assertTrue(result.ok)
            assertEquals("ADB_READ_EMPTY", result.readFailureCode())
        }
        client(byteArrayOf()).use { transport ->
            assertEquals("ADB_TRANSPORT_FAILED", transport.execOut("fixture", 64).readFailureCode())
        }
    }

    @Test
    fun revokedSessionRejectsQueuedCommandsAndLateConnections() {
        val session = WirelessAdbSession()
        val written = ByteArrayOutputStream()
        WirelessAdbWireClient(Socket(), DataInputStream(ByteArrayInputStream(byteArrayOf())), written).use { transport ->
            session.revoke()
            assertFalse(session.publish(transport))
            assertFalse(session.trackTransport { error("Revoked session must reject the transport") })
            val result = transport.shell("fixture") { !session.isRevoked }
            assertEquals("WIRELESS_ADB_REVOKED", result.errorCode)
            assertFalse(result.outcomeUnknown)
            val trace = DeviceExecutionTrace()
            val raw = RuntimeInvocationScope.withDeviceExecutionTrace(trace) {
                transport.execOut("screencap -p", 64) { !session.isRevoked }
            }
            assertEquals("WIRELESS_ADB_REVOKED", raw.errorCode)
            assertTrue(trace.snapshot().isEmpty())
            assertEquals(0, written.size())
        }
    }

    @Test
    fun revocationClosesTransportWhileCommandWaitsForReply() {
        val session = WirelessAdbSession()
        val executor = Executors.newSingleThreadExecutor()
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                Socket(server.inetAddress, server.localPort).use { socket ->
                    server.accept().use { peer ->
                        peer.soTimeout = 3_000
                        assertTrue(session.trackTransport { socket.close() })
                        val client = WirelessAdbWireClient(socket, DataInputStream(socket.getInputStream()), socket.getOutputStream())
                        assertTrue(session.publish(client))
                        val result = executor.submit<WirelessAdbWireClient.ShellResult> {
                            client.shell("fixture") { !session.isRevoked }
                        }
                        val request = ByteArray(24 + "shell,v2,raw:fixture\u0000".length)
                        DataInputStream(peer.getInputStream()).readFully(request)
                        session.revoke()
                        assertTrue(session.isRevoked)
                        assertEquals(null, session.client)
                        assertTrue(result.get(3, TimeUnit.SECONDS).outcomeUnknown)
                    }
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun client(replies: ByteArray, socket: Socket = Socket()) = WirelessAdbWireClient(
        socket,
        DataInputStream(ByteArrayInputStream(replies)),
        ByteArrayOutputStream(),
    )

    private fun shellReply(remote: Int, local: Int, reply: String): ByteArray {
        val text = reply.encodeToByteArray()
        val shellOutput = ByteBuffer.allocate(5 + text.size + 6).littleEndian()
            .put(1.toByte()).putInt(text.size).put(text)
            .put(3.toByte()).putInt(1).put(0.toByte()).array()
        return packet("OKAY", remote, local) +
            packet("WRTE", remote, local, shellOutput) +
            packet("CLSE", remote, local)
    }

    private fun packet(name: String, remote: Int, local: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        val command = ByteBuffer.wrap(name.encodeToByteArray()).littleEndian().int
        return ByteBuffer.allocate(24 + payload.size).littleEndian()
            .putInt(command).putInt(remote).putInt(local).putInt(payload.size)
            .putInt(0).putInt(command.inv()).put(payload).array()
    }

    private fun ByteBuffer.littleEndian(): ByteBuffer = order(ByteOrder.LITTLE_ENDIAN)
}
