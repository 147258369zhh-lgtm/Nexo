package io.github.mangi.nexo.ui.screens.skills

import android.content.res.Resources
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.overlay.toolDisplayName
import io.github.mangi.nexo.agent.runtime.AgentBoundaryStore
import io.github.mangi.nexo.agent.runtime.SilentAudioExperimentService
import io.github.mangi.nexo.data.repository.ToolBoundaryPreferencesStore
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference
import io.github.mangi.nexo.agent.tool.AgentToolRequirements
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsGroup
import io.github.mangi.nexo.ui.components.NexoSettingsSectionTitle
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.NexoStatusPill
import io.github.mangi.nexo.ui.components.NexoStatusTone
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.zhh_lgtm.nexo.toolpermissions.RootRequirement
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class BoundaryToolCategory(
    val title: String,
    val icon: ImageVector,
    val tone: NexoIconTone,
) {
    SCREEN_CONTROL("屏幕与界面操控", Icons.Rounded.TouchApp, NexoIconTone.SYSTEM),
    WEB_NETWORK("网页与联网能力", Icons.Rounded.Language, NexoIconTone.MODEL),
    FILES_TERMINAL("文件与终端开发", Icons.Rounded.Terminal, NexoIconTone.TOOL),
    SYSTEM_CONTROL("系统状态与控制", Icons.Rounded.Tune, NexoIconTone.AUTOMATION),
    PERSONAL_DATA("个人数据与检索", Icons.Rounded.AdminPanelSettings, NexoIconTone.RISK),
    MEMORY_EXTENSIONS("记忆、日程与扩展", Icons.Rounded.AutoAwesome, NexoIconTone.MEMORY),
}

private val WEB_TOOL_NAMES = setOf(
    "browser_use", "web_search", "fetch_url", "connector_call",
    "download_media", "cloud_document", "cloud_media",
)

private val FILE_TERMINAL_TOOL_NAMES = setOf(
    "terminal", "terminal_job", "terminal_daemon",
    "read_file", "write_file", "edit_file", "stat_file", "list_directory",
    "glob_files", "grep_files", "make_directory", "copy_file", "move_file",
    "delete_file", "deliver_file", "file_sha256", "read_image",
    "project_workspace_status", "project_workspace_publish",
)

private val PERSONAL_DATA_TOOL_NAMES = setOf(
    "read_sms_code", "recent_notifications", "search_notification_history",
    "recent_app_activity", "app_usage_summary", "get_current_location",
    "get_health_summary", "search_personal_orders", "search_clipboard_history",
    "search_media", "search_audio", "search_recordings", "search_files",
    "search_calendar_events", "search_contacts", "search_call_history",
    "search_messages", "search_downloads", "search_notes",
    "search_coloros_recordings", "search_recording_summaries",
    "search_system_memories", "search_saved_places",
    "search_qq_chat_images", "search_wechat_chat_images",
)

private val MEMORY_EXTENSION_TOOL_NAMES = setOf(
    "goal_manage", "plan_manage", "notepad_manage", "request_user_input",
    "memory_get", "memory_write", "character_memory_get", "character_memory_write",
    "schedule_create", "schedule_list", "schedule_pause", "schedule_delete",
    "automation_manage", "nexo_control", "plugin", "learning_feedback",
    "skills_list", "skills_read", "skills_read_resource", "skills_list_curated",
    "skills_prepare_runtime", "skills_inspect_github", "skills_install_from_github",
)

