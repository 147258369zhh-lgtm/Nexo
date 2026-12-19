package io.github.mangi.nexo.agent.connector

import android.content.Context
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

class WorkBuddyConnection(
    context: Context,
    origin: String,
    private val secrets: A2ASecretStore = A2ASecretStore(context.applicationContext),
    private val client: OkHttpClient = cloudDriveHttpClient,
) {
    private val base = origin.toHttpUrl().also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.encodedPath == "/" &&
            it.query == null && it.fragment == null)
    }
    private val alias = "workbuddy.${digest(base.toString()).take(24)}"
    private val random = SecureRandom()
    class Authorization internal constructor(val page: String, internal val id: String, internal val verifier: String, internal val origin: String) {
        override fun toString() = "WorkBuddyAuthorization(redacted)"
    }
    data class Task(val id: String, val status: String, val name: String)

    suspend fun begin(): Authorization {
        val verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val result = request("begin", JSONObject().put("proof", digest(verifier)))
        val page = result.getString("authorization_url").toHttpUrl()
        require(page.isHttps && page.host == "www.workbuddy.cn" && page.port == 443 && page.encodedPath == "/openapi/v2/authorize" &&
            page.username.isEmpty() && page.password.isEmpty() && page.fragment == null)
        return Authorization(page.toString(), token(result.getString("request_id")), verifier, base.toString())
    }

    suspend fun finish(attempt: Authorization): List<Task> = withTimeout(295_000) {
        require(attempt.origin == base.toString()) { "WORKBUDDY_ORIGIN_CHANGED" }
        val payload = JSONObject().put("request_id", attempt.id).put("verifier", attempt.verifier)
        var session: String? = null
        while (session == null) {
            val result = request("collect", payload)
            when (result.getString("status")) {
                "ready" -> session = token(result.getString("session"))
                "pending", "exchanging" -> delay(2_500L)
                else -> error("WORKBUDDY_AUTH_FAILED")
            }
        }
        val grant = checkNotNull(session)
        val tasks = readTasks(grant)
        withContext(Dispatchers.IO) { synchronized(sessionLock) { secrets.save(alias, grant) } }
        tasks
    }

    suspend fun hasConnection(): Boolean = withContext(Dispatchers.IO) { secrets.load(alias) != null }
    suspend fun tasks(): List<Task> = readTasks(session())
    suspend fun submit(prompt: String): Task {
        val text = prompt.trim()
        require(text.length in 1..2_000)
        return task(request("tasks", JSONObject().put("prompt", text), session()))
    }
    suspend fun disconnect() {
        val revoked = session()
        check(request("disconnect", JSONObject().put("disconnect", true), revoked).opt("ok") == true) { "WORKBUDDY_DISCONNECT_UNCONFIRMED" }
        withContext(Dispatchers.IO) { synchronized(sessionLock) {
            if (secrets.load(alias) == revoked) secrets.delete(alias)
        } }
    }
    private suspend fun session() = withContext(Dispatchers.IO) { token(checkNotNull(secrets.load(alias))) }
    private suspend fun readTasks(session: String): List<Task> {
        val tasks = request("tasks", session = session).getJSONArray("tasks")
        require(tasks.length() <= 10)
        return (0 until tasks.length()).map { task(tasks.getJSONObject(it)) }
    }
    private fun task(row: JSONObject) = Task(row.getString("id"), row.getString("status").take(40), row.getString("name").take(120))
    private suspend fun request(path: String, body: JSONObject? = null, session: String? = null): JSONObject {
        val url = base.newBuilder().addPathSegment("v1").addPathSegment(path).build()
        return client.cloudDriveJson(Request.Builder().url(url).header("Accept", "application/json").apply {
            if (body != null) post(body.toString().toRequestBody("application/json".toMediaType()))
            if (session != null) header("Authorization", "Bearer $session")
        }.build())
    }
    private fun token(value: String) = value.also { require(it.matches(Regex("[A-Za-z0-9_-]{43}"))) }
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private companion object { val sessionLock = Any() }
}
