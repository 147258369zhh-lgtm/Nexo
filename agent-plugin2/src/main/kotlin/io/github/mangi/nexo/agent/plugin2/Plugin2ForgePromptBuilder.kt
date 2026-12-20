package io.github.mangi.nexo.agent.plugin2

data class Plugin2ForgeRecipe(
    val id: String,
    val label: String,
    val tag: String,
    val defaultRequirement: String,
    val linuxProfiles: List<String>,
    val permissions: List<String>,
    val watcherHint: String,
)

/**
 * Builds structured Nexo App Forge prompts including "活体微应用 (Live Space)" recipes
 * showcasing `runtime.resident = true`, `watchers`, `requires.linuxProfiles`, and brokered
 * capabilities (`models.embed`, `speech.asr`, `speech.tts`, `bus.call`).
 */
object Plugin2ForgePromptBuilder {
    const val MODE_AUTO: Int = 0
    const val MODE_MINI_APP: Int = 1
    const val MODE_TOOL_ONLY: Int = 2
    const val MODE_LIVE_SPACE: Int = 3

    val LIVE_SPACE_RECIPES: List<Plugin2ForgeRecipe> = listOf(
        Plugin2ForgeRecipe(
            id = "price_tracker",
            label = "价格追踪",
            tag = "常驻 · 降价提醒",
            defaultRequirement = "构建本地商品价格追踪活体微应用：定时刷新关注清单，记录历史走势，降价时发出主动建议。",
            linuxProfiles = listOf("python"),
            permissions = listOf("storage", "files.private", "notify", "network.fetch"),
            watcherHint = """{ "id": "price_poll", "handler": "watchers.pollPrices", "intervalMinutes": 30, "event": "schedule", "emitProposal": true, "title": "价格刷新" }""",
        ),
        Plugin2ForgeRecipe(
            id = "trip_board",
            label = "行程看板",
            tag = "常驻 · 定时同步",
            defaultRequirement = "构建行程看板活体微应用：整合航班/高铁与日程，后台定期更新提醒，支持能力总线查询。",
            linuxProfiles = listOf("python"),
            permissions = listOf("storage", "files.private", "notify", "bus.call"),
            watcherHint = """{ "id": "trip_sync", "handler": "watchers.syncTrips", "intervalMinutes": 30, "event": "schedule", "emitProposal": true, "title": "行程同步" }""",
        ),
        Plugin2ForgeRecipe(
            id = "offline_asr",
            label = "离线录音转写",
            tag = "语音转写 · 向量检索",
            defaultRequirement = "构建离线录音转写活体微应用：调用宿主 speech.asr 转写沙箱/工作区音频，并用 models.embed 建立语义检索。",
            linuxProfiles = listOf("python", "media"),
            permissions = listOf("storage", "files.private", "notify", "speech.asr", "models.embed", "workspace.tools"),
            watcherHint = """{ "id": "audio_index", "handler": "watchers.indexAudio", "intervalMinutes": 60, "event": "app.started", "emitProposal": false, "title": "录音索引" }""",
        ),
        Plugin2ForgeRecipe(
            id = "delivery_tracker",
            label = "投递跟踪",
            tag = "定时刷新 · 语音播报",
            defaultRequirement = "构建快递/投递跟踪活体微应用：定时刷新包裹节点，派件或异常时发建议，支持 speech.tts 一键播报。",
            linuxProfiles = listOf("python"),
            permissions = listOf("storage", "files.private", "notify", "bus.call", "speech.tts"),
            watcherHint = """{ "id": "parcel_poll", "handler": "watchers.pollParcels", "intervalMinutes": 30, "event": "schedule", "emitProposal": true, "title": "投递追踪" }""",
        ),
    )

    private fun recipeById(id: String?): Plugin2ForgeRecipe? =
        id?.let { key -> LIVE_SPACE_RECIPES.firstOrNull { it.id == key } }

