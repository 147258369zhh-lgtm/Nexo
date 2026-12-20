package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentToolProtocol
import org.json.JSONArray
import org.json.JSONObject

fun executeSubagentProfileManagement(toolCall: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult {
    val args = runCatching { JSONObject(toolCall.argumentsJson) }.getOrNull()
        ?: return errorResult("INVALID_ARGUMENTS", "subagent_profile 参数必须是合法的 JSON 对象")
    return when (val action = args.optString("action").trim().lowercase()) {
        "list" -> {
            val profiles = SubagentProfileCatalog.listAll()
            val items = JSONArray().also { array ->
                profiles.forEach { profile ->
                    array.put(
                        JSONObject()
                            .put("name", profile.name)
                            .put("builtin", profile.builtin)
                            .put("description", profile.summary)
                            .put("when_to_use", profile.whenToUse)
                            .put("display_name", profile.displayName)
                            .put("default_context_window", profile.defaultContextWindow ?: JSONObject.NULL)
                            .put("default_max_tool_calls", profile.defaultMaxToolCalls ?: JSONObject.NULL)
                            .put("tools", JSONArray(profile.toolHighlights)),
                    )
                }
            }
            AgentToolProtocol.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("action", "list")
                    .put("agents_dir", SubagentProfileCatalog.defaultAgentsDir().absolutePath)
                    .put("profiles", items)
                    .toString(),
            )
        }

        "get" -> {
            val name = args.optString("name").trim().lowercase()
            if (name.isEmpty()) return errorResult("INVALID_ARGUMENTS", "get 需要提供 name")
            val profile = SubagentProfileCatalog.get(name)
                ?: return errorResult("SUBAGENT_NOT_FOUND", "未找到 Subagent Profile：$name")
            AgentToolProtocol.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("action", "get")
                    .put("name", profile.name)
                    .put("builtin", profile.builtin)
                    .put("description", profile.summary)
                    .put("when_to_use", profile.whenToUse)
                    .put("display_name", profile.displayName)
                    .put("default_context_window", profile.defaultContextWindow ?: JSONObject.NULL)
                    .put("default_max_tool_calls", profile.defaultMaxToolCalls ?: JSONObject.NULL)
                    .put("model_preferences", JSONObject()
                        .put("reasoning", profile.modelRequirements.prefersReasoning)
                        .put("structured_output", profile.modelRequirements.prefersStructuredOutput)
                        .put("vision", profile.modelRequirements.prefersVision))
                    .put("tools", JSONArray(profile.toolHighlights))
                    .put("disallowed_tools", JSONArray(profile.disallowedTools.toList()))
                    .put("prompt", profile.roleInstruction)
                    .apply { profile.filePath?.let { put("file_path", it) } }
                    .toString(),
            )
        }

        "save" -> {
            val name = args.optString("name").trim().lowercase()
            val description = args.optString("description").trim()
            val whenToUse = args.optString("when_to_use").trim()
            val prompt = args.optString("prompt").trim()
            val explicitTools = args.optJSONArray("tools").toStringList()
            val permissionTools = SubagentPermissionCatalog.expandCategoryIds(
                args.optJSONArray("permission_presets").toStringList(),
            )
            val tools = (explicitTools + permissionTools).distinct().ifEmpty {
                if (args.has("permission_presets") || args.has("tools")) emptyList() else listOf("*")
            }
            val disallowedTools = (
                args.optJSONArray("disallowed_tools").toStringList() +
                    SubagentPermissionCatalog.expandCategoryIds(
                        args.optJSONArray("disallowed_permission_presets").toStringList(),
                    )
                ).distinct()
            runCatching {
                SubagentProfileCatalog.saveCustomProfile(
                    name = name,
                    description = description,
                    whenToUse = whenToUse,
                    tools = tools,
                    disallowedTools = disallowedTools,
                    prompt = prompt,
                )
            }.fold(
                onSuccess = { saved ->
                    AgentToolProtocol.ToolResult(
                        content = JSONObject()
                            .put("ok", true)
                            .put("action", "save")
                            .put("name", saved.name)
                            .put("description", saved.summary)
                            .put("tools", JSONArray(saved.toolHighlights))
                            .put("file_path", saved.filePath.orEmpty())
                            .put("message", "已保存自定义 Subagent \"${saved.name}\"，现在可直接通过 subagent(subagent_type=\"${saved.name}\", ...) 调用。")
                            .toString(),
                    )
                },
                onFailure = { error ->
                    errorResult("SUBAGENT_SAVE_FAILED", error.message ?: "保存自定义 Subagent 失败")
                },
            )
        }

        "delete" -> {
            val name = args.optString("name").trim().lowercase()
            if (name.isEmpty()) return errorResult("INVALID_ARGUMENTS", "delete 需要提供 name")
            if (name in SubagentProfile.BUILTIN_NAMES) {
                return errorResult("BUILTIN_SUBAGENT_IMMUTABLE", "内置 Subagent ($name) 不可删除")
            }
            val deleted = SubagentProfileCatalog.deleteCustomProfile(name)
            if (!deleted) {
                return errorResult("SUBAGENT_NOT_FOUND", "未找到可删除的自定义 Subagent：$name")
            }
            AgentToolProtocol.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("action", "delete")
                    .put("name", name)
                    .toString(),
            )
        }

        else -> errorResult("INVALID_ARGUMENTS", "未知的 action：$action（可选：list, get, save, delete）")
    }
}

internal fun JSONArray?.toStringList(): List<String> {
    if (this == null) return emptyList()
    return (0 until length())
        .mapNotNull { optString(it)?.trim()?.takeIf(String::isNotEmpty) }
}

internal fun errorResult(code: String, message: String): AgentToolProtocol.ToolResult =
    AgentToolProtocol.ToolResult(
        content = JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString(),
    )
