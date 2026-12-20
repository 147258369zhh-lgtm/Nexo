package io.github.mangi.nexo.ui.components

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.fork.meeting.MeetingRoomSummaryRow
import io.github.mangi.nexo.ui.model.ConversationSummaryUi
import io.github.mangi.nexo.ui.navigation.AppRoute
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class PaneQuickJumpActions(
    val onNavigateRoute: (AppRoute) -> Unit,
)

internal val LocalPaneQuickJump = staticCompositionLocalOf<PaneQuickJumpActions?> { null }

internal data class PaneShortcutCatalogItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val keywords: String,
    val icon: ImageVector,
    val route: AppRoute,
)

private val PaneShortcutCatalog = listOf(
    PaneShortcutCatalogItem(
        id = "capability",
        title = "扩展中心",
        subtitle = "Skills · MCP · 连接 · 插件",
        keywords = "扩展 能力 skill skills mcp 插件 市场 连接器 capability",
        icon = Icons.Rounded.Inventory2,
        route = AppRoute.CapabilityCenter,
    ),
    PaneShortcutCatalogItem(
        id = "automation",
        title = "自动任务与建议",
        subtitle = "定时计划 · 条件触发 · 早晚报",
        keywords = "自动任务 定时 计划 触发 自动化 建议 早晚报 task automation cron",
        icon = Icons.Rounded.Schedule,
        route = AppRoute.TaskCenter,
    ),
    PaneShortcutCatalogItem(
        id = "app_control",
        title = "软件管家",
        subtitle = "对话式调整软件设置与审计回滚",
        keywords = "软件管家 管家 审计 回滚 控制 butler control",
        icon = Icons.Rounded.SmartToy,
        route = AppRoute.AppControlCenter,
    ),
    PaneShortcutCatalogItem(
        id = "characters",
        title = "角色与指令",
        subtitle = "角色卡库 · 人设 · 提示词注入",
        keywords = "角色 人设 指令 提示词 剧情 character prompt",
        icon = Icons.Rounded.Description,
        route = AppRoute.Characters,
    ),
    PaneShortcutCatalogItem(
        id = "models",
        title = "模型与服务商",
        subtitle = "API 密钥 · 模型列表 · 角色模型绑定",
        keywords = "模型 服务商 api key openai gemini claude deepseek provider",
        icon = Icons.Rounded.Memory,
        route = AppRoute.ModelProviders,
    ),
    PaneShortcutCatalogItem(
        id = "local_models",
        title = "本地模型",
        subtitle = "离线推理 · GGUF 下载与管理",
        keywords = "本地模型 离线 gguf llama local",
        icon = Icons.Rounded.Memory,
        route = AppRoute.LocalModels,
    ),
    PaneShortcutCatalogItem(
        id = "appearance",
        title = "外观与主题",
        subtitle = "全透晶玻 · 柔雾毛玻璃 · 深浅色与字号",
        keywords = "外观 主题 玻璃 液态玻璃 毛玻璃 全透晶玻 深色 字体 appearance glass",
        icon = Icons.Rounded.Palette,
        route = AppRoute.AppearanceSettings,
    ),
    PaneShortcutCatalogItem(
        id = "speech",
        title = "语音与朗读",
        subtitle = "语音识别听写 · TTS 自动播报",
        keywords = "语音 听写 朗读 麦克风 tts stt asr voice",
        icon = Icons.Rounded.Mic,
        route = AppRoute.SpeechSettings,
    ),
    PaneShortcutCatalogItem(
        id = "memory",
        title = "记忆文档",
        subtitle = "长期记忆 · 经验学习与范围管理",
        keywords = "记忆 学习 经验 memory",
        icon = Icons.Rounded.AutoAwesome,
        route = AppRoute.Memory,
    ),
    PaneShortcutCatalogItem(
        id = "workspace",
        title = "文件与归档",
        subtitle = "工作区文件 · 会话归档与清理",
        keywords = "项目 工作空间 文件夹 目录 归档 workspace project archive",
        icon = Icons.Rounded.FolderOpen,
        route = AppRoute.Workspace,
    ),
    PaneShortcutCatalogItem(
        id = "terminal",
        title = "内置终端",
        subtitle = "本地命令行交互与环境工具",
        keywords = "终端 命令行 shell bash terminal",
        icon = Icons.Rounded.Terminal,
        route = AppRoute.Terminal,
    ),
    PaneShortcutCatalogItem(
        id = "permissions",
        title = "权限与安全",
        subtitle = "审批策略 · 系统通道 · 工具边界",
        keywords = "权限 安全 审批 授权 工具 无障碍 悬浮窗 边界 security approval tools permission",
        icon = Icons.Rounded.VerifiedUser,
        route = AppRoute.Permissions,
    ),
    PaneShortcutCatalogItem(
        id = "backup",
        title = "备份与恢复",
        subtitle = "全量数据导出与导入恢复",
        keywords = "备份 恢复 导出 导入 backup restore",
        icon = Icons.Rounded.Backup,
        route = AppRoute.DataBackup,
    ),
    PaneShortcutCatalogItem(
        id = "settings",
        title = "系统设置",
        subtitle = "查看全部软件配置项",
        keywords = "设置 配置 settings",
        icon = Icons.Rounded.Settings,
        route = AppRoute.Settings,
    ),
)

