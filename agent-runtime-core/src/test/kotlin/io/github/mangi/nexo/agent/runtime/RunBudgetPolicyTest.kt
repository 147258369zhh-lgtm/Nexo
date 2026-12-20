package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.data.repository.AgentRuntimeLimits
import io.github.zhh_lgtm.nexo.kernel.api.RunBudget
import io.github.zhh_lgtm.nexo.run.RunBudgetDimension
import org.junit.Assert.*
import org.junit.Test

class RunBudgetPolicyTest {
    @Test fun grantExpiryTracksUnlimitedAndExtendedDurationsWithoutOverflow() {
        assertEquals(Long.MAX_VALUE, RunBudgetPolicy.grantExpiry(1_000L, null))
        assertEquals(61_000L, RunBudgetPolicy.grantExpiry(1_000L, 60_000L))
        assertEquals(121_000L, RunBudgetPolicy.grantExpiry(1_000L, 120_000L))
        assertEquals(Long.MAX_VALUE, RunBudgetPolicy.grantExpiry(1_000L, Long.MAX_VALUE))
    }
    @Test fun goalUsesItsOwnConfiguredBudgetsAndRetainsUnlimitedDuration() {
        val limits = AgentRuntimeLimits(mainSoftRounds = 48, mainHardRounds = 64,
            mainSoftTools = 100, mainHardTools = 300, mainHardMinutes = 0,
            goalDefaultRounds = 12, goalDefaultTools = 500)
        val goal = RunBudgetPolicy.goal(limits)
        assertEquals(12, goal.softRounds)
        assertEquals(12, goal.hardRounds)
        assertEquals(100, goal.softToolCalls)
        assertEquals(500, goal.hardToolCalls)
        assertNull(goal.hardDurationMs)
    }

    @Test fun mainHonorsUnlimitedFieldsAndChildKeepsAnyTighterInheritedLimits() {
        val limits = AgentRuntimeLimits(mainSoftRounds = 0, mainHardRounds = 0, mainHardMinutes = 5,
            subagentDefaultMaxRounds = 0, subagentDefaultMaxTools = 30, subagentDefaultTimeoutMinutes = 3)
        val main = RunBudgetPolicy.main(limits)
        assertNull(main.softRounds)
        assertNull(main.hardRounds)
        assertEquals(225_000L, main.softDurationMs)
        assertEquals(300_000L, main.hardDurationMs)
        val child = RunBudgetPolicy.child(RunBudget(hardRounds = 4, hardToolCalls = 7), limits)
        assertEquals(4, child.hardRounds)
        assertEquals(7, child.hardToolCalls)
        assertEquals(180_000L, child.hardDurationMs)
    }

    @Test fun extensionsSaturateInsteadOfWrappingAndCannotAffectOtherDimensions() {
        val original = RunBudget(hardRounds = Int.MAX_VALUE - 1, softDurationMs = 10,
            hardDurationMs = 20, hardToolCalls = 8, costLimitMicros = 123)
        val rounds = RunBudgetPolicy.extension(original, RunBudgetDimension.ROUNDS, Long.MAX_VALUE)
        assertEquals(original.copy(hardRounds = Int.MAX_VALUE), rounds)
        val duration = RunBudgetPolicy.extension(original, RunBudgetDimension.DURATION, Long.MAX_VALUE - 3)
        assertEquals(original.copy(softDurationMs = Long.MAX_VALUE, hardDurationMs = Long.MAX_VALUE), duration)
    }

    @Test fun maintenanceTasksRejectUnrecognizedSourcesAndNeverInheritTools() {
        val client = RuntimeModelTaskClient { error("mapping cannot open Binder") }
        val config = ModelConfig(baseUrl = "https://fixture.invalid", apiKey = "", model = "a",
            systemPrompt = "", terminalTools = true, supportsTools = true, hostedWebSearchEnabled = true)
        for (kind in RuntimeModelTaskKind.entries) {
            val input = client.request(kind, config, "rules", "fixture", "owner")
            assertEquals(kind, RuntimeModelTaskKind.from(input))
            assertFalse(input.config.supportsTools)
            assertFalse(input.config.terminalTools)
            assertFalse(input.config.hostedWebSearchEnabled)
            assertEquals(kind.timeoutMs, NexoRunMapper.fromLegacy(input).request.budget.hardDurationMs)
            assertThrows(IllegalStateException::class.java) {
                NexoRunMapper.fromLegacy(input.copy(handoff = input.handoff!!.copy(source = "unknown")))
            }
        }
    }
}
