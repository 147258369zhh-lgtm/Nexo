package io.github.mangi.nexo.agent.connector

import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import android.app.Application
import io.github.mangi.nexo.agent.capability.UnifiedSecretCustodian
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ConnectorRefreshAndGrantStabilityTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val testKey = SecretKeySpec(ByteArray(32) { (it + 19).toByte() }, "AES")
    private val baseNow = Instant.parse("2026-12-05T10:00:00Z")

    private lateinit var mcpSecrets: McpSecretStore
    private lateinit var oauthDir: File
    private lateinit var oauthSecrets: McpOAuthCredentialStore
    private lateinit var a2aSecrets: A2ASecretStore
    private lateinit var custodian: UnifiedSecretCustodian

    @Before
    fun setUp() {
        context.getSharedPreferences(McpSecretStore.PREFERENCES_NAME, 0).edit().clear().commit()
        context.getSharedPreferences("nexo_a2a_secrets", 0).edit().clear().commit()
        context.getSharedPreferences("nexo_connector_configs", 0).edit().clear().commit()
        oauthDir = File(context.noBackupFilesDir, "test-refresh-stability").apply {
            deleteRecursively()
            mkdirs()
        }
        mcpSecrets = McpSecretStore(context) { testKey }
        oauthSecrets = McpOAuthCredentialStore(oauthDir) { testKey }
        a2aSecrets = A2ASecretStore(context) { testKey }
        custodian = UnifiedSecretCustodian(
            context = context,
            mcpSecrets = mcpSecrets,
            mcpOAuthSecrets = oauthSecrets,
            a2aSecrets = a2aSecrets,
            connectorConfigs = ConnectorConfigStore(context, a2aSecrets),
        )
    }

    @After
    fun tearDown() {
        oauthDir.deleteRecursively()
    }

    @Test
    fun cloudDrive115SerializesConcurrentRefreshWithDoubleCheckAndKeepsRecipientSignatureStable() = runBlocking {
        // Seed legacy payload (no grant_revision field yet) with an expired access token.
        custodian.writeSecret(
            UnifiedSecretCustodian.cloudAlias(CloudDriveProvider.DRIVE_115),
            JSONObject()
                .put("token", "expired-115-v0")
                .put("expires", baseNow.minusSeconds(30).toEpochMilli())
                .put("refresh", "single-use-refresh-v0")
                .toString(),
        )
        val initialSignature = requireNotNull(CloudDriveCapabilityBusAdapter.recipientSignature(custodian))

        val refreshCalls = AtomicInteger()
        val listAuthHeaders = CopyOnWriteArrayList<String>()
        val refreshEntered = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val currentNow = AtomicReference(baseNow)

        val fakeHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = when (req.url.encodedPath) {
                "/open/refreshToken" -> {
                    val count = refreshCalls.incrementAndGet()
                    if (count == 1) {
                        refreshEntered.countDown()
                        releaseRefresh.await(3, TimeUnit.SECONDS)
                    }
                    """{"state":1,"code":0,"data":{"access_token":"rotated-115-v$count","refresh_token":"rotated-refresh-v$count","expires_in":3600}}"""
                }
                "/open/ufile/files" -> {
                    req.header("Authorization")?.let(listAuthHeaders::add)
                    """{"state":1,"code":0,"offset":0,"count":1,"data":[{"fid":"1","fn":"Doc.md","fc":1,"fs":128}]}"""
                }
                else -> error("Unexpected URL ${req.url}")
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val drive115 = CloudDrive115(http = fakeHttp, now = { currentNow.get() })
        val binding = CloudDriveCapabilityBusAdapter.binding(
            custodian = custodian,
            recipientCurrent = RuntimeInvocationScope::isEgressRecipientCurrent,
            drive115 = drive115,
            drive123 = CloudDrive123(http = fakeHttp, now = { currentNow.get() }),
            now = { currentNow.get() },
        )
        val args = JSONObject().put("provider", "115").put("folder_id", "0").toString()

        val first = async(Dispatchers.IO) {
            binding.executor.execute(AgentToolProtocol.ToolCall("d1", CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, args))
        }
        assertTrue(refreshEntered.await(3, TimeUnit.SECONDS))
        val second = async(Dispatchers.IO) {
            binding.executor.execute(AgentToolProtocol.ToolCall("d2", CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, args))
        }
        // Let second caller contend on the per-account mutex before releasing first refresh.
        Thread.sleep(60)
        releaseRefresh.countDown()

        val results = awaitAll(first, second)
        results.forEach { assertTrue(it.content, JSONObject(it.content).getBoolean("ok")) }
        assertEquals(1, refreshCalls.get())
        assertEquals(listOf("Bearer rotated-115-v1", "Bearer rotated-115-v1"), listAuthHeaders)

        // Stable grantRevision across routine refreshes!
        val signatureAfterFirstRefresh = CloudDriveCapabilityBusAdapter.recipientSignature(custodian)
        assertEquals(initialSignature, signatureAfterFirstRefresh)

        // Advance time past expiry for a second routine refresh -> signature stays identical.
        currentNow.set(baseNow.plusSeconds(7200))
        val third = binding.executor.execute(AgentToolProtocol.ToolCall("d3", CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, args))
        assertTrue(third.content, JSONObject(third.content).getBoolean("ok"))
        assertEquals(2, refreshCalls.get())
        assertEquals(initialSignature, CloudDriveCapabilityBusAdapter.recipientSignature(custodian))

        // Explicit re-authorization (new login) MUST change recipientSignature.
        CloudDriveCapabilityBusAdapter.persist115Authorization(
            custodian = custodian,
            authorization = CloudDrive115.Authorization(
                CloudDriveToken(CloudDriveProvider.DRIVE_115, "reauth-token", baseNow.plusSeconds(14_400)),
                "reauth-refresh",
            ),
        )
        val signatureAfterReauth = CloudDriveCapabilityBusAdapter.recipientSignature(custodian)
        assertNotNull(signatureAfterReauth)
        assertNotEquals(initialSignature, signatureAfterReauth)

        // Revocation clears signature.
        custodian.deleteSecret(UnifiedSecretCustodian.cloudAlias(CloudDriveProvider.DRIVE_115))
        assertNull(CloudDriveCapabilityBusAdapter.recipientSignature(custodian))
    }

    @Test
    fun outlookMailSerializesConcurrentRefreshKeepsSignatureStableAndClearsInvalidGrant() = runBlocking {
        val preset = checkNotNull(MailDirectory.find("outlook_mail"))
        val clientId = "a0000000-b000-c000-d000-e00000000000"
        // Seed legacy Outlook secret without grant_revision and expired access token.
        ConnectorCredentialAliases.mail(preset).save(
            a2aSecrets,
            JSONObject()
                .put("email", "alice@outlook.com")
                .put("login", MailLogin.TOKEN.name)
                .put("client_id", clientId)
                .put("credential", "expired-outlook-v0")
                .put("expires", baseNow.minusSeconds(120).toEpochMilli())
                .put("refresh", "outlook-refresh-v0")
                .toString(),
        )
        val initialSignature = requireNotNull(MailCapabilityBusAdapter.recipientSignature(custodian))

        val refreshCalls = AtomicInteger()
        val refreshEntered = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val failNextRefreshWithInvalidGrant = AtomicReference(false)
        val observedTokens = CopyOnWriteArrayList<String>()
        val currentNow = AtomicReference(baseNow)

        val fakeHttp = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val count = refreshCalls.incrementAndGet()
            if (failNextRefreshWithInvalidGrant.get()) {
                return@addInterceptor Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(400)
                    .message("Bad Request")
                    .body("""{"error":"invalid_grant"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            if (count == 1) {
                refreshEntered.countDown()
                releaseRefresh.await(3, TimeUnit.SECONDS)
            }
            val body = """{"token_type":"Bearer","scope":"IMAP.AccessAsUser.All","access_token":"outlook-fresh-v$count","refresh_token":"outlook-refresh-v$count","expires_in":3600}"""
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val connection = MailConnection(
            context = context,
            secrets = a2aSecrets,
            outlook = OutlookDeviceAuthorization(http = fakeHttp, now = { currentNow.get() }) { },
            outlookInbox = { _, _, token ->
                observedTokens += token
                5
            },
            now = { currentNow.get() },
        )

        val check1 = async(Dispatchers.IO) { connection.check(preset) }
        assertTrue(refreshEntered.await(3, TimeUnit.SECONDS))
        val check2 = async(Dispatchers.IO) { connection.check(preset) }
        Thread.sleep(60)
        releaseRefresh.countDown()

        val checks = awaitAll(check1, check2)
        assertEquals(listOf(5, 5), checks.map { it.inboxCount })
        assertEquals(1, refreshCalls.get())
        assertEquals(listOf("outlook-fresh-v1", "outlook-fresh-v1"), observedTokens)

        // Recipient signature remains identical across routine OAuth token refresh.
        assertEquals(initialSignature, MailCapabilityBusAdapter.recipientSignature(custodian))

        // Invalid grant clears invalidated credential state cleanly so subsequent runs stop retrying.
        currentNow.set(baseNow.plusSeconds(7200))
        failNextRefreshWithInvalidGrant.set(true)
        val firstFailure = runCatching { connection.check(preset) }.exceptionOrNull() as? OutlookAuthorizationException
        assertEquals(OutlookAuthorizationException.Kind.EXPIRED, firstFailure?.kind)
        assertEquals(2, refreshCalls.get())
        assertFalse(custodian.hasSecret(UnifiedSecretCustodian.mailAlias(preset.id)))
        assertNull(MailCapabilityBusAdapter.recipientSignature(custodian))

        // Subsequent check fails immediately with EXPIRED without calling the token endpoint again.
        val secondFailure = runCatching { connection.check(preset) }.exceptionOrNull() as? OutlookAuthorizationException
        assertEquals(OutlookAuthorizationException.Kind.EXPIRED, secondFailure?.kind)
        assertEquals(2, refreshCalls.get())
    }

    @Test
    fun changedRecipientBlocksAlreadyBoundMailAndCloudTools() = runBlocking {
        val preset = checkNotNull(MailDirectory.find("qq_mail"))
        MailConnection(context, a2aSecrets).save(preset, "owner@qq.com", MailLogin.CODE, "fixture")
        custodian.writeSecret(
            UnifiedSecretCustodian.cloudAlias(CloudDriveProvider.DRIVE_123),
            JSONObject().put("token", "fixture").put("expires", baseNow.plusSeconds(3600).toEpochMilli()).toString(),
        )
        val mail = MailCapabilityBusAdapter.binding(
            context, custodian, RuntimeInvocationScope::isEgressRecipientCurrent,
            inboxChecker = { error("must not check mail") },
            mailSender = { _, _, _ -> error("must not send mail") },
        )
        val cloud = CloudDriveCapabilityBusAdapter.binding(
            custodian, RuntimeInvocationScope::isEgressRecipientCurrent,
            drive123 = CloudDrive123(
                http = OkHttpClient.Builder().addInterceptor { error("must not contact drive") }.build(),
                now = { baseNow },
            ),
            now = { baseNow },
        )
        try {
            var checks = 0
            RuntimeInvocationScope.withEgressRecipientCheckSuspend({ checks++; false }) {
                val account = JSONObject().put("account_id", "qq_mail")
                val send = JSONObject(account.toString()).put("to", "user@example.org").put("subject", "test").put("body", "test")
                val folder = JSONObject().put("provider", "123").put("folder_id", "0")
                for ((binding, name, args) in listOf(
                    Triple(mail, MailCapabilityBusAdapter.TOOL_CHECK_INBOX, account),
                    Triple(mail, MailCapabilityBusAdapter.TOOL_SEND, send),
                    Triple(cloud, CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, folder),
                )) {
                    val result = binding.executor.execute(AgentToolProtocol.ToolCall("guard", name, args.toString()))
                    assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", JSONObject(result.content).getString("code"))
                }
            }
            assertEquals(3, checks)
        } finally {
            mail.executor.close()
            cloud.executor.close()
        }
    }

    @Test
    fun mailAndCloudDriveAdaptersRethrowCoroutineCancellationInsteadOfSwallowing() = runBlocking {
        val preset = checkNotNull(MailDirectory.find("qq_mail"))
        MailConnection(context, a2aSecrets).save(preset, "owner@qq.com", MailLogin.CODE, "auth-code")

        val started = CompletableDeferred<Unit>()
        val mailBinding = MailCapabilityBusAdapter.binding(
            context = context,
            custodian = custodian,
            recipientCurrent = RuntimeInvocationScope::isEgressRecipientCurrent,
            inboxChecker = {
                started.complete(Unit)
                awaitCancellation()
            },
        )
        var mailCaught: Throwable? = null
        val mailJob = async(Dispatchers.IO) {
            try {
                mailBinding.executor.execute(
                    AgentToolProtocol.ToolCall(
                        "m-cancel",
                        MailCapabilityBusAdapter.TOOL_CHECK_INBOX,
                        JSONObject().put("account_id", "qq_mail").toString(),
                    ),
                )
            } catch (e: Throwable) {
                mailCaught = e
                throw e
            }
        }
        started.await()
        mailJob.cancelAndJoin()
        assertTrue("Expected CancellationException from Mail adapter, got $mailCaught", mailCaught is CancellationException)

        // CloudDrive adapter also rethrows coroutine CancellationException and cancels in-flight OkHttp call.
        custodian.writeSecret(
            UnifiedSecretCustodian.cloudAlias(CloudDriveProvider.DRIVE_123),
            JSONObject()
                .put("token", "valid-123-cancel-token")
                .put("expires", baseNow.plusSeconds(3600).toEpochMilli())
                .toString(),
        )
        val driveEntered = CountDownLatch(1)
        val driveRelease = CountDownLatch(1)
        val slowDriveHttp = OkHttpClient.Builder().addInterceptor { chain ->
            driveEntered.countDown()
            driveRelease.await(5, TimeUnit.SECONDS)
            throw java.io.IOException("Canceled")
        }.build()
        val driveBinding = CloudDriveCapabilityBusAdapter.binding(
            custodian = custodian,
            recipientCurrent = RuntimeInvocationScope::isEgressRecipientCurrent,
            drive115 = CloudDrive115(http = slowDriveHttp, now = { baseNow }),
            drive123 = CloudDrive123(http = slowDriveHttp, now = { baseNow }),
            now = { baseNow },
        )
        var driveCaught: Throwable? = null
        val driveJob = async(Dispatchers.IO) {
            try {
                driveBinding.executor.execute(
                    AgentToolProtocol.ToolCall(
                        "d-cancel",
                        CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER,
                        JSONObject().put("provider", "123").put("folder_id", "0").toString(),
                    ),
                )
            } catch (e: Throwable) {
                driveCaught = e
                throw e
            }
        }
        try {
            assertTrue(driveEntered.await(3, TimeUnit.SECONDS))
            driveJob.cancelAndJoin()
            assertTrue("Expected CancellationException from CloudDrive adapter, got $driveCaught", driveCaught is CancellationException)
        } finally {
            driveRelease.countDown()
        }
    }
}
