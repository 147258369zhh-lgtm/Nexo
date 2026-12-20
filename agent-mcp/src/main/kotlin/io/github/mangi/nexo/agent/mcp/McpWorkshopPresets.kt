package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Only resolves workshop entries; stored IDs still identify the real connection and credentials. */
object McpPresetServerIds {
    private const val CURRENT_PREFIX = "nexo-mcp-"
    private const val STORED_PREFIX = "eta-mcp-"

    fun newId(catalogId: String): String = CURRENT_PREFIX + catalogId

    fun catalogId(serverId: String): String? = when {
        serverId.startsWith(CURRENT_PREFIX) -> serverId.removePrefix(CURRENT_PREFIX)
        serverId.startsWith(STORED_PREFIX) -> serverId.removePrefix(STORED_PREFIX)
        else -> null
    }

    fun installed(
        servers: List<McpServerSetting>,
        catalogId: String,
        matches: (McpServerSetting) -> Boolean,
    ): McpServerSetting? = servers.firstOrNull { it.id == STORED_PREFIX + catalogId && matches(it) }
        ?: servers.firstOrNull { it.id == newId(catalogId) && matches(it) }

    /** Known phone execution targets remain available independently of a computer connection. */
    fun visibleToAgent(server: McpServerSetting, desktopConnected: Boolean = false): Boolean =
        desktopConnected || server.transportType != McpTransportType.STDIO ||
            (server.executionTarget in McpExecutionProcess.SUPPORTED_EXECUTION_TARGETS &&
                (catalogId(server.id) == null || server.stdioCommand.isNotBlank() || server.launchCommand.isNotBlank()))

    fun installedStdio(servers: List<McpServerSetting>, catalogId: String): McpServerSetting? =
        installed(servers, catalogId) { it.transportType == McpTransportType.STDIO }
}

enum class McpPresetGroup(val label: String) {
    OFFICE("办公与协作"),
    SEARCH("搜索与资讯"),
    DEVELOPER("开发与代码"),
    DATA("地图与数据"),
}

enum class McpPresetAuth(val label: String, val setting: String) {
    PUBLIC("无需凭证", McpAuthorizationType.NONE),
    BROWSER_OAUTH("浏览器授权", McpAuthorizationType.OAUTH),
    BEARER("需访问令牌", McpAuthorizationType.BEARER),
    HEADERS("需专用请求头", McpAuthorizationType.HEADERS),
    URL_KEY("需 URL Key", McpAuthorizationType.URL_KEY),
}

data class McpWorkshopPreset(
    val id: String,
    val name: String,
    val summary: String,
    val group: McpPresetGroup,
    val endpoint: String,
    val auth: McpPresetAuth = McpPresetAuth.BEARER,
    val credentialNames: List<String> = emptyList(),
) {
    private val parsedEndpoint = requireNotNull(endpoint.toHttpUrlOrNull())
    val serverId: String get() = McpPresetServerIds.newId(id)

    init {
        require(parsedEndpoint.isHttps && parsedEndpoint.username.isEmpty() && parsedEndpoint.password.isEmpty())
        require(parsedEndpoint.query == null && parsedEndpoint.fragment == null)
        require(
            when (auth) {
                McpPresetAuth.URL_KEY -> credentialNames.size == 1
                McpPresetAuth.HEADERS -> credentialNames.isNotEmpty()
                McpPresetAuth.PUBLIC, McpPresetAuth.BEARER, McpPresetAuth.BROWSER_OAUTH -> credentialNames.isEmpty()
            },
        )
        require(credentialNames.all { it.matches(Regex("[a-zA-Z0-9_-]{1,80}")) })
    }

    val opensAuthorization: Boolean get() = auth == McpPresetAuth.BROWSER_OAUTH ||
        McpConnectorAuthorization.officialCredentialPage(draft()) != null

    fun draft(enabled: Boolean = false) = McpServerSetting(
        id = serverId,
        name = name,
        url = endpoint,
        enabled = enabled,
        transportType = McpTransportType.HTTP,
        authorizationType = auth.setting,
    )

    fun installedIn(servers: List<McpServerSetting>): McpServerSetting? =
        McpPresetServerIds.installed(servers, id, ::matchesEndpoint)
            ?: servers.firstOrNull(::matchesEndpoint)

    fun matchesEndpoint(server: McpServerSetting): Boolean =
        server.transportType == McpTransportType.HTTP && server.launchCommand.isBlank() &&
            server.url.toHttpUrlOrNull() == parsedEndpoint
}

/**
 * Static allowlist from Eta AI ctrip.english 3.4.4 (2026111601), classes.dex connector catalog
 * (m75/l75/r75), with a reviewed auth mode for each. Drafts are disabled and contain no credentials.
 * Header and query names are public hints, not credential values or executable instructions.
 */
object McpWorkshopPresets {
    private val office = McpPresetGroup.OFFICE
    private val search = McpPresetGroup.SEARCH
    private val dev = McpPresetGroup.DEVELOPER
    private val data = McpPresetGroup.DATA

