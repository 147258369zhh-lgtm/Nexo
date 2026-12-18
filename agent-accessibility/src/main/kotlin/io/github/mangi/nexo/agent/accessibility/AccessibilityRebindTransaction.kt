package io.github.mangi.nexo.agent.accessibility

data class AccessibilitySettingsSnapshot(val enabled: Boolean, val services: String)

interface AccessibilitySettingsAccess {
    fun read(): AccessibilitySettingsSnapshot
    fun writeServices(value: String)
    fun writeMasterEnabled(enabled: Boolean) {}
}

enum class AccessibilityRebindOutcome { REQUESTED, NOT_CONFIGURED, MANUAL_REQUIRED, CANCELLED, FAILED, UNCONFIRMED }

/**
 * 重绑或恢复已经由用户授权的无障碍目标。支持单服务重绑（临时清空 -> 短暂等待 -> 写回组件与总开关），
 * 以及在 ColorOS 静默摘除服务时基于持久化 `userAuthorized` 标记写回恢复。
 * 恢复阶段重新读取列表，保留期间新增的其他无障碍服务。
 */
class AccessibilityRebindTransaction(
    private val settings: AccessibilitySettingsAccess,
    private val target: String,
    private val allowed: () -> Boolean,
    private val beginMutation: () -> Boolean,
    private val completeMutation: () -> Boolean,
    private val pause: () -> Unit,
    private val restoreAllowed: () -> Boolean = allowed,
    private val userAuthorized: () -> Boolean = { false },
) {
    fun execute(): AccessibilityRebindOutcome {
        var removed = false
        var journaled = false
        var restored = false
        var journalCleared = true
        var reassertMasterSwitch = false
        return try {
            if (!allowed()) return AccessibilityRebindOutcome.CANCELLED
            val before = settings.read()
            val configuredBefore = before.enabled && contains(before.services)
            if (!configuredBefore && !userAuthorized()) return AccessibilityRebindOutcome.NOT_CONFIGURED
            if (!beginMutation()) return AccessibilityRebindOutcome.CANCELLED
            journaled = true
            journalCleared = false
            // 记录恢复标记之后再次读取，不能用早先缓存覆盖新配置。
            val latest = settings.read()
            if (!allowed()) return AccessibilityRebindOutcome.CANCELLED
            val configuredLatest = latest.enabled && contains(latest.services)
            if (!configuredLatest) {
                if (!userAuthorized()) return AccessibilityRebindOutcome.NOT_CONFIGURED
                removed = true
                reassertMasterSwitch = true
                restored = restore(reassertMasterSwitch = true)
                return if (restored) AccessibilityRebindOutcome.REQUESTED else AccessibilityRebindOutcome.CANCELLED
            }
            val singleService = !hasOtherService(latest.services)
            reassertMasterSwitch = singleService || userAuthorized()
            removed = true // 即使写入抛错也可能已经生效，finally 必须核对实际状态。
            settings.writeServices(entries(latest.services).filterNot(::matches).joinToString(":"))
            pause()
            restored = restore(reassertMasterSwitch = reassertMasterSwitch)
            if (restored) AccessibilityRebindOutcome.REQUESTED else AccessibilityRebindOutcome.CANCELLED
        } catch (_: Exception) {
            AccessibilityRebindOutcome.FAILED
        } finally {
            // 业务取消不代表可以把服务遗留在临时关闭状态；只在授权仍有效时合并恢复。
            if (journaled) {
                val settled = runCatching {
                    if (!removed || restored) true else restore(reassertMasterSwitch = reassertMasterSwitch)
                }.getOrDefault(false)
                if (settled) journalCleared = runCatching { completeMutation() }.getOrDefault(false)
            }
        }.let { result ->
            if (!journalCleared || (removed && runCatching(restoreAllowed).getOrDefault(false) &&
                !runCatching {
                    val snapshot = settings.read()
                    contains(snapshot.services) && (!reassertMasterSwitch || snapshot.enabled)
                }.getOrDefault(false)
            )) {
                AccessibilityRebindOutcome.UNCONFIRMED
            } else result
        }
    }

    private fun restore(reassertMasterSwitch: Boolean): Boolean {
        if (!restoreAllowed()) return false
        val current = settings.read()
        // 多服务场景且未显式允许重申总开关时，总开关被用户关闭则不擅自打开。
        if (!current.enabled && !reassertMasterSwitch) return false
        if (!restoreAllowed()) return false
        if (!contains(current.services)) {
            settings.writeServices((entries(current.services) + target).joinToString(":"))
        }
        val afterServices = settings.read()
        if (!afterServices.enabled && reassertMasterSwitch) {
            settings.writeMasterEnabled(true)
        }
        val verified = settings.read()
        return verified.enabled && contains(verified.services)
    }

    private fun contains(value: String) = entries(value).any(::matches)
    private fun hasOtherService(value: String) = entries(value).any { !matches(it) }
    private fun matches(value: String) = componentIdentity(value) == componentIdentity(target)

    private fun entries(value: String) = value.split(':').map(String::trim).filter(String::isNotEmpty)

    private fun componentIdentity(value: String): String {
        val packageName = value.substringBefore('/')
        val className = value.substringAfter('/', "")
        return packageName + "/" + if (className.startsWith('.')) packageName + className else className
    }
}

