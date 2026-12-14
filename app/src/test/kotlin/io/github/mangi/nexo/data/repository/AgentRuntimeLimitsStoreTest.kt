package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.ContextBudgetPolicy
import io.github.mangi.nexo.agent.model.ModelRequestRetry
import io.github.mangi.nexo.agent.runtime.AgentRunResourceSettings
import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.mangi.nexo.agent.terminal.FileToolTextReader
import io.github.mangi.nexo.config.Prefs
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.run.SubagentConcurrencyGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentRuntimeLimitsStoreTest {
    @After
    fun tearDown() {
        val context = RuntimeEnvironment.getApplication()
        AgentRuntimeLimitsStore.resetToDefaults(context)
        AgentRuntimeLimitsStore.resetInMemoryForTesting()
        SubagentConcurrencyGate.shared.setLimit(SubagentConcurrencyGate.DEFAULT_GLOBAL_LIMIT)
        ModelRequestRetry.configuredDefaultMaxRetries = 3
        AgentBrowserSession.configureLimits(8, 25_000L, 32L * 1024L * 1024L)
    }

    @Test
    fun defaultsMatchSpecification() {
        val d = AgentRuntimeLimits.DEFAULT
        assertFalse(d.mainLimitEnabled)
        assertEquals(48, d.mainSoftRounds)
        assertEquals(64, d.mainHardRounds)
        assertEquals(100, d.mainSoftTools)
        assertEquals(300, d.mainHardTools)
        assertEquals(60, d.mainHardMinutes)
        assertEquals(20, d.goalDefaultRounds)
        assertEquals(300, d.goalDefaultTools)
        assertEquals(8, d.subagentGlobalMaxConcurrency)
        assertEquals(32, d.subagentDefaultMaxRounds)
        assertEquals(64, d.subagentDefaultMaxTools)
        assertEquals(20, d.subagentDefaultTimeoutMinutes)
        assertEquals(65_536, d.subagentDefaultContextTokens)
        assertEquals(70, d.compactionThresholdPercent)
        assertEquals(120, d.modelReadTimeoutSeconds)
        assertEquals(3, d.modelMaxRetries)
        assertEquals(30, d.terminalDefaultTimeoutSeconds)
        assertEquals(600, d.terminalMaxTimeoutSeconds)
        assertEquals(32, d.fileReadMaxKb)
        assertEquals(512, d.fileWriteMaxKb)
        assertEquals(8, d.detachedDaemonMaxCount)
        assertEquals(8, d.browserMaxTabs)
        assertEquals(25, d.browserNavTimeoutSeconds)
        assertEquals(32, d.browserDownloadMaxMb)
        assertEquals(128, d.fileAttachmentMaxMb)
        assertEquals(64, d.imageSingleMaxMb)
        assertEquals(128, d.imageTotalMaxMb)
        assertEquals(64, d.quickJsMaxMemoryMb)
        assertEquals(30, d.pluginBackendTimeoutSeconds)
        assertEquals(3, d.automationMaxConcurrentRuns)
        assertEquals(10, d.automationRunTimeoutMinutes)
        assertEquals(64, d.meetingWorkflowMaxCalls)
        assertEquals(3, d.meetingMaxDynamicRecruits)
    }

    @Test
    fun normalizationClampsOutOfRangeValuesAndPreservesUnlimitedZero() {
        val raw = AgentRuntimeLimits(
            mainLimitEnabled = true,
            mainSoftRounds = 200,
            mainHardRounds = 80,
            mainSoftTools = -5,
            mainHardTools = 0,
            mainHardMinutes = 0,
            goalDefaultRounds = 0,
            goalDefaultTools = 99_999,
            subagentGlobalMaxConcurrency = 99,
            subagentDefaultMaxRounds = 0,
            subagentDefaultMaxTools = 0,
            subagentDefaultTimeoutMinutes = 999,
            subagentDefaultContextTokens = 9_999_999,
            compactionThresholdPercent = 99,
            modelReadTimeoutSeconds = 5,
            modelMaxRetries = 50,
            terminalDefaultTimeoutSeconds = 500,
            terminalMaxTimeoutSeconds = 120,
            fileReadMaxKb = 1,
            fileWriteMaxKb = 99_999,
            detachedDaemonMaxCount = 99,
            browserMaxTabs = 50,
            browserNavTimeoutSeconds = 1,
            browserDownloadMaxMb = 1,
            fileAttachmentMaxMb = 3_000,
            imageSingleMaxMb = 600,
            imageTotalMaxMb = 1,
            quickJsMaxMemoryMb = 1024,
            pluginBackendTimeoutSeconds = 999,
            automationMaxConcurrentRuns = 20,
            automationRunTimeoutMinutes = 1,
            meetingWorkflowMaxCalls = 999,
            meetingMaxDynamicRecruits = 0,
        ).normalized()

        assertEquals(80, raw.mainSoftRounds)
        assertEquals(80, raw.mainHardRounds)
        assertEquals(0, raw.mainSoftTools)
        assertEquals(0, raw.mainHardTools)
        assertEquals(0, raw.mainHardMinutes)
        assertEquals(1, raw.goalDefaultRounds)
        assertEquals(AgentRuntimeLimits.MAX_GOAL_TOOLS, raw.goalDefaultTools)
        assertEquals(16, raw.subagentGlobalMaxConcurrency)
        assertEquals(0, raw.subagentDefaultMaxRounds)
        assertEquals(0, raw.subagentDefaultMaxTools)
        assertEquals(240, raw.subagentDefaultTimeoutMinutes)
        assertEquals(2_000_000, raw.subagentDefaultContextTokens)
        assertEquals(92, raw.compactionThresholdPercent)
        assertEquals(30, raw.modelReadTimeoutSeconds)
        assertEquals(10, raw.modelMaxRetries)
        assertEquals(120, raw.terminalDefaultTimeoutSeconds)
        assertEquals(120, raw.terminalMaxTimeoutSeconds)
        assertEquals(16, raw.fileReadMaxKb)
        assertEquals(4_096, raw.fileWriteMaxKb)
        assertEquals(32, raw.detachedDaemonMaxCount)
        assertEquals(24, raw.browserMaxTabs)
        assertEquals(10, raw.browserNavTimeoutSeconds)
        assertEquals(8, raw.browserDownloadMaxMb)
        assertEquals(AgentRuntimeLimits.MAX_FILE_ATTACHMENT_MB, raw.fileAttachmentMaxMb)
        assertEquals(AgentRuntimeLimits.MAX_IMAGE_MB, raw.imageSingleMaxMb)
        assertEquals(AgentRuntimeLimits.MAX_IMAGE_MB, raw.imageTotalMaxMb)
        assertEquals(256, raw.quickJsMaxMemoryMb)
        assertEquals(300, raw.pluginBackendTimeoutSeconds)
        assertEquals(8, raw.automationMaxConcurrentRuns)
        assertEquals(2, raw.automationRunTimeoutMinutes)
        assertEquals(256, raw.meetingWorkflowMaxCalls)
        assertEquals(1, raw.meetingMaxDynamicRecruits)
    }

    @Test
    fun sharedPreferencesRoundTripAndResetToDefaults() {
        val context = RuntimeEnvironment.getApplication()
        val observed = mutableListOf<AgentRuntimeLimits>()
        AgentRuntimeLimitsStore.registerSyncHook { limits ->
            observed += limits
            io.github.mangi.nexo.agent.media.configureAgentImageByteLimit(limits.imageSingleMaxMb * 1024 * 1024)
        }

        val saved = AgentRuntimeLimitsStore.update(context) {
            it.copy(
                mainLimitEnabled = true,
                mainHardRounds = 128,
                subagentGlobalMaxConcurrency = 14,
                compactionThresholdPercent = 85,
                fileReadMaxKb = 256,
                fileAttachmentMaxMb = 256,
                imageSingleMaxMb = 96,
                imageTotalMaxMb = 192,
                browserMaxTabs = 20,
                meetingWorkflowMaxCalls = 180,
            )
        }
        assertEquals(14, saved.subagentGlobalMaxConcurrency)
        assertEquals(saved, AgentRuntimeLimitsStore.read(context))
        assertEquals(96 * 1024 * 1024, io.github.mangi.nexo.agent.media.configuredAgentImageByteLimit())
        assertTrue(observed.any { it.subagentGlobalMaxConcurrency == 14 && it.browserMaxTabs == 20 })

        val reset = AgentRuntimeLimitsStore.resetToDefaults(context)
        assertEquals(AgentRuntimeLimits.DEFAULT, reset)
        assertEquals(AgentRuntimeLimits.DEFAULT, AgentRuntimeLimitsStore.read(context))
    }

    @Test
    fun runtimeConsumersHonorUpdatedLimits() {
        // 1. SubagentConcurrencyGate defaults to 8 and resizes dynamically up to 16.
        val gate = SubagentConcurrencyGate()
        assertEquals(8, gate.limit())
        assertEquals(14, gate.setLimit(14))
        assertEquals(14, gate.limit())
        assertEquals(4, gate.setLimit(4))
        assertEquals(4, gate.limit())

        // 2. ContextBudgetPolicy honors compactionThresholdPercent.
        AgentRuntimeLimitsStore.setInMemoryForTesting(
            AgentRuntimeLimits.DEFAULT.copy(compactionThresholdPercent = 80),
        )
        val budget80 = ContextBudgetPolicy.of(100_000)
        assertNotNull(budget80)
        assertEquals(80_000, budget80!!.triggerInputTokens)

        // 3. AgentRunResourceSettings honors mainLimitEnabled and unlimited(0) child limits.
        AgentRuntimeLimitsStore.setInMemoryForTesting(
            AgentRuntimeLimits.DEFAULT.copy(
                mainLimitEnabled = true,
                mainSoftRounds = 20,
                mainHardRounds = 40,
                mainHardTools = 0,
                mainHardMinutes = 0,
                subagentDefaultMaxRounds = 0,
                subagentDefaultMaxTools = 250,
                subagentDefaultTimeoutMinutes = 45,
            ),
        )
        val chatBudget = AgentRunResourceSettings.budgetFor(
            AgentRuntimeWire.RunRequest(
                runId = "r1",
                prompt = "hello",
                config = AgentModelClient.ModelConfig(
                    baseUrl = "https://fixture.invalid",
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "",
                ),
                images = emptyList(),
                operation = AgentRuntimeWire.OP_CHAT,
            ),
        )
        assertNotNull(chatBudget)
        assertEquals(20, chatBudget!!.softRounds)
        assertEquals(40, chatBudget.hardRounds)
        assertNull(chatBudget.hardToolCalls)
        assertNull(chatBudget.hardDurationMs)

        val context = RuntimeEnvironment.getApplication()
        Prefs.initLocal(context)
        val localPrefs = Prefs.localAgentPreferences()
        localPrefs?.edit()?.putBoolean(Prefs.Keys.AGENT_CHILD_RESOURCE_LIMIT, true)?.commit()
        try {
            val childBudget = AgentRunResourceSettings.childBudget(RunBudget())
            assertNull(childBudget.hardRounds)
            assertEquals(250, childBudget.hardToolCalls)
            assertEquals(45L * 60_000L, childBudget.hardDurationMs)
        } finally {
            localPrefs?.edit()?.remove(Prefs.Keys.AGENT_CHILD_RESOURCE_LIMIT)?.commit()
        }

        // 4. FileToolTextReader honors fileReadMaxKb.
        AgentRuntimeLimitsStore.setInMemoryForTesting(AgentRuntimeLimits.DEFAULT.copy(fileReadMaxKb = 128))
        assertEquals(128 * 1024, FileToolTextReader.maxReadLimitBytes())

        // 5. ModelRequestRetry exposes configuredDefaultMaxRetries for cross-module sync.
        ModelRequestRetry.configuredDefaultMaxRetries = 0
        assertEquals(0, ModelRequestRetry.configuredDefaultMaxRetries)
        ModelRequestRetry.configuredDefaultMaxRetries = 6
        assertEquals(6, ModelRequestRetry.configuredDefaultMaxRetries)
    }
}
