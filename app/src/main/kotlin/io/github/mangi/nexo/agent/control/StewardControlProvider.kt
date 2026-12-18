package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityBridge
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.runtime.AgentMetricsDatabase
import io.github.mangi.nexo.agent.runtime.AgentTokenPriceStore
import io.github.zhh_lgtm.nexo.metrics.CustomModelPriceRule
import io.github.mangi.nexo.agent.runtime.CustomPriceScheduleStore
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.mangi.nexo.data.model.AnthropicProviderSetting
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderTypes
import io.github.mangi.nexo.data.model.isChatModel
import io.github.mangi.nexo.data.provider.BuiltinProviders
import io.github.mangi.nexo.data.repository.LocalModelRepository
import io.github.mangi.nexo.data.repository.ProviderConnectionProbe
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.RuntimeConfigRepository
import io.github.mangi.nexo.data.repository.connectionHealthFailure
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Software Steward (软件管家) capabilities:
 * - Dynamic self-knowledge search & live app inspection (`nexo.guide.search`, `nexo.guide.inspect_app`)
 * - Controlled API provider onboarding, model fetching, health probing & default activation
 *   (`settings.provider.upsert_connection`, `settings.provider.fetch_models`, `settings.provider.probe_and_activate`)
 * - Controlled token pricing / free-tier / time-of-day schedule configuration (`settings.token_price.configure`)
 *
 * Strictly honors Option B approval policy and never exposes raw API keys in responses or audit logs.
 */
internal object StewardControlProvider : NexoControlProvider {
    override val providerId: String = "steward_suite"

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

    override fun capabilities(): List<NexoControlRegistration> = listOf(
        guideSearchRegistration(),
        guideInspectRegistration(),
        upsertProviderConnectionRegistration(),
        fetchProviderModelsRegistration(),
        probeAndActivateModelRegistration(),
        configureTokenPriceRegistration(),
    )

