package io.github.mangi.nexo.data.repository

import android.app.Application
import io.github.mangi.nexo.agent.browser.AgentBrowserSession
import io.github.mangi.nexo.agent.model.ModelConfig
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
        SubagentConcurrencyGate.shared.setLimit(SubagentConcurrencyGate.DEFAULT_GLOBAL_LIMIT)
        ModelRequestRetry.configuredDefaultMaxRetries = 3
        AgentBrowserSession.configureLimits(8, 25_000L, 32L * 1024L * 1024L)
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
    fun unlimitedValuesSurviveSavingAndReloading() {
        val context = RuntimeEnvironment.getApplication()
        val saved = AgentRuntimeLimitsStore.save(context, AgentRuntimeLimits.DEFAULT.copy(
            mainLimitEnabled = true,
            mainSoftRounds = 0,
            mainHardRounds = 0,
            mainSoftTools = 0,
            mainHardTools = 0,
            mainHardMinutes = 0,
            subagentDefaultMaxRounds = 0,
            subagentDefaultMaxTools = 0,
        ))
        assertEquals(saved, AgentRuntimeLimitsStore.initialize(context))
        val budget = io.github.mangi.nexo.agent.runtime.RunBudgetPolicy.main(saved)
        assertNull(budget.softRounds)
        assertNull(budget.hardRounds)
        assertNull(budget.softToolCalls)
        assertNull(budget.hardToolCalls)
        assertNull(budget.hardDurationMs)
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
        AgentRuntimeLimitsStore.save(
            RuntimeEnvironment.getApplication(),
            AgentRuntimeLimits.DEFAULT.copy(compactionThresholdPercent = 80),
        )
        val budget80 = ContextBudgetPolicy.of(100_000)
        assertNotNull(budget80)
        assertEquals(80_000, budget80!!.triggerInputTokens)

        // 3. AgentRunResourceSettings honors mainLimitEnabled and unlimited(0) child limits.
        AgentRuntimeLimitsStore.save(
            RuntimeEnvironment.getApplication(),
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
                config = ModelConfig(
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
        AgentRuntimeLimitsStore.save(context, AgentRuntimeLimits.DEFAULT.copy(fileReadMaxKb = 128))
        assertEquals(128 * 1024, FileToolTextReader.maxReadLimitBytes())

        // 5. ModelRequestRetry exposes configuredDefaultMaxRetries for cross-module sync.
        ModelRequestRetry.configuredDefaultMaxRetries = 0
        assertEquals(0, ModelRequestRetry.configuredDefaultMaxRetries)
        ModelRequestRetry.configuredDefaultMaxRetries = 6
        assertEquals(6, ModelRequestRetry.configuredDefaultMaxRetries)
    }
}
