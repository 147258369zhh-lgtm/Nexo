package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.data.model.McpServerSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
enum class ConnectorCategory(val label: String) {
    OFFICE("办公与文档"),
    COLLAB("项目与协作"),
    DEV("开发与代码"),
    DATA("搜索、地图与数据"),
    DESIGN("设计与内容"),
    COMMERCE("商业与支付"),
    CLOUD("网盘"),
    EMAIL("邮箱"),
    LOCAL("本地工具"),
}

/** Describes the catalog entry, not a credential or an assertion that Nexo can log in. */
@Serializable
enum class ConnectorAuth(val label: String) {
    OAUTH("浏览器授权"),
    HEADERS("专用请求头"),
    BEARER("访问令牌"),
    URL_KEY("URL Key"),
    PUBLIC("无需凭证"),
    COMMAND("本地套件"),
    CLOUD_DRIVE("网盘账号"),
    EMAIL("邮箱账号"),
    MANUAL("手动配置"),
    CUSTOM("手动添加"),
}

enum class ConnectorReadinessTier(val priority: Int, val badge: String) {
    REMOTE_PUBLIC(0, "开箱可用"),
    REMOTE_OAUTH(1, "OAuth"),
    REMOTE_KEY(2, "需填 Key"),
    NATIVE_CONNECTOR(3, "连接中心"),
    LOCAL_LINUX(4, "需 Linux 运行"),
    CUSTOM(5, "手动配置"),
}

enum class ConnectorReadinessFilter(val label: String) {
    ALL("全部"),
    REMOTE_DIRECT("远程直连"),
    NEEDS_KEY("需填 Key"),
    NEEDS_LINUX("需 Linux 运行");

    fun matches(tier: ConnectorReadinessTier): Boolean = when (this) {
        ALL -> true
        REMOTE_DIRECT -> tier == ConnectorReadinessTier.REMOTE_PUBLIC || tier == ConnectorReadinessTier.REMOTE_OAUTH
        NEEDS_KEY -> tier == ConnectorReadinessTier.REMOTE_KEY
        NEEDS_LINUX -> tier == ConnectorReadinessTier.LOCAL_LINUX
    }
}

@Serializable
data class ConnectorCatalogEntry(
    val id: String,
    val name: String,
    val summary: String,
    val category: ConnectorCategory,
    val auth: ConnectorAuth,
    val mark: String,
    val tint: String,
    val endpoint: String? = null,
    val domestic: Boolean = false,
) {
    val isNonMcp: Boolean get() = auth == ConnectorAuth.EMAIL || auth == ConnectorAuth.CLOUD_DRIVE

    fun readinessTier(preset: McpWorkshopPreset? = toRemotePreset()): ConnectorReadinessTier = when {
        isNonMcp -> ConnectorReadinessTier.NATIVE_CONNECTOR
        auth == ConnectorAuth.COMMAND -> ConnectorReadinessTier.LOCAL_LINUX
        auth == ConnectorAuth.CUSTOM -> ConnectorReadinessTier.CUSTOM
        preset?.auth == McpPresetAuth.PUBLIC -> ConnectorReadinessTier.REMOTE_PUBLIC
        preset?.auth == McpPresetAuth.BROWSER_OAUTH -> ConnectorReadinessTier.REMOTE_OAUTH
        else -> ConnectorReadinessTier.REMOTE_KEY
    }

    fun toRemotePreset(): McpWorkshopPreset? {
        if (isNonMcp || auth == ConnectorAuth.COMMAND || auth == ConnectorAuth.CUSTOM) return null
        val reviewed = McpWorkshopPresets.byId[id]
        if (auth != ConnectorAuth.OAUTH && reviewed != null) return reviewed
        // The historical catalog asset is preserved; its Tencent OAuth hint does not select DCR.
        if (id == "tencent_meeting" && reviewed != null && reviewed.endpoint == endpoint) return reviewed
        val url = endpoint?.takeIf(ConnectorCatalog::isPlainProviderEndpoint) ?: return null
        val mode = when (auth) {
            ConnectorAuth.OAUTH -> McpPresetAuth.BROWSER_OAUTH
            ConnectorAuth.BEARER -> McpPresetAuth.BEARER
            ConnectorAuth.PUBLIC -> McpPresetAuth.PUBLIC
            else -> return null // Unreviewed header/query requirements need explicit setup.
        }
        val group = when (category) {
            ConnectorCategory.OFFICE, ConnectorCategory.COLLAB -> McpPresetGroup.OFFICE
            ConnectorCategory.DEV, ConnectorCategory.DESIGN -> McpPresetGroup.DEVELOPER
            else -> McpPresetGroup.DATA
        }
        return McpWorkshopPreset(id, name, summary, group, url, mode)
    }
}

@Serializable
private data class ConnectorCatalogDocument(val schemaVersion: Int, val entries: List<ConnectorCatalogEntry>)

class CatalogDirectory(val entries: List<ConnectorCatalogEntry>, val fallback: Boolean = false) {
    val remoteDrafts = entries.mapNotNull { entry -> entry.toRemotePreset()?.let { entry.id to it } }.toMap()
}

object ConnectorCatalog {
    suspend fun directory(context: Context): CatalogDirectory = withContext(Dispatchers.IO) {
        try {
            CatalogDirectory(read(context))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CatalogDirectory(fallback(), fallback = true)
        }
    }

