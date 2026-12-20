package io.github.mangi.nexo.agent.network

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Keeps the local proxy address stable across daemon restarts. The target is always local
 * and is selected by the owner, never by bytes supplied by a client. */
internal class LoopbackWakeProxy(
    private val scope: CoroutineScope,
    private val wake: suspend () -> Target?,
) : Closeable {
    class Target(val port: Int, val lease: AutoCloseable)

    private val loopback = InetAddress.getByName("127.0.0.1")
    private val server = ServerSocket(0, 32, loopback)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(24)
    val port = server.localPort

    init {
        scope.launch(Dispatchers.IO) {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (failure: IOException) {
                    if (server.isClosed) break
                    throw failure
                }
                if (!slots.tryAcquire()) {
                    client.close()
                    continue
                }
                sockets += client
                launch(Dispatchers.IO) {
                    try {
                        if (!server.isClosed) relay(client)
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        io.github.mangi.nexo.core.AndroidAgentLogger.warn("Proxy wake failed: ${failure.javaClass.simpleName}")
                    }
                }.invokeOnCompletion {
                    release(client)
                    slots.release()
                }
            }
        }.invokeOnCompletion { close() }
    }

    private suspend fun relay(client: Socket) {
        val target = wake() ?: return
        target.lease.use {
            val peer = Socket()
            sockets += peer
            try {
                if (server.isClosed || target.port !in 1..65535) return
                peer.connect(InetSocketAddress(loopback, target.port), 3_000)
                coroutineScope {
                    launch(Dispatchers.IO) { copy(client, peer) }
                    try {
                        copy(peer, client)
                    } finally {
                        release(client)
                        release(peer)
                    }
                }
            } catch (_: IOException) {
                // The caller observes a closed tunnel. Never resolve a MagicDNS host locally.
                release(client)
            } finally {
                release(peer)
            }
        }
    }

    private fun copy(from: Socket, to: Socket) {
        try {
            from.getInputStream().copyTo(to.getOutputStream())
            to.shutdownOutput()
        } catch (_: IOException) {
            release(from)
            release(to)
        }
    }

    private fun release(socket: Socket) {
        if (sockets.remove(socket)) {
            try {
                socket.close()
            } catch (failure: IOException) {
                io.github.mangi.nexo.core.AndroidAgentLogger.warn("Proxy close failed: ${failure.javaClass.simpleName}")
            }
        }
    }

    override fun close() {
        try {
            server.close()
        } finally {
            sockets.forEach(::release)
        }
    }
}
