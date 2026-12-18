package io.github.mangi.nexo.fork.conversations

import android.content.Context
import io.github.mangi.nexo.agent.model.ConversationArchiveDecision
import io.github.mangi.nexo.agent.model.SemanticArchiveCategory
import org.json.JSONArray
import org.json.JSONObject

enum class SemanticArchiveMode(val wireValue: String, val displayLabel: String) {
    OFF("off", "关闭"),
    SUGGEST_ONLY("suggest_only", "仅生成建议"),
    AUTO("auto", "自动按分类归档");

    companion object {
        fun fromWire(value: String?): SemanticArchiveMode =
            entries.firstOrNull { it.wireValue == value } ?: OFF
    }
}

data class SemanticArchiveSettings(
    val mode: SemanticArchiveMode = SemanticArchiveMode.OFF,
    val ephemeralDays: Int = 3,
    val completedTaskDays: Int = 14,
    val protectOngoing: Boolean = true,
    val protectReference: Boolean = true,
    val minConfidence: Float = 0.65f,
) {
    val enabled: Boolean get() = mode != SemanticArchiveMode.OFF

    internal fun isCategoryProtected(category: SemanticArchiveCategory): Boolean = when (category) {
        SemanticArchiveCategory.ONGOING_WORK -> protectOngoing
        SemanticArchiveCategory.REFERENCE -> protectReference
        SemanticArchiveCategory.EPHEMERAL,
        SemanticArchiveCategory.COMPLETED_TASK -> false
    }

    internal fun retentionDaysFor(category: SemanticArchiveCategory): Int? = when {
        isCategoryProtected(category) -> null
        category == SemanticArchiveCategory.EPHEMERAL -> ephemeralDays.coerceIn(1, 90)
        category == SemanticArchiveCategory.COMPLETED_TASK -> completedTaskDays.coerceIn(1, 180)
        else -> 30
    }
}

data class SuggestedArchiveEntry(
    val conversationId: String,
    val title: String,
    val category: SemanticArchiveCategory,
    val confidence: Float,
    val reason: String,
    val evaluatedAtMs: Long,
)

object SemanticArchiveSettingsStore {
    private const val PREFS = "nexo_semantic_conversation_archive"
    private const val KEY_MODE = "mode"
    private const val KEY_EPHEMERAL_DAYS = "ephemeral_days"
    private const val KEY_COMPLETED_DAYS = "completed_task_days"
    private const val KEY_PROTECT_ONGOING = "protect_ongoing"
    private const val KEY_PROTECT_REFERENCE = "protect_reference"
    private const val KEY_MIN_CONFIDENCE = "min_confidence"
    private const val KEY_SUGGESTIONS = "suggestions_json"
    private const val KEY_PROTECTED_IDS = "protected_ids"
    private const val KEY_LAST_SCAN_AT = "last_scan_at_ms"
    private const val KEY_LAST_SCAN_SUMMARY = "last_scan_summary"

    fun read(context: Context): SemanticArchiveSettings {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return SemanticArchiveSettings(
            mode = SemanticArchiveMode.fromWire(prefs.getString(KEY_MODE, null)),
            ephemeralDays = prefs.getInt(KEY_EPHEMERAL_DAYS, 3).coerceIn(1, 90),
            completedTaskDays = prefs.getInt(KEY_COMPLETED_DAYS, 14).coerceIn(1, 180),
            protectOngoing = prefs.getBoolean(KEY_PROTECT_ONGOING, true),
            protectReference = prefs.getBoolean(KEY_PROTECT_REFERENCE, true),
            minConfidence = prefs.getFloat(KEY_MIN_CONFIDENCE, 0.65f).coerceIn(0.4f, 0.95f),
        )
    }

