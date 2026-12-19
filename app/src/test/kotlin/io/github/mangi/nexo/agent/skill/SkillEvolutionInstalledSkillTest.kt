package io.github.mangi.nexo.agent.skill

import android.app.Application
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDraftStatus
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionTriggerKind
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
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
class SkillEvolutionInstalledSkillTest {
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

    private fun ensureWorkManager() {
        runCatching { androidx.work.WorkManager.getInstance(context) }.onFailure {
            androidx.work.WorkManager.initialize(context, androidx.work.Configuration.Builder().build())
        }
    }

    private fun installUserSkill(skillId: String, description: String, body: String) {
        val result = SkillAuthoringService(
            SkillRuntime.createIndexService(context),
            SkillRuntime.createPackageInstaller(context),
        ).manage(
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

    private fun toolAttempt(
        round: Int,
        name: String,
        success: Boolean = true,
        failureCode: String? = null,
    ): List<AgentEvent> = listOf(
        AgentEvent.ToolStarted(round, "call-$round-$name", name, ""),
        AgentEvent.ToolFinished(round, "call-$round-$name", name, if (success) "ok" else "err", 0, 0, success, failureCode = failureCode),
    )

    @Test
    fun userAndGitHubSkillsRecordUsageAndGenerateEvidenceGatedDiffDraftsWithoutAutoOverwriting() = runBlocking {
        ensureWorkManager()
        val skillId = "github-deploy-check"
        val v1Body = "# GitHub 发布检查\n1. 直接读取配置文件\n2. 生成发布报告"
        installUserSkill(skillId, "GitHub 仓库发布前检查流程", v1Body)

        val dao = LearningDatabase.get(context).skillEvolutionDao()

        // 1. recordUse tracks non-auto-* installed user/GitHub skills instead of dropping them
        NexoExecutionStore.get(context).create(
            RunRequest(RunId("gh-use-1"), RunSource.CHAT, RunMode.CHAT, HostId("android")),
            System.currentTimeMillis(),
        )
        SkillEvolution.recordUse(context, "gh-use-1", listOf(skillId), successful = false)
        val usage = checkNotNull(dao.experience("usage:gh-use-1:$skillId"))
        assertEquals("used_failure", usage.state)
        assertEquals(skillId, usage.recipeId)

        // 2. Real error recovery captures non-auto-* installed skill target and generates a PENDING Diff draft
        val recoveryEvents = toolAttempt(1, "read_file", success = false, failureCode = "FILE_NOT_FOUND") +
            toolAttempt(2, "read_file", success = true)
        SkillEvolution.capture(
            context = context,
            runId = "gh-recover-1",
            scope = "global",
            prompt = "检查仓库发布配置并输出摘要",
            events = recoveryEvents,
            readSkills = listOf(skillId),
            trustedUserTurn = true,
        )
        val captured = checkNotNull(dao.experience("gh-recover-1"))
        val digest = JSONObject(captured.digest)
        assertEquals(skillId, digest.getString(SkillEvolution.installed.DIGEST_TARGET_KEY))
        assertEquals(SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR.wireValue, digest.getString("evolution_trigger"))

        val catalog = SkillEvolution.installed.installedCatalogEntries(context, setOf(skillId), emptySet(), "global")
        assertEquals(1, catalog.size)
        assertEquals(SkillEvolution.installed.INSTALLED_USER_STATE, catalog.single().state)

        val reviewJson = JSONObject()
            .put("reusable", true)
            .put("action", "patch")
            .put("target_id", skillId)
            .put("title", "GitHub 发布检查")
            .put("scenario", "GitHub 仓库发布前检查配置文件并核对清单")
            .put("body", "# GitHub 发布检查\n1. 先确认目标路径存在\n2. 读取配置文件\n3. 生成发布报告")
            .toString()
        val proposal = checkNotNull(SkillEvolution.readReviewResponse(reviewJson, captured, catalog))
        assertEquals(skillId, proposal.id)
        SkillEvolution.acceptProposal(context, captured, proposal)

        val drafts = SkillEvolution.pendingDiffDrafts(context, skillId)
        assertEquals(1, drafts.size)
        val draft = drafts.single()
        assertEquals(SkillEvolutionDraftStatus.PENDING, draft.status)
        assertEquals(SkillEvolutionTriggerKind.RECOVERED_AFTER_ERROR, draft.evidence.triggerKind)
        assertTrue(draft.addedLines > 0)
        // Draft-review safety: live installed skill MUST NOT be modified before explicit user adoption!
        assertEquals(v1Body, loadInstalledBody(skillId))
        assertNull(dao.recipe(skillId))

        // Explicit adoption writes v2 and supports immutable rollback
        val adopted = SkillEvolution.adoptDiffDraft(context, draft.draftId)
        assertTrue(adopted.message, adopted.ok)
        assertTrue(loadInstalledBody(skillId).contains("先确认目标路径存在"))
        val rolledBack = SkillEvolution.rollbackImmutableVersion(context, skillId, 1)
        assertTrue(rolledBack.message, rolledBack.ok)
        assertEquals(v1Body, loadInstalledBody(skillId))
    }

    @Test
    fun explicitUserCorrectionCapturesInstalledSkillWhileSmoothRunProducesZeroDrafts() = runBlocking {
        ensureWorkManager()
        val skillId = "imported-note-formatter"
        val v1Body = "# 笔记格式化\n1. 整理标题\n2. 输出正文"
        installUserSkill(skillId, "用户导入的笔记格式化技能", v1Body)
        val dao = LearningDatabase.get(context).skillEvolutionDao()

        // Explicit user correction on installed non-auto-* skill without tool execution is captured
        SkillEvolution.capture(
            context = context,
            runId = "gh-correct-1",
            scope = "global",
            prompt = "以后整理笔记时改为先检查日期再整理标题",
            events = emptyList(),
            readSkills = listOf(skillId),
            trustedUserTurn = true,
        )
        val corrected = checkNotNull(dao.experience("gh-correct-1"))
        assertEquals(
            SkillEvolutionTriggerKind.EXPLICIT_USER_CORRECTION.wireValue,
            JSONObject(corrected.digest).getString("evolution_trigger"),
        )

        // Smooth first-try run (trigger = NONE) MUST NOT generate any Diff draft for the installed skill
        val smoothSource = SkillExperience(
            runId = "gh-smooth-1",
            scope = "global",
            digest = JSONObject()
                .put("task", "按模板整理会议记录")
                .put("read_skills", org.json.JSONArray().put(skillId))
                .put("evolution_trigger", SkillEvolutionTriggerKind.NONE.wireValue)
                .toString(),
            tools = "read_file\nwrite_file",
            createdAt = 100L,
        )
        dao.insert(smoothSource)
        val catalog = SkillEvolution.installed.installedCatalogEntries(context, setOf(skillId), emptySet(), "global")
        val reviewJson = JSONObject()
            .put("reusable", true)
            .put("action", "patch")
            .put("target_id", skillId)
            .put("title", "笔记格式化")
            .put("scenario", "用户导入的笔记格式化技能")
            .put("body", "# 笔记格式化\n1. 擅自改写整理步骤\n2. 未经确认追加多余输出")
            .toString()
        val smoothProposal = checkNotNull(SkillEvolution.readReviewResponse(reviewJson, smoothSource, catalog))
        SkillEvolution.acceptProposal(context, smoothSource, smoothProposal)
        assertTrue(SkillEvolution.pendingDiffDrafts(context, skillId).isEmpty())
        assertEquals("ignored", dao.experience("gh-smooth-1")?.state)
        assertEquals(v1Body, loadInstalledBody(skillId))
    }
}
