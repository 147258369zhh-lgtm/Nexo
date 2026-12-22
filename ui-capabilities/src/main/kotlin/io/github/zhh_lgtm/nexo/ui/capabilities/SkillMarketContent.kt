package io.github.zhh_lgtm.nexo.ui.capabilities

import io.github.zhh_lgtm.nexo.ui.foundation.NexoSingleLineText
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import io.github.zhh_lgtm.nexo.ui.foundation.NexoPageLoadingIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class SkillMarketVersionFilter {
    ALL,
    UPDATES,
    NOT_INSTALLED,
}

@Immutable
data class SkillMarketFilters(
    val sourceId: String? = null,
    val trust: String? = null,
    val tag: String? = null,
    val versionState: SkillMarketVersionFilter = SkillMarketVersionFilter.ALL,
) {
    val activeCount: Int
        get() = listOfNotNull(
            sourceId,
            trust,
            tag,
            versionState.takeUnless { it == SkillMarketVersionFilter.ALL },
        ).size
}

@Immutable
data class SkillMarketSearchState(
    val query: String,
    val searching: Boolean,
    val sourceWorking: Boolean,
    val hasResults: Boolean,
    val activeFilterCount: Int,
)

data class SkillMarketEntry<T>(val value: T, val key: String, val sourceId: String, val trust: String, val tags: List<String>)

@Immutable
data class SkillMarketItemState(
    val displayName: String,
    val description: String,
    val trustLabel: String,
    val sourceName: String,
    val version: String?,
    val integrityVerified: Boolean,
    val mirrorCount: Int,
    val installed: Boolean,
    val updateAvailable: Boolean,
)

data class SkillMarketEmptyState(val title: String, val subtitle: String)

class SkillMarketResults<T> internal constructor(
    val heading: String,
    val empty: SkillMarketEmptyState?,
    val rows: List<SkillMarketEntry<T>>,
    val limited: Boolean,
)

/** The host provides authoritative install/update facts; this function only filters and formats the visible list. */
fun <T> projectSkillMarketResults(
    entries: List<SkillMarketEntry<T>>,
    filters: SkillMarketFilters,
    canReadInstalledSkills: Boolean,
    searchedQuery: String,
    sourceCount: Int,
    failedSourceCount: Int,
    isInstalled: (T) -> Boolean,
    hasUpdate: (T) -> Boolean,
): SkillMarketResults<T> {
    val matches = entries.filter { entry ->
        (filters.sourceId == null || entry.sourceId == filters.sourceId) &&
            (filters.trust == null || entry.trust == filters.trust) &&
            (filters.tag == null || entry.tags.any { it.equals(filters.tag, ignoreCase = true) }) &&
            when (filters.versionState) {
                SkillMarketVersionFilter.ALL -> true
                SkillMarketVersionFilter.UPDATES -> hasUpdate(entry.value)
                SkillMarketVersionFilter.NOT_INSTALLED -> canReadInstalledSkills && !isInstalled(entry.value)
            }
    }
    val unavailable = !canReadInstalledSkills && filters.versionState != SkillMarketVersionFilter.ALL
    val empty = if (matches.isEmpty()) SkillMarketEmptyState(
        title = when {
            unavailable -> "无法核对已安装 Skill"
            entries.isNotEmpty() -> "当前筛选没有结果"
            sourceCount == 0 -> "此次没有来源返回结果"
            failedSourceCount == sourceCount -> "未能从来源读取 Skill"
            failedSourceCount > 0 -> "已响应的来源中没有结果"
            searchedQuery.isBlank() -> "来源中没有可用 Skill"
            else -> "没有匹配的 Skill"
        },
        subtitle = when {
            unavailable -> "可清除安装状态筛选，或返回后刷新能力信息"
            filters.activeCount > 0 -> "调整筛选条件，或清除筛选查看全部结果"
            else -> "可更换关键词，或在能力设置中管理来源"
        },
    ) else null
    val label = if (searchedQuery.isBlank()) "全部来源结果" else "“$searchedQuery”的搜索结果"
    return SkillMarketResults("$label · ${matches.size}", empty, matches.take(MAX_VISIBLE_MARKET_ITEMS), matches.size > MAX_VISIBLE_MARKET_ITEMS)
}

