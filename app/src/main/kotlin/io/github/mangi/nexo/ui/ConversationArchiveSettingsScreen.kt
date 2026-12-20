package io.github.mangi.nexo.ui

import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.repository.ArchiveEntry
import io.github.mangi.nexo.data.repository.ArchiveEntryType
import io.github.mangi.nexo.data.repository.UnifiedConversationArchiveRepository
import io.github.mangi.nexo.fork.conversations.ConversationArchiveScheduler
import io.github.mangi.nexo.fork.conversations.ConversationArchiveSettings
import io.github.mangi.nexo.fork.conversations.ConversationExtensionRepository
import io.github.mangi.nexo.fork.conversations.SemanticArchiveMode
import io.github.mangi.nexo.fork.conversations.SemanticArchiveSettings
import io.github.mangi.nexo.fork.conversations.SemanticArchiveSettingsStore
import io.github.mangi.nexo.fork.conversations.ShortConversationArchiveSettings
import io.github.mangi.nexo.fork.conversations.ShortConversationArchiveSettingsStore
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSegmentedTabs
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val archiveIdleDayPresets = listOf(7, 14, 30, 60, 90)
private val shortArchiveMaxMessagePresets = listOf(2, 4, 6)
private val shortArchiveIdleDayPresets = listOf(1, 2, 3, 7)
private val semanticEphemeralDayPresets = listOf(1, 3, 5, 7, 14)
private val semanticCompletedDayPresets = listOf(7, 14, 30, 60)

/**
 * Navigating from Settings `"会话归档与清理"` lands directly on Archive Settings (Tab 0)
 * with a one-tap button and tab to inspect archived conversations and meeting rooms (Tab 1).
 */
@Composable
internal fun ConversationArchiveSettingsScreen(
    onBack: () -> Unit,
    onOpenConversation: (String) -> Unit,
    onOpenMeeting: (String) -> Unit,
) {
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    var activeTab by rememberSaveable { mutableIntStateOf(0) }
    val settingsListState = rememberLazyListState()
    val recordsListState = rememberLazyListState()
    val settingsContent = archiveSettingsContent(onViewArchived = { activeTab = 1 })
    val recordsContent = if (activeTab == 1) {
        archiveRecordsContent(
            onOpenConversation = onOpenConversation,
            onOpenMeeting = onOpenMeeting,
        )
    } else {
        null
    }

    MiuixScaffoldPage(
        title = "会话归档与清理",
        onBack = onBack,
        listState = if (activeTab == 0) settingsListState else recordsListState,
        aboveContent = {
            NexoSegmentedTabs(
                tabs = listOf("归档规则与清理", "已归档记录"),
                selectedTabIndex = activeTab,
                onTabSelected = { activeTab = it },
                modifier = Modifier.padding(horizontal = pageHorizontal, vertical = 6.dp),
            )
        },
    ) {
        if (activeTab == 0) {
            settingsContent()
        } else {
            recordsContent?.invoke(this)
        }
    }
}

