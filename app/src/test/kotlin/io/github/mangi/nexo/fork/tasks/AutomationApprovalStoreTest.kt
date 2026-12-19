package io.github.mangi.nexo.fork.tasks

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AutomationApprovalStoreTest {
    private lateinit var context: Context
    private lateinit var inbox: PendingApprovalInboxRepository
    private var now = 1_000L
    private val called = AtomicInteger()
    private val step = WorkflowStep(
        id = "sync", kind = WorkflowStepKind.PLUGIN2, title = "sync", pluginId = "dev.test",
        cliAction = "sync", actionArgsJson = """{"to":"local"}""",
    )

    @Before
    fun prepare() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        inbox = PendingApprovalInboxRepository(context) { now }
        RunSessionApprovalGrants.clearAllForTests()
    }

    @After
    fun release() {
        RunSessionApprovalGrants.clearAllForTests()
        DatabaseRegistry.deleteAllForTests(context)
    }

    private fun executor(mode: AgentPermissionMode = AgentPermissionMode.MANUAL_APPROVAL) = DeterministicStepExecutor(
        context,
        permissionModeProvider = { mode },
        protectedPackagesProvider = { emptySet() },
        clock = { now },
        pendingApprovalEnqueuer = { inbox.enqueue(it) },
        pluginInvoker = { _, _, _, _ ->
            called.incrementAndGet()
            JSONObject().put("ok", true)
        },
    )

    private suspend fun request() = requireNotNull(executor().execute(step, "dispatch", taskRunId = "task").approvalId)

    private suspend fun waiting(
        id: String,
        value: WorkflowStep = step,
        started: Boolean = false,
        owner: String = id,
    ): String {
        val ticket = requireNotNull(executor().execute(step, "dispatch-$id", taskRunId = owner).approvalId)
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        val def = AgentTaskDefinitionEntity(
            "def-$id", "sync", AgentTaskRunKind.CHAT, "default", "sync", policyJson = AutomationSpec(listOf(value)).json(),
            createdAt = now, updatedAt = now,
        )
        dao.insertDefinition(def)
        val checkpoint = WorkflowCheckpoint(
            pendingApprovalId = ticket, stepStarted = started, workflowStartedAt = now,
            definitionFingerprint = def.workflowFingerprint(),
        )
        dao.insertRunIfAbsent(AgentTaskRunEntity(
            id, def.id, null, now, 1, "manual:$id", AgentTaskState.WAITING_AUTH,
            createdAt = now, startedAt = now, updatedAt = now, workflowCheckpointJson = checkpoint.json(),
        ))
        return ticket
    }

    private fun recovering() = AgentTaskCoordinator(
        AgentTaskDatabase.get(context).agentTaskDao(),
        DefaultAgentTaskRunner(
            context, stateProvider = { AutomationState(true, true, true, 90) },
            deterministicStepExecutor = executor(),
        ), clock = { now },
    )

    @Test
    fun committedDecisionSurvivesReopenAndRacingTicksWaitForItsSingleEffect() = runBlocking(Dispatchers.IO) {
        now = System.currentTimeMillis()
        val ticket = waiting("restart")
        inbox.resolve(ticket, true)
        val rejected = waiting("declined")
        inbox.resolve(rejected, false)
        AgentTaskDatabase.closeForTests()
        NexoRunDatabase.closeForTests()
        val counts = List(2) { async { recovering().tick().executedRuns } }.awaitAll()
        assertEquals(1, counts.sum())
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        assertEquals(AgentTaskState.SUCCEEDED, dao.run("restart")?.state)
        assertEquals(AgentTaskState.CANCELED, dao.run("declined")?.state)
        assertEquals(1, dao.events("restart").count { it.eventType == "RESUMED" })
        assertEquals(0, recovering().tick().executedRuns)
        assertEquals(1, called.get())
    }

    @Test
    fun automaticRecoverySkipsAmbiguousExpiredMismatchedOrConsumedEffects() = runBlocking(Dispatchers.IO) {
        now = System.currentTimeMillis()
        val expired = waiting("expired")
        inbox.resolve(expired, true)
        now = requireNotNull(inbox.find(expired)).expiresAtMs
        waiting("pending")
        inbox.resolve(waiting("started", started = true), true)
        inbox.resolve(waiting("changed", step.copy(actionArgsJson = "{}")), true)
        inbox.resolve(waiting("other", owner = "unrelated"), true)
        inbox.resolve(waiting("wrong-step", step.copy(id = "wrong")), true)
        val used = waiting("used")
        inbox.resolve(used, true)
        val first = executor().execute(step, "earlier", taskRunId = "used", pendingApprovalId = used)
        assertTrue(first.result is AgentTaskExecutionResult.Succeeded)
        assertEquals(0, recovering().tick().executedRuns)
        val dao = AgentTaskDatabase.get(context).agentTaskDao()
        for (id in listOf("expired", "pending", "started", "changed", "other", "wrong-step", "used")) {
            assertEquals(AgentTaskState.WAITING_AUTH, dao.run(id)?.state)
            assertEquals(null, dao.lease(id))
        }
        assertEquals(1, called.get())
    }

    @Test
    fun concurrentClaimAndDatabaseReopenDoNotRepeatEffect() = runBlocking(Dispatchers.IO) {
        val id = request()
        inbox.resolve(id, true)
        NexoRunDatabase.closeForTests()
        val results = List(6) { index ->
            async { executor().execute(step, "dispatch-$index", taskRunId = "task", pendingApprovalId = id).result }
        }.awaitAll()
        assertEquals(1, results.count { it is AgentTaskExecutionResult.Succeeded })
        assertEquals(5, results.count { it is AgentTaskExecutionResult.Failed })
        NexoRunDatabase.closeForTests()
        val again = executor(AgentPermissionMode.FULL_ACCESS).execute(step, "next", taskRunId = "task", pendingApprovalId = id)
        assertTrue(again.result is AgentTaskExecutionResult.Failed)
        assertEquals(PendingApprovalStatus.APPROVED_ONCE, inbox.find(id)?.status)
        assertEquals(1, called.get())
    }

    @Test
    fun rejectsCrossStepWrongArgsUnresolvedExpiredAndRejectedDecisions() = runBlocking(Dispatchers.IO) {
        val id = request()
        val item = requireNotNull(inbox.find(id))
        RunSessionApprovalGrants.grantForRun("task", item.toolName, item.scopeKey)
        RunSessionApprovalGrants.grantOnce("task", id, item.toolName, item.argumentsDigest)
        suspend fun refused(value: WorkflowStep, ticket: String, owner: String = "task") {
            val result = executor().execute(value, "dispatch", taskRunId = owner, pendingApprovalId = ticket)
            assertTrue(result.result is AgentTaskExecutionResult.Failed)
        }
        refused(step, id)
        inbox.resolve(id, false)
        refused(step, id)
        val other = request()
        inbox.resolve(other, true)
        refused(step, other, "wrong")
        refused(step.copy(id = "another"), other)
        refused(step.copy(actionArgsJson = "{}"), other)
        refused(step.copy(actionArgsJson = "{}{}"), other)
        now = item.expiresAtMs
        refused(step, other)
        assertEquals(0, called.get())
    }

    @Test
    fun runGrantSurvivesRestartButNewerRefusalSupersedesIt() = runBlocking(Dispatchers.IO) {
        val id = request()
        inbox.resolve(id, true, ApprovalGrantScope.FOR_THIS_RUN)
        NexoRunDatabase.closeForTests()
        val repeat = executor().execute(step, "another-dispatch", taskRunId = "task")
        assertTrue(repeat.result is AgentTaskExecutionResult.Succeeded)
        val changed = executor().execute(step.copy(actionArgsJson = "{}"), "different", taskRunId = "task")
        val newId = requireNotNull(changed.approvalId)
        inbox.resolve(newId, false)
        NexoRunDatabase.get(context).openHelper.writableDatabase.execSQL(
            "UPDATE pending_approvals SET origin = 'AUTOMATION_TASK' WHERE approval_id = ?", arrayOf(newId),
        )
        val old = executor().execute(step, "other", taskRunId = "task", pendingApprovalId = id)
        assertTrue(old.result is AgentTaskExecutionResult.Failed)
        assertEquals(1, called.get())
    }
}
