package io.github.mangi.nexo.agent.plugin2

import org.json.JSONArray
import org.json.JSONObject

/** Localized text supporting plain string or `{ "default": "...", "zh-CN": "...", "en": "..." }` map. */
data class Plugin2LocalizedText(
    val entries: Map<String, String>,
) {
    fun resolve(localeTag: String = "zh-CN"): String {
        val norm = localeTag.lowercase().replace('_', '-')
        return entries[norm]
            ?: entries[norm.substringBefore('-')]
            ?: entries["zh-cn"]
            ?: entries["zh"]
            ?: entries["default"]
            ?: entries["en"]
            ?: entries.values.firstOrNull().orEmpty()
    }

    fun toJson(): Any = if (entries.size == 1 && entries.containsKey("default")) {
        entries.getValue("default")
    } else {
        JSONObject().apply { entries.forEach { (k, v) -> put(k, v) } }
    }

    companion object {
        fun parse(raw: Any?): Plugin2LocalizedText = when (raw) {
            is String -> Plugin2LocalizedText(mapOf("default" to raw.trim()))
            is JSONObject -> {
                val map = linkedMapOf<String, String>()
                val keys = raw.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val v = raw.optString(key).trim()
                    if (v.isNotEmpty()) map[key.lowercase().replace('_', '-')] = v
                }
                Plugin2LocalizedText(map)
            }
            else -> Plugin2LocalizedText(emptyMap())
        }
    }
}

object Plugin2RuntimeTypes {
    const val JAVASCRIPT = "javascript"
    const val PYTHON = "python"
    const val QUICKJS = "quickjs"
    val ALL = setOf(JAVASCRIPT, PYTHON, QUICKJS)
}

object Plugin2UiSlots {
    const val SETTINGS_GENERAL = "settings.general"
    const val SETTINGS_AI = "settings.ai"
    const val SETTINGS_ENVIRONMENT = "settings.environment"
    const val SETTINGS_PERMISSIONS = "settings.permissions"
    const val SETTINGS_DATA = "settings.data"
    const val SETTINGS_HELP = "settings.help"
    const val DRAWER_FOOTER = "drawer.footer"
    const val CHAT_HEADER_MENU = "chat.header.menu"
    const val CHAT_WELCOME = "chat.welcome"
    const val CHAT_COMPOSER_BAR = "chat.composer.bar"
    const val CHAT_MESSAGE_FOOTER = "chat.message.footer"
    const val HOME_CARD = "home.card"
    const val CHAT_SESSION_MENU = "chat.session.menu"
    const val WORKSPACE_TOOLS = "workspace.tools"
    const val BACKUP_DATA = "backup.data"

    val ALL = setOf(
        SETTINGS_GENERAL, SETTINGS_AI, SETTINGS_ENVIRONMENT, SETTINGS_PERMISSIONS,
        SETTINGS_DATA, SETTINGS_HELP, DRAWER_FOOTER, CHAT_HEADER_MENU,
        CHAT_WELCOME, CHAT_COMPOSER_BAR, CHAT_MESSAGE_FOOTER, HOME_CARD, CHAT_SESSION_MENU,
        WORKSPACE_TOOLS, BACKUP_DATA,
    )
}

object Plugin2ScreenTargets {
    const val CHAT = "chat"
    const val SETTINGS = "settings"
    const val DRAWER = "drawer"
    val ALL = setOf(CHAT, SETTINGS, DRAWER)
}

object Plugin2HookEvents {
    const val APP_STARTED = "app.started"
    const val AGENT_RUN_STARTED = "agent.run.started"
    const val AGENT_RUN_FINISHED = "agent.run.finished"
    const val AGENT_TOOL_BEFORE = "agent.tool.before"
    const val AGENT_TOOL_AFTER = "agent.tool.after"
    const val AGENT_HTTP_BEFORE = "agent.http.before"
    const val PLUGIN_INSTALLED = "plugin.installed"
    const val PLUGIN_ENABLED = "plugin.enabled"
    const val PLUGIN_DISABLED = "plugin.disabled"
    const val PLUGIN_UNINSTALLED = "plugin.uninstalled"
    const val SCHEDULE_FIRED = "schedule.fired"
    const val SYSTEM_EVENT = "system.event"

    val TRANSFORM = setOf(AGENT_TOOL_BEFORE, AGENT_TOOL_AFTER, AGENT_HTTP_BEFORE)
    val ALL = setOf(
        APP_STARTED, AGENT_RUN_STARTED, AGENT_RUN_FINISHED,
        AGENT_TOOL_BEFORE, AGENT_TOOL_AFTER, AGENT_HTTP_BEFORE,
        PLUGIN_INSTALLED, PLUGIN_ENABLED, PLUGIN_DISABLED, PLUGIN_UNINSTALLED,
        SCHEDULE_FIRED, SYSTEM_EVENT,
    )
}

data class Plugin2NetworkDeclaration(
    val allowedDomains: List<String> = emptyList(),
)

data class Plugin2TriggerRef(
    val id: String,
    val event: String,
    val handler: String,
    val cron: String? = null,
)

