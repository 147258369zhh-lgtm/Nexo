package io.github.mangi.nexo.ui

import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.mangi.nexo.ui.navigation.SettingsNavigationHints

internal sealed interface SettingsSearchTarget {
    data class Route(
        val route: AppRoute,
        val permissionsTab: Int? = null,
        val appearanceTab: Int? = null,
    ) : SettingsSearchTarget

    data object PendingApprovalInbox : SettingsSearchTarget
}

internal data class SettingsSearchEntry(
    val title: String,
    val group: String,
    val keywords: String,
    val target: SettingsSearchTarget,
)

private val SETTINGS_SEARCH_SPLIT = Regex("[\\s、，,。./\\\\|·:：;；]+")
private val SETTINGS_SEARCH_STRIP = Regex("[\\s、，,。./\\\\|·:：;；()（）\\-_+]+")

internal fun defaultSettingsSearchEntries(
    modelProvidersTitle: String = "云端模型与路由",
    memoryTitle: String = "记忆与自学习",
    taskCenterTitle: String = "自动任务与建议",
    metricsTitle: String = "运行统计与费用",
    skillsTitle: String = "Skills 技能",
    mcpTitle: String = "MCP 服务",
    a2aTitle: String = "A2A Agent",
    toolsTitle: String = "工具能力清单",
    linuxTitle: String = "Linux 环境与远程开发",
    permissionsTitle: String = "系统通道与授权",
    enhanceTitle: String = "Root 与系统增强",
    assistantTitle: String = "系统助理与手势",
    meetingTitle: String = "会议室设置",
    appearanceTitle: String = "外观与材质",
    typographyTitle: String = "消息排版",
    archiveTitle: String = "会话归档与清理",
    backupTitle: String = "备份、恢复与迁移",
    aboutTitle: String = "关于、更新与诊断",
): List<SettingsSearchEntry> = listOf(
    // 1. 模型与语音
    SettingsSearchEntry(
        title = modelProvidersTitle,
        group = "模型与语音",
        keywords = "模型 换模型 提供商 模型提供商 路由 接口 连接 api openai gemini claude deepseek grok qwen 千问 豆包 硅基流动 中转站 上下文 窗口 model provider",
        target = SettingsSearchTarget.Route(AppRoute.ModelProviders),
    ),
    SettingsSearchEntry(
        title = "模型备用池与推理策略",
        group = "模型与语音 / 云端模型与路由",
        keywords = "模型备用池 备用池 故障备用链 全局模型顺序 候选模型 自动切换 故障回退 模型策略 默认推理与运行 会话子智能体 思考强度 推理强度 深度思考 上下文压缩 fallback pool",
        target = SettingsSearchTarget.Route(AppRoute.ModelProviders),
    ),
    SettingsSearchEntry(
        title = "喜鹊聚合账号",
        group = "模型与语音 / 云端模型与路由",
        keywords = "喜鹊 聚合账号 登录 免费额度 平台账号 国内平台 海外账号 magpie account",
        target = SettingsSearchTarget.Route(AppRoute.MagpieAccounts),
    ),
    SettingsSearchEntry(
        title = "社区模型目录",
        group = "模型与语音 / 云端模型与路由",
        keywords = "社区目录 模型市场 预设提供商 快捷导入 一键添加 community catalog",
        target = SettingsSearchTarget.Route(AppRoute.CommunityCatalog),
    ),
    SettingsSearchEntry(
        title = "本地离线模型",
        group = "模型与语音",
        keywords = "本地 本地模型 离线模型 离线 推理 gguf mnn litert 端侧 向量 embedding 崩溃保护 单槽 local model",
        target = SettingsSearchTarget.Route(AppRoute.LocalModels),
    ),
    SettingsSearchEntry(
        title = "语音与多模态",
        group = "模型与语音",
        keywords = "语音 多模态 云工具 能力配置 ocr 文档 表格 翻译 生图 生图模型 绘图 改图 图片 视频 视频模型 音乐 音乐模型 向量 网页 搜索 抓取 听写 识别 朗读 播报 合成 tts asr capability cloud search fetch",
        target = SettingsSearchTarget.Route(AppRoute.CapabilitySettings),
    ),
    SettingsSearchEntry(
        title = "云工具与多模态生成",
        group = "模型与语音 / 语音与多模态",
        keywords = "云工具 生图 生图模型 文生图 改图 图片生成 视频生成 视频模型 音乐生成 音乐模型 语音合成 ocr 文档解析 翻译 cloud media image video music",
        target = SettingsSearchTarget.Route(AppRoute.CloudToolsSettings),
    ),
    SettingsSearchEntry(
        title = "网页工具与搜索引擎",
        group = "模型与语音 / 语音与多模态",
        keywords = "网页工具 联网搜索 搜索引擎 网页抓取 爬虫 tavily serper bing google duckduckgo web search fetch",
        target = SettingsSearchTarget.Route(AppRoute.WebToolsSettings),
    ),
    SettingsSearchEntry(
        title = "语音识别与朗读",
        group = "模型与语音 / 语音与多模态",
        keywords = "语音 听写 识别 朗读 播报 合成 麦克风 双工 语音对话 tts asr stt speech voice",
        target = SettingsSearchTarget.Route(AppRoute.SpeechSettings),
    ),
    SettingsSearchEntry(
        title = "语音识别 (ASR)",
        group = "模型与语音 / 语音与多模态",
        keywords = "语音识别 听写 转文字 麦克风 asr stt speech recognition",
        target = SettingsSearchTarget.Route(AppRoute.SpeechRecognition),
    ),
    SettingsSearchEntry(
        title = "语音合成与朗读 (TTS)",
        group = "模型与语音 / 语音与多模态",
        keywords = "语音合成 朗读 播报 音色 发音人 tts speech synthesis",
        target = SettingsSearchTarget.Route(AppRoute.SpeechSynthesis),
    ),
    SettingsSearchEntry(
        title = "语音 OSS 对象存储",
        group = "模型与语音 / 语音与多模态",
        keywords = "语音oss oss 录音上传 对象存储 阿里云oss 七牛云 存储桶 speech oss",
        target = SettingsSearchTarget.Route(AppRoute.SpeechOss),
    ),
    SettingsSearchEntry(
        title = "服务账户与凭据",
        group = "模型与语音 / 多模态与云工具",
        keywords = "服务账户 凭据 密钥 账号 阿里云 百炼 腾讯云 百度 火山 讯飞 oss 搜索 独立第三方 credentials service connections",
        target = SettingsSearchTarget.Route(AppRoute.ServiceConnections()),
    ),

    // 2. 智能体与扩展
    SettingsSearchEntry(
        title = memoryTitle,
        group = "智能体与扩展",
        keywords = "记忆 长期记忆 知识库 自学习 知识图谱 向量 冲突 小布 memory learning knowledge",
        target = SettingsSearchTarget.Route(AppRoute.Memory),
    ),
    SettingsSearchEntry(
        title = "自学习与经验演化",
        group = "智能体与扩展 / 记忆与自学习",
        keywords = "自学习 自我学习 经验 反馈 偏好 复盘 演化 self learning feedback",
        target = SettingsSearchTarget.Route(AppRoute.SelfLearning),
    ),
    SettingsSearchEntry(
        title = "角色库",
        group = "智能体与扩展",
        keywords = "角色 人设 角色卡 剧情 扮演 character roleplay",
        target = SettingsSearchTarget.Route(AppRoute.Characters),
    ),
    SettingsSearchEntry(
        title = "我的人设",
        group = "智能体与扩展 / 角色库",
        keywords = "我的人设 用户画像 称呼 身份 个人设定 persona profile",
        target = SettingsSearchTarget.Route(AppRoute.CharacterPersona),
    ),
    SettingsSearchEntry(
        title = "指令注入",
        group = "智能体与扩展",
        keywords = "指令 提示词 系统提示词 提示词注入 注入 模板 模型模组 模组 实验室 prompt injection module system",
        target = SettingsSearchTarget.Route(AppRoute.PromptInjection),
    ),
    SettingsSearchEntry(
        title = "子智能体",
        group = "智能体与扩展",
        keywords = "子智能体 会话子智能体 多智能体 委派 分担 并发 模型备用池 subagent agent",
        target = SettingsSearchTarget.Route(AppRoute.Subagents),
    ),
    SettingsSearchEntry(
        title = "扩展中心",
        group = "智能体与扩展",
        keywords = "扩展 能力中心 扩展中心 插件 市场 capabilities extension",
        target = SettingsSearchTarget.Route(AppRoute.CapabilityCenter),
    ),
    SettingsSearchEntry(
        title = "插件与微应用",
        group = "智能体与扩展 / 扩展中心",
        keywords = "插件 微应用 工坊 锻造 沙箱 热重载 扩展 plugin plugin2 miniapp forge",
        target = SettingsSearchTarget.Route(AppRoute.Plugin2Center),
    ),
    SettingsSearchEntry(
        title = skillsTitle,
        group = "智能体与扩展 / 扩展中心",
        keywords = "技能 技能库 演化 进化 发现 市场 github skill skills",
        target = SettingsSearchTarget.Route(AppRoute.Skills),
    ),
    SettingsSearchEntry(
        title = mcpTitle,
        group = "智能体与扩展 / 扩展中心",
        keywords = "mcp mcp服务 服务 工具 温会话 oauth server",
        target = SettingsSearchTarget.Route(AppRoute.McpServers),
    ),
    SettingsSearchEntry(
        title = "邮箱与网盘",
        group = "智能体与扩展 / 扩展中心",
        keywords = "连接 外部连接 连接器 协作 邮箱 邮件 网盘 mail imap smtp 115 123 clouddrive oauth connector",
        target = SettingsSearchTarget.Route(AppRoute.ConnectorCenter),
    ),
    SettingsSearchEntry(
        title = "REST API 连接",
        group = "智能体与扩展 / 扩展中心",
        keywords = "api rest openapi 接口 连接 webhook oauth connector",
        target = SettingsSearchTarget.Route(AppRoute.ApiConnectors),
    ),
    SettingsSearchEntry(
        title = a2aTitle,
        group = "智能体与扩展 / 扩展中心",
        keywords = "a2a 远程 远程智能体 智能体 配对 协作 remote agent",
        target = SettingsSearchTarget.Route(AppRoute.A2AAgents),
    ),
    SettingsSearchEntry(
        title = taskCenterTitle,
        group = "智能体与扩展",
        keywords = "自动任务 定时任务 定时 触发 计划 计划任务 闹钟 工作流 建议 workflow automation task cron schedule",
        target = SettingsSearchTarget.Route(AppRoute.TaskCenter),
    ),
    SettingsSearchEntry(
        title = "主动助手与早晚报",
        group = "智能体与扩展 / 主动助手",
        keywords = "主动助手 主动建议 主动提醒 早晚报 早报 晚报 简报 提案 proactive digest proposal",
        target = SettingsSearchTarget.Route(AppRoute.ProactiveAssistant),
    ),
    SettingsSearchEntry(
        title = "会议室",
        group = "智能体与扩展 / 协作",
        keywords = "会议室 多人会议 圆桌 群聊 讨论 多智能体协作 meeting room",
        target = SettingsSearchTarget.Route(AppRoute.MeetingRooms()),
    ),
    SettingsSearchEntry(
        title = meetingTitle,
        group = "会议室 / 右上角菜单",
        keywords = "会议室 会议室设置 会议 主持人 并行 主agent 模型备用池 协作 meeting settings",
        target = SettingsSearchTarget.Route(AppRoute.MeetingSettings),
    ),
    SettingsSearchEntry(
        title = metricsTitle,
        group = "智能体与扩展",
        keywords = "运行统计 运行概览 统计 费用 token token速度 速度趋势 折线图 耗时 用量 价格 statistics metrics cost speed",
        target = SettingsSearchTarget.Route(AppRoute.AgentMetrics),
    ),
    SettingsSearchEntry(
        title = "模型单价与计价表",
        group = "智能体与扩展 / 运行统计与费用",
        keywords = "单价 计价 计费 价格表 费用估算 汇率 token pricing cost",
        target = SettingsSearchTarget.Route(AppRoute.AgentTokenPricing),
    ),

    // 3. 安全、系统与环境
    SettingsSearchEntry(
        title = "权限与安全",
        group = "安全、系统与环境",
        keywords = "权限 安全 审批 审批模式 策略 红线 受保护应用 支付 偏好 完全访问 智能审批 手动审批 approval policy redline permission",
        target = SettingsSearchTarget.Route(
            route = AppRoute.Permissions,
            permissionsTab = SettingsNavigationHints.PERMISSIONS_TAB_APPROVAL,
        ),
    ),
    SettingsSearchEntry(
        title = "待审批收件箱",
        group = "安全、系统与环境 / 权限与安全",
        keywords = "待审批 收件箱 挂起 批准 拒绝 a2a pending approval inbox",
        target = SettingsSearchTarget.PendingApprovalInbox,
    ),
    SettingsSearchEntry(
        title = permissionsTitle,
        group = "安全、系统与环境 / 权限与安全",
        keywords = "系统权限 授权 通道 3级 无障碍 悬浮窗 通知权限 无线adb root permission channel accessibility overlay adb",
        target = SettingsSearchTarget.Route(
            route = AppRoute.Permissions,
            permissionsTab = SettingsNavigationHints.PERMISSIONS_TAB_SYSTEM,
        ),
    ),
    SettingsSearchEntry(
        title = "工具权限与精细边界",
        group = "安全、系统与环境 / 权限与安全",
        keywords = "工具权限 工具边界 精细控权 自定义权限 单个工具 数据处理范围 仅本地处理 链接打开方式 静音保活 运行上限 资源配额 虚拟屏 虚拟屏幕 小悬浮框 设备直控 浏览器 tools boundary permission",
        target = SettingsSearchTarget.Route(
            route = AppRoute.Permissions,
            permissionsTab = SettingsNavigationHints.PERMISSIONS_TAB_TOOLS,
        ),
    ),
    SettingsSearchEntry(
        title = "工具边界",
        group = "安全、系统与环境 / 权限与安全",
        keywords = "工具权限 边界 虚拟屏 虚拟屏幕 小悬浮框 悬浮框 设备直控 浏览器 数据处理范围 运行上限 配额 tools boundary device",
        target = SettingsSearchTarget.Route(AppRoute.ToolsAndDevices),
    ),
    SettingsSearchEntry(
        title = toolsTitle,
        group = "安全、系统与环境 / 权限与安全",
        keywords = "工具 目录 清单 能力清单 tools catalog",
        target = SettingsSearchTarget.Route(AppRoute.Tools),
    ),
    SettingsSearchEntry(
        title = "软件管家与应用控制",
        group = "安全、系统与环境 / 设备控制",
        keywords = "软件管家 应用管理 应用控制 冻结 卸载 启停应用 白名单 app control center",
        target = SettingsSearchTarget.Route(AppRoute.AppControlCenter),
    ),
    SettingsSearchEntry(
        title = "内置浏览器",
        group = "安全、系统与环境 / 工具",
        keywords = "内置浏览器 浏览器 网页 会话 cookie browser webview",
        target = SettingsSearchTarget.Route(AppRoute.Browser()),
    ),
    SettingsSearchEntry(
        title = linuxTitle,
        group = "安全、系统与环境",
        keywords = "linux linux环境 ubuntu debian chroot proot selinux 能力包 音视频 科学计算 终端 环境 rootfs",
        target = SettingsSearchTarget.Route(AppRoute.LinuxEnvironment),
    ),
    SettingsSearchEntry(
        title = "远程开发 SSH / WebDAV",
        group = "安全、系统与环境 / Linux 环境与远程开发",
        keywords = "远程开发 ssh webdav sftp remote dev 端口 映射",
        target = SettingsSearchTarget.Route(AppRoute.LinuxEnvironment),
    ),
    SettingsSearchEntry(
        title = "内置终端",
        group = "安全、系统与环境 / Linux 环境与远程开发",
        keywords = "终端 命令行 shell bash ubuntu terminal",
        target = SettingsSearchTarget.Route(AppRoute.Terminal),
    ),
    SettingsSearchEntry(
        title = "Tailscale 组网",
        group = "安全、系统与环境",
        keywords = "tailscale 组网 内网穿透 虚拟局域网 异地组网 vpn mesh 节点 network",
        target = SettingsSearchTarget.Route(AppRoute.TailscaleNetwork),
    ),
    SettingsSearchEntry(
        title = assistantTitle,
        group = "安全、系统与环境 / Root 与系统增强",
        keywords = "默认助手 系统助理 唤醒 语音唤醒 长按电源键 侧边栏 assistant",
        target = SettingsSearchTarget.Route(AppRoute.DigitalAssistantSettings),
    ),
    SettingsSearchEntry(
        title = "搜索手势与圈选",
        group = "安全、系统与环境 / Root 与系统增强",
        keywords = "搜索手势 圈选 圈选搜索 截屏搜索 悬浮球 search gesture circle",
        target = SettingsSearchTarget.Route(AppRoute.SearchGestureSettings),
    ),
    SettingsSearchEntry(
        title = enhanceTitle,
        group = "安全、系统与环境",
        keywords = "系统增强 root hook lsposed xposed 熔断 软重启 systemizer reboot",
        target = SettingsSearchTarget.Route(AppRoute.SystemEnhance),
    ),

    // 4. 外观、数据与关于
    SettingsSearchEntry(
        title = appearanceTitle,
        group = "外观、数据与关于",
        keywords = "外观 显示 主题 皮肤 经典 玻璃 液态玻璃 材质 颜色 强调色 深色模式 浅色模式 暗黑 appearance theme glass color diy",
        target = SettingsSearchTarget.Route(
            route = AppRoute.AppearanceSettings,
            appearanceTab = SettingsNavigationHints.APPEARANCE_TAB_COLOR_MATERIAL,
        ),
    ),
    SettingsSearchEntry(
        title = "图标与列表样式",
        group = "外观、数据与关于 / 外观与材质",
        keywords = "图标 列表 间距 布局 头像 桌面宠物 宠伴 icon list pet",
        target = SettingsSearchTarget.Route(
            route = AppRoute.AppearanceSettings,
            appearanceTab = SettingsNavigationHints.APPEARANCE_TAB_LIST_ICONS,
        ),
    ),
    SettingsSearchEntry(
        title = "控件与弹窗样式",
        group = "外观、数据与关于 / 外观与材质",
        keywords = "控件 弹窗 圆角 按钮 卡片 气泡 悬浮 controls popup corner",
        target = SettingsSearchTarget.Route(
            route = AppRoute.AppearanceSettings,
            appearanceTab = SettingsNavigationHints.APPEARANCE_TAB_CONTROLS_POPUP,
        ),
    ),
    SettingsSearchEntry(
        title = "字体与动效反馈",
        group = "外观、数据与关于 / 外观与材质",
        keywords = "字体 动效 动画 震动 触觉 反馈 120hz 高刷 欢迎动效 font motion haptic",
        target = SettingsSearchTarget.Route(
            route = AppRoute.AppearanceSettings,
            appearanceTab = SettingsNavigationHints.APPEARANCE_TAB_FONT_MOTION,
        ),
    ),
    SettingsSearchEntry(
        title = typographyTitle,
        group = "外观、数据与关于 / 外观与显示",
        keywords = "消息排版 排版 字号 行高 markdown 代码块 表格 引用 typography font",
        target = SettingsSearchTarget.Route(AppRoute.MessageTypography),
    ),
    SettingsSearchEntry(
        title = "语言与导航手势",
        group = "外观、数据与关于 / 外观与材质",
        keywords = "语言 中文 英文 导航 手势 右滑 返回 预测返回 language locale gesture swipe back",
        target = SettingsSearchTarget.Route(AppRoute.LanguageAndGestures),
    ),
    SettingsSearchEntry(
        title = "文件与归档",
        group = "外观、数据与关于",
        keywords = "文件 文件夹 工作区 artifact 总线 归档 workspace files",
        target = SettingsSearchTarget.Route(AppRoute.Workspace),
    ),
    SettingsSearchEntry(
        title = "项目与代码工作区",
        group = "外观、数据与关于 / 文件与归档",
        keywords = "项目 工程 代码 工作区 发布 projects workspace",
        target = SettingsSearchTarget.Route(AppRoute.Projects),
    ),
    SettingsSearchEntry(
        title = "共享文件夹",
        group = "外观、数据与关于 / 文件与归档",
        keywords = "共享文件夹 共享目录 saf 目录授权 外部存储 shared folders",
        target = SettingsSearchTarget.Route(AppRoute.SharedFolders),
    ),
    SettingsSearchEntry(
        title = archiveTitle,
        group = "外观、数据与关于 / 文件与归档",
        keywords = "会话 会议室 归档 清理 自动归档 语义归档 归档设置 archive cleanup",
        target = SettingsSearchTarget.Route(AppRoute.ConversationArchiveSettings),
    ),
    SettingsSearchEntry(
        title = backupTitle,
        group = "外观、数据与关于",
        keywords = "备份 恢复 备份恢复 换机 迁移 导入 导出 加密 自动备份 eta saf backup restore migration",
        target = SettingsSearchTarget.Route(AppRoute.DataBackup),
    ),
    SettingsSearchEntry(
        title = aboutTitle,
        group = "外观、数据与关于",
        keywords = "关于 版本 更新 检查更新 反馈 问题 qq群 诊断 运行日志 导出日志 设备 运行环境 开源 致谢 赞赏 about version update feedback diagnostics logs",
        target = SettingsSearchTarget.Route(AppRoute.About),
    ),
)