/** Persisted fields deliberately contain wall time and boot identity, never process-local elapsed time. */
data class AccessibilityRecoveryBudgetRecord(
    val attempts: Int = 0,
    val lastAttemptAtEpochMs: Long? = null,
    val lastAttemptBootCount: Int? = null,
)

interface AccessibilityRecoveryBudgetStore {
    fun load(): AccessibilityRecoveryBudgetRecord
    fun save(record: AccessibilityRecoveryBudgetRecord): Boolean
}

/** Pure persistence adapter so durability and corrupt-value behavior can be tested without Android. */
class MapAccessibilityRecoveryBudgetStore(
    var values: MutableMap<String, Any?> = mutableMapOf(),
    var writesSucceed: Boolean = true,
) : AccessibilityRecoveryBudgetStore {
    override fun load() = AccessibilityRecoveryBudgetRecord(
        attempts = (values[KEY_ATTEMPTS] as? Number)?.toLong()?.let { stored ->
            if (stored !in 0L..MAX_STORED_ATTEMPTS.toLong()) MAX_STORED_ATTEMPTS else stored.toInt()
        } ?: if (values.containsKey(KEY_ATTEMPTS)) MAX_STORED_ATTEMPTS else 0,
        lastAttemptAtEpochMs = (values[KEY_ATTEMPT_AT_EPOCH_MS] as? Number)?.toLong(),
        lastAttemptBootCount = (values[KEY_ATTEMPT_BOOT_COUNT] as? Number)?.toInt()?.takeIf { it >= 0 },
    )

    override fun save(record: AccessibilityRecoveryBudgetRecord): Boolean {
        if (!writesSucceed) return false
        values = mutableMapOf<String, Any?>().apply {
            put(KEY_ATTEMPTS, record.attempts)
            record.lastAttemptAtEpochMs?.let { put(KEY_ATTEMPT_AT_EPOCH_MS, it) }
            record.lastAttemptBootCount?.let { put(KEY_ATTEMPT_BOOT_COUNT, it) }
        }
        return true
    }

    companion object {
        const val MAX_STORED_ATTEMPTS = 6
        const val KEY_ATTEMPTS = "recovery_attempts"
        const val KEY_ATTEMPT_AT_EPOCH_MS = "recovery_attempt_at_epoch_ms"
        const val KEY_ATTEMPT_BOOT_COUNT = "recovery_attempt_boot_count"
    }
}

private class MemoryAccessibilityRecoveryBudgetStore(
    private var record: AccessibilityRecoveryBudgetRecord = AccessibilityRecoveryBudgetRecord(),
) : AccessibilityRecoveryBudgetStore {
    override fun load() = record
    override fun save(record: AccessibilityRecoveryBudgetRecord): Boolean {
        this.record = record
        return true
    }
}

/**
 * 有界冷却退避（0s -> 5s -> 20s -> 60s -> 180s -> 300s 封顶），不再在第 3 次后永久锁死。
 * 亮屏解锁、前台回到应用、GUI 工具调用或稳定连接 1 分钟后自动重置退避计数。
 */