data class Plugin2WatcherRef(
    val id: String,
    val handler: String,
    val intervalMinutes: Int = DEFAULT_INTERVAL_MINUTES,
    val event: String? = null,
    val emitProposal: Boolean = false,
    val title: String = "",
) {
    companion object {
        const val MIN_INTERVAL_MINUTES: Int = 15
        const val MAX_INTERVAL_MINUTES: Int = 7 * 24 * 60
        const val DEFAULT_INTERVAL_MINUTES: Int = 60
        val ALLOWED_EVENTS: Set<String> = setOf(
            "schedule",
            "app.started",
            "notification",
            Plugin2HookEvents.SCHEDULE_FIRED,
            Plugin2HookEvents.SYSTEM_EVENT,
        )
        val HANDLER_PATTERN: Regex = Regex("^[A-Za-z_][A-Za-z0-9_.-]{0,127}$")
    }
}

data class Plugin2RequirementsRef(
    val linuxProfiles: List<String> = emptyList(),
    val minMemoryMb: Int? = null,
) {
    val isEmpty: Boolean
        get() = linuxProfiles.isEmpty() && minMemoryMb == null

    companion object {
        val PROFILE_ID_PATTERN: Regex = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
        const val MAX_MEMORY_MB: Int = 65_536
    }
}

data class Plugin2RuntimeRef(
    val type: String,
    val entry: String,
    val command: List<String>? = null,
    val resident: Boolean = false,
)

data class Plugin2ToolRef(
    val id: String,
    val title: Plugin2LocalizedText,
    val description: Plugin2LocalizedText,
    val inputSchema: String,
    val handler: String,
    val ui: String? = null,
    val export: Plugin2ToolExport? = null,
)

data class Plugin2ToolExport(val contractVersion: Int, val resultFields: Set<String>) {
    companion object {
        fun parse(json: JSONObject): Plugin2ToolExport {
            val version = json.opt("contractVersion") as? Int ?: 0
            require(version > 0) { "export.contractVersion 必须是正整数" }
            val fields = json.getJSONArray("resultFields")
            require(fields.length() in 1..32) { "export.resultFields 必须声明 1 到 32 个字段" }
            val names = (0 until fields.length()).map { index ->
                val field = fields.opt(index) as? String
                require(field != null && field.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,63}"))) {
                    "export.resultFields 包含无效字段名"
                }
                field
            }.toSet()
            require(names.size == fields.length()) { "export.resultFields 包含重复字段名" }
            return Plugin2ToolExport(version, names)
        }
    }
}

data class Plugin2CommandRef(
    val id: String,
    val name: String,
    val title: Plugin2LocalizedText,
    val description: Plugin2LocalizedText,
    val prompt: String? = null,
    val handler: String? = null,
    val argsHint: String = "",
)

data class Plugin2FileRef(
    val id: String,
    val file: String,
)

data class Plugin2ProviderRef(
    val id: String,
    val name: Plugin2LocalizedText,
    val description: Plugin2LocalizedText,
    val format: String,
    val baseUrl: String,
)

data class Plugin2HookRef(
    val id: String,
    val event: String,
    val mode: String = "observe",
    val handler: String,
)

data class Plugin2PreferenceOption(
    val value: String,
    val label: Plugin2LocalizedText,
)

data class Plugin2PreferenceRef(
    val key: String,
    val type: String, // string | password | boolean | select | number
    val title: Plugin2LocalizedText,
    val description: Plugin2LocalizedText,
    val defaultValue: String? = null,
    val options: List<Plugin2PreferenceOption> = emptyList(),
    val required: Boolean = false,
)

data class Plugin2UiEntryRef(
    val id: String,
    val title: Plugin2LocalizedText,
    val slot: String,
    val page: String? = null,
    val handler: String? = null,
    val icon: String = "box",
    val confirm: Boolean = false,
)

data class Plugin2ScreenRef(
    val id: String,
    val title: Plugin2LocalizedText,
    val target: String,
    val icon: String = "grid",
    val file: String? = null,
    val handler: String? = null,
)

data class Plugin2StyleTokens(
    val chatInputRadius: Float? = null,
    val chatInputShadow: Float? = null,
    val chatInputMinHeight: Float? = null,
    val chatInputColor: String? = null,
    val bubbleRadius: Float? = null,
    val bubbleUserColor: String? = null,
    val bubbleUserTextColor: String? = null,
    val topBarColor: String? = null,
    val topBarTextColor: String? = null,
    val drawerColor: String? = null,
    val drawerTextColor: String? = null,
    val messageTextColor: String? = null,
    val iconColor: String? = null,
) {
    val isEmpty: Boolean
        get() = listOf(
            chatInputRadius, chatInputShadow, chatInputMinHeight, chatInputColor,
            bubbleRadius, bubbleUserColor, bubbleUserTextColor,
            topBarColor, topBarTextColor, drawerColor, drawerTextColor, messageTextColor, iconColor,
        ).all { it == null }
}

