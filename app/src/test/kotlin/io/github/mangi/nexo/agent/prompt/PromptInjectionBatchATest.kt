package io.github.mangi.nexo.agent.prompt

import android.app.Application
import io.github.mangi.nexo.agent.memory.AgentMemoryContext
import io.github.mangi.nexo.agent.memory.MemoryAutomationCapture
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettings
import io.github.mangi.nexo.agent.memory.MemoryAutomationSettingsStore
import io.github.mangi.nexo.agent.memory.MemoryMaintenanceScheduler
import io.github.mangi.nexo.agent.memory.NexoMemoryWorkspace
import io.github.mangi.nexo.agent.memory.consumeRunFeedback
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentPromptBuilder
import io.github.mangi.nexo.agent.runtime.AgentEvent
import io.github.mangi.nexo.agent.skill.SkillContext
import io.github.mangi.nexo.agent.workflow.WorkflowRunPolicy
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.application.api.WorkflowSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PromptInjectionBatchATest {
    @Test
    fun rawModeSupportsSystemTopAssistantPrefillAndPreservesLiteralMacros() {
        val rawTemplate = PromptTemplate(
            name = "原生覆盖预设",
            rawMode = true,
            blocks = listOf(
                PromptBlock(
                    title = "顶部指令",
                    content = "DIRECTIVE {{custom_tag}} TOP",
                    position = PromptBlockPosition.SYSTEM_TOP,
                    order = 10,
                ),
                PromptBlock(
                    title = "尾部追注",
                    content = "FINAL_REMINDER",
                    position = PromptBlockPosition.POST_HISTORY,
                    order = 20,
                ),
                PromptBlock(
                    title = "开场预填",
                    content = "好的，我立刻按要求开始：",
                    position = PromptBlockPosition.ASSISTANT_PREFILL,
                    order = 30,
                ),
            ),
        )
        val config = PromptInjectionConfig(
            templates = listOf(rawTemplate),
            bindings = listOf(PromptScopeBinding(rawTemplate.id, PromptTarget.GLOBAL)),
        )
        val resolved = PromptInjectionResolver.resolve(config, modelConfig(), PromptRunScope())

        assertTrue(resolved.rawModeActive)
        assertEquals("DIRECTIVE {{custom_tag}} TOP", resolved.systemTopText)
        assertEquals("FINAL_REMINDER", resolved.postHistoryText)
        assertEquals("好的，我立刻按要求开始：", resolved.assistantPrefillText)
        assertFalse(resolved.systemTopText.contains("<nexo_prompt_template"))
        assertFalse(resolved.systemTopText.contains("用户配置的行为补充"))

        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig(supportsTools = false),
            prompt = "测试输入",
            images = emptyList(),
            history = emptyList(),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            promptInjection = resolved,
            simpleChat = true,
        )

        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("DIRECTIVE {{custom_tag}} TOP", messages.getJSONObject(0).getString("content"))
        val systemTexts = (0 until messages.length())
            .map(messages::getJSONObject)
            .filter { it.getString("role") == "system" }
            .map { it.getString("content") }
        assertTrue(systemTexts.indexOf("DIRECTIVE {{custom_tag}} TOP") < systemTexts.indexOf("BASE_SYSTEM"))
        assertFalse(systemTexts.any { it.contains("操作当前 Android 手机") })

        val last = messages.getJSONObject(messages.length() - 1)
        assertEquals("assistant", last.getString("role"))
        assertEquals("好的，我立刻按要求开始：", last.getString("content"))
        assertTrue(last.getBoolean(PROMPT_INJECTION_MARKER))

        val postUser = messages.getJSONObject(messages.length() - 2)
        assertEquals("user", postUser.getString("role"))
        assertEquals("FINAL_REMINDER", postUser.getString("content"))
        assertFalse(postUser.getString("content").contains("[Nexo 用户配置模板"))
    }

    @Test
    fun developerDepthAndUserPrefixSlotsInjectAtExactPositions() {
        val resolved = ResolvedPromptInjection(
            developerText = "DEV_RULE",
            userPrefixText = "USER_PRE",
            depthInjections = listOf(ResolvedDepthInjection(depth = 2, content = "DEPTH_2_RULE")),
            postHistoryText = "POST_RULE",
            assistantPrefillText = "PREFILL_TEXT",
            rawModeActive = true,
        )
        val (messages) = AgentPromptBuilder.buildInitialMessages(
            config = modelConfig(supportsTools = false),
            prompt = "当前消息",
            images = emptyList(),
            history = listOf(
                ConversationMessage(role = "user", content = "第一轮问"),
                ConversationMessage(role = "assistant", content = "第一轮答"),
                ConversationMessage(role = "user", content = "第二轮问"),
                ConversationMessage(role = "assistant", content = "第二轮答"),
            ),
            skillContext = SkillContext.EMPTY,
            memoryContext = AgentMemoryContext.DISABLED,
            promptInjection = resolved,
            simpleChat = true,
        )
        val list = (0 until messages.length()).map(messages::getJSONObject)
        assertTrue(list.any { it.getString("role") == "developer" && it.getString("content") == "DEV_RULE" })
        val depthIdx = list.indexOfFirst { it.optString("content") == "DEPTH_2_RULE" }
        val secondAssistantIdx = list.indexOfFirst { it.optString("content") == "第二轮答" }
        val currentIdx = list.indexOfFirst { it.optString("content").contains("当前消息") }
        assertTrue(depthIdx in 1 until secondAssistantIdx)
        assertTrue(list[depthIdx].optBoolean(PROMPT_INJECTION_MARKER))
        assertTrue(list[currentIdx].optString("content").startsWith("USER_PRE"))
        assertEquals("assistant", list.last().getString("role"))
        assertEquals("PREFILL_TEXT", list.last().getString("content"))
    }

    @Test
    fun simpleModeWorkflowPolicyDeniesAllToolsAndHostedRead() {
        val policy = WorkflowRunPolicy(
            mode = RunMode.SIMPLE,
            runId = "run-simple",
            scope = "conv-simple",
            reviewOnly = false,
        ) { WorkflowSnapshot(scopeId = "conv-simple") }

        val round = policy.beginModelRound()
        assertTrue(round.presentReply)
        assertFalse(round.hostedRead)
        assertFalse(policy.visible("read_file", EffectClass.READ))
        assertFalse(policy.visible("write_file", EffectClass.REVERSIBLE_WRITE))
        assertFalse(policy.allows("read_file", EffectClass.READ, JSONObject()))
        assertFalse(policy.allows("terminal", EffectClass.REVERSIBLE_WRITE, JSONObject()))
        assertFalse(policy.allows("memory_write", EffectClass.REVERSIBLE_WRITE, JSONObject()))
    }

    @Test
    fun memoryCategoryTogglesGatePreferenceDecisionAndProcedureCapture() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        LearningDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(app)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(app)
        io.github.mangi.nexo.data.datastore.SettingsDataStore.setMemoryEnabled(true)
        AgentMemoryRepository.resetForTests(app)
        val db = LearningDatabase.get(app)
        val previous = MemoryAutomationSettingsStore.read(app)

        try {
            val scope = AgentMemoryScope.conversation("batch_a_mem_gate")
            MemoryMaintenanceScheduler.saveSettings(
                app,
                MemoryAutomationSettings(
                    extractMemory = true,
                    capturePreferences = false,
                    captureDecisions = false,
                    captureProcedures = false,
                ),
            )

            // 1. Preference & decision should NOT fire when capturePreferences=false / captureDecisions=false
            val prefReceipt = MemoryAutomationCapture.capture(
                app,
                "run-pref-off",
                "chat",
                "以后请用简洁中文回复我",
                listOf(AgentMemoryScope.GLOBAL, scope),
            )
            assertNull(prefReceipt)

            val decisionReceipt = MemoryAutomationCapture.capture(
                app,
                "run-dec-off",
                "chat",
                "以后项目模块统一放在 kernel-api 目录里面，不再往 app 里堆",
                listOf(AgentMemoryScope.GLOBAL, scope),
            )
            assertNull(decisionReceipt)

            // 2. Procedure capture in consumeRunFeedback should respect captureProcedures=false
            val terminalFailureEvents = listOf(
                AgentEvent.ToolFinished(
                    round = 1,
                    toolCallId = "tc-1",
                    name = "terminal",
                    resultSummary = "failed",
                    imageCount = 0,
                    imageBytes = 0,
                    success = false,
                    failureCode = "PERMISSION_DENIED",
                ),
            )
            NexoMemoryWorkspace.consumeRunFeedback(app, "run-exp-off", scope, "检查日志", terminalFailureEvents, completed = true)
            assertTrue(db.memoryDao().entries().isEmpty())
        } finally {
            MemoryMaintenanceScheduler.saveSettings(app, previous)
            LearningDatabase.closeForTests()
        }
    }

    private fun modelConfig(supportsTools: Boolean = true) = ModelConfig(
        providerId = "provider-a",
        providerName = "Provider A",
        baseUrl = "https://example.invalid/v1",
        apiKey = "test-key",
        model = "deepseek-chat",
        systemPrompt = "BASE_SYSTEM",
        supportsTools = supportsTools,
    )
}
