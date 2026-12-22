package io.github.mangi.nexo.fork.tasks

import android.content.Context
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

object ProactiveActions {
    const val DEFAULT_TTL_MS = 24L * 60L * 60L * 1_000L
    const val ACTION_COPY_CODE = "COPY_CODE"
    const val ACTION_OPEN_TRAVEL_BRIEF = "OPEN_TRAVEL_BRIEF"
    const val ACTION_REVIEW_BILL = "REVIEW_BILL"
    const val ACTION_PREPARE_MEETING_BRIEF = "PREPARE_MEETING_BRIEF"
    const val ACTION_OPEN_DIGEST = "OPEN_DIGEST"
    const val ACTION_SCREENSHOT_QUICK_ACTIONS = "SCREENSHOT_QUICK_ACTIONS"
    const val ACTION_CREATE_REMINDER_TASK = "CREATE_REMINDER_TASK"
    const val ACTION_CREATE_ROUTINE_TASK = "CREATE_ROUTINE_TASK"
    const val ACTION_LOCAL_REVIEW_ONLY = "LOCAL_REVIEW_ONLY"
    const val ACTION_COMMITMENT_FOLLOW_UP = "COMMITMENT_FOLLOW_UP"
    const val ACTION_STATUS_ALERT = "STATUS_ALERT"
    const val ACTION_PROACTIVE_CHECK_IN = "PROACTIVE_CHECK_IN"
}

data class ProactiveProposalDraft(
    val dedupKey: String,
    val category: ProactiveProposalCategory,
    val urgency: ProactiveProposalUrgency,
    val title: String,
    val shortSummary: String,
    val sourcePackage: String? = null,
    val actionType: String,
    val actionPayloadJson: String = "{}",
    val ttlMs: Long = ProactiveActions.DEFAULT_TTL_MS,
    val cooldownMs: Long = AttentionGovernanceEngine.DEFAULT_COOLDOWN_MS,
)

data class ProactiveSubmitResult(
    val proposal: ProactiveProposalEntity?,
    val deliveryMode: ProactiveDeliveryMode,
    val reason: String,
)

private const val MAX_KEY_LENGTH = 180

internal fun proposalDedupKey(key: String): String {
    if (key.length <= MAX_KEY_LENGTH) return key
    val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
    return "sha256:" + hash.joinToString("") { "%02x".format(it) }
}

internal fun ProactiveProposalDraft.hasValidPayload(): Boolean =
    parseProposalPayload(category.name, actionPayloadJson) != null

internal fun parseProposalPayload(category: String, actionPayloadJson: String): JSONObject? {
    // A digest includes both the rendered body and its source items. Never store half a JSON object.
    val limit = if (category == ProactiveProposalCategory.DIGEST.name) 65_536 else 4_096
    if (actionPayloadJson.length > limit || '\u0000' in actionPayloadJson) return null
    return try {
        val tokens = JSONTokener(actionPayloadJson)
        (tokens.nextValue() as? JSONObject)?.takeIf { tokens.nextClean() == '\u0000' }
    } catch (_: JSONException) {
        null
    }
}

