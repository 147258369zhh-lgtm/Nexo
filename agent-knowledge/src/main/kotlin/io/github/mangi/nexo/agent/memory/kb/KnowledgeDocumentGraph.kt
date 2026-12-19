package io.github.mangi.nexo.agent.memory.kb

import io.github.zhh_lgtm.nexo.memory.MemoryGraphEdge
import io.github.zhh_lgtm.nexo.memory.MemoryGraphLayoutEngine
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNode
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNodeKind
import io.github.zhh_lgtm.nexo.memory.MemoryGraphSnapshot
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

object KnowledgeDocumentGraph {
    private val titleReference = Regex("""\[\[([^\]\n|#]{1,160})(?:[|#][^\]\n]*)?\]\]|《([^《》\n]{1,160})》""")
    private val markdownTarget = Regex("""\]\(<?(https?://[^\s>)]+)>?\)""", RegexOption.IGNORE_CASE)
    private val tagSeparator = Regex("""[,，;；\n]+""")
    private val hashtag = Regex("""(?:^|\s)#([\p{L}\p{N}_-]{1,48})(?=\s|$|[，,。；;])""")

    internal data class References(
        val titles: Set<String>, val urls: Set<String>, val tags: Set<String>, val summary: String,
    )

    internal fun references(markdown: String, tags: String): References {
        val titles = titleReference.findAll(markdown).map { match ->
            match.groupValues[1].ifEmpty { match.groupValues[2] }.trim().lowercase(Locale.ROOT)
        }.toSet()
        val urls = markdownTarget.findAll(markdown).map { it.groupValues[1].substringBefore('#') }.toSet()
        val labels = tags.split(tagSeparator).map { it.trim().removePrefix("#") }.filter(String::isNotEmpty).toMutableSet()
        hashtag.findAll(markdown).forEach { labels.add(it.groupValues[1]) }
        return References(titles, urls, labels, markdown.take(240))
    }

    fun observe(dao: KnowledgeBaseDao): Flow<MemoryGraphSnapshot> = flow {
        val cache = mutableMapOf<String, Pair<KnowledgeGraphDocument, References>>()
        dao.observeGraphDocuments().collect { documents ->
            cache.keys.retainAll(documents.mapTo(hashSetOf()) { it.id })
            for (doc in documents) {
                if (cache[doc.id]?.first == doc) continue
                val markdown = dao.graphDocumentMarkdown(doc.id)
                if (markdown == null) {
                    cache.remove(doc.id)
                    continue
                }
                cache[doc.id] = doc to references(markdown, doc.tags)
            }
            emit(build(cache.values))
        }
    }.flowOn(Dispatchers.Default)

    internal fun build(records: Collection<Pair<KnowledgeGraphDocument, References>>): MemoryGraphSnapshot {
        val nodes = linkedMapOf<String, MemoryGraphNode>()
        val edges = linkedMapOf<Pair<String, String>, MemoryGraphEdge>()
        val byTitle = records.groupBy { it.first.title.trim().lowercase(Locale.ROOT) }
        val byUrl = records.filter { it.first.sourceUri.startsWith("http", ignoreCase = true) }
            .groupBy { it.first.sourceUri.substringBefore('#') }
        fun link(from: String, to: String, relation: String) {
            if (from == to) return
            edges[from to to] = MemoryGraphEdge(id = "$from|$to", sourceId = from, targetId = to, relation = relation)
        }
        for ((doc, refs) in records) {
            val id = "doc:" + doc.id
            nodes[id] = MemoryGraphNode(id, doc.title, MemoryGraphNodeKind.MEMORY, summary = refs.summary, updatedAt = doc.updatedAt)
            for (tag in refs.tags) {
                val tagId = "tag:" + tag.lowercase(Locale.ROOT)
                nodes.putIfAbsent(tagId, MemoryGraphNode(tagId, tag, MemoryGraphNodeKind.ENTITY))
                link(id, tagId, "标签")
            }
            // Duplicate titles or URLs cannot identify a specific document.
            for (title in refs.titles) byTitle[title]?.singleOrNull()?.let { link(id, "doc:" + it.first.id, "引用") }
            for (url in refs.urls) byUrl[url]?.singleOrNull()?.let { link(id, "doc:" + it.first.id, "引用") }
        }
        val neighbors = mutableMapOf<String, MutableSet<String>>()
        for (edge in edges.values) {
            neighbors.getOrPut(edge.sourceId) { hashSetOf() }.add(edge.targetId)
            neighbors.getOrPut(edge.targetId) { hashSetOf() }.add(edge.sourceId)
        }
        val graphNodes = nodes.values.map { it.copy(degree = neighbors[it.id]?.size ?: 0) }
        val graphEdges = edges.values.toList()
        return MemoryGraphSnapshot(graphNodes, graphEdges, MemoryGraphLayoutEngine.computeLayout(graphNodes, graphEdges))
    }
}
