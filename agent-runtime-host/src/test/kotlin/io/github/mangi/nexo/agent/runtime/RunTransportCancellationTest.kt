package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentHttpClient
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class RunTransportCancellationTest {
    @Test fun parentStopCancelsStreamingChildAndReleasesExclusiveResource() = runBlocking {
        val parent = testRunController()
        val child = testRunController(parent)
        val sibling = testRunController()
        val lock = ReentrantLock()
        val client = AgentHttpClient.cloudClient.newBuilder().build()
        assertSame(AgentHttpClient.client.connectionPool, client.connectionPool)
        assertSame(AgentHttpClient.client.dispatcher, client.dispatcher)
        val streaming = java.util.concurrent.CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val request = Request.Builder().url("http://127.0.0.1:${server.localPort}/").build()
            val call = client.newCall(request)
            parent.bindChild(child).use {
                val worker = async(Dispatchers.IO) {
                    RuntimeInvocationScope.withControllerSuspend(child) {
                        lock.lockInterruptibly()
                        try {
                            call.execute().use { response ->
                                assertEquals(65, response.body!!.byteStream().read())
                                streaming.countDown()
                                response.body!!.string()
                                fail("Expected cancellation during body read")
                            }
                        } catch (failure: IOException) {
                            assertTrue(failure.toString(), call.isCanceled())
                        } finally {
                            lock.unlock()
                        }
                    }
                }
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) Unit
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nA".toByteArray())
                        assertTrue(streaming.await(5, TimeUnit.SECONDS))
                        assertTrue(lock.isLocked)
                        parent.cancel()
                        withTimeout(2_000) { worker.await() }
                        assertTrue(child.isUserCancelled)
                        assertTrue(call.isCanceled())
                        assertFalse(lock.isLocked)
                        assertFalse(sibling.isUserCancelled)
                        assertEquals(-1, input.read())
                    }
                } finally {
                    parent.cancel()
                    call.cancel()
                }
            }
        }
        Unit
    }
}
