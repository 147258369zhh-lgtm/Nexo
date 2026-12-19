package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.MagpieQuotaCard
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection

/**
 * Unified quota / credits / balance model shared across both regular API/relay providers
 * and embedded Magpie multi-account gateway entries.
 */
enum class AccountQuotaKind {
    BALANCE,
    POINTS,
    WINDOW_QUOTA,
    UNLIMITED,
    UNSUPPORTED,
}

data class AccountQuotaSnapshot(
    val id: String,
    val providerId: String,
    val providerName: String,
    val accountLabel: String? = null,
    val kind: AccountQuotaKind = AccountQuotaKind.BALANCE,
    val primaryLabel: String? = null,
    val secondaryLabel: String? = null,
    val usedPercent: Float? = null,
    val lowWarning: Boolean = false,
    val error: String? = null,
    val fetchedAtMs: Long = System.currentTimeMillis(),
    val source: String = "",
    val magpieCard: MagpieQuotaCard? = null,
    val actualKeyCharge: String? = null,
    val balanceCalculated: Boolean = false,
) {
    val hasData: Boolean get() = !primaryLabel.isNullOrBlank() || !secondaryLabel.isNullOrBlank() && error == null
}

object AccountQuotaProjection {
    fun summarizeMagpieCards(cards: List<MagpieQuotaCard>, nowMs: Long = System.currentTimeMillis()): AccountQuotaSnapshot? {
        if (cards.isEmpty()) return null
        val active = cards.filter { it.error.isBlank() }.map { it.toAccountQuotaSnapshot() }
        val activeWithPrimary = active.filter { !it.primaryLabel.isNullOrBlank() }
        val warningCount = active.count { it.lowWarning }
        val missing = cards.size - activeWithPrimary.size
        val primaryText = when {
            cards.size == 1 && activeWithPrimary.isNotEmpty() -> {
                val c = activeWithPrimary.first()
                "${c.providerName} ${c.primaryLabel}"
            }
            else -> listOfNotNull(
                "${cards.size}账号",
                "${warningCount}预警".takeIf { warningCount > 0 },
                "${missing}暂无额度数据".takeIf { missing > 0 },
            ).joinToString(" · ")
        }
        val secondary = activeWithPrimary.take(3).joinToString(" · ") { c ->
            val label = c.accountLabel ?: c.providerName
            "$label ${c.primaryLabel}"
        }.takeIf { it.isNotBlank() }
        return AccountQuotaSnapshot(
            id = "magpie_gateway_summary",
            providerId = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
            providerName = "账号网关",
            kind = AccountQuotaKind.WINDOW_QUOTA,
            primaryLabel = primaryText,
            secondaryLabel = secondary,
            lowWarning = warningCount > 0,
            fetchedAtMs = nowMs,
            source = "账号网关聚合",
        )
    }

    fun MagpieQuotaCard.toAccountQuotaSnapshot(): AccountQuotaSnapshot {
        val failed = error.isNotBlank()
        val firstWin = windows.firstOrNull()?.takeUnless { failed }
        // The gateway's primary label describes its first window. Other windows may
        // have different periods or units and must not contribute to this progress bar.
        val usedPct = when {
            firstWin == null || firstWin.unlimited -> null
            firstWin.used.isFinite() && firstWin.used > 0.0 -> firstWin.used.coerceAtMost(100.0).toFloat()
            firstWin.limit.isFinite() && firstWin.limit > 0.0 && firstWin.amount.isFinite() && firstWin.amount >= 0.0 ->
                ((firstWin.amount / firstWin.limit) * 100.0).coerceAtMost(100.0).toFloat()
            else -> null
        }
        val kind = when {
            failed -> AccountQuotaKind.UNSUPPORTED
            firstWin?.unlimited == true -> AccountQuotaKind.UNLIMITED
            firstWin?.unit == "积分" || primaryLabel.contains("积分") || primaryLabel.contains("点") -> AccountQuotaKind.POINTS
            balance.isNotBlank() -> AccountQuotaKind.BALANCE
            firstWin != null -> AccountQuotaKind.WINDOW_QUOTA
            else -> AccountQuotaKind.UNSUPPORTED
        }
        val label = alias.ifBlank { user.ifBlank { uid } }.takeIf { it.isNotBlank() }
        return AccountQuotaSnapshot(
            id = "magpie:${provider}:${pin.ifBlank { user.ifBlank { uid } }}",
            providerId = EmbeddedMagpieConnection.GATEWAY_PROVIDER_ID,
            providerName = name.ifBlank { provider },
            accountLabel = label,
            kind = kind,
            primaryLabel = if (failed) null else primaryLabel.ifBlank { balance.ifBlank { null } },
            secondaryLabel = if (failed) null else secondaryLabel.ifBlank { plan.ifBlank { null } },
            usedPercent = usedPct,
            lowWarning = !failed && lowWarning,
            error = error.takeIf { it.isNotBlank() },
            fetchedAtMs = fetchedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            source = "账号网关 · ${name.ifBlank { provider }}",
            magpieCard = this,
        )
    }

    fun UpstreamAccountBillingClient.BalanceSnapshot.toQuotaSnapshot(): AccountQuotaSnapshot {
        val displayValue = primaryBalance ?: keyQuota?.let { if (it.contains("不限")) "Key $it" else "Key 余 $it" }
        val kind = when {
            displayValue == null -> AccountQuotaKind.UNSUPPORTED
            displayValue.contains("不限") -> AccountQuotaKind.UNLIMITED
            displayValue.contains("积分") || displayValue.contains("额度单位") -> AccountQuotaKind.POINTS
            primaryBalance == null -> AccountQuotaKind.WINDOW_QUOTA
            else -> AccountQuotaKind.BALANCE
        }
        return AccountQuotaSnapshot(
            id = "provider:$providerId",
            providerId = providerId,
            providerName = providerName,
            kind = kind,
            primaryLabel = displayValue,
            secondaryLabel = secondaryMetric,
            actualKeyCharge = actualKeyCharge,
            balanceCalculated = balanceCalculated,
            error = note.takeIf { displayValue == null },
            fetchedAtMs = fetchedAt,
            source = source,
        )
    }
}