fun mergePlugin2StyleTokens(tokens: List<Plugin2StyleTokens>): Plugin2StyleTokens? {
    if (tokens.isEmpty()) return null
    fun <T> pick(selector: (Plugin2StyleTokens) -> T?): T? = tokens.firstNotNullOfOrNull(selector)
    val merged = Plugin2StyleTokens(
        chatInputRadius = pick { it.chatInputRadius },
        chatInputShadow = pick { it.chatInputShadow },
        chatInputMinHeight = pick { it.chatInputMinHeight },
        chatInputColor = pick { it.chatInputColor },
        bubbleRadius = pick { it.bubbleRadius },
        bubbleUserColor = pick { it.bubbleUserColor },
        bubbleUserTextColor = pick { it.bubbleUserTextColor },
        topBarColor = pick { it.topBarColor },
        topBarTextColor = pick { it.topBarTextColor },
        drawerColor = pick { it.drawerColor },
        drawerTextColor = pick { it.drawerTextColor },
        messageTextColor = pick { it.messageTextColor },
        iconColor = pick { it.iconColor },
    )
    return merged.takeUnless { it.isEmpty }
}

object MiniAppPermissions {
    const val STORAGE = "storage"
    const val FILES_PRIVATE = "files.private"
    const val FILES_EXPORT = "files.export"
    const val FILES_IMPORT = "files.import"
    const val MODELS_GENERATE = "models.generate"
    const val MODELS_EMBED = "models.embed"
    const val TOOLS_INVOKE = "tools.invoke"
    const val NOTIFY = "notify"
    const val MICROPHONE = "microphone"
    const val CAMERA = "camera"
    const val NETWORK_FETCH = "network.fetch"
    const val WORKSPACE_TOOLS = "workspace.tools"
    const val SPEECH_ASR = "speech.asr"
    const val SPEECH_TTS = "speech.tts"
    const val BUS_CALL = "bus.call"
    const val LOCATION = "location"
    const val MEDIA_READ = "media_read"
    const val SCREEN_CAPTURE = "screen_capture"
    const val CLIPBOARD = "clipboard"

    val ALL = setOf(
        STORAGE, FILES_PRIVATE, FILES_EXPORT, FILES_IMPORT, MODELS_GENERATE, MODELS_EMBED,
        TOOLS_INVOKE, NOTIFY, MICROPHONE, CAMERA, NETWORK_FETCH, WORKSPACE_TOOLS,
        SPEECH_ASR, SPEECH_TTS, BUS_CALL, LOCATION, MEDIA_READ, SCREEN_CAPTURE, CLIPBOARD,
    )
    val DEFAULT_GRANTED = setOf(STORAGE, FILES_PRIVATE, NOTIFY)
    val EXPLICIT_CONSENT_REQUIRED = setOf(
        FILES_EXPORT, FILES_IMPORT, MODELS_GENERATE, MODELS_EMBED, TOOLS_INVOKE,
        MICROPHONE, CAMERA, NETWORK_FETCH, WORKSPACE_TOOLS, SPEECH_ASR, SPEECH_TTS, BUS_CALL, LOCATION,
        MEDIA_READ, SCREEN_CAPTURE, CLIPBOARD,
    )
    val FORBIDDEN_HOST_PRIVILEGES = setOf(
        "root", "shell", "adb", "accessibility", "device_control", "gui_control", "host_db", "system_settings",
    )

    fun labelFor(permission: String): String = when (permission) {
        STORAGE -> "独立数据存储"
        FILES_PRIVATE -> "应用私有文件"
        FILES_EXPORT -> "导出文件到设备"
        FILES_IMPORT -> "从设备导入文件"
        MODELS_GENERATE -> "调用宿主 AI 模型"
        MODELS_EMBED -> "文本向量计算"
        TOOLS_INVOKE -> "调用已授权插件工具"
        NOTIFY -> "应用通知与提示"
        MICROPHONE -> "使用麦克风"
        CAMERA -> "使用摄像头"
        NETWORK_FETCH -> "受控声明式网络访问"
        WORKSPACE_TOOLS -> "受控工作区与对象句柄"
        SPEECH_ASR -> "语音转写 (ASR)"
        SPEECH_TTS -> "语音合成 (TTS)"
        BUS_CALL -> "调用能力总线工具"
        LOCATION -> "获取设备定位"
        MEDIA_READ -> "读取相册与截图"
        SCREEN_CAPTURE -> "截取应用画面"
        CLIPBOARD -> "访问系统剪贴板"
        else -> permission
    }
}

data class MiniAppDeclaration(
    val entry: String,
    val displayMode: String = "immersive",
    val themeColor: String? = null,
    val accentColor: String? = null,
    val category: String = "",
    val spaFallback: Boolean = true,
    val schemaVersion: Int = 1,
    val permissions: List<String> = emptyList(),
)

