package io.github.mangi.nexo.agent.subagent

import android.app.Application
import android.content.Context
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.fork.meeting.MeetingDatabase
import io.github.mangi.nexo.fork.meeting.MeetingModelOption
import io.github.mangi.nexo.fork.meeting.MeetingOutcomeHandoffService
import io.github.mangi.nexo.fork.meeting.MeetingParticipantDraft
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AutomationRepository
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.mangi.nexo.fork.tasks.MeetingTaskHandoff
import io.github.mangi.nexo.fork.tasks.MeetingTaskSource
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.mangi.nexo.ui.screens.tasks.AutomationConversationDraft
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.MeetingHandoffTarget
import io.github.zhh_lgtm.nexo.kernel.api.MeetingOutcomeHandoffRequest
import io.github.zhh_lgtm.nexo.kernel.api.SubagentLifecycleMode
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class StandingSpecialistPoolAndHandoffTest {
    private lateinit var context: Context
    private lateinit var workspaceDir: File

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DatabaseRegistry.deleteAllForTests(context)
        workspaceDir = File(context.filesDir, "test-handoff-workspace").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        workspaceDir.deleteRecursively()
        DatabaseRegistry.deleteAllForTests(context)
    }

    @Test
    fun partitionsEphemeralChatSubagentsFromStandingSpecialistPool() {
        val adHocResolved = SubagentProfile.resolve(
            name = "temp-sql-inspector",
            catalog = SubagentProfile.BUILTIN_PROFILES,
            customRole = "临时检查 SQL 索引",
        )
        assertEquals(SubagentLifecycleMode.EPHEMERAL, adHocResolved.lifecycleMode)
        assertTrue(adHocResolved.isEphemeral)
        assertFalse(adHocResolved.isStandingSpecialist)
        assertNull(adHocResolved.filePath)

        val ephemeral = StandingSpecialistPool.createEphemeralSubagent(
            name = "quick-helper",
            customRole = "只用于本轮对话的临时子代理",
        )
        assertEquals(SubagentLifecycleMode.EPHEMERAL, ephemeral.lifecycleMode)
        assertFalse(ephemeral.builtin)

        val partition = StandingSpecialistPool.partition(SubagentProfile.BUILTIN_PROFILES)
        assertEquals(SubagentProfile.TYPE_MEETING_HOST, partition.host?.profileName)
        assertTrue(partition.standingSpecialists.isNotEmpty())
        assertTrue(partition.standingSpecialists.none { it.profileName == SubagentProfile.TYPE_MEETING_HOST })
        assertTrue(partition.standingSpecialists.all { it.lifecycleMode == SubagentLifecycleMode.STANDING_SPECIALIST })
        assertNull(StandingSpecialistPool.resolveStandingSpecialist(SubagentProfile.TYPE_MEETING_HOST, SubagentProfile.BUILTIN_PROFILES))
        assertNotNull(StandingSpecialistPool.resolveStandingSpecialist("reviewer", SubagentProfile.BUILTIN_PROFILES))
    }

    @Test
    fun recruitsAdHocSpecialistIntoMeetingRoomWithoutPollutingStandingPool() = runBlocking(Dispatchers.IO) {
        val roomId = MeetingRepository.createRoom(
            context = context,
            title = "Architecture Review",
            host = MeetingParticipantDraft("meeting-host", "主持协调", "主持会议", isHost = true),
            participants = listOf(MeetingParticipantDraft("coder", "编码实施", "编写代码")),
        )
        val models = listOf(
            MeetingModelOption(
                providerId = "p1",
                providerName = "ProviderA",
                modelId = "m-reasoning",
                modelName = "reasoner-v1",
                displayName = "Reasoner V1",
                supportsTools = true,
                supportsReasoning = true,
                contextWindow = 128_000,
            ),
        )
        val recruited = StandingSpecialistPool.recruitAdHocSpecialistForMeeting(
            context = context,
            roomId = roomId,
            profileName = "security-auditor",
            displayName = "安全审计专家",
            roleSummary = "临时审查 A2A 与权限边界",
            availableModels = models,
        )
        assertEquals("security-auditor", recruited.participant.profileName)
        assertEquals("p1", recruited.participant.providerId)
        assertEquals("m-reasoning", recruited.participant.modelId)
        assertEquals(SubagentLifecycleMode.EPHEMERAL, recruited.profile.lifecycleMode)

        // Room now includes the dynamically recruited participant.
        val participants = MeetingDatabase.get(context).meetingDao().participants(roomId)
        assertTrue(participants.any { it.profileName == "security-auditor" && !it.isHost })
        // Global built-in standing pool remains untouched.
        assertNull(StandingSpecialistPool.resolveStandingSpecialist("security-auditor", SubagentProfile.BUILTIN_PROFILES))
    }

    @Test
    fun meetingTaskDraftAndScheduledHandoffPreserveSourceAndSummaryPastBothOldLimits() = runBlocking(Dispatchers.IO) {
        val roomId = MeetingRepository.createRoom(
            context, "交接测试", MeetingParticipantDraft("meeting-host", "主持", "主持会议", isHost = true),
            listOf(MeetingParticipantDraft("reviewer", "验收", "核对产物")),
        )
        val summary = buildString {
            append("甲".repeat(5_998))
            append("责、任")
            append("乙".repeat(5_999))
            append("验收条件：全部通过\n末尾负责人：远方\n")
        }
        assertEquals('责', summary[5998])
        assertEquals('任', summary[6000])
        assertEquals('验', summary[12000])
        val source = MeetingTaskSource(roomId, listOf("summary-1"))
        val draft = AutomationConversationDraft.fromMeeting(MeetingTaskHandoff(source, "交接测试", summary))
        val repository = AutomationRepository(AgentTaskDatabase.get(context))
        val fromEditor = repository.save(null, "草稿交接", draft.prompt, draft.initialSpec(), null, null)
        val service = MeetingOutcomeHandoffService(context, scheduleRefresher = {})
        val scheduled = service.handoffToScheduledTask(MeetingOutcomeHandoffRequest(
            roomId = roomId, target = MeetingHandoffTarget.SCHEDULED_TASK, title = "服务交接",
            summaryMarkdown = summary, sourceMessageIds = source.messageIds, scheduleIntervalMinutes = 60,
        ))
        DatabaseRegistry.closeAllForTests(context)
        for (id in listOf(fromEditor, requireNotNull(scheduled.taskDefinitionId))) {
            val saved = requireNotNull(AgentTaskDatabase.get(context).agentTaskDao().definition(id))
            assertTrue(saved.promptTemplate.endsWith(summary))
            val spec = AutomationSpec.parse(saved.policyJson)
            assertEquals(source, spec.meetingSource)
            assertEquals("meeting:$roomId", spec.memorySubject)
        }
    }

    @Test
    fun handoffCreatesScheduledTaskAndWorkspaceDeliverableAndRejectsPathTraversal() = runBlocking(Dispatchers.IO) {
        val roomId = MeetingRepository.createRoom(
            context = context,
            title = "Release Readiness Room",
            host = MeetingParticipantDraft("meeting-host", "主持协调", "主持会议", isHost = true),
            participants = listOf(MeetingParticipantDraft("reviewer", "独立审查", "验收审查")),
        )
        val artifactBus = NexoArtifactBus(userWorkspaceProvider = { workspaceDir.absolutePath })
        val service = MeetingOutcomeHandoffService(
            context = context,
            artifactBus = artifactBus,
            workspaceRootProvider = { workspaceDir },
            scheduleRefresher = { },
            clock = { 1_700_000_000_000L },
        )

        // 1. One-tap handoff to Scheduled Task linked to meeting memory subject.
        val taskResult = service.handoff(
            MeetingOutcomeHandoffRequest(
                roomId = roomId,
                target = MeetingHandoffTarget.SCHEDULED_TASK,
                title = "每日发布巡检",
                summaryMarkdown = "检查测试回归与构建产物状态",
                scheduleIntervalMinutes = 60L,
            ),
        )
        assertEquals(MeetingHandoffTarget.SCHEDULED_TASK, taskResult.target)
        val savedDef = AgentTaskDatabase.get(context).agentTaskDao().definition(requireNotNull(taskResult.taskDefinitionId))
        assertNotNull(savedDef)
        assertEquals("meeting:$roomId", AutomationSpec.parse(savedDef!!.policyJson).memorySubject)
        assertNotNull(MeetingDatabase.get(context).meetingDao().latestEvent(roomId, MeetingOutcomeHandoffService.EVENT_HANDOFF_TASK))

        // 2. One-tap handoff to /workspace deliverable registered on ArtifactBus.
        val workspaceResult = service.handoff(
            MeetingOutcomeHandoffRequest(
                roomId = roomId,
                target = MeetingHandoffTarget.WORKSPACE_DELIVERABLE,
                title = "发布评审纪要",
                summaryMarkdown = "## 结论\n- 全部架构门禁通过",
                relativeWorkspacePath = "reports/release-review.md",
            ),
        )
        assertEquals("reports/release-review.md", workspaceResult.workspaceRelativePath)
        val written = File(requireNotNull(workspaceResult.workspaceHostPath))
        assertTrue(written.isFile)
        assertTrue(written.readText().contains("全部架构门禁通过"))
        val handle = artifactBus.get(requireNotNull(workspaceResult.artifactHandleId))
        assertNotNull(handle)
        assertEquals(ArtifactHandleKind.WORKSPACE_FILE, handle!!.kind)
        assertEquals("/workspace/reports/release-review.md", handle.guestPath)
        assertEquals(roomId, handle.subjectId)
        assertNotNull(MeetingDatabase.get(context).meetingDao().latestEvent(roomId, MeetingOutcomeHandoffService.EVENT_HANDOFF_WORKSPACE))

        // 3. Path-traversal attempts must be rejected before any write occurs.
        val maliciousPaths = listOf("../escape.md", "/etc/passwd", "sub/../../escape.md", "sub\\win.md", "C:evil.md")
        maliciousPaths.forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking {
                    service.handoff(
                        MeetingOutcomeHandoffRequest(
                            roomId = roomId,
                            target = MeetingHandoffTarget.WORKSPACE_DELIVERABLE,
                            title = "恶意路径",
                            summaryMarkdown = "should never write",
                            relativeWorkspacePath = bad,
                        ),
                    )
                }
            }
        }
    }
}