@Composable
internal fun archiveRecordsContent(
    onOpenConversation: (String) -> Unit,
    onOpenMeeting: (String) -> Unit,
): LazyListScope.() -> Unit {
    val context = LocalContext.current
    val applicationContext = context.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var selectedType by remember { mutableStateOf(0) }
    var entries by remember { mutableStateOf(emptyList<ArchiveEntry>()) }
    var cursor by remember { mutableStateOf<ArchiveEntry?>(null) }
    var refresh by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var hasMore by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var restoringKey by remember { mutableStateOf<String?>(null) }
    val dateFormat = remember { java.text.SimpleDateFormat("yyyy年M月d日", java.util.Locale.getDefault()) }
    val timeFormat = remember { java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()) }
    val dayGroups = remember(entries) { entries.groupBy { dateFormat.format(java.util.Date(it.archivedAt)) } }

    LaunchedEffect(query, selectedType, refresh, cursor) {
        loading = true
        loadError = null
        try {
            if (cursor == null) delay(300)
            val page = UnifiedConversationArchiveRepository.page(
                applicationContext,
                query,
                when (selectedType) {
                    1 -> ArchiveEntryType.Conversation
                    2 -> ArchiveEntryType.Meeting
                    else -> null
                },
                cursor,
            )
            entries = if (cursor == null) page.entries else (entries + page.entries).distinctBy { it.key }
            hasMore = page.hasMore
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadError = "归档读取失败，请重试"
        } finally {
            loading = false
        }
    }

    fun resetResults() {
        cursor = null
        entries = emptyList()
        hasMore = false
        loading = true
    }

    return {
        item(key = "archive_center_search") {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextField(
                    value = query,
                    onValueChange = { value ->
                        val next = value.take(256)
                        if (next != query) {
                            query = next
                            resetResults()
                        }
                    },
                    label = "搜索标题或消息内容",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                NexoSegmentedTabs(
                    listOf("全部", "普通会话", "会议室"),
                    selectedType,
                    onTabSelected = {
                        selectedType = it
                        resetResults()
                    },
                )
            }
        }
        if (entries.isEmpty()) item(key = "archive_empty") {
            Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 8.dp)) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(
                        when {
                            loading -> "正在读取归档…"
                            loadError != null -> "暂时无法读取归档"
                            query.isNotBlank() -> "没有匹配的归档"
                            else -> "暂无归档"
                        },
                        style = MiuixTheme.textStyles.title3,
                    )
                    Text(
                        loadError ?: when {
                            loading -> "搜索会检查保存的消息内容。"
                            query.isNotBlank() -> "试试其他关键词或类型筛选。"
                            selectedType == 1 -> "归档后的普通会话会出现在这里。"
                            selectedType == 2 -> "归档后的会议室会出现在这里。"
                            else -> "归档后的会话和会议室会按日期显示在这里。"
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (loadError != null) NexoCompactAction("重试", onClick = { refresh++ })
                }
            }
        }
        dayGroups.forEach { (day, group) ->
            item(key = "archive_day:$day") { SmallTitle(day) }
            group.forEach { entry ->
                item(key = "archive_entry:${entry.key}") {
                    Card(Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 5.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    entry.title.ifBlank { if (entry.type == ArchiveEntryType.Meeting) "未命名会议室" else "未命名会话" },
                                    modifier = Modifier.weight(1f),
                                    style = MiuixTheme.textStyles.title3,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                NexoStatusPill(
                                    if (entry.type == ArchiveEntryType.Meeting) "会议室" else "普通会话",
                                    tone = NexoStatusTone.Neutral,
                                )
                            }
                            Text(
                                "${timeFormat.format(java.util.Date(entry.archivedAt))} 归档 · ${entry.detail}",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                entry.preview.ifBlank { "暂无文本消息" },
                                style = MiuixTheme.textStyles.footnote1,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NexoCompactAction(
                                    "打开查看",
                                    onClick = {
                                        if (entry.type == ArchiveEntryType.Meeting) onOpenMeeting(entry.id)
                                        else onOpenConversation(entry.id)
                                    },
                                    enabled = restoringKey == null,
                                )
                                NexoCompactAction(
                                    if (restoringKey == entry.key) "正在恢复…" else "恢复",
                                    enabled = restoringKey == null,
                                    onClick = {
                                        restoringKey = entry.key
                                        scope.launch {
                                            try {
                                                UnifiedConversationArchiveRepository.restore(applicationContext, entry)
                                                resetResults()
                                                refresh++
                                                Toast.makeText(context, "已恢复到原会话列表", Toast.LENGTH_SHORT).show()
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                Toast.makeText(context, "恢复失败，请重试", Toast.LENGTH_SHORT).show()
                                            } finally {
                                                restoringKey = null
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        if (entries.isNotEmpty() && (hasMore || loadError != null)) item(key = "archive_more") {
            Column(Modifier.padding(horizontal = pageHorizontal, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (loadError != null) Text(checkNotNull(loadError), color = MiuixTheme.colorScheme.error)
                NexoCompactAction(
                    if (loading) "正在读取…" else if (loadError != null) "重试" else "加载更多",
                    enabled = !loading,
                    onClick = { if (loadError != null) refresh++ else cursor = entries.lastOrNull() },
                )
            }
        }
    }
}

@Composable
internal fun archiveSettingsContent(
    onViewArchived: (() -> Unit)? = null,
): LazyListScope.() -> Unit {
    val context = LocalContext.current
    val applicationContext = context.applicationContext
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val scope = rememberCoroutineScope()
    val checkStartedMessage = stringResource(R.string.conversation_archive_check_started)
    val settingsFlow = remember(applicationContext) {
        ConversationExtensionRepository.observeArchiveSettings(applicationContext)
    }
    val settings by settingsFlow.collectAsStateWithLifecycle(initialValue = ConversationArchiveSettings())
    var shortSettings by remember(applicationContext) {
        mutableStateOf(ShortConversationArchiveSettingsStore.read(applicationContext))
    }
    var semanticSettings by remember(applicationContext) {
        mutableStateOf(SemanticArchiveSettingsStore.read(applicationContext))
    }
    var suggestions by remember(applicationContext) {
        mutableStateOf(SemanticArchiveSettingsStore.readSuggestions(applicationContext))
    }
    var scanSummary by remember(applicationContext) {
        mutableStateOf(SemanticArchiveSettingsStore.lastScanSummary(applicationContext).second)
    }
    var semanticScanning by remember { mutableStateOf(false) }

    fun updateSettings(transform: (ConversationArchiveSettings) -> ConversationArchiveSettings) {
        scope.launch {
            try {
                val updated = withContext(Dispatchers.IO) {
                    ConversationExtensionRepository.updateArchiveSettings(applicationContext, transform)
                }
                ConversationArchiveScheduler.sync(applicationContext, updated)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "归档设置更新失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun updateShortSettings(transform: (ShortConversationArchiveSettings) -> ShortConversationArchiveSettings) {
        val updated = ShortConversationArchiveSettingsStore.save(applicationContext, transform(shortSettings))
        shortSettings = updated
        ConversationArchiveScheduler.sync(applicationContext, settings)
    }

    fun updateSemanticSettings(transform: (SemanticArchiveSettings) -> SemanticArchiveSettings) {
        val updated = SemanticArchiveSettingsStore.save(applicationContext, transform(semanticSettings))
        semanticSettings = updated
        ConversationArchiveScheduler.sync(applicationContext, settings)
    }

    fun triggerSemanticScan() {
        if (semanticScanning) return
        scope.launch {
            semanticScanning = true
            try {
                val result = withContext(Dispatchers.IO) {
                    ConversationExtensionRepository.scanSemanticCandidatesNow(applicationContext)
                }
                suggestions = SemanticArchiveSettingsStore.readSuggestions(applicationContext)
                scanSummary = SemanticArchiveSettingsStore.lastScanSummary(applicationContext).second
                    .ifBlank { "已扫描 ${result.scannedCount} 个会话" }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "智能扫描未完成，请重试", Toast.LENGTH_SHORT).show()
            } finally {
                semanticScanning = false
            }
        }
    }

    val anyArchiveEnabled = settings.enabled || shortSettings.enabled || semanticSettings.enabled

    return {
        item(key = "archive_overview") {
            Card(
                Modifier.fillMaxWidth().padding(horizontal = pageHorizontal, vertical = 8.dp),
                colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        NexoIconTile(NexoIcons.Archive, tone = NexoIconTone.DATA, size = 42.dp, glyphSize = 22.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                "自动归档",
                                style = MiuixTheme.textStyles.title3,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                buildString {
                                    append(if (settings.enabled) "常规空闲 ${settings.idleDays} 天" else "常规自动归档已关闭")
                                    if (shortSettings.enabled) {
                                        append(" · 短对话(≤${shortSettings.maxMessages}条) ${shortSettings.idleDays} 天")
                                    }
                                },
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        NexoStatusPill(
                            if (anyArchiveEnabled) "已启用" else "关闭",
                            tone = if (anyArchiveEnabled) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                        )
                    }
                    if (onViewArchived != null) {
                        NexoCompactAction(
                            text = stringResource(R.string.conversation_archive_open_action),
                            onClick = onViewArchived,
                        )
                    }
                }
            }
        }
        item(key = "archive_behavior") {
            SmallTitle(stringResource(R.string.conversation_archive_group_behavior))
            Card(
                modifier = Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.conversation_archive_enabled),
                    checked = settings.enabled,
                    onCheckedChange = { enabled -> updateSettings { it.copy(enabled = enabled) } },
                )
                OverlayDropdownPreference(
                    title = stringResource(R.string.conversation_archive_idle_days),
                    items = archiveIdleDayPresets.map { days -> stringResource(R.string.conversation_archive_days_value, days) },
                    selectedIndex = archiveIdleDayPresets.indexOf(settings.idleDays)
                        .takeIf { it >= 0 }
                        ?: archiveIdleDayPresets.indexOf(30),
                    onSelectedIndexChange = { index ->
                        archiveIdleDayPresets.getOrNull(index)?.let { days ->
                            updateSettings { it.copy(idleDays = days) }
                        }
                    },
                )
            }
        }

        item(key = "archive_short_conversation") {
            SmallTitle("智能短对话归档")
            Card(
                modifier = Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface),
            ) {
                SwitchPreference(
                    title = "快速归档短对话",
                    checked = shortSettings.enabled,
                    onCheckedChange = { enabled -> updateShortSettings { it.copy(enabled = enabled) } },
                )
                OverlayDropdownPreference(
                    title = "短对话消息上限",
                    items = shortArchiveMaxMessagePresets.map { "$it 条" },
                    selectedIndex = shortArchiveMaxMessagePresets.indexOf(shortSettings.maxMessages)
                        .takeIf { it >= 0 }
                        ?: shortArchiveMaxMessagePresets.indexOf(4),
                    enabled = shortSettings.enabled,
                    onSelectedIndexChange = { index ->
                        shortArchiveMaxMessagePresets.getOrNull(index)?.let { max ->
                            updateShortSettings { it.copy(maxMessages = max) }
                        }
                    },
                )
                OverlayDropdownPreference(
                    title = "短对话闲置天数",
                    items = shortArchiveIdleDayPresets.map { "$it 天" },
                    selectedIndex = shortArchiveIdleDayPresets.indexOf(shortSettings.idleDays)
                        .takeIf { it >= 0 }
                        ?: shortArchiveIdleDayPresets.indexOf(3),
                    enabled = shortSettings.enabled,
                    onSelectedIndexChange = { index ->
                        shortArchiveIdleDayPresets.getOrNull(index)?.let { days ->
                            updateShortSettings { it.copy(idleDays = days) }
                        }
                    },
                )
            }
        }

        item(key = "archive_semantic_settings") {
            SmallTitle("语义智能归档")
            Card(
                modifier = Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface),
            ) {
                val modes = SemanticArchiveMode.entries
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    NexoSegmentedTabs(
                        tabs = modes.map { it.displayLabel },
                        selectedTabIndex = modes.indexOf(semanticSettings.mode).coerceAtLeast(0),
                        onTabSelected = { idx ->
                            modes.getOrNull(idx)?.let { mode ->
                                updateSemanticSettings { it.copy(mode = mode) }
                            }
                        },
                    )
                }
                if (semanticSettings.enabled) {
                    OverlayDropdownPreference(
                        title = "临时闲聊/单次问答保留天数",
                        items = semanticEphemeralDayPresets.map { "$it 天" },
                        selectedIndex = semanticEphemeralDayPresets.indexOf(semanticSettings.ephemeralDays)
                            .takeIf { it >= 0 } ?: 1,
                        onSelectedIndexChange = { index ->
                            semanticEphemeralDayPresets.getOrNull(index)?.let { days ->
                                updateSemanticSettings { it.copy(ephemeralDays = days) }
                            }
                        },
                    )
                    OverlayDropdownPreference(
                        title = "已完成任务保留天数",
                        items = semanticCompletedDayPresets.map { "$it 天" },
                        selectedIndex = semanticCompletedDayPresets.indexOf(semanticSettings.completedTaskDays)
                            .takeIf { it >= 0 } ?: 1,
                        onSelectedIndexChange = { index ->
                            semanticCompletedDayPresets.getOrNull(index)?.let { days ->
                                updateSemanticSettings { it.copy(completedTaskDays = days) }
                            }
                        },
                    )
                    SwitchPreference(
                        title = "保护持续推进中对话",
                        checked = semanticSettings.protectOngoing,
                        onCheckedChange = { checked -> updateSemanticSettings { it.copy(protectOngoing = checked) } },
                    )
                    SwitchPreference(
                        title = "保护长期参考与知识沉淀",
                        checked = semanticSettings.protectReference,
                        onCheckedChange = { checked -> updateSemanticSettings { it.copy(protectReference = checked) } },
                    )
                    BasicComponent(
                        title = if (semanticScanning) "正在分析…" else "立即智能扫描",
                        summary = scanSummary.takeIf(String::isNotBlank),
                        enabled = !semanticScanning,
                        onClick = ::triggerSemanticScan,
                    )
                }
            }
        }

        if (semanticSettings.enabled && suggestions.isNotEmpty()) {
            item(key = "archive_semantic_suggestions") {
                SmallTitle("待处理智能归档建议（${suggestions.size}）")
                Card(
                    modifier = Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp),
                    colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface),
                ) {
                    suggestions.forEach { entry ->
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    entry.title.ifBlank { "未命名对话" },
                                    style = MiuixTheme.textStyles.body1,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                                NexoStatusPill(entry.category.displayLabel, tone = NexoStatusTone.Neutral)
                            }
                            if (entry.reason.isNotBlank()) {
                                Text(
                                    "${entry.reason} · 置信度 ${(entry.confidence * 100).toInt()}%",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NexoCompactAction(
                                    "立即归档",
                                    selected = true,
                                    onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                ConversationExtensionRepository.applySuggestionArchive(
                                                    applicationContext,
                                                    entry.conversationId,
                                                )
                                            }
                                            suggestions = SemanticArchiveSettingsStore.readSuggestions(applicationContext)
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                                NexoCompactAction(
                                    "永久保护",
                                    onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                ConversationExtensionRepository.protectConversation(
                                                    applicationContext,
                                                    entry.conversationId,
                                                    protected = true,
                                                )
                                            }
                                            suggestions = SemanticArchiveSettingsStore.readSuggestions(applicationContext)
                                        }
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }

        item(key = "archive_exemptions") {
            SmallTitle(stringResource(R.string.conversation_archive_group_exemptions))
            Card(
                modifier = Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.conversation_archive_exempt_pinned),
                    checked = settings.exemptPinned,
                    onCheckedChange = { exempt -> updateSettings { it.copy(exemptPinned = exempt) } },
                )
                SwitchPreference(
                    title = stringResource(R.string.conversation_archive_exempt_meetings),
                    checked = settings.exemptMeetings,
                    onCheckedChange = { exempt -> updateSettings { it.copy(exemptMeetings = exempt) } },
                )
                SwitchPreference(
                    title = stringResource(R.string.conversation_archive_exempt_running),
                    checked = settings.exemptRunning,
                    onCheckedChange = { exempt -> updateSettings { it.copy(exemptRunning = exempt) } },
                )
            }
        }

        item(key = "archive_check") {
            SmallTitle(stringResource(R.string.conversation_archive_group_check))
            Card(
                modifier = Modifier.padding(horizontal = pageHorizontal).padding(bottom = 12.dp),
                colors = CardDefaults.defaultColors(MiuixTheme.colorScheme.surfaceContainer, MiuixTheme.colorScheme.onSurface),
            ) {
                BasicComponent(
                    title = stringResource(R.string.conversation_archive_check_now),
                    summary = settings.lastError?.let { error ->
                        stringResource(R.string.conversation_archive_last_error, error)
                    } ?: settings.lastCheckedAt?.let { checkedAt ->
                        stringResource(
                            R.string.conversation_archive_last_checked,
                            DateUtils.getRelativeTimeSpanString(
                                checkedAt,
                                System.currentTimeMillis(),
                                DateUtils.MINUTE_IN_MILLIS,
                            ),
                        )
                    } ?: stringResource(R.string.conversation_archive_never_checked),
                    summaryColor = if (settings.lastError != null) {
                        BasicComponentDefaults.summaryColor(color = MiuixTheme.colorScheme.error)
                    } else {
                        BasicComponentDefaults.summaryColor(color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    },
                    enabled = anyArchiveEnabled,
                    onClick = {
                        ConversationArchiveScheduler.checkNow(applicationContext)
                        Toast.makeText(context, checkStartedMessage, Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }
    }
}