/** Submission and reads shared by watchers and the interactive proposal decision path. */
open class ProactiveProposalStore(
    context: Context,
    private val daoProvider: (Context) -> ProactiveProposalDao,
    protected val governance: AttentionGovernanceEngine,
    protected val clock: () -> Long,
    private val headsUpNotifier: (Context, String, String, String) -> Boolean,
) {
    private val appContext = context.applicationContext ?: context

    protected fun proposalDao(): ProactiveProposalDao = daoProvider(appContext)

    fun governanceEngine(): AttentionGovernanceEngine = governance

    suspend fun submit(
        draft: ProactiveProposalDraft,
        allowHeadsUpNotification: Boolean = true,
    ): ProactiveSubmitResult = withContext(Dispatchers.IO) {
        submitMutex.withLock {
            val now = clock()
            val rawKey = draft.dedupKey.trim().ifBlank { "auto:${draft.category.name}:${draft.title.hashCode()}" }
            val dedup = proposalDedupKey(rawKey)
            if (!draft.hasValidPayload()) {
                return@withLock ProactiveSubmitResult(null, ProactiveDeliveryMode.SUPPRESSED, "invalid_action_payload")
            }
            expireAndLearn(now)
            val decision = governance.evaluate(
                category = draft.category,
                urgency = draft.urgency,
                dedupKey = dedup,
                sourcePackage = draft.sourcePackage,
                cooldownMs = draft.cooldownMs,
                nowMs = now,
            )
            if (decision.deliveryMode == ProactiveDeliveryMode.SUPPRESSED) {
                return@withLock ProactiveSubmitResult(null, decision.deliveryMode, decision.reason)
            }

            val existing = proposalDao().latestByDedupKey(dedup)
                // Older builds stored the first 180 characters of long keys.
                ?: if (dedup != rawKey) proposalDao().latestByDedupKey(rawKey.take(MAX_KEY_LENGTH)) else null
            if (existing != null) {
                val withinCooldown = draft.cooldownMs > 0L && now - existing.createdAt in 0L until draft.cooldownMs
                val stillPending = (existing.status == ProactiveProposalStatus.PENDING.name ||
                    existing.status == ProactiveProposalStatus.SNOOZED.name) &&
                    (existing.expiresAt?.let { it > now } ?: true)
                if (withinCooldown || stillPending) {
                    return@withLock ProactiveSubmitResult(
                        proposal = null,
                        deliveryMode = ProactiveDeliveryMode.SUPPRESSED,
                        reason = "db_dedup_cooldown",
                    )
                }
            }

            if (draft.category != ProactiveProposalCategory.DIGEST) {
                val startOfDayMs = Instant.ofEpochMilli(now)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .atStartOfDay(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
                val todayNonDigest = proposalDao().countNonDigestSince(startOfDayMs)
                val dailyCap = governance.settings().dailyProactiveCap
                if (todayNonDigest >= dailyCap) {
                    return@withLock ProactiveSubmitResult(
                        proposal = null,
                        deliveryMode = ProactiveDeliveryMode.SUPPRESSED,
                        reason = "daily_proactive_cap_reached",
                    )
                }
            }

            val entity = ProactiveProposalEntity(
                id = UUID.randomUUID().toString(),
                dedupKey = dedup,
                category = draft.category.name,
                urgency = draft.urgency.name,
                deliveryMode = decision.deliveryMode.name,
                status = ProactiveProposalStatus.PENDING.name,
                title = draft.title.trim().take(60),
                shortSummary = draft.shortSummary.trim().take(80),
                sourcePackage = draft.sourcePackage?.trim()?.take(160)?.takeIf(String::isNotEmpty),
                actionType = draft.actionType.trim().take(64),
                actionPayloadJson = draft.actionPayloadJson,
                createdAt = now,
                snoozeUntil = null,
                expiresAt = if (draft.ttlMs > 0L) now + draft.ttlMs else null,
            )
            proposalDao().insert(entity)
            governance.recordEmitted(
                dedupKey = dedup,
                deliveryMode = decision.deliveryMode,
                nowMs = now,
                countTowardHeadsUpBudget = draft.category != ProactiveProposalCategory.DIGEST,
            )

            if (decision.deliveryMode == ProactiveDeliveryMode.HEADS_UP && allowHeadsUpNotification) {
                val summaryText = entity.shortSummary.ifBlank { entity.title }
                if (headsUpNotifier(appContext, "proactive:${entity.id}", entity.title, summaryText)) {
                    governance.setNotified(entity.id, true)
                }
            }
            ProactiveSubmitResult(entity, decision.deliveryMode, decision.reason)
        }
    }

    fun observeActive(): Flow<List<ProactiveProposalEntity>> =
        proposalDao().observePendingOrSnoozed().map { rows ->
            val now = clock()
            rows.filter { row ->
                val notExpired = row.expiresAt?.let { it > now } ?: true
                val awake = row.status == ProactiveProposalStatus.PENDING.name ||
                    (row.status == ProactiveProposalStatus.SNOOZED.name && (row.snoozeUntil?.let { it <= now } ?: true))
                notExpired && awake
            }
        }

    fun observeDigestHistory(limit: Int = 100, offset: Int = 0): Flow<List<ProactiveProposalEntity>> =
        proposalDao().observeDigestHistory(limit.coerceIn(1, 100), offset.coerceAtLeast(0))

    fun digestHistoryRows(active: List<String>, limit: Int, offset: Int) =
        proposalDao().digestHistoryRows(active, limit.coerceIn(1, 30), offset.coerceAtLeast(0))

    fun digestHistoryCount(active: List<String>) = proposalDao().digestHistoryCount(active)

    /** Only an actually posted, unanswered reminder counts as ignored. Keep the card in history. */
    protected suspend fun expireAndLearn(now: Long): Int = expiryMutex.withLock {
        val dao = proposalDao()
        var count = 0
        do {
            val rows = dao.expiredBatch(now)
            for (row in rows) {
                if (dao.expireIfCurrent(row.id, row.status, now) != 1) continue
                count++
                if (!governance.wasNotified(row.id)) continue
                governance.setNotified(row.id, false)
                if (row.parsedStatus() == ProactiveProposalStatus.PENDING &&
                    row.parsedDeliveryMode() == ProactiveDeliveryMode.HEADS_UP
                ) governance.recordDismissed(row.parsedCategory(), row.sourcePackage)
            }
        } while (rows.size == 64)
        count
    }

    internal suspend fun mostRecentDigest() = proposalDao().latestDigest(ProactiveActions.ACTION_OPEN_DIGEST)

    suspend fun listActive(limit: Int = 50): List<ProactiveProposalEntity> = withContext(Dispatchers.IO) {
        val now = clock()
        expireAndLearn(now)
        proposalDao().activeNow(now, limit)
    }

    suspend fun listRecent(limit: Int = 50): List<ProactiveProposalEntity> = withContext(Dispatchers.IO) {
        proposalDao().recentAll(limit)
    }

    internal suspend fun latestDigest(key: String): ProactiveProposalEntity? =
        proposalDao().latestByDedupKey(key)?.takeIf {
            it.category == ProactiveProposalCategory.DIGEST.name && it.actionType == ProactiveActions.ACTION_OPEN_DIGEST
        }

    suspend fun getById(id: String): ProactiveProposalEntity? = withContext(Dispatchers.IO) {
        proposalDao().getById(id)
    }

    private companion object {
        val submitMutex = Mutex()
        val expiryMutex = Mutex()
    }
}
