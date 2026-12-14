package io.github.mangi.nexo.data.repository

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 全应用可配置运行上限与资源配额（SharedPreferences 持久化，零新建数据库，零 agent.* 反向依赖）。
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

object AgentRuntimeLimitsStore {
    private const val PREFS_NAME = "nexo_agent_runtime_limits"

    private const val K_MAIN_LIMIT_ENABLED = "main_limit_enabled"
    private const val K_MAIN_SOFT_ROUNDS = "main_soft_rounds"
    private const val K_MAIN_HARD_ROUNDS = "main_hard_rounds"
    private const val K_MAIN_SOFT_TOOLS = "main_soft_tools"
    private const val K_MAIN_HARD_TOOLS = "main_hard_tools"
    private const val K_MAIN_HARD_MINUTES = "main_hard_minutes"
    private const val K_GOAL_DEFAULT_ROUNDS = "goal_default_rounds"
    private const val K_GOAL_DEFAULT_TOOLS = "goal_default_tools"
    private const val K_SUBAGENT_CONCURRENCY = "subagent_global_max_concurrency"
    private const val K_SUBAGENT_ROUNDS = "subagent_default_max_rounds"
    private const val K_SUBAGENT_TOOLS = "subagent_default_max_tools"
    private const val K_SUBAGENT_TIMEOUT_MIN = "subagent_default_timeout_minutes"
    private const val K_SUBAGENT_CONTEXT_TOKENS = "subagent_default_context_tokens"
    private const val K_COMPACTION_PERCENT = "compaction_threshold_percent"
    private const val K_MODEL_READ_TIMEOUT_S = "model_read_timeout_seconds"
    private const val K_MODEL_MAX_RETRIES = "model_max_retries"
    private const val K_TERMINAL_DEFAULT_TIMEOUT_S = "terminal_default_timeout_seconds"
    private const val K_TERMINAL_MAX_TIMEOUT_S = "terminal_max_timeout_seconds"
    private const val K_FILE_READ_MAX_KB = "file_read_max_kb"
    private const val K_FILE_WRITE_MAX_KB = "file_write_max_kb"
    private const val K_DETACHED_DAEMON_MAX = "detached_daemon_max_count"
    private const val K_BROWSER_MAX_TABS = "browser_max_tabs"
    private const val K_BROWSER_NAV_TIMEOUT_S = "browser_nav_timeout_seconds"
    private const val K_BROWSER_DOWNLOAD_MAX_MB = "browser_download_max_mb"
    private const val K_FILE_ATTACHMENT_MAX_MB = "file_attachment_max_mb"
    private const val K_IMAGE_SINGLE_MAX_MB = "image_single_max_mb"
    private const val K_IMAGE_TOTAL_MAX_MB = "image_total_max_mb"
    private const val K_QUICKJS_MEMORY_MB = "quickjs_max_memory_mb"
    private const val K_PLUGIN_TIMEOUT_S = "plugin_backend_timeout_seconds"
    private const val K_AUTOMATION_CONCURRENT = "automation_max_concurrent_runs"
    private const val K_AUTOMATION_TIMEOUT_MIN = "automation_run_timeout_minutes"
    private const val K_MEETING_WORKFLOW_CALLS = "meeting_workflow_max_calls"
    private const val K_MEETING_MAX_RECRUITS = "meeting_max_dynamic_recruits"

    private val mutableLimits = MutableStateFlow(AgentRuntimeLimits.DEFAULT)
    val limits: StateFlow<AgentRuntimeLimits> = mutableLimits.asStateFlow()

    private val syncHooks = CopyOnWriteArrayList<(AgentRuntimeLimits) -> Unit>()

    @Volatile
    private var initialized = false

    fun current(): AgentRuntimeLimits = mutableLimits.value

    @Synchronized
    fun initialize(context: Context): AgentRuntimeLimits {
        val loaded = read(context)
        mutableLimits.value = loaded
        initialized = true
        notifyHooks(loaded)
        return loaded
    }

    fun ensureInitialized(context: Context): AgentRuntimeLimits =
        if (initialized) mutableLimits.value else initialize(context)

    fun registerSyncHook(hook: (AgentRuntimeLimits) -> Unit) {
        syncHooks.add(hook)
        runCatching { hook(mutableLimits.value) }
    }

    fun read(context: Context): AgentRuntimeLimits = readFromPrefs(prefs(context))

    fun save(context: Context, value: AgentRuntimeLimits): AgentRuntimeLimits {
        val normalized = value.normalized()
        writeToPrefs(prefs(context), normalized)
        mutableLimits.value = normalized
        initialized = true
        notifyHooks(normalized)
        return normalized
    }

