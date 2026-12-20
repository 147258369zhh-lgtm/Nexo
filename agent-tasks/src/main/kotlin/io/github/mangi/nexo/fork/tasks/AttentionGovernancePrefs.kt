package io.github.mangi.nexo.fork.tasks

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class DigestDeliveryChannel(
    val label: String,
    val summary: String,
) {
    NOTIFICATION_AND_CHAT("通知 + 写入晨晚报对话", "推送系统通知并同步写入专属晨晚报对话"),
    NOTIFICATION_ONLY("仅系统通知", "推送系统通知并在主动助手箱保留卡片"),
    CHAT_ONLY("仅写入晨晚报对话", "静默写入专属晨晚报对话，不弹出系统通知"),
    CARD_ONLY("仅主动助手箱", "仅在主动助手箱展示卡片，不弹出通知");

    val sendsNotification: Boolean
        get() = this == NOTIFICATION_AND_CHAT || this == NOTIFICATION_ONLY

    val writesToDigestChat: Boolean
        get() = this == NOTIFICATION_AND_CHAT || this == CHAT_ONLY

    companion object {
        fun fromWire(raw: String?): DigestDeliveryChannel =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: NOTIFICATION_AND_CHAT
    }
}

data class ProactiveLastRunHealth(
    val status: String,
    val reason: String,
    val timestampMs: Long,
)

data class ProactiveGovernanceSettings(
    val enabled: Boolean = true,
    val quietHoursEnabled: Boolean = true,
    val quietStartMinute: Int = DEFAULT_QUIET_START_MINUTE,
    val quietEndMinute: Int = DEFAULT_QUIET_END_MINUTE,
    val maxHeadsUpPerHour: Int = DEFAULT_MAX_HEADS_UP_PER_HOUR,
    val maxHeadsUpPerDay: Int = DEFAULT_MAX_HEADS_UP_PER_DAY,
    val morningDigestEnabled: Boolean = true,
    val morningDigestMinute: Int = DEFAULT_MORNING_DIGEST_MINUTE,
    val eveningDigestEnabled: Boolean = true,
    val eveningDigestMinute: Int = DEFAULT_EVENING_DIGEST_MINUTE,
    val screenshotObserverEnabled: Boolean = false,
    val upcomingContextEnabled: Boolean = true,
    val notificationClassifierEnabled: Boolean = true,
    val commitmentFollowUpEnabled: Boolean = true,
    val statusAlertEnabled: Boolean = true,
    val routineInferenceEnabled: Boolean = false,
    val proactiveCheckInEnabled: Boolean = false,
    val dailyProactiveCap: Int = DEFAULT_DAILY_PROACTIVE_CAP,
    val digestDeliveryChannel: DigestDeliveryChannel = DigestDeliveryChannel.NOTIFICATION_AND_CHAT,
    val customDigestTopics: List<String> = emptyList(),
) {
    fun quietWindowLabel(): String = if (!quietHoursEnabled) {
        "已关闭"
    } else {
        "${formatMinute(quietStartMinute)}-${formatMinute(quietEndMinute)}"
    }

    companion object {
        const val DEFAULT_QUIET_START_MINUTE = 23 * 60
        const val DEFAULT_QUIET_END_MINUTE = 7 * 60 + 30
        const val DEFAULT_MAX_HEADS_UP_PER_HOUR = 2
        const val DEFAULT_MAX_HEADS_UP_PER_DAY = 8
        const val DEFAULT_MORNING_DIGEST_MINUTE = 8 * 60
        const val DEFAULT_EVENING_DIGEST_MINUTE = 21 * 60 + 30
        const val DEFAULT_DAILY_PROACTIVE_CAP = 3
        const val MAX_CUSTOM_DIGEST_TOPICS = 10
        const val MAX_CUSTOM_DIGEST_TOPIC_CHARS = 120
        val DAILY_PROACTIVE_CAP_OPTIONS = listOf(2, 3, 5, 8)

        fun sanitizeCustomTopic(raw: String): String =
            raw.replace(Regex("[\\r\\n\\t]+"), " ")
                .replace(Regex("\\s{2,}"), " ")
                .trim()
                .take(MAX_CUSTOM_DIGEST_TOPIC_CHARS)

        fun sanitizeCustomTopics(topics: List<String>): List<String> {
            val seen = linkedSetOf<String>()
            val out = mutableListOf<String>()
            for (raw in topics) {
                val clean = sanitizeCustomTopic(raw)
                if (clean.isEmpty()) continue
                if (seen.add(clean.lowercase())) {
                    out += clean
                    if (out.size >= MAX_CUSTOM_DIGEST_TOPICS) break
                }
            }
            return out
        }

        fun formatMinute(minuteOfDay: Int): String {
            val normalized = ((minuteOfDay % 1440) + 1440) % 1440
            return "%02d:%02d".format(normalized / 60, normalized % 60)
        }
    }
}