    fun save(context: Context, settings: SemanticArchiveSettings): SemanticArchiveSettings {
        val normalized = settings.copy(
            ephemeralDays = settings.ephemeralDays.coerceIn(1, 90),
            completedTaskDays = settings.completedTaskDays.coerceIn(1, 180),
            minConfidence = settings.minConfidence.coerceIn(0.4f, 0.95f),
        )
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, normalized.mode.wireValue)
            .putInt(KEY_EPHEMERAL_DAYS, normalized.ephemeralDays)
            .putInt(KEY_COMPLETED_DAYS, normalized.completedTaskDays)
            .putBoolean(KEY_PROTECT_ONGOING, normalized.protectOngoing)
            .putBoolean(KEY_PROTECT_REFERENCE, normalized.protectReference)
            .putFloat(KEY_MIN_CONFIDENCE, normalized.minConfidence)
            .commit()
        return normalized
    }

    internal fun readProtectedIds(context: Context): Set<String> =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_PROTECTED_IDS, emptySet()).orEmpty().toSet()

    @Synchronized
    internal fun setProtected(context: Context, conversationId: String, protected: Boolean): Set<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val next = prefs.getStringSet(KEY_PROTECTED_IDS, emptySet()).orEmpty().toMutableSet()
        if (protected) next += conversationId else next -= conversationId
        prefs.edit().putStringSet(KEY_PROTECTED_IDS, next).commit()
        if (protected) removeSuggestion(context, conversationId)
        return next
    }

    fun readSuggestions(context: Context): List<SuggestedArchiveEntry> {
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SUGGESTIONS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("conversationId").takeIf(String::isNotBlank) ?: continue
                    val category = SemanticArchiveCategory.fromWire(obj.optString("category")) ?: continue
                    add(
                        SuggestedArchiveEntry(
                            conversationId = id,
                            title = obj.optString("title"),
                            category = category,
                            confidence = obj.optDouble("confidence", 0.7).toFloat().coerceIn(0f, 1f),
                            reason = obj.optString("reason"),
                            evaluatedAtMs = obj.optLong("evaluatedAtMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    internal fun saveSuggestions(context: Context, entries: List<SuggestedArchiveEntry>) {
        val array = JSONArray()
        entries.take(100).forEach { entry ->
            array.put(
                JSONObject()
                    .put("conversationId", entry.conversationId)
                    .put("title", entry.title)
                    .put("category", entry.category.wireValue)
                    .put("confidence", entry.confidence.toDouble())
                    .put("reason", entry.reason)
                    .put("evaluatedAtMs", entry.evaluatedAtMs),
            )
        }
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SUGGESTIONS, array.toString())
            .commit()
    }

    @Synchronized
    internal fun removeSuggestion(context: Context, conversationId: String) {
        val filtered = readSuggestions(context).filterNot { it.conversationId == conversationId }
        saveSuggestions(context, filtered)
    }

    internal fun recordScanStatus(context: Context, summary: String, nowMs: Long = System.currentTimeMillis()) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_LAST_SCAN_AT, nowMs)
            .putString(KEY_LAST_SCAN_SUMMARY, summary)
            .commit()
    }

    fun lastScanSummary(context: Context): Pair<Long, String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_LAST_SCAN_AT, 0L) to prefs.getString(KEY_LAST_SCAN_SUMMARY, "").orEmpty()
    }
}

internal sealed interface SemanticArchiveOutcome {
    data object ProtectedOrSkipped : SemanticArchiveOutcome
    data class AutoArchive(val reason: String) : SemanticArchiveOutcome
    data class Suggest(val entry: SuggestedArchiveEntry) : SemanticArchiveOutcome
}

internal data class ConversationArchiveEligibility(
    val isPinned: Boolean,
    val isMeeting: Boolean,
    val isRunning: Boolean,
    val isExempt: Boolean,
    val messageCount: Int = Int.MAX_VALUE,
)

data class ShortConversationArchiveSettings(
    val enabled: Boolean = false,
    val maxMessages: Int = 4,
    val idleDays: Int = 3,
)

object ShortConversationArchiveSettingsStore {
    private const val PREFS = "nexo_short_conversation_archive"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MAX_MESSAGES = "max_messages"
    private const val KEY_IDLE_DAYS = "idle_days"

    fun read(context: Context): ShortConversationArchiveSettings {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ShortConversationArchiveSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            maxMessages = prefs.getInt(KEY_MAX_MESSAGES, 4).coerceIn(1, 20),
            idleDays = prefs.getInt(KEY_IDLE_DAYS, 3).coerceIn(1, 30),
        )
    }

    fun save(context: Context, settings: ShortConversationArchiveSettings): ShortConversationArchiveSettings {
        val normalized = settings.copy(
            maxMessages = settings.maxMessages.coerceIn(1, 20),
            idleDays = settings.idleDays.coerceIn(1, 30),
        )
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, normalized.enabled)
            .putInt(KEY_MAX_MESSAGES, normalized.maxMessages)
            .putInt(KEY_IDLE_DAYS, normalized.idleDays)
            .apply()
        return normalized
    }
}

