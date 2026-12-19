package io.github.mangi.nexo.agent.capability

import android.app.Application
import io.github.mangi.nexo.agent.connector.CloudDrive115
import io.github.mangi.nexo.agent.connector.CloudDrive123
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.CloudDriveProvider
import io.github.mangi.nexo.agent.connector.CloudDriveRunSnapshot
import io.github.mangi.nexo.agent.connector.ConnectorConfigStore
import io.github.mangi.nexo.agent.connector.ConnectorTool
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailCheck
import io.github.mangi.nexo.agent.connector.MailConnection
import io.github.mangi.nexo.agent.connector.MailDirectory
import io.github.mangi.nexo.agent.connector.MailLogin
import io.github.mangi.nexo.agent.connector.MailRunSnapshot
import io.github.mangi.nexo.agent.connector.MailSendRequest
import io.github.mangi.nexo.agent.connector.SavedConnectorConfig
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.mcp.McpExecutionProcess
import io.github.mangi.nexo.agent.mcp.McpOAuthBinding
import io.github.mangi.nexo.agent.mcp.McpOAuthCredential
import io.github.mangi.nexo.agent.mcp.McpOAuthCredentialStore
import io.github.mangi.nexo.agent.mcp.McpOAuthProvider
import io.github.mangi.nexo.agent.mcp.validateMcpExecutionBinding
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.Plugin2ManifestParser
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.terminal.LinuxDistribution
import io.github.mangi.nexo.agent.terminal.LinuxEnvironmentPaths
import io.github.mangi.nexo.agent.terminal.LinuxExecutionBackend
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpExecutionTarget
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import io.github.mangi.nexo.data.model.McpTransportType
import io.github.mangi.nexo.data.repository.McpSecretStore
import io.github.mangi.nexo.fork.a2a.A2ASecretStore
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.application.api.InMemoryCapabilityDirectory
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.io.File
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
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
class UnifiedCapabilityBusTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val testKey = SecretKeySpec(ByteArray(32) { (it + 11).toByte() }, "AES")
    private val fixedNow = Instant.parse("2026-12-05T08:00:00Z")

    private lateinit var mcpSecrets: McpSecretStore
    private lateinit var mcpOAuthDir: File
    private lateinit var mcpOAuthSecrets: McpOAuthCredentialStore
    private lateinit var a2aSecrets: A2ASecretStore
    private lateinit var connectorConfigs: ConnectorConfigStore
    private lateinit var custodian: UnifiedSecretCustodian
    private var originalMode: AgentPermissionMode? = null

    @Before
    fun setUp() {
        SettingsDataStore.init(context)
        originalMode = runBlocking { AgentPermissionPolicy.mode() }
        context.getSharedPreferences(McpSecretStore.PREFERENCES_NAME, 0).edit().clear().commit()
        context.getSharedPreferences(McpSecretStore.PROTECTED_PREFERENCES_NAME, 0).edit().clear().commit()
        context.getSharedPreferences("nexo_a2a_secrets", 0).edit().clear().commit()
        context.getSharedPreferences("nexo_connector_configs", 0).edit().clear().commit()
        File(context.filesDir, "capability-center/api-connectors.json").delete()
        mcpOAuthDir = File(context.noBackupFilesDir, "test-mcp-oauth-bus").apply {
            deleteRecursively()
            mkdirs()
        }
        mcpSecrets = McpSecretStore(context) { testKey }
        mcpOAuthSecrets = McpOAuthCredentialStore(mcpOAuthDir) { testKey }
        a2aSecrets = A2ASecretStore(context) { testKey }
        connectorConfigs = ConnectorConfigStore(context, a2aSecrets)
        custodian = UnifiedSecretCustodian(
            context = context,
            mcpSecrets = mcpSecrets,
            mcpOAuthSecrets = mcpOAuthSecrets,
            a2aSecrets = a2aSecrets,
            connectorConfigs = connectorConfigs,
        )
    }

    @After
    fun tearDown() {
        NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
        originalMode?.let { mode -> runBlocking { AgentPermissionPolicy.setMode(mode) } }
        mcpOAuthDir.deleteRecursively()
    }

    @Test
    fun unifiedSecretCustodianSpansMcpOAuthOpenApiMailCloudDriveConnectorsAndRawAliases() {
        // 1. MCP bearer + revision changes on rotation + atomic delete
        assertFalse(custodian.hasSecret("mcp:srv-1"))
        assertEquals("", custodian.secretRevision("mcp:srv-1"))
        custodian.writeSecret("mcp:srv-1", "mcp-token-v1")
        assertTrue(custodian.hasSecret("mcp:srv-1"))
        assertEquals("mcp-token-v1", custodian.readSecret("mcp:srv-1"))
        assertEquals("mcp-token-v1", mcpSecrets.bearerToken("srv-1"))
        val mcpRev1 = custodian.secretRevision("mcp:srv-1")
        assertTrue(mcpRev1.startsWith("sha256:"))
        custodian.writeSecret("mcp:srv-1", "mcp-token-v2")
        assertNotEquals(mcpRev1, custodian.secretRevision("mcp:srv-1"))
        assertTrue(custodian.deleteSecret("mcp:srv-1"))
        assertFalse(custodian.hasSecret("mcp:srv-1"))
        assertFalse(custodian.deleteSecret("mcp:srv-1"))

        // 2. MCP OAuth slot revision + atomic revocation preserving McpOAuthCredentialStore layout
        val binding = McpOAuthBinding(
            resource = "https://mcp.example.com",
            issuer = "https://auth.example.com",
            clientId = "client-1",
            redirectUri = "io.github.nexo.app://oauth/mcp",
            tokenEndpoint = "https://auth.example.com/token".toHttpUrl(),
        )
        val provider = McpOAuthProvider(binding, "https://auth.example.com/authorize".toHttpUrl(), listOf("read"), false)
        val credential = McpOAuthCredential(binding, "access-1", "refresh-1", fixedNow.plusSeconds(3600).toEpochMilli(), listOf("read"))
        mcpOAuthSecrets.save("srv-oauth", provider, credential)
        assertTrue(custodian.hasSecret("oauth:srv-oauth"))
        assertTrue(custodian.secretRevision("oauth:srv-oauth").startsWith("sha256:"))
        assertTrue(custodian.deleteSecret("oauth:srv-oauth"))
        assertFalse(custodian.hasSecret("oauth:srv-oauth"))
        assertNull(mcpOAuthSecrets.revision("srv-oauth"))

        // 2b. UnifiedSecretCustodian oauth: read/write/has/revision/delete parity on McpOAuthCredentialStore (zero split-brain)
        assertFalse(custodian.hasSecret("oauth:srv-oauth-opaque"))
        assertNull(custodian.readSecret("oauth:srv-oauth-opaque"))
        custodian.writeSecret("oauth:srv-oauth-opaque", "opaque-oauth-v1")
        assertTrue(custodian.hasSecret("oauth:srv-oauth-opaque"))
        assertEquals("opaque-oauth-v1", custodian.readSecret("oauth:srv-oauth-opaque"))
        assertNotNull(mcpOAuthSecrets.revision("srv-oauth-opaque"))
        assertNull(mcpSecrets.encryptedSnapshot("oauth_custodian_srv-oauth-opaque"))
        val oauthOpaqueRev1 = custodian.secretRevision("oauth:srv-oauth-opaque")
        assertTrue(oauthOpaqueRev1.startsWith("sha256:"))
        custodian.writeSecret("oauth:srv-oauth-opaque", "opaque-oauth-v2")
        assertEquals("opaque-oauth-v2", custodian.readSecret("oauth:srv-oauth-opaque"))
        assertNotEquals(oauthOpaqueRev1, custodian.secretRevision("oauth:srv-oauth-opaque"))
        assertTrue(custodian.deleteSecret("oauth:srv-oauth-opaque"))
        assertFalse(custodian.hasSecret("oauth:srv-oauth-opaque"))
        assertNull(custodian.readSecret("oauth:srv-oauth-opaque"))
        assertEquals("", custodian.secretRevision("oauth:srv-oauth-opaque"))
        assertNull(mcpOAuthSecrets.revision("srv-oauth-opaque"))
        assertFalse(custodian.deleteSecret("oauth:srv-oauth-opaque"))

        // 3. OpenAPI secret shares api_<id> key in McpSecretStore
        custodian.writeSecret("openapi:weather-1", "api-key-123")
        assertEquals("api-key-123", mcpSecrets.bearerToken(apiConnectorSecretKey("weather-1")))
        assertEquals("api-key-123", custodian.readSecret("openapi:weather-1"))
        assertTrue(custodian.deleteSecret("openapi:weather-1"))
        assertNull(mcpSecrets.bearerToken(apiConnectorSecretKey("weather-1")))

        // 4. Mail preserves retired eta-mail.* fallback and atomically deletes both aliases
        val mailJson = JSONObject().put("email", "alice@qq.com").put("login", MailLogin.CODE.name).put("credential", "auth-code-1").toString()
        a2aSecrets.save("eta-mail.qq_mail", mailJson)
        assertTrue(custodian.hasSecret("mail:qq_mail"))
        assertEquals(mailJson, custodian.readSecret("mail:qq_mail"))
        custodian.writeSecret("mail:qq_mail", mailJson.replace("auth-code-1", "auth-code-2"))
        assertNull(a2aSecrets.load("eta-mail.qq_mail"))
        assertNotNull(a2aSecrets.load("nexo-mail.qq_mail"))
        a2aSecrets.save("eta-mail.qq_mail", mailJson)
        assertTrue(custodian.deleteSecret("mail:qq_mail"))
        assertNull(a2aSecrets.load("nexo-mail.qq_mail"))
        assertNull(a2aSecrets.load("eta-mail.qq_mail"))

        // 5. Cloud Drive 115 + 123 aliases
        val drivePayload = JSONObject().put("token", "tok-115").put("expires", fixedNow.plusSeconds(600).toEpochMilli()).toString()
        custodian.writeSecret("cloud:115", drivePayload)
        assertEquals(drivePayload, a2aSecrets.load("nexo-drive.115"))
        assertTrue(custodian.hasSecret("cloud:drive_115"))
        assertTrue(custodian.deleteSecret("cloud:115"))
        assertFalse(custodian.hasSecret("cloud:115"))

        // 6. Saved connector token custody + ConnectorTool routing via UnifiedSecretCustodian
        val saved = connectorConfigs.save(
            SavedConnectorConfig(id = "conn-rest-1", name = "Local REST", protocol = "rest", endpoint = "http://127.0.0.1:9999"),
            bearerToken = "conn-secret-1",
        )
        assertTrue(custodian.hasSecret("connector:conn-rest-1"))
        assertEquals("conn-secret-1", custodian.readSecret("connector:conn-rest-1"))
        assertEquals("conn-secret-1", custodian.readConnectorToken(saved))
        assertTrue(custodian.deleteSecret("connector:conn-rest-1"))
        assertFalse(custodian.hasSecret("connector:conn-rest-1"))

        // 7. Raw alias passthrough
        custodian.writeSecret("custom-raw.slot_1", "raw-value")
        assertEquals("raw-value", custodian.readSecret("custom-raw.slot_1"))
        assertTrue(custodian.secretRevision("custom-raw.slot_1").startsWith("sha256:"))
        assertTrue(custodian.deleteSecret("custom-raw.slot_1"))
        assertFalse(custodian.hasSecret("custom-raw.slot_1"))
    }

    @Test
    fun mailAdapterEnforcesReadVsPrivateReadOnlyAndOptionBRl3Rl4InFullAccess() = runBlocking {
        val preset = checkNotNull(MailDirectory.find("qq_mail"))
        MailConnection(context, a2aSecrets).save(preset, "owner@qq.com", MailLogin.CODE, "secret-auth-code")
        val sentRequests = CopyOnWriteArrayList<MailSendRequest>()
        val snapshot = MailRunSnapshot.load(custodian)
        assertEquals(listOf("qq_mail"), snapshot.configuredPresetIds)

        val registrations = MailCapabilityBusAdapter.registrations(custodian)
        assertEquals(1, registrations.size)
        assertEquals(CapabilityBusKind.MAIL, registrations.single().kind)
        assertEquals(CapabilityAuthMode.MAIL_CREDENTIAL, registrations.single().authMode)
        assertTrue(registrations.single().readyForDispatch)

        val bindings = snapshot.bindings(
            context = context,
            custodian = custodian,
            recipientCurrent = RuntimeInvocationScope::isEgressRecipientCurrent,
            inboxChecker = { MailCheck(inboxCount = 17, outgoingAuthenticated = true) },
            mailSender = { _, _, req -> sentRequests += req },
        )
        AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)

        NexoRunHosts(InMemoryCapabilityDirectory(emptyList()), bindings).use { hosts ->
            val listDesc = hosts.describe(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS)!!
            val inboxDesc = hosts.describe(MailCapabilityBusAdapter.TOOL_CHECK_INBOX)!!
            val sendDesc = hosts.describe(MailCapabilityBusAdapter.TOOL_SEND)!!
            assertEquals(EffectClass.READ, listDesc.effectClass)
            assertEquals(EffectClass.READ, inboxDesc.effectClass)
            assertEquals(EffectClass.EXTERNAL_SIDE_EFFECT, sendDesc.effectClass)
            assertEquals(HostKind.CONNECTOR, sendDesc.hostKind)
            assertEquals(DataSensitivity.PRIVATE_READ_ONLY, MailCapabilityBusAdapter.dataSensitivityFor(MailCapabilityBusAdapter.TOOL_CHECK_INBOX))

            val controller = AgentRunController()
            val expiry = System.currentTimeMillis() + 60_000L

            // 1. mail_list_accounts -> READ, allowed immediately, never leaks credential
            assertEquals(
                CapabilityAuthorization.Allowed,
                NexoExecutionGate.authorize(
                    context = context, request = runRequest("查看我的邮箱"),
                    toolName = MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS, arguments = JSONObject(),
                    controller = controller, grantExpiresAt = expiry,
                    inputSchema = hosts.schema(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS),
                    toolDescriptor = listDesc, toolHostId = hosts.hostId(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS),
                ),
            )
            val listResult = hosts.execute(AgentToolProtocol.ToolCall("m1", MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS, "{}"))
            val listJson = JSONObject(listResult.content)
            assertTrue(listJson.getBoolean("ok"))
            assertEquals(1, listJson.getInt("count"))
            assertFalse(listResult.content.contains("secret-auth-code"))

            // 2. mail_check_inbox -> READ allowed, returns PRIVATE_READ_ONLY + boundarySensitive = true
            val checkArgs = JSONObject().put("account_id", "qq_mail")
            assertEquals(
                CapabilityAuthorization.Allowed,
                NexoExecutionGate.authorize(
                    context = context, request = runRequest("查收邮箱"),
                    toolName = MailCapabilityBusAdapter.TOOL_CHECK_INBOX, arguments = checkArgs,
                    controller = controller, grantExpiresAt = expiry,
                    inputSchema = hosts.schema(MailCapabilityBusAdapter.TOOL_CHECK_INBOX),
                    toolDescriptor = inboxDesc, toolHostId = hosts.hostId(MailCapabilityBusAdapter.TOOL_CHECK_INBOX),
                ),
            )
            val inboxResult = hosts.execute(AgentToolProtocol.ToolCall("m2", MailCapabilityBusAdapter.TOOL_CHECK_INBOX, checkArgs.toString()))
            assertEquals(true, inboxResult.boundarySensitive)
            assertEquals(17, JSONObject(inboxResult.content).getInt("inbox_count"))

            // 3. mail_send WITHOUT explicit user send intent -> triggers Option B RL3 even in FULL_ACCESS!
            val sendArgs = JSONObject()
                .put("account_id", "qq_mail")
                .put("to", "bob@example.com")
                .put("subject", "Daily Update")
                .put("body", "Hello Bob")
            val freshController = AgentRunController()
            val rl3Task = async(Dispatchers.Default) {
                NexoExecutionGate.authorize(
                    context = context, request = runRequest("整理今天的会议纪要"),
                    toolName = MailCapabilityBusAdapter.TOOL_SEND, arguments = sendArgs,
                    controller = freshController, grantExpiresAt = expiry,
                    inputSchema = hosts.schema(MailCapabilityBusAdapter.TOOL_SEND),
                    toolDescriptor = sendDesc, toolHostId = hosts.hostId(MailCapabilityBusAdapter.TOOL_SEND),
                    toolCallId = "m-rl3",
                    resolveRecipient = { hosts.recipientDigest(MailCapabilityBusAdapter.TOOL_SEND) },
                )
            }
            try {
                val approval = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals(HardRedLine.UNSOLICITED_SOCIAL_MESSAGE, approval.redLine)
                assertFalse(approval.allowForThisRunOption)
                assertFalse(approval.learnable)
                assertTrue(NexoAppControlConfirmation.cancel(approval.id))
                val denied = withTimeout(5_000) { rl3Task.await() } as CapabilityAuthorization.Denied
                assertEquals("LOCAL_CONFIRMATION_DENIED", denied.code)
            } finally {
                rl3Task.cancelAndJoin()
                NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
            }
            assertTrue(sentRequests.isEmpty())

            // 4. After mail_check_inbox enters dataBoundary -> mail_send triggers Option B RL4 even with explicit send intent & FULL_ACCESS!
            controller.dataBoundary.recordResult(MailCapabilityBusAdapter.TOOL_CHECK_INBOX, inboxResult)
            assertEquals(DataSensitivity.PRIVATE_READ_ONLY, controller.dataBoundary.sensitivity())
            val rl4Task = async(Dispatchers.Default) {
                NexoExecutionGate.authorize(
                    context = context, request = runRequest("帮我发邮件给 bob@example.com"),
                    toolName = MailCapabilityBusAdapter.TOOL_SEND, arguments = sendArgs,
                    controller = controller, grantExpiresAt = expiry,
                    inputSchema = hosts.schema(MailCapabilityBusAdapter.TOOL_SEND),
                    toolDescriptor = sendDesc, toolHostId = hosts.hostId(MailCapabilityBusAdapter.TOOL_SEND),
                    toolCallId = "m-rl4",
                    resolveRecipient = { hosts.recipientDigest(MailCapabilityBusAdapter.TOOL_SEND) },
                    onSensitiveEgressApproved = { hosts.approveSensitiveEgress(controller, "m-rl4", it) },
                )
            }
            try {
                val approval = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, approval.redLine)
                assertFalse(approval.allowForThisRunOption)
                assertFalse(approval.learnable)
                assertTrue(NexoAppControlConfirmation.approve(approval.id))
                assertEquals(CapabilityAuthorization.Allowed, withTimeout(5_000) { rl4Task.await() })
            } finally {
                rl4Task.cancelAndJoin()
                NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
            }

            val sendResult = RuntimeInvocationScope.withControllerSuspend(controller) {
                hosts.execute(AgentToolProtocol.ToolCall("m-rl4", MailCapabilityBusAdapter.TOOL_SEND, sendArgs.toString()))
            }
            assertTrue(JSONObject(sendResult.content).getBoolean("ok"))
            assertEquals(1, sentRequests.size)
            assertEquals("bob@example.com", sentRequests.single().to)

            // 5. Revoking mail secret immediately marks host tool unavailable
            custodian.deleteSecret("mail:qq_mail")
            assertFalse(hosts.isAvailable(MailCapabilityBusAdapter.TOOL_SEND))
        }
    }

    @Test
    fun cloudDriveAdapterLists123AndRefreshesExpired115TokenViaUnifiedSecretCustodian() = runBlocking {
        // Seed expired 115 token with refresh token + valid 123 token
        custodian.writeSecret(
            UnifiedSecretCustodian.cloudAlias(CloudDriveProvider.DRIVE_115),
            JSONObject()
                .put("token", "expired-115-access")
                .put("expires", fixedNow.minusSeconds(60).toEpochMilli())
                .put("refresh", "valid-115-refresh")
                .toString(),
        )
        custodian.writeSecret(
            UnifiedSecretCustodian.cloudAlias(CloudDriveProvider.DRIVE_123),
            JSONObject()
                .put("token", "valid-123-access")
                .put("expires", fixedNow.plusSeconds(3600).toEpochMilli())
                .toString(),
        )
        val initial115Rev = custodian.secretRevision("cloud:115")

        val observedAuthHeaders = CopyOnWriteArrayList<String>()
        val refreshCalls = AtomicInteger()
        val fakeClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req: Request = chain.request()
            req.header("Authorization")?.let { observedAuthHeaders += it }
            val body = when (req.url.encodedPath) {
                "/open/refreshToken" -> {
                    refreshCalls.incrementAndGet()
                    """{"state":1,"code":0,"data":{"access_token":"rotated-115-access","refresh_token":"rotated-115-refresh","expires_in":7200}}"""
                }
                "/open/ufile/files" -> {
                    """{"state":1,"code":0,"offset":0,"count":1,"data":[{"fid":"1001","fn":"ProjectNotes","fc":0}]}"""
                }
                "/api/v2/file/list" -> {
                    """{"code":0,"data":{"lastFileId":-1,"fileList":[{"fileId":2002,"filename":"spec.pdf","type":0,"size":4096,"trashed":0}]}}"""
                }
                else -> error("Unexpected cloud drive URL: ${req.url}")
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val drive115 = CloudDrive115(http = fakeClient, now = { fixedNow })
        val drive123 = CloudDrive123(http = fakeClient, now = { fixedNow })
        val snapshot = CloudDriveRunSnapshot.load(custodian)
        assertEquals(2, snapshot.configuredProviders.size)

        val bindings = snapshot.bindings(
            custodian = custodian,
            recipientCurrent = RuntimeInvocationScope::isEgressRecipientCurrent,
            drive115 = drive115,
            drive123 = drive123,
            now = { fixedNow },
        )
        NexoRunHosts(InMemoryCapabilityDirectory(emptyList()), bindings).use { hosts ->
            val statusDesc = hosts.describe(CloudDriveCapabilityBusAdapter.TOOL_STATUS)!!
            val listDesc = hosts.describe(CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER)!!
            assertEquals(EffectClass.READ, statusDesc.effectClass)
            assertEquals(EffectClass.READ, listDesc.effectClass)
            assertEquals(HostKind.CONNECTOR, listDesc.hostKind)

            // drive_status reports both providers without leaking tokens
            val statusResult = hosts.execute(AgentToolProtocol.ToolCall("d1", CloudDriveCapabilityBusAdapter.TOOL_STATUS, "{}"))
            val statusJson = JSONObject(statusResult.content)
            assertTrue(statusJson.getBoolean("ok"))
            assertEquals(2, statusJson.getJSONArray("providers").length())
            assertFalse(statusResult.content.contains("expired-115-access"))
            assertFalse(statusResult.content.contains("valid-123-access"))

            // drive_list_folder for 115 refreshes expired token and persists rotated grant via UnifiedSecretCustodian
            val list115Args = JSONObject().put("provider", "115").put("folder_id", "0")
            assertEquals(
                CapabilityAuthorization.Allowed,
                NexoExecutionGate.authorize(
                    context = context, request = runRequest("查看 115 网盘根目录"),
                    toolName = CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, arguments = list115Args,
                    controller = AgentRunController(), grantExpiresAt = System.currentTimeMillis() + 60_000L,
                    inputSchema = hosts.schema(CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER),
                    toolDescriptor = listDesc, toolHostId = hosts.hostId(CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER),
                ),
            )
            val res115 = JSONObject(hosts.execute(AgentToolProtocol.ToolCall("d2", CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, list115Args.toString())).content)
            assertTrue(res115.getBoolean("ok"))
            assertEquals(1, refreshCalls.get())
            assertEquals("ProjectNotes", res115.getJSONArray("entries").getJSONObject(0).getString("name"))
            assertTrue(observedAuthHeaders.contains("Bearer rotated-115-access"))
            assertNotEquals(initial115Rev, custodian.secretRevision("cloud:115"))
            val rotatedStored = JSONObject(checkNotNull(custodian.readSecret("cloud:115")))
            assertEquals("rotated-115-access", rotatedStored.getString("token"))
            assertEquals("rotated-115-refresh", rotatedStored.getString("refresh"))

            // drive_list_folder for 123 returns non-trashed entries cleanly
            val list123Args = JSONObject().put("provider", "123").put("folder_id", "0")
            val res123 = JSONObject(hosts.execute(AgentToolProtocol.ToolCall("d3", CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, list123Args.toString())).content)
            assertTrue(res123.getBoolean("ok"))
            assertEquals("spec.pdf", res123.getJSONArray("entries").getJSONObject(0).getString("name"))
        }
    }

    @Test
    fun unifiedCapabilityBusRegistryAggregatesAllKindsProjectsDirectoryAndServesMcpCliBridge() = runBlocking {
        // Seed all 6 provider families
        custodian.writeSecret("mcp:mcp-http-1", "mcp-bearer")
        val mcpHttp = McpServerSetting(
            id = "mcp-http-1",
            name = "Remote MCP",
            url = "https://mcp.example.com",
            enabled = true,
            transportType = McpTransportType.HTTP,
            authorizationType = McpAuthorizationType.BEARER,
            tools = listOf(McpToolDefinition("search_docs", inputSchemaJson = """{"type":"object"}""")),
            enabledToolNames = setOf("search_docs"),
            lastHealthyAt = fixedNow.toEpochMilli(),
        )
        val mcpStdio = McpServerSetting(
            id = "mcp-stdio-1",
            name = "Ubuntu Stdio MCP",
            url = "",
            enabled = true,
            transportType = McpTransportType.STDIO,
            authorizationType = McpAuthorizationType.OAUTH,
            stdioCommand = "npx -y @example/mcp",
            executionTarget = McpExecutionProcess.TARGET_UBUNTU,
        )

        val apiConnector = ApiConnectorDefinition(
            id = "api-weather",
            name = "Weather API",
            baseUrl = "https://api.weather.example.com",
            enabled = true,
            authType = ApiConnectorAuthType.BEARER,
            actions = listOf(
                ApiConnectorAction("forecast", "Get forecast", ApiHttpMethod.GET, "/forecast", """{"type":"object"}""", enabled = true, destructive = false),
            ),
        )
        ApiConnectorStore(context).upsert(apiConnector)
        custodian.writeSecret("openapi:api-weather", "weather-token")

        MailConnection(context, a2aSecrets).save(checkNotNull(MailDirectory.find("gmail")), "dev@gmail.com", MailLogin.APP_PASSWORD, "app-pass-1")
        val futureExpiry = maxOf(fixedNow, Instant.now()).plusSeconds(3600).toEpochMilli()
        custodian.writeSecret(
            "cloud:123",
            JSONObject().put("token", "tok-123").put("expires", futureExpiry).toString(),
        )
        connectorConfigs.save(
            SavedConnectorConfig(id = "saved-ws-1", name = "Local Socket", protocol = "rest", endpoint = "http://127.0.0.1:8080"),
            bearerToken = "ws-token",
        )
        val pluginManifest = Plugin2ManifestParser.parse(
            JSONObject()
                .put("manifestVersion", 1)
                .put("id", "acme.helper")
                .put("name", "Acme Helper")
                .put("version", "1.0.0")
                .put("runtime", JSONObject().put("type", "quickjs").put("entry", "index.js"))
                .put(
                    "contributes",
                    JSONObject().put(
                        "tools",
                        JSONArray().put(
                            JSONObject()
                                .put("id", "ping")
                                .put("title", "Ping")
                                .put("description", "Ping helper")
                                .put("handler", "ping")
                                .put("inputSchema", "ping.schema.json"),
                        ),
                    ),
                ),
        )
        val pluginRecord = Plugin2Record(
            id = "acme.helper",
            version = "1.0.0",
            enabled = true,
            approved = true,
            sourceKind = "dev",
            sourcePath = "/tmp/acme",
            installDir = "/tmp/acme",
            installedAt = fixedNow.toEpochMilli(),
            updatedAt = fixedNow.toEpochMilli(),
            manifest = pluginManifest,
        )

        val registry = appCapabilityBus(
            context = context,
            custodian = custodian,
            mcpServersProvider = { listOf(mcpHttp, mcpStdio) },
            pluginInventoryProvider = { listOf(pluginRecord) to false },
            now = { fixedNow },
        )

        val registrations = registry.registrationsSuspend()
        val kinds = registrations.map(UnifiedCapabilityRegistration::kind).toSet()
        assertTrue(CapabilityBusKind.MCP_HTTP in kinds)
        assertTrue(CapabilityBusKind.MCP_STDIO in kinds)
        assertTrue(CapabilityBusKind.OPENAPI in kinds)
        assertTrue(CapabilityBusKind.MAIL in kinds)
        assertTrue(CapabilityBusKind.CLOUD_DRIVE in kinds)
        assertTrue(CapabilityBusKind.GENERIC_CONNECTOR in kinds)
        assertTrue(CapabilityBusKind.PLUGIN2 in kinds)
        assertEquals(HostKind.PLUGIN, registrations.first { it.kind == CapabilityBusKind.PLUGIN2 }.hostKind)

        // NexoCapabilityDirectory projects Mail, Cloud Drive, OpenAPI, and Connectors cleanly without conflicting with NexoRunHosts
        val directory = NexoCapabilityDirectory.get(context)
        val mailListed = directory.list("mail", custodian)
        assertTrue(mailListed.any { it.id == MailCapabilityBusAdapter.TOOL_SEND && it.available })
        val driveListed = directory.list("drive", custodian)
        assertTrue(driveListed.any { it.id == CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER && it.available })
        assertNull(directory.describe(MailCapabilityBusAdapter.TOOL_SEND))
        assertNull(directory.describe(CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER))

        // Single NexoRunHosts + NexoExecutionGate accepts native directory + Mail + CloudDrive bindings with zero HOST_BINDING_CONFLICT
        val combinedBindings = MailRunSnapshot.load(custodian).bindings(context, custodian, RuntimeInvocationScope::isEgressRecipientCurrent) +
            CloudDriveRunSnapshot.load(custodian).bindings(custodian, RuntimeInvocationScope::isEgressRecipientCurrent)
        NexoRunHosts(directory, combinedBindings).use { hosts ->
            assertTrue(hosts.contains(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS))
            assertTrue(hosts.contains(CloudDriveCapabilityBusAdapter.TOOL_STATUS))
            assertEquals(
                CapabilityAuthorization.Allowed,
                NexoExecutionGate.authorize(
                    context = context, request = runRequest("查看邮箱和云盘状态"),
                    toolName = CloudDriveCapabilityBusAdapter.TOOL_STATUS, arguments = JSONObject(),
                    controller = AgentRunController(), grantExpiresAt = System.currentTimeMillis() + 60_000L,
                    inputSchema = hosts.schema(CloudDriveCapabilityBusAdapter.TOOL_STATUS),
                    toolDescriptor = hosts.descriptor(CloudDriveCapabilityBusAdapter.TOOL_STATUS),
                    toolHostId = hosts.hostId(CloudDriveCapabilityBusAdapter.TOOL_STATUS),
                ),
            )
        }

        // McpCliBridgeHandler serves `mcp list`, `mcp status`, `mcp bus`, and rejects unknown actions
        val cliHandler = UnifiedCapabilityBusRegistry.cliBridgeHandler(registry)
        assertEquals("mcp", cliHandler.namespace)
        assertEquals(setOf("list", "status", "bus"), cliHandler.commands().map { it.action }.toSet())

        val listResp = cliHandler.handle(CliBridgeRequest(namespace = "mcp", action = "list"))
        assertTrue(listResp.ok)
        assertEquals(2, JSONObject(listResp.payloadJson).getInt("count"))

        val statusResp = cliHandler.handle(CliBridgeRequest(namespace = "mcp", action = "status"))
        assertTrue(statusResp.ok)
        val statusJson = JSONObject(statusResp.payloadJson)
        assertEquals(2, statusJson.getInt("total"))
        assertEquals(1, statusJson.getInt("ready"))
        assertEquals(1, statusJson.getInt("needs_auth"))

        val singleStatus = cliHandler.handle(CliBridgeRequest(namespace = "mcp", action = "status", args = mapOf("id" to "mcp-http-1")))
        assertTrue(singleStatus.ok)
        assertEquals("mcp:mcp-http-1", JSONObject(singleStatus.payloadJson).getString("registration_id"))

        val missingStatus = cliHandler.handle(CliBridgeRequest(namespace = "mcp", action = "status", args = mapOf("id" to "missing")))
        assertFalse(missingStatus.ok)
        assertEquals(CliBridgeResponse.EXIT_NOT_FOUND, missingStatus.exitCode)

        val busResp = cliHandler.handle(CliBridgeRequest(namespace = "mcp", action = "bus"))
        assertTrue(busResp.ok)
        val busJson = JSONObject(busResp.payloadJson)
        assertEquals(registrations.size, busJson.getInt("count"))
        assertEquals(1, busJson.getJSONObject("by_kind").getInt("mail"))
        assertEquals(1, busJson.getJSONObject("by_kind").getInt("cloud_drive"))
        assertEquals(1, busJson.getJSONObject("by_kind").getInt("plugin2"))

        // ConnectorTool resolves saved credentials via UnifiedSecretCustodian without failing lookup
        assertNotNull(custodian.readConnectorToken(connectorConfigs.load().single { it.id == "saved-ws-1" }))
        assertEquals("saved-ws-1", custodian.connectorConfigStore().load().single().id)
        // Sanity-verify ConnectorTool accepts explicit custodian overload
        val badProtocol = runCatching {
            ConnectorTool.execute(context, JSONObject().put("action", "probe").put("protocol", "unsupported"), custodian)
        }.exceptionOrNull()
        assertTrue(badProtocol is IllegalArgumentException)
    }

    @Test
    @Suppress("DEPRECATION")
    fun mcpExecutionProcessPrefersUbuntu2404PrimaryWithLegacyDebianCompatFallback() {
        val ubuntuSetting = McpServerSetting(
            id = "mcp-ubuntu",
            name = "Ubuntu MCP",
            url = "",
            transportType = McpTransportType.STDIO,
            executionTarget = McpExecutionProcess.TARGET_UBUNTU,
            linuxBackend = "proot",
            workingDirectory = "/workspace",
        )
        validateMcpExecutionBinding(ubuntuSetting)

        val ubuntuRoot = LinuxEnvironmentPaths.sharedUbuntuRootfsDir(context)
        val legacyDebianRoot = File(
            LinuxEnvironmentPaths.legacyEnvironmentDir(context, LinuxDistribution.DEBIAN, LinuxExecutionBackend.PROOT),
            "rootfs",
        )
        try {
            ubuntuRoot.deleteRecursively()
            legacyDebianRoot.deleteRecursively()

            // When only legacy Debian rootfs is ready and target is legacy "debian", fall back cleanly to DEBIAN.
            legacyDebianRoot.mkdirs()
            File(legacyDebianRoot, LinuxEnvironmentPaths.READY_MARKER).writeText("ready\n")
            File(legacyDebianRoot, LinuxEnvironmentPaths.COMMON_TOOLS_MARKER).writeText(
                "toolset=${LinuxEnvironmentPaths.TOOLSET_REVISION}\n" +
                    "debian_toolset=${LinuxEnvironmentPaths.DEBIAN_TOOLSET_REVISION}\n",
            )
            val (fallbackDistro, fallbackDir) = McpExecutionProcess.resolveLinuxDistribution(
                context,
                McpExecutionTarget.DEBIAN,
                LinuxExecutionBackend.PROOT,
            )
            assertEquals(LinuxDistribution.DEBIAN, fallbackDistro)
            assertEquals(legacyDebianRoot.absolutePath, fallbackDir.absolutePath)

            // Once Ubuntu 24.04 rootfs is ready, even legacy "debian" bindings promote to UBUNTU primary.
            ubuntuRoot.mkdirs()
            File(ubuntuRoot, LinuxEnvironmentPaths.READY_MARKER).writeText("ready\n")
            File(ubuntuRoot, LinuxEnvironmentPaths.COMMON_TOOLS_MARKER).writeText(
                "toolset=${LinuxEnvironmentPaths.TOOLSET_REVISION}\n" +
                    "ubuntu_toolset=${LinuxEnvironmentPaths.UBUNTU_TOOLSET_REVISION}\n",
            )
            val (primaryDistro, primaryDir) = McpExecutionProcess.resolveLinuxDistribution(
                context,
                McpExecutionTarget.DEBIAN,
                LinuxExecutionBackend.PROOT,
            )
            assertEquals(LinuxDistribution.UBUNTU, primaryDistro)
            assertEquals(ubuntuRoot.absolutePath, primaryDir.absolutePath)
        } finally {
            ubuntuRoot.deleteRecursively()
            legacyDebianRoot.deleteRecursively()
        }
    }

    private fun runRequest(prompt: String) = AgentRuntimeWire.RunRequest(
        runId = "unified-bus-test",
        prompt = prompt,
        config = ModelConfig(
            baseUrl = "https://fixture.invalid",
            apiKey = "fixture",
            model = "fixture",
            systemPrompt = "",
        ),
        images = emptyList(),
    )
}