data class Plugin2Contributes(
    val tools: List<Plugin2ToolRef> = emptyList(),
    val commands: List<Plugin2CommandRef> = emptyList(),
    val skills: List<Plugin2FileRef> = emptyList(),
    val agents: List<Plugin2FileRef> = emptyList(),
    val mcp: List<Plugin2FileRef> = emptyList(),
    val providers: List<Plugin2ProviderRef> = emptyList(),
    val hooks: List<Plugin2HookRef> = emptyList(),
    val preferences: List<Plugin2PreferenceRef> = emptyList(),
    val uiEntries: List<Plugin2UiEntryRef> = emptyList(),
    val screens: List<Plugin2ScreenRef> = emptyList(),
    val styleTokens: Plugin2StyleTokens? = null,
    val configPage: String? = null,
) {
    val isEmpty: Boolean
        get() = tools.isEmpty() && commands.isEmpty() && skills.isEmpty() &&
            agents.isEmpty() && mcp.isEmpty() && providers.isEmpty() &&
            hooks.isEmpty() && preferences.isEmpty() && uiEntries.isEmpty() &&
            screens.isEmpty() && (styleTokens == null || styleTokens.isEmpty) &&
            configPage.isNullOrBlank()
}

data class Plugin2Manifest(
    val manifestVersion: Int,
    val id: String,
    val name: Plugin2LocalizedText,
    val version: String,
    val publisher: String,
    val repository: String,
    val description: Plugin2LocalizedText,
    val license: String,
    val icon: String,
    val enginesPluginApi: String,
    val runtime: Plugin2RuntimeRef?,
    val contributes: Plugin2Contributes,
    val login: Plugin2LoginDeclaration? = null,
    val appType: String = "tool",
    val miniApp: MiniAppDeclaration? = null,
    val network: Plugin2NetworkDeclaration = Plugin2NetworkDeclaration(),
    val triggers: List<Plugin2TriggerRef> = emptyList(),
    val watchers: List<Plugin2WatcherRef> = emptyList(),
    val requires: Plugin2RequirementsRef = Plugin2RequirementsRef(),
    val permissions: List<String> = emptyList(),
) {
    val isMiniApp: Boolean
        get() = appType == "mini_app" || miniApp != null

    val isLiveSpace: Boolean
        get() = runtime?.resident == true || watchers.isNotEmpty()

    fun declaredPermissions(): List<String> = buildList {
        miniApp?.permissions?.let(::addAll)
        addAll(permissions)
    }.distinct()

    fun primaryEntryPage(): String? =
        miniApp?.entry?.takeIf { it.isNotBlank() }
            ?: contributes.configPage
            ?: contributes.uiEntries.firstNotNullOfOrNull { it.page }

    fun requiresApprovalForUiOrPrivileged(): Boolean =
        login != null ||
            network.allowedDomains.isNotEmpty() ||
            triggers.isNotEmpty() ||
            watchers.isNotEmpty() ||
            contributes.screens.isNotEmpty() ||
            (contributes.styleTokens != null && !contributes.styleTokens.isEmpty) ||
            contributes.uiEntries.isNotEmpty() ||
            !contributes.configPage.isNullOrBlank() ||
            contributes.providers.isNotEmpty() ||
            contributes.hooks.isNotEmpty() ||
            runtime != null ||
            declaredPermissions().any { it in MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED }

    fun coversApprovalScopeOf(next: Plugin2Manifest): Boolean =
        (next.runtime == null || runtime == next.runtime) &&
            (next.login == null || login == next.login) &&
            network.allowedDomains.containsAll(next.network.allowedDomains) &&
            triggers.containsAll(next.triggers) &&
            watchers.containsAll(next.watchers) &&
            requires.linuxProfiles.containsAll(next.requires.linuxProfiles) &&
            (next.contributes.configPage == null || contributes.configPage == next.contributes.configPage) &&
            (next.contributes.styleTokens == null || contributes.styleTokens == next.contributes.styleTokens) &&
            contributes.providers.containsAll(next.contributes.providers) &&
            contributes.hooks.containsAll(next.contributes.hooks) &&
            contributes.tools.containsAll(next.contributes.tools) &&
            contributes.commands.containsAll(next.contributes.commands) &&
            contributes.screens.containsAll(next.contributes.screens) &&
            contributes.uiEntries.containsAll(next.contributes.uiEntries) &&
            next.declaredPermissions().filter { it in MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED }
                .all { it in declaredPermissions() }

    fun permissionSummaryLines(): List<String> = buildList {
        if (miniApp != null) {
            add("独立 Mini App（${if (miniApp.displayMode == "immersive") "全屏自由界面" else "标准页"}）")
        }
        declaredPermissions().forEach { perm ->
            add(MiniAppPermissions.labelFor(perm))
        }
        if (network.allowedDomains.isNotEmpty()) {
            add("声明外网白名单（${network.allowedDomains.joinToString(", ")}）")
        }
        if (triggers.isNotEmpty()) add("声明 ${triggers.size} 项定时/系统事件触发器")
        if (watchers.isNotEmpty()) add("定时刷新（${watchers.size} 项 Watcher）")
        if (requires.linuxProfiles.isNotEmpty()) add("依赖 Linux 环境包（${requires.linuxProfiles.joinToString(", ")}）")
        if (runtime != null) add("独立${runtime.type}进程${if (runtime.resident) "（常驻服务）" else ""}")
        if (contributes.tools.isNotEmpty()) add("提供 ${contributes.tools.size} 个 AI 工具")
        if (contributes.commands.isNotEmpty()) add("注册 ${contributes.commands.size} 个 / 斜杠命令")
        if (contributes.uiEntries.isNotEmpty()) add("挂载 ${contributes.uiEntries.size} 处宿主界面入口")
        if (contributes.screens.isNotEmpty()) add("接管屏幕（${contributes.screens.joinToString { it.target }}）")
        if (contributes.styleTokens != null && !contributes.styleTokens.isEmpty) add("覆写 Nexo 外观样式令牌")
        if (contributes.providers.isNotEmpty()) add("注册 ${contributes.providers.size} 个模型反代供应商")
        if (contributes.hooks.isNotEmpty()) add("监听/拦截 ${contributes.hooks.size} 个运行生命周期")
        if (contributes.preferences.isNotEmpty()) add("生成 ${contributes.preferences.size} 项原生配置")
    }
}