internal object ConversationArchivePolicy {
    private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L

    fun eligibleConversationIds(
        extensions: Collection<ConversationExtension>,
        settings: ConversationArchiveSettings,
        nowMillis: Long,
        eligibility: (String) -> ConversationArchiveEligibility,
        shortSettings: ShortConversationArchiveSettings = ShortConversationArchiveSettings(),
    ): List<String> {
        if (!settings.enabled && !shortSettings.enabled) return emptyList()
        val regularCutoff = nowMillis - settings.idleDays.coerceIn(
            MIN_ARCHIVE_IDLE_DAYS,
            MAX_ARCHIVE_IDLE_DAYS,
        ) * MILLIS_PER_DAY
        val shortCutoff = nowMillis - shortSettings.idleDays.coerceIn(1, 30) * MILLIS_PER_DAY
        val shortLimit = shortSettings.maxMessages.coerceIn(1, 20)
        return extensions.asSequence()
            .filter { it.archivedAt == null }
            .filterNot { it.autoArchiveExempt }
            .filter { extension ->
                val state = eligibility(extension.conversationId)
                val matchesIdleWindow =
                    (settings.enabled && extension.lastActiveAt <= regularCutoff) ||
                        (shortSettings.enabled && state.messageCount in 0..shortLimit && extension.lastActiveAt <= shortCutoff)
                if (!matchesIdleWindow) return@filter false
                when {
                    state.isExempt -> false
                    state.isPinned && settings.exemptPinned -> false
                    (state.isMeeting || extension.kind == MEETING_CONVERSATION_KIND) &&
                        settings.exemptMeetings -> false
                    state.isRunning && settings.exemptRunning -> false
                    else -> true
                }
            }
            .map(ConversationExtension::conversationId)
            .toList()
    }

    fun evaluateSemanticDecision(
        conversationId: String,
        title: String,
        lastActiveAt: Long,
        nowMillis: Long,
        eligibility: ConversationArchiveEligibility,
        archiveSettings: ConversationArchiveSettings,
        semanticSettings: SemanticArchiveSettings,
        decision: ConversationArchiveDecision,
        protectedIds: Set<String>,
        isMeetingExtension: Boolean = false,
    ): SemanticArchiveOutcome {
        if (semanticSettings.mode == SemanticArchiveMode.OFF) return SemanticArchiveOutcome.ProtectedOrSkipped
        if (conversationId in protectedIds || eligibility.isExempt) return SemanticArchiveOutcome.ProtectedOrSkipped
        if (eligibility.isPinned && archiveSettings.exemptPinned) return SemanticArchiveOutcome.ProtectedOrSkipped
        if (eligibility.isRunning && archiveSettings.exemptRunning) return SemanticArchiveOutcome.ProtectedOrSkipped
        if ((eligibility.isMeeting || isMeetingExtension) && archiveSettings.exemptMeetings) {
            return SemanticArchiveOutcome.ProtectedOrSkipped
        }
        if (semanticSettings.isCategoryProtected(decision.category)) return SemanticArchiveOutcome.ProtectedOrSkipped
        val thresholdDays = semanticSettings.retentionDaysFor(decision.category)
            ?: return SemanticArchiveOutcome.ProtectedOrSkipped
        val idleDays = ((nowMillis - lastActiveAt).coerceAtLeast(0L) / MILLIS_PER_DAY).toInt()
        if (idleDays < thresholdDays) return SemanticArchiveOutcome.ProtectedOrSkipped
        val suggestion = SuggestedArchiveEntry(
            conversationId = conversationId,
            title = title,
            category = decision.category,
            confidence = decision.confidence,
            reason = decision.reason,
            evaluatedAtMs = nowMillis,
        )
        return when (semanticSettings.mode) {
            SemanticArchiveMode.OFF -> SemanticArchiveOutcome.ProtectedOrSkipped
            SemanticArchiveMode.SUGGEST_ONLY -> SemanticArchiveOutcome.Suggest(suggestion)
            SemanticArchiveMode.AUTO ->
                if (decision.confidence >= semanticSettings.minConfidence) {
                    SemanticArchiveOutcome.AutoArchive("${decision.category.displayLabel} · ${decision.reason}")
                } else {
                    SemanticArchiveOutcome.Suggest(suggestion)
                }
        }
    }
}