/**
 * SharedPreferences-backed persistence for proactive attention governance,
 * rate-limit windows, dedup cooldowns, and dismissal learning state.
 * Kept strictly inside `fork/tasks/` and never exposed directly to UI composables.
 */
class AttentionGovernancePrefs(context: Context) {
    private val appContext = context.applicationContext ?: context
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun readSettings(): ProactiveGovernanceSettings = synchronized(stateLock) {
        ProactiveGovernanceSettings(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            quietHoursEnabled = prefs.getBoolean(KEY_QUIET_ENABLED, true),
            quietStartMinute = prefs.getInt(
                KEY_QUIET_START_MIN,
                ProactiveGovernanceSettings.DEFAULT_QUIET_START_MINUTE,
            ).coerceIn(0, 1439),
            quietEndMinute = prefs.getInt(
                KEY_QUIET_END_MIN,
                ProactiveGovernanceSettings.DEFAULT_QUIET_END_MINUTE,
            ).coerceIn(0, 1439),
            maxHeadsUpPerHour = prefs.getInt(
                KEY_MAX_HOUR,
                ProactiveGovernanceSettings.DEFAULT_MAX_HEADS_UP_PER_HOUR,
            ).coerceIn(0, 20),
            maxHeadsUpPerDay = prefs.getInt(
                KEY_MAX_DAY,
                ProactiveGovernanceSettings.DEFAULT_MAX_HEADS_UP_PER_DAY,
            ).coerceIn(0, 60),
            morningDigestEnabled = prefs.getBoolean(KEY_MORNING_DIGEST, true),
            morningDigestMinute = prefs.getInt(
                KEY_MORNING_MIN,
                ProactiveGovernanceSettings.DEFAULT_MORNING_DIGEST_MINUTE,
            ).coerceIn(0, 1439),
            eveningDigestEnabled = prefs.getBoolean(KEY_EVENING_DIGEST, true),
            eveningDigestMinute = prefs.getInt(
                KEY_EVENING_MIN,
                ProactiveGovernanceSettings.DEFAULT_EVENING_DIGEST_MINUTE,
            ).coerceIn(0, 1439),
            screenshotObserverEnabled = false,
            upcomingContextEnabled = prefs.getBoolean(KEY_UPCOMING_CONTEXT, true),
            notificationClassifierEnabled = prefs.getBoolean(KEY_NOTIFICATION_CLASSIFIER, true),
            commitmentFollowUpEnabled = prefs.getBoolean(KEY_COMMITMENT_FOLLOW_UP, true),
            statusAlertEnabled = prefs.getBoolean(KEY_STATUS_ALERT, true),
            routineInferenceEnabled = prefs.getBoolean(KEY_ROUTINE_INFERENCE, false),
            proactiveCheckInEnabled = prefs.getBoolean(KEY_PROACTIVE_CHECK_IN, false),
            dailyProactiveCap = prefs.getInt(
                KEY_DAILY_PROACTIVE_CAP,
                ProactiveGovernanceSettings.DEFAULT_DAILY_PROACTIVE_CAP,
            ).coerceIn(1, 20),
            digestDeliveryChannel = DigestDeliveryChannel.fromWire(
                prefs.getString(KEY_DIGEST_DELIVERY_CHANNEL, null),
            ),
            customDigestTopics = ProactiveGovernanceSettings.sanitizeCustomTopics(
                parseStringArray(prefs.getString(KEY_CUSTOM_DIGEST_TOPICS, null)),
            ),
        )
    }

