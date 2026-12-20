package io.github.mangi.nexo.fork.meeting

import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import android.app.Application
import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.model.AgentFileReference
import io.github.mangi.nexo.agent.model.AgentFileReferenceKind
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.prompt.PromptStage
import io.github.mangi.nexo.agent.runtime.*
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import io.github.mangi.nexo.data.repository.SubagentConfigSource
import io.github.mangi.nexo.fork.a2a.A2AAgentEntity
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.mangi.nexo.fork.a2a.A2A_PROTOCOL_VERSION
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.fork.tasks.*
import io.github.mangi.nexo.ui.model.PendingFileReferenceUi
import io.github.mangi.nexo.ui.model.PendingImageUi
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Executes the actual planner -> durable task -> participant -> summary orchestration. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MeetingDelegationTest {
    @Test fun roomComparisonSettingIsIsolatedAndLegacyRoomsInherit() = runBlocking(Dispatchers.IO) {
        val host = MeetingParticipantDraft("host", "Host", "", isHost = true)
        val members = listOf(MeetingParticipantDraft("one", "One", ""), MeetingParticipantDraft("two", "Two", ""))
        val blind = MeetingRepository.createRoom(context, "Blind", host, members, blindComparison = true)
        val task = MeetingRepository.createRoom(context, "Task", host, members, blindComparison = false)
        val legacy = MeetingRepository.createRoom(context, "Legacy", host, members)
        assertEquals(true, MeetingRepository.blindComparison(context, blind))
        assertEquals(false, MeetingRepository.blindComparison(context, task))
        assertNull(MeetingRepository.blindComparison(context, legacy))
        val failure = runCatching { MeetingRepository.createRoom(context, "Invalid", host, members.take(1), blindComparison = true) }
        assertTrue(failure.isFailure)
    }

    @Test fun blindComparisonRunsIndependentWorkersAndSummarizesAbsence() = runBlocking(Dispatchers.IO) {
        val room = room()
        MeetingSettingsStore.get(context).update { it.copy(blindComparisonEnabled = true) }
        val manager = requireNotNull(context.getSystemService(android.app.ActivityManager::class.java))
        org.robolectric.Shadows.shadowOf(manager).setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply {
            availMem = 2L * 1024 * 1024 * 1024
            threshold = 128L * 1024 * 1024
            lowMemory = false
        })
        assertTrue("comparison fixture requires two slots", MeetingLoadLimit.current(context, 2) == 2)
        val entered = AtomicInteger()
        val bothEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val backend = object : Backend(planning = { error("blind comparison must not plan") }, failingParticipant = "coder") {
            override suspend fun executeSuspend(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
                if (request.promptScope.stage == PromptStage.MEETING_WORK) {
                    if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
                    kotlinx.coroutines.withTimeout(5_000) { bothEntered.await() }
                }
                return super.executeSuspend(context, request, onEvent)
            }
        }
        val outcome = MeetingRuntime.runTurnOutcome(context, room, "比较两种方案", runtime = backend)
        assertEquals(MeetingTurnOutcome.PARTIAL, outcome)
        assertEquals(0, backend.plans.get())
        val workers = backend.requests.filter { it.promptScope.stage == PromptStage.MEETING_WORK }
        assertEquals(setOf("explore", "coder"), workers.map { it.promptScope.meetingParticipant }.toSet())
        assertTrue(workers.all { "比较两种方案" in it.prompt })
        val summary = backend.requests.single { it.promptScope.stage == PromptStage.MEETING_SUMMARY }
        assertTrue("本轮缺席" in summary.prompt)
        assertTrue("explore completed assigned work" in summary.prompt)
    }

    @Test fun oversizedStageOutputIsRegisteredAndPreserved() {
        val body = "完整内容".repeat(100)
        val output = meetingStageOutput(context, "room", "task", body, 80)
        val artifactId = Regex("artifact_[a-f0-9-]+").find(output)!!.value
        val artifact = io.github.mangi.nexo.data.repository.WorkspaceArtifactStore(context).find(artifactId)!!
        assertEquals("meeting", artifact.subjectType)
        assertEquals("room", artifact.subjectId)
        assertEquals(body, java.io.File(artifact.path).readText())
        assertTrue(output.length <= 80)
    }

    @Test fun stoppedParticipantCannotBecomeFailedWorkOrBeSummarized() = runBlocking(Dispatchers.IO) {
        val room = room()
        val stop = object : RuntimeException("stop"), io.github.zhh_lgtm.nexo.run.RunStopSignal {}
        val backend = object : Backend(planning = { error("unexpected plan") }) {
            override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
                requests.add(request)
                throw stop
            }
        }
        try {
            MeetingRuntime.runTurnOutcome(context, room, "@explore 工作", runtime = backend)
            fail("expected stop")
        } catch (failure: RuntimeException) {
            assertSame(stop, failure)
        }
        val snapshot = requireNotNull(MeetingRepository.snapshot(context, room).first())
        assertEquals(MeetingTaskStatus.CANCELLED, snapshot.tasks.single().status)
        assertEquals(1, backend.requests.size)
        assertEquals(MeetingRoomStatus.FAILED, snapshot.room.status)
        assertTrue(snapshot.messages.none { it.authorType == MeetingAuthorType.HOST })
    }

    @Test fun cancellingAParticipantCancelsExactlyItsRunAndReleasesTheRoom() = runBlocking(Dispatchers.IO) {
        val room = room()
        val entered = kotlinx.coroutines.CompletableDeferred<String>()
        val backend = object : Backend(planning = { error("unexpected plan") }) {
            override suspend fun executeSuspend(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
                entered.complete(request.runId)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val run = launch { MeetingRuntime.runTurnOutcome(context, room, "@explore 工作", runtime = backend) }
        val runId = try {
            kotlinx.coroutines.withTimeout(10_000) { entered.await() }
        } finally {
            run.cancel()
            kotlinx.coroutines.withTimeout(10_000) { run.join() }
        }
        assertEquals(listOf(runId), backend.cancellations.toList())
        val snapshot = requireNotNull(MeetingRepository.snapshot(context, room).first())
        assertEquals(MeetingTaskStatus.CANCELLED, snapshot.tasks.single().status)
        val next = Backend(planning = { error("unexpected plan") })
        assertEquals(MeetingTurnOutcome.SUCCEEDED,
            MeetingRuntime.runTurnOutcome(context, room, "@explore 第二轮", runtime = next))
    }

    @Test fun queueFailureRollsBackOnlyNewRecruitAndItsAudit() = runBlocking(Dispatchers.IO) {
        val room = room()
        val db = MeetingDatabase.get(context)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_planned_queue BEFORE INSERT ON meeting_events
            WHEN NEW.type = 'task_queued' BEGIN SELECT RAISE(ABORT, 'fixture failure'); END""")
        try {
            val recruit = PlannedMeetingParticipant("expert-a", "expert", "role", "p", "m", "identity", "reason")
            try { MeetingRepository.commitPlannedDispatch(context, room, listOf(recruit),
                listOf(PlannedMeetingTask("expert-a", "work", emptyList()))); fail("expected failure") }
            catch (_: Exception) { }
            val snapshot = MeetingRepository.snapshot(context, room).first()!!
            assertEquals(setOf("general", "explore", "coder"), snapshot.participants.map { it.profileName }.toSet())
            assertTrue(snapshot.tasks.isEmpty())
            assertNull(db.meetingDao().latestEvent(room, "dynamic_agent_created"))
            assertNull(db.meetingDao().latestEvent(room, "participant_model_selected"))
        } finally { db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_planned_queue") }
    }

    @Test fun singleRecruitAndQueueCommitTogether() = runBlocking(Dispatchers.IO) {
        val room = room(withWorkers = false)
        val recruit = PlannedMeetingParticipant("expert-a", "expert", "role", "p", "m", "identity", "reason")
        val result = MeetingRepository.commitPlannedDispatch(context, room, listOf(recruit),
            listOf(PlannedMeetingTask("expert-a", "work", emptyList())))
        assertEquals("expert-a", result.participants.single().profileName)
        assertEquals("expert-a", result.tasks.single().participantProfile)
        assertEquals(1, MeetingRepository.snapshot(context, room).first()!!.tasks.size)
    }
    @Test fun recruitmentRollsBackAllMembersWhenSecondAuditWriteFails() = runBlocking(Dispatchers.IO) {
        val room = room(withWorkers = false)
        val db = MeetingDatabase.get(context)
        db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER fail_second_recruit BEFORE INSERT ON meeting_events
            WHEN NEW.type = 'participant_model_selected' AND NEW.payload_json LIKE '%expert-b%'
            BEGIN SELECT RAISE(ABORT, 'fixture failure'); END""")
        val drafts = listOf("expert-a", "expert-b").map { PlannedMeetingParticipant(it, it, "role", "p", "m", "identity", "reason") }
        try {
            try { MeetingRepository.createPlannedParticipants(context, room, drafts); fail("expected failure") }
            catch (_: Exception) { }
            val snapshot = MeetingRepository.snapshot(context, room).first()!!
            assertTrue(snapshot.participants.none { it.profileName.startsWith("expert-") })
            assertNull(db.meetingDao().latestEvent(room, "dynamic_agent_created"))
        } finally { db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_second_recruit") }
    }

    @Test fun invalidTaskGraphCannotPartiallyQueueTasks() = runBlocking(Dispatchers.IO) {
        val room = room()
        val plans = listOf(PlannedMeetingTask("explore", "first", listOf("coder")),
            PlannedMeetingTask("coder", "second", listOf("explore")))
        try { MeetingRepository.createPlannedTasks(context, room, plans); fail("expected invalid dependency graph") }
        catch (_: IllegalArgumentException) { }
        assertTrue(MeetingRepository.snapshot(context, room).first()!!.tasks.isEmpty())
    }

    @Test fun dependencyReceivesOnlyDeclaredPriorResultAndFailureBlocksExecution() = runBlocking(Dispatchers.IO) {
        val room = room()
        val plan = """{"tasks":[{"participant":"explore","instruction":"investigate"},
            {"participant":"coder","instruction":"implement","depends_on":["explore"]}]}"""
        val backend = Backend(planning = { plan })
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, room, "goal", runtime = backend))
        val coder = backend.requests.single { it.promptScope.meetingParticipant == "coder" }
        assertTrue(coder.prompt.contains("explore completed assigned work"))
        val secondRoom = room()
        val failed = Backend(planning = { plan }, failingParticipant = "explore")
        assertEquals(MeetingTurnOutcome.HANDLED, MeetingRuntime.runTurnOutcome(context, secondRoom, "goal", runtime = failed))
        assertTrue(failed.requests.none { it.promptScope.meetingParticipant == "coder" })
        assertEquals(MeetingTaskStatus.CANCELLED, MeetingRepository.snapshot(context, secondRoom).first()!!.tasks.single { it.participantProfile == "coder" }.status)
    }
    @Test fun hostOnlyWorkflowRecruitsBeforeStagesAndDoesNotExecuteTheRecruitmentAssignments() = runBlocking(Dispatchers.IO) {
        ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(id = "workflow-provider", name = "Fixture",
            baseUrl = "https://fixture.invalid/v1", apiKey = "fixture", models = listOf(
                Model(id = "workflow-model", modelId = "workflow-model", displayName = "Fixture", toolCall = true))))
        val room = MeetingRepository.createRoom(context, "Host only workflow",
            MeetingParticipantDraft("general", "主持人", "主持"), emptyList(), templateId = "M01")
        val backend = Backend(planning = { """{"create_agents":[
            {"profile_name":"idea-a","display_name":"方案专家甲","summary":"比较方案"},
            {"profile_name":"idea-b","display_name":"方案专家乙","summary":"独立评估"}],
            "tasks":[{"participant":"idea-a","instruction":"RECRUITMENT_ONLY_DO_NOT_EXECUTE"},
            {"participant":"idea-b","instruction":"RECRUITMENT_ONLY_DO_NOT_EXECUTE"}]}""" })
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, room, "比较两种方案", runtime = backend))
        val saved = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(2, saved.participants.count { !it.isHost && it.enabled })
        assertEquals(1, backend.plans.get())
        assertTrue(saved.tasks.isNotEmpty())
        assertTrue(saved.tasks.none { it.instruction == "RECRUITMENT_ONLY_DO_NOT_EXECUTE" })
        assertTrue(backend.requests.any { it.promptScope.meetingParticipant == "idea-a" })
        assertTrue(backend.requests.any { it.promptScope.meetingParticipant == "idea-b" })
    }

    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        Prefs.initLocal(context)
        DatabaseRegistry.deleteAllForTests(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        MeetingSettingsStore.get(context).update { MeetingSettings() }
    }

    @After fun close() { DatabaseRegistry.closeAllForTests(context) }

    private suspend fun room(withWorkers: Boolean = true, hostOverride: MeetingHostOverride? = null): String = MeetingRepository.createRoom(context,
        "Delegation", MeetingParticipantDraft("general", "主持人", "负责分工和汇总"),
        if (withWorkers) listOf(MeetingParticipantDraft("explore", "研究员", "查证资料"),
            MeetingParticipantDraft("coder", "工程师", "实现方案")) else emptyList(), hostOverride = hostOverride)

    private open class Backend(val planning: (Int) -> String, private val failingParticipant: String? = null) : MeetingParticipantRuntime {
        val cancellations = java.util.concurrent.ConcurrentLinkedQueue<String>()
        override suspend fun cancel(context: android.content.Context, runId: String) {
            cancellations.add(runId)
        }

        val requests = ConcurrentLinkedQueue<AgentRuntimeWire.RunRequest>()
        val plans = AtomicInteger()
        val estimates = ConcurrentLinkedQueue<Int>()
        override suspend fun configuration(
            participant: MeetingParticipantEntity,
            candidateRoutingEnabled: Boolean,
            requiresTools: Boolean,
            requiresVision: Boolean,
            estimatedInputTokens: Int,
        ): ResolvedSubagentConfig {
            estimates.add(estimatedInputTokens)
            return ResolvedSubagentConfig(
                ModelConfig(baseUrl = "https://fixture.invalid", apiKey = "fixture", model = "fixture",
                    systemPrompt = "Complete everything yourself", supportsTools = true, terminalTools = true,
                    browserTools = true, deviceDirectTools = true, subagentTools = true, hostedWebSearchEnabled = true,
                    extraBodyJson = """{"tools":[{"type":"web_search"}]}"""),
                SubagentConfigSource.PRIMARY, SubagentConfigSource.PRIMARY,
                toolsOverride = listOf("read_file", "web_search"),
            )
        }

        override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
            onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
            requests.add(request)
            if (request.promptScope.meetingParticipant == failingParticipant) {
                throw IllegalStateException("fixture worker failure")
            }
            val result = when {
                request.config.systemPrompt.contains("分工主持人") -> planning(plans.incrementAndGet())
                request.config.systemPrompt.contains("汇总主持人") -> "已汇总参与者结果"
                else -> {
                    onEvent(AgentEvent.ToolStarted(1, "read", "read_file", "{}"))
                    onEvent(AgentEvent.ToolFinished(1, "read", "read_file", "fixture", 0, 0, true))
                    "${request.promptScope.meetingParticipant.ifBlank { "host" }} completed assigned work"
                }
            }
            return AgentRuntimeWire.RunResult(request.runId, true, result)
        }
    }

    @Test fun explicitlyAddressedHostCanChooseToWorkAlone() = runBlocking(Dispatchers.IO) {
        val room = room(withWorkers = false)
        val backend = Backend(planning = { """{"mode":"solo","tasks":[],"create_agents":[]}""" })
        assertEquals(MeetingTurnOutcome.SUCCEEDED,
            MeetingRuntime.runTurnOutcome(context, room, "@general 回答这个问题", runtime = backend))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(MeetingTaskStatus.COMPLETED, snapshot.tasks.single().status)
        assertEquals("general", snapshot.tasks.single().participantProfile)
        assertEquals(1, snapshot.participants.size)
        assertTrue(snapshot.messages.any { it.authorType == MeetingAuthorType.HOST && it.content.contains("completed assigned work") })
        assertEquals(2, backend.requests.size)
        val work = backend.requests.single { it.promptScope.stage == io.github.mangi.nexo.agent.prompt.PromptStage.MEETING_WORK }
        assertTrue(work.config.systemPrompt.contains("直接回答用户"))
        assertFalse(work.config.systemPrompt.contains("输出将交给主持人汇总"))
        assertTrue(work.prompt.contains("直接向用户输出"))
    }

    @Test fun localOnlyTurnMarksItsSavedHostReplyWithoutInspectingReplyWording() = runBlocking(Dispatchers.IO) {
        val room = room(withWorkers = false)
        val backend = Backend(planning = { """{"mode":"solo","tasks":[]}""" })
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, room,
            "@general 回答问题", runtime = backend, onDeviceOnly = true))
        val reply = MeetingRepository.snapshot(context, room).first()!!.messages.last { it.authorType == MeetingAuthorType.HOST }
        assertEquals(true, MeetingRepository.notebookOnDeviceOnly(context, room, reply.content))
    }

    @Test fun cloudTurnAfterReopeningRoomKeepsPublicHistoryAndSkipsPrivatePayrollTurn() = runBlocking(Dispatchers.IO) {
        val room = room()
        val publicNote = "公开排期：周三交付样稿"
        MeetingRepository.appendMessage(context, room, MeetingAuthorType.USER, null, "You", publicNote,
            mentions = listOf("explore"), onDeviceOnly = false)
        val salary = "测试月薪 31729 元"
        val file = AgentFileReference("薪资附件 Q17", "/storage/emulated/0/payroll-Q17.csv", AgentFileReferenceKind.File)
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGMwdgn9DwADRgHM73L1cQAAAABJRU5ErkJggg=="
        val image = "data:image/png;base64,$png"
        val attachments = ConversationAttachments(
            files = listOf(PendingFileReferenceUi("payroll-file", file)),
            images = listOf(PendingImageUi("payroll-image", image, image, "image/png")),
        )
        val memberFinding = "试算差额为 816 元"
        val hostConclusion = "主持人结论：补记津贴 H62"
        val privateUserId = "payroll-user"
        val local = object : Backend(planning = { error("direct mention should bypass planning") }) {
            override suspend fun configuration(participant: MeetingParticipantEntity, candidateRoutingEnabled: Boolean,
                requiresTools: Boolean, requiresVision: Boolean, estimatedInputTokens: Int): ResolvedSubagentConfig {
                val resolved = super.configuration(participant, candidateRoutingEnabled, requiresTools, requiresVision, estimatedInputTokens)
                return resolved.copy(config = resolved.config.copy(providerId = "nexo-local-model-runtime-gguf"))
            }

            override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
                val reply = super.execute(context, request, onEvent)
                return reply.copy(content = if (request.promptScope.meetingHost) hostConclusion else memberFinding, onDeviceOnly = true)
            }
        }
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, room,
            "@explore 仅本机处理：核对$salary", attachments, runtime = local, userMessageId = privateUserId))
        val work = local.requests.single { it.promptScope.stage == PromptStage.MEETING_WORK }
        assertTrue(work.prompt.contains(salary))
        assertTrue(work.prompt.contains(file.absolutePath))
        assertEquals(1, work.images.size)
        assertTrue(local.requests.single { it.promptScope.stage == PromptStage.MEETING_SUMMARY }.prompt.contains(memberFinding))
        assertTrue(local.requests.all { it.onDeviceOnly && it.config.isEmbeddedLocalTextModel() })

        MeetingDatabase.closeForTests()
        val cloud = Backend(planning = { """{"tasks":[{"participant":"explore","instruction":"确认公开排期"}]}""" })
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, room, "列出下一次公开评审议程", runtime = cloud))
        assertEquals(listOf(PromptStage.MEETING_PLANNING, PromptStage.MEETING_WORK, PromptStage.MEETING_SUMMARY),
            cloud.requests.map { it.promptScope.stage })
        val privateTokens = listOf(salary, file.displayName, "payroll-Q17.csv", png, memberFinding, hostConclusion)
        for (request in cloud.requests) {
            val stage = request.promptScope.stage
            assertFalse("$stage unexpectedly restricted", request.onDeviceOnly)
            assertFalse(request.config.isEmbeddedLocalTextModel())
            assertTrue(request.images.isEmpty())
            assertTrue(request.history.none { "image_url" in it.contentJson })
            assertTrue("$stage lost public history", request.history.any { it.content.contains(publicNote) })
            val modelInput = listOf(request.prompt, request.config.systemPrompt, request.history.toString(), request.images.toString())
            for (token in privateTokens) assertFalse("$stage contains $token", modelInput.any { token in it })
        }

        val saved = requireNotNull(MeetingRepository.snapshot(context, room).first())
        assertEquals(attachments, saved.messageAttachments[privateUserId])
        val hostHistory = MeetingRepository.participantHistory(context, room, "general", saved.messages,
            isHost = true, includeOnDeviceHistory = true)
        val workerHistory = MeetingRepository.participantHistory(context, room, "explore", saved.messages,
            isHost = false, includeOnDeviceHistory = true)
        assertTrue(hostHistory.any { salary in it.content && file.absolutePath in it.content && png in it.contentJson })
        assertTrue(hostHistory.any { hostConclusion in it.content })
        assertTrue(workerHistory.any { memberFinding in it.content })
    }

    @Test fun hostSummaryInheritsMembersRuntimeRestriction() = runBlocking(Dispatchers.IO) {
        val room = room()
        val backend = object : Backend(planning = { """{"tasks":[{"participant":"explore","instruction":"查证资料"}]}""" }) {
            override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult =
                super.execute(context, request, onEvent).copy(onDeviceOnly = !request.promptScope.meetingHost)
        }
        assertTrue(MeetingRuntime.runTurn(context, room, "核实并汇总", runtime = backend))
        val member = backend.requests.single { it.promptScope.stage == PromptStage.MEETING_WORK }
        val summary = backend.requests.single { it.promptScope.stage == PromptStage.MEETING_SUMMARY }
        assertFalse(member.onDeviceOnly)
        assertTrue(summary.prompt.contains("explore completed assigned work"))
        assertTrue("member restriction must reach the outgoing summary request", summary.onDeviceOnly)
        val reply = MeetingRepository.snapshot(context, room).first()!!.messages.last { it.authorType == MeetingAuthorType.HOST }
        assertEquals(true, MeetingRepository.notebookOnDeviceOnly(context, room, reply.content))
    }

    @Test fun memberRestrictionBlocksRemoteHostBeforeSummaryTransport() = runBlocking(Dispatchers.IO) {
        val incoming = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            incoming.incrementAndGet()
            exchange.sendResponseHeaders(400, -1)
            exchange.close()
        }
        server.start()
        try {
            val peer = "privacy-summary-host"
            val endpoint = "http://127.0.0.1:${server.address.port}/a2a"
            val dao = A2ADatabase.get(context).dao()
            dao.upsertAgent(A2AAgentEntity(peer, "Remote host", "$endpoint/card", endpoint, null,
                A2A_PROTOCOL_VERSION, null, "manual", "{}", true, 1, 1))
            val room = MeetingRepository.createRoom(context, "Private member result",
                MeetingParticipantDraft("general", "Remote host", "汇总", providerId = "a2a:$peer"),
                listOf(MeetingParticipantDraft("explore", "Worker", "查证")))
            val backend = object : Backend(planning = { error("direct mention should bypass planning") }) {
                override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                    onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult =
                    super.execute(context, request, onEvent).copy(content = "成员返回的受限结论 R73", onDeviceOnly = true)
            }

            assertEquals(MeetingTurnOutcome.PARTIAL,
                MeetingRuntime.runTurnOutcome(context, room, "@explore 核实本周排期", runtime = backend))
            val work = backend.requests.single()
            assertEquals(PromptStage.MEETING_WORK, work.promptScope.stage)
            assertFalse(work.onDeviceOnly)
            val snapshot = requireNotNull(MeetingRepository.snapshot(context, room).first())
            assertEquals(MeetingTaskStatus.COMPLETED, snapshot.tasks.single().status)
            assertTrue(snapshot.messages.any { it.authorType == MeetingAuthorType.HOST && "无法发送给远端参与者" in it.content })
            assertEquals(0, incoming.get())
            assertTrue(dao.observeTasks().first().none { it.agentId == peer })
        } finally {
            server.stop(0)
            A2ADatabase.closeForTests()
        }
    }

    @Test fun soloHostFailureTerminatesItsTask() = runBlocking(Dispatchers.IO) {
        val room = room(withWorkers = false)
        val backend = object : Backend(planning = { """{"mode":"solo","tasks":[]}""" }) {
            override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
                if (!request.config.systemPrompt.contains("分工主持人")) throw IllegalStateException("host failure")
                return super.execute(context, request, onEvent)
            }
        }
        assertEquals(MeetingTurnOutcome.PARTIAL, MeetingRuntime.runTurnOutcome(context, room, "问题", runtime = backend))
        assertEquals(MeetingTaskStatus.FAILED, MeetingRepository.snapshot(context, room).first()!!.tasks.single().status)
    }

    @Test fun completionIsAcknowledgedOnlyAfterItsMeetingResultIsDurable() = runBlocking(Dispatchers.IO) {
        val room = room()
        val acknowledgements = ConcurrentLinkedQueue<String>()
        val backend = object : Backend(planning = { """{"tasks":[{"participant":"explore","instruction":"查证资料"}]}""" }) {
            override fun acknowledge(context: android.content.Context, runId: String): Boolean {
                val request = requests.single { it.runId == runId }
                runBlocking {
                    val dao = MeetingDatabase.get(context).meetingDao()
                    val current = MeetingRepository.snapshot(context, room).first()!!
                    if (request.config.systemPrompt.contains("分工主持人")) {
                        assertEquals("general", JSONObject(dao.latestEvent(room, "planning_result:$runId")!!.payloadJson).getString("profile"))
                    } else {
                        val committed = dao.latestEvent(room, "stream_result:$runId")!!
                        val messageId = JSONObject(committed.payloadJson).getString("message_id")
                        assertNotNull(dao.message(messageId))
                        if (!request.promptScope.meetingHost) {
                            assertEquals(MeetingTaskStatus.COMPLETED, current.tasks.single { it.resultMessageId == messageId }.status)
                        }
                    }
                }
                acknowledgements.add(runId)
                return true
            }
        }
        assertTrue(MeetingRuntime.runTurn(context, room, "核实并汇总", runtime = backend))
        assertEquals(3, backend.requests.size)
        assertEquals(backend.requests.map { it.runId }.toSet(), acknowledgements.toSet())
    }

    @Test fun roomLocalHostResponsibilitiesParticipateWithoutBypassingStageRestrictions() = runBlocking(Dispatchers.IO) {
        val room = room(hostOverride = MeetingHostOverride("临时审查主持", "本会议按独立证据比较分歧，明确列出未决项。"))
        val backend = Backend(planning = { """{"tasks":[{"participant":"explore","instruction":"核实资料"}]}""" })
        assertTrue(MeetingRuntime.runTurn(context, room, "核实并汇总", runtime = backend))
        val hostRequests = backend.requests.filter { it.promptScope.meetingHost }
        assertEquals(2, hostRequests.size)
        hostRequests.forEach {
            assertEquals("general", it.promptScope.meetingParticipant)
            assertTrue(it.config.systemPrompt.contains("本会议按独立证据比较分歧"))
            assertTrue(it.config.systemPrompt.contains("meeting_stage_contract"))
            assertTrue(it.config.supportsTools)
            assertTrue(it.toolPolicy.isAllowed("read_file"))
            assertTrue(it.toolPolicy.isAllowed("web_search"))
            assertFalse(it.toolPolicy.isAllowed("write_file"))
            assertFalse(it.toolPolicy.isAllowed("subagent"))
            assertFalse(it.config.terminalTools)
        }
        assertEquals(setOf(io.github.mangi.nexo.agent.prompt.PromptStage.MEETING_PLANNING,
            io.github.mangi.nexo.agent.prompt.PromptStage.MEETING_SUMMARY), hostRequests.map { it.promptScope.stage }.toSet())
        assertFalse(backend.requests.first { !it.promptScope.meetingHost }.config.systemPrompt.contains("本会议按独立证据比较分歧"))
    }

    @Test fun failedMeetingResultWriteNeverAcknowledgesTheRuntimeResult() = runBlocking(Dispatchers.IO) {
        val room = room()
        val acknowledgements = ConcurrentLinkedQueue<String>()
        val backend = object : Backend(planning = { error("direct mention must not plan") }) {
            override fun acknowledge(context: android.content.Context, runId: String): Boolean {
                acknowledgements.add(runId)
                return true
            }
        }
        MeetingDatabase.get(context).openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_member_result BEFORE INSERT ON meeting_messages
            WHEN NEW.author_type = 'agent' BEGIN SELECT RAISE(ABORT, 'fixture result save failed'); END
        """.trimIndent())
        assertTrue(MeetingRuntime.runTurn(context, room, "@explore 核实资料", runtime = backend))
        assertEquals(1, backend.requests.size)
        assertTrue(acknowledgements.isEmpty())
        assertEquals(MeetingTaskStatus.FAILED, MeetingRepository.snapshot(context, room).first()!!.tasks.single().status)
    }

    @Test fun hostCannotPerformWorkWhilePlanningOrSummarizingAndActuallyDispatchesBothParticipants() = runBlocking(Dispatchers.IO) {
        val room = room()
        val backend = Backend(planning = { """说明 {"reasoning":"not a plan"}
            ```json
            {"tasks":[{"participant":"EXPLORE","instruction":"查证三项事实，输出来源与结论"},
                      {"participant":"coder","instruction":"设计实现步骤，输出清单和风险"}]}
            ```""" })
        val files = ConversationAttachments(files = listOf(PendingFileReferenceUi("brief",
            AgentFileReference("Brief", "/storage/emulated/0/brief.txt", AgentFileReferenceKind.File))))
        assertTrue(MeetingRuntime.runTurn(context, room, "分析需求并实现方案", attachments = files,
            toolPolicy = AgentToolPolicy(allowedTools = listOf("read_file")), runtime = backend))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(setOf("explore", "coder"), snapshot.tasks.map { it.participantProfile }.toSet())
        assertTrue(snapshot.tasks.all { it.status == MeetingTaskStatus.COMPLETED })
        assertEquals(1, backend.plans.get())
        val hostCalls = backend.requests.filter { it.promptScope.meetingHost }
        assertEquals(2, hostCalls.size)
        hostCalls.forEach {
            assertTrue(it.config.supportsTools)
            assertTrue(it.config.hostedWebSearchEnabled)
            assertTrue(it.toolPolicy.isAllowed("read_file"))
            assertFalse(it.toolPolicy.isAllowed("web_search"))
            assertFalse(it.toolPolicy.isAllowed("write_file"))
            assertFalse(it.toolPolicy.isAllowed("subagent"))
            assertFalse(it.config.terminalTools)
            assertFalse(it.config.browserTools)
            assertFalse(it.config.deviceDirectTools)
            assertEquals("", it.config.extraBodyJson)
            assertEquals(io.github.zhh_lgtm.nexo.kernel.api.RunSource.MEETING_HOST, NexoRunMapper.source(it))
            assertEquals("general", it.promptScope.meetingParticipant)
            assertTrue(it.config.systemPrompt.contains("负责分工和汇总"))
        }
        val workCalls = backend.requests.filter { !it.promptScope.meetingHost }
        assertEquals(2, workCalls.size)
        workCalls.forEach {
            assertTrue(it.toolPolicy.isAllowed("read_file"))
            assertFalse(it.toolPolicy.isAllowed("web_search"))
            assertTrue(it.prompt.contains("/storage/emulated/0/brief.txt"))
            assertFalse(it.prompt.contains("分析需求并实现方案"))
        }
        assertTrue(snapshot.messages.any { it.authorType == MeetingAuthorType.HOST && it.content.contains("已汇总") })
        assertEquals(backend.requests.size, backend.estimates.size)
        assertTrue(backend.estimates.all { it > 0 })
    }

    @Test fun malformedPlanGetsOneRepairAndNeverFallsBackToTheHostDoingTheTask() = runBlocking(Dispatchers.IO) {
        val room = room()
        val backend = Backend(planning = { attempt -> if (attempt == 1) "我会自己完成全部工作" else
            """{"tasks":[{"participant":"explore","instruction":"核实资料，输出三项结论"}]}""" })
        assertTrue(MeetingRuntime.runTurn(context, room, "核实资料", runtime = backend))
        assertEquals(2, backend.plans.get())
        val tasks = MeetingRepository.snapshot(context, room).first()!!.tasks
        assertEquals(listOf("explore"), tasks.map { it.participantProfile })
        assertEquals(4, backend.requests.size) // Two plans, one worker, one summary.
        val repair = backend.requests.filter { it.config.systemPrompt.contains("分工主持人") }[1]
        assertTrue(repair.prompt.contains("未返回包含有效 participant 和 instruction"))
        assertTrue(repair.prompt.contains("已启用的非主持 profile_name：explore, coder"))
    }

    @Test fun hostAuthenticationFailureIsActionableAndNeverExposesProviderRequestDetails() = runBlocking(Dispatchers.IO) {
        val room = room()
        val secret = "sk-fixture-secret"
        val backend = object : Backend(planning = { error("must not plan") }) {
            override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
                requests.add(request)
                return AgentRuntimeWire.RunResult(request.runId, false, "",
                    error = "HTTP 401 Authorization: Bearer $secret https://fixture.invalid/private request_body=PRIVATE_PROMPT")
            }
        }
        assertEquals(MeetingTurnOutcome.REJECTED,
            MeetingRuntime.runTurnOutcome(context, room, "查证资料", runtime = backend))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(1, backend.requests.size)
        assertTrue(snapshot.tasks.isEmpty())
        assertEquals(MeetingRoomStatus.FAILED, snapshot.room.status)
        val failure = snapshot.messages.last().content
        assertTrue(failure.contains("鉴权或访问权限"))
        assertTrue(failure.contains("API 密钥"))
        assertFalse(failure.contains("未生成有效分工"))
        val diagnostic = MeetingDatabase.get(context).meetingDao().latestEvent(room, "planning_failed")!!.payloadJson
        assertEquals("authentication_failed", JSONObject(diagnostic).getString("code"))
        listOf(failure, diagnostic).forEach {
            assertFalse(it.contains(secret))
            assertFalse(it.contains("PRIVATE_PROMPT"))
            assertFalse(it.contains("fixture.invalid"))
        }
        assertTrue(backend.requests.all { !it.config.terminalTools && !it.toolPolicy.isAllowed("write_file") && !it.toolPolicy.isAllowed("subagent") })
    }

    @Test fun hostConfigurationAndRuntimeExceptionsAreFailuresInsteadOfEmptyPlans() = runBlocking(Dispatchers.IO) {
        for (configurationFails in listOf(true, false)) {
            val room = room()
            val backend = object : Backend(planning = { error("must not plan") }) {
                override suspend fun configuration(participant: MeetingParticipantEntity, candidateRoutingEnabled: Boolean,
                    requiresTools: Boolean, requiresVision: Boolean, estimatedInputTokens: Int): ResolvedSubagentConfig {
                    if (configurationFails) error("尚未配置可用的模型提供商 PRIVATE_CONFIGURATION")
                    return super.configuration(participant, candidateRoutingEnabled, requiresTools, requiresVision, estimatedInputTokens)
                }
                override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                    onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
                    requests.add(request)
                    error("fixture runtime crash PRIVATE_REQUEST")
                }
            }
            assertEquals(MeetingTurnOutcome.REJECTED,
                MeetingRuntime.runTurnOutcome(context, room, "查证资料", runtime = backend))
            val snapshot = MeetingRepository.snapshot(context, room).first()!!
            assertTrue(snapshot.tasks.isEmpty())
            assertEquals(MeetingRoomStatus.FAILED, snapshot.room.status)
            assertEquals(if (configurationFails) 0 else 1, backend.requests.size)
            assertEquals(if (configurationFails) 0 else 1, backend.estimates.size)
            val failure = snapshot.messages.last().content
            assertTrue(failure.contains(if (configurationFails) "配置不可用" else "请求或运行失败"))
            assertFalse(failure.contains("PRIVATE_"))
            assertFalse(failure.contains("未生成有效分工"))
        }
    }

    @Test fun planningResultSaveFailureDoesNotAcknowledgeOrBecomeAnInvalidPlan() = runBlocking(Dispatchers.IO) {
        val room = room()
        val acknowledgements = ConcurrentLinkedQueue<String>()
        val backend = object : Backend(planning = { """{"tasks":[{"participant":"explore","instruction":"查证资料"}]}""" }) {
            override fun acknowledge(context: android.content.Context, runId: String): Boolean {
                acknowledgements.add(runId)
                return true
            }
        }
        MeetingDatabase.get(context).openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_plan_result BEFORE INSERT ON meeting_events
            WHEN NEW.type LIKE 'planning_result:%' BEGIN SELECT RAISE(ABORT, 'PRIVATE_STORAGE_ERROR'); END
        """.trimIndent())
        assertEquals(MeetingTurnOutcome.REJECTED,
            MeetingRuntime.runTurnOutcome(context, room, "查证资料", runtime = backend))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertTrue(snapshot.tasks.isEmpty())
        assertTrue(acknowledgements.isEmpty())
        assertEquals(1, backend.plans.get())
        assertTrue(snapshot.messages.last().content.contains("分工结果保存失败"))
        assertFalse(snapshot.messages.last().content.contains("PRIVATE_STORAGE_ERROR"))
    }

    @Test fun plannedProfileWhitespaceAndMentionSpellingResolveToTheActualWorkers() = runBlocking(Dispatchers.IO) {
        val room = room()
        val backend = Backend(planning = { """{"tasks":[{"participant":"  @EXPLORE  ","instruction":"查证资料"},
            {"participant":" coder ","instruction":"设计方案"}]}""" })
        assertEquals(MeetingTurnOutcome.SUCCEEDED,
            MeetingRuntime.runTurnOutcome(context, room, "查证和设计", runtime = backend))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(setOf("explore", "coder"), snapshot.tasks.map { it.participantProfile }.toSet())
        assertEquals(1, backend.plans.get())
    }

    @Test fun disabledDynamicProfileCannotBeReenabledOrUsedByThePlanner() = runBlocking(Dispatchers.IO) {
        val room = room(withWorkers = false)
        val participant = MeetingRepository.createDynamicParticipant(context, room, "file-expert", "文件专家", "文件处理")
        MeetingDatabase.get(context).meetingDao().insertParticipants(listOf(participant.copy(enabled = false)))
        val backend = Backend(planning = { """{"create_agents":[{"profile_name":"file-expert","display_name":"文件专家","summary":"文件处理"}],
            "tasks":[{"participant":"file-expert","instruction":"处理文件"}]}""" })
        assertEquals(MeetingTurnOutcome.HANDLED,
            MeetingRuntime.runTurnOutcome(context, room, "处理文件", runtime = backend))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(2, backend.plans.get())
        assertTrue(snapshot.tasks.isEmpty())
        assertFalse(snapshot.participants.single { it.profileName == "file-expert" }.enabled)
        assertTrue(snapshot.messages.last().content.contains("名称与已有成员冲突"))
        assertTrue(backend.requests.all { !it.config.terminalTools && !it.toolPolicy.isAllowed("write_file") && !it.toolPolicy.isAllowed("subagent") })
    }

    @Test fun summaryReceivesExplicitFailureWhenAnotherParticipantSucceeds() = runBlocking(Dispatchers.IO) {
        val room = room()
        val backend = Backend(planning = { """{"tasks":[{"participant":"explore","instruction":"查证资料"},
            {"participant":"coder","instruction":"设计方案"}]}""" }, failingParticipant = "coder")

        assertEquals(MeetingTurnOutcome.PARTIAL, MeetingRuntime.runTurnOutcome(context, room, "调研并设计", runtime = backend))

        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(MeetingTaskStatus.COMPLETED, snapshot.tasks.single { it.participantProfile == "explore" }.status)
        assertEquals(MeetingTaskStatus.FAILED, snapshot.tasks.single { it.participantProfile == "coder" }.status)
        val summaryRequest = backend.requests.single { it.config.systemPrompt.contains("汇总主持人") }
        assertTrue(summaryRequest.prompt.contains("coder"))
        assertTrue(summaryRequest.prompt.contains("fixture worker failure"))
        assertTrue(snapshot.messages.any { it.authorType == MeetingAuthorType.HOST && it.content.contains("已汇总") })
    }

    @Test fun failedSummaryKeepsMemberResultsAndDoesNotReportFullSuccess() = runBlocking(Dispatchers.IO) {
        val room = room()
        val backend = object : Backend(planning = { error("direct mention must not plan") }) {
            override fun execute(context: android.content.Context, request: AgentRuntimeWire.RunRequest,
                onEvent: (AgentEvent) -> Unit): AgentRuntimeWire.RunResult {
                if (request.config.systemPrompt.contains("汇总主持人")) error("fixture summary unavailable")
                return super.execute(context, request, onEvent)
            }
        }
        assertEquals(MeetingTurnOutcome.PARTIAL, MeetingRuntime.runTurnOutcome(context, room, "@explore 查证资料", runtime = backend))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(MeetingTaskStatus.COMPLETED, snapshot.tasks.single().status)
        assertTrue(snapshot.messages.any { it.authorType == MeetingAuthorType.HOST && it.content.contains("汇总失败") })
    }

    @Test fun scheduledRoomRejectsManualTurnAndRecoveryUntilStopped() = runBlocking(Dispatchers.IO) {
        val room = room()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val backend = object : Backend(planning = { error("direct mention must not plan") }) {
            override suspend fun configuration(participant: MeetingParticipantEntity, candidateRoutingEnabled: Boolean,
                requiresTools: Boolean, requiresVision: Boolean, estimatedInputTokens: Int): ResolvedSubagentConfig {
                if (requiresTools) { entered.complete(Unit); kotlinx.coroutines.awaitCancellation() }
                return super.configuration(participant, candidateRoutingEnabled, requiresTools, requiresVision, estimatedInputTokens)
            }
        }
        val taskDao = AgentTaskDatabase.get(context).agentTaskDao()
        val now = System.currentTimeMillis()
        taskDao.insertDefinition(AgentTaskDefinitionEntity("scheduled-meeting", "Meeting", AgentTaskRunKind.MEETING,
            room, "@explore 查证资料", createdAt = now, updatedAt = now))
        taskDao.insertRunIfAbsent(AgentTaskRunEntity("scheduled-meeting-run", "scheduled-meeting", null, now, 1,
            "scheduled-meeting-intent", AgentTaskState.QUEUED, createdAt = now, updatedAt = now))
        val coordinator = AgentTaskCoordinator(taskDao,
            DefaultAgentTaskRunner(context, stateProvider = { AutomationState(true, true, true, 80) }, meetingRuntime = backend))
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch { coordinator.tick() }
        try {
            kotlinx.coroutines.withTimeout(3_000) { entered.await() }
            assertTrue(MeetingRunCoordinator.isRunning(room))
            assertFalse(MeetingRunCoordinator.start(context, room, "第二轮"))
            assertEquals(0, MeetingRepository.recoverInterruptedRuns(context))
            assertTrue(MeetingRunCoordinator.stop(room))
            kotlinx.coroutines.withTimeout(3_000) { job.join() }
            assertFalse(MeetingRunCoordinator.isRunning(room))
            val taskRun = taskDao.run("scheduled-meeting-run")!!
            assertEquals(AgentTaskState.FAILED, taskRun.state)
            assertEquals("MEETING_STOPPED", taskRun.errorCode)
        } finally { job.cancel(); job.join(); AgentTaskDatabase.closeForTests() }
    }

    @Test fun repeatedlyInvalidOrSelfAssignedPlansDoNotRunHostToolsOrPretendToDelegate() = runBlocking(Dispatchers.IO) {
        val room = room()
        val backend = Backend(planning = { """{"tasks":[{"participant":"general","instruction":"自己完成全部任务"}]}""" })
        assertTrue(MeetingRuntime.runTurn(context, room, "处理文件", runtime = backend))
        assertEquals(2, backend.plans.get())
        assertTrue(backend.requests.all { !it.config.terminalTools && !it.toolPolicy.isAllowed("write_file") && !it.toolPolicy.isAllowed("subagent") })
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertTrue(snapshot.tasks.isEmpty())
        assertEquals(MeetingRoomStatus.WAITING_FOR_USER, snapshot.room.status)
        assertTrue(snapshot.messages.any { it.content.contains("未生成有效分工") })
    }

    @Test fun missingRoleBecomesARealDynamicParticipantAndAddressingHostStillDelegates() = runBlocking(Dispatchers.IO) {
        // Dynamic specialists freeze a real, usable model binding even when execution uses a fake backend.
        ProviderRepository.addProvider(OpenAiCompatibleProviderSetting(
            id = "fixture-dynamic-provider", name = "Fixture", baseUrl = "https://fixture.invalid/v1", apiKey = "fixture",
            models = listOf(Model(id = "fixture-dynamic-model", modelId = "fixture-dynamic-model", displayName = "Fixture", toolCall = true))))
        assertTrue(MeetingRoomCreationBridge.loadOptions(context).models.any {
            it.providerId == "fixture-dynamic-provider" && it.modelId == "fixture-dynamic-model" })
        val room = room(withWorkers = false)
        val backend = Backend(planning = { """{"create_agents":[{"profile_name":"file-expert","display_name":"文件专家","summary":"整理文件"}],
            "tasks":[{"participant":"file-expert","instruction":"列出文件整理方案和检查项"}]}""" })
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, room, "整理资料", runtime = backend))
        val first = MeetingRepository.snapshot(context, room).first()!!
        assertEquals(listOf("file-expert"), first.tasks.map { it.participantProfile })
        val specialist = first.participants.single { it.profileName == "file-expert" }
        assertEquals("fixture-dynamic-provider", specialist.providerId)
        assertEquals("fixture-dynamic-model", specialist.modelId)
        assertTrue(specialist.enabled)
        assertFalse(specialist.isHost)
        MeetingDatabase.closeForTests()
        assertEquals(specialist, MeetingRepository.snapshot(context, room).first()!!.participants.single { it.profileName == "file-expert" })
        MeetingSettingsStore.get(context).update { it.copy(autoDispatchWithoutMention = false) }
        val direct = Backend(planning = { """{"tasks":[{"participant":"file-expert","instruction":"回答这个具体问题，输出检查结果"}]}""" })
        assertTrue(MeetingRuntime.runTurn(context, room, "@general 回答这个具体问题", runtime = direct))
        assertEquals(1, direct.plans.get())
        assertTrue(direct.requests.filter { it.promptScope.meetingHost }.all { !it.config.terminalTools && !it.toolPolicy.isAllowed("write_file") && !it.toolPolicy.isAllowed("subagent") })
        assertTrue(direct.requests.any { it.promptScope.meetingParticipant == "file-expert" && it.config.supportsTools })
    }

    @Test fun dynamicSpecialistWithoutAnyUsableModelIsNotPersistedOrDispatched() = runBlocking(Dispatchers.IO) {
        assertTrue(MeetingRoomCreationBridge.loadOptions(context).models.isEmpty())
        val room = room(withWorkers = false)
        val backend = Backend(planning = { """{"create_agents":[{"profile_name":"file-expert","display_name":"文件专家","summary":"整理文件"}],
            "tasks":[{"participant":"file-expert","instruction":"列出文件整理方案"}]}""" })
        assertEquals(MeetingTurnOutcome.HANDLED, MeetingRuntime.runTurnOutcome(context, room, "整理资料", runtime = backend))
        val snapshot = MeetingRepository.snapshot(context, room).first()!!
        assertTrue(snapshot.tasks.isEmpty())
        assertFalse(snapshot.participants.any { it.profileName == "file-expert" })
        assertTrue(snapshot.messages.last().content.contains("没有可用模型"))
        assertTrue(backend.requests.all { it.promptScope.meetingHost && !it.config.terminalTools && !it.toolPolicy.isAllowed("write_file") })
    }
}


