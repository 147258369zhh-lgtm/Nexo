package io.github.mangi.nexo.agent.control

import org.json.JSONArray
import org.json.JSONObject

object StewardGuideSearch {
    private data class FeatureGuideItem(
        val id: String,
        val title: String,
        val location: String,
        val keywords: String,
        val summary: String,
        val relatedCapabilities: List<String> = emptyList(),
    )

    private val builtInGuides: List<FeatureGuideItem> = listOf(
        FeatureGuideItem(
            id = "guide.model_setup",
            title = "配置云端模型与 API Key",
            location = "设置 → 云端模型与路由",
            keywords = "api key 模型 接入 调通 换模型 openai claude gemini deepseek openrouter 中转站 base url",
            summary = "在「设置 → 云端模型与路由」添加或编辑服务商；也可直接在对话里把 API Key 和地址发给软件管家，自动填表、拉取模型列表、实测连通并设为默认模型。",
            relatedCapabilities = listOf("navigation.models", "settings.provider.upsert_connection", "settings.provider.fetch_models", "settings.provider.probe_and_activate"),
        ),
        FeatureGuideItem(
            id = "guide.metrics_pricing",
            title = "运行统计、费用预算与模型计价",
            location = "设置 → 运行统计与费用 → 右上角管理 → 模型计价",
            keywords = "费用 统计 token 成本 价格 免费 分时 峰谷 deepseek openrouter 余额 预算 热力图 运行活动",
            summary = "支持 4 Tab 仪表盘（费用活动 / 模型效能 / 工具运行 / 运行明细），保留运行活动色块热力图，支持 OpenRouter/DeepSeek/Sub2API/New API 上游实时余额与自动拉价、1 键设为免费 (¥0) 和自定义峰谷分时计价。",
            relatedCapabilities = listOf("state.statistics.today", "settings.token_price.configure"),
        ),
        FeatureGuideItem(
            id = "guide.knowledge_base",
            title = "记忆与本地知识库",
            location = "设置 → 记忆与自学习 → 本地知识库",
            keywords = "知识库 记忆 数据库 pdf docx markdown 剪藏 网页剪藏 检索 关系图谱 rag 微表",
            summary = "在「记忆与自学习」内提供本地文档知识库与结构化微表：默认 100% 本地转换 PDF/DOCX/HTML/TXT 为 Markdown 分块检索，缺格式插件时提示安装本地包，超大文件弹出云端解析确认。",
            relatedCapabilities = listOf("navigation.memory", "settings.memory.enabled"),
        ),
        FeatureGuideItem(
            id = "guide.adb_linux",
            title = "内置 ADB 与 Linux 工具环境",
            location = "设置 → Linux 环境与远程开发 / 系统通道与授权 → 无线调试",
            keywords = "adb 无线调试 linux proot chroot 终端 shell android 调试",
            summary = "Nexo 在 Android 终端和 Linux 环境（/usr/local/bin/adb）中默认集成原生静态 ADB，支持直连 TCP 设备及桥接本机已配对的无线调试会话。",
            relatedCapabilities = listOf("state.runtime"),
        ),
        FeatureGuideItem(
            id = "guide.appearance_glass",
            title = "外观、真液态玻璃材质与静态壁纸",
            location = "设置 → 外观与材质",
            keywords = "外观 材质 玻璃 液态玻璃 经典 透明度 圆角 弹窗透明度 壁纸 静态壁纸 diy",
            summary = "「液态玻璃」全界面实时折射毛玻璃，「经典」全界面纯净实底；支持 DIY 弹窗透明度/圆角/边框微调，输入框外框圆角固定不变形；内置 6 款典雅静谧静态壁纸。",
            relatedCapabilities = listOf("navigation.appearance", "settings.appearance"),
        ),
        FeatureGuideItem(
            id = "guide.plan_goal",
            title = "计划模式、目标模式与会议室",
            location = "聊天输入框左下模式切换 / 侧边栏会议室",
            keywords = "计划模式 目标模式 plan goal 会议室 多智能体 主持 总结",
            summary = "普通会话可自动触发或手动切换计划/目标模式，支持随时关闭状态卡片且新建会话严格隔离；会议室支持紧凑语音听写与主持人摘要展开/存记事本/转任务。",
            relatedCapabilities = listOf("navigation.prompt_injection"),
        ),
        FeatureGuideItem(
            id = "guide.tailscale",
            title = "Tailscale 组网一键浏览器登录",
            location = "设置 → Linux 环境与远程开发 → Tailscale 组网",
            keywords = "tailscale 组网 vpn 远程 登录 浏览器 授权 tsnet",
            summary = "内置 tsnet 引擎支持一键点击「浏览器打开登录」，自动拉起引擎并在收到授权链接后直接拉起浏览器完成登录。",
            relatedCapabilities = listOf("state.runtime"),
        ),
        FeatureGuideItem(
            id = "guide.proactive",
            title = "主动助手（早晚报与智能提醒）",
            location = "设置 → 主动助手",
            keywords = "主动助手 早报 晚报 简报 取件码 日程 提醒 通知",
            summary = "100% 本地确定性规则引擎监听日历、通知、待办与任务异常，提供可读动作按钮与权限体检条，按用户设定的早晚报时段自动汇总。",
            relatedCapabilities = listOf("navigation.tasks"),
        ),
        FeatureGuideItem(
            id = "guide.local_models_voice",
            title = "本地离线模型、语音识别 (ASR) 与朗读 (TTS)",
            location = "设置 → 本地离线模型 / 语音与多模态",
            keywords = "本地模型 离线 gguf mnn litert embedding 向量 语音 asr tts 听写 朗读 悬浮窗 sherpa",
            summary = "支持本地 GGUF/MNN/LiteRT-LM 推理与离线向量 Embedding 索引，内置 Sherpa 离线语音识别与朗读，支持会议室紧凑听写。",
            relatedCapabilities = listOf("state.local_models", "navigation.speech"),
        ),
        FeatureGuideItem(
            id = "guide.extensions",
            title = "扩展中心（插件/微应用、Skills、MCP、连接器、A2A）",
            location = "设置 → 扩展中心",
            keywords = "扩展 插件 微应用 plugin miniapp skill 技能 mcp 邮箱 网盘 api connector a2a 远程协作",
            summary = "统一管理沙箱微应用与插件、Skills 技能演化、MCP 服务、邮箱/网盘/REST API 连接器及跨设备 A2A 智能体协作。",
            relatedCapabilities = listOf("state.skills", "state.mcp_servers", "state.api_connectors", "plugins.list"),
        ),
        FeatureGuideItem(
            id = "guide.permissions_backup",
            title = "权限审批模式（Option B）、备份与诊断",
            location = "设置 → 权限与安全 / 备份、恢复与迁移 / 关于与诊断",
            keywords = "权限 安全 审批 完全访问 智能审批 手动审批 红线 备份 恢复 迁移 归档 清理",
            summary = "提供完全访问/智能审批/手动审批三种模式（4 条硬红线始终需本机确认），支持加密备份恢复、会话归档和完整诊断导出。",
            relatedCapabilities = listOf("state.agent_permission", "state.backup", "navigation.backup"),
        ),
    )

