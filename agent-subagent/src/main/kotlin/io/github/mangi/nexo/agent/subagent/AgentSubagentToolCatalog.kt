package io.github.mangi.nexo.agent.subagent

import io.github.mangi.nexo.agent.model.AgentToolSchema
import io.github.mangi.nexo.data.model.ReasoningEffort
import io.github.zhh_lgtm.nexo.run.SubagentConcurrencyGate
import org.json.JSONArray
import org.json.JSONObject

/**
 * 声明给主 Agent 的 `subagent` 与 `subagent_profile` 工具 Schema。
 */
object AgentSubagentToolCatalog {
    const val TOOL_NAME = "subagent"
    const val PROFILE_TOOL_NAME = "subagent_profile"
    const val DEFAULT_MAX_PARALLEL_AGENTS = 3

    val names = setOf(TOOL_NAME, PROFILE_TOOL_NAME)

    fun appendSchemas(
        tools: JSONArray,
        profiles: List<SubagentProfile> = SubagentProfileCatalog.listAll(),
        maxParallelAgents: Int = DEFAULT_MAX_PARALLEL_AGENTS,
    ) {
        tools.put(schema(profiles, maxParallelAgents))
        tools.put(profileToolSchema())
    }

    fun schema(
        profiles: List<SubagentProfile> = SubagentProfileCatalog.listAll(),
        maxParallelAgents: Int = DEFAULT_MAX_PARALLEL_AGENTS,
    ): JSONObject {
        val profileLines = profiles.joinToString("\n") { profile ->
            val tag = if (profile.builtin) "" else " [custom]"
            "- ${profile.name}$tag: ${profile.whenToUse} (Tools: ${profile.toolHighlights.joinToString(", ")})"
        }
        val description = buildString {
            append("Launch a subagent in an isolated context to handle an autonomous subtask and return a concise summary. ")
            append("You can create specialized ephemeral subagents without saving them to disk. ")
            append("At most ${maxParallelAgents.coerceIn(1, 8)} child agents run concurrently for one parent run, ")
            append("while the whole Nexo process admits at most ${SubagentConcurrencyGate.DEFAULT_GLOBAL_LIMIT} local child agents at once; ")
            append("issue independent calls together and excess calls queue in order.\n\n")
            append("Writing the prompt:\n")
            append("- A fresh subagent starts with zero conversation history. State the goal clearly and include any known file paths, time ranges, package names, or constraints.\n")
            append("- Include required materials, owned files/output paths, dependencies, acceptance checks, budgets and stop conditions. Assign at most one writer to the same file; request results, evidence, actual validation, blockers and unfinished work in the handoff.\n")
            append("- Prefer resuming an existing subagent (pass its `resume` id) when continuing earlier work so it retains its prior context.\n")
            append("- For ad-hoc specialized roles (e.g. `bill-analyzer`, `log-auditor`, `schedule-checker`), pass the role name in `subagent_type` and optionally specify `role` or `tools` — it runs immediately as an ephemeral subagent.\n")
            append("- The subagent's output is only returned to you; summarize relevant findings for the user in your own reply.\n\n")
            append("Preset agent types (or pass any custom kebab-case `subagent_type` for an ephemeral subagent):\n")
            append(profileLines)
        }
        val properties = JSONObject()
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("minLength", 1)
                    .put("maxLength", 16_000)
                    .put("description", "Complete task instructions and necessary context for the subagent."),
            )
            .put(
                "description",
                JSONObject()
                    .put("type", "string")
                    .put("minLength", 1)
                    .put("maxLength", 120)
                    .put("description", "Short task label (3-5 words) displayed in the timeline UI."),
            )
            .put(
                "subagent_type",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 48)
                    .put(
                        "description",
                        "Preset type from the catalog above, a saved custom profile, or any ad-hoc kebab-case role name to spawn an ephemeral specialist. Defaults to \"explore\". meeting-host remains a non-recursive child here; only the meeting orchestrator dispatches meeting members. Do not set when `resume` is provided.",
                    ),
            )
            .put(
                "role",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 2_000)
                    .put(
                        "description",
                        "Optional system role or persona instructions for an ad-hoc ephemeral subagent (only used for this subagent instance, not saved to disk).",
                    ),
            )
            .put(
                "tools",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string").put("maxLength", 80))
                    .put("maxItems", 48)
                    .put(
                        "description",
                        "Optional tool allowlist for an ad-hoc subagent (e.g. [\"summarize_bills\", \"search_bills\"]). Omit to use the preset's tools or all non-GUI tools.",
                    ),
            )
            .put(
                "resume",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 64)
                    .put(
                        "description",
                        "Optional subagent_id from a previous `subagent` result in this conversation to continue its existing context.",
                    ),
            )
            .put(
                "provider_id",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 128)
                    .put(
                        "description",
                        "Optional provider id for this single subagent invocation. This explicit choice overrides a saved Profile binding and the global Subagent model. If only provider_id is supplied, that provider's selected or first enabled model is used.",
                    ),
            )
            .put(
                "model_id",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 256)
                    .put(
                        "description",
                        "Optional enabled model id or provider model name for this invocation. This explicit choice overrides a saved Profile binding and the global Subagent model.",
                    ),
            )
            .put(
                "reasoning_effort",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(ReasoningEffort.entries.map { it.wireValue }))
                    .put(
                        "description",
                        "Optional reasoning effort for this invocation. It is normalized to the selected model's supported efforts.",
                    ),
            )
        val parameters = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("required", JSONArray(listOf("prompt", "description")))
            .put("additionalProperties", false)
        return AgentToolSchema.function(
            name = TOOL_NAME,
            description = description,
            parameters = parameters,
        )
    }

    fun profileToolSchema(): JSONObject {
        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("list", "get", "save", "delete")))
                    .put("description", "Action to perform: list all subagent profiles, get one profile's details, save (create/update) a custom subagent profile in `agents/<name>.md`, or delete a custom profile."),
            )
            .put(
                "name",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 48)
                    .put("description", "Subagent profile name in kebab-case (e.g. \"bill-analyzer\", \"log-auditor\"). Required for get, save, and delete."),
            )
            .put(
                "description",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 240)
                    .put("description", "Required for save: concise one-line summary of what this custom subagent does."),
            )
            .put(
                "when_to_use",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 500)
                    .put("description", "Optional for save: guidance on when the main agent should delegate to this subagent."),
            )
            .put(
                "tools",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string").put("maxLength", 80))
                    .put("maxItems", 64)
                    .put("description", "Optional for save: list of allowed tool names for this subagent (e.g. [\"summarize_bills\", \"search_bills\", \"search_personal_orders\"]). Omit or pass [\"*\"] to allow all non-GUI tools."),
            )
            .put(
                "disallowed_tools",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string").put("maxLength", 80))
                    .put("maxItems", 64)
                    .put("description", "Optional for save: list of tool names to explicitly disallow."),
            )
            .put(
                "permission_presets",
                JSONObject()
                    .put("type", "array")
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray(SubagentPermissionCatalog.categories.map { it.id })),
                    )
                    .put("maxItems", SubagentPermissionCatalog.categories.size)
                    .put(
                        "description",
                        "Preferred permission categories. Available ids: " +
                            SubagentPermissionCatalog.categories.joinToString { "${it.id}=${it.title}" } +
                            ". Presets are expanded to concrete tools and can be combined with `tools`.",
                    ),
            )
            .put(
                "disallowed_permission_presets",
                JSONObject()
                    .put("type", "array")
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "string")
                            .put("enum", JSONArray(SubagentPermissionCatalog.categories.map { it.id })),
                    )
                    .put("maxItems", SubagentPermissionCatalog.categories.size)
                    .put("description", "Optional permission categories whose concrete tools must be denied."),
            )
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 16_000)
                    .put("description", "Required for save: system instructions / role prompt for the custom subagent."),
            )
        val parameters = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("required", JSONArray(listOf("action")))
            .put("additionalProperties", false)
        return AgentToolSchema.function(
            name = PROFILE_TOOL_NAME,
            description = "Manage persistent reusable Subagent templates (`agents/<name>.md`). Prefer `permission_presets` so users can audit capabilities by category. ONLY call `save` or `delete` when the user explicitly asks to save or create a reusable custom Subagent template for future sessions. For temporary work, call `subagent` with an ad-hoc `subagent_type` and `role` without saving a profile.",
            parameters = parameters,
        )
    }
}