    private fun guideSearchRegistration(): NexoControlRegistration = NexoControlRegistration(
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

            val capMatches = NexoAppControlRegistry.search(query).take(limit)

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

    private fun guideInspectRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "nexo.guide.inspect_app",
            title = "软件管家 · 应用全景状态体检",
            category = "软件管家",
            summary = "读取 Nexo 当前已配置服务商、激活默认模型、本地模型、权限状态、ADB/Linux 就绪度与计价覆盖（绝不暴露密钥）",
            danger = NexoControlDanger.SAFE,
            parameters = JSONObject().put("type", "object").put("properties", JSONObject()).put("additionalProperties", false),
            canRead = true,
        ),
        read = { context -> inspectAppSnapshot(context) },
        execute = { context, _ -> inspectAppSnapshot(context) },
    )

    private suspend fun inspectAppSnapshot(context: Context): JSONObject = withContext(Dispatchers.IO) {
        val providers = runCatching { ProviderRepository.allProviders() }.getOrDefault(emptyList())
        val selectedProvider = runCatching { RuntimeConfigRepository.selectedProvider() }.getOrNull()
        val currentConfig = runCatching { RuntimeConfigRepository.currentRuntimeConfig() }.getOrNull()
        val localCount = runCatching { LocalModelRepository.recordsForAbility().size }.getOrDefault(0)
        val priceCount = runCatching { AgentMetricsDatabase.get(context).dao().records().size }.getOrDefault(0)
        val adbReady = TerminalRuntime.nativeExecutable("libnexo_adb_exec.so") != null
        val prootReady = TerminalRuntime.nativeExecutable("libproot_exec.so") != null
        val wirelessAdb = runCatching { WirelessAdbRuntime.connectionSnapshot(context) }.getOrNull()

        JSONObject()
            .put("activeProviderId", selectedProvider?.id ?: JSONObject.NULL)
            .put("activeProviderName", selectedProvider?.name ?: JSONObject.NULL)
            .put("activeModelId", currentConfig?.model ?: JSONObject.NULL)
            .put("totalProviders", providers.size)
            .put("enabledProviders", providers.count { it.isEnabled })
            .put(
                "providers",
                JSONArray().apply {
                    providers.filter { it.isEnabled || it.apiKey.isNotBlank() }.take(20).forEach { p ->
                        put(
                            JSONObject()
                                .put("id", p.id)
                                .put("name", p.name)
                                .put("enabled", p.isEnabled)
                                .put("hasApiKey", p.apiKey.isNotBlank())
                                .put("modelCount", p.models.count { it.isEnabled })
                                .put("host", runCatching { URI(p.baseUrl).host }.getOrNull() ?: ""),
                        )
                    }
                },
            )
            .put("localModelCount", localCount)
            .put("retainedRunMetricCount", priceCount)
            .put(
                "environment",
                JSONObject()
                    .put("rootGranted", RootAccess.isGranted)
                    .put("accessibilityAvailable", runCatching { AgentAccessibilityBridge.isAvailable(context) }.getOrDefault(false))
                    .put("wirelessAdbPaired", wirelessAdb?.paired == true)
                    .put("wirelessAdbConnected", wirelessAdb?.connected == true)
                    .put("integratedAdbBinaryReady", adbReady)
                    .put("linuxProotReady", prootReady),
            )
            .put("totalRegisteredCapabilities", NexoAppControlRegistry.list().size)
    }

    private fun upsertProviderConnectionRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "settings.provider.upsert_connection",
            title = "软件管家 · 创建或更新模型服务商连接",
            category = "模型",
            summary = "保存用户提供的 API Key 与 Base URL（自动识别 OpenAI/Anthropic/Gemini/DeepSeek/OpenRouter），加密落盘且审计自动脱敏",
            danger = NexoControlDanger.CONFIRM,
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("providerId", JSONObject().put("type", "string").put("maxLength", 128))
                        .put("name", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 100))
                        .put("baseUrl", JSONObject().put("type", "string").put("minLength", 8).put("maxLength", 512))
                        .put("apiKey", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 2048))
                        .put(
                            "protocol",
                            JSONObject()
                                .put("type", "string")
                                .put("enum", JSONArray(listOf("auto", "openai", "anthropic", "gemini", "custom"))),
                        )
                        .put("isEnabled", JSONObject().put("type", "boolean"))
                        .put(
                            "models",
                            JSONObject()
                                .put("type", "array")
                                .put("maxItems", 40)
                                .put("items", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200)),
                        ),
                )
                .put("additionalProperties", false),
            canRead = false,
        ),
        execute = { _, args ->
            val requestedId = args.optString("providerId").trim()
            val requestedName = args.optString("name").trim()
            val requestedUrl = args.optString("baseUrl").trim()
            val requestedKey = args.optString("apiKey").trim()
            val requestedProtocol = args.optString("protocol", "auto").trim().lowercase()
            val requestedEnabled = if (args.has("isEnabled")) args.getBoolean("isEnabled") else true
            val requestedModels = buildList {
                val arr = args.optJSONArray("models")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }

            if (requestedUrl.isNotEmpty()) {
                val parsed = runCatching { URI(requestedUrl) }.getOrNull()
                    ?: throw NexoControlException("INVALID_BASE_URL", "Base URL 格式无效")
                val scheme = parsed.scheme?.lowercase().orEmpty()
                val host = parsed.host?.lowercase().orEmpty()
                val isLocal = host == "localhost" || host == "127.0.0.1" || host.startsWith("192.168.") || host.startsWith("10.")
                if (scheme != "https" && !(scheme == "http" && isLocal)) {
                    throw NexoControlException("INSECURE_BASE_URL", "非局域网地址必须使用 HTTPS")
                }
            }

            val allProviders = ProviderRepository.allProviders()
            val matchedExisting = when {
                requestedId.isNotEmpty() -> allProviders.firstOrNull { it.id == requestedId }
                requestedUrl.isNotEmpty() -> matchProviderByUrlOrPreset(allProviders, requestedUrl, requestedName)
                requestedName.isNotEmpty() -> allProviders.firstOrNull {
                    it.name.equals(requestedName, ignoreCase = true) || it.id.equals(requestedName, ignoreCase = true)
                }
                else -> inferProviderFromKeyPrefix(allProviders, requestedKey)
            }

            val saved: ProviderSetting = if (matchedExisting != null) {
                val nextModels = mergeModelIds(matchedExisting.models, requestedModels)
                val updated = applyConnectionPatch(
                    existing = matchedExisting,
                    name = requestedName.ifEmpty { matchedExisting.name },
                    baseUrl = requestedUrl.ifEmpty { matchedExisting.baseUrl },
                    apiKey = requestedKey.ifEmpty { matchedExisting.apiKey },
                    isEnabled = requestedEnabled,
                    models = nextModels,
                )
                ProviderRepository.updateProvider(updated)
                updated
            } else {
                val effectiveProtocol = detectProtocol(requestedProtocol, requestedUrl, requestedKey)
                val effectiveUrl = requestedUrl.ifEmpty { defaultBaseUrlFor(effectiveProtocol, requestedKey) }
                if (effectiveUrl.isBlank()) {
                    throw NexoControlException("MISSING_BASE_URL", "新建服务商需要提供 baseUrl 或指定已知平台")
                }
                val newId = requestedId.ifEmpty { "steward_${UUID.randomUUID().toString().take(8)}" }
                val newName = requestedName.ifEmpty { inferProviderDisplayName(effectiveUrl, effectiveProtocol) }
                val initialModels = requestedModels.mapIndexed { idx, mid ->
                    Model(id = mid, modelId = mid, displayName = mid, isEnabled = true, sortOrder = idx)
                }
                val created: ProviderSetting = when (effectiveProtocol) {
                    ProviderTypes.ANTHROPIC -> AnthropicProviderSetting(
                        id = newId,
                        name = newName,
                        baseUrl = effectiveUrl,
                        apiKey = requestedKey,
                        isEnabled = requestedEnabled,
                        models = initialModels,
                    )
                    ProviderTypes.GEMINI -> GeminiProviderSetting(
                        id = newId,
                        name = newName,
                        baseUrl = effectiveUrl,
                        apiKey = requestedKey,
                        isEnabled = requestedEnabled,
                        models = initialModels,
                    )
                    ProviderTypes.OPENAI_COMPATIBLE -> OpenAiCompatibleProviderSetting(
                        id = newId,
                        name = newName,
                        baseUrl = effectiveUrl,
                        apiKey = requestedKey,
                        isEnabled = requestedEnabled,
                        models = initialModels,
                    )
                    else -> CustomProviderSetting(
                        id = newId,
                        name = newName,
                        baseUrl = effectiveUrl,
                        apiKey = requestedKey,
                        isEnabled = requestedEnabled,
                        models = initialModels,
                    )
                }
                ProviderRepository.addProvider(created)
            }

            JSONObject()
                .put("providerId", saved.id)
                .put("name", saved.name)
                .put("created", matchedExisting == null)
                .put("isEnabled", saved.isEnabled)
                .put("apiKeyConfigured", saved.apiKey.isNotBlank())
                .put("apiKeyPreview", maskApiKey(saved.apiKey))
                .put("host", runCatching { URI(saved.baseUrl).host }.getOrNull().orEmpty())
                .put("modelCount", saved.models.size)
                .put("nextStepHint", "可继续调用 settings.provider.fetch_models 拉取模型列表，再用 settings.provider.probe_and_activate 实测并激活默认模型。")
        },
    )

    private fun fetchProviderModelsRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "settings.provider.fetch_models",
            title = "软件管家 · 拉取并导入服务商模型列表",
            category = "模型",
            summary = "调用服务商 /models 目录拉取最新模型并合并写入本地配置，支持按名称启用指定模型",
            danger = NexoControlDanger.WRITE,
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("providerId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 128))
                        .put(
                            "enableModels",
                            JSONObject()
                                .put("type", "array")
                                .put("maxItems", 30)
                                .put("items", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200)),
                        )
                        .put("maxAutoEnable", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 20)),
                )
                .put("required", JSONArray(listOf("providerId")))
                .put("additionalProperties", false),
            canRead = false,
        ),
        execute = { context, args ->
            val providerId = args.getString("providerId").trim()
            val provider = ProviderRepository.providerById(providerId)
                ?: throw NexoControlException("PROVIDER_NOT_FOUND", "找不到服务商：$providerId")
            val requestedEnable = buildSet {
                val arr = args.optJSONArray("enableModels")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
            val maxAutoEnable = args.optInt("maxAutoEnable", 6).coerceIn(0, 20)
            val catalogResult = ProviderConnectionProbe.testCatalog(context, provider)
            val catalog = catalogResult.getOrElse { failure ->
                throw NexoControlException("CATALOG_FETCH_FAILED", connectionHealthFailure(failure))
            }
            val existingByModelId = provider.models.associateBy { it.modelId }
            var autoEnabled = provider.models.count { it.isEnabled }
            val merged = mutableListOf<Model>()
            merged += provider.models
            var addedCount = 0
            catalog.models.forEach { remote ->
                if (remote.modelId in existingByModelId) return@forEach
                val shouldEnable = when {
                    requestedEnable.isNotEmpty() -> remote.modelId in requestedEnable || remote.displayName in requestedEnable
                    autoEnabled < maxAutoEnable && remote.isChatModel() -> {
                        autoEnabled++
                        true
                    }
                    else -> false
                }
                merged += remote.copy(isEnabled = shouldEnable, sortOrder = merged.size)
                addedCount++
            }
            val finalModels = if (requestedEnable.isNotEmpty()) {
                merged.map { m ->
                    if (m.modelId in requestedEnable || m.displayName in requestedEnable) m.copy(isEnabled = true) else m
                }
            } else merged
            ProviderRepository.replaceModels(providerId, finalModels)

            JSONObject()
                .put("providerId", providerId)
                .put("fetchedCount", catalog.models.size)
                .put("addedCount", addedCount)
                .put("enabledCount", finalModels.count { it.isEnabled })
                .put(
                    "sampleModels",
                    JSONArray().apply {
                        finalModels.sortedByDescending { it.isEnabled }.take(20).forEach { m ->
                            put(
                                JSONObject()
                                    .put("id", m.id)
                                    .put("modelId", m.modelId)
                                    .put("displayName", m.displayName)
                                    .put("enabled", m.isEnabled),
                            )
                        }
                    },
                )
        },
    )

    private fun probeAndActivateModelRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "settings.provider.probe_and_activate",
            title = "软件管家 · 实测模型连通并设为默认",
            category = "模型",
            summary = "发起轻量对话探测验证模型是否真正调通（区分 401/403/404/429/超时），验证通过后可立即激活为默认对话模型",
            danger = NexoControlDanger.CONFIRM,
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("providerId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 128))
                        .put("modelId", JSONObject().put("type", "string").put("maxLength", 200))
                        .put("activateAsDefault", JSONObject().put("type", "boolean")),
                )
                .put("required", JSONArray(listOf("providerId")))
                .put("additionalProperties", false),
            canRead = false,
        ),
        execute = { context, args ->
            val providerId = args.getString("providerId").trim()
            val requestedModelId = args.optString("modelId").trim()
            val activateAsDefault = args.optBoolean("activateAsDefault", true)
            var provider = ProviderRepository.providerById(providerId)
                ?: throw NexoControlException("PROVIDER_NOT_FOUND", "找不到服务商：$providerId")
            var targetModel = when {
                requestedModelId.isNotEmpty() -> provider.models.firstOrNull {
                    it.id == requestedModelId || it.modelId.equals(requestedModelId, ignoreCase = true)
                } ?: run {
                    // Add the user-specified model id on the fly so Steward can probe it immediately.
                    val added = Model(
                        id = requestedModelId,
                        modelId = requestedModelId,
                        displayName = requestedModelId,
                        isEnabled = true,
                        sortOrder = provider.models.size,
                    )
                    ProviderRepository.replaceModels(providerId, provider.models + added)
                    provider = ProviderRepository.providerById(providerId) ?: provider
                    added
                }
                else -> provider.models.firstOrNull { it.isEnabled && it.isChatModel() }
                    ?: provider.models.firstOrNull { it.isChatModel() }
                    ?: throw NexoControlException("NO_CHAT_MODEL", "该服务商尚未配置可用文本模型，请先拉取模型列表或指定 modelId")
            }
            if (!targetModel.isEnabled) {
                val enabledList = provider.models.map { if (it.id == targetModel.id) it.copy(isEnabled = true) else it }
                ProviderRepository.replaceModels(providerId, enabledList)
                provider = ProviderRepository.providerById(providerId) ?: provider
                targetModel = targetModel.copy(isEnabled = true)
            }
            val probe = ProviderConnectionProbe.test(context, provider, targetModel)
            val ok = probe.isSuccess
            var activated = false
            if (ok && activateAsDefault) {
                RuntimeConfigRepository.setSelectedProviderId(provider.id)
                RuntimeConfigRepository.setSelectedModelId(targetModel.id)
                activated = true
            }
            JSONObject()
                .put("providerId", provider.id)
                .put("providerName", provider.name)
                .put("modelId", targetModel.modelId)
                .put("modelRecordId", targetModel.id)
                .put("verified", ok)
                .put("activatedAsDefault", activated)
                .put(
                    "message",
                    probe.fold(
                        onSuccess = { if (activated) "模型已验证调通并设为默认对话模型" else it.message },
                        onFailure = { connectionHealthFailure(it) },
                    ),
                )
        },
    )

    private fun configureTokenPriceRegistration(): NexoControlRegistration = NexoControlRegistration(
        info = NexoControlCapabilityInfo(
            id = "settings.token_price.configure",
            title = "软件管家 · 写入模型计价/免费/分时规则",
            category = "模型",
            summary = "写入指定模型的每百万 Token 价格，或一键设为免费 (¥0)，或配置峰谷分时计价规则",
            danger = NexoControlDanger.WRITE,
            parameters = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("providerId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 128))
                        .put("modelId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200))
                        .put("isFree", JSONObject().put("type", "boolean"))
                        .put("currency", JSONObject().put("type", "string").put("minLength", 3).put("maxLength", 3))
                        .put("input", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("output", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("cacheRead", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("cacheWrite", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("scheduleEnabled", JSONObject().put("type", "boolean"))
                        .put("timezoneId", JSONObject().put("type", "string").put("maxLength", 64))
                        .put("discountStartHour", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
                        .put("discountEndHour", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
                        .put("discountInput", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("discountOutput", JSONObject().put("type", "string").put("maxLength", 24))
                        .put("discountCacheRead", JSONObject().put("type", "string").put("maxLength", 24)),
                )
                .put("required", JSONArray(listOf("providerId", "modelId")))
                .put("additionalProperties", false),
            canRead = false,
        ),
        execute = { context, args ->
            val providerId = args.getString("providerId").trim()
            val modelId = args.getString("modelId").trim()
            val isFree = args.optBoolean("isFree", false)
            val scheduleEnabled = args.optBoolean("scheduleEnabled", false) && !isFree
            val currency = args.optString("currency", if (isFree) "CNY" else "USD").trim().uppercase()
            val input = if (isFree) "0" else args.optString("input").trim()
            val output = if (isFree) "0" else args.optString("output").trim()
            val cacheRead = if (isFree) "0" else args.optString("cacheRead").trim()
            val cacheWrite = if (isFree) "0" else args.optString("cacheWrite").trim()
            val price = runCatching {
                AgentTokenPrice.create(
                    currency = currency,
                    input = input,
                    output = output,
                    cacheRead = cacheRead,
                    cacheWrite = cacheWrite,
                    revision = if (isFree) CustomModelPriceRule.FREE_REVISION else "steward:v1",
                )
            }.getOrElse {
                throw NexoControlException("INVALID_PRICE", "价格参数无效，请提供合法的币种和数字单价（每百万 Token）")
            }
            if (isFree || scheduleEnabled) {
                CustomPriceScheduleStore.save(
                    context,
                    CustomModelPriceRule(
                        providerId = providerId,
                        modelId = modelId,
                        isFree = isFree,
                        scheduleEnabled = scheduleEnabled,
                        currency = currency,
                        timezoneId = args.optString("timezoneId", "Asia/Shanghai").ifBlank { "Asia/Shanghai" },
                        discountStartHour = args.optInt("discountStartHour", 0).coerceIn(0, 23),
                        discountEndHour = args.optInt("discountEndHour", 8).coerceIn(0, 23),
                        standardInput = input,
                        standardOutput = output,
                        standardCacheRead = cacheRead,
                        standardCacheWrite = cacheWrite,
                        discountInput = args.optString("discountInput", input).trim(),
                        discountOutput = args.optString("discountOutput", output).trim(),
                        discountCacheRead = args.optString("discountCacheRead", cacheRead).trim(),
                    ),
                )
            } else {
                CustomPriceScheduleStore.remove(context, providerId, modelId)
            }
            AgentTokenPriceStore(context).save(providerId, modelId, price)
            JSONObject()
                .put("providerId", providerId)
                .put("modelId", modelId)
                .put("isFree", isFree)
                .put("scheduleEnabled", scheduleEnabled)
                .put("currency", price.currency)
                .put("input", price.input)
                .put("output", price.output)
        },
    )

    private fun matchProviderByUrlOrPreset(
        providers: List<ProviderSetting>,
        url: String,
        name: String,
    ): ProviderSetting? {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull().orEmpty()
        if (host.isEmpty()) return null
        return providers.firstOrNull {
            val existingHost = runCatching { URI(it.baseUrl).host?.lowercase() }.getOrNull().orEmpty()
            existingHost == host && (name.isEmpty() || it.name.equals(name, ignoreCase = true) || it.isBuiltIn)
        }
    }

    private fun inferProviderFromKeyPrefix(providers: List<ProviderSetting>, apiKey: String): ProviderSetting? = when {
        apiKey.startsWith("sk-ant-") -> providers.firstOrNull { it.id == BuiltinProviders.ANTHROPIC_ID || it is AnthropicProviderSetting }
        apiKey.startsWith("AIza") -> providers.firstOrNull { it.id == BuiltinProviders.GEMINI_ID || it is GeminiProviderSetting }
        apiKey.startsWith("sk-or-") -> providers.firstOrNull { it.baseUrl.contains("openrouter.ai", ignoreCase = true) }
        else -> null
    }

    private fun detectProtocol(requested: String, url: String, apiKey: String): String = when (requested) {
        "openai" -> ProviderTypes.OPENAI_COMPATIBLE
        "anthropic" -> ProviderTypes.ANTHROPIC
        "gemini" -> ProviderTypes.GEMINI
        "custom" -> ProviderTypes.CUSTOM
        else -> when {
            url.contains("anthropic.com", ignoreCase = true) || apiKey.startsWith("sk-ant-") -> ProviderTypes.ANTHROPIC
            url.contains("generativelanguage.googleapis.com", ignoreCase = true) || apiKey.startsWith("AIza") -> ProviderTypes.GEMINI
            else -> ProviderTypes.OPENAI_COMPATIBLE
        }
    }

    private fun defaultBaseUrlFor(protocol: String, apiKey: String): String = when {
        apiKey.startsWith("sk-or-") -> "https://openrouter.ai/api/v1"
        protocol == ProviderTypes.ANTHROPIC -> "https://api.anthropic.com/v1"
        protocol == ProviderTypes.GEMINI -> GeminiProviderSetting.DEFAULT_BASE_URL
        else -> "https://api.openai.com/v1"
    }

    private fun inferProviderDisplayName(url: String, protocol: String): String {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull().orEmpty()
        return when {
            host.contains("deepseek") -> "DeepSeek"
            host.contains("openrouter") -> "OpenRouter"
            host.contains("anthropic") -> "Anthropic"
            host.contains("googleapis") -> "Google Gemini"
            host.contains("openai.com") -> "OpenAI"
            host.contains("dashscope") -> "阿里云百炼"
            host.contains("siliconflow") -> "硅基流动"
            host.contains("bigmodel") -> "智谱 AI"
            host.contains("moonshot") -> "Moonshot"
            host.isNotBlank() -> host
            else -> protocol
        }
    }

    private fun mergeModelIds(existing: List<Model>, requestedIds: List<String>): List<Model> {
        if (requestedIds.isEmpty()) return existing
        val out = existing.toMutableList()
        requestedIds.forEach { mid ->
            if (out.none { it.modelId.equals(mid, ignoreCase = true) || it.id == mid }) {
                out += Model(id = mid, modelId = mid, displayName = mid, isEnabled = true, sortOrder = out.size)
            }
        }
        return out
    }

    private fun applyConnectionPatch(
        existing: ProviderSetting,
        name: String,
        baseUrl: String,
        apiKey: String,
        isEnabled: Boolean,
        models: List<Model>,
    ): ProviderSetting = when (existing) {
        is OpenAiCompatibleProviderSetting -> existing.copy(name = name, baseUrl = baseUrl, apiKey = apiKey, isEnabled = isEnabled, models = models)
        is AnthropicProviderSetting -> existing.copy(name = name, baseUrl = baseUrl, apiKey = apiKey, isEnabled = isEnabled, models = models)
        is GeminiProviderSetting -> existing.copy(name = name, baseUrl = baseUrl, apiKey = apiKey, isEnabled = isEnabled, models = models)
        is CustomProviderSetting -> existing.copy(name = name, baseUrl = baseUrl, apiKey = apiKey, isEnabled = isEnabled, models = models)
    }

    private fun maskApiKey(key: String): String {
        if (key.isBlank()) return ""
        if (key.length <= 8) return "****"
        return key.take(4) + "****" + key.takeLast(4)
    }
}
