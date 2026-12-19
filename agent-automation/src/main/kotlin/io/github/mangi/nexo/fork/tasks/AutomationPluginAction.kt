package io.github.mangi.nexo.fork.tasks

import org.json.JSONObject
import org.json.JSONTokener

object AutomationPluginAction {
    /** An absent action allows regular execution. Invalid configuration must not fall back to a model. */
    fun parse(policy: String): WorkflowStep? {
        val tokens = JSONTokener(policy)
        val raw = try {
            val value = tokens.nextValue() as? JSONObject ?: throw IllegalArgumentException("Invalid task policy")
            require('\u0000' !in policy && tokens.nextClean() == '\u0000')
            value
        } catch (invalid: org.json.JSONException) {
            throw IllegalArgumentException("Invalid task policy", invalid)
        }
        if (!raw.has("pluginAction")) return null
        val action = requireNotNull(raw.optJSONObject("pluginAction"))
        fun field(name: String): String =
            if (!action.has(name)) "" else requireNotNull(action.opt(name) as? String).trim()
        val pluginId = field("pluginId")
        val handler = field("handler").ifBlank { field("tool") }
        require(pluginId.isNotBlank() && handler.isNotBlank())
        val args = if (action.has("args")) requireNotNull(action.optJSONObject("args")) else JSONObject()
        return WorkflowStep(
            id = "plugin_action", kind = WorkflowStepKind.PLUGIN2, title = "插件动作：$pluginId.$handler",
            pluginId = pluginId, cliAction = handler, actionArgsJson = args.toString(),
        )
    }
}
