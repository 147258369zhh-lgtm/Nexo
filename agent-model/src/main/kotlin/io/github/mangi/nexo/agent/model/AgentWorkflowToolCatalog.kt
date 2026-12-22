package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

object AgentWorkflowToolCatalog {
    const val GOAL = "goal_manage"
    const val PLAN = "plan_manage"
    val names = setOf(GOAL, PLAN)

    fun appendTo(tools: JSONArray) {
        tools.put(goalSchema())
        tools.put(planSchema())
        tools.put(inputSchema())
    }

    fun schemas(): JSONArray = JSONArray().also(::appendTo)

    private fun inputSchema(): JSONObject {
        val optionProperties = JSONObject()
            .put("id", string("Stable option ID", maxLength = 100))
            .put("label", string("Display label", maxLength = 200))
            .put("description", string("Optional option description", required = false, maxLength = 1000))
        val optionSchema = JSONObject().put("type", "object")
            .put("properties", optionProperties)
            .put("required", JSONArray(listOf("id", "label")))
            .put("additionalProperties", false)
        val questionProperties = JSONObject()
            .put("id", string("Stable question ID", maxLength = 100))
            .put("question", string("Question title", maxLength = 2000))
            .put("kind", enum("Selection type", listOf("single", "multiple", "text")))
            .put("required", boolean("An answer is required", required = false))
            .put("allow_other", boolean("Allow a separate written supplement", required = false))
            .put("min_selections", integer("Minimum choices when selecting", 0, 12, required = false))
            .put("max_selections", integer("Maximum choices", 1, 12, required = false))
            .put("max_length", integer("Maximum text length", 1, 4000, required = false))
            .put("options", JSONObject().put("type", "array").put("maxItems", 12).put("items", optionSchema))
        val questionSchema = JSONObject().put("type", "object")
            .put("properties", questionProperties)
            .put("required", JSONArray(listOf("id", "question", "kind")))
            .put("additionalProperties", false)
        return function(
            "request_user_input",
            "Ask the user for a missing decision or information and wait for their answer, then continue the same task. Use concise questions and 2-3 options when useful. Do not request passwords or credentials. Cancellation and timeout return an explicit failure; do not assume an answer or approval.",
            JSONObject().put("question", string("Question for the user (optional when structured questions array is provided)", required = false, maxLength = 2_000))
                .put("options", JSONObject().put("type", "array").put("maxItems", 8).put("uniqueItems", true)
                    .put("items", string("One suggested answer", maxLength = 200)))
                .put("allow_free_text", boolean("Allow a written answer", required = false).put("default", true))
                .put("questions", JSONObject().put("type", "array").put("maxItems", 6).put("items", questionSchema)),
            required = emptyArray(),
        )
    }

    private fun goalSchema(): JSONObject = function(
        GOAL,
        "Manage a persistent long-horizon goal. In Goal mode the goal awaits user confirmation before execution. Use action='update' to refine objective/criteria, action='finish' when all criteria are verified, action='pause' with reason if genuinely blocked on external/user requirements, or action='increase_budget' to request higher limits.",
        JSONObject()
            .put("action", enum("Action", listOf("status", "create", "update", "finish", "pause", "increase_budget", "revision", "revise", "transition")))
            .put("revision_ref", string("Immutable revision reference returned by a prior write", required = false))
            .put("goal_id", string("Existing goal id (optional; defaults to active conversation goal)", required = false))
            .put("expected_revision", integer("Optional revision hint", 0, Int.MAX_VALUE, required = false))
            .put("objective", string("Concrete goal objective", required = false, maxLength = 8_000))
            .put("constraints", stringArray("Constraints that must remain true", required = false))
            .put("completion_criteria", stringArray("Evidence-based completion criteria", required = false))
            .put("summary", string("Final outcome summary for finish, or current progress summary for pause", required = false, maxLength = 4_000))
            .put("reason", string("Explicit blocker or reason when pausing", required = false, maxLength = 2_000))
            .put("verified_criteria", stringArray("Criteria verified before finishing", required = false))
            .put("criteria_evidence", typedArray(
                "One entry per completion criterion in order, each with actual tool receipt references",
                JSONObject().put("type", "object")
                    .put("properties", JSONObject()
                        .put("criterion", string("Exact completion criterion"))
                        .put("evidence", stringArray("Tool receipt labels or references")))
                    .put("required", JSONArray(listOf("criterion", "evidence")))
                    .put("additionalProperties", false), required = false,
            ))
            .put("missing_items", stringArray("Remaining noncritical or blocked items if any", required = false))
            .put("completion", JSONObject()
                .put("type", "object")
                .put("description", "Optional completion metadata.")
                .put("properties", JSONObject()
                    .put("core_criteria_verified", boolean("All core completion criteria were verified"))
                    .put("missing_noncritical_items", stringArray("Noncritical items not delivered", required = false))
                    .put("impact", string("Impact of the omissions", required = false, maxLength = 4_000))
                    .put("evidence", stringArray("Optional execution references.", required = false)))
                .put("required", JSONArray(listOf("core_criteria_verified")))
                .put("additionalProperties", false))
            .put("transition", enum(
                "Legacy goal state transition",
                listOf("start_planning", "start_running", "start_verification", "pause", "pause_for_budget", "wait_for_user", "resume", "complete", "fail", "cancel"),
                required = false,
            ))
            .put("confirmed", boolean("Legacy hint; never grants approval", required = false))
            .put("soft_rounds", integer("Soft round budget", 1, 10_000, required = false))
            .put("hard_rounds", integer("Hard round budget", 1, 10_000, required = false))
            .put("soft_tool_calls", integer("Soft tool-call budget", 1, 100_000, required = false))
            .put("hard_tool_calls", integer("Hard tool-call budget", 1, 100_000, required = false))
            .put("soft_duration_ms", integer("Soft duration in milliseconds", 1, Int.MAX_VALUE, required = false))
            .put("hard_duration_ms", integer("Hard duration in milliseconds", 1, Int.MAX_VALUE, required = false))
            .put("cost_limit_micros", integer("Cumulative reported cost ceiling in millionths of the selected currency", 1, Int.MAX_VALUE, required = false))
            .put("cost_currency", string("ISO currency matching configured model prices, default USD", required = false, maxLength = 3)),
        required = arrayOf("action"),
    )

