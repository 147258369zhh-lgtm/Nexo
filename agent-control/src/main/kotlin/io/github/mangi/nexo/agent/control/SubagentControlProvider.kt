package io.github.mangi.nexo.agent.control

import io.github.mangi.nexo.agent.subagent.SubagentProfileCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object SubagentControlProvider : NexoControlProvider {
    override val providerId = "subagent_profiles"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.subagents",
            title = "子 Agent",
            category = "智能",
            summary = "读取内置与自定义子 Agent、角色指令和工具边界",
        ) { _ ->
            JSONObject().put(
                "subagents",
                JSONArray(SubagentProfileCatalog.listAll().take(100).map { profile ->
                    JSONObject()
                        .put("name", profile.name)
                        .put("summary", profile.summary)
                        .put("whenToUse", profile.whenToUse)
                        .put("builtin", profile.builtin)
                        .put("override", profile.override)
                        .put("toolHighlights", JSONArray(profile.toolHighlights))
                        .put(
                            "explicitTools",
                            profile.explicitTools?.let { JSONArray(it.toList()) } ?: JSONObject.NULL,
                        )
                        .put("disallowedTools", JSONArray(profile.disallowedTools.toList()))
                        .put("roleInstruction", profile.roleInstruction.take(4_000))
                }),
            )
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "subagent.create",
                    title = "创建子 Agent",
                    category = "智能",
                    summary = "创建或更新自定义子 Agent 的角色指令、使用条件和工具边界；工具边界不会提升运行时权限",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("name", JSONObject().put("type", "string").put("minLength", 2).put("maxLength", 48))
                                .put("description", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 600))
                                .put("prompt", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 32_000))
                                .put("whenToUse", JSONObject().put("type", "string").put("maxLength", 2_000))
                                .put("tools", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                                .put("disallowedTools", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
                                .put("overrideBuiltin", JSONObject().put("type", "boolean")),
                        )
                        .put("required", JSONArray(listOf("name", "description", "prompt")))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { _, parameters ->
                    withContext(Dispatchers.IO) {
                        val profile = SubagentProfileCatalog.saveCustomProfile(
                            name = parameters.getString("name"),
                            description = parameters.getString("description"),
                            prompt = parameters.getString("prompt"),
                            whenToUse = parameters.optString("whenToUse"),
                            tools = parameters.optJSONArray("tools").toStringList(),
                            disallowedTools = parameters.optJSONArray("disallowedTools").toStringList(),
                            overrideBuiltin = parameters.optBoolean("overrideBuiltin", false),
                        )
                        JSONObject()
                            .put("name", profile.name)
                            .put("summary", profile.summary)
                            .put("builtin", profile.builtin)
                    }
                },
            ),
        )
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "subagent.delete",
                    title = "删除自定义子 Agent",
                    category = "智能",
                    summary = "删除 agents 工作区中的自定义子 Agent；内置子 Agent 不会删除",
                    danger = NexoControlDanger.CONFIRM,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("name", JSONObject().put("type", "string").put("minLength", 2).put("maxLength", 48)),
                        )
                        .put("required", JSONArray().put("name"))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { _, parameters ->
                    val name = parameters.getString("name")
                    val deleted = withContext(Dispatchers.IO) {
                        SubagentProfileCatalog.deleteCustomProfile(name)
                    }
                    if (!deleted) throw NexoControlException("SUBAGENT_NOT_FOUND", "自定义子 Agent 不存在或无法安全删除")
                    JSONObject().put("name", name.trim().lowercase()).put("deleted", true)
                },
            ),
        )
    }

    private fun JSONArray?.toStringList(): List<String> {
        val array = this ?: return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                array.optString(index).trim().takeIf(String::isNotEmpty)?.let(::add)
            }
        }
    }
}
