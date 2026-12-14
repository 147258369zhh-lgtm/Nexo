package io.github.mangi.nexo.agent.model

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ModelHttpTransportTest {
    @Test fun loopbackClientConnectsOnlyToConfiguredHostAndPortAndDoesNotFollowRedirects() {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            requests.incrementAndGet()
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.createContext("/redirect") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.set("Location", "/v1/models")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = "http://localhost:${server.address.port}"
            val client = ModelHttpTransport.forEndpoint(client(), base)
            assertEquals(204, status(client, "$base/v1/models"))
            assertEquals(302, status(client, "$base/redirect"))
            assertThrows(IOException::class.java) { status(client, base.replace("localhost", "127.0.0.1")) }
            val wrongPort = if (server.address.port == 1) 2 else 1
            assertThrows(IOException::class.java) { status(client, "http://localhost:$wrongPort/v1/models") }
            assertEquals(2, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test fun explicitlyAllowedHttpIsBoundToTheConfiguredOriginAndDoesNotFollowRedirects() {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            requests.incrementAndGet()
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.createContext("/redirect") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.set("Location", "http://localhost:${server.address.port}/v1/models")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = "http://model.example:${server.address.port}/v1"
            val client = ModelHttpTransport.forEndpoint(
                client().newBuilder().dns { host ->
                    if (host == "model.example") {
                        listOf(java.net.InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                    } else {
                        emptyList()
                    }
                }.build(),
                base,
                allowInsecureHttp = true,
            )
            assertEquals(204, status(client, "$base/models"))
            assertEquals(302, status(client, "http://model.example:${server.address.port}/redirect"))
            assertThrows(IOException::class.java) {
                status(client, "http://localhost:${server.address.port}/v1/models")
            }
            val wrongPort = if (server.address.port == 1) 2 else 1
            assertThrows(IOException::class.java) {
                status(client, "http://model.example:$wrongPort/v1/models")
            }
            assertEquals(2, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test fun rejectsMalformedExplicitHttpEndpointComponents() {
        for (url in listOf("http://user:pass@model.example/v1", "http://model.example/v1?key=value", "http://model.example/v1#part")) {
            assertThrows(url, IllegalArgumentException::class.java) {
                ModelHttpTransport.forEndpoint(client(), url, allowInsecureHttp = true)
            }
        }
    }

    @Test fun rejectsRemoteAndAmbiguousCleartextModelEndpoints() {
        for (url in listOf("http://192.168.1.2:11434/v1", "http://model.example/v1", "http://localhost.example/",
            "http://127.0.0.2/", "http://0.0.0.0/", "http://name:pass@localhost/")) {
            assertThrows(url, IllegalArgumentException::class.java) { ModelHttpTransport.forEndpoint(client(), url) }
        }
    }

    @Test fun defaultClientCannotReachCleartextEvenWhenEndpointIsLoopback() {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> requests.incrementAndGet(); exchange.close() }
        server.start()
        try {
            val defaultClient = ModelHttpTransport.httpsOnly(client().newBuilder()).build()
            assertThrows(IOException::class.java) { status(defaultClient, "http://127.0.0.1:${server.address.port}/") }
            assertEquals(0, requests.get())
        } finally {
            server.stop(0)
        }
    }

    private fun client() = OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build()

    private fun status(client: OkHttpClient, url: String) =
        client.newCall(Request.Builder().url(url).build()).execute().use { it.code }
}
