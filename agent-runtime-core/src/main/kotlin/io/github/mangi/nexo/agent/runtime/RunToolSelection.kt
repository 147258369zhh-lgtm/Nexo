package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.AgentFileReferencePromptCodec
import io.github.mangi.nexo.agent.model.PromptSystemAssembler
import io.github.zhh_lgtm.nexo.kernel.api.RunMode

/** Initial tool visibility only. Authorization is checked independently at dispatch. */
object RunToolSelection {
    fun computeInitialToolIds(
        request: AgentRuntimeWire.RunRequest,
        mode: RunMode,
        hasWorkflowPolicy: Boolean,
        allowAutoEscalation: Boolean,
        hasWorkflowScope: Boolean,
        hasMeeting: Boolean,
        hasUiPayload: Boolean,
        hasRecoveredInput: Boolean,
        hasRoleplay: Boolean,
        hasProject: Boolean,
        hasInstalledSkills: Boolean,
        memoryEnabled: Boolean,
        hasMemoryScopes: Boolean,
        trustedMemoryTurn: Boolean,
        subagentAllowed: Boolean = false,
    ): Set<String> = buildSet {
        if (mode == RunMode.SIMPLE) return@buildSet
        if (subagentAllowed) add("subagent")
        if (hasInstalledSkills) add("skills_read")
        if (hasWorkflowPolicy || hasMeeting) {
            add("request_user_input")
        }
        if (hasMeeting) {
            addAll(listOf("read_file", "list_directory", "grep_files", "glob_files", "stat_file",
                "web_search", "fetch_url", "get_current_context", "knowledge_search"))
        }
        if (hasUiPayload && !hasRoleplay) {
            add("get_current_context")
            if (request.config.deviceDirectTools) add("device_status")
            if (request.config.browserTools) {
                add("web_search")
                add("fetch_url")
            }
        }
        when (mode) {
            RunMode.PLAN -> {
                add("plan_manage")
                add("notepad_manage")
            }
            RunMode.GOAL -> {
                add("goal_manage")
                add("plan_manage")
                add("notepad_manage")
            }
            RunMode.CHAT -> if (hasWorkflowScope) {
                // Always expose lightweight plan_manage so complex chat tasks can display live step progress.
                add("plan_manage")
                add("notepad_manage")
                if (allowAutoEscalation) add("goal_manage")
            }
            else -> Unit
        }
        if (hasUiPayload &&
            request.operation in setOf(AgentRuntimeWire.OP_CHAT, AgentRuntimeWire.OP_RESUME_INPUT) &&
            !hasRoleplay && request.config.terminalTools
        ) {
            val input = if (request.operation == AgentRuntimeWire.OP_CHAT && !hasRecoveredInput) {
                AgentFileReferencePromptCodec.parse(request.prompt)
            } else null
            if (input != null && PromptSystemAssembler.isMediaProcessingTask(input.request)) add("terminal")
            if (mode in setOf(RunMode.CHAT, RunMode.PLAN, RunMode.GOAL) || input?.references?.isNotEmpty() == true || hasProject) {
                add("read_file")
                add("list_directory")
                add("grep_files")
                add("glob_files")
                add("stat_file")
            }
        }
        if (memoryEnabled && hasMemoryScopes) {
            add("memory_get")
            add("memory_search")
        }
        if (memoryEnabled && trustedMemoryTurn) add("memory_write")
        if (request.operation == AgentRuntimeWire.OP_CHAT && request.handoff == null &&
            request.modelSessionId == AgentRuntimeWire.SOFTWARE_BUTLER_SESSION_ID
        ) add("nexo_control")
    }
}
