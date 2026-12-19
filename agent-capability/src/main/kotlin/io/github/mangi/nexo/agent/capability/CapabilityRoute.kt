package io.github.mangi.nexo.agent.capability

import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import org.json.JSONObject

/** Keep an explicit registration and its transport destination together across dispatch. */
object CapabilityRoute {
    fun resolve(entries: List<UnifiedCapabilityRegistration>, id: String): UnifiedCapabilityRegistration? {
        val exact = entries.filter { it.registrationId == id }
        if (exact.isNotEmpty()) return exact.singleOrNull()
        val named = entries.filter { it.registrationId.equals(id, ignoreCase = true) }
        if (named.isNotEmpty()) return named.singleOrNull()
        return entries.singleOrNull { id in it.toolIds }
    }

    fun arguments(target: UnifiedCapabilityRegistration, action: String, args: JSONObject): JSONObject? {
        val result = JSONObject(args.toString())
        fun bind(key: String, value: String, vararg aliases: String, prefix: String = ""): Boolean {
            if (value.isBlank()) return false
            for (name in listOf(key) + aliases) {
                if (!result.has(name)) continue
                val supplied = result.opt(name) as? String ?: return false
                if (supplied.trim().removePrefix(prefix) != value) return false
            }
            result.put(key, value)
            return true
        }
        val valid = when (target.kind) {
            CapabilityBusKind.GENERIC_CONNECTOR ->
                bind("connection_id", target.metadata["connector_id"] ?: target.registrationId.removePrefix("connector:"))
            CapabilityBusKind.MAIL ->
                bind("account_id", target.metadata["preset_id"] ?: target.registrationId.removePrefix("mail:"), "account")
            CapabilityBusKind.CLOUD_DRIVE ->
                bind("provider", target.metadata["provider"] ?: target.registrationId.removePrefix("cloud_drive:"))
            CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO ->
                !action.equals("call", true) ||
                    bind("server_id", target.serverId(), "server", "id", prefix = "mcp:")
            else -> true
        }
        return result.takeIf { valid }
    }

    private fun UnifiedCapabilityRegistration.serverId() = metadata["server_id"] ?: registrationId.removePrefix("mcp:")

    fun tools(target: UnifiedCapabilityRegistration, bindings: List<RunHostBinding>) = when (target.kind) {
        CapabilityBusKind.MCP_HTTP, CapabilityBusKind.MCP_STDIO -> {
            val id = RunHostIdentity.of("mcp", target.serverId())
            bindings.singleOrNull { it.id == id }?.tools.orEmpty()
        }
        CapabilityBusKind.OPENAPI -> {
            val connector = target.metadata["connector_id"] ?: target.registrationId.removePrefix("openapi:")
            val id = RunHostIdentity.of("api", connector)
            bindings.singleOrNull { it.id == id }?.tools.orEmpty()
        }
        else -> bindings.flatMap { it.tools }
    }

    fun mcpTool(target: UnifiedCapabilityRegistration, bindings: List<RunHostBinding>, name: String): String? {
        val ref = "mcp://" + target.serverId() + "/" + name
        return tools(target, bindings).singleOrNull { it.id == name || it.inputSchemaRef == ref }?.id
    }
}