    fun buildPrompt(
        requirement: String,
        forgeMode: Int,
        recipeId: String? = null,
    ): String {
        val recipe = recipeById(recipeId)
        val effectiveMode = if (recipe != null) MODE_LIVE_SPACE else forgeMode
        val modeHint = when (effectiveMode) {
            MODE_MINI_APP ->
                "请生成独立全屏 Mini App（scaffold 使用 template=\"mini-app\"），设计专属自由界面并使用 nexo.db / nexo.storage 持久化。"
            MODE_TOOL_ONLY ->
                "请生成无界面专业 Tool Plugin（scaffold 使用 template=\"tool-only\"），只做输入输出与未见样例实测，不要生成 HTML 页面。"
            MODE_LIVE_SPACE ->
                "请生成活体微应用 Live Space（scaffold 使用 template=\"live-space\"）：启用常驻 Python/Node 后端（runtime.resident=true）与定时 watchers，前端通过 nexo.invoke / nexo.storage / nexo.db 展示实时状态，严禁在插件中硬编码模型 API Key。"
            else ->
                "先判断需求属于活体微应用（live-space）、独立 Mini App（mini-app）还是无界面工具（tool-only），严禁套用随手记卡片模板。"
        }
        return buildString {
            appendLine("请阅读内置技能 `nexo-plugin-dev`，按 Nexo App Forge 规范为我构建以下能力：")
            appendLine("需求：${requirement.trim()}")
            appendLine("形态约束：$modeHint")
            if (effectiveMode == MODE_LIVE_SPACE) {
                val profiles = (recipe?.linuxProfiles ?: listOf("python"))
                    .joinToString(", ") { "\"$it\"" }
                val perms = (recipe?.permissions ?: listOf("storage", "files.private", "notify", "models.embed", "speech.asr", "speech.tts", "bus.call"))
                    .joinToString(", ") { "\"$it\"" }
                val watcherSample = recipe?.watcherHint
                    ?: """{ "id": "refresh", "handler": "watchers.refresh", "intervalMinutes": 30, "event": "schedule", "emitProposal": true, "title": "定时刷新" }"""
                appendLine("Live Space 清单要点（plugin.json）：")
                appendLine("- runtime: { \"type\": \"python\", \"entry\": \"backend/main.py\", \"resident\": true }")
                appendLine("- requires: { \"linuxProfiles\": [$profiles] }")
                appendLine("- watchers: [$watcherSample]")
                appendLine("- miniApp.permissions: [$perms]（按最小权限声明，所有 models.embed / speech.asr / speech.tts / bus.call / workspace.* / artifact.* / location 经宿主 Broker 与统一策略引擎鉴权）")
                appendLine("- 常驻后端通过环境变量 NEXO_PLUGIN_BRIDGE_URL 与 NEXO_PLUGIN_BRIDGE_TOKEN 调用宿主 JSON-RPC 2.0 桥，严禁硬编码外部 API Key。")
            }
            if (effectiveMode != MODE_TOOL_ONLY) {
                appendLine("地图、定位与外网资源规范：")
                appendLine("- 如需地图，严禁引用外网 CDN <script>（页面 CSP 固定 script-src 'self' 'unsafe-inline'）；必须引入宿主内置 /__nexo/nexo-map.css 与 /__nexo/nexo-map.js（支持 NexoMap.create 与 L.map/tileLayer/marker/circle/polyline 及离线网格回退）。")
                appendLine("- 如需定位，声明 miniApp.permissions: [\"location\"] 并调用 nexo.location.get()（仅前台定位，返回 lat/lng/gcj02Lat/gcj02Lng）；外部地图导航调用 nexo.maps.open({ lat, lng, label, mode, coordSystem })。")
                appendLine("- 如需加载外部瓦片/样式/API，必须在 plugin.json 声明 network.allowedDomains 与 network.fetch（动态 CSP 仅放行已授权域名的 img-src/connect-src/style-src）。")
            }
            appendLine("要求：完成校验、独立样例验证或真实持久化后安装，并分别如实报告校验、安装与实测结果。")
        }
    }
}
