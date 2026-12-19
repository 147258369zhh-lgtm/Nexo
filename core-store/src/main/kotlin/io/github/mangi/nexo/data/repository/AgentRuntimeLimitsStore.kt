package io.github.mangi.nexo.data.repository

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object AgentRuntimeLimitsStore : RuntimeLimitsProvider {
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

    init {
        RuntimeLimitsProvider.bind(this)
    }

    override fun current(): AgentRuntimeLimits = mutableLimits.value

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

    @Synchronized
    fun registerSyncHook(hook: (AgentRuntimeLimits) -> Unit) {
        syncHooks.add(hook)
        runCatching { hook(mutableLimits.value) }
    }

    fun read(context: Context): AgentRuntimeLimits = readFromPrefs(prefs(context))

    @Synchronized
    fun save(context: Context, value: AgentRuntimeLimits): AgentRuntimeLimits {
        val normalized = value.normalized()
        writeToPrefs(prefs(context), normalized)
        mutableLimits.value = normalized
        initialized = true
        notifyHooks(normalized)
        return normalized
    }

    @Synchronized
    fun update(context: Context, transform: (AgentRuntimeLimits) -> AgentRuntimeLimits): AgentRuntimeLimits {
        val base = ensureInitialized(context)
        return save(context, transform(base))
    }

    fun resetToDefaults(context: Context): AgentRuntimeLimits = save(context, AgentRuntimeLimits.DEFAULT)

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