    private val settingsDirectory: List<Triple<String, String, String>> = listOf(
        Triple("云端模型与路由", "设置 → 模型与语音 → 云端模型与路由", "模型 换模型 提供商 路由 接口 api openai gemini claude deepseek openrouter"),
        Triple("本地离线模型", "设置 → 模型与语音 → 本地离线模型", "本地 离线 gguf mnn litert embedding 向量"),
        Triple("语音与多模态", "设置 → 模型与语音 → 语音与多模态", "语音 多模态 ocr 翻译 生图 视频 音乐 搜索 听写 朗读 tts asr"),
        Triple("记忆与自学习", "设置 → 智能体与扩展 → 记忆与自学习", "记忆 自学习 知识图谱 本地知识库 向量 冲突 人格"),
        Triple("角色库", "设置 → 智能体与扩展 → 角色库", "角色 人设 角色卡 剧情"),
        Triple("指令注入与子智能体", "设置 → 智能体与扩展 → 指令注入 / 子智能体", "指令 提示词 注入 子智能体 委派"),
        Triple("扩展中心", "设置 → 智能体与扩展 → 扩展中心", "插件 微应用 skills mcp 邮箱 网盘 rest api a2a"),
        Triple("自动任务与主动助手", "设置 → 智能体与扩展 → 自动任务 / 主动助手", "自动任务 定时 触发 主动助手 早晚报 简报"),
        Triple("权限与安全", "设置 → 安全、系统与环境 → 权限与安全", "权限 安全 审批 策略 红线 无线调试 无障碍 root"),
        Triple("Linux 环境与远程开发", "设置 → 安全、系统与环境 → Linux 环境与远程开发", "linux proot chroot adb 终端 插件包 tailscale"),
        Triple("运行统计与费用", "设置 → 智能体与扩展 → 运行统计与费用", "统计 费用 token 成本 单价 免费 分时 余额 预算 热力图"),
        Triple("外观与材质", "设置 → 外观与通用 → 外观与材质", "外观 材质 玻璃 液态玻璃 经典 壁纸 静态壁纸 圆角 透明度 diy"),
        Triple("备份、恢复与迁移", "设置 → 外观与通用 → 备份、恢复与迁移", "备份 恢复 迁移 导出 导入"),
    )