    fun writeSettings(settings: ProactiveGovernanceSettings): ProactiveGovernanceSettings =
        synchronized(stateLock) {
            val normalized = settings.copy(
                quietStartMinute = settings.quietStartMinute.coerceIn(0, 1439),
                quietEndMinute = settings.quietEndMinute.coerceIn(0, 1439),
                maxHeadsUpPerHour = settings.maxHeadsUpPerHour.coerceIn(0, 20),
                maxHeadsUpPerDay = settings.maxHeadsUpPerDay.coerceIn(0, 60),
                morningDigestMinute = settings.morningDigestMinute.coerceIn(0, 1439),
                eveningDigestMinute = settings.eveningDigestMinute.coerceIn(0, 1439),
                screenshotObserverEnabled = false,
                dailyProactiveCap = settings.dailyProactiveCap.coerceIn(1, 20),
                customDigestTopics = ProactiveGovernanceSettings.sanitizeCustomTopics(settings.customDigestTopics),
            )
            prefs.edit()
                .putBoolean(KEY_ENABLED, normalized.enabled)
                .putBoolean(KEY_QUIET_ENABLED, normalized.quietHoursEnabled)
                .putInt(KEY_QUIET_START_MIN, normalized.quietStartMinute)
                .putInt(KEY_QUIET_END_MIN, normalized.quietEndMinute)
                .putInt(KEY_MAX_HOUR, normalized.maxHeadsUpPerHour)
                .putInt(KEY_MAX_DAY, normalized.maxHeadsUpPerDay)
                .putBoolean(KEY_MORNING_DIGEST, normalized.morningDigestEnabled)
                .putInt(KEY_MORNING_MIN, normalized.morningDigestMinute)
                .putBoolean(KEY_EVENING_DIGEST, normalized.eveningDigestEnabled)
                .putInt(KEY_EVENING_MIN, normalized.eveningDigestMinute)
                .putBoolean(KEY_SCREENSHOT_OBSERVER, false)
                .putBoolean(KEY_UPCOMING_CONTEXT, normalized.upcomingContextEnabled)
                .putBoolean(KEY_NOTIFICATION_CLASSIFIER, normalized.notificationClassifierEnabled)
                .putBoolean(KEY_COMMITMENT_FOLLOW_UP, normalized.commitmentFollowUpEnabled)
                .putBoolean(KEY_STATUS_ALERT, normalized.statusAlertEnabled)
                .putBoolean(KEY_ROUTINE_INFERENCE, normalized.routineInferenceEnabled)
                .putBoolean(KEY_PROACTIVE_CHECK_IN, normalized.proactiveCheckInEnabled)
                .putInt(KEY_DAILY_PROACTIVE_CAP, normalized.dailyProactiveCap)
                .putString(KEY_DIGEST_DELIVERY_CHANNEL, normalized.digestDeliveryChannel.name)
                .putString(KEY_CUSTOM_DIGEST_TOPICS, JSONArray(normalized.customDigestTopics).toString())
                .apply()
            cachedEnabled = normalized.enabled
            cachedNotificationClassifierEnabled = normalized.notificationClassifierEnabled
            sharedSettingsFlow.value = normalized
            normalized
        }

    fun setDigestDeliveryChannel(channel: DigestDeliveryChannel): ProactiveGovernanceSettings =
        writeSettings(readSettings().copy(digestDeliveryChannel = channel))

    fun setCustomDigestTopics(topics: List<String>): ProactiveGovernanceSettings =
        writeSettings(readSettings().copy(customDigestTopics = topics))

    fun addCustomDigestTopic(topic: String): ProactiveGovernanceSettings {
        val clean = ProactiveGovernanceSettings.sanitizeCustomTopic(topic)
        if (clean.isEmpty()) return readSettings()
        val current = readSettings()
        return writeSettings(current.copy(customDigestTopics = current.customDigestTopics + clean))
    }

