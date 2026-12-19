package io.github.mangi.nexo.agent.mcp

import java.net.BindException
import java.net.URI
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class McpOAuthLoopbackTest {
    @Test fun refusesWrongHostAndPathBeforeAcceptingTheCurrentAttempt() {
        McpOAuthLoopback().use { checkRequests(it) }
    }

    @Test fun resumesOnOriginalPortAndPathAfterClose() {
        val saved = McpOAuthLoopback().use { it.redirectUri }
        McpOAuthLoopback.resume(saved).use { listener ->
            assertEquals(saved, listener.redirectUri)
            checkRequests(listener)
        }
    }

    @Test fun resumeCannotTakeOverLiveListener() {
        McpOAuthLoopback().use { original ->
            assertThrows(BindException::class.java) {
                McpOAuthLoopback.resume(original.redirectUri).close()
            }
            checkRequests(original)
        }
    }

    @Test fun rejectsNonCanonicalRedirects() {
        val token = "ABCDEFGHIJKLMNOPQRST-w"
        val path = "/oauth/mcp/$token"
        val root = "http://127.0.0.1:49152"
        val invalidAuthorities = listOf(
            "https://127.0.0.1:49152", "HTTP://127.0.0.1:49152", "http://localhost:49152",
            "http://127.0.0.2:49152", "http://127.1:49152", "http://[::1]:49152",
            "http://user@127.0.0.1:49152", "http://127.0.0.1", "http://127.0.0.1:0",
            "http://127.0.0.1:049152", "http://127.0.0.1:65536", "http://127.0.0.1:+49152",
        )
        val invalidPaths = listOf(
            "", "$path/", "$path?", "$path#", "$path?state=x", "$path#fragment",
            "/oauth/./mcp/$token", "/oauth/mcp/", path.dropLast(1), path + "A",
            path.replace("A", "%41"), path.replace("A", "+"), path.replace("A", "/"),
            path.replace("A", "="), path + "\n",
        )
        for (uri in invalidAuthorities.map { it + path } + invalidPaths.map { root + it }) {
            assertThrows(uri, IllegalArgumentException::class.java) { McpOAuthLoopback.resume(uri).close() }
        }
    }

    private fun checkRequests(listener: McpOAuthLoopback) = runBlocking {
        val url = URI(listener.redirectUri)
        assertEquals("127.0.0.1", url.host)
        var submitted = emptyList<String>()
        val job = launch(Dispatchers.IO) {
            listener.await { uri ->
                submitted = submitted + uri
                uri.endsWith("state=right")
            }
        }
        try {
            fun request(host: String, path: String): String = Socket(url.host, url.port).use { socket ->
                socket.soTimeout = 4_000
                socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
                socket.getInputStream().bufferedReader().readText()
            }
            assertTrue(request("example.org", "${url.path}?state=right").startsWith("HTTP/1.1 400"))
            assertTrue(request(url.authority, "/other?state=right").startsWith("HTTP/1.1 400"))
            assertTrue(request(url.authority, "${url.path}?state=wrong").startsWith("HTTP/1.1 400"))
            assertTrue(request(url.authority, "${url.path}?state=right").startsWith("HTTP/1.1 200"))
            job.join()
            assertEquals(listOf("${listener.redirectUri}?state=wrong", "${listener.redirectUri}?state=right"), submitted)
        } finally { listener.close() }
    }
}
