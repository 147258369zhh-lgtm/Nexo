package io.github.mangi.nexo.agent.connector

import io.github.mangi.nexo.agent.network.NexoHttpClient
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.IOException
import java.io.InterruptedIOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

class OutlookAuthorizationException(val kind: Kind) : IOException("Outlook authorization: $kind") {
    enum class Kind { EXPIRED, DENIED, REJECTED, RATE_LIMITED, NETWORK, TIMEOUT, MALFORMED }
}

/** Microsoft public-client device flow. Only the configured app's delegated IMAP grant is requested. */
class OutlookDeviceAuthorization(
    private val http: OkHttpClient = outlookHttp,
    private val now: () -> Instant = Instant::now,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    class Challenge constructor(
        val verificationUrl: String,
        val userCode: String,
        val clientId: String,
        val deviceCode: String,
        val issued: TimeMark,
        val lifetimeMs: Long,
        val intervalMs: Long,
    ) {
        override fun toString(): String = "Outlook challenge (redacted)"
    }

    class Grant constructor(
        val clientId: String,
        val accessToken: String,
        val refreshToken: String?,
        val expiresAt: Instant,
    ) {
        override fun toString(): String = "Outlook grant (redacted)"
    }

    suspend fun begin(clientId: String): Challenge {
        require(validClientId(clientId)) { "A configured Microsoft application client ID is required" }
        val issued = TimeSource.Monotonic.markNow()
        val reply = post("devicecode", "client_id" to clientId, "scope" to requestedScope)
        val body = reply.success()
        val rawUrl = body.opt("verification_uri") as? String ?: malformedOutlook()
        val url = rawUrl.toHttpUrlOrNull() ?: malformedOutlook()
        if (!url.isHttps || url.port != 443 || url.host !in verificationHosts ||
            url.encodedPath.trimEnd('/') !in verificationPaths || url.username.isNotEmpty() ||
            url.password.isNotEmpty() || url.query != null || url.fragment != null) malformedOutlook()
        val userCode = (body.opt("user_code") as? String)?.takeIf { it.matches(userCodePattern) } ?: malformedOutlook()
        val ttl = body.optLong("expires_in", 0).takeIf { it > 0 } ?: malformedOutlook()
        val interval = body.optLong("interval", 5).coerceAtLeast(5).coerceAtMost(900)
        return Challenge(url.toString(), userCode, clientId, body.opaque("device_code"), issued,
            ttl.coerceAtMost(900) * 1_000, interval * 1_000)
    }

    suspend fun await(challenge: Challenge): Grant {
        val remaining = challenge.lifetimeMs - challenge.issued.elapsedNow().inWholeMilliseconds
        return withTimeoutOrNull(remaining) { poll(challenge) }
            ?: throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.EXPIRED)
    }

    private suspend fun poll(challenge: Challenge): Grant {
        var interval = challenge.intervalMs
        while (true) {
            wait(interval)
            val reply = try {
                post("token", "client_id" to challenge.clientId, "grant_type" to deviceGrant,
                    "device_code" to challenge.deviceCode)
            } catch (e: OutlookAuthorizationException) {
                if (e.kind != OutlookAuthorizationException.Kind.TIMEOUT) throw e
                interval = (interval * 2).coerceAtMost(challenge.lifetimeMs.coerceAtLeast(interval))
                continue
            }
            if (reply.status == 200) return parseGrant(challenge.clientId, reply.success())
            when (reply.body?.opt("error")) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += 5_000
                "expired_token" -> throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.EXPIRED)
                else -> reply.fail() // Terminal; never keep polling after a denial or policy failure.
            }
        }
    }

    suspend fun refresh(grant: Grant): Grant {
        val refreshToken = requireNotNull(grant.refreshToken)
        require(validClientId(grant.clientId) && refreshToken.isOpaqueOutlookValue())
        return parseGrant(grant.clientId, post("token", "client_id" to grant.clientId,
            "grant_type" to "refresh_token", "refresh_token" to refreshToken, "scope" to requestedScope).success(), refreshToken)
    }

    private fun parseGrant(clientId: String, body: JSONObject, previousRefresh: String? = null): Grant {
        if (!body.optString("token_type").equals("Bearer", ignoreCase = true)) malformedOutlook()
        val scopes = body.optString("scope").split(' ').filter(String::isNotBlank)
        if (scopes.none { it.equals(imapScope, true) || it.equals("IMAP.AccessAsUser.All", true) }) malformedOutlook()
        val expires = body.optLong("expires_in", 0).takeIf { it in 1..86_400 } ?: malformedOutlook()
        val refresh = if (body.isNull("refresh_token")) previousRefresh else body.opaque("refresh_token")
        return Grant(clientId, body.opaque("access_token"), refresh, now().plusSeconds(expires))
    }

    private class Reply(val status: Int, val body: JSONObject?) {
        fun success(): JSONObject {
            if (status == 200) return body ?: malformedOutlook()
            fail()
        }

        fun fail(): Nothing {
            val error = body?.opt("error")
            val kind = when {
                status == 429 -> OutlookAuthorizationException.Kind.RATE_LIMITED
                status == 403 || error == "authorization_declined" || error == "access_denied" -> OutlookAuthorizationException.Kind.DENIED
                error == "invalid_grant" || error == "expired_token" -> OutlookAuthorizationException.Kind.EXPIRED
                else -> OutlookAuthorizationException.Kind.REJECTED
            }
            throw OutlookAuthorizationException(kind)
        }
    }

    private suspend fun post(endpoint: String, vararg fields: Pair<String, String>): Reply =
        suspendCancellableCoroutine { continuation ->
            val form = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
            val call = http.newCall(Request.Builder().url("$authority/$endpoint").post(form).build())
            val controllerBinding = RunExecutionScope.current()?.registerCancel(call::cancel)
            fun finish() { controllerBinding?.close() }
            continuation.invokeOnCancellation {
                call.cancel()
                finish()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    finish()
                    if (continuation.isActive) continuation.resumeWithException(outlookNetwork(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val reply = try {
                        response.use {
                            if (it.code != 200 && it.code != 400) return@use Reply(it.code, null)
                            val source = it.body.source()
                            if (source.request(65_537L)) malformedOutlook()
                            val json = JSONTokener(source.readUtf8())
                            val obj = json.nextValue() as? JSONObject ?: malformedOutlook()
                            if (json.nextClean() != '\u0000') malformedOutlook()
                            Reply(it.code, obj)
                        }
                    } catch (e: OutlookAuthorizationException) {
                        finish()
                        if (continuation.isActive) continuation.resumeWithException(e)
                        return
                    } catch (e: IOException) {
                        finish()
                        if (continuation.isActive) continuation.resumeWithException(outlookNetwork(e))
                        return
                    } catch (_: JSONException) {
                        finish()
                        if (continuation.isActive) continuation.resumeWithException(OutlookAuthorizationException(OutlookAuthorizationException.Kind.MALFORMED))
                        return
                    }
                    finish()
                    if (continuation.isActive) continuation.resume(reply)
                }
            })
        }

    companion object {
        private const val authority = "https://login.microsoftonline.com/common/oauth2/v2.0"
        private const val deviceGrant = "urn:ietf:params:oauth:grant-type:device_code"
        private const val imapScope = "https://outlook.office.com/IMAP.AccessAsUser.All"
        private const val requestedScope = "$imapScope offline_access"
        private val clientIdPattern = Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        private val userCodePattern = Regex("[A-Za-z0-9-]{4,32}")
        private val verificationHosts = setOf("microsoft.com", "www.microsoft.com")
        private val verificationPaths = setOf("/devicelogin", "/link")
        fun validClientId(clientId: String): Boolean = clientIdPattern.matches(clientId) && clientId.any { it != '-' && it != '0' }
    }
}

private val outlookHttp by lazy {
    NexoHttpClient.forScope(TailscaleTrafficScope.CONNECTORS).newBuilder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS).build()
}

private fun JSONObject.opaque(key: String): String = (opt(key) as? String)
    ?.takeIf(String::isOpaqueOutlookValue) ?: malformedOutlook()

private fun String.isOpaqueOutlookValue(): Boolean = length in 1..8_192 && all { it in '!'..'~' }

private fun malformedOutlook(): Nothing = throw OutlookAuthorizationException(OutlookAuthorizationException.Kind.MALFORMED)
private fun outlookNetwork(error: IOException) = OutlookAuthorizationException(
    if (error is InterruptedIOException) OutlookAuthorizationException.Kind.TIMEOUT else OutlookAuthorizationException.Kind.NETWORK,
)
