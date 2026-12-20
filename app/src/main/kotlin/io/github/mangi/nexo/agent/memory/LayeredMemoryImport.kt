package io.github.mangi.nexo.agent.memory

import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.fork.learning.LearningPolicy
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScopeType
import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Preview is read-only; commit transfers only explicitly selected items to one real user scope. */
internal object LayeredMemoryImport {
    private const val MAX_BYTES = 256 * 1024
    private const val MAX_ROWS = 60
    private val headingPattern = Regex("^#{1,6}\\s+(.+)$")
    private val bulletPattern = Regex("^\\s*(?:[-*+]\\s+|\\d+[.)]\\s+)")
    private val namedPattern = Regex("^([^:=：＝]{2,65})[:=：＝]\\s*(.+)$", RegexOption.DOT_MATCHES_ALL)
    private val fencePattern = Regex("^\\s*(`{3,}|~{3,}).*$")

    data class Item(val id: Int, val topic: String, val content: String)
    data class Preview(val source: String, val rows: List<Item>, val skipped: Int)
    data class Receipt(val imported: Int, val duplicate: Int, val pending: Int, val rejected: Int)
    enum class Domain { Facts, Experience, Drawing }

    suspend fun fromArchive(scope: AgentMemoryScope): Preview = withContext(Dispatchers.IO) {
        val snapshot = AgentMemoryRepository.snapshot(scope)
        val archive = if (scope == AgentMemoryScope.GLOBAL) CoreProfileDocument.legacyText(snapshot.content)
            else snapshot.content
        require(archive.toByteArray().size <= MAX_BYTES) { "MEMORY_IMPORT_SIZE" }
        preview(archive, "legacy:${scope.key}")
    }