object Plugin2ManifestParser {
    private val ID_PATTERN = Regex("""^[\p{L}][\p{L}\p{N}_-]*\.[\p{L}][\p{L}\p{N}_-]*$""")
    private val SEMVER_PATTERN = Regex("""^\d+\.\d+\.\d+(?:-[A-Za-z0-9.-]+)?$""")
    private val COLOR_TOKENS = setOf(
        "primary", "surface", "onSurface", "cardSurface", "pageBackground",
        "mutedSurface", "subtleText", "subtleBorder", "success", "warning", "info", "error",
    )
    private val HEX_COLOR = Regex("^#(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$")
    private val STYLE_TOKEN_KEYS = setOf(
        "chatInputRadius", "chatInputShadow", "chatInputMinHeight", "chatInputColor",
        "bubbleRadius", "bubbleUserColor", "bubbleUserTextColor", "topBarColor", "topBarTextColor",
        "drawerColor", "drawerTextColor", "messageTextColor", "iconColor",
    )

    fun isValidColorSpec(raw: String): Boolean = raw in COLOR_TOKENS || HEX_COLOR.matches(raw)

    fun isValidId(value: String): Boolean = ID_PATTERN.matches(value)

    fun safeJsonDepth(raw: String, max: Int): Boolean {
        var depth = 0
        var quoted = false
        var escaped = false
        for (ch in raw) {
            if (quoted) {
                if (escaped) escaped = false
                else if (ch == '\\') escaped = true
                else if (ch == '"') quoted = false
            } else when (ch) {
                '"' -> quoted = true
                '{', '[' -> if (++depth > max) return false
                '}', ']' -> if (--depth < 0) return false
                '\'', '#', ';', '=' -> return false // Reject org.json's relaxed non-JSON syntax outside strings.
            }
        }
        return depth == 0 && !quoted
    }

    fun unknownStyleTokens(root: JSONObject): List<String> =
        root.optJSONObject("contributes")?.optJSONObject("styleTokens")?.keys()?.asSequence()
            ?.filterNot(STYLE_TOKEN_KEYS::contains)?.sorted()?.toList().orEmpty()

    fun parse(rawJson: String): Plugin2Manifest = parse(JSONObject(rawJson))

    fun parse(root: JSONObject): Plugin2Manifest {
        val manifestVersion = root.optInt("manifestVersion", -1)
        require(manifestVersion == 1) { "manifestVersion 必须为 1" }
        val id = root.getString("id").trim()
        require(isValidId(id)) { "插件 id 格式无效：$id（应为 publisher.name）" }
        val name = Plugin2LocalizedText.parse(root.opt("name"))
        require(name.resolve().isNotBlank()) { "插件 name 不能为空" }
        val version = root.getString("version").trim()
        require(SEMVER_PATTERN.matches(version)) { "version 必须符合语义化版本 x.y.z：$version" }
        val publisher = root.optString("publisher").trim().ifBlank { id.substringBefore('.') }
        val repository = root.optString("repository").trim()
        val description = Plugin2LocalizedText.parse(root.opt("description"))
        val license = root.optString("license", "MIT").trim()
        val icon = root.optString("icon", "box").trim()
        val enginesPluginApi = root.optJSONObject("engines")?.optString("pluginApi", "^1.0.0")?.trim().orEmpty().ifBlank { "^1.0.0" }

        val runtime = root.optJSONObject("runtime")?.let { rt ->
            val rawType = rt.getString("type").trim().lowercase()
            val type = when (rawType) {
                "node", "nodejs" -> Plugin2RuntimeTypes.JAVASCRIPT
                else -> rawType
            }
            require(type in Plugin2RuntimeTypes.ALL) { "不支持的 runtime.type：$rawType" }
            val entry = rt.getString("entry").trim()
            require(entry.isNotEmpty()) { "runtime.entry 不能为空" }
            val cmdArr = rt.optJSONArray("command")
            val command = if (cmdArr != null) {
                (0 until cmdArr.length()).map { cmdArr.getString(it) }
            } else null
            Plugin2RuntimeRef(
                type = type,
                entry = entry,
                command = command,
                resident = rt.optBoolean("resident", false),
            )
        }

        val c = root.optJSONObject("contributes") ?: throw IllegalArgumentException("缺少 contributes 字段")

        fun parseFileList(key: String): List<Plugin2FileRef> {
            val arr = c.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                Plugin2FileRef(id = obj.getString("id").trim(), file = obj.getString("file").trim())
            }
        }

