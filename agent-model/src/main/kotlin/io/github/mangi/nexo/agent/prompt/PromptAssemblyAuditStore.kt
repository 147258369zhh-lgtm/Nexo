package io.github.mangi.nexo.agent.prompt

import android.content.SharedPreferences
import io.github.mangi.nexo.agent.model.ProviderRequest
import org.json.JSONArray
import org.json.JSONObject

/** Actual provider-bound requests, not a second resolver or a list of selected templates. */
class PromptAssemblyAuditStore(
    private val preferences: () -> SharedPreferences?,
    private val project: (ProviderRequest) -> Pair<String, JSONObject>,
) {
    private val key = "nexo_prompt_assembly_audit_v1"
    private val lock = Any()

    fun recent(): List<JSONObject> = synchronized(lock) {
        runCatching {
            val rows = JSONArray(preferences()?.getString(key, "[]") ?: "[]")
            (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
        }.getOrDefault(emptyList())
    }

    fun record(operationId: String, scope: PromptRunScope, request: ProviderRequest, resolved: ResolvedPromptInjection) = synchronized(lock) {
        val messages = (0 until request.messages.length()).mapNotNull { request.messages.optJSONObject(it) }
        val allText = messages.map { msg ->
            val raw = msg.opt("content")
            when (raw) {
                is String -> raw
                is JSONArray -> (0 until raw.length()).joinToString("\n") { idx ->
                    raw.optJSONObject(idx)?.optString("text").orEmpty()
                }
                else -> raw?.toString().orEmpty()
            }
        }
        val fragments = resolved.fragments.map { fragment ->
            val index = allText.indexOfFirst { fragment.content.isNotBlank() && it.contains(fragment.content) }
            val status = if (fragment.status == "已注入" && index < 0) "请求投影或压缩后省略/缩短" else fragment.status
            fragment.copy(status = status).toJson().apply {
                remove("content")
                put("content_chars", fragment.sourceCharacters)
                put("content_sha256", java.security.MessageDigest.getInstance("SHA-256")
                    .digest(fragment.content.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) })
                put("message_index", if (index >= 0) index else JSONObject.NULL)
            }
        }
        val sources = JSONArray()
        if (request.config.systemPrompt.isNotBlank()) {
            val index = allText.indexOfFirst { it.contains(request.config.systemPrompt) }
            sources.put(JSONObject().put("source", "模型提供商指令").put("position", "系统前缀")
                .put("status", if (index >= 0) "已提供" else "由角色替代或紧凑投影省略/缩短")
                .put("message_index", if (index >= 0) index else JSONObject.NULL))
        }
        if (scope.characterId.isNotBlank()) sources.put(JSONObject().put("source", "角色卡、世界书与剧情记忆")
            .put("position", "角色人格与深度/后置投影").put("status", "按本轮角色上下文与世界书触发条件投影"))
        if (scope.subagentName.isNotBlank() || scope.meetingParticipant.isNotBlank()) sources.put(JSONObject()
            .put("source", "Agent 职责：" + scope.subagentName.ifBlank { scope.meetingParticipant })
            .put("position", "运行阶段职责").put("status", "与阶段约束共同装配"))
        sources.put(JSONObject().put("source", "运行时合同、工作模式、技能及背景资料")
            .put("position", "系统消息").put("status", "按实际发送清单核算"))
        val toolNames = (0 until request.effectiveTools.length()).mapNotNull { index ->
            request.effectiveTools.optJSONObject(index)?.optJSONObject("function")?.optString("name")?.takeIf(String::isNotBlank)
        }
        val row = JSONObject().put("operation_id", operationId).put("time", System.currentTimeMillis())
            .put("scope", scope.toJson().apply { remove("explicit_file_paths") }).put("stage", scope.effectiveStage.title)
            .put("template_ids", JSONArray(resolved.templateIds))
            .put("manifest", request.assembly?.json())
            .put("model", request.config.providerName + " / " + request.config.model)
            .put("purpose", request.purpose.name).put("fragments", JSONArray(fragments)).put("sources", sources)
            .put("tools", JSONArray(toolNames)).put("hosted_web_search", request.effectiveConfig.hostedWebSearchEnabled)
            .put("system_message_count", messages.count { it.optString("role") == "system" })
        runCatching { wireSummary(request) }.onSuccess { row.put("wire", it) }
        // One latest request per operation; keep a small private diagnostic history.
        val rows = listOf(row) + recent().filter { it.optString("operation_id") != operationId }.take(7)
        preferences()?.edit()?.putString(key, JSONArray(rows).toString())?.apply()
        Unit
    }

    /** Project only local data through the provider serializer. Never retain the resulting body. */
    fun wireSummary(request: ProviderRequest): JSONObject {
        val (protocol, payload) = project(request)
        val list = payload.optJSONArray("messages") ?: payload.optJSONArray("contents")
            ?: payload.optJSONArray("input") ?: JSONArray()
        val roles = JSONArray()
        if (listOf("system", "systemInstruction", "system_instruction", "instructions").any {
            payload.has(it) && !payload.isNull(it) && payload.optString(it).isNotBlank()
        }) roles.put("system")
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i)
            val role = item?.optString("role").orEmpty().ifBlank { item?.optString("type").orEmpty() }
            roles.put(role.takeIf { it in setOf("system", "developer", "user", "model", "assistant", "tool",
                "function_call", "function_call_output", "function_result", "reasoning") } ?: "input")
        }
        return JSONObject().put("protocol", protocol).put("roles", roles)
            .apply { if (request.effectiveConfig.isEmbeddedLocalTextModel()) put("tools", payload.optJSONArray("tools")) }
    }
}