    fun removeCustomDigestTopic(topic: String): ProactiveGovernanceSettings {
        val clean = ProactiveGovernanceSettings.sanitizeCustomTopic(topic)
        val current = readSettings()
        val updated = current.customDigestTopics.filterNot { it.equals(clean, ignoreCase = true) }
        return writeSettings(current.copy(customDigestTopics = updated))
    }

    fun readHeadsUpTimestamps(minTimestampMs: Long): List<Long> = synchronized(stateLock) {
        parseLongArray(prefs.getString(KEY_HEADS_UP_LOG, null)).filter { it >= minTimestampMs }
    }

    fun recordHeadsUpTimestamp(nowMs: Long, minRetainMs: Long) = synchronized(stateLock) {
        val kept = parseLongArray(prefs.getString(KEY_HEADS_UP_LOG, null))
            .filter { it >= minRetainMs }
            .toMutableList()
        kept += nowMs
        val bounded = if (kept.size > MAX_LOG_ENTRIES) kept.takeLast(MAX_LOG_ENTRIES) else kept
        prefs.edit().putString(KEY_HEADS_UP_LOG, JSONArray(bounded).toString()).apply()
    }

    fun lastEmittedAt(dedupKey: String): Long? = synchronized(stateLock) {
        val obj = parseJsonObject(prefs.getString(KEY_DEDUP_COOLDOWNS, null))
        if (obj.has(dedupKey)) obj.optLong(dedupKey, -1L).takeIf { it >= 0L } else null
    }

    fun recordDedupEmitted(dedupKey: String, nowMs: Long) = synchronized(stateLock) {
        val map = linkedMapOf<String, Long>()
        val obj = parseJsonObject(prefs.getString(KEY_DEDUP_COOLDOWNS, null))
        obj.keys().forEach { k ->
            val v = obj.optLong(k, -1L)
            if (v >= 0L) map[k] = v
        }
        map[dedupKey] = nowMs
        val trimmed = if (map.size > MAX_COOLDOWN_KEYS) {
            map.entries.sortedByDescending { it.value }.take(MAX_COOLDOWN_KEYS)
        } else {
            map.entries.toList()
        }
        val out = JSONObject()
        trimmed.forEach { (k, v) -> out.put(k, v) }
        prefs.edit().putString(KEY_DEDUP_COOLDOWNS, out.toString()).apply()
    }

    fun dismissalStreak(key: String): Int = synchronized(stateLock) {
        parseJsonObject(prefs.getString(KEY_DISMISSAL_STREAKS, null)).optInt(key, 0)
    }

    fun setDismissalStreak(key: String, streak: Int) = synchronized(stateLock) {
        val obj = parseJsonObject(prefs.getString(KEY_DISMISSAL_STREAKS, null))
        if (streak <= 0) obj.remove(key) else obj.put(key, streak)
        prefs.edit().putString(KEY_DISMISSAL_STREAKS, obj.toString()).apply()
    }

    fun demotedKeys(): Set<String> = synchronized(stateLock) {
        val arr = parseStringArray(prefs.getString(KEY_DEMOTED_KEYS, null))
        arr.toSet()
    }

    fun setDemoted(key: String, demoted: Boolean) = synchronized(stateLock) {
        val set = parseStringArray(prefs.getString(KEY_DEMOTED_KEYS, null)).toMutableSet()
        if (demoted) set += key else set -= key
        prefs.edit().putString(KEY_DEMOTED_KEYS, JSONArray(set.sorted()).toString()).apply()
        sharedDemotedFlow.value = set.toSet()
    }

    fun clearDemotionsForPrefix(prefix: String) = synchronized(stateLock) {
        val set = parseStringArray(prefs.getString(KEY_DEMOTED_KEYS, null))
            .filterNot { it.startsWith(prefix) }
            .toSortedSet()
        val streaks = parseJsonObject(prefs.getString(KEY_DISMISSAL_STREAKS, null))
        val matchingStreakKeys = buildList {
            streaks.keys().forEach { key ->
                if (key.startsWith(prefix)) add(key)
            }
        }
        matchingStreakKeys.forEach(streaks::remove)
        prefs.edit()
            .putString(KEY_DEMOTED_KEYS, JSONArray(set.toList()).toString())
            .putString(KEY_DISMISSAL_STREAKS, streaks.toString())
            .apply()
        sharedDemotedFlow.value = set.toSet()
    }