private val BOUNDARY_TOOL_FALLBACK_LABELS: Map<String, String> = mapOf(
    "goal_manage" to "管理目标",
    "plan_manage" to "管理计划",
    "notepad_manage" to "管理便签",
    "delete_file" to "删除文件",
    "copy_file" to "复制文件",
    "move_file" to "移动文件",
    "make_directory" to "新建文件夹",
    "deliver_file" to "发送文件",
    "read_image" to "读取图片",
    "file_sha256" to "校验文件哈希",
    "download_media" to "下载媒体",
    "cloud_document" to "云端文档",
    "cloud_media" to "云端媒体",
    "voice_synthesize" to "语音合成",
    "character_memory_get" to "读取角色记忆",
    "character_memory_write" to "写入角色记忆",
    "skills_list" to "查看已装技能",
    "skills_read" to "读取技能说明",
    "skills_read_resource" to "读取技能资源",
    "skills_list_curated" to "浏览精选技能",
    "skills_prepare_runtime" to "准备技能运行环境",
    "skills_inspect_github" to "检查 GitHub 技能",
    "skills_install_from_github" to "安装 GitHub 技能",
    "schedule_create" to "创建定时任务",
    "schedule_list" to "查看定时任务",
    "schedule_pause" to "暂停定时任务",
    "schedule_delete" to "删除定时任务",
    "automation_manage" to "管理自动化",
    "nexo_control" to "应用内控制",
    "plugin" to "运行插件",
    "connector_call" to "调用连接器",
    "learning_feedback" to "学习反馈",
    "project_workspace_status" to "工作区状态",
    "project_workspace_publish" to "发布工作区",
    "list_alarms" to "查看闹钟",
    "list_active_timers" to "查看计时器",
    "get_health_summary" to "健康摘要",
    "get_current_location" to "获取当前位置",
    "get_device_environment" to "设备环境信息",
    "recent_app_activity" to "近期应用活动",
    "app_usage_summary" to "应用使用统计",
    "search_notification_history" to "检索通知历史",
    "search_personal_orders" to "检索个人订单",
    "search_clipboard_history" to "检索剪贴板历史",
    "search_media" to "检索图片与视频",
    "search_audio" to "检索音频文件",
    "search_recordings" to "检索录音",
    "search_files" to "检索本地文件",
    "search_calendar_events" to "检索日历日程",
    "search_contacts" to "检索通讯录",
    "search_call_history" to "检索通话记录",
    "search_messages" to "检索短信",
    "search_downloads" to "检索下载文件",
    "search_notes" to "检索便签",
    "search_coloros_recordings" to "检索系统录音",
    "search_recording_summaries" to "检索录音摘要",
    "search_system_memories" to "检索系统记忆",
    "search_saved_places" to "检索收藏地点",
    "search_qq_chat_images" to "检索 QQ 聊天图片",
    "search_wechat_chat_images" to "检索微信聊天图片",
)

private fun categorizeTool(name: String): BoundaryToolCategory {
    val requirement = AgentToolRequirements.find(name)
    return when {
        name in WEB_TOOL_NAMES -> BoundaryToolCategory.WEB_NETWORK
        name in FILE_TERMINAL_TOOL_NAMES -> BoundaryToolCategory.FILES_TERMINAL
        name in MEMORY_EXTENSION_TOOL_NAMES || name.startsWith("skills_") || name.startsWith("plugin__") ->
            BoundaryToolCategory.MEMORY_EXTENSIONS
        name in PERSONAL_DATA_TOOL_NAMES || name.startsWith("search_") || name.contains("calendar") ->
            BoundaryToolCategory.PERSONAL_DATA
        requirement?.gui == true || requirement?.accessibility == true || name == "release_gui" || name == "search_apps" || name == "get_current_context" ->
            BoundaryToolCategory.SCREEN_CONTROL
        else -> BoundaryToolCategory.SYSTEM_CONTROL
    }
}

private fun boundaryToolLabel(resources: Resources, name: String): String {
    val resolved = toolDisplayName(resources, name)
    if (resolved != name) return resolved
    return BOUNDARY_TOOL_FALLBACK_LABELS[name] ?: name
}

internal class BoundaryToolsSectionState(
    val groupedTools: List<Pair<BoundaryToolCategory, List<Pair<String, String>>>>,
    val query: String,
    val onQueryChange: (String) -> Unit,
    val policy: AgentToolPolicy,
    val loaded: Boolean,
    val saving: Boolean,
    val status: String?,
    val expandedCategories: Set<BoundaryToolCategory>,
    val onToggleCategory: (BoundaryToolCategory) -> Unit,
    val onToggleAllCategories: () -> Unit,
    val processingScope: ToolBoundaryPreferencesStore.ProcessingScope,
    val onProcessingScopeChange: (ToolBoundaryPreferencesStore.ProcessingScope) -> Unit,
    val linkOpenMode: ToolBoundaryPreferencesStore.LinkOpenMode,
    val onLinkOpenModeChange: (ToolBoundaryPreferencesStore.LinkOpenMode) -> Unit,
    val silentAudioExperiment: Boolean,
    val onSilentAudioExperimentChange: (Boolean) -> Unit,
    val filteredGroups: List<Pair<BoundaryToolCategory, List<Pair<String, String>>>>,
    val onToggleTool: (String, Boolean) -> Unit,
) {
    val isSearching: Boolean get() = query.isNotBlank()
    val allExpanded: Boolean get() = groupedTools.isNotEmpty() && expandedCategories.size >= groupedTools.size
    val totalToolCount: Int get() = groupedTools.sumOf { it.second.size }
    val enabledToolCount: Int get() = groupedTools.sumOf { (_, items) -> items.count { (name, _) -> policy.isAllowed(name) } }
}

