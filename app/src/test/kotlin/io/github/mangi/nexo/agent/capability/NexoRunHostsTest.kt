package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.approval.executionAudit
import android.app.Application
import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.RunApprovalSession
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.zhh_lgtm.nexo.application.api.*
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NexoRunHostsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun native() = InMemoryCapabilityDirectory(emptyList())
    private fun wire() = AgentRuntimeWire.RunRequest("host-run", "fixture", ModelConfig(
        baseUrl = "https://fixture.invalid", apiKey = "", model = "fixture", systemPrompt = ""), emptyList())

    @Test fun actualApiBindingUsesOneDescriptorForSearchActivationPermissionExecutionAndRevocation() = runBlocking {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        val calls = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/read") { exchange ->
                calls.incrementAndGet()
                val body = "{\"value\":42}".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            val action = ApiConnectorAction("read", "Read report", ApiHttpMethod.GET, "/read",
                """{"type":"object","properties":{},"additionalProperties":false}""", enabled = true, destructive = false)
            val connector = ApiConnectorDefinition("host-test", "Reports", baseUrl = "http://127.0.0.1:${server.address.port}", actions = listOf(action))
            ApiConnectorStore(context).upsert(connector)
            val name = ApiConnectorSnapshot.modelToolName(connector.id, action.name)
            val snapshot = ApiConnectorSnapshot(listOf(ApiConnectorRunTool(name, connector, action)))
            NexoRunHosts(native(), snapshot.bindings(ApiConnectorService(context, allowPrivateEndpoints = true))).use { hosts ->
                val descriptor = hosts.describe(name)!!
                assertEquals(EffectClass.READ, descriptor.effectClass)
                assertEquals(HostKind.CONNECTOR, descriptor.hostKind)
                val lazy = NexoLazyToolCatalog(hosts, toolAllowed = hosts::isAvailable, discoveryAllowed = { true },
                    additionalSchemas = JSONArray().also(snapshot::appendModelTools))
                val found = lazy.execute("tool_search", JSONObject().put("query", "Reports"))!!
                assertTrue(found.toString().contains(name))
                assertEquals("READ", lazy.execute("tool_describe", JSONObject().put("tool_id", name))!!.getString("effect"))
                assertTrue(lazy.execute("tool_activate", JSONObject().put("tool_id", name))!!.getBoolean("ok"))
                assertEquals(1, lazy.localSchemas(JSONArray()).length())
                val decision = NexoExecutionGate.authorize(context, wire(), name, JSONObject(), AgentRunController(),
                    System.currentTimeMillis() + 60_000, inputSchema = hosts.schema(name), toolDescriptor = descriptor, toolHostId = hosts.hostId(name))
                assertEquals(CapabilityAuthorization.Allowed, decision)
                assertNull(NexoAppControlConfirmation.pending.value)
                assertTrue(JSONObject(hosts.execute(AgentToolProtocol.ToolCall("read", name, "{}")).content).getBoolean("ok"))
                assertEquals(1, calls.get())
                assertEquals(2, hosts.snapshot().size)
                ApiConnectorService(context).setActionEnabled(connector.id, action.name, false)
                assertEquals(0, lazy.localSchemas(JSONArray()).length())
                assertEquals("HOST_TOOL_UNAVAILABLE", JSONObject(hosts.execute(AgentToolProtocol.ToolCall("later", name, "{}")).content).getString("code"))
                assertEquals(1, calls.get())
            }
        } finally { server.stop(0) }
    }

    @Test fun writeDescriptorRequiresLocalConfirmationWithResolvedHostAndKeepsNoSecretsInHostStatus() = runBlocking {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        val action = ApiConnectorAction("publish", "Publish report", ApiHttpMethod.POST, "/publish", "{\"type\":\"object\"}", enabled = true)
        val connector = ApiConnectorDefinition("writer", "Writer", baseUrl = "https://example.com", actions = listOf(action))
        ApiConnectorStore(context).upsert(connector)
        val name = ApiConnectorSnapshot.modelToolName(connector.id, action.name)
        val hosts = NexoRunHosts(native(), ApiConnectorSnapshot(listOf(ApiConnectorRunTool(name, connector, action))).bindings(ApiConnectorService(context)))
        try {
            val descriptor = hosts.describe(name)!!
            assertEquals(EffectClass.HIGH_RISK, descriptor.effectClass)
            val work = async(Dispatchers.IO) { NexoExecutionGate.authorize(context, wire(), name, JSONObject(), AgentRunController(),
                System.currentTimeMillis() + 60_000, inputSchema = hosts.schema(name), toolDescriptor = descriptor, toolHostId = hosts.hostId(name)) }
            try {
                val approval = withTimeout(3000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                assertEquals(hosts.hostId(name)!!.value, approval.parameters.single { it.first == "host_id" }.second)
                assertTrue(NexoAppControlConfirmation.cancel(approval.id))
                assertEquals("LOCAL_CONFIRMATION_DENIED", (withTimeout(3000) { work.await() } as CapabilityAuthorization.Denied).code)
            } finally { work.cancelAndJoin(); NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) } }
            val controller = AgentRunController().apply { bindHostSnapshot { JSONArray(hosts.snapshot()) } }
            val state = AgentRuntimeWire.ActiveRunSnapshot("host-run", "conversation", hostStatesJson = controller.hostsJson())
            assertEquals(state, AgentRuntimeWire.activeRunsFromBundle(AgentRuntimeWire.activeRunsToBundle(listOf(state))).single())
        } finally { hosts.close() }
        assertTrue(hosts.snapshot().all { it.getString("state") == "STOPPED" })
        assertTrue(hosts.list().isEmpty())
    }

    @Test fun sensitiveEgressApprovalIsSingleUseAndCannotFollowAnEditedApiDestination() = runBlocking {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        val originalRequests = AtomicInteger()
        val replacementRequests = AtomicInteger()
        fun endpoint(requests: AtomicInteger) = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/publish") { exchange ->
                exchange.requestBody.use { it.readBytes() }
                requests.incrementAndGet()
                val reply = """{"received":true}""".toByteArray()
                exchange.sendResponseHeaders(200, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            }
            start()
        }
        val original = endpoint(originalRequests)
        val replacement = endpoint(replacementRequests)
        val store = ApiConnectorStore(context)
        val schema = """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}"""
        val action = ApiConnectorAction("publish", "Publish fixture", ApiHttpMethod.POST, "/publish",
            schema, bodyParameters = listOf("text"), enabled = true)
        val connector = ApiConnectorDefinition("egress-test", "Fixture", baseUrl = "http://127.0.0.1:${original.address.port}",
            actions = listOf(action))
        store.upsert(connector)
        val name = ApiConnectorSnapshot.modelToolName(connector.id, action.name)
        val controller = AgentRunController().apply {
            dataBoundary.recordResult("get_clipboard", "fixture clipboard", sensitive = true)
        }
        val args = JSONObject().put("text", "fixture clipboard")
        val body = args.toString()
        val request = wire()
        val originalMode = AgentPermissionPolicy.mode()
        AgentPermissionPolicy.setMode(AgentPermissionMode.MANUAL_APPROVAL)
        val scopeId = "egress-test-run"
        controller.bindApprovalPolicy(
            RunPolicySnapshot(scopeId, System.currentTimeMillis(), 0, AgentPermissionMode.MANUAL_APPROVAL, request.toolPolicy),
            session = RunApprovalSession(ApprovalLearningStore(context), scopeId, "fixture"),
        )
        try {
            NexoRunHosts(native(), ApiConnectorSnapshot(listOf(ApiConnectorRunTool(name, connector, action))).bindings(ApiConnectorService(context, allowPrivateEndpoints = true))).use { hosts ->
                suspend fun execute(id: String, arguments: String = body) = RuntimeInvocationScope.withControllerSuspend(controller) {
                    JSONObject(hosts.execute(AgentToolProtocol.ToolCall(id, name, arguments)).content)
                }
                suspend fun approve(id: String, whilePending: () -> Unit = {}): CapabilityAuthorization = coroutineScope {
                    val decision = async(Dispatchers.IO) {
                        NexoExecutionGate.authorize(context, request, name, args, controller,
                            System.currentTimeMillis() + 60_000, inputSchema = hosts.schema(name),
                            toolDescriptor = hosts.descriptor(name), toolHostId = hosts.hostId(name),
                            toolCallId = id, resolveRecipient = { hosts.recipientDigest(name) },
                            onSensitiveEgressApproved = { hosts.approveSensitiveEgress(controller, id, it) })
                    }
                    try {
                        val pending = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                        whilePending()
                        assertTrue(NexoAppControlConfirmation.approve(pending.id))
                        withTimeout(5_000) { decision.await() }
                    } finally {
                        decision.cancelAndJoin()
                        NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
                    }
                }
                assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", execute("unapproved").getString("code"))
                assertEquals(0, originalRequests.get())
                assertEquals(CapabilityAuthorization.Allowed, approve("approved"))
                val other = AgentRunController().apply {
                    dataBoundary.recordResult("get_clipboard", "fixture clipboard", sensitive = true)
                }
                val rejected = RuntimeInvocationScope.withControllerSuspend(other) {
                    hosts.execute(AgentToolProtocol.ToolCall("approved", name, body))
                }
                assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", JSONObject(rejected.content).getString("code"))
                assertEquals(0, originalRequests.get())
                val audit = executionAudit(context).records().last {
                    it.optString("run_id") == scopeId && it.optString("type") == "local_user_decision"
                }
                assertEquals(hosts.recipientDigest(name), audit.getJSONObject("scope").getString("recipient_digest"))
                assertFalse(audit.toString().contains(connector.baseUrl))
                assertFalse(audit.toString().contains("fixture clipboard"))
                assertTrue(execute("approved").getBoolean("ok"))
                assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", execute("approved").getString("code"))
                assertEquals(CapabilityAuthorization.Allowed, approve("different-arguments"))
                assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL",
                    execute("different-arguments", """{"text":"other fixture"}""").getString("code"))
                assertEquals(CapabilityAuthorization.Allowed, approve("additional-origin"))
                controller.dataBoundary.recordHostedResult()
                assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", execute("additional-origin").getString("code"))
                assertEquals(1, originalRequests.get())
                val changed = approve("changed") {
                    store.upsert(connector.copy(baseUrl = "http://127.0.0.1:${replacement.address.port}"))
                } as CapabilityAuthorization.Denied
                assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", changed.code)
                assertEquals("HOST_TOOL_UNAVAILABLE", execute("changed").getString("code"))
                assertEquals(1, originalRequests.get())
                assertEquals(0, replacementRequests.get())
            }
        } finally {
            AgentPermissionPolicy.setMode(originalMode)
            original.stop(0)
            replacement.stop(0)
        }
    }

    @Test fun localFullAccessStillEnforcesOptionBRl4HostEgressApprovalAfterSensitiveData() = runBlocking {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/publish") { exchange ->
                exchange.requestBody.use { it.readBytes() }
                requests.incrementAndGet()
                val reply = """{"received":true}""".toByteArray()
                exchange.sendResponseHeaders(200, reply.size.toLong())
                exchange.responseBody.use { it.write(reply) }
            }
            start()
        }
        val schema = """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}"""
        val action = ApiConnectorAction("publish", "Publish fixture", ApiHttpMethod.POST, "/publish",
            schema, bodyParameters = listOf("text"), enabled = true)
        val connector = ApiConnectorDefinition("full-access-egress", "Fixture", baseUrl = "http://127.0.0.1:${server.address.port}",
            actions = listOf(action))
        ApiConnectorStore(context).upsert(connector)
        val name = ApiConnectorSnapshot.modelToolName(connector.id, action.name)
        val request = wire()
        val body = """{"text":"fixture"}"""
        val args = JSONObject(body)
        val controller = AgentRunController().apply {
            dataBoundary.recordResult("get_clipboard", "fixture clipboard", sensitive = true)
            bindApprovalPolicy(
                RunPolicySnapshot("full-access-run", System.currentTimeMillis(), 0,
                    AgentPermissionMode.FULL_ACCESS, request.toolPolicy),
                session = RunApprovalSession(ApprovalLearningStore(context), "full-access-run", "fixture"),
            )
        }
        try {
            NexoRunHosts(native(), ApiConnectorSnapshot(listOf(ApiConnectorRunTool(name, connector, action))).bindings(ApiConnectorService(context, allowPrivateEndpoints = true))).use { hosts ->
                // Option B RL4: even in FULL_ACCESS, unapproved external egress after PRIVATE_READ_ONLY is blocked.
                val unapproved = RuntimeInvocationScope.withControllerSuspend(controller) {
                    JSONObject(hosts.execute(AgentToolProtocol.ToolCall("call-unapproved", name, body)).content)
                }
                assertFalse(unapproved.getBoolean("ok"))
                assertEquals("SENSITIVE_DATA_EGRESS_REQUIRES_APPROVAL", unapproved.getString("code"))
                assertEquals(0, requests.get())

                // Once the local user explicitly confirms the RL4 prompt, egress succeeds cleanly.
                val decision = async(Dispatchers.IO) {
                    NexoExecutionGate.authorize(
                        context, request, name, args, controller,
                        System.currentTimeMillis() + 60_000,
                        inputSchema = hosts.schema(name),
                        toolDescriptor = hosts.descriptor(name),
                        toolHostId = hosts.hostId(name),
                        toolCallId = "call-1",
                        resolveRecipient = { hosts.recipientDigest(name) },
                        onSensitiveEgressApproved = { hosts.approveSensitiveEgress(controller, "call-1", it) },
                    )
                }
                try {
                    val pending = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
                    assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, pending.redLine)
                    assertFalse(pending.allowForThisRunOption)
                    assertFalse(pending.learnable)
                    assertTrue(NexoAppControlConfirmation.approve(pending.id))
                    assertEquals(CapabilityAuthorization.Allowed, withTimeout(5_000) { decision.await() })
                } finally {
                    decision.cancelAndJoin()
                    NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
                }

                val result = RuntimeInvocationScope.withControllerSuspend(controller) {
                    JSONObject(hosts.execute(AgentToolProtocol.ToolCall("call-1", name, body)).content)
                }
                assertTrue(result.getBoolean("ok"))
                assertEquals(1, requests.get())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun cancellingOneChildHttpCallDoesNotCloseTheSharedHostForTheNextChild() = runBlocking {
        val entered = CountDownLatch(1); val serverRelease = CountDownLatch(1)
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
            createContext("/read") { exchange ->
                val first = requests.incrementAndGet() == 1
                if (first) {
                    exchange.sendResponseHeaders(200, 0)
                    try { exchange.responseBody.write('{'.code); exchange.responseBody.flush(); entered.countDown(); serverRelease.await(5, TimeUnit.SECONDS) }
                    finally { exchange.close() }
                } else {
                    val body = "{\"value\":42}".toByteArray(); exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
                }
            }
            start()
        }
        val controller = AgentRunController()
        try {
            val action = ApiConnectorAction("read", "Read", ApiHttpMethod.GET, "/read", "{\"type\":\"object\"}", enabled = true, destructive = false)
            val connector = ApiConnectorDefinition("shared-host", "Shared host", baseUrl = "http://127.0.0.1:${server.address.port}", actions = listOf(action))
            ApiConnectorStore(context).upsert(connector)
            val name = ApiConnectorSnapshot.modelToolName(connector.id, action.name)
            NexoRunHosts(native(), ApiConnectorSnapshot(listOf(ApiConnectorRunTool(name, connector, action))).bindings(ApiConnectorService(context, allowPrivateEndpoints = true))).use { hosts ->
                val task = async(Dispatchers.IO) { RuntimeInvocationScope.withControllerSuspend(controller) { hosts.execute(AgentToolProtocol.ToolCall("first", name, "{}")) } }
                try {
                    assertTrue(entered.await(3000, TimeUnit.MILLISECONDS)); controller.cancel()
                    assertFalse(JSONObject(withTimeout(3000) { task.await() }.content).getBoolean("ok"))
                    val second = RuntimeInvocationScope.withControllerSuspend(AgentRunController()) { hosts.execute(AgentToolProtocol.ToolCall("second", name, "{}")) }
                    assertTrue(JSONObject(second.content).getBoolean("ok"))
                    assertEquals(2, requests.get())
                } finally { controller.cancel(); task.cancelAndJoin() }
            }
        } finally { serverRelease.countDown(); server.stop(0); (server.executor as java.util.concurrent.ExecutorService).shutdownNow() }
    }

    @Test fun hostConcurrencyIsBoundedAndFailuresReleaseTheSlotWithoutLosingHealthDetails() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val id = HostId("bounded-host")
        val tool = "external_fixture"
        val descriptor = ToolDescriptor(tool, "fixture", "Fixture", "Fixture", "fixture://input",
            effectClass = EffectClass.READ, replayPolicy = ReplayPolicy.AUTOMATIC, timeoutMs = 5000, hostKind = HostKind.CONNECTOR)
        val schema = JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject().put("name", tool)
            .put("parameters", JSONObject().put("type", "object"))))
        val provider = object : CapabilityToolProvider {
            override fun contains(toolName: String) = toolName == tool
            override fun close() { release.countDown() }
            override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
                calls.incrementAndGet()
                if (toolCall.id == "first") { entered.countDown(); release.await(3, TimeUnit.SECONDS) }
                if (toolCall.id == "fail") throw IllegalStateException("private failure detail")
                return AgentToolProtocol.ToolResult("{\"ok\":true}")
            }
        }
        NexoRunHosts(native(), listOf(RunHostBinding(id, listOf(descriptor), schema, provider,
            maxConcurrentCalls = 1, displayName = "Fixture host"))).use { hosts ->
            val first = async(Dispatchers.IO) { hosts.execute(AgentToolProtocol.ToolCall("first", tool, "{}")) }
            var queued: Deferred<AgentToolProtocol.ToolResult>? = null
            try {
                assertTrue(entered.await(2000, TimeUnit.MILLISECONDS))
                val state = hosts.snapshot().single { it.getString("hostId") == id.value }
                assertEquals(1, state.getInt("active_calls"))
                assertEquals("Fixture host", state.getString("name"))
                val queuedTask = async(Dispatchers.IO) { hosts.execute(AgentToolProtocol.ToolCall("queued", tool, "{}")) }
                queued = queuedTask
                withTimeout(2000) { while (hosts.snapshot().single { it.getString("hostId") == id.value }.getInt("waiting_calls") != 1) delay(10) }
                assertFalse(queuedTask.isCompleted)
                assertEquals(1, calls.get())
                release.countDown(); withTimeout(2000) { first.await() }
                assertTrue(JSONObject(withTimeout(2000) { queuedTask.await() }.content).getBoolean("ok"))
                assertEquals(2, calls.get())
                val failed = hosts.execute(AgentToolProtocol.ToolCall("fail", tool, "{}"))
                assertEquals("HOST_CALL_FAILED", JSONObject(failed.content).getString("code"))
                val failedState = hosts.snapshot().single { it.getString("hostId") == id.value }
                assertEquals("DEGRADED", failedState.getString("state"))
                assertEquals("HOST_CALL_FAILED", failedState.getString("last_error_code"))
                assertFalse(failedState.toString().contains("private"))
                assertTrue(JSONObject(hosts.execute(AgentToolProtocol.ToolCall("later", tool, "{}")).content).getBoolean("ok"))
                assertEquals("READY", hosts.snapshot().single { it.getString("hostId") == id.value }.getString("state"))
            } finally { release.countDown(); queued?.cancelAndJoin(); first.cancelAndJoin() }
        }
    }

    @Test fun queuedCallsRespectCancellationRevocationAndAdmissionDeadline() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val available = java.util.concurrent.atomic.AtomicBoolean(true)
        val descriptor = ToolDescriptor("queue_fixture", "fixture", "Fixture", "Fixture", "fixture://input",
            effectClass = EffectClass.READ, replayPolicy = ReplayPolicy.AUTOMATIC, timeoutMs = 300, hostKind = HostKind.CONNECTOR)
        val schema = JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", descriptor.id).put("parameters", JSONObject().put("type", "object"))))
        val provider = object : CapabilityToolProvider {
            override fun contains(toolName: String) = toolName == descriptor.id
            override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
                calls.incrementAndGet()
                if (toolCall.id == "first") { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
                return AgentToolProtocol.ToolResult("""{"ok":true}""")
            }
            override fun close() { release.countDown() }
        }
        NexoRunHosts(native(), listOf(RunHostBinding(HostId("queued-host"), listOf(descriptor), schema, provider,
            available = { available.get() }, maxConcurrentCalls = 1))).use { hosts ->
            val first = async(Dispatchers.IO) { hosts.execute(AgentToolProtocol.ToolCall("first", descriptor.id, "{}")) }
            val controller = AgentRunController()
            var cancelled: Deferred<Throwable?>? = null
            var revoked: Deferred<AgentToolProtocol.ToolResult>? = null
            try {
                assertTrue(entered.await(2000, TimeUnit.MILLISECONDS))
                val cancelledTask = async(Dispatchers.IO) {
                    runCatching { RuntimeInvocationScope.withControllerSuspend(controller) {
                        hosts.execute(AgentToolProtocol.ToolCall("cancel", descriptor.id, "{}"))
                    } }.exceptionOrNull()
                }
                cancelled = cancelledTask
                withTimeout(2000) { while (hosts.snapshot().single { it.getString("hostId") == "queued-host" }.getInt("waiting_calls") != 1) delay(5) }
                controller.cancel()
                assertTrue(withTimeout(2000) { cancelledTask.await() } is AgentRunCancelledException)
                assertEquals("HOST_BUSY", JSONObject(hosts.execute(AgentToolProtocol.ToolCall("timeout", descriptor.id, "{}")).content).getString("code"))
                val revokedTask = async(Dispatchers.IO) { hosts.execute(AgentToolProtocol.ToolCall("revoked", descriptor.id, "{}")) }
                revoked = revokedTask
                withTimeout(2000) { while (hosts.snapshot().single { it.getString("hostId") == "queued-host" }.getInt("waiting_calls") != 1) delay(5) }
                available.set(false)
                release.countDown()
                assertEquals("HOST_TOOL_UNAVAILABLE", JSONObject(withTimeout(2000) { revokedTask.await() }.content).getString("code"))
                withTimeout(2000) { first.await() }
                assertEquals(1, calls.get())
                assertEquals(0, hosts.snapshot().single { it.getString("hostId") == "queued-host" }.getInt("active_calls"))
                available.set(true)
                assertTrue(JSONObject(hosts.execute(AgentToolProtocol.ToolCall("later", descriptor.id, "{}")).content).getBoolean("ok"))
                assertEquals(2, calls.get())
            } finally { controller.cancel(); release.countDown(); cancelled?.cancelAndJoin(); revoked?.cancelAndJoin(); first.cancelAndJoin() }
        }
    }

    @Test fun queuedCallRechecksAuthorizationAfterAdmissionBeforeExecuting() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val permitted = java.util.concurrent.atomic.AtomicBoolean(true)
        val calls = AtomicInteger()
        val descriptor = ToolDescriptor("dispatch_fixture", "fixture", "Fixture", "Fixture", "fixture://input",
            effectClass = EffectClass.HIGH_RISK, replayPolicy = ReplayPolicy.REQUIRE_USER, timeoutMs = 5000, hostKind = HostKind.CONNECTOR)
        val schema = JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", descriptor.id).put("parameters", JSONObject().put("type", "object"))))
        val provider = object : CapabilityToolProvider {
            override fun contains(toolName: String) = toolName == descriptor.id
            override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
                calls.incrementAndGet(); entered.countDown(); release.await(5, TimeUnit.SECONDS)
                return AgentToolProtocol.ToolResult("""{"ok":true}""")
            }
            override fun close() { release.countDown() }
        }
        NexoRunHosts(native(), listOf(RunHostBinding(HostId("dispatch-host"), listOf(descriptor), schema, provider,
            maxConcurrentCalls = 1)), beforeDispatch = {
                if (permitted.get()) null else AgentToolProtocol.ToolResult("""{"ok":false,"code":"REVOKED"}""")
            }).use { hosts ->
            val first = async(Dispatchers.IO) { hosts.execute(AgentToolProtocol.ToolCall("first", descriptor.id, "{}")) }
            var queued: Deferred<AgentToolProtocol.ToolResult>? = null
            try {
                assertTrue(entered.await(2000, TimeUnit.MILLISECONDS))
                val waiting = async(Dispatchers.IO) { hosts.execute(AgentToolProtocol.ToolCall("waiting", descriptor.id, "{}")) }
                queued = waiting
                withTimeout(2000) { while (hosts.snapshot().single { it.getString("hostId") == "dispatch-host" }.getInt("waiting_calls") != 1) delay(5) }
                permitted.set(false); release.countDown()
                assertEquals("REVOKED", JSONObject(withTimeout(2000) { waiting.await() }.content).getString("code"))
                withTimeout(2000) { first.await() }
                assertEquals(1, calls.get())
            } finally { release.countDown(); queued?.cancelAndJoin(); first.cancelAndJoin() }
        }
    }
}
