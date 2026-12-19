package io.github.mangi.nexo.data.repository

/**
 * 全应用可配置运行上限与资源配额的不可变快照。
 *
 * 约定：`0` 表示不限（仅限明确支持不限的字段，如主对话/子智能体的轮次、工具调用或时长上限）。
 */
data class AgentRuntimeLimits(
    // 主对话与目标预算
    val mainLimitEnabled: Boolean = false,
    val mainSoftRounds: Int = 48,
    val mainHardRounds: Int = 64,
    val mainSoftTools: Int = 100,
    val mainHardTools: Int = 300,
    val mainHardMinutes: Int = 60,
    val goalDefaultRounds: Int = 20,
    val goalDefaultTools: Int = 300,
    // 子智能体配额
    val subagentGlobalMaxConcurrency: Int = 8,
    val subagentDefaultMaxRounds: Int = 32,
    val subagentDefaultMaxTools: Int = 64,
    val subagentDefaultTimeoutMinutes: Int = 20,
    val subagentDefaultContextTokens: Int = 65_536,
    // 模型与上下文压缩
    val compactionThresholdPercent: Int = 70,
    val modelReadTimeoutSeconds: Int = 120,
    val modelMaxRetries: Int = 3,
    // 终端与文件工具
    val terminalDefaultTimeoutSeconds: Int = 30,
    val terminalMaxTimeoutSeconds: Int = 600,
    val fileReadMaxKb: Int = 32,
    val fileWriteMaxKb: Int = 512,
    val detachedDaemonMaxCount: Int = 8,
    // 浏览器与插件
    val browserMaxTabs: Int = 8,
    val browserNavTimeoutSeconds: Int = 25,
    val browserDownloadMaxMb: Int = 32,
    val fileAttachmentMaxMb: Int = 128,
    val imageSingleMaxMb: Int = 64,
    val imageTotalMaxMb: Int = 128,
    val quickJsMaxMemoryMb: Int = 64,
    val pluginBackendTimeoutSeconds: Int = 30,
    // 自动任务与会议室
    val automationMaxConcurrentRuns: Int = 3,
    val automationRunTimeoutMinutes: Int = 10,
    val meetingWorkflowMaxCalls: Int = 64,
    val meetingMaxDynamicRecruits: Int = 3,
) {
    fun normalized(): AgentRuntimeLimits {
        val hardRounds = normalizeUnlimited(mainHardRounds, MAX_MAIN_HARD_ROUNDS)
        val softRounds = if (hardRounds == 0) {
            normalizeUnlimited(mainSoftRounds, MAX_MAIN_HARD_ROUNDS)
        } else {
            normalizeUnlimited(mainSoftRounds, hardRounds)
        }
        val hardTools = normalizeUnlimited(mainHardTools, MAX_MAIN_HARD_TOOLS)
        val softTools = if (hardTools == 0) {
            normalizeUnlimited(mainSoftTools, MAX_MAIN_HARD_TOOLS)
        } else {
            normalizeUnlimited(mainSoftTools, hardTools)
        }
        val maxTermTimeout = terminalMaxTimeoutSeconds.coerceIn(MIN_TERMINAL_MAX_TIMEOUT_S, MAX_TERMINAL_MAX_TIMEOUT_S)
        val defaultTermTimeout = terminalDefaultTimeoutSeconds.coerceIn(
            MIN_TERMINAL_DEFAULT_TIMEOUT_S,
            minOf(MAX_TERMINAL_DEFAULT_TIMEOUT_S, maxTermTimeout),
        )
        return copy(
            mainSoftRounds = softRounds,
            mainHardRounds = hardRounds,
            mainSoftTools = softTools,
            mainHardTools = hardTools,
            mainHardMinutes = normalizeUnlimited(mainHardMinutes, MAX_MAIN_HARD_MINUTES),
            goalDefaultRounds = goalDefaultRounds.coerceIn(1, MAX_GOAL_ROUNDS),
            goalDefaultTools = goalDefaultTools.coerceIn(1, MAX_GOAL_TOOLS),
            subagentGlobalMaxConcurrency = subagentGlobalMaxConcurrency.coerceIn(1, MAX_SUBAGENT_CONCURRENCY),
            subagentDefaultMaxRounds = normalizeUnlimited(subagentDefaultMaxRounds, MAX_SUBAGENT_ROUNDS),
            subagentDefaultMaxTools = normalizeUnlimited(subagentDefaultMaxTools, MAX_SUBAGENT_TOOLS),
            subagentDefaultTimeoutMinutes = subagentDefaultTimeoutMinutes.coerceIn(1, MAX_SUBAGENT_TIMEOUT_MIN),
            subagentDefaultContextTokens = subagentDefaultContextTokens.coerceIn(
                MIN_SUBAGENT_CONTEXT_TOKENS,
                MAX_SUBAGENT_CONTEXT_TOKENS,
            ),
            compactionThresholdPercent = compactionThresholdPercent.coerceIn(
                MIN_COMPACTION_PERCENT,
                MAX_COMPACTION_PERCENT,
            ),
            modelReadTimeoutSeconds = modelReadTimeoutSeconds.coerceIn(
                MIN_MODEL_READ_TIMEOUT_S,
                MAX_MODEL_READ_TIMEOUT_S,
            ),
            modelMaxRetries = modelMaxRetries.coerceIn(0, MAX_MODEL_RETRIES),
            terminalDefaultTimeoutSeconds = defaultTermTimeout,
            terminalMaxTimeoutSeconds = maxTermTimeout,
            fileReadMaxKb = fileReadMaxKb.coerceIn(MIN_FILE_READ_KB, MAX_FILE_READ_KB),
            fileWriteMaxKb = fileWriteMaxKb.coerceIn(MIN_FILE_WRITE_KB, MAX_FILE_WRITE_KB),
            detachedDaemonMaxCount = detachedDaemonMaxCount.coerceIn(MIN_DAEMON_COUNT, MAX_DAEMON_COUNT),
            browserMaxTabs = browserMaxTabs.coerceIn(MIN_BROWSER_TABS, MAX_BROWSER_TABS),
            browserNavTimeoutSeconds = browserNavTimeoutSeconds.coerceIn(
                MIN_BROWSER_NAV_TIMEOUT_S,
                MAX_BROWSER_NAV_TIMEOUT_S,
            ),
            browserDownloadMaxMb = browserDownloadMaxMb.coerceIn(MIN_BROWSER_DOWNLOAD_MB, MAX_BROWSER_DOWNLOAD_MB),
            fileAttachmentMaxMb = fileAttachmentMaxMb.coerceIn(MIN_FILE_ATTACHMENT_MB, MAX_FILE_ATTACHMENT_MB),
            imageSingleMaxMb = imageSingleMaxMb.coerceIn(MIN_IMAGE_MB, MAX_IMAGE_MB),
            imageTotalMaxMb = maxOf(imageSingleMaxMb.coerceIn(MIN_IMAGE_MB, MAX_IMAGE_MB), imageTotalMaxMb.coerceIn(MIN_IMAGE_MB, MAX_IMAGE_MB)),
            quickJsMaxMemoryMb = quickJsMaxMemoryMb.coerceIn(MIN_QUICKJS_MEMORY_MB, MAX_QUICKJS_MEMORY_MB),
            pluginBackendTimeoutSeconds = pluginBackendTimeoutSeconds.coerceIn(
                MIN_PLUGIN_TIMEOUT_S,
                MAX_PLUGIN_TIMEOUT_S,
            ),
            automationMaxConcurrentRuns = automationMaxConcurrentRuns.coerceIn(1, MAX_AUTOMATION_CONCURRENT),
            automationRunTimeoutMinutes = automationRunTimeoutMinutes.coerceIn(
                MIN_AUTOMATION_TIMEOUT_MIN,
                MAX_AUTOMATION_TIMEOUT_MIN,
            ),
            meetingWorkflowMaxCalls = meetingWorkflowMaxCalls.coerceIn(
                MIN_MEETING_WORKFLOW_CALLS,
                MAX_MEETING_WORKFLOW_CALLS,
            ),
            meetingMaxDynamicRecruits = meetingMaxDynamicRecruits.coerceIn(1, MAX_MEETING_RECRUITS),
        )
    }

    companion object {
        val DEFAULT = AgentRuntimeLimits()

        const val MAX_MAIN_HARD_ROUNDS = 1_000
        const val MAX_MAIN_HARD_TOOLS = 5_000
        const val MAX_MAIN_HARD_MINUTES = 1_440
        const val MAX_GOAL_ROUNDS = 500
        const val MAX_GOAL_TOOLS = 5_000

        const val MAX_SUBAGENT_CONCURRENCY = 16
        const val MAX_SUBAGENT_ROUNDS = 500
        const val MAX_SUBAGENT_TOOLS = 500
        const val MAX_SUBAGENT_TIMEOUT_MIN = 240
        const val MIN_SUBAGENT_CONTEXT_TOKENS = 16_000
        const val MAX_SUBAGENT_CONTEXT_TOKENS = 2_000_000

        const val MIN_COMPACTION_PERCENT = 50
        const val MAX_COMPACTION_PERCENT = 92
        const val MIN_MODEL_READ_TIMEOUT_S = 30
        const val MAX_MODEL_READ_TIMEOUT_S = 600
        const val MAX_MODEL_RETRIES = 10

        const val MIN_TERMINAL_DEFAULT_TIMEOUT_S = 5
        const val MAX_TERMINAL_DEFAULT_TIMEOUT_S = 600
        const val MIN_TERMINAL_MAX_TIMEOUT_S = 60
        const val MAX_TERMINAL_MAX_TIMEOUT_S = 3_600
        const val MIN_FILE_READ_KB = 16
        const val MAX_FILE_READ_KB = 512
        const val MIN_FILE_WRITE_KB = 64
        const val MAX_FILE_WRITE_KB = 4_096
        const val MIN_DAEMON_COUNT = 2
        const val MAX_DAEMON_COUNT = 32

        const val MIN_BROWSER_TABS = 2
        const val MAX_BROWSER_TABS = 24
        const val MIN_BROWSER_NAV_TIMEOUT_S = 10
        const val MAX_BROWSER_NAV_TIMEOUT_S = 120
        const val MIN_BROWSER_DOWNLOAD_MB = 8
        const val MAX_BROWSER_DOWNLOAD_MB = 512
        const val MIN_IMAGE_MB = 8
        const val MAX_IMAGE_MB = 512
        const val MIN_FILE_ATTACHMENT_MB = 16
        const val MAX_FILE_ATTACHMENT_MB = 2_048
        const val MIN_QUICKJS_MEMORY_MB = 16
        const val MAX_QUICKJS_MEMORY_MB = 256
        const val MIN_PLUGIN_TIMEOUT_S = 10
        const val MAX_PLUGIN_TIMEOUT_S = 300

        const val MAX_AUTOMATION_CONCURRENT = 8
        const val MIN_AUTOMATION_TIMEOUT_MIN = 2
        const val MAX_AUTOMATION_TIMEOUT_MIN = 60
        const val MIN_MEETING_WORKFLOW_CALLS = 8
        const val MAX_MEETING_WORKFLOW_CALLS = 256
        const val MAX_MEETING_RECRUITS = 8

        private fun normalizeUnlimited(value: Int, max: Int): Int = when {
            value <= 0 -> 0
            value > max -> max
            else -> value
        }
    }
}

/** Only the process owner binds the source. Each read sees the latest immutable value. */
fun interface RuntimeLimitsProvider {
    fun current(): AgentRuntimeLimits

    companion object {
        @Volatile private var source: RuntimeLimitsProvider? = null

        @Synchronized
        fun bind(provider: RuntimeLimitsProvider) {
            check(source == null || source === provider) { "RUNTIME_LIMITS_ALREADY_BOUND" }
            source = provider
        }

        fun current(): AgentRuntimeLimits = source?.current() ?: AgentRuntimeLimits.DEFAULT
    }
}
