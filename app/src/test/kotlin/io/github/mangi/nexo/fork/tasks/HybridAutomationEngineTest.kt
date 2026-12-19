package io.github.mangi.nexo.fork.tasks

import android.content.Context
import androidx.work.WorkManager
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.cli.NexoCliBridgeRegistryImpl
import io.github.mangi.nexo.application.tasks.AutomationSetupChecks
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationDraftRepository
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.JobWakeupTier
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TaskTestApplication::class)
class HybridAutomationEngineTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        DatabaseRegistry.deleteAllForTests(context)
        TaskWakeupLadder.resetForTests()
        AutomationEventIngress.resetForTests()
    }

    @After
    fun tearDown() {
        runCatching { WorkManager.getInstance(context).cancelAllWork().result.get(5, TimeUnit.SECONDS) }
        TaskWakeupLadder.resetForTests()
        AutomationEventIngress.resetForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun pureDeterministicWorkflowExecutesCliCapabilityPlugin2AndNotifyWithZeroLlmCalls() = runBlocking(Dispatchers.IO) {
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(
            object : CliBridgeHandler {
                override val namespace: String = "diag"
                override fun commands(): List<CliBridgeCommand> = listOf(
                    CliBridgeCommand("diag", "status", "Read diagnostic status", EffectClass.READ),
                )
                override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse =
                    CliBridgeResponse.ok("""{"healthy":true,"ns":"${request.namespace}"}""")
            },
        )
        val notifications = mutableListOf<Pair<String, String>>()
        val pluginCalls = mutableListOf<String>()
        val llmCalls = AtomicInteger(0)

        val executor = DeterministicStepExecutor(
            context = context,
            cliRegistry = registry,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
            capabilityRegistrationsProvider = {
                listOf(
                    UnifiedCapabilityRegistration(
                        registrationId = "mcp:demo",
                        kind = CapabilityBusKind.MCP_HTTP,
                        displayName = "Demo MCP",
                        namespace = "mcp",
                        authMode = CapabilityAuthMode.NONE,
                        enabled = true,
                        credentialConfigured = true,
                        healthStatus = UnifiedCapabilityRegistration.HEALTH_READY,
                        toolIds = listOf("mcp_demo_status"),
                    ),
                )
            },
            pluginInvoker = { pluginId, action, args, _ ->
                pluginCalls += "$pluginId.$action:${args.optString("mode")}"
                JSONObject().put("text", "plugin-ok")
            },
            notifyInvoker = { _, title, text -> notifications += title to text },
        )

        val spec = AutomationSpec(
            steps = listOf(
                WorkflowStep(
                    id = "s_cli",
                    kind = WorkflowStepKind.CLI,
                    title = "CLI 体检",
                    cliNamespace = "diag",
                    cliAction = "status",
                ),
                WorkflowStep(
                    id = "s_cap",
                    kind = WorkflowStepKind.CAPABILITY,
                    title = "能力总线检查",
                    capabilityId = "mcp:demo",
                    cliAction = "status",
                ),
                WorkflowStep(
                    id = "s_plugin",
                    kind = WorkflowStepKind.PLUGIN2,
                    title = "插件同步",
                    pluginId = "demo.sync",
                    cliAction = "sync_now",
                    actionArgsJson = """{"mode":"fast"}""",
                ),
                WorkflowStep(
                    id = "s_notify",
                    kind = WorkflowStepKind.NOTIFY,
                    title = "执行完成",
                    prompt = "结果：{{s_plugin}}",
                ),
            ),
        )
        assertTrue(spec.isPureDeterministic())
        // Pure-deterministic tasks require no LLM model in setup checks.
        val setupIssues = AutomationSetupChecks.inspect(
            context = context,
            title = "纯确定性定时巡检",
            prompt = "",
            spec = spec,
            kind = AgentTaskRunKind.CHAT,
            target = "default",
            hasMemory = { true },
        )
        assertTrue("Expected zero setup issues for pure deterministic task, got $setupIssues", setupIssues.isEmpty())

        val journalEvents = mutableListOf<Pair<String, JSONObject>>()
        val engine = WorkflowEngine(
            state = { AutomationState(charging = true, network = true, unlocked = true, battery = 90) },
            agent = { _, _, _ ->
                llmCalls.incrementAndGet()
                AgentTaskExecutionResult.Failed("UNEXPECTED_LLM", "Must never invoke LLM")
            },
            notify = { title, text -> notifications += title to text },
            journal = { type, payload -> journalEvents += type to payload },
            deterministicExecutor = { step, previous, stepRunId, _ ->
                executor.execute(step, stepRunId, previous)
            },
        )
        val result = engine.run(spec, input = "", runId = "run-det-1")
        assertTrue(result is AgentTaskExecutionResult.Succeeded)
        assertEquals(0, llmCalls.get())
        assertEquals(listOf("demo.sync.sync_now:fast"), pluginCalls)
        assertEquals(listOf("执行完成" to "结果：plugin-ok"), notifications)
        assertTrue(journalEvents.filter { it.first == "STEP_FINISHED" }.all { it.second.getInt("tokensUsed") == 0 })
    }

    @Test
    fun deterministicStepSuspendsToWaitingAuthOnOptionBHardRedLineEvenInFullAccess() = runBlocking(Dispatchers.IO) {
        val enqueuedApprovals = mutableListOf<io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem>()
        val inbox = PendingApprovalInboxRepository(context)
        val executor = DeterministicStepExecutor(
            context = context,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            pendingApprovalEnqueuer = { item ->
                enqueuedApprovals += item
                inbox.enqueue(item)
            },
        )
        // Unsolicited external social/mail send triggers Option B Hard Red Line #3 even in FULL_ACCESS!
        val redLineStep = WorkflowStep(
            id = "s_mail_send",
            kind = WorkflowStepKind.CAPABILITY,
            title = "自动发送邮件",
            capabilityId = "mail:work",
            cliAction = "send",
            actionArgsJson = """{"recipient":"boss@example.com","socialSend":true}""",
        )
        val outcome = executor.execute(
            step = redLineStep,
            runId = "run-redline-1",
            explicitUserIntentText = "每日例行状态汇总",
        )
        assertTrue("Expected AuthRequired suspension, got ${outcome.result}", outcome.result is AgentTaskExecutionResult.AuthRequired)
        assertEquals(0, outcome.tokensUsed)
        assertEquals(1, enqueuedApprovals.size)
        assertEquals(HardRedLine.UNSOLICITED_SOCIAL_MESSAGE, enqueuedApprovals.single().redLine)
        assertEquals(1, inbox.listPending().size)
    }

    @Test fun pluginCancellationEscapesTheExecutorInsteadOfProducingAFailedStep() = runBlocking {
        val stopped = kotlinx.coroutines.CancellationException("stopped")
        val executor = DeterministicStepExecutor(
            context,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            protectedPackagesProvider = { emptySet() },
            pluginInvoker = { _, _, _, _ -> throw stopped },
        )
        val read = WorkflowStep("read", WorkflowStepKind.PLUGIN2, "Read", pluginId = "example", cliAction = "status")
        val failure = runCatching { executor.execute(read, "cancelled-plugin") }.exceptionOrNull()
        org.junit.Assert.assertSame(stopped, failure)
    }

    @Test
    fun previewRejectsChangedCliEffectsAndUnverifiedPluginReadsWithoutEnqueuing() = runBlocking {
        val registry = NexoCliBridgeRegistryImpl()
        var checks = 0
        var invoked = false
        var enqueued = false
        registry.register(object : CliBridgeHandler {
            override val namespace = "sensor"
            override fun commands() = listOf(CliBridgeCommand(
                namespace, "read", "Read sensor",
                if (checks <= 1) EffectClass.READ else EffectClass.NON_IDEMPOTENT_WRITE,
            ))
            override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
                invoked = true
                return CliBridgeResponse.ok("{}")
            }
        })
        val executor = DeterministicStepExecutor(
            context, cliRegistry = registry,
            protectedPackagesProvider = { checks++; emptySet() },
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            pendingApprovalEnqueuer = { enqueued = true },
            pluginInvoker = { _, _, _, _ -> invoked = true; JSONObject() },
        )
        val report = AutomationDryRunEngine(
            context, stateProvider = { AutomationState(true, true, true, 80) },
            stepExecutor = executor,
            wakeupProbes = WakeupProbes({ false }, { false }, { false }, { false }),
        ).dryRun(AutomationSpec(steps = listOf(
            WorkflowStep("read", WorkflowStepKind.CLI, "Read", cliNamespace = "sensor", cliAction = "read"),
        )))
        assertEquals(2, checks)
        assertEquals(DryRunStepOutcomeKind.FAILED_READ_ONLY, report.steps.single().outcome)
        val plugin = WorkflowStep("status", WorkflowStepKind.PLUGIN2, "Check", pluginId = "example", cliAction = "status")
        assertTrue(executor.executeReadOnly(plugin, "dry", "").result is AgentTaskExecutionResult.Failed)
        assertFalse(invoked)
        assertFalse(enqueued)
    }

    @Test
    fun dryRunCreateAndTestAndTraceWorkViaAutomationToolsWithZeroSideEffects() = runBlocking(Dispatchers.IO) {
        val registry = NexoCliBridgeRegistryImpl()
        val writeSideEffects = AtomicInteger(0)
        registry.register(
            object : CliBridgeHandler {
                override val namespace: String = "sensor"
                override fun commands(): List<CliBridgeCommand> = listOf(
                    CliBridgeCommand("sensor", "read", "Read sensor", EffectClass.READ),
                    CliBridgeCommand("sensor", "toggle", "Toggle sensor", EffectClass.NON_IDEMPOTENT_WRITE),
                )
                override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
                    if (request.action == "toggle") writeSideEffects.incrementAndGet()
                    return CliBridgeResponse.ok("""{"action":"${request.action}","value":42}""")
                }
            },
        )
        val stepExecutor = DeterministicStepExecutor(
            context = context,
            cliRegistry = registry,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
        )
        val dryRunEngine = AutomationDryRunEngine(
            context = context,
            stateProvider = { AutomationState(charging = true, network = true, unlocked = true, battery = 80) },
            stepExecutor = stepExecutor,
            wakeupProbes = WakeupProbes(
                isRootPrivilegedReady = { false },
                isDozeWhitelisted = { true },
                isHookKeepAliveReady = { false },
                canScheduleExactAlarms = { true },
            ),
        )
        val workflowJson = JSONObject()
            .put("condition", JSONObject().put("charging", true).put("minimumBattery", 50))
            .put("timeoutSeconds", 120)
            .put(
                "steps",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "read_sensor")
                            .put("kind", "CLI")
                            .put("title", "读取传感器")
                            .put("cliNamespace", "sensor")
                            .put("cliAction", "read"),
                    )
                    .put(
                        JSONObject()
                            .put("id", "toggle_sensor")
                            .put("kind", "CLI")
                            .put("title", "切换开关")
                            .put("cliNamespace", "sensor")
                            .put("cliAction", "toggle"),
                    ),
            )

        // 1. dry_run requires NO confirmed=true and executes zero write side effects.
        val dryRunResp = JSONObject(
            AgentAutomationTools.execute(
                context = context,
                args = JSONObject().put("action", "dry_run").put("workflow", workflowJson),
                writesAllowed = false,
                dryRunEngine = dryRunEngine,
            ),
        )
        assertTrue(dryRunResp.getBoolean("ok"))
        assertTrue(dryRunResp.getBoolean("dryRun"))
        assertFalse(dryRunResp.getBoolean("sideEffectsExecuted"))
        assertEquals(0, dryRunResp.getInt("tokensUsed"))
        assertEquals(0, writeSideEffects.get())
        val drySteps = dryRunResp.getJSONArray("steps")
        assertEquals(DryRunStepOutcomeKind.EXECUTED_READ_ONLY.wireValue, drySteps.getJSONObject(0).getString("outcome"))
        assertEquals(DryRunStepOutcomeKind.PREVIEW_WRITE_ALLOWED.wireValue, drySteps.getJSONObject(1).getString("outcome"))

        // 2. create_and_test saves task AND immediately returns dry-run verification report.
        val createResp = JSONObject(
            AgentAutomationTools.execute(
                context = context,
                args = JSONObject()
                    .put("action", "create_and_test")
                    .put("confirmed", true)
                    .put("title", "传感器确定性任务")
                    .put("prompt", "读取并切换传感器")
                    .put("workflow", workflowJson),
                writesAllowed = true,
                dryRunEngine = dryRunEngine,
            ),
        )
        assertTrue(createResp.getBoolean("ok"))
        val taskId = createResp.getString("id")
        assertTrue(createResp.getJSONObject("dryRun").getBoolean("pureDeterministic"))
        assertEquals(0, writeSideEffects.get())

        // 3. Record a deterministic run + trace events and inspect via `trace` tool + continueInChat!
        val db = AgentTaskDatabase.get(context)
        val dao = db.agentTaskDao()
        val runId = requireNotNull(AgentTaskRepository(dao).runNow(taskId))
        dao.appendEvent(
            runId,
            "CONDITION_EVALUATED",
            JSONObject().put("matched", true).put("elapsedMs", 1).put("tokensUsed", 0).toString(),
            1_000L,
        )
        dao.appendEvent(
            runId,
            "STEP_FINISHED",
            JSONObject().put("step", "read_sensor").put("title", "读取传感器").put("kind", "CLI")
                .put("deterministic", true).put("tokensUsed", 0).put("elapsedMs", 2).put("success", true).toString(),
            1_010L,
        )

        val traceResp = JSONObject(
            AgentAutomationTools.execute(
                context = context,
                args = JSONObject().put("action", "trace").put("runId", runId),
                writesAllowed = false,
            ),
        )
        assertTrue(traceResp.getBoolean("ok"))
        val traceJson = traceResp.getJSONObject("trace")
        assertTrue(traceJson.getBoolean("zeroTokenRun"))
        assertEquals(0, traceJson.getInt("totalTokensUsed"))
        assertEquals(1, traceJson.getJSONArray("steps").length())

        val continued = TaskExecutionTrace.continueInChat(context, runId, nowMs = 2_000L)
        assertNotNull(continued)
        assertTrue(continued!!.draft.zeroTokenRun)
        assertTrue(continued.draft.prompt.contains("传感器确定性任务"))
        val savedConv = NexoDatabase.get(context).conversationDao().conversationIdentities()
            .firstOrNull { it.id == continued.conversationId }
        assertNotNull(savedConv)
        val draftRepo = ConversationDraftRepository.get(context)
        val storedDraft = draftRepo.load(draftRepo.open(ConversationSubject.chat(continued.conversationId)))
        assertEquals(continued.draft.prompt, storedDraft?.text)
    }

    @Test
    fun wakeupLadderDegradesDeterministicallyAcrossAllFourTiers() {
        val tier1 = TaskWakeupLadder.resolve(
            context,
            WakeupProbes(
                isRootPrivilegedReady = { true },
                isDozeWhitelisted = { true },
                isHookKeepAliveReady = { true },
                canScheduleExactAlarms = { true },
            ),
        )
        assertEquals(JobWakeupTier.TIER_1_ROOT_PRIVILEGED, tier1.tier)

        val tier2 = TaskWakeupLadder.resolve(
            context,
            WakeupProbes(
                isRootPrivilegedReady = { false },
                isDozeWhitelisted = { false },
                isHookKeepAliveReady = { true },
                canScheduleExactAlarms = { true },
            ),
        )
        assertEquals(JobWakeupTier.TIER_2_HOOK_KEEPALIVE, tier2.tier)

        val tier3 = TaskWakeupLadder.resolve(
            context,
            WakeupProbes(
                isRootPrivilegedReady = { false },
                isDozeWhitelisted = { false },
                isHookKeepAliveReady = { false },
                canScheduleExactAlarms = { true },
            ),
        )
        assertEquals(JobWakeupTier.TIER_3_EXACT_ALARM, tier3.tier)

        val tier4 = TaskWakeupLadder.resolve(
            context,
            WakeupProbes(
                isRootPrivilegedReady = { false },
                isDozeWhitelisted = { false },
                isHookKeepAliveReady = { false },
                canScheduleExactAlarms = { false },
            ),
        )
        assertEquals(JobWakeupTier.TIER_4_WORKMANAGER_FALLBACK, tier4.tier)
        assertFalse(tier4.exactAlarmArmed)
    }
}