    fun update(context: Context, transform: (AgentRuntimeLimits) -> AgentRuntimeLimits): AgentRuntimeLimits {
        val base = ensureInitialized(context)
        return save(context, transform(base))
    }

    fun resetToDefaults(context: Context): AgentRuntimeLimits = save(context, AgentRuntimeLimits.DEFAULT)

    internal fun setInMemoryForTesting(value: AgentRuntimeLimits): AgentRuntimeLimits {
        val normalized = value.normalized()
        mutableLimits.value = normalized
        notifyHooks(normalized)
        return normalized
    }

    internal fun resetInMemoryForTesting() {
        mutableLimits.value = AgentRuntimeLimits.DEFAULT
        initialized = false
        notifyHooks(AgentRuntimeLimits.DEFAULT)
    }

    private fun notifyHooks(value: AgentRuntimeLimits) {
        syncHooks.forEach { hook -> runCatching { hook(value) } }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun readFromPrefs(prefs: SharedPreferences): AgentRuntimeLimits {
        val d = AgentRuntimeLimits.DEFAULT
        return AgentRuntimeLimits(
            mainLimitEnabled = prefs.getBoolean(K_MAIN_LIMIT_ENABLED, d.mainLimitEnabled),
            mainSoftRounds = prefs.getInt(K_MAIN_SOFT_ROUNDS, d.mainSoftRounds),
            mainHardRounds = prefs.getInt(K_MAIN_HARD_ROUNDS, d.mainHardRounds),
            mainSoftTools = prefs.getInt(K_MAIN_SOFT_TOOLS, d.mainSoftTools),
            mainHardTools = prefs.getInt(K_MAIN_HARD_TOOLS, d.mainHardTools),
            mainHardMinutes = prefs.getInt(K_MAIN_HARD_MINUTES, d.mainHardMinutes),
            goalDefaultRounds = prefs.getInt(K_GOAL_DEFAULT_ROUNDS, d.goalDefaultRounds),
            goalDefaultTools = prefs.getInt(K_GOAL_DEFAULT_TOOLS, d.goalDefaultTools),
            subagentGlobalMaxConcurrency = prefs.getInt(K_SUBAGENT_CONCURRENCY, d.subagentGlobalMaxConcurrency),
            subagentDefaultMaxRounds = prefs.getInt(K_SUBAGENT_ROUNDS, d.subagentDefaultMaxRounds),
            subagentDefaultMaxTools = prefs.getInt(K_SUBAGENT_TOOLS, d.subagentDefaultMaxTools),
            subagentDefaultTimeoutMinutes = prefs.getInt(K_SUBAGENT_TIMEOUT_MIN, d.subagentDefaultTimeoutMinutes),
            subagentDefaultContextTokens = prefs.getInt(K_SUBAGENT_CONTEXT_TOKENS, d.subagentDefaultContextTokens),
            compactionThresholdPercent = prefs.getInt(K_COMPACTION_PERCENT, d.compactionThresholdPercent),
            modelReadTimeoutSeconds = prefs.getInt(K_MODEL_READ_TIMEOUT_S, d.modelReadTimeoutSeconds),
            modelMaxRetries = prefs.getInt(K_MODEL_MAX_RETRIES, d.modelMaxRetries),
            terminalDefaultTimeoutSeconds = prefs.getInt(K_TERMINAL_DEFAULT_TIMEOUT_S, d.terminalDefaultTimeoutSeconds),
            terminalMaxTimeoutSeconds = prefs.getInt(K_TERMINAL_MAX_TIMEOUT_S, d.terminalMaxTimeoutSeconds),
            fileReadMaxKb = prefs.getInt(K_FILE_READ_MAX_KB, d.fileReadMaxKb),
            fileWriteMaxKb = prefs.getInt(K_FILE_WRITE_MAX_KB, d.fileWriteMaxKb),
            detachedDaemonMaxCount = prefs.getInt(K_DETACHED_DAEMON_MAX, d.detachedDaemonMaxCount),
            browserMaxTabs = prefs.getInt(K_BROWSER_MAX_TABS, d.browserMaxTabs),
            browserNavTimeoutSeconds = prefs.getInt(K_BROWSER_NAV_TIMEOUT_S, d.browserNavTimeoutSeconds),
            browserDownloadMaxMb = prefs.getInt(K_BROWSER_DOWNLOAD_MAX_MB, d.browserDownloadMaxMb),
            fileAttachmentMaxMb = prefs.getInt(K_FILE_ATTACHMENT_MAX_MB, d.fileAttachmentMaxMb),
            imageSingleMaxMb = prefs.getInt(K_IMAGE_SINGLE_MAX_MB, d.imageSingleMaxMb),
            imageTotalMaxMb = prefs.getInt(K_IMAGE_TOTAL_MAX_MB, d.imageTotalMaxMb),
            quickJsMaxMemoryMb = prefs.getInt(K_QUICKJS_MEMORY_MB, d.quickJsMaxMemoryMb),
            pluginBackendTimeoutSeconds = prefs.getInt(K_PLUGIN_TIMEOUT_S, d.pluginBackendTimeoutSeconds),
            automationMaxConcurrentRuns = prefs.getInt(K_AUTOMATION_CONCURRENT, d.automationMaxConcurrentRuns),
            automationRunTimeoutMinutes = prefs.getInt(K_AUTOMATION_TIMEOUT_MIN, d.automationRunTimeoutMinutes),
            meetingWorkflowMaxCalls = prefs.getInt(K_MEETING_WORKFLOW_CALLS, d.meetingWorkflowMaxCalls),
            meetingMaxDynamicRecruits = prefs.getInt(K_MEETING_MAX_RECRUITS, d.meetingMaxDynamicRecruits),
        ).normalized()
    }

    private fun writeToPrefs(prefs: SharedPreferences, v: AgentRuntimeLimits) {
        prefs.edit()
            .putBoolean(K_MAIN_LIMIT_ENABLED, v.mainLimitEnabled)
            .putInt(K_MAIN_SOFT_ROUNDS, v.mainSoftRounds)
            .putInt(K_MAIN_HARD_ROUNDS, v.mainHardRounds)
            .putInt(K_MAIN_SOFT_TOOLS, v.mainSoftTools)
            .putInt(K_MAIN_HARD_TOOLS, v.mainHardTools)
            .putInt(K_MAIN_HARD_MINUTES, v.mainHardMinutes)
            .putInt(K_GOAL_DEFAULT_ROUNDS, v.goalDefaultRounds)
            .putInt(K_GOAL_DEFAULT_TOOLS, v.goalDefaultTools)
            .putInt(K_SUBAGENT_CONCURRENCY, v.subagentGlobalMaxConcurrency)
            .putInt(K_SUBAGENT_ROUNDS, v.subagentDefaultMaxRounds)
            .putInt(K_SUBAGENT_TOOLS, v.subagentDefaultMaxTools)
            .putInt(K_SUBAGENT_TIMEOUT_MIN, v.subagentDefaultTimeoutMinutes)
            .putInt(K_SUBAGENT_CONTEXT_TOKENS, v.subagentDefaultContextTokens)
            .putInt(K_COMPACTION_PERCENT, v.compactionThresholdPercent)
            .putInt(K_MODEL_READ_TIMEOUT_S, v.modelReadTimeoutSeconds)
            .putInt(K_MODEL_MAX_RETRIES, v.modelMaxRetries)
            .putInt(K_TERMINAL_DEFAULT_TIMEOUT_S, v.terminalDefaultTimeoutSeconds)
            .putInt(K_TERMINAL_MAX_TIMEOUT_S, v.terminalMaxTimeoutSeconds)
            .putInt(K_FILE_READ_MAX_KB, v.fileReadMaxKb)
            .putInt(K_FILE_WRITE_MAX_KB, v.fileWriteMaxKb)
            .putInt(K_DETACHED_DAEMON_MAX, v.detachedDaemonMaxCount)
            .putInt(K_BROWSER_MAX_TABS, v.browserMaxTabs)
            .putInt(K_BROWSER_NAV_TIMEOUT_S, v.browserNavTimeoutSeconds)
            .putInt(K_BROWSER_DOWNLOAD_MAX_MB, v.browserDownloadMaxMb)
            .putInt(K_FILE_ATTACHMENT_MAX_MB, v.fileAttachmentMaxMb)
            .putInt(K_IMAGE_SINGLE_MAX_MB, v.imageSingleMaxMb)
            .putInt(K_IMAGE_TOTAL_MAX_MB, v.imageTotalMaxMb)
            .putInt(K_QUICKJS_MEMORY_MB, v.quickJsMaxMemoryMb)
            .putInt(K_PLUGIN_TIMEOUT_S, v.pluginBackendTimeoutSeconds)
            .putInt(K_AUTOMATION_CONCURRENT, v.automationMaxConcurrentRuns)
            .putInt(K_AUTOMATION_TIMEOUT_MIN, v.automationRunTimeoutMinutes)
            .putInt(K_MEETING_WORKFLOW_CALLS, v.meetingWorkflowMaxCalls)
            .putInt(K_MEETING_MAX_RECRUITS, v.meetingMaxDynamicRecruits)
            .commit()
    }
}
