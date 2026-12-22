package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.fork.learning.LearningKind
import io.github.mangi.nexo.fork.learning.LearningProposalInput
import io.github.mangi.nexo.fork.learning.LearningScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import io.github.zhh_lgtm.nexo.memory.MemoryGraphTriple
import org.json.JSONArray
import org.json.JSONObject

data class ExtractedMemory(val target: String, val scope: String, val layer: String,
    val kind: String, val topic: String, val content: String, val evidence: String,
    val correction: Boolean = false)

enum class MemoryExtractionAction { ADD, UPDATE, INVALIDATE, NOOP }

data class MemoryExtractionDecision(
    val action: MemoryExtractionAction,
    val targetId: String? = null,
    val item: ExtractedMemory,
    val tier: String = "",
    val domain: String = "",
    val importance: Double = 0.65,
    val relations: List<MemoryGraphTriple> = emptyList(),
)

object MemoryAutomaticExtractor {
    fun isExperience(kind: LearningKind): Boolean =
        kind == LearningKind.PROCEDURE || kind == LearningKind.FAILURE_FIX

    fun learningProposal(item: ExtractedMemory, scope: String, source: String): LearningProposalInput? {
        if (!LearningScope.valid(scope)) return null
        val kind = LearningKind.fromWire(item.kind)
            ?.takeIf(::isExperience) ?: return null
        return LearningProposalInput(kind, item.topic, item.content, item.evidence, source, scope)
    }

    fun resolveScope(value: String, keys: List<String>): String? {
        val resolved = when (value) {
            "global" -> "global"
            "project" -> keys.firstOrNull { it.startsWith("project:") }
            "current" -> keys.lastOrNull { key ->
                key.startsWith("conversation:") || key.startsWith("meeting:") || key.startsWith("task:")
            }
            else -> value
        }
        return resolved?.takeIf { it in keys }
    }

    private val broadScopeEvidence = Regex(
        "全局|(?:每个|所有|任何|每次)\\s*(?:会话|对话|聊天|会议)|跨(?:会话|对话|会议)|" +
            "\\b(?:globally|across (?:all )?(?:chats|sessions|meetings)|(?:all|every) (?:chats?|conversations?|meetings?))\\b",
        RegexOption.IGNORE_CASE,
    )

    private val personalEvidence = Regex(
        """我(?:叫|姓|的名字|平时|通常|一直|长期|习惯|喜欢|偏好|主要|主力机|从事|住在)|(?:平时|长期)(?:主要|使用|习惯)|\b(?:my name is|i (?:usually|prefer|work as|live in))\b""",
        RegexOption.IGNORE_CASE,
    )

