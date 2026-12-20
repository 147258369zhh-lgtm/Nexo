package io.github.mangi.nexo.agent.network

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoopbackWakeProxyTest {
    @Test
    fun reconnectsOnSamePortAndReleasesEachTarget() = runBlocking {
        val host = InetAddress.getByName("127.0.0.1")
        val wakes = AtomicInteger()
        val target = AtomicInteger()
        val released = CountDownLatch(2)
        val bridge = LoopbackWakeProxy(this) {
            wakes.incrementAndGet()
            LoopbackWakeProxy.Target(target.get(), AutoCloseable { released.countDown() })
        }
        try {
            withContext(Dispatchers.IO) {
                repeat(2) { sequence ->
                    ServerSocket(0, 1, host).use { daemon ->
                        target.set(daemon.localPort)
                        daemon.soTimeout = 4_000
                        Socket(host, bridge.port).use { client ->
                            client.soTimeout = 4_000
                            client.getOutputStream().write(65 + sequence)
                            daemon.accept().use { peer ->
                                peer.soTimeout = 4_000
                                assertEquals(65 + sequence, peer.getInputStream().read())
                                peer.getOutputStream().write(97 + sequence)
                                assertEquals(97 + sequence, client.getInputStream().read())
                            }
                        }
                    }
                }
                assertTrue(released.await(4, TimeUnit.SECONDS))
            }
        } finally {
            bridge.close()
        }
        assertTrue(runCatching { Socket(host, bridge.port).close() }.exceptionOrNull() is java.io.IOException)
        assertEquals(2, wakes.get())
    }
}
