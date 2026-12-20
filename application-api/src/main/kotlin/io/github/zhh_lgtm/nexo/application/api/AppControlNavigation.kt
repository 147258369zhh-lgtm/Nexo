package io.github.zhh_lgtm.nexo.application.api

/** Navigation operations shared by the software-control registry and its clients. */
object AppControlNavigation {
    class Page internal constructor(
        val id: String, val title: String, val category: String, val summary: String,
        private val key: String, val parameter: String? = null,
    ) {
        fun route(value: String? = null): String {
            if (parameter == null) return key
            val normalized = value.orEmpty().trim()
            require(normalized.isNotEmpty() && normalized.length <= 256 && normalized.none(Char::isISOControl)) {
                "$parameter 无效"
            }
            return "$key:$normalized"
        }
    }

    val pages = listOf(
        Page("navigation.home", "返回对话", "导航", "打开主对话页面", "home"),
        Page("navigation.models", "模型提供商", "模型", "管理在线模型、备用模型和提供商", "models"),
        Page("navigation.local_models", "本地模型", "模型", "打开本地文本、视觉、语音和向量模型中心", "local_models"),
        Page("navigation.memory", "记忆与自学习", "智能", "查看分层记忆、整理候选与自学习策略", "memory"),
        Page("navigation.capabilities", "能力中心", "智能", "管理 Skill、MCP、连接器和工具边界", "capabilities"),
        Page("navigation.skills", "Skills", "智能", "管理已安装 Skill", "skills"),
        Page("navigation.mcp", "MCP 服务", "智能", "管理 MCP 服务及工具授权", "mcp"),
        Page("navigation.prompt_injection", "提示词注入", "智能", "管理全局、Agent、会话与会议室提示词", "prompt_injection"),
        Page("navigation.api_connectors", "REST API 连接", "智能", "管理 OAuth 与 REST API 外部能力", "api_connectors"),
        Page("navigation.automations", "自动任务", "自动化", "创建和查看自动任务及运行记录", "automations"),
        Page("navigation.subagents", "子 Agent", "智能", "管理子 Agent、角色指令和工具权限", "subagents"),
        Page("navigation.learning", "自学习策略", "智能", "打开分层记忆与整理策略；做事方法由能力中心的 Skill 进化管理", "learning"),
        Page("navigation.a2a", "A2A Agent", "自动化", "连接其他设备或 Agent", "a2a"),
        Page("navigation.metrics", "运行统计", "统计", "查看 Token、工具执行与运行轨迹", "metrics"),
        Page("navigation.permissions", "权限与边界", "系统", "检查无障碍、Root、悬浮窗和工具权限", "permissions"),
        Page("navigation.speech", "语音设置", "语音", "设置语音识别、合成与自动朗读", "speech"),
        Page("navigation.speech_recognition", "语音识别", "语音", "设置识别服务与模型", "speech_recognition"),
        Page("navigation.speech_synthesis", "语音合成", "语音", "设置合成模型、音色与播放", "speech_synthesis"),
        Page("navigation.system_enhance", "系统增强", "系统", "管理接管、无障碍与系统增强能力", "system_enhance"),
        Page("navigation.characters", "角色", "智能", "管理角色、人设与剧情记忆", "characters"),
        Page("navigation.workspace", "项目文件", "文件", "打开项目文件与共享目录", "workspace"),
        Page("navigation.projects", "项目", "文件", "管理项目专属文件夹", "projects"),
        Page("navigation.shared_folders", "共享文件夹", "文件", "管理 Android 与 Linux 工作区共享目录", "shared_folders"),
        Page("navigation.backup", "数据备份", "系统", "导出、导入、自动备份与恢复", "backup"),
        Page("navigation.terminal", "终端", "系统", "打开设备或 Linux 终端", "terminal"),
        Page("navigation.settings_history", "设置变更历史", "系统", "查看设置变更和撤销记录", "settings_history"),
        Page("navigation.settings", "设置", "系统", "打开全部软件设置", "settings"),
        Page("navigation.model_provider", "打开模型提供商", "模型", "按提供商 ID 打开模型提供商详情", "model_provider", "providerId"),
        Page("navigation.mcp_server", "打开 MCP 服务", "智能", "按服务 ID 打开 MCP 详情与工具目录", "mcp_server", "serverId"),
        Page("navigation.meeting_room", "打开会议室", "智能", "按会议室 ID 打开对话空间", "meeting_room", "roomId"),
        Page("navigation.plugins", "插件与小应用", "智能", "打开插件与 Mini App 中心", "plugins"),
        Page("navigation.plugin_detail", "打开插件偏好与详情", "智能", "按插件 ID 打开插件偏好设置页", "plugin_detail", "pluginId"),
        Page("navigation.plugin_app", "打开 Mini App", "智能", "按插件 ID 直接启动并展示对应 Mini App 界面", "plugin_app", "pluginId"),
    )
}
