package io.github.mangi.nexo.agent.memory

import android.content.Context
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.data.repository.AgentMemorySnapshot
import io.github.mangi.nexo.data.repository.AgentMemoryWriteResult
import io.github.mangi.nexo.data.repository.NexoBackupBusyException
import io.github.mangi.nexo.data.repository.NexoBackupOperations
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The archive outside the managed section is never interpreted as a user assertion. */
internal object CoreProfileDocument {
    private const val START = "<!-- nexo-profile-v1 "
    private const val END = "<!-- /nexo-profile -->"
    private const val HEADER = "# 个人画像\n\n"
    private const val CONFLICT = "记忆已由其他会话更新，当前草稿已保留。请重新打开文档核对后保存。"
    private val lock = Mutex()
    private val global = AgentMemoryScope.GLOBAL

    private data class Section(val prefix: String, val body: String, val suffix: String, val digest: String) {
        fun render(newBody: String) =
            "$prefix$START${hash(newBody)} -->\n$HEADER$newBody\n$END$suffix"
    }

    private fun hash(body: String) = MessageDigest.getInstance("SHA-256").digest(body.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun parse(text: String): Section? {
        val start = text.indexOf(START)
        val end = text.indexOf(END)
        if (start < 0 && end < 0) return null
        val header = text.indexOf(" -->\n$HEADER", start)
        check(start >= 0 && header == start + START.length + 64 && end > header &&
            text.lastIndexOf(START) == start && text.lastIndexOf(END) == end) { CONFLICT }
        val body = text.substring(header + " -->\n$HEADER".length, end).removeSuffix("\n")
        return Section(text.take(start), body, text.substring(end + END.length), text.substring(start + START.length, header))
    }

    private fun List<MemoryEntry>.current(now: Long = System.currentTimeMillis()) = filter {
        (it.expiresAt ?: Long.MAX_VALUE) > now && (it.validTo ?: Long.MAX_VALUE) > now &&
            !MemoryProvenance.external(it.source, it.sourceRef)
    }

    suspend fun observe(context: Context) {
        LearningDatabase.get(context).memoryDao().observeProfile()
            .map { MemoryNotebookDocument.render(it.current()) }.distinctUntilChanged().collect {
                while (true) {
                    try {
                        open(context, global)
                        break
                    } catch (busy: NexoBackupBusyException) {
                        delay(1000)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        AndroidAgentLogger.warnThrottled("memory_profile_sync") {
                            "Profile sync deferred: ${failure.javaClass.simpleName}"
                        }
                        break
                    }
                }
            }
    }

    suspend fun open(context: Context, scope: AgentMemoryScope): AgentMemorySnapshot {
        if (scope != global) return AgentMemoryRepository.snapshot(scope)
        return lock.withLock {
            NexoBackupOperations.exclusive {
                val snapshot = AgentMemoryRepository.snapshot()
                val section = parse(snapshot.content)
                // Never silently overwrite an edit made outside the verified local editor.
                if (section != null && hash(section.body) != section.digest) return@exclusive snapshot
                val body = MemoryNotebookDocument.render(LearningDatabase.get(context).memoryDao().profile().current())
                val content = (section ?: Section("", "", archive(snapshot.content), "")).render(body)
                if (snapshot.content == content) snapshot else replace(global, content, snapshot.revision)
            }
        }
    }

    fun legacyText(text: String): String {
        val section = parse(text) ?: return text
        return section.prefix + section.suffix.removePrefix("\n\n")
    }

    private fun archive(text: String) = if (text.isEmpty()) "" else "\n\n$text"

    suspend fun save(context: Context, scope: AgentMemoryScope, text: String, revision: String): AgentMemorySnapshot {
        if (scope != global) return replace(scope, text, revision)
        return lock.withLock {
            NexoBackupOperations.exclusive {
                val old = AgentMemoryRepository.snapshot()
                check(old.revision == revision) { CONFLICT }
                val section = parse(old.content)
                val edited = parse(text)
                val db = LearningDatabase.get(context)
                MemoryReviewRepository.transaction(db) { writer ->
                    val rows = db.memoryDao().profile().current()
                    val body = MemoryNotebookDocument.render(rows)
                    if (text.isNotEmpty() && section != null) {
                        check(edited != null && edited.digest == section.digest && hash(body) == section.digest) { CONFLICT }
                        if (edited.body != body) applyChanges(writer, rows, edited.body)
                    } else check(edited == null) { CONFLICT }
                    // Clearing the archive is not authorization to delete structured records.
                    val updated = MemoryNotebookDocument.render(db.memoryDao().profile().current())
                    replace(global, (edited ?: Section("", "", archive(text), "")).render(updated), revision)
                }
            }
        }
    }

    private suspend fun applyChanges(writer: MemoryReviewRepository, rows: List<MemoryEntry>, body: String) {
        suspend fun put(topic: String, content: String, previous: MemoryEntry? = null) {
            val saved = writer.writeActive(
                global, "core", topic, content, content, "local-profile-editor", MemoryWriteOrigin.USER,
                expiresAt = previous?.expiresAt, expectedVersion = previous?.id, explicitDomain = "user",
            )
            check(saved != null && saved.topic == topic && saved.content == content &&
                saved.source == "local-profile-editor" && saved.domain == "user") { CONFLICT }
        }
        if (rows.isEmpty()) {
            check("<!-- nexo:" !in body) { CONFLICT }
            val sections = checkNotNull(MemoryNotebookDocument.importSections("<!-- nexo:seed -->\n$body")) { CONFLICT }
            for ((topic, content) in sections) put(topic, content)
        } else {
            val edits = checkNotNull(MemoryNotebookDocument.editPlan(body, rows)) { CONFLICT }
            for (change in edits.changes) put(change.topic, change.body, change.entry)
            for (addition in edits.additions) put(addition.topic, addition.body)
        }
    }

    private fun replace(scope: AgentMemoryScope, text: String, revision: String) =
        when (val result = AgentMemoryRepository.replaceAllIfRevision(scope, text, revision)) {
            is AgentMemoryWriteResult.Success -> result.snapshot
            is AgentMemoryWriteResult.Conflict -> error(CONFLICT)
        }
}
