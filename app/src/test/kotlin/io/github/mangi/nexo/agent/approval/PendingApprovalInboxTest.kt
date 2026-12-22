package io.github.mangi.nexo.agent.approval

import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import android.app.Application
import android.app.NotificationManager
import io.github.mangi.nexo.application.approval.PendingApprovalInboxService
import io.github.mangi.nexo.storage.NexoRunDatabase
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunCommand
import io.github.zhh_lgtm.nexo.kernel.api.RunCommandResult
import io.github.zhh_lgtm.nexo.kernel.api.RunEventEnvelope
import io.github.zhh_lgtm.nexo.kernel.api.RunGateway
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.kernel.api.RunStatusSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.RunSubmission
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import io.github.mangi.nexo.application.approval.ApprovalRunOwner
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PendingApprovalInboxTest {
    @Test fun nestedResumesAndChildApprovalsFollowParentWithoutLeakingOtherSessions() = runBlocking {
        val owner = io.github.mangi.nexo.agent.runtime.NexoRunMapper.canonicalSessionId("A")
        val other = io.github.mangi.nexo.agent.runtime.NexoRunMapper.canonicalSessionId("B")
        val canonical = io.github.mangi.nexo.agent.runtime.NexoRunMapper.canonicalRunId("非标准").value
        val records = mapOf(
            canonical to ApprovalRunOwner(owner),
            "child" to ApprovalRunOwner(other, "非标准-resume-1-resume-2"),
            "child-resume-foreign" to ApprovalRunOwner(other),
            "loop" to ApprovalRunOwner(null, "loop"),
        )
        val items = listOf("child", "非标准", "child-resume-1", "child-resume-foreign", "loop").map { pending(it, it) }
        val actual = io.github.mangi.nexo.application.approval.ownedApprovals(items, "A") { records[it] }
        assertEquals(items.take(3), actual)
    }

    @Test fun approvalIndexSharesLookupsAndRetainsParentAndResumeOwnership() = runBlocking {
        val owner = io.github.mangi.nexo.agent.runtime.NexoRunMapper.canonicalSessionId("A")
        val other = io.github.mangi.nexo.agent.runtime.NexoRunMapper.canonicalSessionId("B")
        val records = mapOf(
            "root" to ApprovalRunOwner(owner),
            "child" to ApprovalRunOwner(other, "root"),
        )
        val items = listOf("child", "child-resume-1", "root", "missing").map { pending(it, it) }
        val calls = mutableMapOf<String, Int>()
        val index = io.github.mangi.nexo.application.approval.indexApprovalsBySession(items) { id ->
            calls[id] = (calls[id] ?: 0) + 1
            records[id]
        }
        assertEquals(items.take(3), index[owner])
        assertTrue(other !in index)
        assertTrue(calls.values.all { it == 1 })
    }

    @Test fun switchingAndReopeningConversationNeverShowsOrphansOrAnotherApproval() = runBlocking {
        val a = pending("a", "run-a")
        val b = pending("b", "run-b")
        val items = listOf(a, pending("missing", "unknown"), b)
        val sessions = mapOf("run-a" to "A", "run-b" to "B")
        suspend fun visible(id: String) = io.github.mangi.nexo.application.approval.approvalsForConversation(items, id) { run ->
            sessions[run]?.let { io.github.mangi.nexo.agent.runtime.NexoRunMapper.canonicalSessionId(it) }
        }
        assertEquals(listOf(a), visible("A"))
        assertEquals(listOf(b), visible("B"))
        assertTrue(visible("closed").isEmpty())
        assertEquals(listOf(a), visible("A"))
    }


    @Test fun inboxOpeningKeepsConversationScopeAndGlobalEntryClearsIt() {
        PendingApprovalInboxService.openSheet("conversation-a")
        assertTrue(PendingApprovalInboxService.sheetOpen.value)
        assertEquals("conversation-a", PendingApprovalInboxService.sheetConversationId.value)
        PendingApprovalInboxService.closeSheet()
        assertFalse(PendingApprovalInboxService.sheetOpen.value)
        PendingApprovalInboxService.openSheet()
        assertTrue(PendingApprovalInboxService.sheetOpen.value)
        assertEquals(null, PendingApprovalInboxService.sheetConversationId.value)
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private val dispatchedCommands = mutableListOf<Pair<RunId, RunCommand>>()

    private val fakeGateway = object : RunGateway {
        override suspend fun submit(submission: RunSubmission): RunId = submission.runId
        override fun events(runId: RunId, afterSequence: Long): Flow<RunEventEnvelope> = emptyFlow()
        override suspend fun command(runId: RunId, command: RunCommand): RunCommandResult {
            dispatchedCommands += runId to command
            return RunCommandResult(accepted = true, runId = runId, state = RunState.RUNNING)
        }
        override suspend fun status(runId: RunId): RunStatusSnapshot? = null
        override suspend fun activeRuns(): List<RunStatusSnapshot> = emptyList()
    }

    @Before
    fun setUp() {
        dispatchedCommands.clear()
        RunSessionApprovalGrants.clearAllForTests()
        PendingApprovalNotifier.clearTrackedForTests()
        PendingApprovalInboxService.resetForTests()
        PendingApprovalInboxService.bindRunGatewayProvider { fakeGateway }
    }

    @After
    fun tearDown() {
        PendingApprovalInboxService.resetForTests()
        RunSessionApprovalGrants.clearAllForTests()
        NexoRunDatabase.closeForTests()
    }

    private fun pending(id: String, runId: String = "run-inbox") = PendingApprovalItem(
        approvalId = id, runId = runId, toolName = "write_file",
        origin = PolicyOrigin.LOCAL_USER, risk = PolicyRisk.STANDARD_WRITE,
        status = PendingApprovalStatus.PENDING, title = "write", who = "user",
        what = "write", target = "file", reason = "confirm",
        createdAtMs = 100L, expiresAtMs = 500L,
    )

    @Test fun legacyRemoteItemCannotDispatchOrGrantToALocalRun() = runBlocking {
        PendingApprovalInboxService.setClockForTests { 200L }
        val item = pending("legacy-remote").copy(origin = PolicyOrigin.A2A_REMOTE, learnable = true, scopeKey = "file")
        val repo = PendingApprovalInboxRepository(context) { 200L }
        repo.enqueue(item)
        val result = PendingApprovalInboxService.approve(context, item.approvalId)
        assertFalse(result.accepted)
        assertEquals("A2A_REAUTH_REQUIRED", result.code)
        assertEquals(PendingApprovalStatus.REJECTED, repo.find(item.approvalId)?.status)
        assertTrue(dispatchedCommands.isEmpty())
    }

    @Test fun brokenOptionalPreferencesCannotLoseAnAuditedApproval() = runBlocking {
        PendingApprovalInboxService.setClockForTests { 200L }
        val item = pending("approved-learning").copy(learnable = true, scopeKey = "file", argumentsDigest = "digest")
        val repo = PendingApprovalInboxRepository(context) { 200L }
        repo.enqueue(item)
        val prefs = context.getSharedPreferences("nexo_execution_approval_v1", 0)
        assertTrue(prefs.edit().putString("preferences", "broken").commit())
        assertTrue(PendingApprovalInboxService.approve(context, item.approvalId).accepted)
        assertEquals("broken", prefs.getString("preferences", null))
        assertTrue(executionAudit(context).records().any {
            it.optString("type") == "local_user_decision" && it.optString("request_id") == item.approvalId
        })
        assertFalse(PendingApprovalInboxService.approve(context, item.approvalId).accepted)
        assertEquals(1, dispatchedCommands.size)
    }

    @Test fun requiredAuditFailureStillBlocksDispatch() = runBlocking {
        PendingApprovalInboxService.setClockForTests { 200L }
        val item = pending("audit-failure").copy(learnable = true, scopeKey = "file", argumentsDigest = "digest")
        val repo = PendingApprovalInboxRepository(context) { 200L }
        repo.enqueue(item)
        val prefs = context.getSharedPreferences("nexo_execution_approval_v1", 0)
        assertTrue(prefs.edit().putInt("audit", 1).commit())
        val error = runCatching { PendingApprovalInboxService.approve(context, item.approvalId) }.exceptionOrNull()
        assertTrue(error is ClassCastException)
        assertTrue(dispatchedCommands.isEmpty())
    }


    @Test fun scopeCannotBeRaisedAndCancellationOnlyClosesPendingRowsForThatRun() = runBlocking {
        val repo = PendingApprovalInboxRepository(context) { 200L }
        listOf(pending("p1"), pending("p2"), pending("p3"), pending("p4", "other")).forEach { repo.enqueue(it) }
        val result = repo.resolve("p3", true, ApprovalGrantScope.FOR_THIS_RUN)
        assertTrue(result is PendingApprovalInboxRepository.ResolutionOutcome.Resolved)
        assertEquals(PendingApprovalStatus.APPROVED_ONCE, repo.find("p3")?.status)
        repo.cancelForRun("run-inbox")
        assertEquals(PendingApprovalStatus.CANCELLED, repo.find("p1")?.status)
        assertEquals(PendingApprovalStatus.CANCELLED, repo.find("p2")?.status)
        assertEquals(PendingApprovalStatus.APPROVED_ONCE, repo.find("p3")?.status)
        assertEquals(PendingApprovalStatus.PENDING, repo.find("p4")?.status)
        val conflict = runCatching { repo.enqueue(pending("p3")) }.exceptionOrNull()
        assertEquals("APPROVAL_ID_CONFLICT", conflict?.message)
        assertEquals(PendingApprovalStatus.APPROVED_ONCE, repo.find("p3")?.status)
    }

    @Test fun failedChildCheckpointRevokesOnlyTheTransferredTicketAndPropagatesTheCause() = runBlocking {
        val repo = PendingApprovalInboxRepository(context) { 200L }
        val request = repo.enqueue(pending("broken-child", "sub").copy(toolCallId = "call"))
        repo.enqueue(pending("same-parent", "root"))
        // A stateful exception keeps its identity through coroutine stack trace recovery.
        class CheckpointFailure(val ticket: String) : IllegalStateException("checkpoint unavailable")
        val failure = CheckpointFailure(request.approvalId)
        val observed = runCatching {
            repo.linkAndSuspendChild(request, "sub", RunId("root"), "delegate", "worker", "call") {
                throw failure
            }
        }.exceptionOrNull()
        org.junit.Assert.assertSame(failure, observed)
        assertEquals("root", repo.find("broken-child")?.runId)
        assertEquals(PendingApprovalStatus.CANCELLED, repo.find("broken-child")?.status)
        assertEquals(PendingApprovalStatus.PENDING, repo.find("same-parent")?.status)
    }

    @Test fun parentLinkRequiresTheExactChildRequestAndAStillPendingRow() = runBlocking {
        val repo = PendingApprovalInboxRepository(context) { 200L }
        val request = repo.enqueue(pending("child", "root").copy(toolCallId = "call"))
        val root = RunId("root")
        val enriched = org.json.JSONObject(request.summaryJson).put("child_run_id", "sub").toString()
        assertFalse(repo.linkChild(request.copy(toolCallId = "other"), "sub", root, enriched))
        assertFalse(repo.linkChild(request, "sub", RunId("other"), enriched))
        assertTrue(repo.linkChild(request, "sub", root, enriched))
        assertFalse(repo.linkChild(request, "sub", root, enriched))
        repo.enqueue(pending("same-time", "root"))
        assertEquals("same-time", repo.latestForRun("root")?.approvalId)
        assertFalse(repo.cancelLinked(request))
        assertTrue(repo.cancelLinked(request.copy(summaryJson = enriched)))
        assertEquals(PendingApprovalStatus.PENDING, repo.find("same-time")?.status)
        assertEquals(PendingApprovalStatus.CANCELLED, repo.find("child")?.status)
    }

    @Test fun automationCliGetsOneMatchingInlineRetryWithoutResumingTheBackgroundTask() = runBlocking {
        PendingApprovalInboxService.setClockForTests { 200L }
        PendingApprovalInboxService.setAutomationTaskResumerForTests { _, _, _, _, _ ->
            throw AssertionError("CLI approvals have no suspended workflow step")
        }
        val item = pending("cli-apr-automation", "daemon:sync").copy(
            origin = PolicyOrigin.AUTOMATION_TASK, toolName = "nexo_cli.notify.send", argumentsDigest = "digest",
        )
        val repo = PendingApprovalInboxRepository(context) { 200L }
        repo.enqueue(item)
        assertTrue(PendingApprovalInboxService.approve(context, item.approvalId).accepted)
        assertTrue(dispatchedCommands.isEmpty())
        assertFalse(RunSessionApprovalGrants.consumeOnce(item.runId, item.toolName, "other"))
        assertTrue(RunSessionApprovalGrants.consumeOnce(item.runId, item.toolName, item.argumentsDigest))
        assertFalse(RunSessionApprovalGrants.consumeOnce(item.runId, item.toolName, item.argumentsDigest))
    }

    @Test fun failedOrTransferredResumeCannotReuseOriginalOneShotGrant() = runBlocking {
        PendingApprovalInboxService.setClockForTests { 200L }
        val repo = PendingApprovalInboxRepository(context) { 200L }
        PendingApprovalInboxService.bindRunGatewayProvider(null)
        val orphan = pending("no-gateway")
        repo.enqueue(orphan)
        assertFalse(PendingApprovalInboxService.approve(context, orphan.approvalId).accepted)
        assertFalse(RunSessionApprovalGrants.consumeOnce(orphan.runId, orphan.toolName, orphan.argumentsDigest))
        for (accepted in listOf(false, true)) {
            val item = pending("transfer-$accepted")
            repo.enqueue(item)
            PendingApprovalInboxService.bindRunGatewayProvider {
                object : RunGateway by fakeGateway {
                    override suspend fun command(runId: RunId, command: RunCommand) =
                        RunCommandResult(accepted, runId, reasonCode = if (accepted) "APPROVED_RESUMED" else "RESUME_UNAVAILABLE")
                }
            }
            val result = PendingApprovalInboxService.approve(context, item.approvalId)
            assertEquals(accepted, result.accepted)
            assertFalse(RunSessionApprovalGrants.consumeOnce(item.runId, item.toolName, item.argumentsDigest))
        }
    }

    @Test fun acceptedReplyFromDifferentRunCannotGrantEitherOwner() = runBlocking {
        PendingApprovalInboxService.setClockForTests { 200L }
        val item = pending("mismatched-reply").copy(allowForThisRunOption = true)
        PendingApprovalInboxRepository(context) { 200L }.enqueue(item)
        val different = RunId("other-run")
        PendingApprovalInboxService.bindRunGatewayProvider {
            object : RunGateway by fakeGateway {
                override suspend fun command(runId: RunId, command: RunCommand) =
                    RunCommandResult(true, different, state = RunState.RUNNING)
            }
        }
        val result = PendingApprovalInboxService.approve(context, item.approvalId, ApprovalGrantScope.FOR_THIS_RUN)
        assertFalse(result.accepted)
        assertEquals("RESUME_UNAVAILABLE", result.code)
        assertEquals(different, result.gatewayResult?.runId)
        for (id in listOf(item.runId, different.value)) {
            assertFalse(RunSessionApprovalGrants.isGrantedForRun(id, item.toolName))
            assertFalse(RunSessionApprovalGrants.consumeOnce(id, item.toolName, item.argumentsDigest))
        }
    }

    @Test fun cancellationAfterDurableAutomationDecisionDoesNotReissueIt() = runBlocking {
        PendingApprovalInboxService.setClockForTests { 200L }
        val item = pending("auto-appr-stop").copy(origin = PolicyOrigin.AUTOMATION_TASK)
        val repo = PendingApprovalInboxRepository(context) { 200L }
        repo.enqueue(item)
        var calls = 0
        PendingApprovalInboxService.setAutomationTaskResumerForTests { _, run, approved, ticket, _ ->
            calls++
            assertEquals(item.runId, run)
            assertTrue(approved)
            assertEquals(item.approvalId, ticket)
            throw kotlinx.coroutines.CancellationException("stop")
        }
        val failure = runCatching { PendingApprovalInboxService.approve(context, item.approvalId) }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertEquals(PendingApprovalStatus.APPROVED_ONCE, repo.find(item.approvalId)?.status)
        assertEquals("APPROVAL_ALREADY_RESOLVED", PendingApprovalInboxService.approve(context, item.approvalId).code)
        assertEquals(1, calls)
        assertTrue(dispatchedCommands.isEmpty())
        assertFalse(RunSessionApprovalGrants.consumeOnce(item.runId, item.toolName, item.argumentsDigest))
    }

    @Test fun staleParentLinkAndStaleApprovalCannotOverwriteEachOther() = runBlocking {
        val repo = PendingApprovalInboxRepository(context) { 200L }
        repo.enqueue(pending("link"))
        val dao = NexoRunDatabase.get(context).pendingApprovalDao()
        val row = requireNotNull(dao.find("link"))
        assertEquals(1, dao.linkParent("link", row.runId, row.summaryJson, "parent", row.summaryJson))
        assertEquals(0, dao.resolveIfPending("link", "APPROVED_ONCE", 200L, row.runId, row.summaryJson))
        assertTrue(repo.resolve("link", false) is PendingApprovalInboxRepository.ResolutionOutcome.Resolved)
        assertEquals(0, dao.linkParent("link", "parent", row.summaryJson, "other", row.summaryJson))
        assertEquals(PendingApprovalStatus.REJECTED, repo.find("link")?.status)
        assertEquals("parent", repo.find("link")?.runId)
    }

    @Test fun unknownRedLineOrCorruptRecordNeverDispatchesOrCreatesGrant() = runBlocking {
        PendingApprovalInboxService.setClockForTests { 200L }
        val repo = PendingApprovalInboxRepository(context) { 200L }
        val dao = NexoRunDatabase.get(context).pendingApprovalDao()
        for ((i, text) in listOf("{", "{}", """{"red_line":"unknown","allow_for_this_run":true}""").withIndex()) {
            val id = "corrupt-$i"
            repo.enqueue(pending(id))
            val row = requireNotNull(dao.find(id))
            assertEquals(1, dao.linkParent(id, row.runId, row.summaryJson, row.runId, text))
            assertFalse(PendingApprovalInboxService.approve(context, id, ApprovalGrantScope.FOR_THIS_RUN).accepted)
            assertEquals("PENDING", dao.find(id)?.status)
        }
        repo.enqueue(pending("valid"))
        assertEquals(listOf("valid"), repo.listPending().map { it.approvalId })
        assertTrue(dispatchedCommands.isEmpty())
        assertFalse(RunSessionApprovalGrants.isGrantedForRun("run-inbox", "write_file"))
    }

    @Test
    fun endToEndSuspendPersistNotifyObserveApproveAndRejectDuplicates() = runBlocking {
        var now = 1_700_000_000_000L
        PendingApprovalInboxService.setClockForTests { now }
        val repo = PendingApprovalInboxRepository(context, clock = { now })

        val item = PendingApprovalItem(
            approvalId = "apr-inbox-1",
            runId = "run-inbox-1",
            toolName = "terminal",
            origin = PolicyOrigin.LOCAL_USER,
            risk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
            status = PendingApprovalStatus.PENDING,
            title = "高风险终端命令",
            who = "本地对话任务",
            what = "执行终端命令",
            target = "terminal",
            reason = "需要你确认后继续执行",
            redLine = null,
            allowForThisRunOption = true,
            learnable = false,
            argumentsDigest = "digest-1",
            createdAtMs = now,
            expiresAtMs = now + PendingApprovalInboxRepository.DEFAULT_TTL_MS,
        )

        val request = repo.enqueue(item)
        assertEquals("apr-inbox-1", request.approvalId)
        assertEquals(RunId("run-inbox-1"), request.runId)

        // Notification posted on channel nexo_pending_approvals.
        assertTrue(PendingApprovalNotifier.notifyPending(context, item))
        val nm = context.getSystemService(NotificationManager::class.java)
        assertNotNull(nm.getNotificationChannel(PendingApprovalNotifier.CHANNEL_ID))
        assertTrue(PendingApprovalNotifier.isTrackedPosted(item.approvalId))
        assertTrue(Shadows.shadowOf(nm).allNotifications.isNotEmpty())

        // UI-facing service Flow emits the pending item without UI touching DB directly.
        val observed = PendingApprovalInboxService.observePending(context).first()
        assertEquals(1, observed.size)
        assertEquals("apr-inbox-1", observed.single().approvalId)

        // Approve FOR_THIS_RUN dispatches RunCommand.Approve to RunGateway & cancels notification.
        val approved = PendingApprovalInboxService.approve(
            context = context,
            approvalId = "apr-inbox-1",
            scope = ApprovalGrantScope.FOR_THIS_RUN,
        )
        assertTrue(approved.accepted)
        assertEquals(PendingApprovalStatus.APPROVED_RUN, approved.item?.status)
        assertFalse(PendingApprovalNotifier.isTrackedPosted("apr-inbox-1"))
        assertEquals(1, dispatchedCommands.size)
        val (dispatchedRun, dispatchedCmd) = dispatchedCommands.single()
        assertEquals(RunId("run-inbox-1"), dispatchedRun)
        assertTrue(dispatchedCmd is RunCommand.Approve)
        assertEquals(ApprovalGrantScope.FOR_THIS_RUN, (dispatchedCmd as RunCommand.Approve).scope)
        assertTrue(RunSessionApprovalGrants.isGrantedForRun("run-inbox-1", "terminal"))

        // Duplicate resolution is atomically rejected.
        val duplicate = PendingApprovalInboxService.approve(context, "apr-inbox-1", ApprovalGrantScope.ONCE)
        assertFalse(duplicate.accepted)
        assertEquals("APPROVAL_ALREADY_RESOLVED", duplicate.code)
        assertEquals(1, dispatchedCommands.size)
    }

    @Test
    fun expiredPendingApprovalCannotBeApprovedAndRedLineClampsToOnce() = runBlocking {
        var now = 1_700_000_000_000L
        PendingApprovalInboxService.setClockForTests { now }
        val repo = PendingApprovalInboxRepository(context, clock = { now })

        val expiring = PendingApprovalItem(
            approvalId = "apr-expire-1",
            runId = "run-expire-1",
            toolName = "web_search",
            origin = PolicyOrigin.LOCAL_USER,
            risk = PolicyRisk.EXTERNAL_EGRESS,
            status = PendingApprovalStatus.PENDING,
            title = "高敏外发确认",
            who = "本地对话任务",
            what = "web_search",
            target = "https://example.invalid",
            reason = "命中红线 4",
            redLine = HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS,
            allowForThisRunOption = false,
            learnable = false,
            createdAtMs = now,
            expiresAtMs = now + PendingApprovalInboxRepository.DEFAULT_TTL_MS,
        )
        repo.enqueue(expiring)

        // Advance clock past 24h TTL.
        now += PendingApprovalInboxRepository.DEFAULT_TTL_MS + 1_000L
        val expiredAttempt = PendingApprovalInboxService.approve(context, "apr-expire-1", ApprovalGrantScope.ONCE)
        assertFalse(expiredAttempt.accepted)
        assertEquals("APPROVAL_EXPIRED", expiredAttempt.code)
        assertEquals(0, dispatchedCommands.size)
        assertEquals(PendingApprovalStatus.EXPIRED, repo.latestForRun("run-expire-1")?.status)

        // Red-line item resolved before expiry clamps FOR_THIS_RUN to ONCE and dispatches Reject/Approve cleanly.
        val activeRedLine = expiring.copy(
            approvalId = "apr-redline-1",
            runId = "run-redline-1",
            createdAtMs = now,
            expiresAtMs = now + PendingApprovalInboxRepository.DEFAULT_TTL_MS,
        )
        repo.enqueue(activeRedLine)
        val approvedRedLine = PendingApprovalInboxService.approve(
            context, "apr-redline-1", ApprovalGrantScope.FOR_THIS_RUN,
        )
        assertTrue(approvedRedLine.accepted)
        assertEquals(PendingApprovalStatus.APPROVED_ONCE, approvedRedLine.item?.status)
        assertFalse(RunSessionApprovalGrants.isGrantedForRun("run-redline-1", "web_search"))

        val rejectItem = activeRedLine.copy(approvalId = "apr-reject-1", runId = "run-reject-1")
        repo.enqueue(rejectItem)
        val rejected = PendingApprovalInboxService.reject(context, "apr-reject-1", "用户拒绝")
        assertTrue(rejected.accepted)
        assertEquals(PendingApprovalStatus.REJECTED, rejected.item?.status)
        assertTrue(dispatchedCommands.last().second is RunCommand.Reject)
    }
}
