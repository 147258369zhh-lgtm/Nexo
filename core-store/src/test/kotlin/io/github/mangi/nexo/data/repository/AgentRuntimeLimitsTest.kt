package io.github.mangi.nexo.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AgentRuntimeLimitsTest {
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
}