    private val ephemeralScopeEvidence = Regex(
        "这次|这回|本[次轮]|当前(?:会话|对话|会议|任务)|今天先|先这样|暂时|临时|仅限本[次轮]|本次评审|这场会议|" +
            "\\b(?:this (?:time|session|chat|meeting|turn)|for now|temporarily|only here)\\b",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Routes durable personal facts, preferences, identity, devices, tech stack, episodic events,
     * and reusable experience directly to `global` without requiring literal "在所有会话中" phrases,
     * while keeping ephemeral (`working`/`task`) or meeting/task-local notes scoped to `current`.
     */
    fun resolveAutomaticScope(
        value: String,
        keys: List<String>,
        evidence: String,
        layer: String = "long_term",
        domain: String = "",
    ): String? {
        val resolved = resolveScope(value, keys) ?: return null
        val current = resolveScope("current", keys)
        val boundProject = resolveScope("project", keys)
        val normLayer = layer.trim().lowercase()
        val normDomain = domain.trim().lowercase()
        if (normLayer == "project" || normDomain == "project") {
            return boundProject ?: current?.takeUnless { it == "global" }
        }
        if ("global" !in keys || current == null || resolved.startsWith("project:")) return resolved
        if (normLayer in setOf("working", "task") || normDomain == "task") return current
        val hasBroad = broadScopeEvidence.containsMatchIn(evidence)
        if (ephemeralScopeEvidence.containsMatchIn(evidence) && !hasBroad) {
            return current
        }
        val explicitUserFact = normDomain == "user" || normLayer == "core"
        val isConversation = current.startsWith("conversation:")
        if (isConversation && (explicitUserFact ||
                (normLayer == "long_term" && normDomain.isEmpty() && personalEvidence.containsMatchIn(evidence)))) {
            return "global"
        }
        if (resolved != "global") return resolved
        if (boundProject != null && !explicitUserFact && !hasBroad) {
            return boundProject
        }
        val durableLayer = normLayer in setOf("core", "long_term", "episodic", "experience")
        val durableDomain = normDomain.isEmpty() || normDomain in setOf("user", "knowledge", "event", "experience")
        if (durableLayer && durableDomain) {
            val fromMeetingOrTask = current.startsWith("meeting:") || current.startsWith("task:")
            if (fromMeetingOrTask && normLayer != "core" && !hasBroad) {
                return current
            }
            if (normLayer == "long_term" && normDomain.isEmpty() && !hasBroad) {
                return current
            }
            return "global"
        }
        return if (hasBroad) "global" else current
    }

    fun parseDecisions(raw: String, source: String): List<MemoryExtractionDecision> {
        require(raw.length <= 24000) { "整理结果过长" }
        val obj = extractJsonObject(raw)
        val legacy = !obj.has("decisions")
        val array = obj.optJSONArray(if (legacy) "items" else "decisions") ?: return emptyList()
        require(array.length() <= 8) { "整理条目过多" }
        return (0 until array.length()).mapNotNull { i ->
            val j = array.getJSONObject(i)
            // Legacy items had no action field. A malformed decision never authorizes an ADD.
            val actionName = if (legacy && !j.has("action")) "ADD" else (j.opt("action") as? String)?.trim()?.uppercase()
            val action = MemoryExtractionAction.entries.firstOrNull { it.name == actionName } ?: return@mapNotNull null
            if (action == MemoryExtractionAction.NOOP) return@mapNotNull null
            val targetId = (j.opt("targetId") as? String)?.trim()?.takeIf(String::isNotBlank)
            if (action != MemoryExtractionAction.ADD && targetId == null) return@mapNotNull null
            val evidence = (j.opt("evidence") as? String)?.trim() ?: return@mapNotNull null
            if (evidence.length < 4 || evidence.length > 600 || !matchesEvidence(evidence, source)) return@mapNotNull null
            val content = (j.opt("content") as? String)?.trim() ?: return@mapNotNull null
            if (content.length !in 4..1200 || MemoryAutomationPolicy.sensitive(content + evidence)) return@mapNotNull null
            val target = j.optString("target", "memory")
            if (target !in setOf("memory", "learning")) return@mapNotNull null
            val layer = j.optString("layer", "long_term").trim().lowercase()
                .takeIf { it in LayeredMemoryRouting.storageLayers } ?: "long_term"
            val item = ExtractedMemory(
                target = target,
                scope = j.optString("scope", "current"),
                layer = layer,
                kind = j.optString("kind", "fact"),
                topic = j.optString("topic").ifBlank { "未命名主题" }.take(100),
                content = content,
                evidence = evidence,
                correction = j.optBoolean("correction", false),
            )
            val relationsJson = j.optJSONArray("relations") ?: JSONArray()
            val relations = (0 until minOf(relationsJson.length(), 8)).mapNotNull { rIdx ->
                val relObj = relationsJson.optJSONObject(rIdx) ?: return@mapNotNull null
                val src = relObj.optString("source").trim().take(48)
                val rel = relObj.optString("relation").trim().take(24)
                val dst = relObj.optString("target").trim().take(48)
                if (src.length >= 2 && dst.length >= 2 && rel.isNotEmpty()) MemoryGraphTriple(src, rel, dst) else null
            }
            MemoryExtractionDecision(
                action = action,
                targetId = targetId,
                item = item,
                tier = j.optString("tier").trim(),
                domain = j.optString("domain").trim(),
                importance = j.optDouble("importance", 0.65).takeIf(Double::isFinite)?.coerceIn(0.1, 1.0) ?: 0.65,
                relations = relations,
            )
        }
    }

    fun parse(raw: String, source: String): List<ExtractedMemory> {
        require(raw.length <= 16000) { "整理结果过长" }
        val array = extractJsonObject(raw).getJSONArray("items")
        require(array.length() <= 8) { "整理条目过多" }
        return (0 until array.length()).mapNotNull { i ->
            val j = array.getJSONObject(i)
            val evidence = (j.opt("evidence") as? String)?.trim() ?: return@mapNotNull null
            if (evidence.length < 4 || evidence.length > 600 || !matchesEvidence(evidence, source)) return@mapNotNull null
            val content = (j.opt("content") as? String)?.trim() ?: return@mapNotNull null
            if (content.length !in 4..1200 || MemoryAutomationPolicy.sensitive(content + evidence)) return@mapNotNull null
            val target = j.optString("target")
            if (target !in setOf("memory", "learning")) return@mapNotNull null
            ExtractedMemory(
                target,
                j.optString("scope", "current"),
                j.optString("layer", "long_term").trim().lowercase()
                    .takeIf { it in LayeredMemoryRouting.storageLayers } ?: "long_term",
                j.optString("kind", "fact"), j.getString("topic").take(100), content, evidence,
                j.optBoolean("correction", false),
            )
        }
    }

    private fun extractJsonObject(raw: String): JSONObject {
        val trimmed = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        runCatching { return JSONObject(trimmed) }
        val firstBrace = trimmed.indexOf('{')
        val lastBrace = trimmed.lastIndexOf('}')
        if (firstBrace in 0 until lastBrace) {
            return JSONObject(trimmed.substring(firstBrace, lastBrace + 1))
        }
        return JSONObject(trimmed)
    }

    internal fun matchesEvidence(evidence: String, source: String): Boolean {
        val normEvidence = normalizeForEvidence(evidence)
        if (normEvidence.length < 4) return false
        return normalizeForEvidence(source).contains(normEvidence)
    }

    // Check each summarized clause against one source turn, never across coalesced turns.
    internal fun groundedSummary(content: String, turn: String): Boolean {
        if (content in turn) return true
        val source = normalizeForEvidence(turn)
        val clauses = content.split(Regex("""[，。；,;\n]+""")).filter(String::isNotBlank)
        return clauses.isNotEmpty() && clauses.all { clause ->
            val fact = normalizeForEvidence(clause).removePrefix("用户").removePrefix("我")
                .replace("偏好", "喜欢")
            val original = source.replace("偏好", "喜欢")
            fact.isNotEmpty() && (fact in original ||
                (fact.length >= 5 && fact.windowed(2).count { it in original } * 3 >= (fact.length - 1) * 2))
        }
    }

    private fun normalizeForEvidence(text: String): String = buildString(text.length) {
        for (ch in text) {
            if (ch.isLetterOrDigit() || Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN) {
                append(ch.lowercaseChar())
            }
        }
    }
}
