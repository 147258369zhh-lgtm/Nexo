package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.SubjectMemory
import org.json.JSONArray
import org.json.JSONObject

enum class MemoryWriteOrigin(val confidence: Double) { USER(1.0), INFERRED(.65), VERIFIED(.9) }

data class MemoryToolWrite(
    val scope: AgentMemoryScope,
    val layer: String,
    val topic: String,
    val content: String,
    val evidence: String,
    val source: String,
    val origin: MemoryWriteOrigin,
    val expiresAt: Long?,
    val expectedVersion: String?,
    val preserveExistingRetention: Boolean,
)

/** The repository retains Room, backup locking and persistence. */
class StructuredMemoryTools<E : MemoryRetrievalEntry>(
    private val settings: () -> MemoryAutomationSettings,
    private val entries: suspend (AgentMemoryScope, String) -> List<E>,
    private val describe: (E) -> JSONObject,
    private val persist: suspend (MemoryToolWrite) -> E?,
) {
    suspend fun read(scope: AgentMemoryScope, args: JSONObject): JSONObject {
        val query = args.optString("query").trim().take(500)
        val rows = entries(scope, query).filter { it.scope == scope.key && it.status == "active" }
        val offset = (args.optInt("start_line", 1).coerceAtLeast(1) - 1).coerceAtMost(rows.size)
        val budget = args.optInt("max_chars", 8_000).coerceIn(1_300, 16_000)
        val selected = JSONArray()
        var chars = 0
        for (i in offset until minOf(rows.size, offset + 30)) {
            val entry = rows[i]
            val item = describe(entry)
            val size = item.toString().length
            if (chars + size > budget && selected.length() > 0) break
            selected.put(item)
            chars += size
        }
        return JSONObject().put("ok", true).put("scope", scope.key).put("entries", selected)
            .put("has_more", offset + selected.length() < rows.size).put("next_start_line", offset + selected.length() + 1)
    }

    suspend fun write(scope: AgentMemoryScope, args: JSONObject, source: String, humanTurn: String): JSONObject {
        if (args.optString("mode", "append") != "append") return failure("MEMORY_ENTRY_ONLY", "只支持按条写入，不支持修改整个文档")
        val settings = settings()
        val quote = args.optString("evidence").trim()
        val requested = args.optString("kind") == "requested"
        if (quote.isEmpty() || !matchesHumanEvidence(quote, humanTurn) || !MemoryAutomationPolicy.allowed(humanTurn) ||
            MemoryAutomationPolicy.sensitive(humanTurn) || MemoryAutomationPolicy.attemptsContextOverride(humanTurn)) {
            return failure("MEMORY_EVIDENCE_INVALID", "只接受当前用户原话作为依据")
        }
        if (requested && !memoryRequest.containsMatchIn(quote)) {
            return failure("MEMORY_EVIDENCE_INVALID", "明确记忆请求需要引用用户提出记忆或更新的原话")
        }
        if (!requested && !settings.extractMemory) return failure("AUTO_MEMORY_DISABLED", "主动记忆已关闭")
        val origin = when {
            requested || args.optString("kind") == "stated" -> MemoryWriteOrigin.USER
            else -> MemoryWriteOrigin.INFERRED
        }
        val topic = args.optString("topic").trim()
        val content = args.optString("content").trim()
        if (topic.length !in 1..100 || content.length !in 1..1200 || humanTurn.isBlank()) {
            return failure("MEMORY_ENTRY_INVALID", "需要当前用户消息、主题和完整事实")
        }
        if (!groundedContent(humanTurn, content) || (!MemoryJobQueue.isTrustedUserStatement(humanTurn) && !SubjectMemory.isCommand(humanTurn))) {
            return failure("MEMORY_EVIDENCE_INVALID", "记忆内容必须来自当前用户原话，引用或外部材料需要明确记忆请求")
        }
        val requestedLayer = args.optString("layer").trim()
        val layer = when (scope.type) {
            AgentMemoryScopeType.GLOBAL -> when (requestedLayer) {
                "core" -> "core"
                "", "long_term" -> "long_term"
                else -> null
            }
            AgentMemoryScopeType.PROJECT -> if (requestedLayer in setOf("", "project", "long_term", "core")) "project" else null
            else -> when (requestedLayer) {
                "", "working" -> "working"
                "task", "long_term", "core" -> requestedLayer
                else -> null
            }
        } ?: return failure("MEMORY_LAYER_INVALID", "记忆层与所选范围不匹配；经验来自已验证结果")
        val request = MemoryToolWrite(
            scope, layer, topic, content, quote, source, origin,
            if (scope.type in setOf(AgentMemoryScopeType.GLOBAL, AgentMemoryScopeType.PROJECT)) null
            else MemoryAutomationPolicy.layerExpiry(layer, scope, settings.retentionDays, System.currentTimeMillis()),
            args.optString("replaces_id").trim().takeIf(String::isNotEmpty),
            preserveExistingRetention = origin == MemoryWriteOrigin.USER && requestedLayer.isEmpty(),
        )
        val result = persist(request)?.takeIf { it.scope == scope.key && it.status == "active" }
            ?: return failure("MEMORY_NOT_SAVED", "未写入：依据不足、版本已变、或内容不符合写入规则")
        return JSONObject().put("ok", true).put("id", result.id).put("scope", result.scope)
            .put("layer", describe(result).getString("layer")).put("status", result.status).put("active", true)
            .put("message", "已写入并生效")
    }

    private val memoryRequest = Regex("记住|记下来|记一下|帮我记|记到|保存|留着|更正|改成|更新|以后|今后|下次|remember|save|record|correct|from now on|next time|update", RegexOption.IGNORE_CASE)

    // Allow only a change of grammatical person and polite particles in response preferences.
    private fun groundedContent(turn: String, content: String): Boolean {
        if (turn.contains(content)) return true
        fun preference(text: String) = text.trim().trimEnd('。', '！', '吧', '.')
            .removePrefix("用户希望").removePrefix("我希望").removePrefix("以后")
            .replace(Regex("^(答复|回复|回答)请"), "$1")
            .replace("优先给出", "优先给")
        val expected = preference(turn)
        return listOf("答复", "回复", "回答").any { expected.startsWith(it) } && expected == preference(content)
    }

    private fun matchesHumanEvidence(quote: String, humanTurn: String): Boolean {
        if (humanTurn.contains(quote)) return true
        val normQuote = normalizeEvidence(quote)
        if (normQuote.length < 2) return false
        return normalizeEvidence(humanTurn).contains(normQuote)
    }

    private fun normalizeEvidence(text: String): String = buildString(text.length) {
        for (ch in text) {
            if (ch.isLetterOrDigit() || Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN) {
                append(ch.lowercaseChar())
            }
        }
    }

    private fun failure(code: String, message: String) = JSONObject().put("ok", false).put("code", code).put("message", message)
}
