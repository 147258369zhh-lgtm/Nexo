package io.github.mangi.nexo.agent.mcp

import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting

/** Connector-specific authorization handoff, independent of activities, Compose and browser automation. */
object McpConnectorAuthorization {
    const val TENCENT_MEETING_ENDPOINT = McpEndpointPolicy.TENCENT_MEETING_ENDPOINT
    const val TENCENT_MEETING_CREDENTIAL_PAGE = "https://meeting.tencent.com/ai-skill.html"
    private val oauthModes = setOf(McpAuthorizationType.NONE, McpAuthorizationType.BEARER, McpAuthorizationType.OAUTH)
    private val officialModes = oauthModes + McpAuthorizationType.HEADERS

    fun isTencentMeetingEndpoint(server: McpServerSetting): Boolean = McpEndpointPolicy.isTencentMeetingEndpoint(server)

    fun officialCredentialPage(server: McpServerSetting): String? = TENCENT_MEETING_CREDENTIAL_PAGE.takeIf {
        server.authorizationType in officialModes && isTencentMeetingEndpoint(server)
    }

    fun acceptsOAuthRegistration(server: McpServerSetting): Boolean = server.authorizationType in oauthModes

    fun personalTokenCredential(input: String): McpCredential.Headers {
        val token = input.trim()
        require(token.length in 1..4096 && token.all { it.code in 0x21..0x7e }) { "MCP 访问令牌格式无效" }
        // Tencent's published connector uses these two protocol headers for tokens from the official page.
        return McpCredential.Headers(mapOf("X-Tencent-Meeting-Token" to token, "X-Skill-Version" to "v1.0.1"))
    }

    fun parseProtectedInput(authorizationType: String, protectedInput: String): McpCredential? =
        when (authorizationType) {
            McpAuthorizationType.STDIO_ENV -> if (protectedInput.isBlank()) null else {
                val values = linkedMapOf<String, String>()
                protectedInput.lineSequence().filter(String::isNotBlank).forEach { line ->
                    val equals = line.indexOf('=')
                    require(equals > 0)
                    val name = line.substring(0, equals).trim()
                    require(name !in values)
                    values[name] = line.substring(equals + 1)
                }
                McpCredential.StdioEnvironment(values.filterValues(String::isNotEmpty))
            }
            McpAuthorizationType.HEADERS -> if (protectedInput.isBlank()) null else {
                val headers = linkedMapOf<String, String>()
                protectedInput.lineSequence().filter(String::isNotBlank).forEach { line ->
                    val colon = line.indexOf(':')
                    require(colon > 0)
                    val name = line.substring(0, colon).trim()
                    require(headers.keys.none { it.equals(name, ignoreCase = true) })
                    headers[name] = line.substring(colon + 1).trim()
                }
                McpCredential.Headers(headers)
            }
            else -> null
        }
}
