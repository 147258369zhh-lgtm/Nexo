package io.github.mangi.nexo.ui.screens.metrics

import androidx.compose.foundation.layout.padding
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.repository.RelayAccountInfo
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle
import io.github.mangi.nexo.ui.components.DialogChoicePreference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import java.text.DateFormat
import java.util.Date

// Identity includes the exact configured credentials, but remains in-memory only. Never put
// it in SavedState, UI text, or logs. Editing credentials permanently discards old balances.
private class RelayIdentity(val id: String, private val endpoint: String, private val key: String) {
    override fun equals(other: Any?): Boolean = other is RelayIdentity && id == other.id && endpoint == other.endpoint && key == other.key
    override fun hashCode(): Int = 31 * (31 * id.hashCode() + endpoint.hashCode()) + key.hashCode()
}

private fun ProviderSetting.relayIdentity() = RelayIdentity(id, baseUrl, apiKey)

private data class RelaySnapshot(
    val result: RelayAccountInfo.Result? = null,
    val fetchedAt: Long? = null,
    val warning: String? = null,
)

internal fun configuredRelayStations(providers: List<ProviderSetting>): List<ProviderSetting> =
    providers.filter { RelayAccountInfo.supports(it) && it.apiKey.isNotBlank() && it.baseUrl.isNotBlank() }
        .sortedWith(compareByDescending<ProviderSetting> { it.isEnabled }.thenBy { it.sortOrder }.thenBy { it.name })

internal class RelayMetricsState {
    private val snapshots = mutableStateMapOf<RelayIdentity, RelaySnapshot>()
    private var refreshing by mutableStateOf<RelayIdentity?>(null)
    private var request: Job? = null
    private var generation = 0L

    // Called from the route, not a lazy item: changing tabs or scrolling doesn't forget results.
    internal fun reconcile(providers: List<ProviderSetting>) {
        val identities = providers.filter { RelayAccountInfo.supports(it) && it.isEnabled }.mapTo(hashSetOf()) { it.relayIdentity() }
        snapshots.keys.filterNot { it in identities }.forEach { snapshots.remove(it) }
        if (refreshing?.let { it !in identities } == true) {
            generation++
            refreshing = null
            request?.cancel()
        }
    }