class AccessibilityRecoveryBudget(
    private val store: AccessibilityRecoveryBudgetStore = MemoryAccessibilityRecoveryBudgetStore(),
) {
    private var record = sanitize(store.load())
    private var lastStableConnectionAt: Long? = null
    private var lastStableBootCount: Int? = null

    @Synchronized
    fun recordConnection(
        connectedAt: Long?,
        disconnectedAt: Long?,
        now: Long,
        connected: Boolean,
        bootCount: Int? = 0,
    ) {
        val since = connectedAt ?: return
        val until = if (connected) now else disconnectedAt ?: return
        if ((since != lastStableConnectionAt || bootCount != lastStableBootCount) && until - since >= STABLE_MS) {
            if (reset()) {
                lastStableConnectionAt = since
                lastStableBootCount = bootCount
            }
        }
    }

    @Synchronized
    fun acquire(nowEpochMs: Long, bootCount: Int? = 0): Long? {
        val wait = cooldownRemaining(nowEpochMs, bootCount, record.attempts)
        if (wait > 0L) return wait
        val next = record.copy(
            attempts = (record.attempts + 1).coerceAtMost(DELAYS.size),
            lastAttemptAtEpochMs = nowEpochMs,
            lastAttemptBootCount = bootCount.takeIf { nowEpochMs > 0L },
        )
        // Fail closed if the attempt cannot be durably recorded.
        if (!store.save(next)) return null
        record = next
        return 0L
    }

    @Synchronized
    fun reset(): Boolean {
        lastStableConnectionAt = null
        lastStableBootCount = null
        return resetRecord()
    }

    private fun resetRecord(): Boolean {
        val cleared = AccessibilityRecoveryBudgetRecord()
        if (!store.save(cleared)) return false
        record = cleared
        return true
    }

    private fun cooldownRemaining(nowEpochMs: Long, bootCount: Int?, attempts: Int): Long {
        if (attempts <= 0) return 0L
        val delay = DELAYS[attempts.coerceAtMost(DELAYS.lastIndex)]
        val attemptedAt = record.lastAttemptAtEpochMs
        if (attemptedAt == null) {
            // Corrupt/incomplete record: charge a conservative bounded delay rather than locking forever.
            if (nowEpochMs > 0L && bootCount != null) {
                val rebased = record.copy(lastAttemptAtEpochMs = nowEpochMs, lastAttemptBootCount = bootCount)
                if (store.save(rebased)) record = rebased
            }
            return delay
        }
        val attemptedBoot = record.lastAttemptBootCount
        if (nowEpochMs > 0L && bootCount != null && (attemptedBoot == null || attemptedBoot != bootCount || nowEpochMs < attemptedAt)) {
            val rebased = record.copy(lastAttemptAtEpochMs = nowEpochMs, lastAttemptBootCount = bootCount)
            if (store.save(rebased)) record = rebased
            return delay
        }
        if (nowEpochMs <= 0L || nowEpochMs < attemptedAt) return delay
        if (attemptedBoot != null && bootCount == null) return delay
        return (delay - (nowEpochMs - attemptedAt)).coerceAtLeast(0L)
    }

    private fun sanitize(value: AccessibilityRecoveryBudgetRecord): AccessibilityRecoveryBudgetRecord {
        val attempts = if (value.attempts < 0) DELAYS.size else value.attempts.coerceAtMost(DELAYS.size)
        val hasTimestamp = (value.lastAttemptAtEpochMs ?: 0L) > 0L && (value.lastAttemptBootCount ?: -1) >= 0
        if (!hasTimestamp) return AccessibilityRecoveryBudgetRecord(attempts = attempts)
        if (attempts == 0) return AccessibilityRecoveryBudgetRecord()
        return AccessibilityRecoveryBudgetRecord(
            attempts = attempts,
            lastAttemptAtEpochMs = value.lastAttemptAtEpochMs.takeIf { hasTimestamp },
            lastAttemptBootCount = value.lastAttemptBootCount.takeIf { hasTimestamp },
        )
    }

    companion object {
        const val STABLE_MS = 60_000L
        val DELAYS = longArrayOf(0L, 5_000L, 20_000L, 60_000L, 180_000L, 300_000L)
        const val MAX_ATTEMPT_TIER = 6
    }
}
