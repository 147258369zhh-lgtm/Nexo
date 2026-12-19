package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** Validates stored and draft input alike; credential values must never appear in the errors. */
fun validateMcpProtectedEndpoint(server: McpServerSetting): HttpUrl {
    require(server.transportType == McpTransportType.HTTP && server.launchCommand.isBlank() &&
        server.stdioCommand.isBlank() && server.stdioArguments.isEmpty()) { "此认证仅适用于远程 HTTPS MCP" }
    val endpoint = validateMcpEndpoint(server.url)
    require(endpoint.isHttps && endpoint.username.isEmpty() && endpoint.password.isEmpty() &&
        endpoint.query == null && endpoint.fragment == null &&
        '@' !in server.url.trim().substringAfter("://").substringBefore('/')) {
        "请填写不含账号、查询参数或片段的 HTTPS 地址，凭据在认证栏填写"
    }
    return endpoint
}

class McpHttpAuthorization private constructor(
    private val endpoint: HttpUrl,
    private val bearerToken: String?,
    private val credential: McpCredential?,
) {
    val endpointUrl: HttpUrl get() = endpoint

    fun applyTo(builder: Request.Builder, overrideUrl: HttpUrl? = null): Request.Builder = builder.apply {
        val baseUrl = overrideUrl ?: endpoint
        url(if (credential is McpCredential.UrlKey && baseUrl.queryParameter(credential.parameterName) == null) {
            baseUrl.newBuilder().addQueryParameter(credential.parameterName, credential.value).build()
        } else baseUrl)
        bearerToken?.let { header("Authorization", "Bearer $it") }
        if (credential is McpCredential.Headers) credential.headers.forEach { (name, value) -> header(name, value) }
    }

    companion object {
        fun create(server: McpServerSetting, bearerToken: String?, credential: McpCredential?): McpHttpAuthorization {
            if (McpAuthorizationType.isProtected(server.authorizationType)) {
                require(bearerToken == null && credential?.authorizationType == server.authorizationType) { "MCP 缺少有效凭据，请重新填写" }
                val endpoint = validateMcpProtectedEndpoint(server)
                if (McpEndpointPolicy.isTencentMeetingEndpoint(server)) endpoint.requirePublicOAuthHost()
                when (credential) {
                    is McpCredential.Headers -> validateHeaders(endpoint, credential.headers)
                    is McpCredential.UrlKey -> {
                        require(credential.parameterName.matches(QUERY_NAME)) { "MCP 查询参数名称无效" }
                        require(credential.value.length in 1..2048 && !credential.value.isBlank() &&
                            credential.value.none { it.isISOControl() } &&
                            Charsets.UTF_8.newEncoder().canEncode(credential.value)) { "MCP 查询凭据无效" }
                    }
                    is McpCredential.StdioEnvironment -> error("MCP 缺少有效凭据，请重新填写")
                }
                return McpHttpAuthorization(endpoint, null, credential)
            }
            require(credential == null) { "MCP 凭据与认证方式不匹配" }
            val token = bearerToken?.trim()?.takeIf(String::isNotEmpty)
            return when (server.authorizationType) {
                McpAuthorizationType.OAUTH -> {
                    require(token != null && token.matches(OAUTH_BEARER)) { "MCP OAuth 需要重新授权" }
                    McpHttpAuthorization(validateMcpProtectedEndpoint(server).also { it.requirePublicOAuthHost() }, token, null)
                }
                McpAuthorizationType.BEARER -> {
                    require(token != null) { "MCP 缺少有效凭据，请重新填写" }
                    val endpoint = if (McpEndpointPolicy.isTencentMeetingEndpoint(server)) {
                        validateMcpProtectedEndpoint(server).also { it.requirePublicOAuthHost() }
                    } else validateMcpEndpoint(server.url)
                    McpHttpAuthorization(endpoint, token, null)
                }
                McpAuthorizationType.NONE -> {
                    require(token == null) { "MCP 凭据与认证方式不匹配" }
                    McpHttpAuthorization(validateMcpEndpoint(server.url), null, null)
                }
                else -> error("不支持的 MCP 认证方式")
            }
        }

        private fun validateHeaders(endpoint: HttpUrl, headers: Map<String, String>) {
            require(headers.size in 1..12 && headers.values.sumOf { it.length.toLong() } <= 8192) { "MCP 请求头数量或总长度超限" }
            val seen = hashSetOf<String>()
            for ((name, value) in headers) {
                val lower = name.lowercase(java.util.Locale.ROOT)
                require(name.matches(HEADER_NAME) && seen.add(lower) && (lower !in RESERVED || (lower == "authorization" && endpoint.toString() in PROVIDER_AUTHORIZATION_HEADERS)) &&
                    RESERVED_PREFIXES.none(lower::startsWith)) { "MCP 请求头名称无效、重复或为保留名称" }
                require(value.length in 1..4096 && value == value.trim() && value.all { it.code in 0x20..0x7e }) {
                    "MCP 请求头值无效"
                }
            }
        }

        private val OAUTH_BEARER = Regex("[A-Za-z0-9._~+/-]+=*")
        private val HEADER_NAME = Regex("""[!#${'$'}%&'*+.^_`|~0-9A-Za-z-]{1,80}""")
        private val QUERY_NAME = Regex("[A-Za-z0-9_.~-]{1,80}")
        private val PROVIDER_AUTHORIZATION_HEADERS = setOf("https://mcp.tianyancha.com/mcp", "https://mcp.juhe.cn/mcp",
            "https://openapi.wps.cn/mcp/v2/kso-yundoc/message")
        private val RESERVED_PREFIXES = listOf("mcp-", "proxy-", "sec-", "content-", "x-forwarded-")
        private val RESERVED = setOf("accept", "accept-encoding", "authorization", "connection", "cookie", "expect",
            "forwarded", "host", "keep-alive", "origin", "referer", "set-cookie", "te", "trailer",
            "transfer-encoding", "upgrade", "user-agent", "via", "x-http-method", "x-http-method-override", "x-method-override")
    }
}

object McpEndpointPolicy {
    const val TENCENT_MEETING_ENDPOINT = "https://mcp.meeting.tencent.com/mcp/wemeet-open/v1"
    private val endpoint = TENCENT_MEETING_ENDPOINT.toHttpUrl()

    fun isTencentMeetingEndpoint(server: McpServerSetting): Boolean =
        server.url.toHttpUrlOrNull() == endpoint &&
            runCatching { validateMcpProtectedEndpoint(server) == endpoint }.getOrDefault(false)
}