    suspend fun fromFile(context: Context, uri: Uri): Preview = withContext(Dispatchers.IO) {
        require(uri.scheme == "content") { "MEMORY_IMPORT_SOURCE" }
        val bytes = checkNotNull(context.contentResolver.openInputStream(uri)) { "MEMORY_IMPORT_OPEN" }.use { stream ->
            val result = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                require(result.size() + n <= MAX_BYTES) { "MEMORY_IMPORT_SIZE" }
                result.write(buffer, 0, n)
            }
            result.toByteArray()
        }
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        require(text.none { it == '\u0000' }) { "MEMORY_IMPORT_BINARY" }
        preview(text, "markdown")
    }

    internal fun preview(text: String, sourceKind: String): Preview {
        require(text.length <= MAX_BYTES) { "MEMORY_IMPORT_SIZE" }
        val rows = mutableListOf<Item>()
        val seen = hashSetOf<Pair<String, String>>()
        val paragraph = mutableListOf<String>()
        var firstLine = 1
        var heading = ""
        var fence: String? = null
        var skipped = 0
        fun flush() {
            if (paragraph.isEmpty()) return
            val textBody = paragraph.joinToString("\n").trim()
            paragraph.clear()
            val named = namedPattern.matchEntire(textBody)
            val content = (named?.groupValues?.get(2) ?: textBody).trim()
            val topic = named?.groupValues?.get(1)?.trim() ?: if (heading.isBlank()) "导入条目 · $firstLine" else "$heading · $firstLine"
            val key = MemoryAutomationPolicy.dedupKey(topic) to MemoryAutomationPolicy.dedupKey(content)
            if (rows.size >= MAX_ROWS || !safe(topic, content) || !seen.add(key)) skipped++
            else rows += Item(firstLine, topic, content)
        }
        if (text.lineSequence().any { it.startsWith("<!-- nexo:") }) {
            val sections = MemoryNotebookDocument.importSections(text)
            if (sections != null) {
                val safeEntries = sections.filter { (topic, body) -> safe(topic, body) }.distinct().take(MAX_ROWS)
                return Preview("$sourceKind:${LearningPolicy.evidenceHash(text).take(20)}",
                    safeEntries.mapIndexed { index, (topic, body) -> Item(index + 1, topic, body) }, sections.size - safeEntries.size)
            }
        }
        text.removePrefix("\uFEFF").lineSequence().forEachIndexed { index, line ->
            if (line.trimStart().startsWith("<!-- nexo:")) { flush(); return@forEachIndexed }
            val marker = fencePattern.matchEntire(line)?.groupValues?.get(1)
            if (fence != null) {
                val opened = checkNotNull(fence)
                if (marker != null && marker.first() == opened.first() && marker.length >= opened.length && line.trim() == marker) fence = null
                return@forEachIndexed
            }
            if (marker != null) { flush(); fence = marker; skipped++; return@forEachIndexed }
            val title = headingPattern.matchEntire(line.trim())
            if (title != null) { flush(); heading = title.groupValues[1].trim().take(65); return@forEachIndexed }
            if (line.isBlank()) { flush(); return@forEachIndexed }
            if (line.trimStart().startsWith('>') || line.startsWith("    ") || line.startsWith('\t')) { flush(); skipped++; return@forEachIndexed }
            val bullet = bulletPattern.find(line)
            if (bullet != null) flush()
            if (paragraph.isEmpty()) firstLine = index + 1
            paragraph += (if (bullet == null) line.trim() else line.substring(bullet.range.last + 1).trim())
        }
        flush()
        return Preview("$sourceKind:${LearningPolicy.evidenceHash(text).take(20)}", rows.toList(), skipped)
    }

    internal fun safe(topic: String, content: String): Boolean {
        val joined = "$topic\n$content"
        return topic.length in 2..100 && content.length in 1..1200 && MemoryAutomationPolicy.allowed(joined) &&
            !MemoryAutomationPolicy.sensitive(joined) && !MemoryAutomationPolicy.attemptsContextOverride(joined) &&
            joined.none { (it.isISOControl() && it != '\n' && it != '\t') || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
    }

    suspend fun commit(context: Context, scope: AgentMemoryScope, preview: Preview, selection: Set<Int>,
        domain: Domain = Domain.Facts): Receipt = withContext(Dispatchers.IO) {
        require(selection.isNotEmpty() && selection.all { id -> preview.rows.any { it.id == id } })
        require(scope == AgentMemoryScope.GLOBAL || scope.type == AgentMemoryScopeType.PROJECT &&
            (scope.key in NexoMemoryWorkspace.memoryProjectNames(context) ||
                io.github.mangi.nexo.fork.projects.ProjectRepository.projects(context).let { projects ->
                    projects.first().any { it.id == scope.id }
                }))
        NexoBackupOperations.exclusive {
            check(AgentMemoryRepository.isEnabled()) { "MEMORY_DISABLED" }
            val db = LearningDatabase.get(context)
            MemoryReviewRepository.transaction(db) { repository ->
                val layer = when {
                    domain != Domain.Facts -> "experience"
                    scope.type == AgentMemoryScopeType.PROJECT -> "project"
                    preview.source.startsWith("legacy:global:") -> "core"
                    else -> "long_term"
                }
                val existing = repository.active(listOf(scope)).filter { (it.layer == "experience") == (layer == "experience") }.toMutableList()
                var added = 0; var duplicates = 0; var rejected = 0
                for (row in preview.rows.filter { it.id in selection }) {
                    val topic = if (domain == Domain.Drawing) "绘画 · ${row.topic}".take(100) else row.topic
                    if (!safe(topic, row.content)) { rejected++; continue }
                    if (existing.any { MemoryAutomationPolicy.equivalent(it.content, row.content) }) { duplicates++; continue }
                    // Import is additive. A user's current notes aren't replaced by an older file.
                    if (existing.any { MemoryAutomationPolicy.equivalent(it.topic, topic) }) { rejected++; continue }
                    val saved = repository.writeActive(
                        scope, layer, topic, row.content, "用户选择导入", preview.source, MemoryWriteOrigin.USER,
                        explicitDomain = if (layer == "core") "user" else "",
                    )
                    if (saved == null) rejected++ else { added++; existing += saved }
                }
                Receipt(added, duplicates, 0, rejected)
            }
        }
    }
}
