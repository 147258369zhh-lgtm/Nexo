package io.github.zhh_lgtm.nexo.ui.settings

import androidx.compose.ui.graphics.vector.ImageVector
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons

enum class SettingsTint { Blue, Orange, Green, Yellow }

sealed interface SettingsEntry {
    val key: String
    val title: String
}

enum class SettingsCategory(val title: String) {
    Models("模型与语音"),
    Agents("智能体与扩展"),
    Security("安全、系统与环境"),
    Appearance("外观、数据与关于"),
}

// Resolve the vector inside the lazy item. Opening settings must not construct every glyph.
enum class SettingsDestination(
    val category: SettingsCategory,
    override val title: String,
    val tint: SettingsTint,
    val icon: () -> ImageVector,
) : SettingsEntry {
    ModelProviders(SettingsCategory.Models, "云端模型与路由", SettingsTint.Blue, { NexoIcons.Cloud }),
    LocalModels(SettingsCategory.Models, "本地离线模型", SettingsTint.Blue, { NexoIcons.Memory }),
    CapabilitySettings(SettingsCategory.Models, "语音与多模态", SettingsTint.Orange, { NexoIcons.AutoAwesome }),

    Memory(SettingsCategory.Agents, "记忆与自学习", SettingsTint.Orange, { NexoIcons.MirroredMenuBook }),
    Characters(SettingsCategory.Agents, "角色库", SettingsTint.Orange, { NexoIcons.Face }),
    PromptInjection(SettingsCategory.Agents, "指令注入", SettingsTint.Blue, { NexoIcons.EditNote }),
    Subagents(SettingsCategory.Agents, "子智能体", SettingsTint.Blue, { NexoIcons.AccountTree }),
    CapabilityCenter(SettingsCategory.Agents, "扩展中心", SettingsTint.Green, { NexoIcons.Apps }),
    ProactiveAssistant(SettingsCategory.Agents, "主动助手", SettingsTint.Orange, { NexoIcons.NotificationsActive }),
    TaskCenter(SettingsCategory.Agents, "自动任务", SettingsTint.Yellow, { NexoIcons.Schedule }),
    AgentMetrics(SettingsCategory.Agents, "运行统计与费用", SettingsTint.Green, { NexoIcons.BarChart }),

    Permissions(SettingsCategory.Security, "权限与安全", SettingsTint.Blue, { NexoIcons.VerifiedUser }),
    LinuxEnvironment(SettingsCategory.Security, "系统与环境", SettingsTint.Orange, { NexoIcons.Terminal }),
    TailscaleNetwork(SettingsCategory.Security, "Tailscale 组网", SettingsTint.Blue, { NexoIcons.Hub }),
    SystemEnhance(SettingsCategory.Security, "Root 与系统增强", SettingsTint.Green, { NexoIcons.AdminPanelSettings }),

    AppearanceSettings(SettingsCategory.Appearance, "外观与材质", SettingsTint.Orange, { NexoIcons.Palette }),
    Workspace(SettingsCategory.Appearance, "文件与归档", SettingsTint.Orange, { NexoIcons.FolderOpen }),
    DataBackup(SettingsCategory.Appearance, "备份、恢复与迁移", SettingsTint.Blue, { NexoIcons.Backup }),
    About(SettingsCategory.Appearance, "关于、更新与诊断", SettingsTint.Blue, { NexoIcons.Info }),
    ;

    override val key get() = "settings_row_$name"
}

data class SettingsSearchHit(
    val catalogIndex: Int,
    override val title: String,
    val group: String,
    val open: () -> Unit,
) : SettingsEntry {
    override val key get() = "settings_hit_$catalogIndex"
}

data class SettingsSummary(val text: String? = null, val pendingCount: Int? = null)

internal data class SettingsGroup(val key: String, val title: String, val rows: List<SettingsEntry>) {
    val rowIndices: Map<Any, Int> = buildMap {
        rows.forEachIndexed { index, entry -> put(entry.key, index) }
    }
}

internal val settingsHomeGroups = SettingsCategory.entries.map { category ->
    SettingsGroup(
        key = "settings_section_${category.name}",
        title = category.title,
        rows = SettingsDestination.entries.filter { it.category == category },
    )
}

internal fun settingsGroups(searching: Boolean, hits: List<SettingsSearchHit>): List<SettingsGroup> = when {
    !searching -> settingsHomeGroups
    hits.isEmpty() -> emptyList()
    else -> listOf(SettingsGroup("settings_search_results", "找到 ${hits.size} 个功能模块", hits))
}