        val tools = (c.optJSONArray("tools") ?: JSONArray()).let { arr ->
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val inputSchema = obj.opt("inputSchema") as? String
                require(!inputSchema.isNullOrBlank()) {
                    "tools[$i].inputSchema 必须是包内相对路径字符串，例如 dist/schema.json"
                }
                val export = obj.optJSONObject("export")?.let(Plugin2ToolExport::parse)
                require(!obj.has("export") || (export != null && runtime?.type in Plugin2RuntimeTypes.ALL)) {
                    "tools[$i].export 需要有效运行时（QuickJS / Python / Node）及契约声明"
                }
                Plugin2ToolRef(
                    id = obj.getString("id").trim(),
                    title = Plugin2LocalizedText.parse(obj.opt("title")),
                    description = Plugin2LocalizedText.parse(obj.opt("description")),
                    inputSchema = inputSchema.trim(),
                    handler = obj.getString("handler").trim(),
                    ui = obj.optString("ui").trim().takeIf(String::isNotEmpty),
                    export = export,
                )
            }
        }

        val commands = (c.optJSONArray("commands") ?: JSONArray()).let { arr ->
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val cmdName = obj.getString("name").trim().removePrefix("/")
                require(cmdName.isNotEmpty()) { "commands[$i].name 不能为空" }
                val prompt = obj.optString("prompt").trim().takeIf(String::isNotEmpty)
                val handler = obj.optString("handler").trim().takeIf(String::isNotEmpty)
                require(prompt != null || handler != null) { "command $cmdName 必须声明 prompt 或 handler" }
                Plugin2CommandRef(
                    id = obj.optString("id", cmdName).trim(),
                    name = cmdName,
                    title = Plugin2LocalizedText.parse(obj.opt("title") ?: cmdName),
                    description = Plugin2LocalizedText.parse(obj.opt("description")),
                    prompt = prompt,
                    handler = handler,
                    argsHint = obj.optString("argsHint").trim(),
                )
            }
        }

        val providers = (c.optJSONArray("providers") ?: JSONArray()).let { arr ->
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val format = obj.getString("format").trim().lowercase()
                require(format == "openai") { "providers.format 目前只支持 openai" }
                Plugin2ProviderRef(
                    id = obj.getString("id").trim(),
                    name = Plugin2LocalizedText.parse(obj.opt("name")),
                    description = Plugin2LocalizedText.parse(obj.opt("description")),
                    format = format,
                    baseUrl = obj.getString("baseUrl").trim(),
                )
            }
        }

        val hooks = (c.optJSONArray("hooks") ?: JSONArray()).let { arr ->
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val event = obj.getString("event").trim()
                require(event in Plugin2HookEvents.ALL) { "不支持的 hook event：$event" }
                val mode = obj.optString("mode", "observe").trim().lowercase()
                require(mode in setOf("observe", "transform")) { "不支持的 hook mode：$mode" }
                Plugin2HookRef(
                    id = obj.getString("id").trim(),
                    event = event,
                    mode = mode,
                    handler = obj.getString("handler").trim(),
                )
            }
        }

        val preferences = (c.optJSONArray("preferences") ?: JSONArray()).let { arr ->
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val type = obj.getString("type").trim().lowercase()
                require(type in setOf("string", "password", "boolean", "select", "number")) { "不支持的 preference type：$type" }
                val opts = (obj.optJSONArray("options") ?: JSONArray()).let { oArr ->
                    (0 until oArr.length()).map { j ->
                        val o = oArr.getJSONObject(j)
                        Plugin2PreferenceOption(o.getString("value"), Plugin2LocalizedText.parse(o.opt("label") ?: o.getString("value")))
                    }
                }
                Plugin2PreferenceRef(
                    key = obj.getString("key").trim(),
                    type = type,
                    title = Plugin2LocalizedText.parse(obj.opt("title") ?: obj.getString("key")),
                    description = Plugin2LocalizedText.parse(obj.opt("description")),
                    defaultValue = obj.opt("default")?.takeUnless { it == JSONObject.NULL }?.toString(),
                    options = opts,
                    required = obj.optBoolean("required", false),
                )
            }
        }

        val uiEntries = (c.optJSONArray("uiEntries") ?: JSONArray()).let { arr ->
            require(arr.length() <= 6) { "每个插件最多声明 6 条 uiEntries" }
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val slot = obj.getString("slot").trim()
                require(slot in Plugin2UiSlots.ALL) { "无效的 uiEntries.slot：$slot" }
                val page = obj.optString("page").trim().takeIf(String::isNotEmpty)
                val handler = obj.optString("handler").trim().takeIf(String::isNotEmpty)
                require((page != null) xor (handler != null)) { "uiEntries[$i] 的 page 与 handler 必须二选一" }
                Plugin2UiEntryRef(
                    id = obj.getString("id").trim(),
                    title = Plugin2LocalizedText.parse(obj.opt("title")),
                    slot = slot,
                    page = page,
                    handler = handler,
                    icon = obj.optString("icon", "box").trim(),
                    confirm = obj.optBoolean("confirm", false),
                )
            }
        }

        val screens = (c.optJSONArray("screens") ?: JSONArray()).let { arr ->
            require(arr.length() <= 3) { "每个插件最多声明 3 条 screens" }
            val seenTargets = mutableSetOf<String>()
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val target = obj.getString("target").trim()
                require(target in Plugin2ScreenTargets.ALL) { "无效的 screens.target：$target" }
                require(seenTargets.add(target)) { "同一插件对同一 target($target) 只能声明一条接管" }
                val file = obj.optString("file").trim().takeIf(String::isNotEmpty)
                val handler = obj.optString("handler").trim().takeIf(String::isNotEmpty)
                require((file != null) xor (handler != null)) { "screens[$i] 的 file 与 handler 必须恰好声明一个" }
                Plugin2ScreenRef(
                    id = obj.optString("id", target).trim().ifBlank { target },
                    title = Plugin2LocalizedText.parse(obj.opt("title")),
                    target = target,
                    icon = obj.optString("icon", "grid").trim(),
                    file = file,
                    handler = handler,
                )
            }
        }

        val styleTokens = c.optJSONObject("styleTokens")?.let { st ->
            fun optFloatBounded(key: String, min: Float, max: Float): Float? {
                if (!st.has(key) || st.isNull(key)) return null
                val v = st.getDouble(key).toFloat()
                require(v in min..max) { "styleTokens.$key 超出范围 ($min..$max): $v" }
                return v
            }
            fun optColor(key: String): String? {
                if (!st.has(key) || st.isNull(key)) return null
                val raw = st.getString(key).trim()
                require(isValidColorSpec(raw)) { "styleTokens.$key 颜色格式无效：$raw" }
                return raw
            }
            Plugin2StyleTokens(
                chatInputRadius = optFloatBounded("chatInputRadius", 0f, 48f),
                chatInputShadow = optFloatBounded("chatInputShadow", 0f, 40f),
                chatInputMinHeight = optFloatBounded("chatInputMinHeight", 0f, 160f),
                chatInputColor = optColor("chatInputColor"),
                bubbleRadius = optFloatBounded("bubbleRadius", 0f, 32f),
                bubbleUserColor = optColor("bubbleUserColor"),
                bubbleUserTextColor = optColor("bubbleUserTextColor"),
                topBarColor = optColor("topBarColor"),
                topBarTextColor = optColor("topBarTextColor"),
                drawerColor = optColor("drawerColor"),
                drawerTextColor = optColor("drawerTextColor"),
                messageTextColor = optColor("messageTextColor"),
                iconColor = optColor("iconColor"),
            )
        }

        val contributes = Plugin2Contributes(
            tools = tools,
            commands = commands,
            skills = parseFileList("skills"),
            agents = parseFileList("agents"),
            mcp = parseFileList("mcp"),
            providers = providers,
            hooks = hooks,
            preferences = preferences,
            uiEntries = uiEntries,
            screens = screens,
            styleTokens = styleTokens,
            configPage = c.optString("configPage").trim().takeIf(String::isNotEmpty),
        )
        val miniApp = root.optJSONObject("miniApp")?.let { ma ->
            val permsArr = ma.optJSONArray("permissions") ?: JSONArray()
            val perms = (0 until permsArr.length()).mapNotNull { i ->
                permsArr.optString(i).trim().takeIf(String::isNotEmpty)
            }
            MiniAppDeclaration(
                entry = ma.optString("entry", "pages/index.html").trim(),
                displayMode = ma.optString("displayMode", "immersive").trim().lowercase(),
                themeColor = ma.optString("themeColor").trim().takeIf(String::isNotEmpty),
                accentColor = ma.optString("accentColor").trim().takeIf(String::isNotEmpty),
                category = ma.optString("category").trim(),
                spaFallback = ma.optBoolean("spaFallback", true),
                schemaVersion = ma.optInt("schemaVersion", 1).coerceAtLeast(1),
                permissions = perms,
            )
        }
        val appType = root.optString("appType").trim().lowercase().ifBlank {
            if (miniApp != null) "mini_app" else "tool"
        }
        val network = root.optJSONObject("network")?.let { net ->
            val arr = net.optJSONArray("allowedDomains") ?: JSONArray()
            val domains = (0 until arr.length()).map { i ->
                val rawDomain = arr.optString(i).trim()
                val normalized = io.github.zhh_lgtm.nexo.kernel.api.PluginRuntimeFence.normalizeDomainPattern(rawDomain)
                require(normalized != null) { "network.allowedDomains[$i] 域名格式无效：$rawDomain" }
                normalized
            }.distinct()
            Plugin2NetworkDeclaration(allowedDomains = domains)
        } ?: Plugin2NetworkDeclaration()
        val triggers = (root.optJSONArray("triggers") ?: c.optJSONArray("triggers") ?: JSONArray()).let { arr ->
            require(arr.length() <= 16) { "每个插件最多声明 16 条 triggers" }
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val event = obj.getString("event").trim()
                require(event in Plugin2HookEvents.ALL) { "triggers[$i].event 不受支持：$event" }
                val handler = obj.getString("handler").trim()
                require(handler.isNotEmpty()) { "triggers[$i].handler 不能为空" }
                Plugin2TriggerRef(
                    id = obj.optString("id", "trigger_$i").trim().ifBlank { "trigger_$i" },
                    event = event,
                    handler = handler,
                    cron = obj.optString("cron").trim().takeIf(String::isNotEmpty),
                )
            }
        }
        val watchers = (root.optJSONArray("watchers") ?: c.optJSONArray("watchers") ?: JSONArray()).let { arr ->
            require(arr.length() <= 8) { "每个插件最多声明 8 条 watchers" }
            val seenIds = mutableSetOf<String>()
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                val watcherId = obj.optString("id", "watcher_$i").trim().ifBlank { "watcher_$i" }
                require(seenIds.add(watcherId)) { "watchers[$i].id 重复：$watcherId" }
                val handler = obj.optString("handler").trim()
                require(
                    handler.isNotEmpty() &&
                        Plugin2WatcherRef.HANDLER_PATTERN.matches(handler) &&
                        !handler.contains(".."),
                ) { "watchers[$i].handler 格式无效：$handler" }
                val rawInterval = if (obj.has("intervalMinutes") && !obj.isNull("intervalMinutes")) {
                    obj.getInt("intervalMinutes")
                } else {
                    Plugin2WatcherRef.DEFAULT_INTERVAL_MINUTES
                }
                val clampedInterval = rawInterval.coerceIn(
                    Plugin2WatcherRef.MIN_INTERVAL_MINUTES,
                    Plugin2WatcherRef.MAX_INTERVAL_MINUTES,
                )
                val rawEvent = obj.optString("event").trim().takeIf(String::isNotEmpty)
                if (rawEvent != null) {
                    require(rawEvent in Plugin2WatcherRef.ALLOWED_EVENTS) {
                        "watchers[$i].event 不受支持：$rawEvent"
                    }
                }
                val title = Plugin2LocalizedText.parse(obj.opt("title")).resolve().ifBlank { watcherId }
                Plugin2WatcherRef(
                    id = watcherId,
                    handler = handler,
                    intervalMinutes = clampedInterval,
                    event = rawEvent,
                    emitProposal = obj.optBoolean("emitProposal", false),
                    title = title,
                )
            }
        }
        val requires = root.optJSONObject("requires")?.let { req ->
            val profilesArr = req.optJSONArray("linuxProfiles") ?: JSONArray()
            require(profilesArr.length() <= 16) { "requires.linuxProfiles 最多声明 16 项" }
            val profiles = (0 until profilesArr.length()).map { i ->
                val raw = profilesArr.optString(i).trim().lowercase()
                require(Plugin2RequirementsRef.PROFILE_ID_PATTERN.matches(raw)) {
                    "requires.linuxProfiles[$i] 格式无效：$raw"
                }
                raw
            }.distinct()
            val minMemoryMb = if (req.has("minMemoryMb") && !req.isNull("minMemoryMb")) {
                val mem = req.getInt("minMemoryMb")
                require(mem in 1..Plugin2RequirementsRef.MAX_MEMORY_MB) {
                    "requires.minMemoryMb 超出范围 (1..${Plugin2RequirementsRef.MAX_MEMORY_MB})：$mem"
                }
                mem
            } else null
            Plugin2RequirementsRef(linuxProfiles = profiles, minMemoryMb = minMemoryMb)
        } ?: Plugin2RequirementsRef()
        val rootPermissions = (root.optJSONArray("permissions") ?: JSONArray()).let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optString(i).trim().takeIf(String::isNotEmpty)
            }.distinct()
        }
        require(!contributes.isEmpty || miniApp != null || triggers.isNotEmpty() || watchers.isNotEmpty()) {
            "contributes 至少要有一项有效贡献，或声明 miniApp / triggers / watchers"
        }
        return Plugin2Manifest(
            manifestVersion = manifestVersion,
            id = id,
            name = name,
            version = version,
            publisher = publisher,
            repository = repository,
            description = description,
            license = license,
            icon = icon,
            enginesPluginApi = enginesPluginApi,
            runtime = runtime,
            contributes = contributes,
            login = if (root.has("login")) Plugin2LoginDeclaration.parse(root.getJSONObject("login")) else null,
            appType = appType,
            miniApp = miniApp,
            network = network,
            triggers = triggers,
            watchers = watchers,
            requires = requires,
            permissions = rootPermissions,
        )
    }
}