@Composable
internal fun rememberBoundaryToolsSectionState(
    initialExpandedCategories: Set<BoundaryToolCategory> = emptySet(),
): BoundaryToolsSectionState {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var policy by remember { mutableStateOf(AgentToolPolicy(allowedTools = emptyList())) }
    var loaded by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf<String?>(null) }
    var expandedCategories by remember { mutableStateOf(initialExpandedCategories) }
    var processingScope by remember { mutableStateOf(ToolBoundaryPreferencesStore.processingScope(context)) }
    var linkOpenMode by remember { mutableStateOf(ToolBoundaryPreferencesStore.linkOpenMode(context)) }
    var silentAudioExperiment by remember { mutableStateOf(ToolBoundaryPreferencesStore.silentAudioExperimentEnabled(context)) }

    val groupedTools = remember(context.resources) {
        val allNames = AgentToolRequirements.registeredNames()
        BoundaryToolCategory.entries.mapNotNull { category ->
            val items = allNames
                .filter { categorizeTool(it) == category }
                .map { name -> name to boundaryToolLabel(context.resources, name) }
                .sortedBy { it.second }
            if (items.isEmpty()) null else category to items
        }
    }
    val saveFailed = stringResource(R.string.skills_tools_save_failed)
    LaunchedEffect(Unit) {
        policy = withContext(Dispatchers.IO) { AgentBoundaryStore.load() }
        loaded = true
    }

    val filteredGroups = remember(groupedTools, query) {
        if (query.isBlank()) {
            groupedTools
        } else {
            groupedTools.mapNotNull { (category, items) ->
                val matches = items.filter { (name, label) ->
                    label.contains(query, ignoreCase = true) ||
                        name.contains(query, ignoreCase = true) ||
                        category.title.contains(query, ignoreCase = true)
                }
                if (matches.isEmpty()) null else category to matches
            }
        }
    }

    fun toggleTool(name: String, allowed: Boolean) {
        if (!loaded || saving) return
        val next = policy.copy(
            allowedTools = policy.allowedTools?.let {
                if (allowed) (it + name).distinct() else it
            },
            disallowedTools = if (allowed) {
                policy.disallowedTools - name
            } else {
                (policy.disallowedTools + name).distinct()
            },
        )
        saving = true
        scope.launch {
            try {
                if (withContext(Dispatchers.IO) { AgentBoundaryStore.save(next) }) {
                    policy = next
                    status = null
                } else {
                    status = saveFailed
                }
            } finally {
                saving = false
            }
        }
    }

    return BoundaryToolsSectionState(
        groupedTools = groupedTools,
        query = query,
        onQueryChange = { query = it.take(100) },
        policy = policy,
        loaded = loaded,
        saving = saving,
        status = status,
        expandedCategories = expandedCategories,
        onToggleCategory = { category ->
            expandedCategories = if (category in expandedCategories) {
                expandedCategories - category
            } else {
                expandedCategories + category
            }
        },
        onToggleAllCategories = {
            expandedCategories = if (expandedCategories.size >= groupedTools.size) {
                emptySet()
            } else {
                groupedTools.map { it.first }.toSet()
            }
        },
        processingScope = processingScope,
        onProcessingScopeChange = { next ->
            processingScope = next
            ToolBoundaryPreferencesStore.setProcessingScope(context, next)
        },
        linkOpenMode = linkOpenMode,
        onLinkOpenModeChange = { next ->
            linkOpenMode = next
            ToolBoundaryPreferencesStore.setLinkOpenMode(context, next)
        },
        silentAudioExperiment = silentAudioExperiment,
        onSilentAudioExperimentChange = { enabled ->
            silentAudioExperiment = enabled
            val started = SilentAudioExperimentService.setEnabled(context, enabled)
            if (!started) {
                silentAudioExperiment = ToolBoundaryPreferencesStore.silentAudioExperimentEnabled(context)
                status = "无法启动静音音频实验前台服务"
            }
        },
        filteredGroups = filteredGroups,
        onToggleTool = ::toggleTool,
    )
}