    val all = listOf(
        McpWorkshopPreset("slack", "Slack", "查找工作区讨论和消息", office, "https://mcp.slack.com/mcp"),
        McpWorkshopPreset("tencent_meeting", "腾讯会议", "管理会议和查询纪要", office, McpConnectorAuthorization.TENCENT_MEETING_ENDPOINT, McpPresetAuth.BEARER),
        McpWorkshopPreset("wps365", "WPS 365", "连接企业云文档", office, "https://openapi.wps.cn/mcp/v2/kso-yundoc/message", McpPresetAuth.HEADERS, listOf("Authorization")),
        McpWorkshopPreset("aihot", "AIHOT", "查看 AI 行业新闻和热点", search, "https://aihot.news/api/mcp", McpPresetAuth.PUBLIC),
        McpWorkshopPreset("bocha", "博查搜索", "检索中文网页和资讯", search, "https://mcp.bochaai.com/mcp"),
        McpWorkshopPreset("metaso", "秘塔搜索", "搜索网页、资讯与文档", search, "https://metaso.cn/api/mcp"),
        McpWorkshopPreset("baidu_aisearch", "百度 AI 搜索", "千帆联网搜索与参考来源", search, "https://qianfan.baidubce.com/v2/ai_search/mcp"),
        McpWorkshopPreset("zhipu_search", "智谱 Web Search", "搜索网页并返回结构化结果", search, "https://open.bigmodel.cn/api/mcp/web_search_prime/mcp"),
        McpWorkshopPreset("zhipu_reader", "智谱 Web Reader", "提取网页正文", search, "https://open.bigmodel.cn/api/mcp/web_reader/mcp"),
        McpWorkshopPreset("github", "GitHub", "连接 GitHub 仓库与协作工具", dev, "https://api.githubcopilot.com/mcp/"),
        McpWorkshopPreset("zhipu_zread", "智谱 Zread", "阅读仓库文档与代码", dev, "https://open.bigmodel.cn/api/mcp/zread/mcp"),
        McpWorkshopPreset("tencent_lbs", "腾讯位置服务", "地点搜索、地址转换与路线查询", data, "https://mcp.map.qq.com/mcp", McpPresetAuth.URL_KEY, listOf("key")),
        McpWorkshopPreset("juhe", "聚合数据", "访问令牌已开通的数据接口", data, "https://mcp.juhe.cn/mcp", McpPresetAuth.HEADERS, listOf("Authorization")),
        McpWorkshopPreset("context7", "Context7", "查找开发库与框架文档", dev, "https://mcp.context7.com/mcp"),
        McpWorkshopPreset("amap", "高德地图", "地点搜索、路线规划与地理编码", data, "https://mcp.amap.com/mcp", McpPresetAuth.URL_KEY, listOf("key")),
        McpWorkshopPreset("baidu_map", "百度地图", "查询地点、路线与附近服务", data, "https://mcp.map.baidu.com/mcp", McpPresetAuth.URL_KEY, listOf("ak")),
        McpWorkshopPreset("didi", "滴滴出行", "查询出行相关信息", data, "https://mcp.didichuxing.com/mcp-servers", McpPresetAuth.URL_KEY, listOf("key")),
        McpWorkshopPreset("wenjuan", "问卷网", "连接问卷与反馈数据", office, "https://mcp.wenjuan.com", McpPresetAuth.HEADERS, listOf("API-Key")),
        McpWorkshopPreset("tuniu", "途牛旅行", "查询酒店信息", data, "https://openapi.tuniu.cn/mcp/hotel", McpPresetAuth.HEADERS, listOf("apiKey")),
        McpWorkshopPreset("feishu_project", "飞书项目", "查询项目与工作项", office, "https://project.feishu.cn/mcp_server/v1", McpPresetAuth.HEADERS, listOf("X-Mcp-Token")),
        McpWorkshopPreset("modao", "墨刀", "连接设计稿与原型", dev, "https://modao.cc/agent-py/ai/mcp", McpPresetAuth.HEADERS, listOf("modao-token")),
        McpWorkshopPreset("tianyancha", "天眼查", "查找企业资料", data, "https://mcp.tianyancha.com/mcp", McpPresetAuth.HEADERS, listOf("Authorization")),
        McpWorkshopPreset("tencent_websearch", "腾讯云联网搜索", "检索网页与资讯", search, "https://agent.html5.qq.com/prosearch/sse", McpPresetAuth.HEADERS,
            listOf("TENCENTCLOUD_SECRET_ID", "TENCENTCLOUD_SECRET_KEY", "source")),
        McpWorkshopPreset("patsnap", "智慧芽", "查找专利与研发资料", data, "https://connect.zhihuiya.com/2b0355/logic-mcp", McpPresetAuth.URL_KEY, listOf("apikey")),
    )

    val byId = all.associateBy { it.id }

    fun search(query: String): List<McpWorkshopPreset> {
        val term = query.trim()
        if (term.isEmpty()) return all
        return all.filter { preset ->
            listOf(preset.name, preset.summary, preset.id, preset.group.label, preset.auth.label)
                .any { it.contains(term, ignoreCase = true) }
        }
    }
}

