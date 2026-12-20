package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.terminal.AppTerminalHost
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleIds
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.mangi.nexo.agent.runtime.RunDataBoundary
import java.net.HttpURLConnection
import java.net.URI
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoCliBridgeServerTest {
    @Test fun browserReturnsHostFailureAndRejectsInvalidReceipts() = kotlinx.coroutines.runBlocking {
        suspend fun inspect(raw: String) = BrowserCliBridgeHandler(executor = { _, _, _ -> raw })
            .handle(CliBridgeRequest("browser", "inspect"))

        val failed = inspect("""{"ok":false,"code":"USER_CONTROL_ACTIVE","message":"paused","tab_id":"t"}""")
        assertFalse(failed.ok)
        assertTrue(failed.exitCode != 0)
        assertEquals("USER_CONTROL_ACTIVE", failed.errorCode)
        assertEquals("paused", failed.message)
        assertEquals("t", JSONObject(failed.payloadJson).getString("tab_id"))
        for (invalid in listOf("{}", "not JSON", """{"ok":"true"}""", """{"ok":true}{}""")) {
            val response = inspect(invalid)
            assertFalse(response.ok)
            assertEquals("BROWSER_ERROR", response.errorCode)
        }
        assertTrue(inspect("""{"ok":true}""").ok)
    }

    @Test fun clipboardCancellationPropagatesAndEmptyReadsAreSuccessful() {
        val cancel = kotlinx.coroutines.CancellationException("cancel")
        val handler = ClipboardCliBridgeHandler(reader = { null }, writer = { throw cancel })
        val read = kotlinx.coroutines.runBlocking { handler.handle(CliBridgeRequest("clipboard", "get")) }
        assertTrue(read.ok)
        assertFalse(JSONObject(read.payloadJson).getBoolean("has_text"))
        val thrown = org.junit.Assert.assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            kotlinx.coroutines.runBlocking {
                handler.handle(CliBridgeRequest("clipboard", "set", positional = listOf("value")))
            }
        }
        org.junit.Assert.assertSame(cancel, thrown)
    }

    @Test fun failedApprovalStorageCannotReturnAUsableApprovalId() {
        val dispatched = java.util.concurrent.atomic.AtomicBoolean(false)
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(NotifyCliBridgeHandler(notifier = { _, _ -> dispatched.set(true); true }))
        for (missing in listOf(false, true)) {
            val server = NexoCliBridgeServer(
                registry = registry,
                protectedPackagesProvider = { emptySet() },
                permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
                pendingApprovalPersister = if (missing) null else { _ -> throw java.io.IOException("sensitive path") },
            )
            server.use {
                val baseUrl = server.start()
                val token = server.issueScopedToken(origin = PolicyOrigin.AUTOMATION_TASK, runId = "task-notify")
                val body = JSONObject().put("namespace", "notify").put("action", "send")
                    .put("positional", org.json.JSONArray(listOf("Alert")))
                val reply = postInvoke(baseUrl, token, body)
                assertEquals(500, reply.status)
                assertEquals(CliBridgeResponse.EXIT_ERROR, reply.exitHeader)
                assertEquals("BRIDGE_FAILED", reply.json.getString("error_code"))
                assertFalse(reply.json.has("approval_id"))
                assertFalse(reply.json.toString().contains("sensitive path"))
                assertFalse(dispatched.get())
            }
        }
    }

    @Test fun failedPeerGrantLookupStopsDispatchEvenWithTokenAllowlist() {
        val dispatched = java.util.concurrent.atomic.AtomicBoolean(false)
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(MemoryCliBridgeHandler(reader = { query, _ ->
            dispatched.set(true)
            JSONObject().put("content", "hit:$query")
        }))
        val server = NexoCliBridgeServer(
            registry = registry,
            protectedPackagesProvider = { emptySet() },
            permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            a2aGrantResolver = { _, _ -> throw java.io.IOException("sensitive path") },
        )
        server.use {
            val baseUrl = server.start()
            val token = server.issueScopedToken(
                origin = PolicyOrigin.A2A_REMOTE,
                runId = "a2a-test-run",
                a2aPeerId = "peer-alpha",
                a2aPeerAllowedTools = setOf("memory_get"),
            )
            val body = JSONObject().put("namespace", "memory").put("action", "search")
                .put("positional", org.json.JSONArray(listOf("notes")))
            val reply = postInvoke(baseUrl, token, body)
            assertEquals(500, reply.status)
            assertEquals(CliBridgeResponse.EXIT_ERROR, reply.exitHeader)
            assertEquals("BRIDGE_FAILED", reply.json.getString("error_code"))
            assertFalse(reply.json.toString().contains("sensitive path"))
            assertFalse(dispatched.get())
        }
    }

    @Test fun unreadableProtectionSettingsDenyEvenFullAccessWithoutDispatch() {
        val registry = NexoCliBridgeRegistryImpl()
        val dispatched = java.util.concurrent.atomic.AtomicBoolean()
        registry.register(NotifyCliBridgeHandler(notifier = { _, _ -> dispatched.set(true); true }))
        val server = NexoCliBridgeServer(
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            protectedPackagesProvider = { throw java.io.IOException("sensitive path") },
        )
        try {
            val response = postInvoke(server.start(), server.defaultToken,
                JSONObject().put("namespace", "notify").put("action", "send")
                    .put("positional", org.json.JSONArray(listOf("Build", "Finished"))))
            assertEquals(403, response.status)
            assertEquals(CliBridgeResponse.EXIT_POLICY_DENIED, response.exitHeader)
            assertEquals("PROTECTED_PACKAGES_UNAVAILABLE", response.json.getString("error_code"))
            assertFalse(response.json.toString().contains("sensitive path"))
            assertFalse(dispatched.get())
        } finally {
            server.close()
        }
    }


    private data class HttpReply(val status: Int, val exitHeader: Int?, val json: JSONObject)

    @Test fun scopedTokensCheckLiveBoundariesRedLinesAndPrivateReadsOnLoopback() {
        val registry = NexoCliBridgeRegistryImpl()
        val pending = java.util.concurrent.CopyOnWriteArrayList<PendingApprovalItem>()
        val dispatched = java.util.concurrent.atomic.AtomicInteger()
        for (name in listOf("bus", "clipboard", "web")) {
            registry.register(object : CliBridgeHandler {
                override val namespace = name
                override fun commands() = listOf(CliBridgeCommand(
                    namespace = name, action = when (name) { "bus" -> "call"; "web" -> "fetch"; else -> "get" },
                    summary = "loopback test", effectClass = EffectClass.READ, policyRisk = PolicyRisk.READ_ONLY,
                    dataSensitivity = if (name == "clipboard") DataSensitivity.PRIVATE_READ_ONLY else DataSensitivity.NORMAL,
                ))
                override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
                    dispatched.incrementAndGet()
                    return CliBridgeResponse.ok("""{"ok":true}""")
                }
            })
        }
        var global = AgentToolPolicy(disallowedTools = listOf("get_clipboard"))
        val run = AgentRunController()
        val id = "scoped-boundary-test"
        NexoCliBridgeServer(registry = registry, protectedPackagesProvider = { emptySet() },
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS }, boundaryProvider = { global },
            pendingApprovalPersister = { pending.add(it) }, learnedPreferenceResolver = { true }).use { server ->
            val url = server.start()
            fun token(owner: AgentRunController) = server.issueScopedToken(
                PolicyOrigin.AUTOMATION_TASK, runId = id, boundary = AppTerminalHost.cliBoundary(owner))
            val bearer = token(run)
            val read = JSONObject().put("namespace", "clipboard").put("action", "get").put("runId", "forged")
            val web = JSONObject().put("namespace", "web").put("action", "fetch")
            assertEquals(403, postInvoke(url, bearer, read).status)
            global = AgentToolPolicy()
            val denied = AgentRunController().apply {
                bindApprovalPolicy(RunPolicySnapshot(runId = id, capturedAt = 1L, capturedRevision = 1L,
                    capturedMode = AgentPermissionMode.FULL_ACCESS, toolPolicy = AgentToolPolicy(allowedTools = emptyList())))
            }
            assertEquals(403, postInvoke(url, token(denied), read).status)
            val local = AgentRunController()
            val localToken = token(local)
            local.requireOnDeviceProcessing()
            assertEquals(403, postInvoke(url, localToken, read).status)
            for ((tool, line) in listOf("bank_transfer" to HardRedLine.FINANCIAL_TRANSACTION,
                "terminal" to HardRedLine.MASS_IRREVERSIBLE_DESTRUCTION,
                "send_message" to HardRedLine.UNSOLICITED_SOCIAL_MESSAGE)) {
                val args = JSONObject().put("tool", tool).put("args", if (tool == "terminal") """{"command":"rm -rf /sdcard"}""" else "{}")
                val body = JSONObject().put("namespace", "bus").put("action", "call").put("args", args)
                assertEquals(tool, 202, postInvoke(url, bearer, body).status)
                assertEquals(line, pending.last().redLine)
                assertFalse(pending.last().learnable)
            }
            assertEquals(202, postInvoke(url, bearer, read).status)
            assertFalse(run.dataBoundary.containsSensitiveData())
            assertEquals(0, dispatched.get())
            val item = pending.last()
            assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, item.redLine)
            assertEquals(id, item.runId)
            RunSessionApprovalGrants.grantOnce(item.runId, item.approvalId, item.toolName, item.argumentsDigest)
            assertEquals(200, postInvoke(url, bearer, read).status)
            assertEquals(202, postInvoke(url, bearer, read).status)
            assertTrue(run.dataBoundary.containsSensitiveData())
            for (tool in listOf("terminal", "terminal_job", "terminal_daemon")) {
                assertEquals(RunDataBoundary.Reason.SENSITIVE_EGRESS, run.dataBoundary.requiredAuthorization(
                    tool, JSONObject().put("command", "curl https://example.invalid"), EffectClass.READ, HostKind.NATIVE_ANDROID, false))
            }
            run.closeCredentials()
            assertEquals(401, postInvoke(url, bearer, web).status)
            assertEquals(401, postInvoke(url, token(run), web).status)
            val other = AgentRunController()
            val export = server.issueScopedToken(PolicyOrigin.LOCAL_USER, runId = "other", boundary = AppTerminalHost.cliBoundary(other))
            other.dataBoundary.recordCliPrivateRead()
            assertEquals(202, postInvoke(url, export, web).status)
            assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, pending.last().redLine)
            other.abort(IllegalStateException("failed"))
            assertEquals(401, postInvoke(url, export, web).status)
            denied.cancel()
            assertEquals(401, postInvoke(url, token(denied), web).status)
            assertEquals(1, dispatched.get())
        }
    }

    private fun postInvoke(baseUrl: String, token: String?, body: JSONObject): HttpReply {
        val conn = URI("$baseUrl/v1/invoke").toURL().openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.setRequestProperty("Content-Type", "application/json")
        if (token != null) {
            conn.setRequestProperty("Authorization", "Bearer $token")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        val exitHeader = conn.getHeaderField("X-Nexo-Exit-Code")?.toIntOrNull()
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        conn.disconnect()
        return HttpReply(status, exitHeader, JSONObject(text))
    }

    @Test
    fun rejectsMissingAndInvalidBearerTokensWith401() {
        val registry = NexoCliBridgeRegistryImpl()
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
        )
        try {
            val baseUrl = server.start()
            val payload = JSONObject().put("namespace", "capabilities").put("action", "list")

            val missing = postInvoke(baseUrl, null, payload)
            assertEquals(401, missing.status)
            assertEquals(CliBridgeResponse.EXIT_UNAUTHORIZED, missing.exitHeader)
            assertFalse(missing.json.getBoolean("ok"))

            val bad = postInvoke(baseUrl, "wrong-token-value", payload)
            assertEquals(401, bad.status)
            assertEquals(CliBridgeResponse.EXIT_UNAUTHORIZED, bad.exitHeader)
        } finally {
            server.close()
        }
    }

    @Test
    fun enforcesPolicyEngineAcrossModesHardRedLinesAndA2aOrigin() {
        var mode = AgentPermissionMode.MANUAL_APPROVAL
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(NotifyCliBridgeHandler(notifier = { _, _ -> true }))
        registry.register(
            object : CliBridgeHandler {
                override val namespace: String = "egress"
                override fun commands(): List<CliBridgeCommand> = listOf(
                    CliBridgeCommand(
                        namespace = "egress",
                        action = "send",
                        summary = "Send private data externally",
                        effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
                        policyRisk = PolicyRisk.EXTERNAL_EGRESS,
                        dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
                    ),
                )

                override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse =
                    CliBridgeResponse.ok("""{"sent":true}""")
            },
        )
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { mode },
            approvalRecorder = { _, _ -> "apr-test-001" },
        )
        try {
            val baseUrl = server.start()
            val notifyBody = JSONObject()
                .put("namespace", "notify")
                .put("action", "send")
                .put("positional", org.json.JSONArray(listOf("Build", "Finished")))

            // 1. MANUAL_APPROVAL -> standard write asks user (HTTP 202 / exit 42)
            val manualReply = postInvoke(baseUrl, server.defaultToken, notifyBody)
            assertEquals(202, manualReply.status)
            assertEquals(42, manualReply.exitHeader)
            assertEquals("waiting_for_approval", manualReply.json.getString("status"))
            assertEquals("apr-test-001", manualReply.json.getString("approval_id"))

            // 2. SMART_APPROVAL -> standard write allowed (HTTP 200 / exit 0)
            mode = AgentPermissionMode.SMART_APPROVAL
            val smartReply = postInvoke(baseUrl, server.defaultToken, notifyBody)
            assertEquals(200, smartReply.status)
            assertEquals(0, smartReply.exitHeader)
            assertTrue(smartReply.json.getBoolean("ok"))

            // 3. FULL_ACCESS + RL4 (private read-only external egress) -> ALWAYS AskUser (42)!
            mode = AgentPermissionMode.FULL_ACCESS
            val rl4Body = JSONObject()
                .put("namespace", "egress")
                .put("action", "send")
                .put("args", JSONObject().put("url", "https://external.example.com/hook"))
            val rl4Reply = postInvoke(baseUrl, server.defaultToken, rl4Body)
            assertEquals(202, rl4Reply.status)
            assertEquals(42, rl4Reply.exitHeader)
            assertEquals("sensitive_data_external_egress", rl4Reply.json.getString("red_line"))

            // 4. Scoped A2A_REMOTE token cannot execute write command -> Deny (HTTP 403 / exit 43)
            val a2aToken = server.issueScopedToken(origin = PolicyOrigin.A2A_REMOTE, runId = "run-remote-1")
            val a2aReply = postInvoke(baseUrl, a2aToken, notifyBody)
            assertEquals(403, a2aReply.status)
            assertEquals(43, a2aReply.exitHeader)
            assertEquals("POLICY_DENIED", a2aReply.json.getString("code"))
        } finally {
            server.close()
        }
    }

    @Test
    fun builtInHandlersAndDynamicPluginRegistrationRoundTripOverLoopback() {
        val registry = NexoCliBridgeRegistryImpl()
        val bus = NexoArtifactBus()
        bus.register(
            ArtifactHandle(
                id = ArtifactHandleIds.format(ArtifactHandleKind.WORKSPACE_FILE, "index.html"),
                kind = ArtifactHandleKind.WORKSPACE_FILE,
                label = "index.html",
                uriOrPath = "/workspace/index.html",
                guestPath = "/workspace/index.html",
            ),
        )
        registry.register(CapabilitiesCliBridgeHandler(registry = registry, capabilityLister = { q ->
            listOf(JSONObject().put("id", "browser_use").put("query", q))
        }))
        registry.register(ArtifactCliBridgeHandler(bus))
        registry.register(MemoryCliBridgeHandler(reader = { query, _ ->
            JSONObject().put("query", query).put("matched_lines", 2).put("content", "remembered: $query")
        }))
        registry.register(BrowserCliBridgeHandler(executor = { _, args, _ ->
            JSONObject().put("action", args.getString("action")).put("ok", true).toString()
        }))
        registry.register(PluginFallbackCliBridgeHandler())

        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
        )
        try {
            val baseUrl = server.start()

            // capabilities
            val cap = postInvoke(baseUrl, server.defaultToken, JSONObject().put("namespace", "capabilities").put("action", "list"))
            assertEquals(200, cap.status)
            assertTrue(cap.json.getJSONObject("data").getJSONArray("tools").length() == 1)

            // artifact list
            val art = postInvoke(baseUrl, server.defaultToken, JSONObject().put("namespace", "artifact").put("action", "list"))
            assertEquals(200, art.status)
            assertEquals(1, art.json.getJSONObject("data").getInt("count"))

            // memory search
            val mem = postInvoke(
                baseUrl,
                server.defaultToken,
                JSONObject().put("namespace", "memory").put("action", "search").put("positional", org.json.JSONArray(listOf("ubuntu"))),
            )
            assertEquals(200, mem.status)
            assertTrue(mem.json.getJSONObject("data").getString("content").contains("ubuntu"))

            // browser inspect
            val br = postInvoke(baseUrl, server.defaultToken, JSONObject().put("namespace", "browser").put("action", "inspect"))
            assertEquals(200, br.status)
            assertEquals("inspect", br.json.getJSONObject("data").getString("action"))

            // plugin fallback returns PLUGIN_BRIDGE_UNAVAILABLE until Stage 5B registers dynamic handler
            val pluginBefore = postInvoke(baseUrl, server.defaultToken, JSONObject().put("namespace", "plugin").put("action", "reload"))
            assertFalse(pluginBefore.json.getBoolean("ok"))
            assertEquals("PLUGIN_BRIDGE_UNAVAILABLE", pluginBefore.json.getString("error_code"))

            // dynamic Stage 5B registration replaces fallback seamlessly
            registry.register(
                object : CliBridgeHandler {
                    override val namespace: String = "plugin"
                    override fun commands(): List<CliBridgeCommand> = listOf(
                        CliBridgeCommand("plugin", "reload", "Hot reload plugin", EffectClass.REVERSIBLE_WRITE),
                    )
                    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse =
                        CliBridgeResponse.ok("""{"reloaded":"${request.positional.firstOrNull().orEmpty()}"}""")
                },
            )
            val pluginAfter = postInvoke(
                baseUrl,
                server.defaultToken,
                JSONObject().put("namespace", "plugin").put("action", "reload").put("positional", org.json.JSONArray(listOf("demo"))),
            )
            assertEquals(200, pluginAfter.status)
            assertEquals("demo", pluginAfter.json.getJSONObject("data").getString("reloaded"))
        } finally {
            server.close()
        }
    }

    @Test
    fun a2aRemoteEnforcesPeerAllowlistOnReadCommandsAndRealInboxPersistenceOnAskUser() {
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(MemoryCliBridgeHandler(reader = { query, _ ->
            JSONObject().put("query", query).put("content", "hit:$query")
        }))
        registry.register(NotifyCliBridgeHandler(notifier = { _, _ -> true }))
        val persistedItems = mutableListOf<PendingApprovalItem>()
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            pendingApprovalPersister = { item -> persistedItems += item },
        )
        try {
            val baseUrl = server.start()

            // 1. AskUser persists a real PendingApprovalItem with caller origin & runId (not fake cli-apr-*)
            val autoToken = server.issueScopedToken(
                origin = PolicyOrigin.AUTOMATION_TASK,
                runId = "task-run-99",
                sessionKey = "conv-auto-99",
            )
            val notifyBody = JSONObject()
                .put("namespace", "notify")
                .put("action", "send")
                .put("positional", org.json.JSONArray(listOf("Alert")))
            val askReply = postInvoke(baseUrl, autoToken, notifyBody)
            assertEquals(202, askReply.status)
            assertEquals(42, askReply.exitHeader)
            assertEquals(1, persistedItems.size)
            val item = persistedItems.single()
            assertEquals(item.approvalId, askReply.json.getString("approval_id"))
            assertEquals("task-run-99", item.runId)
            assertEquals(PolicyOrigin.AUTOMATION_TASK, item.origin)
            assertEquals("nexo_cli.notify.send", item.toolName)
            assertTrue(!item.argumentsDigest.isNullOrBlank())

            // 2. A2A_REMOTE enforces per-peer tool allowlist even on READ commands (fail-closed)
            val memBody = JSONObject()
                .put("namespace", "memory")
                .put("action", "search")
                .put("positional", org.json.JSONArray(listOf("notes")))

            val a2aNullAllowlist = server.issueScopedToken(
                origin = PolicyOrigin.A2A_REMOTE,
                runId = "a2a-run-1",
                a2aPeerId = "peer-alpha",
                a2aPeerAllowedTools = null,
            )
            assertEquals(403, postInvoke(baseUrl, a2aNullAllowlist, memBody).status)

            val a2aWrongTool = server.issueScopedToken(
                origin = PolicyOrigin.A2A_REMOTE,
                runId = "a2a-run-2",
                a2aPeerId = "peer-alpha",
                a2aPeerAllowedTools = setOf("read_file"),
            )
            assertEquals(403, postInvoke(baseUrl, a2aWrongTool, memBody).status)

            val a2aAllowed = server.issueScopedToken(
                origin = PolicyOrigin.A2A_REMOTE,
                runId = "a2a-run-3",
                a2aPeerId = "peer-alpha",
                a2aPeerAllowedTools = setOf("memory_get"),
            )
            val okReply = postInvoke(baseUrl, a2aAllowed, memBody)
            assertEquals(200, okReply.status)
            assertTrue(okReply.json.getJSONObject("data").getString("content").contains("hit:notes"))
        } finally {
            server.close()
        }
    }

    @Test
    fun shellProcessSupervisorResolvesRealCliCallerContextFromActiveRunController() {
        val localCtx = AppTerminalHost.resolveCliCallerContext(null)
        assertEquals(PolicyOrigin.LOCAL_USER, localCtx.origin)
        assertEquals(null, localCtx.runId)

        val autoController = AgentRunController().apply {
            bindRecoverySurface(RunSource.AUTOMATION)
            bindConversationId("conv-auto")
            bindApprovalPolicy(
                RunPolicySnapshot(
                    runId = "auto-run-42",
                    capturedAt = 1L,
                    capturedRevision = 1L,
                    capturedMode = AgentPermissionMode.SMART_APPROVAL,
                    toolPolicy = AgentToolPolicy(),
                ),
            )
        }
        val autoCtx = AppTerminalHost.resolveCliCallerContext(autoController)
        assertEquals(PolicyOrigin.AUTOMATION_TASK, autoCtx.origin)
        assertEquals("auto-run-42", autoCtx.runId)
        assertEquals("conv-auto", autoCtx.sessionKey)

        val a2aController = AgentRunController().apply {
            bindRecoverySurface(RunSource.A2A_INBOUND)
            bindRecoveryActorId("peer-remote-7")
            bindApprovalPolicy(
                RunPolicySnapshot(
                    runId = "a2a-run-7",
                    capturedAt = 1L,
                    capturedRevision = 1L,
                    capturedMode = AgentPermissionMode.SMART_APPROVAL,
                    toolPolicy = AgentToolPolicy(allowedTools = listOf("memory_get", "read_file")),
                ),
            )
        }
        val a2aCtx = AppTerminalHost.resolveCliCallerContext(a2aController)
        assertEquals(PolicyOrigin.A2A_REMOTE, a2aCtx.origin)
        assertEquals("a2a-run-7", a2aCtx.runId)
        assertEquals("peer-remote-7", a2aCtx.a2aPeerId)
        assertEquals(setOf("memory_get", "read_file"), a2aCtx.a2aPeerAllowedTools)

        val pluginController = AgentRunController().apply {
            recordSourcePlugins(setOf("third.helper"))
        }
        val pluginCtx = AppTerminalHost.resolveCliCallerContext(pluginController)
        assertEquals(PolicyOrigin.PLUGIN_DRAFT_CONFIRMED, pluginCtx.origin)
    }
}
