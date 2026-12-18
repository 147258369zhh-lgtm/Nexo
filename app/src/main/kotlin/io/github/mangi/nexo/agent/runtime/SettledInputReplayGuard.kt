package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.NexoExecutionStore
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** Positive evidence only: original Run, matching round/call, committed success before the question. */
internal object SettledInputReplayGuard {
    private const val MAX_LEDGER_EVENTS = 1000
    private const val MAX_RAW_ARGUMENT_CHARS = 32_000
    private val unsettledStatuses = setOf(
        "pending", "submitted", "dispatched", "queued", "running", "unconfirmed", "not_executed", "already_settled",
    )
    data class Key(val tool: String, val digest: String)

    fun load(context: Context, input: RecoveredRunInputStore.Prepared): Set<Key> {
        if (!input.exact || input.toolName != RunUserInput.TOOL) return emptySet()
        val runId = RunId(input.originalRunId)
        val events = try {
            NexoExecutionStore(context).use { store ->
                val last = store.find(runId)?.lastSequence ?: return emptySet()
                store.timeline(runId, (last - MAX_LEDGER_EVENTS).coerceAtLeast(-1L), MAX_LEDGER_EVENTS)
            }
        } catch (_: Exception) {
            // Missing evidence must not produce a new denial or change the existing uncertainty gate.
            return emptySet()
        }
        val question = events.indexOfFirst {
            it.fact.type == RunEventType.USER_INPUT_REQUIRED && it.fact.key == "input:${input.requestId}:REQUESTED"
        }
        if (question < 0) return emptySet()
        val settled = events.subList(0, question).mapNotNull { commit ->
            val fact = commit.fact
            fact.toolName?.takeIf { fact.type == RunEventType.TOOL_ITEM_COMPLETED && fact.success == true }
                ?.let { fact.key to it }
        }.toMap()
        if (settled.isEmpty()) return emptySet()

        return buildSet {
            val pending = mutableMapOf<String, Key>()
            for (message in input.messages) {
                if (message.role == "tool") {
                    val key = pending.remove(message.toolCallId) ?: continue
                    val result = jsonObject(message.content) ?: continue
                    if (result.opt("ok") == true && !result.optBoolean("outcome_unknown") &&
                        !result.optBoolean("running") && result.optInt("exit_code", 0) == 0 &&
                        result.optString("status").lowercase() !in unsettledStatuses) add(key)
                    continue
                }
                pending.clear()
                if (message.role != "assistant" || message.toolCallsJson.isBlank()) continue
                if (!message.messageId.startsWith("assistant-")) continue
                val id = message.messageId.removePrefix("assistant-")
                val legacyRun = id.substringBeforeLast('-', "").takeIf(String::isNotBlank) ?: continue
                val round = id.substringAfterLast('-').toIntOrNull()?.takeIf { it > 0 } ?: continue
                if (NexoRunMapper.canonicalRunId(legacyRun) != runId) continue
                val calls = runCatching { JSONArray(message.toolCallsJson) }.getOrNull() ?: continue
                for (index in 0 until calls.length()) {
                    val call = calls.optJSONObject(index) ?: continue
                    val callId = (call.opt("id") as? String)?.takeIf(String::isNotBlank) ?: continue
                    val function = call.optJSONObject("function") ?: continue
                    val tool = function.opt("name") as? String ?: continue
                    if (tool == RunUserInput.TOOL || settled["tool:finish:$round:$callId"] != tool) continue
                    val args = when (val raw = function.opt("arguments")) {
                        is JSONObject -> raw
                        is String -> raw.takeIf { it.length <= MAX_RAW_ARGUMENT_CHARS }?.let(::jsonObject)
                        else -> null
                    } ?: continue
                    if (args.opt("redacted") == true) continue
                    val digest = digest(args) ?: continue
                    pending[callId] = Key(tool, digest)
                }
            }
        }
    }

    fun denial(keys: Set<Key>, call: AgentToolProtocol.ToolCall, effect: EffectClass): AgentToolProtocol.ToolResult? {
        if (effect == EffectClass.READ || keys.isEmpty()) return null
        val raw = call.argumentsJson.takeIf { it.length <= MAX_RAW_ARGUMENT_CHARS } ?: return null
        val digest = jsonObject(raw)?.let(::digest) ?: return null
        if (Key(call.name, digest) !in keys) return null
        return AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", "RECOVERY_EFFECT_ALREADY_SETTLED")
            .put("message", "原运行已完成相同参数的操作；本次恢复未重复执行。").toString())
    }

    private fun digest(args: JSONObject): String? = runCatching {
        A2AToolCallIdentity.canonicalArgumentsDigest(args).takeIf(String::isNotEmpty)
    }.getOrNull()

    private fun jsonObject(text: String): JSONObject? = runCatching {
        val token = JSONTokener(text)
        val value = token.nextValue() as? JSONObject
        value?.takeIf { token.nextClean() == '\u0000' }
    }.getOrNull()
}
