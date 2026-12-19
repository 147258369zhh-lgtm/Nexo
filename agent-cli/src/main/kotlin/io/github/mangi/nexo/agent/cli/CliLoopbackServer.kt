package io.github.mangi.nexo.agent.cli

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One request per IPv4 loopback connection. Each start owns its listener, clients and jobs. */
class CliLoopbackServer(
    private val dispatch: suspend (CliHttpRequestReader.Request) -> OpenAiProxyReply,
) : AutoCloseable {
    private class Session(val listener: ServerSocket) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val clients = mutableSetOf<Socket>()
        val url = "http://127.0.0.1:${listener.localPort}"
    }

    private val lock = Any()
    private var current: Session? = null

    val port: Int get() = synchronized(lock) { current?.listener?.localPort ?: -1 }
    val baseUrl: String? get() = synchronized(lock) { current?.url }
    val isRunning: Boolean get() = synchronized(lock) { current?.listener?.isClosed == false }
    internal val activeClientCount: Int get() = synchronized(lock) { current?.clients?.size ?: 0 }

    fun start(): String = synchronized(lock) {
        current?.let { return it.url }
        val session = Session(ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")))
        current = session
        try {
            session.scope.launch { accept(session) }
            session.url
        } catch (failure: Throwable) {
            stop(session)
            throw failure
        }
    }

    override fun close() {
        val session = synchronized(lock) { current } ?: return
        stop(session)
    }

    private fun stop(session: Session) {
        val clients = synchronized(lock) {
            if (current !== session) return
            current = null
            session.clients.toList().also { session.clients.clear() }
        }
        try {
            session.scope.cancel()
        } finally {
            // Closing the descriptors also wakes blocking accept, header reads and slow writes.
            closeSocket(session.listener)
            clients.forEach(::closeSocket)
        }
    }

    private suspend fun accept(session: Session) {
        try {
            while (true) {
                val client = session.listener.accept()
                val admitted = synchronized(lock) { current === session && session.clients.add(client) }
                if (!admitted) {
                    closeSocket(client)
                    return
                }
                session.scope.launch { serve(session, client) }.invokeOnCompletion {
                    // Completion also runs if stop cancels the job before its body starts.
                    synchronized(lock) { session.clients.remove(client) }
                    closeSocket(client)
                }
            }
        } catch (failure: IOException) {
            if (!session.listener.isClosed) logFailure(failure)
        } finally {
            stop(session)
        }
    }

    private suspend fun serve(session: Session, client: Socket) {
        try {
            client.soTimeout = 15_000
            val request = CliHttpRequestReader.read(client.getInputStream().buffered())
            if (synchronized(lock) { current !== session }) return
            currentCoroutineContext().ensureActive()
            val reply = when {
                request == null -> CliProtocol.error(400, "BAD_REQUEST", "Malformed HTTP request")
                else -> try {
                    dispatch(request)
                } catch (timeout: TimeoutCancellationException) {
                    // A backend may have a shorter deadline. Preserve cancellation of the connection itself.
                    currentCoroutineContext().ensureActive()
                    CliProtocol.error(504, "COMMAND_TIMEOUT", "CLI request timed out")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    logFailure(failure)
                    CliProtocol.error(500, "BRIDGE_FAILED", "CLI request failed")
                }
            }
            currentCoroutineContext().ensureActive()
            CliProtocol.write(client.getOutputStream(), reply)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            if (!client.isClosed && failure !is SocketTimeoutException) logFailure(failure)
        }
    }

    private fun closeSocket(socket: java.io.Closeable) {
        try {
            socket.close()
        } catch (failure: IOException) {
            logFailure(failure)
        }
    }

    private fun logFailure(failure: Exception) {
        java.util.logging.Logger.getLogger(CliLoopbackServer::class.java.name)
            .warning("CLI connection failed: ${failure.javaClass.simpleName}")
    }
}
