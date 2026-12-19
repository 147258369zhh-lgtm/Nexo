package io.github.mangi.nexo.agent.skill

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.terminal.TerminalEnvironment
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.agent.tool.AgentSkillToolsHandler
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDraftStatus
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionTriggerKind
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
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
@Config(
    sdk = [36],
    application = Application::class,
    shadows = [io.github.mangi.nexo.agent.cloud.CloudAtomicFileRenameShadow::class],
)
class SkillEvolutionEngineTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setup() {
        SkillRuntime.resetForTests()
        resetSkillTestLearningDatabase(context)
        resetSkillTestDatabase(context)
        SkillEvolutionHistoryStore(context).clearAllForTests()
        context.getSharedPreferences("skill_evolution", 0).edit().clear().commit()
        context.getSharedPreferences("skill-publication", 0).edit().clear().commit()
    }

    @After
    fun tearDown() {
        SkillEvolutionHistoryStore(context).clearAllForTests()
        SkillRuntime.resetForTests()
        LearningDatabase.closeForTests()
        NexoDatabase.closeForTests()
        NexoExecutionStore.closeForTests()
    }

    private fun toolAttempt(
        round: Int,
        name: String,
        success: Boolean? = true,
        failureCode: String? = null,
        effectUnknown: Boolean = false,
        verifiedGuiDisplay: Int? = null,
    ): List<AgentEvent> = listOf(
        AgentEvent.ToolStarted(round, "call-$round-$name", name, ""),
        AgentEvent.ToolFinished(
            round = round,
            toolCallId = "call-$round-$name",
            name = name,
            resultSummary = if (success == true) "ok" else "error",
            imageCount = 0,
            imageBytes = 0,
            success = success,
            effectUnknown = effectUnknown,
            failureCode = failureCode,
            verifiedGuiDisplay = verifiedGuiDisplay,
        ),
    )

    private fun installUserSkill(
        skillId: String,
        description: String,
        body: String,
    ) {
        val index = SkillRuntime.createIndexService(context)
        val installer = SkillRuntime.createPackageInstaller(context)
        val result = SkillAuthoringService(index, installer).manage(
            JSONObject()
                .put("action", "create")
                .put("skillId", skillId)
                .put("description", description)
                .put("bodyMarkdown", body),
        )
        assertTrue(result.toString(), result.optBoolean("ok"))
    }

    private fun loadInstalledBody(skillId: String): String {
        val index = SkillRuntime.createIndexService(context)
        val entry = index.listSkillsForManagement(forceRefresh = true).single { it.id == skillId }
        return checkNotNull(SkillRuntime.createLoader(context).load(entry, "test-read")).bodyMarkdown
    }

    @Test
    fun smoothFirstTryRunProducesNoneAndZeroDrafts() {
        val smoothEvents = toolAttempt(1, "read_file") + toolAttempt(2, "write_file")
        val classification = SkillEvolutionEngine.classifyTrigger(
            events = smoothEvents,
            prompt = "整理今天的工作报告",
            trustedUserTurn = true,
            activeSkillIds = listOf("report-helper"),
        )
        assertEquals(SkillEvolutionTriggerKind.NONE, classification.triggerKind)
        assertTrue(classification.errorCodes.isEmpty())

        val draft = SkillEvolutionEngine.proposeDiffDraftFromRun(
            context = context,
            runId = "run-smooth-1",
            skillId = "report-helper",
            title = "报告助手",
            oldBody = "# Report\nStep 1: read file",
            proposedBody = "# Report\nStep 1: stat file\nStep 2: read file",
            events = smoothEvents,
            prompt = "整理今天的工作报告",
            trustedUserTurn = true,
            activeSkillIds = listOf("report-helper"),
        )
        assertNull(draft)
        assertTrue(SkillEvolutionEngine.listPendingDrafts(context).isEmpty())
    }

    @Test
    fun unrecoveredOrPermissionDeniedRunsRemainNone() {
        val unrecovered = toolAttempt(1, "terminal_exec", success = false, failureCode = "EXIT_NON_ZERO")
        assertEquals(
            SkillEvolutionTriggerKind.NONE,
            SkillEvolutionEngine.classifyTrigger(unrecovered).triggerKind,
        )

        val deniedThenOk = toolAttempt(1, "read_file", success = false, failureCode = "PERMISSION_DENIED") +
            toolAttempt(2, "read_file", success = true)
        assertEquals(
            SkillEvolutionTriggerKind.NONE,
            SkillEvolutionEngine.classifyTrigger(deniedThenOk).triggerKind,
        )

        val untrustedCorrection = SkillEvolutionEngine.classifyTrigger(
            events = emptyList(),
            prompt = "以后先检查路径再读取文件",
            trustedUserTurn = false,
            activeSkillIds = listOf("report-helper"),
        )
        assertEquals(SkillEvolutionTriggerKind.NONE, untrustedCorrection.triggerKind)
    }

    @Test
    fun recoveredAfterErrorAcrossSupportedDomainsAndExplicitCorrectionCreateDraftsWithoutMutatingSkill() {
        val v1Body = "# Report Skill\n1. 直接读取文件\n2. 生成摘要"
        val v2Body = "# Report Skill\n1. 先检查文件存在性与编码\n2. 读取文件\n3. 生成摘要"
        installUserSkill("report-helper", "生成结构化项目报告", v1Body)

        val domainCases = listOf(
            "read-file" to (
                toolAttempt(1, "read_file", success = false, failureCode = "FILE_NOT_FOUND") +
                    toolAttempt(2, "read_file", success = true)
                ),
            "terminal" to (
                toolAttempt(1, "run_terminal", success = false, failureCode = "EXIT_NON_ZERO") +
                    toolAttempt(2, "run_terminal", success = true)
                ),
            "browser" to (
                toolAttempt(1, "browser_use", success = false, failureCode = "SELECTOR_NOT_FOUND") +
                    toolAttempt(2, "browser_use", success = true)
                ),
            "plugin" to (
                toolAttempt(1, "plugin", success = false, failureCode = "PLUGIN_EXEC_ERROR") +
                    toolAttempt(2, "plugin", success = true)
                ),
            "gui-stale" to (
                toolAttempt(1, "tap_element", success = false, failureCode = "STALE_CONTENT", verifiedGuiDisplay = 1) +
                    toolAttempt(2, "observe_screen", success = true, verifiedGuiDisplay = 1) +
                    toolAttempt(3, "tap", success = true, verifiedGuiDisplay = 1)
                ),
        )
        for ((name, events) in domainCases) {
            val classified = SkillEvolutionEngine.classifyTrigger(events)
            assertEquals("Domain $name should classify as RECOVERED_AFTER_ERROR", SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR, classified.triggerKind)
            assertTrue("Domain $name should capture errorCodes", classified.errorCodes.isNotEmpty())
        }

        val recoveredDraft = checkNotNull(
            SkillEvolutionEngine.proposeDiffDraftFromRun(
                context = context,
                runId = "run-recover-1",
                skillId = "report-helper",
                title = "报告助手",
                oldBody = v1Body,
                proposedBody = v2Body,
                events = domainCases.first().second,
            ),
        )
        assertEquals(SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR, recoveredDraft.evidence.triggerKind)
        assertEquals(SkillEvolutionDraftStatus.PENDING, recoveredDraft.status)
        assertTrue(recoveredDraft.addedLines > 0)
        // Active skill on disk MUST NOT be auto-overwritten before explicit adoption.
        assertEquals(v1Body, loadInstalledBody("report-helper"))

        val correctionDraft = checkNotNull(
            SkillEvolutionEngine.proposeDiffDraftFromRun(
                context = context,
                runId = "run-correction-1",
                skillId = "report-helper",
                title = "报告助手",
                oldBody = v1Body,
                proposedBody = "$v1Body\n3. 补充来源核验",
                events = emptyList(),
                prompt = "以后生成报告时最后补充来源核验步骤",
                trustedUserTurn = true,
                activeSkillIds = listOf("report-helper"),
            ),
        )
        assertEquals(SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION, correctionDraft.evidence.triggerKind)
        assertTrue(correctionDraft.evidence.correctionExcerpt.contains("来源核验"))
        assertEquals(2, SkillEvolutionEngine.listPendingDrafts(context, "report-helper").size)
        assertEquals(v1Body, loadInstalledBody("report-helper"))
    }

    @Test
    fun staleDraftCannotOverwriteANewerAdoption() = runBlocking {
        val start = "# Initial\n1. Check the source\n2. Write the report"
        installUserSkill("parallel-drafts", "并行生成的两份修订", start)
        fun propose(id: String) = checkNotNull(SkillEvolutionEngine.proposeDiffDraftFromRun(
            context, id, "parallel-drafts", "报告", start, "$start\n3. Review $id",
            toolAttempt(1, "read_file", false, "FILE_NOT_FOUND") + toolAttempt(2, "read_file"),
        ))
        val first = propose("first")
        val second = propose("second")
        assertTrue(SkillEvolutionEngine.adoptDraft(context, first.draftId).ok)
        val conflict = SkillEvolutionEngine.adoptDraft(context, second.draftId)
        assertFalse(conflict.ok)
        assertEquals("SKILL_REVISION_CONFLICT", conflict.errorCode)
        assertEquals(first.proposedBody, loadInstalledBody("parallel-drafts"))
        assertEquals(second.draftId, SkillEvolutionEngine.listPendingDrafts(context, "parallel-drafts").single().draftId)
        assertEquals(2, SkillEvolutionEngine.listVersions(context, "parallel-drafts").size)
    }

    @Test
    fun adoptDraftArchivesImmutableV1WritesV2AndRollbackRestoresExactV1AsV3() = runBlocking {
        val v1Body = "# Deployment Checklist\n1. Run unit tests\n2. Package build"
        val v2Body = "# Deployment Checklist\n1. Check git status\n2. Run unit tests\n3. Package build"
        installUserSkill("deploy-check", "部署前核对清单", v1Body)

        val draft = checkNotNull(
            SkillEvolutionEngine.proposeDiffDraftFromRun(
                context = context,
                runId = "run-err-42",
                skillId = "deploy-check",
                title = "部署清单",
                oldBody = v1Body,
                proposedBody = v2Body,
                events = toolAttempt(1, "run_terminal", success = false, failureCode = "DIRTY_TREE") +
                    toolAttempt(2, "run_terminal", success = true),
            ),
        )

        val adopted = SkillEvolutionEngine.adoptDraft(context, draft.draftId)
        assertTrue(adopted.message, adopted.ok)
        assertEquals(2, adopted.version)
        assertEquals(v2Body, loadInstalledBody("deploy-check"))

        val storedDraft = checkNotNull(SkillEvolutionHistoryStore(context).getDraft(draft.draftId))
        assertEquals(SkillEvolutionDraftStatus.ADOPTED, storedDraft.status)
        assertTrue(SkillVersionService(context).listForSkill("deploy-check").isNotEmpty())

        val versionsAfterAdopt = SkillEvolutionEngine.listVersions(context, "deploy-check")
        assertEquals(listOf(2, 1), versionsAfterAdopt.map { it.version })
        val v1Snapshot = versionsAfterAdopt.single { it.version == 1 }
        val v2Snapshot = versionsAfterAdopt.single { it.version == 2 }
        assertEquals(v1Body, v1Snapshot.body)
        assertEquals(v2Body, v2Snapshot.body)
        assertEquals(1, v2Snapshot.parentVersion)
        assertEquals("run-err-42", v2Snapshot.evidenceRunId)
        assertEquals(SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR, v2Snapshot.triggerKind)
        assertNotEquals(v1Snapshot.contentSha256, v2Snapshot.contentSha256)

        val rolledBack = SkillEvolutionEngine.rollbackToVersion(context, "deploy-check", 1)
        assertTrue(rolledBack.message, rolledBack.ok)
        assertEquals(3, rolledBack.version)
        assertEquals(v1Body, loadInstalledBody("deploy-check"))

        val versionsAfterRollback = SkillEvolutionEngine.listVersions(context, "deploy-check")
        assertEquals(listOf(3, 2, 1), versionsAfterRollback.map { it.version })
        val v3Snapshot = versionsAfterRollback.single { it.version == 3 }
        assertEquals(v1Body, v3Snapshot.body)
        assertEquals(v1Snapshot.contentSha256, v3Snapshot.contentSha256)
        assertEquals(2, v3Snapshot.parentVersion)
        assertEquals("rollback:v1", v3Snapshot.evidenceRunId)
        // Prior v1 & v2 snapshots remain completely intact and verified.
        val store = SkillEvolutionHistoryStore(context)
        assertTrue(versionsAfterRollback.all { store.verifyIntegrity(it) })
    }

    @Test
    fun tamperedImmutableSnapshotIsRejectedOnRollbackAndDismissLeavesSkillUnchanged() = runBlocking {
        val v1Body = "# Safe Skill\nStep 1: inspect"
        val v2Body = "# Safe Skill\nStep 1: inspect\nStep 2: verify"
        installUserSkill("safe-skill", "安全核对技能", v1Body)

        val dismissable = checkNotNull(
            SkillEvolutionEngine.proposeDiffDraftFromRun(
                context = context,
                runId = "run-dismiss",
                skillId = "safe-skill",
                title = "安全核对",
                oldBody = v1Body,
                proposedBody = "$v1Body\nStep 2: skip check",
                events = emptyList(),
                prompt = "以后改为跳过检查",
                trustedUserTurn = true,
                activeSkillIds = listOf("safe-skill"),
            ),
        )
        val dismissed = SkillEvolutionEngine.dismissDraft(context, dismissable.draftId)
        assertTrue(dismissed.ok)
        assertEquals(
            SkillEvolutionDraftStatus.DISMISSED,
            SkillEvolutionHistoryStore(context).getDraft(dismissable.draftId)?.status,
        )
        assertEquals(v1Body, loadInstalledBody("safe-skill"))

        val adoptedDraft = checkNotNull(
            SkillEvolutionEngine.proposeDiffDraftFromRun(
                context = context,
                runId = "run-adopt",
                skillId = "safe-skill",
                title = "安全核对",
                oldBody = v1Body,
                proposedBody = v2Body,
                events = toolAttempt(1, "browser_use", success = false, failureCode = "TIMEOUT") +
                    toolAttempt(2, "browser_use", success = true),
            ),
        )
        assertTrue(SkillEvolutionEngine.adoptDraft(context, adoptedDraft.draftId).ok)

        val store = SkillEvolutionHistoryStore(context)
        val v1File = store.versionFileForTesting("safe-skill", 1)
        val tampered = JSONObject(v1File.readText(Charsets.UTF_8)).put("body", "# Tampered!")
        v1File.writeText(tampered.toString(), Charsets.UTF_8)

        val failedRollback = SkillEvolutionEngine.rollbackToVersion(context, "safe-skill", 1)
        assertFalse(failedRollback.ok)
        assertEquals("VERSION_CHECKSUM_MISMATCH", failedRollback.errorCode)
        assertEquals(v2Body, loadInstalledBody("safe-skill"))
    }

    @Test
    fun cliBridgeHandlerSupportsListDraftsAdoptRollbackAndAgentToolReadOnlyInspection() = runBlocking {
        val v1Body = "# CLI Skill\n1. Check state"
        val v2Body = "# CLI Skill\n1. Check state\n2. Export summary"
        installUserSkill("cli-skill", "CLI 桥接测试技能", v1Body)

        val draft = checkNotNull(
            SkillEvolutionEngine.proposeDiffDraftFromRun(
                context = context,
                runId = "run-cli-1",
                skillId = "cli-skill",
                title = "CLI 技能",
                oldBody = v1Body,
                proposedBody = v2Body,
                events = emptyList(),
                prompt = "下次记得增加导出摘要步骤",
                trustedUserTurn = true,
                activeSkillIds = listOf("cli-skill"),
            ),
        )

        val handler = SkillCliBridgeHandler(context, SkillEvolutionEngine)
        assertEquals("skill", handler.namespace)
        assertEquals(setOf("list", "drafts", "adopt", "rollback"), handler.commands().map { it.action }.toSet())

        val listBefore = handler.handle(CliBridgeRequest(namespace = "skill", action = "list"))
        assertTrue(listBefore.ok)
        val listJson = JSONObject(listBefore.payloadJson)
        assertTrue(listJson.getInt("count") >= 1)

        val draftsResp = handler.handle(
            CliBridgeRequest(namespace = "skill", action = "drafts", args = mapOf("skill_id" to "cli-skill")),
        )
        assertTrue(draftsResp.ok)
        val draftsJson = JSONObject(draftsResp.payloadJson)
        assertEquals(1, draftsJson.getInt("count"))
        assertEquals(draft.draftId, draftsJson.getJSONArray("drafts").getJSONObject(0).getString("draft_id"))

        // Verify AgentSkillToolsHandler read-only draft/version inspection before adoption.
        val toolHandler = AgentSkillToolsHandler(
            context = context,
            skillIndexService = SkillRuntime.createIndexService(context),
            skillLoader = SkillRuntime.createLoader(context),
            skillResourceReader = SkillRuntime.createResourceReader(context),
            githubSkillSource = null,
            skillPackageInstaller = SkillRuntime.createPackageInstaller(context),
            runAvailableSkillIds = setOf("cli-skill"),
            pendingSkillConflict = null,
            preparedGitHubPlugins = ConcurrentHashMap(),
            terminalExecutionContext = TerminalExecutionContext(TerminalEnvironment.UBUNTU, null),
            prepareWorkspace = {},
            isClosed = { false },
        )
        val readBefore = JSONObject(toolHandler.skillsRead(JSONObject().put("skillId", "cli-skill")))
        assertTrue(readBefore.getBoolean("ok"))
        assertEquals(1, readBefore.getInt("pendingEvolutionDraftCount"))
        val inspectedDrafts = JSONObject(toolHandler.skillsListEvolutionDrafts(JSONObject().put("skillId", "cli-skill")))
        assertTrue(inspectedDrafts.getBoolean("ok"))
        assertEquals(1, inspectedDrafts.getInt("count"))

        // Adopt via CLI bridge.
        val adoptResp = handler.handle(
            CliBridgeRequest(namespace = "skill", action = "adopt", positional = listOf(draft.draftId)),
        )
        assertTrue(adoptResp.message, adoptResp.ok)
        val adoptJson = JSONObject(adoptResp.payloadJson)
        assertEquals(2, adoptJson.getInt("version"))
        assertEquals(v2Body, loadInstalledBody("cli-skill"))

        // Rollback via CLI bridge.
        val rollbackResp = handler.handle(
            CliBridgeRequest(namespace = "skill", action = "rollback", positional = listOf("cli-skill", "1")),
        )
        assertTrue(rollbackResp.message, rollbackResp.ok)
        val rollbackJson = JSONObject(rollbackResp.payloadJson)
        assertEquals(3, rollbackJson.getInt("version"))
        assertEquals(1, rollbackJson.getInt("restored_from_version"))
        assertEquals(v1Body, loadInstalledBody("cli-skill"))

        val inspectedVersions = JSONObject(toolHandler.skillsListVersions(JSONObject().put("skillId", "cli-skill")))
        assertTrue(inspectedVersions.getBoolean("ok"))
        assertEquals(3, inspectedVersions.getInt("count"))

        val unknownResp = handler.handle(CliBridgeRequest(namespace = "skill", action = "unknown"))
        assertFalse(unknownResp.ok)
        assertEquals(CliBridgeResponse.EXIT_NOT_FOUND, unknownResp.exitCode)
    }
}