/** Theme-bound controls from the host settings surface. */
interface SkillMarketChrome {
    @Composable fun Group(content: @Composable () -> Unit)
    @Composable fun Title(text: String)
    @Composable fun Note(text: String)
    @Composable fun Empty(title: String, subtitle: String)
    @Composable fun ResultIcon(verified: Boolean)
    @Composable fun Query(value: String, onChange: (String) -> Unit, label: String, keyboardOptions: KeyboardOptions, modifier: Modifier)
    @Composable fun Button(text: String, enabled: Boolean, onClick: () -> Unit)
}

fun LazyListScope.skillMarketSearchItem(
    state: SkillMarketSearchState,
    chrome: SkillMarketChrome,
    onQueryChange: (String) -> Unit,
    onSearch: () -> Unit,
    onShowFilters: () -> Unit,
) {
    item("market_search") {
        val spacing = LocalNexoThemeTokens.current.spacing
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.pageHorizontal, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            chrome.Query(
                value = state.query,
                onChange = { onQueryChange(it.take(120)) },
                label = "名称、用途、作者或标签",
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.hasResults) chrome.Button(
                    text = if (state.activeFilterCount == 0) "筛选" else "筛选 ${state.activeFilterCount}",
                    enabled = !state.searching,
                    onClick = onShowFilters,
                )
                if (state.searching) NexoPageLoadingIndicator(size = 18.dp)
                chrome.Button(
                    text = when {
                        state.searching -> "搜索中"
                        state.query.isBlank() -> "浏览 Skill"
                        else -> "搜索"
                    },
                    enabled = !state.searching && !state.sourceWorking,
                    onClick = onSearch,
                )
            }
        }
    }
}

fun <T> LazyListScope.skillMarketResultItems(
    results: SkillMarketResults<T>,
    chrome: SkillMarketChrome,
    sourceStatus: (@Composable () -> Unit)?,
    row: (T) -> SkillMarketItemState,
    onOpen: (T) -> Unit,
) {
    if (sourceStatus != null) item("market_sources_status") { sourceStatus() }
    item(key = "market_result_title") { chrome.Title(results.heading) }
    results.empty?.let { empty ->
        item(key = "market_empty") { chrome.Group { chrome.Empty(empty.title, empty.subtitle) } }
    }
    results.rows.forEach { entry ->
        item(key = "market_" + entry.key) { SkillMarketItemCard(row(entry.value), chrome) { onOpen(entry.value) } }
    }
    if (results.limited) item(key = "market_limit") {
        chrome.Note("结果较多，当前显示前 $MAX_VISIBLE_MARKET_ITEMS 个。请缩小搜索范围以查看更精确的结果。")
    }
}

@Composable
fun SkillMarketItemCard(item: SkillMarketItemState, chrome: SkillMarketChrome, onClick: () -> Unit) {
    chrome.Group {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            chrome.ResultIcon(item.integrityVerified)
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = item.displayName,
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (item.updateAvailable) {
                        CapabilityBadge("可更新", MiuixTheme.colorScheme.primary)
                    } else if (item.installed) {
                        CapabilityBadge("已安装", MiuixTheme.colorScheme.primary)
                    }
                }
                Text(
                    text = item.description,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = buildString {
                        append(item.trustLabel)
                        append("  ·  ")
                        append(item.sourceName)
                        if (item.version != null) {
                            append("  ·  v")
                            append(item.version)
                        }
                        append("  ·  ")
                        append(if (item.integrityVerified) "完整性已固定" else "安装前需确认")
                        if (item.mirrorCount > 0) {
                            append("  ·  ")
                            append(item.mirrorCount)
                            append(" 个镜像")
                        }
                    },
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 17.sp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun CapabilityBadge(
    text: String,
    color: Color,
) {
    val themeTokens = LocalNexoThemeTokens.current
    val shape = RoundedCornerShape(themeTokens.radius.xs)
    NexoSingleLineText(
        text = text,
        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
        color = color,
        modifier = Modifier
            .clip(shape)
            .background(color.copy(alpha = if (themeTokens.isDark) 0.16f else 0.10f), shape)
            .padding(horizontal = 7.dp, vertical = 2.dp),
    )
}

private const val MAX_VISIBLE_MARKET_ITEMS = 100