    fun clearAllDemotions() = synchronized(stateLock) {
        prefs.edit()
            .remove(KEY_DISMISSAL_STREAKS)
            .remove(KEY_DEMOTED_KEYS)
            .apply()
        sharedDemotedFlow.value = emptySet()
    }

    fun readLastRunHealth(): ProactiveLastRunHealth? = synchronized(stateLock) {
        val status = prefs.getString(KEY_LAST_RUN_STATUS, null)?.takeIf(String::isNotBlank) ?: return null
        val reason = prefs.getString(KEY_LAST_RUN_REASON, "").orEmpty()
        val at = prefs.getLong(KEY_LAST_RUN_AT, 0L)
        ProactiveLastRunHealth(status = status, reason = reason, timestampMs = at)
    }

    fun recordLastRunHealth(status: String, reason: String, timestampMs: Long) = synchronized(stateLock) {
        val health = ProactiveLastRunHealth(
            status = status.take(32),
            reason = reason.take(160),
            timestampMs = timestampMs,
        )
        prefs.edit()
            .putString(KEY_LAST_RUN_STATUS, health.status)
            .putString(KEY_LAST_RUN_REASON, health.reason)
            .putLong(KEY_LAST_RUN_AT, health.timestampMs)
            .apply()
        sharedLastRunHealthFlow.value = health
    }

    internal fun wasNotified(id: String): Boolean = synchronized(stateLock) {
        prefs.getBoolean("posted_$id", false)
    }

    internal fun setNotified(id: String, posted: Boolean) = synchronized(stateLock) {
        val editor = prefs.edit()
        if (posted) editor.putBoolean("posted_$id", true) else editor.remove("posted_$id")
        editor.apply()
    }

    fun lastDigestDay(periodKey: String): String? = synchronized(stateLock) {
        prefs.getString("digest_day_$periodKey", null)
    }

    fun markDigestDay(periodKey: String, dayIso: String) = synchronized(stateLock) {
        prefs.edit().putString("digest_day_$periodKey", dayIso).apply()
    }

    fun lastRoutineScanAt(): Long = synchronized(stateLock) {
        prefs.getLong(KEY_LAST_ROUTINE_SCAN, 0L)
    }

    fun markRoutineScanAt(nowMs: Long) = synchronized(stateLock) {
        prefs.edit().putLong(KEY_LAST_ROUTINE_SCAN, nowMs).apply()
    }

    fun lastCheckInAt(): Long = synchronized(stateLock) {
        prefs.getLong(KEY_LAST_CHECK_IN_AT, 0L)
    }

    fun markCheckInAt(nowMs: Long) = synchronized(stateLock) {
        prefs.edit().putLong(KEY_LAST_CHECK_IN_AT, nowMs).apply()
    }

    fun clearForTests() = synchronized(stateLock) {
        prefs.edit().clear().commit()
        cachedEnabled = null
        cachedNotificationClassifierEnabled = null
        sharedSettingsFlow.value = ProactiveGovernanceSettings()
        sharedDemotedFlow.value = emptySet()
        sharedLastRunHealthFlow.value = null
    }

