package io.github.mangi.nexo.fork.conversations

import android.content.Context
import androidx.room.RoomDatabase
import io.github.mangi.nexo.storage.withTransaction
import io.github.mangi.nexo.data.db.ConversationDao
import io.github.mangi.nexo.data.db.ConversationIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class ConversationArchiveScanner(
    private val database: RoomDatabase,
    private val extensions: ConversationExtensionDao,
    private val conversations: ConversationDao,
    private val classifier: ConversationArchiveClassifier,
    private val activeIds: suspend () -> Set<String>,
) {
    data class SemanticScanResult(
        val archivedIds: List<String>,
        val suggestions: List<SuggestedArchiveEntry>,
        val scannedCount: Int,
    )

    private data class Candidate(
        val extension: ConversationExtensionEntity,
        val identity: ConversationIdentity,
        val count: Int,
    ) {
        val id get() = identity.id
        val lastActive get() = maxOf(extension.lastActiveAt, identity.updatedAt)
    }

    suspend fun scan(context: Context, now: Long, includeIdle: Boolean): SemanticScanResult {
        val running = activeIds()
        val semantic = SemanticArchiveSettingsStore.read(context)
        val settings = extensions.archiveSettings()?.toModel() ?: ConversationArchiveSettings()
        val rows = extensions.extensions().filter { it.archivedAt == null && !it.autoArchiveExempt }
        val identities = conversations.conversationIdentities().associateBy { it.id }
        val counts = conversations.conversationMessageCounts().associate { it.conversationId to it.messageCount }
        val protected = SemanticArchiveSettingsStore.readProtectedIds(context)
        fun eligibility(id: String) = ConversationArchiveEligibility(
            isPinned = identities[id]?.isPinned == true,
            isMeeting = false,
            isRunning = id in running,
            isExempt = id in protected,
            messageCount = counts[id] ?: 0,
        )
        val short = ShortConversationArchiveSettingsStore.read(context)
        val idle = if (includeIdle) {
            ConversationArchivePolicy.eligibleConversationIds(
                rows.map { it.toModel() }, settings, now, ::eligibility, short,
            ).toHashSet()
        } else emptySet()
        val candidates = mutableListOf<Candidate>()
        for (row in rows) {
            val id = row.conversationId
            val candidate = Candidate(row, identities[id] ?: continue, counts[id] ?: 0)
            if (id in idle) {
                database.withTransaction {
                    if (isCurrent(candidate, context, settings) && short == ShortConversationArchiveSettingsStore.read(context)) {
                        extensions.archiveWithEvent(id, IDLE_ARCHIVE_REASON, true, now)
                    }
                }
            } else if (semantic.enabled && id !in protected) {
                candidates += candidate
            }
        }
        if (!semantic.enabled) return SemanticScanResult(emptyList(), emptyList(), 0)
        val archived = mutableListOf<String>()
        val pending = mutableListOf<Pair<Candidate, SuggestedArchiveEntry>>()
        var scanned = 0
        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            if (SemanticArchiveSettingsStore.read(context) != semantic) break
            if (candidate.id in SemanticArchiveSettingsStore.readProtectedIds(context)) continue
            val outcome = classify(context, candidate, now, eligibility(candidate.id), settings, semantic)
            scanned++
            when (outcome) {
                SemanticArchiveOutcome.ProtectedOrSkipped -> Unit
                is SemanticArchiveOutcome.Suggest -> pending += candidate to outcome.entry
                is SemanticArchiveOutcome.AutoArchive -> {
                    if (settings.exemptRunning && candidate.id in activeIds()) continue
                    val saved = database.withTransaction {
                        if (!isCurrent(candidate, context, settings)) return@withTransaction false
                        if (SemanticArchiveSettingsStore.read(context) != semantic) return@withTransaction false
                        extensions.archiveWithEvent(candidate.id, outcome.reason, true, now)
                        true
                    }
                    if (saved) {
                        archived += candidate.id
                        SemanticArchiveSettingsStore.removeSuggestion(context, candidate.id)
                    }
                }
            }
        }
        val suggestions = publishSuggestions(context, pending, settings, semantic)
        val summary = "已扫描 $scanned 个活跃会话 · 自动归档 ${archived.size} 个 · 生成建议 ${suggestions.size} 条"
        SemanticArchiveSettingsStore.recordScanStatus(context, summary, now)
        return SemanticScanResult(archived, suggestions, scanned)
    }

    private suspend fun classify(
        context: Context,
        candidate: Candidate,
        now: Long,
        eligibility: ConversationArchiveEligibility,
        settings: ConversationArchiveSettings,
        semantic: SemanticArchiveSettings,
    ): SemanticArchiveOutcome {
        val id = candidate.id
        val questions = optionalExcerpt { conversations.questionIndex(id).take(3).map { it.label } }.orEmpty()
        val preview = optionalExcerpt { conversations.archivePreview(id) }
        val ageDays = ((now - candidate.lastActive).coerceAtLeast(0L) / 86_400_000L).toInt()
        val decision = classifier.classify(
            context, id, candidate.identity.title, candidate.lastActive, candidate.count, ageDays,
            (questions + listOfNotNull(preview)).distinct().take(4),
        )
        return ConversationArchivePolicy.evaluateSemanticDecision(
            id, candidate.identity.title.ifBlank { "未命名对话" }, candidate.lastActive, now, eligibility,
            settings, semantic, decision, SemanticArchiveSettingsStore.readProtectedIds(context),
            isMeetingExtension = candidate.extension.kind == MEETING_CONVERSATION_KIND,
        )
    }

    private suspend fun <T> optionalExcerpt(read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        android.util.Log.w("ConversationArchive", "Excerpt unavailable: ${failure.javaClass.simpleName}")
        null
    }

    // Only local reads and writes belong in this transaction. A model call can outlive the scanned snapshot.
    private suspend fun isCurrent(
        candidate: Candidate,
        context: Context,
        settings: ConversationArchiveSettings,
    ): Boolean {
        val id = candidate.id
        return extensions.extension(id) == candidate.extension &&
            conversations.archiveIdentities(listOf(id)).singleOrNull() == candidate.identity &&
            conversations.messageCount(id) == candidate.count &&
            (extensions.archiveSettings()?.toModel() ?: ConversationArchiveSettings()) == settings &&
            id !in SemanticArchiveSettingsStore.readProtectedIds(context)
    }

    private suspend fun publishSuggestions(
        context: Context,
        pending: List<Pair<Candidate, SuggestedArchiveEntry>>,
        settings: ConversationArchiveSettings,
        semantic: SemanticArchiveSettings,
    ): List<SuggestedArchiveEntry> {
        currentCoroutineContext().ensureActive()
        val running = if (pending.isNotEmpty() && settings.exemptRunning) activeIds() else emptySet()
        val valid = pending.mapNotNull { (candidate, entry) ->
            if (candidate.id !in running && database.withTransaction { isCurrent(candidate, context, settings) }) entry
            else null
        }
        currentCoroutineContext().ensureActive()
        return synchronized(SemanticArchiveSettingsStore) {
            if (SemanticArchiveSettingsStore.read(context) != semantic) return@synchronized emptyList()
            val protected = SemanticArchiveSettingsStore.readProtectedIds(context)
            val suggestions = valid.filterNot { it.conversationId in protected }
            SemanticArchiveSettingsStore.saveSuggestions(context, suggestions)
            suggestions
        }
    }
}