    private fun planSchema(): JSONObject = function(
        PLAN,
        "Show and update task steps in the UI progress card. Use action='set' with a clean steps list (no expected_revision or receipt IDs needed) on multi-step tasks, and action='update_step' to update one step's status (pending|running|done|blocked) and detail. In Chat mode this displays live progress without pausing; in Plan review mode steps are saved for user approval before execution.",
        JSONObject()
            .put("action", enum("Action", listOf("status", "set", "propose", "update_step", "replace", "progress", "adopt", "revision")))
            .put("revision_ref", string("Immutable revision reference returned by a prior write", required = false))
            .put("goal_id", string("Goal linked to this plan (optional)", required = false))
            .put("plan_id", string("Existing plan id (optional)", required = false))
            .put("expected_revision", integer("Optional revision hint", 0, Int.MAX_VALUE, required = false))
            .put("title", string("Plan title for review", required = false, maxLength = 200))
            .put("summary", string("Plan objective summary for review", required = false, maxLength = 4000))
            .put("review_only", boolean("Save for review without executing changes", required = false))
            .put("step_id", string("Step ID for update_step/progress", required = false))
            .put("status", enum("Step status", listOf("pending", "running", "done", "blocked"), required = false))
            .put("detail", string("Short actual outcome, progress note or blocker", required = false, maxLength = 1000))
            .put("evidence_call_id", string("Optional tool call reference", required = false))
            .put("verified_not_applied", boolean("Set true when recovery verification confirmed the interrupted write did not happen", required = false))
            .put("steps", typedArray(
                "Ordered task steps",
                JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject()
                        .put("id", string("Short step id (optional; auto-assigned s1, s2... if omitted)", required = false))
                        .put("title", string("Short imperative step title"))
                        .put("status", enum("Optional step status", listOf("pending", "running", "done", "blocked"), required = false))
                        .put("description", string("What this step will do", required = false))
                        .put("detail", string("Progress note, actual result or blocker", required = false, maxLength = 1000))
                        .put("depends_on", stringArray("Prerequisite step ids", required = false))
                        .put("required_capabilities", stringArray("Required capabilities", required = false))
                        .put("effect", enum("Effect class (defaults to READ)", EffectNames, required = false))
                        .put("estimated_cost", string("Estimated cost", required = false))
                        .put("verification", string("How completion will be verified", required = false))
                        .put("reversible", boolean("Whether the step is reversible", required = false)))
                    .put("required", JSONArray(listOf("title")))
                    .put("additionalProperties", false),
                required = false,
            )),
        required = arrayOf("action"),
    )

    private fun function(
        name: String,
        description: String,
        properties: JSONObject,
        required: Array<String>,
    ) = JSONObject()
        .put("type", "function")
        .put("function", JSONObject()
            .put("name", name)
            .put("description", description)
            .put("parameters", JSONObject()
                .put("type", "object")
                .put("properties", properties)
                .put("required", JSONArray(required.toList()))
                .put("additionalProperties", false)))

    private fun string(description: String, required: Boolean = true, maxLength: Int = 8_000) = JSONObject()
        .put("type", "string")
        .put("description", description)
        .apply { if (required) put("minLength", 1) }
        .put("maxLength", maxLength)

    private fun boolean(description: String, required: Boolean = true) = JSONObject()
        .put("type", "boolean")
        .put("description", description)
        .apply { if (!required) put("default", false) }

    private fun integer(description: String, minimum: Int, maximum: Int, required: Boolean = true) = JSONObject()
        .put("type", "integer")
        .put("description", description)
        .put("minimum", minimum)
        .put("maximum", maximum)

    private fun enum(description: String, values: List<String>, required: Boolean = true) = JSONObject()
        .put("type", "string")
        .put("description", description)
        .put("enum", JSONArray(values))
        .apply { if (!required) put("default", values.first()) }

    private fun stringArray(description: String, required: Boolean = true) = JSONObject()
        .put("type", "array")
        .put("description", description)
        .put("items", JSONObject().put("type", "string").put("minLength", 1))
        .put("maxItems", 200)
        .apply { if (!required) put("default", JSONArray()) }

    private fun typedArray(description: String, item: JSONObject, required: Boolean = true) = JSONObject()
        .put("type", "array")
        .put("description", description)
        .put("items", item)
        .put("maxItems", 100)

    private val EffectNames = listOf(
        "READ", "REVERSIBLE_WRITE", "IDEMPOTENT_WRITE", "NON_IDEMPOTENT_WRITE",
        "DESTRUCTIVE", "EXTERNAL_SIDE_EFFECT", "GUI_ACTION", "HIGH_RISK",
    )
}
