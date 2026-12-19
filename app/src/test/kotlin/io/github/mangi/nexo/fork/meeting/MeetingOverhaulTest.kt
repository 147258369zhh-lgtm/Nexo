package io.github.mangi.nexo.fork.meeting

import android.app.Application
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.prompt.PromptStage
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.ResolvedSubagentConfig
import io.github.mangi.nexo.data.repository.SubagentConfigSource
import io.github.mangi.nexo.data.repository.testProviderApiKeyCipher
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.screens.meeting.MeetingStageConsensusProjector
import io.github.mangi.nexo.ui.screens.meeting.MeetingStageStepState
import io.github.mangi.nexo.ui.screens.meeting.MeetingStageTone
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [36], application = Application::class)
class MeetingOverhaulTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setup() {
        Prefs.initLocal(context)
        DatabaseRegistry.deleteAllForTests(context)
        SettingsDataStore.init(context)
        ProviderRepository.init(context, testProviderApiKeyCipher())
        MeetingSettingsStore.get(context).update { MeetingSettings() }
    }

    @After
    fun tearDown() {
        DatabaseRegistry.closeAllForTests(context)
    }

    @Test
    fun m00PresetIsFirstInCuratedCatalogAndLegacyIdsRemainResolvable() {
        val curated = MeetingWorkflowCatalog.CURATED_TEMPLATES
        assertEquals(listOf("M00", "M01", "M02", "M03", "M04", "M05", "M06", "M07", "M08", "M12"), curated.map { it.id })

        val m00 = curated.first()
        assertEquals("M00", m00.id)
        assertEquals("各抒己见 · 主持汇总", m00.title)
        assertEquals(2, m00.stages.size)
        assertEquals("opinions", m00.stages[0].id)
        assertEquals(MeetingStageActors.MEMBERS, m00.stages[0].actors)
        assertEquals(MeetingStageVisibility.PRIVATE, m00.stages[0].visibility)
        assertTrue(m00.stages[0].inputs.isEmpty())
        assertEquals("synthesis", m00.stages[1].id)
        assertEquals(MeetingStageActors.HOST, m00.stages[1].actors)
        assertEquals(MeetingStageVisibility.PUBLIC, m00.stages[1].visibility)
        assertEquals(listOf("opinions"), m00.stages[1].inputs)

        assertNotNull(MeetingWorkflowCatalog.find("M09"))
        assertNotNull(MeetingWorkflowCatalog.find("M10"))
        assertNotNull(MeetingWorkflowCatalog.find("M11"))
        assertNotNull(MeetingWorkflowTemplates.find("M00"))
    }

    @Test
    fun m05VerificationPassesCleanlyWithEvidenceAndSkipsRework() = runBlocking(Dispatchers.IO) {
        val roomId = MeetingRepository.createRoom(
            context = context,
            title = "M05 Delivery",
            host = MeetingParticipantDraft("meeting-host", "主持人", "统筹"),
            participants = listOf(
                MeetingParticipantDraft("reviewer", "审查员", "独立验收"),
                MeetingParticipantDraft("coder", "工程师", "编码实现"),
            ),
            templateId = "M05",
        )
        val stageActors = ConcurrentLinkedQueue<Pair<String, String>>()
        val backend = FakeRuntime { request ->
            val participant = request.promptScope.meetingParticipant
            val stageMatch = Regex("阶段：[^（]+（([a-z0-9_]+)）").find(request.prompt)?.groupValues?.get(1).orEmpty()
            stageActors.add(stageMatch to participant)
            when (stageMatch) {
                "verify" -> """```json
                    {"status":"pass","evidence":["Unit tests passed: 14/14"],"issues":[]}
                ```""".trimIndent()
                else -> "$participant finished $stageMatch"
            }
        }

        val outcome = MeetingRuntime.runTurnOutcome(context, roomId, "实现并验证功能", runtime = backend)
        assertEquals(MeetingTurnOutcome.SUCCEEDED, outcome)

        // Smart slot assignment: coder builds even though reviewer had lower sortOrder!
        assertEquals("coder", stageActors.first { it.first == "build" }.second)
        assertEquals("reviewer", stageActors.first { it.first == "verify" }.second)
        assertTrue(stageActors.none { it.first == "repair" || it.first == "reverify" })

        val checkpoints = MeetingDatabase.get(context).meetingDao().workflowCheckpoints(roomId)
        val runCompleted = checkpoints.last { it.type.contains(":run:") }
        val payload = JSONObject(runCompleted.payloadJson)
        assertEquals("completed", payload.getString("state"))
        assertTrue(payload.getBoolean("verification_passed"))

        // Also verify Projector reads committed & skipped_not_needed checkpoints cleanly from snapshot!
        val snapshot = MeetingRepository.snapshot(context, roomId).first()!!.toUiState()
        val projected = MeetingStageConsensusProjector.project(snapshot)
        assertEquals(MeetingStageTone.Completed, projected.phaseTone)
        assertEquals(1f, projected.progressFraction, 0.01f)
        assertTrue(projected.workflowCompleted)
        assertEquals(MeetingStageStepState.Completed, projected.stages.first { it.id == "build" }.state)
        assertEquals(MeetingStageStepState.Completed, projected.stages.first { it.id == "verify" }.state)
        assertEquals(MeetingStageStepState.Skipped, projected.stages.first { it.id == "repair" }.state)
        assertEquals(MeetingStageStepState.Skipped, projected.stages.first { it.id == "reverify" }.state)
    }

    @Test
    fun verificationRequiresPassStatusAndNonEmptyEvidence() {
        assertTrue(meetingVerificationPassed("""{"status":"pass","evidence":["gradle test green"],"issues":[]}"""))
        assertTrue(meetingVerificationPassed("核查完成如下：\n```json\n{\"status\":\"pass\",\"evidence\":[\"checked\"]}\n```"))
        assertFalse(meetingVerificationPassed("""{"status":"pass","evidence":[],"issues":[]}"""))
        assertFalse(meetingVerificationPassed("""{"status":"fail","evidence":["boom"],"issues":["broken"]}"""))
        assertFalse(meetingVerificationPassed("""{"status":"blocked","evidence":["no env"]}"""))
        assertTrue(meetingVerificationReportsFailure("结果：{\"status\":\"fail\",\"issues\":[\"bug\"]}"))
    }

    @Test
    fun stageConsensusProjectorRecognizesCommittedSkippedAndBlockedStates() {
        val roomId = "room-projector-bug2"
        val m05 = MeetingWorkflowCatalog.find("M05")!!
        val room = MeetingRoomEntity(
            id = roomId,
            title = "M05",
            hostProfile = "host",
            status = MeetingRoomStatus.WAITING_FOR_USER,
            createdAt = 1L,
            updatedAt = 2L,
            workflowSnapshotJson = m05.encode(),
        )
        val participants = listOf(
            MeetingParticipantEntity(roomId, "host", "主持", "主持", isHost = true, sortOrder = 0, enabled = true),
            MeetingParticipantEntity(roomId, "coder", "编码", "编码", isHost = false, sortOrder = 1, enabled = true),
            MeetingParticipantEntity(roomId, "reviewer", "审查", "审查", isHost = false, sortOrder = 2, enabled = true),
        )
        fun cp(id: Long, stage: String, state: String) = MeetingEventEntity(
            id = id,
            roomId = roomId,
            type = "workflow_checkpoint:run-1:$stage:1:$state",
            payloadJson = JSONObject().put("run_id", "run-1").put("stage_id", stage).put("state", state).toString(),
            createdAt = id * 10,
        )

        val blockedEvents = listOf(
            cp(1, "plan", "committed"),
            cp(2, "build", "blocked_missing_input"),
        )
        val blockedModel = MeetingStageConsensusProjector.project(
            MeetingRoomSnapshot(room, participants, emptyList(), emptyList(), blockedEvents).toUiState(),
        )
        assertEquals(MeetingStageTone.Failed, blockedModel.phaseTone)
        assertEquals(MeetingStageStepState.Completed, blockedModel.stages.first { it.id == "plan" }.state)
        assertEquals(MeetingStageStepState.Failed, blockedModel.stages.first { it.id == "build" }.state)

        val depBlockedEvents = listOf(
            cp(1, "plan", "committed"),
            cp(2, "build", "blocked_dependency"),
        )
        assertEquals(
            MeetingStageTone.Failed,
            MeetingStageConsensusProjector.project(
                MeetingRoomSnapshot(room, participants, emptyList(), emptyList(), depBlockedEvents).toUiState(),
            ).phaseTone,
        )

        val invalidGraphEvents = listOf(cp(1, "plan", "blocked_invalid_graph"))
        assertEquals(
            MeetingStageTone.Failed,
            MeetingStageConsensusProjector.project(
                MeetingRoomSnapshot(room, participants, emptyList(), emptyList(), invalidGraphEvents).toUiState(),
            ).phaseTone,
        )
    }

    @Test
    fun workflowRoomDefaultsToContextualFollowUpAfterCompletionAndSupportsForceNewRound() = runBlocking(Dispatchers.IO) {
        val roomId = MeetingRepository.createRoom(
            context = context,
            title = "M00 各抒己见",
            host = MeetingParticipantDraft("meeting-host", "主持人", "汇总"),
            participants = listOf(
                MeetingParticipantDraft("explore", "架构师", "架构视角"),
                MeetingParticipantDraft("coder", "工程师", "工程视角"),
            ),
            templateId = "M00",
        )
        val requests = ConcurrentLinkedQueue<AgentRuntimeWire.RunRequest>()
        val backend = FakeRuntime { request ->
            requests.add(request)
            when {
                request.config.systemPrompt.contains("分工主持人") -> """{"mode":"solo","tasks":[],"create_agents":[]}"""
                else -> "${request.promptScope.meetingParticipant} 回复：${request.prompt.take(30)}"
            }
        }

        // Turn 1: runs full M00 workflow (2 members opinions + 1 host synthesis = 3 calls).
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, roomId, "是否应该采用模块化？", runtime = backend))
        assertEquals(3, requests.size)
        requests.clear()

        // Turn 2 with @mention: direct contextual follow-up to @coder (+ host summary), NOT full workflow restart!
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, roomId, "@coder 再详细说说构建时间", runtime = backend))
        assertTrue(requests.any { it.promptScope.meetingParticipant == "coder" && it.promptScope.stage == PromptStage.MEETING_WORK })
        assertTrue(requests.none { it.promptScope.meetingParticipant == "explore" })
        assertTrue(requests.none { it.prompt.contains("本阶段可见性：PRIVATE") })
        requests.clear()

        // Turn 3 without @mention: Host-assisted follow-up using history (host plans solo -> answers directly).
        assertEquals(MeetingTurnOutcome.SUCCEEDED, MeetingRuntime.runTurnOutcome(context, roomId, "帮我总结成三点行动项", runtime = backend))
        assertTrue(requests.all { it.promptScope.meetingHost })
        assertTrue(requests.any { it.history.any { msg -> msg.content.contains("是否应该采用模块化") } })
        requests.clear()

        // Turn 4 with forceNewWorkflowRound = true: explicitly restarts full M00 workflow!
        assertEquals(
            MeetingTurnOutcome.SUCCEEDED,
            MeetingRuntime.runTurnOutcome(context, roomId, "新议题：数据库选型对比", runtime = backend, forceNewWorkflowRound = true),
        )
        assertEquals(3, requests.size)
        assertTrue(requests.any { it.promptScope.meetingParticipant == "explore" && it.prompt.contains("opinions") })
        assertTrue(requests.any { it.promptScope.meetingParticipant == "coder" && it.prompt.contains("opinions") })
        assertTrue(requests.any { it.promptScope.meetingHost && it.prompt.contains("synthesis") })
    }

    @Test
    fun smartRoleToSlotAssignmentMatchesProfilesAndFallsBackDeterministically() {
        val roomId = "room-slots"
        val host = MeetingParticipantEntity(roomId, "meeting-host", "主持", "统筹", isHost = true, sortOrder = 0)
        val reviewer = MeetingParticipantEntity(roomId, "reviewer", "审查", "独立审查", isHost = false, sortOrder = 1)
        val coder = MeetingParticipantEntity(roomId, "coder", "编码", "编码实施", isHost = false, sortOrder = 2)
        val m05 = MeetingWorkflowCatalog.find("M05")!!

        val buildStage = m05.stages.first { it.id == "build" }
        val verifyStage = m05.stages.first { it.id == "verify" }
        assertEquals(listOf("coder"), MeetingEnginePolicy.assignStageActors("M05", buildStage, host, listOf(reviewer, coder)).map { it.profileName })
        assertEquals(listOf("reviewer"), MeetingEnginePolicy.assignStageActors("M05", verifyStage, host, listOf(reviewer, coder)).map { it.profileName })

        // Generic profiles fall back deterministically to sortOrder.
        val alpha = MeetingParticipantEntity(roomId, "expert-a", "专家甲", "通用顾问", isHost = false, sortOrder = 1)
        val beta = MeetingParticipantEntity(roomId, "expert-b", "专家乙", "通用顾问", isHost = false, sortOrder = 2)
        assertEquals(listOf("expert-a"), MeetingEnginePolicy.assignStageActors("M05", buildStage, host, listOf(beta, alpha)).map { it.profileName })
        assertEquals(listOf("expert-b"), MeetingEnginePolicy.assignStageActors("M05", verifyStage, host, listOf(beta, alpha)).map { it.profileName })

        // M07 writing workflow assigns writer -> FIRST, editor -> SECOND, fact-check -> REVIEWERS.
        val factCheck = MeetingParticipantEntity(roomId, "fact-check", "事实核验", "核验", isHost = false, sortOrder = 1)
        val editor = MeetingParticipantEntity(roomId, "editor", "编辑", "编辑润色", isHost = false, sortOrder = 2)
        val writer = MeetingParticipantEntity(roomId, "writer", "写作", "撰稿", isHost = false, sortOrder = 3)
        val m07 = MeetingWorkflowCatalog.find("M07")!!
        val membersM07 = listOf(factCheck, editor, writer)
        assertEquals(listOf("writer"), MeetingEnginePolicy.assignStageActors("M07", m07.stages.first { it.id == "draft" }, host, membersM07).map { it.profileName })
        assertEquals(listOf("editor"), MeetingEnginePolicy.assignStageActors("M07", m07.stages.first { it.id == "structure" }, host, membersM07).map { it.profileName })
        assertEquals("fact-check", MeetingEnginePolicy.assignStageActors("M07", m07.stages.first { it.id == "facts" }, host, membersM07).first().profileName)
    }

    @Test
    fun hostAndWorkerToolPermissionsPreserveWorkerToolsAndGrantSafeReadOnlyToolsToHost() {
        val fullConfig = ModelConfig(
            baseUrl = "https://fixture.invalid",
            apiKey = "key",
            model = "model",
            systemPrompt = "",
            supportsTools = true,
            terminalTools = true,
            browserTools = true,
            hostedWebSearchEnabled = true,
        )

        // Worker in WORK phase retains full profile tools (coder: file read/write, terminal, web_search, mcp_*).
        val coderResolution = MeetingEnginePolicy.resolvePhaseTools(
            phase = MeetingExecutionPhase.WORK,
            participantConfig = fullConfig,
            runtimeProfile = SubagentProfile.CODER,
            attachments = ConversationAttachments(),
            boundaryPolicy = AgentToolPolicy.UNRESTRICTED,
        )
        assertTrue(coderResolution.config.supportsTools)
        assertTrue(coderResolution.config.terminalTools)
        assertTrue(coderResolution.toolPolicy.isAllowed("read_file"))
        assertTrue(coderResolution.toolPolicy.isAllowed("write_file"))
        assertTrue(coderResolution.toolPolicy.isAllowed("terminal"))
        assertTrue(coderResolution.toolPolicy.isAllowed("web_search"))
        assertTrue(coderResolution.toolPolicy.isAllowed("fetch_url"))
        assertFalse(coderResolution.toolPolicy.isAllowed("subagent"))

        // Host in PLANNING / SUMMARY / FACILITATION with supportsTools=true gets safe read-only/search/clarification tools.
        for (phase in listOf(MeetingExecutionPhase.PLANNING, MeetingExecutionPhase.SUMMARY, MeetingExecutionPhase.FACILITATION)) {
            val hostRes = MeetingEnginePolicy.resolvePhaseTools(
                phase = phase,
                participantConfig = fullConfig,
                runtimeProfile = SubagentProfile.MEETING_HOST,
                attachments = ConversationAttachments(),
                boundaryPolicy = AgentToolPolicy.UNRESTRICTED,
            )
            assertTrue("$phase supportsTools", hostRes.config.supportsTools)
            assertTrue("$phase hostedWebSearchEnabled", hostRes.config.hostedWebSearchEnabled)
            assertFalse("$phase terminalTools", hostRes.config.terminalTools)
            assertFalse("$phase browserTools", hostRes.config.browserTools)
            for (safeTool in MeetingEnginePolicy.HOST_SAFE_READ_ONLY_TOOLS) {
                assertTrue("$phase should allow $safeTool", hostRes.toolPolicy.isAllowed(safeTool))
            }
            assertFalse("$phase must block write_file", hostRes.toolPolicy.isAllowed("write_file"))
            assertFalse("$phase must block terminal_exec", hostRes.toolPolicy.isAllowed("terminal_exec"))
            assertFalse("$phase must block subagent", hostRes.toolPolicy.isAllowed("subagent"))
        }

        // Host whose model does NOT support tools gets empty tool list.
        val noToolsHost = MeetingEnginePolicy.resolvePhaseTools(
            phase = MeetingExecutionPhase.PLANNING,
            participantConfig = fullConfig.copy(supportsTools = false),
            runtimeProfile = SubagentProfile.MEETING_HOST,
            attachments = ConversationAttachments(),
            boundaryPolicy = AgentToolPolicy.UNRESTRICTED,
        )
        assertFalse(noToolsHost.config.supportsTools)
        assertFalse(noToolsHost.toolPolicy.isAllowed("web_search"))
    }

    @Test
    fun stageDiagnosticsAreActionableAndRedactSecrets() {
        val authErr = MeetingEnginePolicy.formatStageError("独立发表意见", IllegalStateException("HTTP 401 Bearer sk-secret123456 https://api.example/v1"))
        assertTrue(authErr.contains("401/403"))
        assertFalse(authErr.contains("sk-secret123456"))
        assertFalse(authErr.contains("api.example"))

        val rateErr = MeetingEnginePolicy.formatStageError("独立发表意见", RuntimeException("HTTP 429 rate_limit exceeded"))
        assertTrue(rateErr.contains("429"))

        val timeoutErr = MeetingEnginePolicy.formatStageError("独立发表意见", RuntimeException("SocketTimeoutException: timed out"))
        assertTrue(timeoutErr.contains("超时"))
    }

    @Test
    fun postCreationRoomEditorUpdatesTitlePresetHostParticipantsAndModels() = runBlocking(Dispatchers.IO) {
        val roomId = MeetingRepository.createRoom(
            context = context,
            title = "旧标题",
            host = MeetingParticipantDraft("meeting-host", "主持", "统筹", providerId = "p1", modelId = "m1"),
            participants = listOf(
                MeetingParticipantDraft("explore", "研究员", "调研", providerId = "p1", modelId = "m1"),
            ),
            templateId = "M01",
        )
        // Give 'explore' a message so removing it disables rather than deletes history.
        MeetingRepository.appendMessage(context, roomId, MeetingAuthorType.AGENT, "explore", "研究员", "历史调研内容")

        MeetingRepository.updateRoomConfiguration(
            context = context,
            roomId = roomId,
            spec = MeetingRoomEditSpec(
                title = "新标题 · 各抒己见",
                hostProfile = "plan",
                participants = listOf(
                    MeetingParticipantDraft("plan", "方案规划", "新主持", providerId = "p2", modelId = "m2", isHost = true),
                    MeetingParticipantDraft("coder", "编码实施", "工程", providerId = "p2", modelId = "m3"),
                ),
                templateId = "M00",
            ),
        )

        val updated = MeetingRepository.snapshot(context, roomId).first()!!
        assertEquals("新标题 · 各抒己见", updated.room.title)
        assertEquals("plan", updated.room.hostProfile)
        assertEquals("M00", MeetingWorkflowTemplate.decode(updated.room.workflowSnapshotJson!!).id)
        val newHost = updated.participants.single { it.profileName == "plan" }
        assertTrue(newHost.isHost && newHost.enabled)
        assertEquals("p2", newHost.providerId)
        assertEquals("m2", newHost.modelId)
        val coder = updated.participants.single { it.profileName == "coder" }
        assertFalse(coder.isHost)
        assertTrue(coder.enabled)
        assertEquals("m3", coder.modelId)
        // Historical participant 'explore' stays inspectable (disabled), while no-history 'meeting-host' was cleanly removed.
        val disabledExplore = updated.participants.single { it.profileName == "explore" }
        assertFalse(disabledExplore.enabled)
        assertTrue(updated.participants.none { it.profileName == "meeting-host" })
    }

    private class FakeRuntime(
        private val responder: (AgentRuntimeWire.RunRequest) -> String,
    ) : MeetingParticipantRuntime {
        val cancellations = java.util.concurrent.ConcurrentLinkedQueue<String>()
        override suspend fun cancel(context: android.content.Context, runId: String) {
            cancellations.add(runId)
        }

        override suspend fun configuration(
            participant: MeetingParticipantEntity,
            candidateRoutingEnabled: Boolean,
            requiresTools: Boolean,
            requiresVision: Boolean,
            estimatedInputTokens: Int,
        ): ResolvedSubagentConfig = ResolvedSubagentConfig(
            config = ModelConfig(
                baseUrl = "https://fixture.invalid",
                apiKey = "fixture",
                model = "fixture",
                systemPrompt = "",
                supportsTools = true,
                terminalTools = true,
                hostedWebSearchEnabled = true,
            ),
            modelSource = SubagentConfigSource.PRIMARY,
            reasoningSource = SubagentConfigSource.PRIMARY,
        )

        override fun execute(
            context: android.content.Context,
            request: AgentRuntimeWire.RunRequest,
            onEvent: (AgentEvent) -> Unit,
        ): AgentRuntimeWire.RunResult = AgentRuntimeWire.RunResult(
            runId = request.runId,
            ok = true,
            content = responder(request),
            onDeviceOnly = false,
        )
    }
}