    fun registration(search: (String) -> List<NexoControlCapabilityInfo>): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "nexo.guide.search",
            title = "软件管家 · 功能与设置导航搜索",
            category = "软件管家",
            summary = "搜索 Nexo 任意功能在哪里、如何配置、对应设置路径和可调用的软件管家能力 ID",
            danger = NexoControlDanger.SAFE,
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("query", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 120))
                        .put("limit", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 20)),
                )
                .put("required", JSONArray(listOf("query")))
                .put("additionalProperties", false),
            canRead = false,
        ),
        execute = { _, args ->
            val query = args.getString("query").trim()
            val limit = args.optInt("limit", 8).coerceIn(1, 20)
            val terms = query.lowercase().split(Regex("[\\s,，。/?？]+")).filter { it.isNotBlank() }

            fun score(text: String): Int {
                val lower = text.lowercase()
                var s = 0
                if (lower.contains(query.lowercase())) s += 10
                for (t in terms) {
                    if (lower.contains(t)) s += 3
                }
                return s
            }

            val guideMatches = builtInGuides
                .map { it to score("${it.title} ${it.location} ${it.keywords} ${it.summary}") }
                .filter { it.second > 0 }
                .sortedByDescending { it.second }
                .take(limit)

            val settingsMatches = settingsDirectory
                .map { it to score("${it.first} ${it.second} ${it.third}") }
                .filter { it.second > 0 }
                .sortedByDescending { it.second }
                .take(limit)

            val capMatches = search(query).take(limit)

            JSONObject()
                .put("query", query)
                .put(
                    "guides",
                    JSONArray().apply {
                        guideMatches.forEach { (item, _) ->
                            put(
                                JSONObject()
                                    .put("id", item.id)
                                    .put("title", item.title)
                                    .put("location", item.location)
                                    .put("summary", item.summary)
                                    .put("relatedCapabilities", JSONArray(item.relatedCapabilities)),
                            )
                        }
                    },
                )
                .put(
                    "settingsEntries",
                    JSONArray().apply {
                        settingsMatches.forEach { (entry, _) ->
                            put(
                                JSONObject()
                                    .put("title", entry.first)
                                    .put("path", entry.second),
                            )
                        }
                    },
                )
                .put(
                    "capabilities",
                    JSONArray().apply {
                        capMatches.forEach { cap ->
                            put(
                                JSONObject()
                                    .put("id", cap.id)
                                    .put("title", cap.title)
                                    .put("category", cap.category)
                                    .put("summary", cap.summary)
                                    .put("danger", cap.danger.name),
                            )
                        }
                    },
                )
        },
    )
}
