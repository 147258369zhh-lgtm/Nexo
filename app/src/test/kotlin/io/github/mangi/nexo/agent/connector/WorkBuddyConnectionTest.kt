package io.github.mangi.nexo.agent.connector

import android.app.Application
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WorkBuddyConnectionTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val old = "a".repeat(43)
    private val replacement = "b".repeat(43)

    private fun connection(origin: String, http: OkHttpClient) = WorkBuddyConnection(origin,
        A2ASecretStore(app) { SecretKeySpec(ByteArray(32) { 7 }, "AES") }, http)

    private fun http(reply: (Request) -> JSONObject) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(reply(request).toString().toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun beginReply() = JSONObject().put("request_id", "i".repeat(43))
        .put("authorization_url", "https://www.workbuddy.cn/openapi/v2/authorize?state=fixture")

    @Test fun differentPortCannotCollectTheAttemptOrReadTheSavedSession() = runBlocking {
        val count = AtomicInteger()
        val http = http { request ->
            count.incrementAndGet()
            when (request.url.encodedPath) {
                "/v1/begin" -> beginReply()
                "/v1/collect" -> JSONObject().put("status", "ready").put("session", old)
                "/v1/tasks" -> JSONObject().put("tasks", org.json.JSONArray())
                else -> error("Unexpected path")
            }
        }
        val first = connection("https://relay.example", http)
        val other = connection("https://relay.example:8443", http)
        val attempt = first.begin()
        assertTrue(runCatching { other.finish(attempt) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(1, count.get())
        first.finish(attempt)
        assertTrue(connection("https://relay.example:443/", http).hasConnection())
        assertFalse(other.hasConnection())
        assertTrue(runCatching { other.tasks() }.isFailure)
        assertEquals(3, count.get())
    }

    @Test fun lateDisconnectKeepsTheNewSessionUsable() = runBlocking {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        val collects = AtomicInteger()
        val tokens = java.util.concurrent.CopyOnWriteArrayList<String>()
        val http = http { request -> when (request.url.encodedPath) {
            "/v1/begin" -> beginReply()
            "/v1/collect" -> JSONObject().put("status", "ready").put("session", if (collects.incrementAndGet() == 1) old else replacement)
            "/v1/tasks" -> { tokens += requireNotNull(request.header("Authorization")); JSONObject().put("tasks", org.json.JSONArray()) }
            "/v1/disconnect" -> {
                check(request.header("Authorization") == "Bearer $old")
                received.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                JSONObject().put("ok", true)
            }
            else -> error("Unexpected path")
        } }
        val first = connection("https://relay.example", http)
        val second = connection("https://relay.example", http)
        first.finish(first.begin())
        val disconnect = async(Dispatchers.IO) { first.disconnect() }
        try {
            assertTrue(received.await(5, TimeUnit.SECONDS))
            second.finish(second.begin())
        } finally { release.countDown() }
        disconnect.await()
        assertTrue(second.hasConnection())
        second.tasks()
        assertEquals(listOf(old, replacement, replacement).map { "Bearer $it" }, tokens.toList())
    }
}