internal fun LazyListScope.customizableToolPermissionsContent(
    state: BoundaryToolsSectionState,
    showSectionHeader: Boolean = true,
    onOpenRuntimeLimits: (() -> Unit)? = null,
) {
    if (showSectionHeader) {
        item(key = "boundary_custom_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                NexoSettingsSectionTitle("工具权限与自定义边界")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 12.dp),
                ) {
                    if (state.totalToolCount > 0) {
                        NexoStatusPill(
                            text = "已放行 ${state.enabledToolCount}/${state.totalToolCount}",
                            tone = if (state.enabledToolCount == state.totalToolCount) {
                                NexoStatusTone.Positive
                            } else {
                                NexoStatusTone.Neutral
                            },
                        )
                    }
                    Text(
                        text = if (state.allExpanded) "全部收起" else "全部展开",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable(onClick = state.onToggleAllCategories)
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
    item(key = "boundary_preferences") {
        NexoSettingsGroup {
            NexoSettingsDropdownPreference(
                items = listOf("允许远程处理", "仅本地处理"),
                selectedIndex = if (state.processingScope == ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY) 1 else 0,
                title = "数据处理范围",
                summary = "控制本次工具与模型数据是否允许离开设备",
                onSelectedIndexChange = { index ->
                    state.onProcessingScopeChange(
                        if (index == 1) ToolBoundaryPreferencesStore.ProcessingScope.LOCAL_ONLY
                        else ToolBoundaryPreferencesStore.ProcessingScope.ALLOW_REMOTE,
                    )
                },
            )
            NexoSettingsDropdownPreference(
                items = listOf("内置浏览器", "外部浏览器"),
                selectedIndex = if (state.linkOpenMode == ToolBoundaryPreferencesStore.LinkOpenMode.EXTERNAL) 1 else 0,
                title = "网页链接打开方式",
                summary = "聊天中的 HTTP(S) 链接默认使用的浏览器",
                onSelectedIndexChange = { index ->
                    state.onLinkOpenModeChange(
                        if (index == 1) ToolBoundaryPreferencesStore.LinkOpenMode.EXTERNAL
                        else ToolBoundaryPreferencesStore.LinkOpenMode.IN_APP,
                    )
                },
            )
            SwitchPreference(
                title = "静音音频保活实验",
                summary = "实验性后台保护，可能增加电量消耗",
                checked = state.silentAudioExperiment,
                onCheckedChange = state.onSilentAudioExperimentChange,
            )
            if (onOpenRuntimeLimits != null) {
                ArrowPreference(
                    title = "运行上限与资源配额",
                    summary = "轮次、并发、上下文压缩、文件与终端资源限制",
                    onClick = onOpenRuntimeLimits,
                )
            }
        }
    }
    item(key = "boundary_search") {
        TextField(
            value = state.query,
            onValueChange = state.onQueryChange,
            label = stringResource(R.string.skills_tools_search_tools),
            useLabelAsPlaceholder = true,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }
    state.status?.let { message ->
        item(key = "boundary_status") {
            Text(
                text = message,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
    }
    if (state.filteredGroups.isEmpty()) {
        item(key = "boundary_empty") {
            Text(
                text = "未找到匹配的工具",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            )
        }
    }
    state.filteredGroups.forEach { (category, items) ->
        item(key = "boundary_group_${category.name}") {
            val expanded = state.isSearching || category in state.expandedCategories
            val enabledCount = items.count { (name, _) -> state.policy.isAllowed(name) }
            NexoSettingsGroup {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { state.onToggleCategory(category) }
                        .padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    NexoIconTile(icon = category.icon, tone = category.tone)
                    Text(
                        text = category.title,
                        style = MiuixTheme.textStyles.body1,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    NexoStatusPill(
                        text = "$enabledCount/${items.size}",
                        tone = if (enabledCount == items.size) NexoStatusTone.Positive else NexoStatusTone.Neutral,
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (expanded) "收起" else "展开",
                        modifier = Modifier.size(18.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                AnimatedVisibility(visible = expanded) {
                    Column {
                        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                        items.forEach { (name, label) ->
                            val blockedByGroup = !AgentToolPolicy(
                                disallowedTools = state.policy.disallowedTools.filter { it != name },
                            ).isAllowed(name)
                            val requiresRoot = AgentToolRequirements.find(name)?.rootRequirement == RootRequirement.REQUIRED
                            val summaryText = when {
                                blockedByGroup -> "已被全局开关禁用"
                                requiresRoot -> "需 Root 授权"
                                else -> null
                            }
                            SwitchPreference(
                                title = label,
                                summary = summaryText,
                                checked = state.policy.isAllowed(name),
                                enabled = state.loaded && !state.saving && !blockedByGroup,
                                onCheckedChange = { allowed -> state.onToggleTool(name, allowed) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Tool permissions are intentionally separate from prompt templates: a prompt may shape behavior,
 * but tool access remains an explicit boundary decision.
 */
@Composable
internal fun BoundaryToolsScreen(onBack: () -> Unit) {
    var showRuntimeLimits by remember { mutableStateOf(false) }
    val state = rememberBoundaryToolsSectionState(
        initialExpandedCategories = setOf(BoundaryToolCategory.SCREEN_CONTROL),
    )

    EntryBackHandler(enabled = showRuntimeLimits) { showRuntimeLimits = false }
    if (showRuntimeLimits) {
        io.github.mangi.nexo.ui.screens.permissions.RuntimeLimitsSettingsScreen(onBack = { showRuntimeLimits = false })
        return
    }
    EntryBackHandler { onBack() }
    MiuixScaffoldPage(
        title = stringResource(R.string.skills_tools_permission_title),
        onBack = onBack,
    ) {
        customizableToolPermissionsContent(
            state = state,
            showSectionHeader = false,
            onOpenRuntimeLimits = { showRuntimeLimits = true },
        )
    }
}
