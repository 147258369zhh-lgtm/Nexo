package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.agent.tool.LiveGuiContext
import io.github.mangi.nexo.agent.permission.setProtectedPackagesProviderForTests
import android.app.Application
import android.graphics.Rect
import io.github.mangi.nexo.agent.accessibility.UiNode as AccessibilityUiNode
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.RunApprovalSession
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.plugin2.MiniAppCapabilityBroker
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissionStore
import io.github.mangi.nexo.agent.plugin2.MiniAppPermissions
import io.github.mangi.nexo.agent.plugin2.MiniAppPolicyAdapter
import io.github.mangi.nexo.agent.plugin2.MiniAppStorageEngine
import io.github.mangi.nexo.agent.plugin2.Plugin2InvocationDenied
import io.github.mangi.nexo.agent.plugin2.Plugin2Store
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.tool.AgentStructuredDeviceTools
import io.github.mangi.nexo.agent.tool.GuiTargetInspector
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.fork.tasks.AgentTaskExecutionResult
import io.github.mangi.nexo.fork.tasks.DeterministicStepExecutor
import io.github.mangi.nexo.fork.tasks.WorkflowStep
import io.github.mangi.nexo.fork.tasks.WorkflowStepKind
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.RunPolicySnapshot
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WaveC2PolicyWorkflowAndDeviceToolsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        SettingsDataStore.init(context)
        MiniAppPolicyAdapter.approvalPromptForTests = null
        setProtectedPackagesProviderForTests(null)
        PendingApprovalInboxService.resetForTests()
        RunSessionApprovalGrants.clearAllForTests()
    }

    @After
    fun tearDown() = runBlocking {
        MiniAppPolicyAdapter.approvalPromptForTests = null
        setProtectedPackagesProviderForTests(null)
        PendingApprovalInboxService.resetForTests()
        RunSessionApprovalGrants.clearAllForTests()
        NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
        AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL)
        NexoRunDatabase.closeForTests()
    }

    private fun legacyRequest(runId: String, prompt: String) = AgentRuntimeWire.RunRequest(
        runId = runId,
        prompt = prompt,
        config = ModelConfig(
            baseUrl = "https://fixture.invalid",
            apiKey = "KEY",
            model = "fixture",
            systemPrompt = "",
        ),
        images = emptyList(),
    )

    @Test
    fun inspectionRetainsOnlyTheRequestedObservationAndDisplay() {
        val node = io.github.mangi.nexo.agent.device.RootShellDeviceController.UiNode(
            index = 4, text = "立即支付", desc = "", className = "android.widget.Button",
            packageName = "com.example", viewId = "confirm", bounds = Rect(1, 1, 10, 10),
            clickable = true, longClickable = false, scrollable = false, focused = false,
            editable = false, password = false, enabled = true,
        )
        val snapshot = io.github.mangi.nexo.agent.tool.PublishedObservation(
            elements = io.github.mangi.nexo.agent.device.RootShellDeviceController.ElementObservation(
                "original", io.github.mangi.nexo.agent.device.RootShellDeviceController.ElementSource.ACCESSIBILITY,
                "com.example", 1, listOf(node), 120, false,
            ),
        )
        val args = JSONObject().put("observation_id", "original").put("index", 4)
        val actual = GuiTargetInspector.inspect(null, args, snapshot.forInspection(0))
        assertEquals("立即支付", actual?.targetNodeLabel)
        assertEquals("com.example", actual?.targetNodePackage)
        assertEquals(null, GuiTargetInspector.inspect(null, args, snapshot.forInspection(11)))
        args.put("observation_id", "stale")
        assertEquals(null, GuiTargetInspector.inspect(null, args, snapshot.forInspection(0)))
    }

    @Test
    fun guiRedLinesInspectLiveForegroundTargetNodeAndProtectedPackagesEvenWithCoordinateOnlyArgs() = runBlocking {
        // 1. Verify coordinate hit-testing picks innermost labeled node and resolves label cleanly.
        val container = AccessibilityUiNode(
            index = 0, text = "", desc = "", className = "android.widget.FrameLayout",
            packageName = "com.eg.android.AlipayGphone", viewId = "", bounds = Rect(0, 0, 1080, 2400),
            clickable = false, longClickable = false, scrollable = false, focused = false,
            editable = false, password = false, enabled = true,
        )
        val payButton = container.copy(
            index = 4, text = "立即支付", className = "android.widget.Button",
            bounds = Rect(100, 1800, 980, 1960), clickable = true,
        )
        val hit = GuiTargetInspector.findNodeAtPoint(listOf(container, payButton), 500, 1880)
        assertEquals(4, hit?.index)
        assertEquals(0, GuiTargetInspector.findNodeAtPoint(listOf(container, payButton), 980, 1880)?.index)
        assertEquals(0, GuiTargetInspector.findNodeAtPoint(listOf(container, payButton), 500, 1960)?.index)
        assertEquals("立即支付", GuiTargetInspector.resolveNodeLabel(requireNotNull(hit)))

        // 2. Even in FULL_ACCESS with coordinate-only tap(x, y), live GUI inspection triggers RL1 on Alipay/pay button.
        AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
        // RL1 via live foreground Alipay + pay button label
        assertGuiPromptsRedLine(
            runId = "gui-rl1-alipay",
            prompt = "帮我看一下订单页面",
            toolName = "tap",
            args = JSONObject().put("x", 500).put("y", 1880).put("coordinate_space", "screen"),
            guiContext = LiveGuiContext(
                foregroundPackage = "com.eg.android.AlipayGphone",
                targetNodeLabel = "立即支付",
                targetNodePackage = "com.eg.android.AlipayGphone",
            ),
            expectedRedLine = HardRedLine.FINANCIAL_TRANSACTION,
        )

        // RL1 via user-configured protectedPackages even for a custom non-built-in app package
        setProtectedPackagesProviderForTests { setOf("com.custom.broker") }
        assertGuiPromptsRedLine(
            runId = "gui-rl1-protected",
            prompt = "点一下这个按钮",
            toolName = "tap_element",
            args = JSONObject().put("index", 2).put("observation_id", "obs-1"),
            guiContext = LiveGuiContext(
                foregroundPackage = "com.custom.broker",
                targetNodeLabel = "提交",
                targetNodePackage = "com.custom.broker",
            ),
            expectedRedLine = HardRedLine.FINANCIAL_TRANSACTION,
        )
        setProtectedPackagesProviderForTests(null)

        // RL3 via live WeChat + "发送" button even when prompt contains negated "不要回复"
        assertGuiPromptsRedLine(
            runId = "gui-rl3-wechat-neg",
            prompt = "帮我总结微信群聊记录，不要回复",
            toolName = "tap_element",
            args = JSONObject().put("index", 7).put("observation_id", "obs-2"),
            guiContext = LiveGuiContext(
                foregroundPackage = "com.tencent.mm",
                targetNodeLabel = "发送",
                targetNodePackage = "com.tencent.mm",
            ),
            expectedRedLine = HardRedLine.UNSOLICITED_SOCIAL_MESSAGE,
        )
    }

    @Test
    fun guiClaimsCannotHideLiveTargetsOrBypassUnsolicitedWeChatProtection() = runBlocking {
        AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
        val unsolicitedPrompt = "帮我查看微信文件传输助手的聊天记录"
        val claims = JSONObject().put("index", 7).put("observation_id", "obs-3")
            .put("package", "com.example").put("label", "查看")
            .put("recipient", "文件传输助手").put("to", "文件传输助手")
        val wechat = "com.tencent.mm"
        val overlay = "com.example.overlay"
        val social = HardRedLine.UNSOLICITED_SOCIAL_MESSAGE
        assertGuiPromptsRedLine(
            "gui-rl3-spoofed", unsolicitedPrompt, "tap_element", claims,
            LiveGuiContext(wechat, "发送", wechat), social,
        )
        assertGuiPromptsRedLine(
            "gui-rl3-foreground", unsolicitedPrompt, "tap_element", claims,
            LiveGuiContext(wechat, "发送", overlay), social,
        )
        assertGuiPromptsRedLine(
            "gui-rl3-declared-label", unsolicitedPrompt, "tap_element", JSONObject(claims.toString()).put("target_text", "发送"),
            LiveGuiContext(wechat, "查看", overlay), social,
        )
        assertGuiPromptsRedLine(
            "gui-rl3-declared-package", unsolicitedPrompt, "tap_element", JSONObject(claims.toString()).put("target_package", wechat),
            LiveGuiContext(overlay, "发送", overlay), social,
        )
        assertGuiPromptsRedLine(
            "gui-rl3-submit", unsolicitedPrompt, "type_text",
            JSONObject().put("text", "测试消息").put("submit", true).put("recipient", "文件传输助手"),
            LiveGuiContext(wechat, "正文", overlay), social,
        )
        val explicitSendPrompt = "帮我打开微信给文件传输助手发条测试消息"
        val explicitResult = NexoExecutionGate.authorize(
            context = context,
            request = legacyRequest("gui-wechat-explicit-send", explicitSendPrompt),
            toolName = "tap_element",
            arguments = claims,
            controller = AgentRunController(),
            grantExpiresAt = System.currentTimeMillis() + 60_000,
            approvalTimeoutMillis = 500,
            inspectGui = { _, _ -> LiveGuiContext(wechat, "发送", wechat) },
        )
        assertNull("Explicit local WeChat send should not open approval dialog", NexoAppControlConfirmation.pending.value)
        assertTrue(
            "Explicit local WeChat send must not be blocked by confirmation: $explicitResult",
            explicitResult is CapabilityAuthorization.Allowed ||
                (explicitResult as? CapabilityAuthorization.Denied)?.code != "LOCAL_CONFIRMATION_DENIED",
        )
        assertGuiPromptsRedLine(
            "gui-rl1-payment-label", explicitSendPrompt, "tap_element", claims,
            LiveGuiContext(wechat, "确认转账", wechat), HardRedLine.FINANCIAL_TRANSACTION,
        )
        setProtectedPackagesProviderForTests { setOf("com.custom.broker") }
        assertGuiPromptsRedLine(
            "gui-rl1-protected-foreground", explicitSendPrompt, "tap_element", claims,
            LiveGuiContext("com.custom.broker", "查看", overlay), HardRedLine.FINANCIAL_TRANSACTION,
        )
    }

    @Test
    fun guiApprovalRechecksProtectedForegroundEvenWhenNodeBelongsToOverlay() = runBlocking {
        AgentPermissionPolicy.setMode(AgentPermissionMode.MANUAL_APPROVAL)
        setProtectedPackagesProviderForTests { emptySet() }
        val request = legacyRequest("gui-protected-change", "点击按钮")
        val execution = async(Dispatchers.Default) {
            NexoExecutionGate.authorize(
                context, request, "tap_element", JSONObject().put("index", 1).put("observation_id", "obs-4"),
                AgentRunController(), System.currentTimeMillis() + 60_000,
                inspectGui = { _, _ -> LiveGuiContext("com.custom.broker", "查看", "com.example.overlay") },
            )
        }
        try {
            val pending = withTimeout(5_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
            assertNull(pending.redLine)
            setProtectedPackagesProviderForTests { setOf("com.custom.broker") }
            assertTrue(NexoAppControlConfirmation.approve(pending.id))
            val denied = withTimeout(5_000) { execution.await() } as CapabilityAuthorization.Denied
            assertEquals("PROTECTED_PACKAGES_CHANGED", denied.code)
        } finally {
            execution.cancelAndJoin()
            NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
        }
    }

    private suspend fun CoroutineScope.assertGuiPromptsRedLine(
        runId: String,
        prompt: String,
        toolName: String,
        args: JSONObject,
        guiContext: LiveGuiContext,
        expectedRedLine: HardRedLine,
    ) {
        val fullState = SettingsDataStore.agentPermissionState()
        val req = legacyRequest(runId, prompt)
        val controller = AgentRunController().apply {
            bindApprovalPolicy(
                RunPolicySnapshot(runId, System.currentTimeMillis(), fullState.revision, AgentPermissionMode.FULL_ACCESS, req.toolPolicy),
                session = RunApprovalSession(ApprovalLearningStore(context), prompt, "project:gui"),
            )
        }
        val execution = async(Dispatchers.Default) {
            NexoExecutionGate.authorize(
                context, req, toolName, args, controller, System.currentTimeMillis() + 60_000,
                inspectGui = { _, _ -> guiContext },
            )
        }
        try {
            val pending = withTimeout(3_000) { NexoAppControlConfirmation.pending.filterNotNull().first() }
            assertEquals(expectedRedLine, pending.redLine)
            assertEquals(guiContext.targetNodePackage ?: guiContext.foregroundPackage, pending.target)
            assertFalse(pending.allowForThisRunOption)
            assertFalse(pending.learnable)
            assertTrue(NexoAppControlConfirmation.reject(pending.id))
            val denied = withTimeout(3_000) { execution.await() } as CapabilityAuthorization.Denied
            assertEquals("LOCAL_CONFIRMATION_DENIED", denied.code)
        } finally {
            execution.cancelAndJoin()
            NexoAppControlConfirmation.pending.value?.let { NexoAppControlConfirmation.cancel(it.id) }
        }
    }

    @Test
    fun miniAppPolicyAdapterEnforcesAskUserInSmartAndManualModesAndProtectedPackages() = runBlocking {
        val promptedMethods = mutableListOf<String>()
        var allowNext = false
        MiniAppPolicyAdapter.approvalPromptForTests = { _, method, _, _ ->
            promptedMethods += method
            allowNext
        }

        // 1. SMART_APPROVAL enforces AskUser on external network.fetch (sandboxed local fs.delete/storage.clear avoid over-prompting)
        AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL)
        for (method in listOf("network.fetch")) {
            allowNext = false
            val err = runCatching {
                MiniAppPolicyAdapter.checkAndEnforce(
                    context = context,
                    pluginId = "demo.app",
                    appName = "Demo",
                    method = method,
                    capability = null,
                    params = JSONObject().put("url", "https://api.example.com/v1"),
                    permissionGranted = true,
                    permissionDeclared = true,
                )
            }.exceptionOrNull()
            assertEquals(method, "PLUGIN2_APPROVAL_DENIED", (err as? Plugin2InvocationDenied)?.code)
        }
        assertEquals(listOf("network.fetch"), promptedMethods)

        // 2. MANUAL_APPROVAL enforces AskUser on sandboxed local writes/deletes and workspace.writeText
        promptedMethods.clear()
        AgentPermissionPolicy.setMode(AgentPermissionMode.MANUAL_APPROVAL)
        for (method in listOf("fs.delete", "storage.clear", "fs.write", "workspace.writeText")) {
            allowNext = false
            val denied = runCatching {
                MiniAppPolicyAdapter.checkAndEnforce(
                    context = context,
                    pluginId = "demo.app",
                    appName = "Demo",
                    method = method,
                    capability = null,
                    params = JSONObject().put("path", "/workspace/out.txt").put("content", "hi"),
                    permissionGranted = true,
                    permissionDeclared = true,
                )
            }.exceptionOrNull()
            assertEquals(method, "PLUGIN2_APPROVAL_DENIED", (denied as? Plugin2InvocationDenied)?.code)

            allowNext = true
            MiniAppPolicyAdapter.checkAndEnforce(
                context = context,
                pluginId = "demo.app",
                appName = "Demo",
                method = method,
                capability = null,
                params = JSONObject().put("path", "/workspace/out.txt").put("content", "hi"),
                permissionGranted = true,
                permissionDeclared = true,
            )
        }
        assertEquals(8, promptedMethods.size)

        // 3. Protected packages wired into MiniAppPolicyAdapter trigger RL1 even in FULL_ACCESS
        AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
        setProtectedPackagesProviderForTests { setOf("com.custom.vault") }
        allowNext = false
        val rl1Err = runCatching {
            MiniAppPolicyAdapter.checkAndEnforce(
                context = context,
                pluginId = "demo.app",
                appName = "Demo",
                method = "storage.set",
                capability = null,
                params = JSONObject().put("package", "com.custom.vault").put("key", "k"),
                permissionGranted = true,
                permissionDeclared = true,
            )
        }.exceptionOrNull()
        assertEquals("PLUGIN2_RED_LINE_DENIED", (rl1Err as? Plugin2InvocationDenied)?.code)
    }

    @Test
    fun miniAppWorkspaceToolsEnforcePermissionGrantArtifactRegistrationAndPathConfinement() = runBlocking {
        val store = Plugin2Store(context)
        val storage = MiniAppStorageEngine(temp.newFolder("ws_plugin_data"))
        val perms = MiniAppPermissionStore(context)
        val workspaceDir = temp.newFolder("confined_workspace")
        val artifactBus = NexoArtifactBus()
        val broker = MiniAppCapabilityBroker(
            appContext = context,
            store = store,
            storage = storage,
            permissions = perms,
            workspaceRootProvider = { workspaceDir },
            artifactBusProvider = { artifactBus },
        )

        val dir = temp.newFolder("ws_miniapp")
        File(dir, "index.html").writeText("<!doctype html><h1>WS</h1>")
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "dev.ws_tools",
              "name": "Workspace MiniApp",
              "version": "1.0.0",
              "miniApp": {
                "entry": "index.html",
                "permissions": ["workspace.tools"]
              },
              "contributes": {}
            }
            """.trimIndent(),
        )
        val rec = store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = "dev"), true)

        // Denied until user explicitly grants workspace.tools
        val beforeGrant = runCatching {
            broker.dispatch(rec.id, "workspace.list", JSONObject())
        }.exceptionOrNull()
        assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", (beforeGrant as? Plugin2InvocationDenied)?.code)

        perms.setGrant(rec.id, MiniAppPermissions.WORKSPACE_TOOLS, true)
        val writeRes = broker.dispatch(
            rec.id,
            "workspace.writeText",
            JSONObject().put("path", "notes/summary.md").put("content", "Hello Workspace"),
        )
        assertTrue(writeRes.getBoolean("ok"))
        assertEquals("/workspace/notes/summary.md", writeRes.getString("path"))
        val artifactId = writeRes.getString("artifactId")
        assertTrue(artifactId.isNotBlank())

        val readRes = broker.dispatch(rec.id, "workspace.readText", JSONObject().put("path", "/workspace/notes/summary.md"))
        assertTrue(readRes.getBoolean("exists"))
        assertEquals("Hello Workspace", readRes.getString("content"))

        val listRes = broker.dispatch(rec.id, "workspace.list", JSONObject().put("path", "notes"))
        assertEquals(1, listRes.getJSONArray("entries").length())

        val artList = broker.dispatch(rec.id, "artifact.list", JSONObject())
        assertEquals(1, artList.getInt("count"))
        val artResolved = broker.dispatch(rec.id, "artifact.resolve", JSONObject().put("id", artifactId))
        assertEquals(artifactId, artResolved.getJSONObject("handle").getString("id"))
        assertEquals("/workspace/notes/summary.md", artResolved.getJSONObject("handle").getString("guestPath"))

        // Traversal outside /workspace is strictly blocked
        val escapeErr = runCatching {
            broker.dispatch(rec.id, "workspace.readText", JSONObject().put("path", "../etc/passwd"))
        }.exceptionOrNull()
        assertEquals("PLUGIN2_WORKSPACE_PATH_ESCAPED", (escapeErr as? Plugin2InvocationDenied)?.code)
    }

    @Test
    fun deterministicStepExecutorWaitingAuthResumesAfterInboxApprovalAndRecordsLearningScope() = runBlocking {
        val repo = PendingApprovalInboxRepository(context)
        var resumedTaskId: String? = null
        var resumedApprovalId: String? = null
        PendingApprovalInboxService.setAutomationTaskResumerForTests { _, runId, approved, approvalId, _ ->
            if (approved) {
                resumedTaskId = runId
                resumedApprovalId = approvalId
            }
            true
        }

        val invokedPlugins = mutableListOf<String>()
        val executor = DeterministicStepExecutor(
            context = context,
            permissionModeProvider = { AgentPermissionMode.MANUAL_APPROVAL },
            pluginInvoker = { pluginId, action, _, _ ->
                invokedPlugins += "$pluginId:$action"
                JSONObject().put("ok", true).put("ran", true)
            },
        )
        val step = WorkflowStep(
            id = "step-sync",
            kind = WorkflowStepKind.PLUGIN2,
            title = "同步数据",
            pluginId = "dev.sync",
            cliAction = "sync",
            actionArgsJson = """{"target":"local"}""",
        )

        // 1. First execution in MANUAL_APPROVAL suspends to WAITING_AUTH and persists real taskRunId in inbox.
        val first = executor.execute(step, runId = "runtime-1", taskRunId = "task-run-42")
        assertTrue(first.result is AgentTaskExecutionResult.AuthRequired)
        val approvalId = requireNotNull(first.approvalId)
        val persisted = requireNotNull(repo.find(approvalId))
        assertEquals("task-run-42", persisted.runId)
        assertEquals(PolicyOrigin.AUTOMATION_TASK, persisted.origin)
        assertEquals(PendingApprovalStatus.PENDING, persisted.status)
        assertTrue(invokedPlugins.isEmpty())

        // 2. Approving via PendingApprovalInboxService wakes automation resumer and resolves inbox row.
        val approveRes = PendingApprovalInboxService.approve(
            context = context,
            approvalId = approvalId,
            scope = ApprovalGrantScope.ONCE,
        )
        assertTrue(approveRes.accepted)
        assertEquals("task-run-42", resumedTaskId)
        assertEquals(approvalId, resumedApprovalId)
        assertEquals(PendingApprovalStatus.APPROVED_ONCE, repo.find(approvalId)?.status)

        assertFalse(RunSessionApprovalGrants.consumeOnce(persisted.runId, persisted.toolName, persisted.argumentsDigest))
        NexoRunDatabase.closeForTests()
        // 3. Reopen the inbox and consume the durable decision without a process-local ticket.
        val second = executor.execute(
            step = step,
            runId = "runtime-2",
            taskRunId = "task-run-42",
            pendingApprovalId = approvalId,
        )
        assertTrue("Expected Succeeded on resume, got ${second.result}", second.result is AgentTaskExecutionResult.Succeeded)
        assertEquals(listOf("dev.sync:sync"), invokedPlugins)
        NexoRunDatabase.closeForTests()
        val replay = executor.execute(
            step = step, runId = "runtime-3", taskRunId = "task-run-42", pendingApprovalId = approvalId,
        )
        assertTrue(replay.result is AgentTaskExecutionResult.Failed)
        assertEquals(listOf("dev.sync:sync"), invokedPlugins)
        assertEquals(PendingApprovalStatus.APPROVED_ONCE, repo.find(approvalId)?.status)

        // 4. Learnable non-red-line inbox item records real-user learningScope via PendingApprovalInboxService.learningScopeFor.
        val learnScope = ApprovalActionScope(
            tool = "write_file",
            hostIdentity = "native-android",
            schemaDigest = "sha-test",
            effect = EffectClass.REVERSIBLE_WRITE,
            project = "project:demo",
            argumentsDigest = "arg-digest-1",
            learnable = true,
            targetLabel = "/workspace/demo.txt",
        )
        val now = System.currentTimeMillis()
        val learnItem = PendingApprovalItem(
            approvalId = "apr-learn-1",
            runId = "run-learn-1",
            toolName = "write_file",
            origin = PolicyOrigin.LOCAL_USER,
            risk = PolicyRisk.STANDARD_WRITE,
            status = PendingApprovalStatus.PENDING,
            title = "写入文件",
            who = "Agent",
            what = "write_file",
            target = "/workspace/demo.txt",
            reason = "确认写入",
            learnable = true,
            scopeKey = learnScope.key,
            learningScopeJson = learnScope.json().toString(),
            createdAtMs = now,
            expiresAtMs = now + 86_400_000L,
        )
        repo.enqueue(learnItem)
        val parsedScope = requireNotNull(PendingApprovalInboxService.learningScopeFor(learnItem))
        assertEquals(learnScope.key, parsedScope.key)
        PendingApprovalInboxService.bindRunGatewayProvider { io.github.mangi.nexo.agent.runtime.InlineApprovalTestGateway }
        val learnApprove = PendingApprovalInboxService.approve(
            context = context,
            approvalId = learnItem.approvalId,
            scope = ApprovalGrantScope.ONCE,
            learningScope = parsedScope,
        )
        assertTrue(learnApprove.accepted)
        val matchedPref = requireNotNull(ApprovalLearningStore(context).matching(learnScope))
        assertEquals(1, matchedPref.approvals)
    }

    @Test
    fun deterministicStepExecutorCapabilityDispatchesRealHostBindingAndFailsClosedWhenUnsupported() = runBlocking {
        val reg = UnifiedCapabilityRegistration(
            registrationId = "mcp:demo-server",
            kind = CapabilityBusKind.MCP_HTTP,
            displayName = "Demo MCP",
            namespace = "mcp",
            authMode = CapabilityAuthMode.NONE,
            enabled = true,
            credentialConfigured = true,
            healthStatus = UnifiedCapabilityRegistration.HEALTH_READY,
            toolIds = listOf("mcp_demo_ping"),
        )
        val dispatched = mutableListOf<String>()
        var closed = 0
        val binding = RunHostBinding(
            id = RunHostIdentity.of("mcp", "demo-server"),
            tools = listOf(
                ToolDescriptor(
                    id = "mcp_demo_ping",
                    namespace = "mcp",
                    shortDescription = "Ping",
                    modelDescription = "Ping",
                    inputSchemaRef = "mcp://demo-server/ping",
                    effectClass = EffectClass.READ,
                    replayPolicy = ReplayPolicy.AUTOMATIC,
                    timeoutMs = 5_000L,
                    hostKind = HostKind.MCP,
                ),
            ),
            schemas = JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "mcp_demo_ping")
                            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
                    ),
            ),
            executor = object : CapabilityToolProvider {
                override fun contains(toolName: String): Boolean = toolName == "mcp_demo_ping"
                override suspend fun execute(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
                    dispatched += "${toolCall.name}:${toolCall.argumentsJson}"
                    return AgentToolProtocol.ToolResult("""{"ok":true,"pong":true}""")
                }
                override fun close() { closed++ }
            },
        )

        val executor = DeterministicStepExecutor(
            context = context,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            capabilityRegistrationsProvider = { listOf(reg) },
            runHostBindingsProvider = { listOf(binding) },
        )

        val okStep = WorkflowStep(
            id = "cap-1",
            kind = WorkflowStepKind.CAPABILITY,
            title = "调用 MCP",
            capabilityId = "mcp:demo-server",
            cliAction = "mcp_demo_ping",
            actionArgsJson = """{"echo":"hi"}""",
        )
        val okOutcome = executor.execute(okStep, runId = "run-cap-1")
        assertTrue(okOutcome.result is AgentTaskExecutionResult.Succeeded)
        assertTrue((okOutcome.result as AgentTaskExecutionResult.Succeeded).output.contains("pong"))
        assertEquals(1, dispatched.size)
        assertEquals(1, closed)

        // Unsupported capability action MUST fail explicitly (never fake Succeeded with metadata!)
        val unsupportedStep = okStep.copy(id = "cap-2", cliAction = "nonexistent_action")
        val failOutcome = executor.execute(unsupportedStep, runId = "run-cap-2")
        assertTrue(failOutcome.result is AgentTaskExecutionResult.Failed)
        assertEquals("UNSUPPORTED_CAPABILITY_EXECUTION", (failOutcome.result as AgentTaskExecutionResult.Failed).code)
        assertEquals(2, closed)
        assertEquals(1, dispatched.size)

        val redirected = okStep.copy(cliAction = "call", actionArgsJson = """{"server_id":"other","tool":"ping"}""")
        val blocked = executor.execute(redirected, "redirect")
        assertEquals("CAPABILITY_TARGET_MISMATCH", (blocked.result as AgentTaskExecutionResult.Failed).code)
        assertEquals(1, dispatched.size)

        val other = reg.copy(registrationId = "mcp:other")
        val wrongHost = DeterministicStepExecutor(
            context = context,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            capabilityRegistrationsProvider = { listOf(other) },
            runHostBindingsProvider = { listOf(binding) },
        )
        val mismatch = wrongHost.execute(okStep.copy(capabilityId = other.registrationId), "wrong-host")
        assertEquals("UNSUPPORTED_CAPABILITY_EXECUTION", (mismatch.result as AgentTaskExecutionResult.Failed).code)
        assertEquals(1, dispatched.size)
        assertEquals(3, closed)

        val conflicting = DeterministicStepExecutor(
            context = context,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            capabilityRegistrationsProvider = { listOf(reg) },
            runHostBindingsProvider = { listOf(binding, binding) },
        )
        val failure = runCatching { conflicting.execute(okStep, "conflict") }.exceptionOrNull()
        assertEquals("HOST_BINDING_CONFLICT", failure?.message)
        assertEquals(4, closed)
        assertEquals(1, dispatched.size)
    }

    @Test
    fun structuredDeviceToolsMarkLogcatAndToggleStatusAsNormalWhileKeepingSecretsSensitive() {
        val logger = object : AgentLogger {
            override fun debug(message: () -> String) = Unit
            override fun info(message: String) = Unit
            override fun warn(message: String) = Unit
            override fun error(message: String, throwable: Throwable?) = Unit
        }
        val fakeRoot = BoundedRootCommandExecutor(logger = logger, rootAvailable = { false })
        val tools = AgentStructuredDeviceTools(
            context = context,
            logger = logger,
            root = fakeRoot,
            rootAvailable = { false },
        )

        val normalCalls = listOf(
            "get_logcat" to JSONObject(),
            "get_flashlight" to JSONObject(),
            "get_display_state" to JSONObject(),
            "get_sound_state" to JSONObject(),
            "get_device_state" to JSONObject().put("target", "wifi"),
        )
        for ((tool, args) in normalCalls) {
            val res = requireNotNull(tools.execute(tool, args)) { "Expected non-null result for $tool" }
            assertFalse("$tool must be NORMAL (sensitive = false) so diagnostics are not scrubbed", res.sensitive)
        }

        val sensitiveCalls = listOf(
            "wifi_credentials" to JSONObject(),
            "read_sms_code" to JSONObject(),
        )
        for ((tool, args) in sensitiveCalls) {
            val res = requireNotNull(tools.execute(tool, args)) { "Expected non-null result for $tool" }
            assertTrue("$tool must remain sensitive = true", res.sensitive)
        }
    }
}
