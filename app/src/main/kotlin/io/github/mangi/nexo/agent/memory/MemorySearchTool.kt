package io.github.mangi.nexo.agent.memory

import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalMode
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalResult
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import android.content.Context
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.mangi.nexo.data.repository.AgentMemoryReadResult
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.fork.learning.LearningDatabase
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal class MemorySearchTool(
    private val context: Context,
    private val scopes: List<AgentMemoryScope>,
    private val semanticScorer: MemorySemanticScorer<MemoryEntry>? = null,
    private val searchReviewed: suspend (List<AgentMemoryScope>, String, Int) -> MemoryRetrievalResult<MemoryEntry> = { allowed, query, limit ->
        MemoryReviewRepository(LearningDatabase.get(context)).searchExplained(
            allowed,
            query,
            limit,
            semanticScorer ?: SqliteEmbeddingSemanticScorer.ifAvailable(context),
        )
    },
    private val readDocument: suspend (AgentMemoryScope, String, Int) -> AgentMemoryReadResult = { scope, query, maxChars ->
        AgentMemoryRepository.read(scope, query = query, maxChars = maxChars)
    },
    private val isEnabled: suspend () -> Boolean = { AgentMemoryRepository.isEnabled() },
    private val includeArchivedDocuments: Boolean = false,
    private val queryEpisodicTimeline: (suspend (fromMs: Long, toMs: Long, query: String, limit: Int) -> List<EpisodicCapsule>)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    suspend fun execute(call: AgentToolProtocol.ToolCall): AgentToolProtocol.ToolResult = try {
        val args = JSONObject(call.argumentsJson)
        val query = args.optString("query").trim().take(500)
        val includeHistory = args.optBoolean("include_history", false)
        val includeCrossProject = args.optBoolean("include_cross_project", true)
        val parsedFromMs = parseBoundMs(args, "from_ms", "from_date", endOfDay = false)
        val parsedToMs = parseBoundMs(args, "to_ms", "to_date", endOfDay = true)
        val hasTimeBound = parsedFromMs != null || parsedToMs != null
        val includeEpisodic = if (args.has("include_episodic")) {
            args.optBoolean("include_episodic", false)
        } else {
            hasTimeBound || hasEpisodicTemporalCue(query)
        }
        require(query.isNotEmpty() || hasTimeBound) { "query 不能为空" }
        if (!isEnabled()) error("记忆已关闭")
        val allowed = MemoryExtractionApplier.resolveEffectiveScopes(context, scopes)
        val allowedKeys = allowed.map { it.key }.toSet()
        val limit = args.optInt("limit", 12).coerceIn(1, 30)
        val failures = JSONArray()
        var successfulSources = 0
        suspend fun <T> source(name: String, block: suspend () -> T): T? = try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            AndroidAgentLogger.warn("Memory search $name unavailable: type=${failure.safeLogType()}")
            failures.put(name)
            null
        }
        val retrieval = if (query.isNotEmpty()) {
            source("reviewed") { searchReviewed(allowed, query, limit) }
        } else {
            null
        }
        if (retrieval != null) successfulSources++
        val db by lazy { LearningDatabase.get(context) }
        val repository by lazy { MemoryReviewRepository(db) }
        val episodicHits = if (includeEpisodic && AgentMemoryScope.GLOBAL.key in allowedKeys) {
            val now = clock()
            val effectiveTo = parsedToMs ?: now
            val effectiveFrom = parsedFromMs ?: (effectiveTo - DEFAULT_TIMELINE_LOOKBACK_MS)
            val hits = source("episodic") {
                val fn = queryEpisodicTimeline
                if (fn != null) {
                    fn(effectiveFrom, effectiveTo, query, limit.coerceAtMost(12))
                } else {
                    EpisodicMemoryCapsuleService(
                        context = context,
                        database = db,
                        clock = clock,
                        zoneId = zoneId,
                    ).queryTimeline(effectiveFrom, effectiveTo, query, limit.coerceAtMost(12))
                }
            }
            if (hits != null) successfulSources++
            hits.orEmpty()
        } else {
            emptyList()
        }
        val crossNeighbors = if (query.isNotEmpty() && includeCrossProject && allowed.any { it.type == io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType.PROJECT }) {
            source("graph") {
                MemoryGraphRepository(db).findCrossProjectNeighbors(query = query, primaryScopes = allowedKeys, limit = 4)
            }.orEmpty().filter { it.entry.scope.startsWith("project:") }
        } else emptyList()
        var remaining = 8000
        var budgetLimited = false
        val accessedIds = mutableListOf<String>()
        val result = JSONObject().put("ok", true).put("retrieval", if (retrieval == null) JSONObject().put("status", "unavailable") else JSONObject()
            .put("mode", retrieval.mode.wire)
            .put("degraded", retrieval.mode == MemoryRetrievalMode.KEYWORD_ONLY)
            .put("semantic", JSONObject().put("status", retrieval.semanticStatus.wire)
                .put("reason", retrieval.semanticReason))
            .put("signals", JSONArray(retrieval.weights.keys.toList()))
            .put("weights", JSONObject(retrieval.weights)))
            .put("entries", JSONArray().also { array -> retrieval?.entries?.forEach { ranked ->
                val entry = ranked.entry
                if (entry.scope !in allowedKeys) return@forEach
                val size = entry.content.length + entry.evidence.length + entry.topic.length + entry.source.length + entry.supersedes.length
                if (size > remaining) { budgetLimited = true; return@forEach }
                remaining -= size
                accessedIds += entry.id
                val match = JSONObject()
                    .put("keyword", rounded(ranked.explanation.keyword))
                    .put("source", rounded(ranked.explanation.source))
                    .put("time", rounded(ranked.explanation.freshness))
                    .put("scope", rounded(ranked.explanation.scope))
                    .put("matched_terms", JSONArray(ranked.explanation.matchedTerms))
                    .put("matched_fields", JSONArray(ranked.explanation.matchedFields))
                    .put("reason", ranked.explanation.reasons.joinToString("；"))
                ranked.explanation.semantic?.let { match.put("semantic", rounded(it)) }
                val itemJson = JSONObject().put("id", entry.id).put("scope", entry.scope).put("layer", entry.layer)
                    .put("tier", entry.resolvedTier().wire).put("domain", entry.resolvedDomain().wire)
                    .put("topic", entry.topic).put("content", entry.content)
                    .put("source", entry.source).put("source_ref", entry.effectiveSourceRef())
                    .put("evidence", entry.evidence)
                    .put("supersedes", JSONArray(entry.supersedes.split(',').filter { it.isNotBlank() }))
                    .put("confidence", rounded(entry.confidence)).put("importance", rounded(entry.importance))
                    .put("access_count", entry.accessCount)
                    .put("created_at", entry.createdAt).put("confirmed_at", entry.updatedAt)
                    .put("valid_from", entry.effectiveValidFrom())
                    .put("valid_to", entry.validTo ?: JSONObject.NULL)
                    .put("expires_at", entry.expiresAt ?: JSONObject.NULL)
                    .put("score", rounded(ranked.explanation.score)).put("match", match)
                if (includeHistory && entry.supersedes.isNotBlank()) {
                    val historyChain = runCatching { repository.versions(entry.id) }.getOrDefault(emptyList())
                    itemJson.put("history_versions", JSONArray().apply {
                        historyChain.take(6).forEach { old ->
                            put(JSONObject().put("id", old.id).put("content", old.content)
                                .put("status", old.status).put("valid_to", old.validTo ?: old.updatedAt)
                                .put("source_ref", old.effectiveSourceRef()))
                        }
                    })
                }
                array.put(itemJson)
            } })
            .put("cross_project_relations", JSONArray().also { array ->
                crossNeighbors.forEach { neighbor ->
                    val entry = neighbor.entry
                    val size = entry.topic.length + entry.content.length + 32
                    if (size > remaining) { budgetLimited = true; return@forEach }
                    remaining -= size
                    array.put(
                        JSONObject()
                            .put("id", entry.id)
                            .put("scope", entry.scope)
                            .put("tier", entry.resolvedTier().wire)
                            .put("domain", entry.resolvedDomain().wire)
                            .put("topic", entry.topic)
                            .put("content", entry.content)
                            .put("source_ref", entry.effectiveSourceRef())
                            .put("bridge_entities", JSONArray(neighbor.bridgeEntities)),
                    )
                }
            })
            .put("episodic_timeline", JSONArray().also { array ->
                episodicHits.forEach { capsule ->
                    val size = capsule.topic.length + capsule.summary.length + 48
                    if (size > remaining) { budgetLimited = true; return@forEach }
                    remaining -= size
                    array.put(
                        JSONObject()
                            .put("capsule_key", capsule.capsuleKey)
                            .put("date", capsule.dateIso)
                            .put("category", capsule.category.wire)
                            .put("topic", capsule.topic)
                            .put("summary", capsule.summary)
                            .put("entities", JSONArray(capsule.entities))
                            .put("tags", JSONArray(capsule.tags))
                            .put("range_start_ms", capsule.rangeStartMs)
                            .put("range_end_ms", capsule.rangeEndMs)
                            .put("signal_count", capsule.signalCount),
                    )
                }
            })
            .put("documents", JSONArray().also { array ->
                for (scope in allowed.takeIf { includeArchivedDocuments && query.isNotEmpty() }.orEmpty()) {
                    if (remaining <= 0) { budgetLimited = true; continue }
                    val read = source("document:${scope.key}") { readDocument(scope, query, minOf(2000, remaining)) } ?: continue
                    successfulSources++
                    val content = read.content.take(remaining)
                    if (content.length < read.content.length || read.hasMore) budgetLimited = true
                    if (read.matchedLines > 0) array.put(JSONObject().put("scope", scope.key).put("revision", read.snapshot.revision)
                        .put("matched_lines", read.matchedLines).put("content", content)
                        .put("match", JSONObject().put("kind", "line_keyword").put("keyword", true)))
                    remaining -= content.length
                }
            })
        if (accessedIds.isNotEmpty()) {
            runCatching {
                val now = clock()
                accessedIds.distinct().chunked(200).forEach { chunk ->
                    db.memoryDao().incrementAccess(chunk, now)
                }
            }
        }
        if (successfulSources == 0 && !result.has("message")) {
            val reason = when {
                failures.length() > 0 -> "记忆检索源暂时不可用"
                query.isEmpty() && AgentMemoryScope.GLOBAL.key !in allowedKeys ->
                    "当前作用域不允许检索全局事件时间线，请提供查询关键词 query"
                query.isEmpty() && !includeEpisodic ->
                    "未开启事件时间线检索时，请提供查询关键词 query"
                else -> "没有可用的记忆检索源"
            }
            result.put("message", reason)
        }
        result.put("ok", successfulSources > 0).put("partial", failures.length() > 0)
            .put("unavailable_sources", failures).put("budget_limited", budgetLimited)
        AgentToolProtocol.ToolResult(result.toString(), sensitive = true)
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (e: Exception) { AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("message", e.message.orEmpty()).toString(), sensitive = true) }

    private fun parseBoundMs(args: JSONObject, msKey: String, dateKey: String, endOfDay: Boolean): Long? {
        if (args.has(msKey) && !args.isNull(msKey)) {
            val v = args.optLong(msKey, Long.MIN_VALUE)
            if (v > 0L) return v
        }
        val dateRaw = args.optString(dateKey).trim()
        if (dateRaw.isNotEmpty()) {
            return runCatching {
                val date = LocalDate.parse(dateRaw)
                if (endOfDay) {
                    date.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli() - 1L
                } else {
                    date.atStartOfDay(zoneId).toInstant().toEpochMilli()
                }
            }.getOrNull()
        }
        return null
    }

    companion object {
        private const val DEFAULT_TIMELINE_LOOKBACK_MS = 30L * 24L * 3_600_000L
        private val EPISODIC_CUE_PATTERN = Regex(
            "(?:昨天|前天|上周|上个月|最近|那天|那天发生|发生过|经历了|时间线|回忆|简报|早报|晚报|灵感|出差|yesterday|last\\s+week|timeline|episodic)",
            RegexOption.IGNORE_CASE,
        )

        internal fun hasEpisodicTemporalCue(query: String): Boolean =
            query.isNotBlank() && EPISODIC_CUE_PATTERN.containsMatchIn(query)

        private fun rounded(value: Double): Double = kotlin.math.round(value * 1000.0) / 1000.0

        fun schema(): JSONObject = JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", "memory_search").put("description", "检索当前允许作用域内的有效分层记忆与事件时间线胶囊（episodic），按关键词、来源、时间、作用域及（可用时）语义与实体关系排序；支持按时间范围(from_date/to_date/from_ms/to_ms)检索事件胶囊、按需回溯历史版本(include_history)和跨项目1跳关联(include_cross_project)。")
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()
                .put("query", JSONObject().put("type", "string").put("maxLength", 500)
                    .put("description", "检索关键词；当仅按时间范围(from_date/to_date/from_ms/to_ms)检索事件时间线胶囊时可省略"))
                .put("limit", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 30))
                .put("include_history", JSONObject().put("type", "boolean"))
                .put("include_cross_project", JSONObject().put("type", "boolean"))
                .put("include_episodic", JSONObject().put("type", "boolean"))
                .put("from_ms", JSONObject().put("type", "integer"))
                .put("to_ms", JSONObject().put("type", "integer"))
                .put("from_date", JSONObject().put("type", "string"))
                .put("to_date", JSONObject().put("type", "string")))
                .put("required", JSONArray())))
    }
}