    private fun parseLongArray(raw: String?): List<Long> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.optLong(it, -1L) }.filter { it >= 0L }
        }.getOrDefault(emptyList())
    }

    private fun parseStringArray(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { arr.optString(it) }.filter(String::isNotBlank)
        }.getOrDefault(emptyList())
    }

    private fun parseJsonObject(raw: String?): JSONObject {
        if (raw.isNullOrBlank()) return JSONObject()
        return runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
    }

    companion object {
        const val PREFS_NAME = "nexo_proactive_governance"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_QUIET_ENABLED = "quiet_hours_enabled"
        private const val KEY_QUIET_START_MIN = "quiet_start_min"
        private const val KEY_QUIET_END_MIN = "quiet_end_min"
        private const val KEY_MAX_HOUR = "max_heads_up_hour"
        private const val KEY_MAX_DAY = "max_heads_up_day"
        private const val KEY_MORNING_DIGEST = "morning_digest_enabled"
        private const val KEY_MORNING_MIN = "morning_digest_min"
        private const val KEY_EVENING_DIGEST = "evening_digest_enabled"
        private const val KEY_EVENING_MIN = "evening_digest_min"
        private const val KEY_SCREENSHOT_OBSERVER = "screenshot_observer_enabled"
        private const val KEY_UPCOMING_CONTEXT = "upcoming_context_enabled"
        private const val KEY_NOTIFICATION_CLASSIFIER = "notification_classifier_enabled"
        private const val KEY_COMMITMENT_FOLLOW_UP = "commitment_follow_up_enabled"
        private const val KEY_STATUS_ALERT = "status_alert_enabled"
        private const val KEY_ROUTINE_INFERENCE = "routine_inference_enabled"
        private const val KEY_PROACTIVE_CHECK_IN = "proactive_check_in_enabled"
        private const val KEY_DAILY_PROACTIVE_CAP = "daily_proactive_cap"
        private const val KEY_DIGEST_DELIVERY_CHANNEL = "digest_delivery_channel"
        private const val KEY_CUSTOM_DIGEST_TOPICS = "custom_digest_topics"
        private const val KEY_LAST_CHECK_IN_AT = "last_check_in_at_ms"
        private const val KEY_HEADS_UP_LOG = "heads_up_timestamps"
        private const val KEY_DEDUP_COOLDOWNS = "dedup_cooldowns"
        private const val KEY_DISMISSAL_STREAKS = "dismissal_streaks"
        private const val KEY_DEMOTED_KEYS = "demoted_keys"
        private const val KEY_LAST_ROUTINE_SCAN = "last_routine_scan_at"
        private const val KEY_LAST_RUN_STATUS = "last_run_status"
        private const val KEY_LAST_RUN_REASON = "last_run_reason"
        private const val KEY_LAST_RUN_AT = "last_run_at_ms"
        private const val MAX_LOG_ENTRIES = 120
        private const val MAX_COOLDOWN_KEYS = 128

        private val stateLock = Any()

        @Volatile
        private var cachedEnabled: Boolean? = null

        @Volatile
        private var cachedNotificationClassifierEnabled: Boolean? = null

        private val sharedSettingsFlow = MutableStateFlow(ProactiveGovernanceSettings())
        private val sharedDemotedFlow = MutableStateFlow<Set<String>>(emptySet())
        private val sharedLastRunHealthFlow = MutableStateFlow<ProactiveLastRunHealth?>(null)

        fun observeSettings(context: Context): StateFlow<ProactiveGovernanceSettings> {
            val current = AttentionGovernancePrefs(context).readSettings()
            sharedSettingsFlow.value = current
            return sharedSettingsFlow.asStateFlow()
        }

        fun observeDemotedKeys(context: Context): StateFlow<Set<String>> {
            val current = AttentionGovernancePrefs(context).demotedKeys()
            sharedDemotedFlow.value = current
            return sharedDemotedFlow.asStateFlow()
        }

        fun observeLastRunHealth(context: Context): StateFlow<ProactiveLastRunHealth?> {
            val current = AttentionGovernancePrefs(context).readLastRunHealth()
            sharedLastRunHealthFlow.value = current
            return sharedLastRunHealthFlow.asStateFlow()
        }

        fun isEnabledFast(context: Context): Boolean {
            cachedEnabled?.let { return it }
            return AttentionGovernancePrefs(context).readSettings().enabled.also { cachedEnabled = it }
        }

        fun isNotificationClassifierEnabledFast(context: Context): Boolean {
            if (!isEnabledFast(context)) return false
            cachedNotificationClassifierEnabled?.let { return it }
            return AttentionGovernancePrefs(context).readSettings().notificationClassifierEnabled.also {
                cachedNotificationClassifierEnabled = it
            }
        }
    }
}