internal data class PaneGlobalQuickSearchResult(
    val shortcuts: List<PaneShortcutCatalogItem> = emptyList(),
    val crossMeetings: List<MeetingRoomSummaryRow> = emptyList(),
    val crossChats: List<ConversationSummaryUi> = emptyList(),
) {
    val hasAny: Boolean
        get() = shortcuts.isNotEmpty() || crossMeetings.isNotEmpty() || crossChats.isNotEmpty()
}

@Composable
internal fun rememberPaneGlobalQuickSearch(
    context: Context,
    rawQuery: String,
    searchingChatsMode: Boolean,
    allMeetingRooms: List<MeetingRoomSummaryRow>,
    allConversations: List<ConversationSummaryUi>,
    quickJumpAvailable: Boolean,
): PaneGlobalQuickSearchResult {
    val trimmed = rawQuery.trim()
    return remember(trimmed, searchingChatsMode, allMeetingRooms, allConversations, quickJumpAvailable) {
        if (trimmed.isEmpty()) {
            PaneGlobalQuickSearchResult()
        } else {
            val crossMeetings = if (searchingChatsMode) {
                allMeetingRooms
                    .filter { it.archivedAt == null }
                    .filter {
                        it.title.contains(trimmed, ignoreCase = true) ||
                            it.hostProfile.contains(trimmed, ignoreCase = true)
                    }
                    .take(4)
            } else {
                emptyList()
            }
            val crossChats = if (!searchingChatsMode) {
                allConversations
                    .filter {
                        it.title.contains(trimmed, ignoreCase = true) ||
                            it.preview.contains(trimmed, ignoreCase = true)
                    }
                    .take(4)
            } else {
                emptyList()
            }
            val shortcuts = if (quickJumpAvailable) {
                PaneShortcutCatalog.filter { item ->
                    item.title.contains(trimmed, ignoreCase = true) ||
                        item.subtitle.contains(trimmed, ignoreCase = true) ||
                        item.keywords.contains(trimmed, ignoreCase = true)
                }.take(5)
            } else {
                emptyList()
            }
            PaneGlobalQuickSearchResult(
                shortcuts = shortcuts,
                crossMeetings = crossMeetings,
                crossChats = crossChats,
            )
        }
    }
}

internal fun LazyListScope.paneGlobalQuickSearchItems(
    context: Context,
    result: PaneGlobalQuickSearchResult,
    quickJump: PaneQuickJumpActions?,
    onSelectConversation: (String) -> Unit,
    onSelectMeeting: (String) -> Unit,
) {
    if (!result.hasAny) return

    if (result.crossMeetings.isNotEmpty()) {
        item(key = "quick_search_meetings_header") {
            PaneQuickSectionLabel("会议室")
        }
        items(result.crossMeetings, key = { "quick_meeting:${it.id}" }) { room ->
            PaneQuickResultRow(
                icon = Icons.Rounded.Groups,
                title = room.title.ifBlank { "未命名会议室" },
                subtitle = "主持人：${room.hostProfile}",
                onClick = { onSelectMeeting(room.id) },
            )
        }
    }

    if (result.crossChats.isNotEmpty()) {
        item(key = "quick_search_chats_header") {
            PaneQuickSectionLabel("会话")
        }
        items(result.crossChats, key = { "quick_chat:${it.id}" }) { chat ->
            PaneQuickResultRow(
                icon = Icons.AutoMirrored.Rounded.Chat,
                title = chat.title.ifBlank { "新对话" },
                subtitle = chat.preview.takeIf(String::isNotBlank) ?: "点击打开该对话",
                onClick = { onSelectConversation(chat.id) },
            )
        }
    }

    if (result.shortcuts.isNotEmpty() && quickJump != null) {
        item(key = "quick_search_shortcuts_header") {
            PaneQuickSectionLabel("功能与设置直达")
        }
        items(result.shortcuts, key = { "quick_route:${it.id}" }) { shortcut ->
            PaneQuickResultRow(
                icon = shortcut.icon,
                title = shortcut.title,
                subtitle = shortcut.subtitle,
                onClick = { quickJump.onNavigateRoute(shortcut.route) },
            )
        }
    }
}

@Composable
private fun PaneQuickSectionLabel(title: String) {
    Text(
        text = title,
        style = MiuixTheme.textStyles.footnote2,
        fontWeight = FontWeight.SemiBold,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
    )
}

@Composable
private fun PaneQuickResultRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .nexoPressScale(interaction, enabled = true, pressedScale = 0.97f, label = "pane-quick-$title")
            .nexoControlSurface(
                cornerRadius = 14.dp,
                accent = scheme.primary,
                elevated = false,
                pressed = pressed,
                shadowElevation = 0.dp,
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .nexoControlSurface(
                    cornerRadius = 9.dp,
                    accent = scheme.primary,
                    elevated = false,
                    shadowElevation = 0.dp,
                ),
            contentAlignment = Alignment.Center,
        ) {
            NexoSculptedIcon(
                icon = icon,
                contentDescription = null,
                tint = scheme.primary,
                size = 16.dp,
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MiuixTheme.textStyles.footnote2,
                color = scheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = scheme.onSurfaceVariantSummary,
            modifier = Modifier.size(16.dp),
        )
    }
}
