package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.capability.NexoToolDiscoveryCatalog
import org.json.JSONArray
import org.json.JSONObject

object FreeHandTools {
    const val COMPACT = "context_compact"
    private val strongIds = Regex(
        """(?:gpt-5(?:[.][0-9]+)?(?:-codex|-pro)?|gpt-6(?:[.][0-9]+)?(?:-astra)?|claude-(?:opus|sonnet)-4(?:[-.][0-9])?|gemini-(?:2[.]5|3(?:[.]1)?)-pro)(?:-preview|-[0-9]{8}|-[0-9]{4}-[0-9]{2}-[0-9]{2})?""",
    )

    // Only known full-size models. A large window alone says nothing about tool proficiency.
    fun strong(config: ModelConfig): Boolean = config.supportsTools && !config.isEmbeddedLocalTextModel() &&
        strongIds.matches(config.model.lowercase().removePrefix("models/"))

    fun cliFirst(config: ModelConfig, optedIn: Boolean, ubuntuReady: Boolean): Boolean =
        optedIn && ubuntuReady && config.terminalTools && strong(config)

    fun schema() = AgentToolSchema.function(
        name = COMPACT,
        description = "仅在完成一个子任务后单独调用，申请折叠旧工具长输出。保留当前批次及原始记录；签名链受保护或无可折叠内容时跳过。无需重复调用。",
        parameters = JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", false),
    )

    fun request(config: ModelConfig): AgentToolProtocol.ToolResult =
        AgentToolProtocol.ToolResult(
            if (strong(config)) """{"ok":true,"status":"requested","action":"context_compact"}"""
            else """{"ok":false,"code":"TOOL_NOT_AVAILABLE"}""",
        )

    fun requested(call: AgentToolProtocol.ToolCall, result: AgentToolProtocol.ToolResult): Boolean {
        if (call.name != COMPACT) return false
        val receipt = try {
            JSONObject(result.content)
        } catch (_: org.json.JSONException) {
            return false
        }
        return receipt.optBoolean("ok") && receipt.optString("status") == "requested" &&
            receipt.optString("action") == COMPACT
    }

    fun canPreferCli(schemas: JSONArray): Boolean {
        val names = (0 until schemas.length()).mapNotNull {
            schemas.optJSONObject(it)?.optJSONObject("function")?.optString("name")
        }.toSet()
        return "terminal" in names && names.containsAll(NexoToolDiscoveryCatalog.NAMES)
    }

    private val essential = setOf("terminal", COMPACT, "request_user_input", "plan_manage", "goal_manage")

    /** Only shrink a discoverable catalogue. Preserve explicitly activated tools across rounds. */
    fun select(schemas: JSONArray, active: Set<String>): JSONArray {
        val selected = JSONArray()
        if (!canPreferCli(schemas)) return schemas
        for (index in 0 until schemas.length()) {
            val schema = schemas.getJSONObject(index)
            val name = schema.getJSONObject("function").getString("name")
            if (name in essential || name in active || name in NexoToolDiscoveryCatalog.NAMES) selected.put(schema)
        }
        return selected
    }
}