    fun hasBrowserPreset(context: Context, saved: McpServerSetting): Boolean = read(context).any { row ->
        val preset = row.toRemotePreset()
        preset != null && preset.auth == McpPresetAuth.BROWSER_OAUTH && preset.matchesEndpoint(saved)
    }

    const val assetPath = "catalog/nexo-connectors-v1.json"
    private val idPattern = Regex("[a-z0-9_]{1,64}")
    private val tintPattern = Regex("#[A-F0-9]{6}")
    private val domainPattern = Regex("(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,63}")
    private val endpointPathPattern = Regex("/[a-zA-Z0-9._/-]*")
    private val querySeparator = Regex("\\s+")
    private val cloudDriveIds = setOf("pan115", "pan123")
    private val reservedSuffixes = setOf("local", "localhost", "test", "invalid", "example", "onion")

    @Volatile private var cached: List<ConnectorCatalogEntry>? = null

    fun read(context: Context): List<ConnectorCatalogEntry> = cached ?: parse(
        context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() },
    ).also { cached = it }

    fun parse(raw: String): List<ConnectorCatalogEntry> {
        require(raw.length <= 120_000 && '\uFFFD' !in raw && !raw.contains("\\uFFFD", ignoreCase = true))
        val document = Json.decodeFromString<ConnectorCatalogDocument>(raw)
        require(document.schemaVersion == 1 && document.entries.size in 1..500)
        require(document.entries.map { it.id }.toSet().size == document.entries.size)
        return document.entries.onEach { row ->
            require(row.id.matches(idPattern) && row.tint.matches(tintPattern))
            require(validText(row.name, 100) && validText(row.summary, 240) && validText(row.mark, 6))
            require((row.category == ConnectorCategory.EMAIL) == (row.auth == ConnectorAuth.EMAIL))
            require(row.auth != ConnectorAuth.CLOUD_DRIVE || (row.category == ConnectorCategory.CLOUD && row.id in cloudDriveIds))
            row.endpoint?.let { endpoint ->
                require(!row.isNonMcp && row.auth !in setOf(ConnectorAuth.CUSTOM, ConnectorAuth.COMMAND))
                require(isPlainProviderEndpoint(endpoint))
            }
        }
    }

    fun browse(
        entries: List<ConnectorCatalogEntry>,
        query: String,
        category: ConnectorCategory?,
        remoteDrafts: Map<String, McpWorkshopPreset>,
        remoteOnly: Boolean = false,
        domesticOnly: Boolean = false,
        readiness: ConnectorReadinessFilter = ConnectorReadinessFilter.ALL,
    ): List<ConnectorCatalogEntry> {
        val terms = query.trim().split(querySeparator).filter(String::isNotEmpty)
        return entries.filter { row ->
            val preset = remoteDrafts[row.id]
            val tier = row.readinessTier(preset)
            if ((category != null && row.category != category) ||
                (remoteOnly && preset == null) ||
                (domesticOnly && !row.domestic) ||
                !readiness.matches(tier)
            ) return@filter false
            if (terms.isEmpty()) return@filter true
            val fields = listOfNotNull(row.id, row.name, row.summary, row.category.label, row.auth.label,
                tier.badge, preset?.auth?.label, preset?.group?.label, row.endpoint, preset?.endpoint)
            terms.all { term -> fields.any { it.contains(term, ignoreCase = true) } }
        }.sortedBy { row -> row.readinessTier(remoteDrafts[row.id]).priority }
    }

    fun fallback(): List<ConnectorCatalogEntry> = McpWorkshopPresets.all.map { preset ->
        ConnectorCatalogEntry(
            id = preset.id,
            name = preset.name,
            summary = preset.summary,
            category = when (preset.group) {
                McpPresetGroup.OFFICE -> ConnectorCategory.OFFICE
                McpPresetGroup.SEARCH, McpPresetGroup.DATA -> ConnectorCategory.DATA
                McpPresetGroup.DEVELOPER -> ConnectorCategory.DEV
            },
            auth = when (preset.auth) {
                McpPresetAuth.PUBLIC -> ConnectorAuth.PUBLIC
                McpPresetAuth.BEARER -> ConnectorAuth.BEARER
                McpPresetAuth.HEADERS -> ConnectorAuth.HEADERS
                McpPresetAuth.URL_KEY -> ConnectorAuth.URL_KEY
                McpPresetAuth.BROWSER_OAUTH -> ConnectorAuth.OAUTH
            },
            mark = preset.name.take(2),
            tint = "#447AC3",
            endpoint = preset.endpoint,
        )
    }

    private fun validText(text: String, max: Int): Boolean = text.isNotBlank() && text.length <= max &&
        text.none { it == '\uFFFD' || it.isISOControl() }

    fun isPlainProviderEndpoint(raw: String): Boolean {
        if (!raw.startsWith("https://") || raw.length > 260 || raw.any { it.isWhitespace() || it == '\\' }) return false
        val url = raw.toHttpUrlOrNull() ?: return false
        val authority = raw.substringAfter("://").substringBefore('/')
        val rawPath = raw.substringAfter("://").substringAfter('/', "").let { "/$it" }
        return (authority.equals(url.host, ignoreCase = true) || authority.equals("${url.host}:443", ignoreCase = true)) &&
            url.isHttps && url.port == 443 && url.host.matches(domainPattern) &&
            url.host.substringAfterLast('.') !in reservedSuffixes && url.host != "localhost.localdomain" &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.encodedPath == rawPath && rawPath.matches(endpointPathPattern)
    }
}


