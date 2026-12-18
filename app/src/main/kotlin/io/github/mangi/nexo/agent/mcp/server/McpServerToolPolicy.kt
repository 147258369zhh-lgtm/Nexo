package io.github.mangi.nexo.agent.mcp.server

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

internal data class McpServerSettings(
    val device: Boolean = false,
    val notes: Boolean = false,
    val tlsAlias: String? = null,
)

internal enum class LocalMcpTool(
    val id: String,
    val title: String,
    val arguments: Map<String, Int> = emptyMap(),
) {
    TIME("current_time", "查询当前时间，可指定 IANA 时区", mapOf("timezone" to 80)),
    TEXT("text_stats", "统计传入文本的字符、行与字节数", mapOf("text" to 8192)),
    DATE("date_difference", "计算两个日期相隔的天数，日期格式为 YYYY-MM-DD", mapOf("start" to 10, "end" to 10)),
    DEVICE("device_status", "读取 Android 版本、剩余电量和充电状态"),
    NOTE("note_create", "经本机逐次确认后新建一条笔记，不读取或修改已有笔记", mapOf("title" to 120, "text" to 4000));

    fun schema(): JSONObject {
        val properties = JSONObject()
        arguments.forEach { (name, max) ->
            properties.put(name, JSONObject().put("type", "string").put("maxLength", max))
        }
        val required = if (this == TIME) emptyList() else arguments.keys.toList()
        return JSONObject().put("name", id).put("description", title)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(required)).put("additionalProperties", false))
            .put("annotations", JSONObject().put("readOnlyHint", this != NOTE)
                .put("destructiveHint", false).put("openWorldHint", false).put("idempotentHint", this != NOTE))
    }

    fun validate(values: JSONObject) {
        require(values.keys().asSequence().all { it in arguments })
        arguments.forEach { (key, max) ->
            if (this == TIME && !values.has(key)) return@forEach
            val value = values.opt(key)
            require(value is String && value.length <= max && (this == TEXT || value.isNotBlank()))
            if (this == NOTE) require(value.none { it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' || it == '\u0000' })
        }
    }
}

/** A fixed set of local operations. No generic tool name or host arguments are forwarded. */
internal object McpServerToolPolicy {
    fun decision(settings: McpServerSettings, tool: LocalMcpTool): PolicyDecision {
        val enabled = when (tool) {
            LocalMcpTool.DEVICE -> settings.device
            LocalMcpTool.NOTE -> settings.notes
            else -> true
        }
        if (!enabled) return PolicyDecision.Deny("MCP_TOOL_DISABLED", "未开放该工具")
        val effect = if (tool == LocalMcpTool.NOTE) EffectClass.REVERSIBLE_WRITE else EffectClass.READ
        return PolicyEngine.evaluate(PolicyRequest(
            origin = PolicyOrigin.MCP_REMOTE, actionName = tool.id, risk = PolicyRisk.fromEffectClass(effect),
            effectClass = effect, summary = tool.title, learnableScope = false,
        ), AgentPermissionMode.MANUAL_APPROVAL)
    }
}

internal class McpServerDispatcher(
    private val settings: () -> McpServerSettings,
    private val deviceStatus: () -> JSONObject,
    private val confirmNote: suspend (String, String) -> Boolean,
    private val saveNote: suspend (String, String) -> Unit,
    private val audit: (String, String) -> Unit,
    private val now: () -> Instant = Instant::now,
) {
    suspend fun respond(
        request: JSONObject,
        protocol: String?,
        authorized: () -> Boolean,
    ): JSONObject? {
        val id = request.opt("id")
        fun error(code: Int, message: String) = rpcError(id, code, message)
        if (request.optString("jsonrpc") != "2.0" || request.opt("method") !is String ||
            (id != null && id !is String && id !is Number)) return rpcError(null, -32600, "Invalid request")
        val method = request.getString("method")
        if (id == null) return null // No side effects from JSON-RPC notifications.
        val params = request.optJSONObject("params") ?: if (request.has("params")) {
            return error(-32602, "Invalid params")
        } else JSONObject()
        val meta = params.optJSONObject("_meta")?.optString("io.modelcontextprotocol/protocolVersion")?.takeIf { it.isNotBlank() }
        if (meta != null && protocol != null && meta != protocol) return error(-32602, "Protocol mismatch")
        val version = protocol ?: meta ?: params.optString("protocolVersion", LEGACY)
        if (version !in VERSIONS && method != "initialize") return error(-32602, "Unsupported protocol version")
        if (!authorized()) return error(-32001, "Access revoked")
        val result = when (method) {
            "initialize", "server/discover" -> JSONObject()
                .put("protocolVersion", if (version in VERSIONS) version else LEGACY)
                .put("supportedProtocolVersions", JSONArray(VERSIONS))
                .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                .put("serverInfo", JSONObject().put("name", "Nexo").put("version", io.github.mangi.nexo.BuildConfig.VERSION_NAME))
            "ping" -> JSONObject()
            "tools/list" -> JSONObject().put("tools", JSONArray(LocalMcpTool.entries.filter {
                McpServerToolPolicy.decision(settings(), it) !is PolicyDecision.Deny
            }.map { it.schema() })).apply { if (version == MODERN) put("ttlMs", 0) }
            "tools/call" -> {
                val tool = LocalMcpTool.entries.firstOrNull { it.id == params.opt("name") }
                if (tool == null) {
                    audit("unknown", "拒绝")
                    return error(-32602, "Unknown tool")
                }
                val args = params.optJSONObject("arguments") ?: if (params.has("arguments")) {
                    return error(-32602, "Invalid arguments")
                } else JSONObject()
                val response = try {
                    tool.validate(args)
                    invoke(tool, args, authorized)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: IllegalArgumentException) {
                    audit(tool.id, "参数无效")
                    return error(-32602, "Invalid arguments")
                } catch (_: java.time.DateTimeException) {
                    audit(tool.id, "参数无效")
                    return error(-32602, "Invalid date or timezone")
                } catch (_: Exception) {
                    audit(tool.id, "执行失败")
                    return error(-32603, "Tool unavailable")
                }
                audit(tool.id, if (response == null) "拒绝或超时" else "成功")
                JSONObject().put("isError", response == null).put("content", JSONArray().put(
                    JSONObject().put("type", "text").put("text", response?.toString() ?: "本机未授权或确认已超时"),
                ))
            }
            else -> return error(-32601, "Method not found")
        }
        if (version == MODERN) result.put("resultType", "complete")
        return JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
    }

    private suspend fun invoke(tool: LocalMcpTool, args: JSONObject, authorized: () -> Boolean): JSONObject? {
        val decision = McpServerToolPolicy.decision(settings(), tool)
        if (decision is PolicyDecision.Deny) return null
        if (decision is PolicyDecision.AskUser && (tool != LocalMcpTool.NOTE ||
            !confirmNote(args.getString("title"), args.getString("text")))) return null
        if (!authorized() || decision != McpServerToolPolicy.decision(settings(), tool)) return null
        return when (tool) {
            LocalMcpTool.TIME -> {
                val zone = ZoneId.of(args.optString("timezone", ZoneId.systemDefault().id))
                JSONObject().put("time", now().atZone(zone).toOffsetDateTime().toString()).put("timezone", zone.id)
            }
            LocalMcpTool.TEXT -> args.getString("text").let { text ->
                JSONObject().put("characters", text.codePointCount(0, text.length))
                    .put("lines", if (text.isEmpty()) 0 else text.lineSequence().count())
                    .put("bytes", text.toByteArray().size)
            }
            LocalMcpTool.DATE -> JSONObject().put("days", java.time.temporal.ChronoUnit.DAYS.between(
                java.time.LocalDate.parse(args.getString("start")), java.time.LocalDate.parse(args.getString("end")),
            ))
            LocalMcpTool.DEVICE -> deviceStatus()
            LocalMcpTool.NOTE -> {
                if (decision !is PolicyDecision.AskUser) return null
                saveNote(args.getString("title"), args.getString("text"))
                JSONObject().put("created", true)
            }
        }
    }

    companion object {
        const val MODERN = "2026-07-28"
        const val LEGACY = "2025-11-25"
        private val VERSIONS = listOf(MODERN, LEGACY)
        fun rpcError(id: Any?, code: Int, message: String) = JSONObject()
            .put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", code).put("message", message))
    }
}