private fun normalizeCompactSearchText(text: String): String =
    SETTINGS_SEARCH_STRIP.replace(text.lowercase(), "")

private fun Char.isCjkIdeograph(): Boolean =
    this in '\u4E00'..'\u9FFF' || this in '\u3400'..'\u4DBF'

private fun isOrderedSubsequence(needle: String, haystack: String): Boolean {
    if (needle.isEmpty()) return true
    var ni = 0
    for (ch in haystack) {
        if (ch == needle[ni]) {
            ni++
            if (ni == needle.length) return true
        }
    }
    return false
}

private fun scoreSettingsSearchTerm(
    entry: SettingsSearchEntry,
    rawTerm: String,
    compactTitle: String,
    compactGroup: String,
    compactKeywords: String,
    compactAll: String,
): Int {
    val term = rawTerm.trim().lowercase()
    val compactTerm = normalizeCompactSearchText(term)
    if (compactTerm.isEmpty()) return 0

    // 1. 标题直接/去空格标点命中
    if (compactTitle == compactTerm) return 120
    if (entry.title.startsWith(term, ignoreCase = true) || compactTitle.startsWith(compactTerm)) return 95
    if (entry.title.contains(term, ignoreCase = true) || compactTitle.contains(compactTerm)) return 75

    // 2. 关键词或分组直接/去空格标点命中（兼容 "MCP服务"、"Linux环境"、"备份恢复" 等无空格写法）
    if (entry.keywords.contains(term, ignoreCase = true) || compactKeywords.contains(compactTerm)) return 55
    if (entry.group.contains(term, ignoreCase = true) || compactGroup.contains(compactTerm)) return 45

    // 3. 中文复合词智能模糊匹配（如 "本地模型" -> "本地离线模型"、"定时任务" -> "自动任务 定时"）
    val cjkChars = compactTerm.filter(Char::isCjkIdeograph)
    if (cjkChars.length >= 2) {
        if (isOrderedSubsequence(compactTerm, compactTitle)) return 60
        val charHits = cjkChars.count { it in compactAll }
        val nonCjkPart = compactTerm.filterNot(Char::isCjkIdeograph)
        val nonCjkMatched = nonCjkPart.isEmpty() || compactAll.contains(nonCjkPart)
        if (nonCjkMatched && charHits == cjkChars.length) {
            if (isOrderedSubsequence(cjkChars, compactAll)) return 36
            val bigramCount = cjkChars.length - 1
            val bigramHits = (0 until bigramCount).count { i ->
                compactAll.contains(cjkChars.substring(i, i + 2))
            }
            if (bigramHits > 0) return 30 + bigramHits * 2
        }
        // 允许 3 字及以上中文查询存在 1 字泛词差异（如 "虚拟屏幕" 命中 "虚拟屏"）
        if (nonCjkMatched && cjkChars.length >= 3 && charHits * 4 >= cjkChars.length * 3) {
            val bigramCount = cjkChars.length - 1
            val bigramHits = (0 until bigramCount).count { i ->
                compactAll.contains(cjkChars.substring(i, i + 2))
            }
            if (bigramHits * 2 >= bigramCount) return 24 + bigramHits * 2
        }
    }
    return 0
}

internal fun filterSettingsSearchEntries(
    entries: List<SettingsSearchEntry>,
    query: String,
): List<SettingsSearchEntry> {
    val searchTerms = query.trim().split(SETTINGS_SEARCH_SPLIT).filter(String::isNotBlank)
    if (searchTerms.isEmpty()) return emptyList()
    return entries.mapIndexedNotNull { index, entry ->
        val compactTitle = normalizeCompactSearchText(entry.title)
        val compactGroup = normalizeCompactSearchText(entry.group)
        val compactKeywords = normalizeCompactSearchText(entry.keywords)
        val compactAll = compactTitle + compactGroup + compactKeywords
        var totalScore = 0
        for (term in searchTerms) {
            val termScore = scoreSettingsSearchTerm(
                entry = entry,
                rawTerm = term,
                compactTitle = compactTitle,
                compactGroup = compactGroup,
                compactKeywords = compactKeywords,
                compactAll = compactAll,
            )
            if (termScore <= 0) return@mapIndexedNotNull null
            totalScore += termScore
        }
        Triple(entry, totalScore, index)
    }.sortedWith(
        compareByDescending<Triple<SettingsSearchEntry, Int, Int>> { it.second }
            .thenBy { it.third },
    ).map { it.first }
}
