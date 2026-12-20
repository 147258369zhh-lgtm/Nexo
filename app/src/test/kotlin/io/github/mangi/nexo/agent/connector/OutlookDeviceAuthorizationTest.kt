package io.github.mangi.nexo.agent.connector

import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import android.app.Application
import javax.crypto.spec.SecretKeySpec
import javax.mail.AuthenticationFailedException
import io.github.mangi.nexo.fork.a2a.A2ASecretStore

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class OutlookDeviceAuthorizationTest {
    private val now = Instant.parse("2026-11-26T00:00:00Z")
    private val clientId = "a0000000-b000-c000-d000-e00000000000"
    private val scope = "https://outlook.office.com/IMAP.AccessAsUser.All offline_access"

    @Test fun deviceFlowUsesConfiguredPublicClientAndHonorsPollingBackoff() = runBlocking {
        val wire = Wire(challenge(), Reply(400, """{"error":"authorization_pending"}"""),
            Reply(400, """{"error":"slow_down"}"""), Reply(timeout = true), token("fixture-refresh"))
        val waits = mutableListOf<Long>()
        val service = OutlookDeviceAuthorization(wire.client, { now }) { waits.add(it) }
        val challenge = service.begin(clientId)
        assertEquals("https://www.microsoft.com/devicelogin", challenge.verificationUrl)
        assertEquals("LOCAL-CODE", challenge.userCode)
        assertFalse(challenge.toString().contains(challenge.userCode))
        val grant = service.await(challenge)
        assertEquals(now.plusSeconds(3600), grant.expiresAt)
        assertEquals("fixture-refresh", grant.refreshToken)
        assertFalse(grant.toString().contains("fixture"))
        assertEquals(listOf(5_000L, 5_000L, 10_000L, 20_000L), waits)
        val (begin, firstPoll) = wire.requests
        assertEquals("https://login.microsoftonline.com/common/oauth2/v2.0/devicecode", begin.url.toString())
        assertEquals(mapOf("client_id" to clientId, "scope" to scope), begin.form())
        assertEquals("https://login.microsoftonline.com/common/oauth2/v2.0/token", firstPoll.url.toString())
        assertEquals(mapOf("client_id" to clientId, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
            "device_code" to "fixture-device"), firstPoll.form())
        assertTrue(wire.requests.all { it.method == "POST" && it.header("Authorization") == null })
    }

    @Test fun terminalDenialDoesNotPollAgainOrRevealProviderText() = runBlocking {
        val wire = Wire(challenge(), Reply(400, """{"error":"authorization_declined","error_description":"fixture-sensitive"}"""))
        val service = OutlookDeviceAuthorization(wire.client, { now }) { }
        val attempt = service.begin(clientId)
        expect(OutlookAuthorizationException.Kind.DENIED) { service.await(attempt) }
        assertEquals(2, wire.requests.size)
    }

    @Test fun cancellationWhileWaitingPreventsTokenPolling() = runBlocking {
        val wire = Wire(challenge())
        val waiting = CompletableDeferred<Unit>()
        val service = OutlookDeviceAuthorization(wire.client, { now }) {
            waiting.complete(Unit)
            awaitCancellation()
        }
        val attempt = service.begin(clientId)
        val job = launch { service.await(attempt) }
        withTimeout(5_000) { waiting.await() }
        job.cancelAndJoin()
        assertEquals(1, wire.requests.size)
    }

    @Test fun absentClientIdFailsWithoutAProviderRequest() = runBlocking {
        val wire = Wire()
        val service = OutlookDeviceAuthorization(wire.client, { now }) { }
        try {
            service.begin("")
            throw AssertionError("Expected a configured application ID")
        } catch (_: IllegalArgumentException) { }
        assertTrue(wire.requests.isEmpty())
    }

    @Test fun tokenForAnUnrelatedScopeIsNotAcceptedAsImapAuthorization() = runBlocking {
        val wire = Wire(challenge(), Reply(200,
            """{"token_type":"Bearer","scope":"User.Read","access_token":"fixture-sensitive","expires_in":3600}"""))
        val service = OutlookDeviceAuthorization(wire.client, { now }) { }
        val attempt = service.begin(clientId)
        expect(OutlookAuthorizationException.Kind.MALFORMED) { service.await(attempt) }
    }

    @Test fun foreignVerificationHostIsRejectedAndNeverContacted() = runBlocking {
        val wire = Wire(challenge("https://microsoft.com.invalid/devicelogin"))
        val service = OutlookDeviceAuthorization(wire.client, { now }) { }
        expect(OutlookAuthorizationException.Kind.MALFORMED) { service.begin(clientId) }
        assertEquals(listOf("login.microsoftonline.com"), wire.requests.map { it.url.host })
    }

    @Test fun refreshRequestsOnlyOriginalImapScopeAndUsesRotatedToken() = runBlocking {
        val wire = Wire(token("fixture-refresh-2"), token(null))
        val service = OutlookDeviceAuthorization(wire.client, { now }) { }
        val initial = OutlookDeviceAuthorization.Grant(clientId, "fixture-old", "fixture-refresh-1", now)
        val renewed = service.refresh(initial)
        assertEquals("fixture-refresh-2", renewed.refreshToken)
        assertEquals("fixture-refresh-2", service.refresh(renewed).refreshToken)
        assertEquals(mapOf("client_id" to clientId, "refresh_token" to "fixture-refresh-1", "grant_type" to "refresh_token",
            "scope" to scope), wire.requests.first().form())
        assertEquals("fixture-refresh-2", wire.requests.last().form()["refresh_token"])
    }

    @Test fun deviceGrantIsCommittedOnlyAfterReadOnlyMailboxCheck() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val secrets = A2ASecretStore(context) { SecretKeySpec(ByteArray(32) { 27 }, "AES") }
        val preset = checkNotNull(MailDirectory.find("outlook_mail"))
        val wire = Wire(challenge(), token("fixture-refresh"), challenge(), token("fixture-refresh"))
        var checked = 0
        val service = MailConnection(secrets, OutlookDeviceAuthorization(wire.client, { now }) { }) { _, email, credential ->
            checked++
            assertEquals("fixture-access", credential)
            if (email != "correct@example.com") throw AuthenticationFailedException()
            1
        }
        val first = service.beginOutlookAuthorization(preset, "wrong@example.com", clientId)
        expect(OutlookAuthorizationException.Kind.REJECTED) {
            service.finishOutlookAuthorization(preset, "wrong@example.com", first)
        }
        assertNull(service.account(preset))
        assertNull(secrets.load("nexo-mail.outlook_mail"))
        val second = service.beginOutlookAuthorization(preset, "correct@example.com", clientId)
        service.finishOutlookAuthorization(preset, "correct@example.com", second)
        assertEquals("correct@example.com", service.account(preset)?.email)
        assertTrue(secrets.load("nexo-mail.outlook_mail")?.contains("fixture-refresh") == true)
        assertNull(secrets.load("eta-mail.outlook_mail"))
        assertEquals(2, checked)
    }

    private suspend fun expect(kind: OutlookAuthorizationException.Kind, block: suspend () -> Unit) {
        try {
            block()
        } catch (error: OutlookAuthorizationException) {
            assertEquals(kind, error.kind)
            assertFalse(error.toString().contains("fixture-sensitive"))
            assertNull(error.cause)
            return
        }
        throw AssertionError("Expected $kind")
    }

    private fun challenge(url: String = "https://www.microsoft.com/devicelogin") = Reply(200,
        """{"user_code":"LOCAL-CODE","device_code":"fixture-device","verification_uri":"$url","interval":5,"expires_in":900}""")

    private fun token(refresh: String?): Reply {
        val refreshField = refresh?.let { ""","refresh_token":"$it"""" }.orEmpty()
        return Reply(200, """{"token_type":"Bearer","scope":"IMAP.AccessAsUser.All","access_token":"fixture-access","expires_in":3600$refreshField}""")
    }

    private fun Request.form(): Map<String, String> = (body as FormBody).let { form ->
        (0 until form.size).associate { form.name(it) to form.value(it) }
    }

    private class Reply(val code: Int = 200, val body: String = "{}", val timeout: Boolean = false)

    /** Terminates every request locally. Never reaches a provider. */
    private class Wire(vararg fixtures: Reply) {
        private val replies = ConcurrentLinkedQueue(fixtures.toList())
        val requests = CopyOnWriteArrayList<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val reply = replies.poll() ?: Reply(598)
            if (reply.timeout) throw SocketTimeoutException("fixture-sensitive")
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(reply.code).message("fixture")
                .body(reply.body.toResponseBody("application/json".toMediaType())).build()
        }.build()
    }
}