    @Composable
    internal fun Manage(
        stations: List<ProviderSetting>,
        selected: ProviderSetting?,
        scope: CoroutineScope,
        onSelected: (String) -> Unit,
        onOpenLocalStats: (String) -> Unit,
    ) {
        NexoSettingsSmallTitle("站方数据设置")
        if (selected == null) {
            NexoSettingsCard(Modifier.padding(horizontal = 16.dp)) {
                BasicComponent(title = "暂无已配置的中转站", summary = "在模型提供商保存兼容站点的地址和 Key 后，可在这里选择要显示的账户。")
            }
            return
        }
        val identity = remember(selected.id, selected.baseUrl, selected.apiKey) { selected.relayIdentity() }
        val snapshot = snapshots[identity]
        val result = snapshot?.result
        val busy = refreshing == identity
        val canQuery = remember(selected.isEnabled, selected.baseUrl) { selected.isEnabled && RelayAccountInfo.endpoints(selected.baseUrl).isNotEmpty() }
        val fetched = remember(snapshot?.fetchedAt) {
            snapshot?.fetchedAt?.let { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)) }
        }
        val labels = remember(stations) {
            val duplicates = stations.groupingBy { it.name }.eachCount()
            stations.mapIndexed { ordinal, station ->
                val authority = if ((duplicates[station.name] ?: 0) > 1) {
                    RelayAccountInfo.endpoints(station.baseUrl).firstOrNull()?.host?.let { " · $it" }.orEmpty() + " · ${ordinal + 1}"
                } else ""
                station.name.ifBlank { "中转站" } + authority + if (station.isEnabled) "" else " · 已停用"
            }
        }
        val index = stations.indexOf(selected)
        NexoSettingsCard(Modifier.padding(horizontal = 16.dp)) {
            DialogChoicePreference("中转站", labels[index], labels, index, Modifier.padding(horizontal = 16.dp)) { choice ->
                stations.getOrNull(choice)?.let { onSelected(it.id) }
            }
            NexoSettingsArrowPreference(
                title = if (busy) "正在查询…" else "刷新站方数据",
                summary = when {
                    !selected.isEnabled -> "该中转站已停用"
                    !canQuery -> "站方查询仅支持已保存的 HTTPS 地址"
                    fetched != null -> "${result?.source.orEmpty()} · 上次成功 $fetched"
                    else -> "复用已保存的 Key，不发起模型请求"
                },
                enabled = canQuery && !busy,
                onClick = {
                    if (!canQuery || refreshing == identity) return@NexoSettingsArrowPreference
                    val requestId = ++generation
                    request?.cancel()
                    refreshing = identity
                    request = scope.launch {
                        try {
                            val response = RelayAccountInfo.query(selected)
                            // A superseded request must never replace another station's snapshot.
                            if (generation == requestId) {
                                snapshots[identity] = if (response.hasData) RelaySnapshot(response, System.currentTimeMillis())
                                else (snapshots[identity] ?: RelaySnapshot()).copy(warning = response.note ?: response.source)
                            }
                        } finally {
                            if (generation == requestId) refreshing = null
                        }
                    }
                },
            )
            snapshot?.warning?.let { BasicComponent(title = "本次未取得站方数据", summary = it) }
            result?.note?.let { BasicComponent(title = it) }
            NexoSettingsArrowPreference(
                title = "返回总览 · 仅看此站的运行",
                summary = "将 Nexo 本机统计也筛选到这个站点",
                onClick = { onOpenLocalStats(selected.id) },
            )
        }
    }

    @Composable
    internal fun Overview(selected: ProviderSetting) {
        val identity = remember(selected.id, selected.baseUrl, selected.apiKey) { selected.relayIdentity() }
        val snapshot = snapshots[identity]
        val result = snapshot?.result
        val fetched = remember(snapshot?.fetchedAt) {
            snapshot?.fetchedAt?.let { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)) }
        }
        val actual = result?.usage?.firstOrNull { it.label == RelayAccountInfo.ACTUAL_COST_LABEL }
        val balanceFields = result?.balances.orEmpty()
        val primaryBalance = balanceFields.firstOrNull { it.label == "钱包余额" || it.label == "账户剩余" }
            ?: balanceFields.firstOrNull()
        NexoSettingsSmallTitle("站方账单 · ${selected.name.ifBlank { "当前账户" }}")
        MetricStatGrid(listOf(
            MetricStat("站方实扣", actual?.value ?: "—", if (actual == null && result != null) "站方未返回实扣" else "Key 累计 · 非本机预估", NexoIcons.Payments),
            MetricStat("站方余额", primaryBalance?.value ?: "—", primaryBalance?.label ?: "未取得余额", NexoIcons.AccountBalanceWallet),
        ))
        val additional = balanceFields.filterNot { it == primaryBalance } + result?.usage.orEmpty().filterNot { it == actual }
        if (additional.isNotEmpty()) {
            MetricStatGrid(additional.map { MetricStat(it.label, it.value, "站方提供", NexoIcons.DataUsage) })
        }
        NexoSettingsCard(Modifier.padding(horizontal = 16.dp)) {
            BasicComponent(
                title = when {
                    refreshing == identity -> "正在查询站方数据…"
                    snapshot?.warning != null && fetched != null -> "刷新失败 · 显示上次数据"
                    snapshot?.warning != null -> "未取得站方数据"
                    !selected.isEnabled -> "该账户已停用"
                    fetched != null -> "${result?.source.orEmpty()} · $fetched"
                    else -> "在管理中选择账户并刷新"
                },
                summary = listOfNotNull(snapshot?.warning, result?.note, "站方账户口径，不随本机日期筛选，不与预估费用相加。").joinToString("\n"),
            )
        }
    }
}
