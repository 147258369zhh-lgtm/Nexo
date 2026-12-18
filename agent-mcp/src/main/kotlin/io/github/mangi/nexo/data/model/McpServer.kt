package io.github.mangi.nexo.data.model

import kotlinx.serialization.Serializable

object McpProtocolMode {
    const val AUTO = "auto"
    const val LATEST = "2026-07-28"
    const val LEGACY = "2025-11-25"
}

object McpAuthorizationType {
    const val NONE = "none"
    const val BEARER = "bearer"
    const val HEADERS = "headers"
    const val URL_KEY = "url_key"
    const val OAUTH = "oauth"
    const val STDIO_ENV = "stdio_env"

    fun isBoundCredential(type: String): Boolean = isProtected(type) || type == STDIO_ENV

    fun requiresProtectedEndpoint(type: String): Boolean = isProtected(type) || type == OAUTH

    fun isProtected(type: String): Boolean = type == HEADERS || type == URL_KEY
}

/** Write-only UI input / in-memory transport material. Never part of McpServerSetting. */
sealed class McpCredential(val authorizationType: String) {
    class Headers(headers: Map<String, String>) : McpCredential(McpAuthorizationType.HEADERS) {
        val headers: Map<String, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(headers))
    }

    class StdioEnvironment(values: Map<String, String>) : McpCredential(McpAuthorizationType.STDIO_ENV) {
        val values: Map<String, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(values))
    }

    class UrlKey(val parameterName: String, val value: String) : McpCredential(McpAuthorizationType.URL_KEY)

    final override fun toString(): String = "McpCredential($authorizationType, redacted)"
}

object McpTransportType {
    const val HTTP = "http"
    const val STDIO = "stdio"

    val values = setOf(HTTP, STDIO)
}

object McpExecutionTarget {
    const val ANDROID = "android"
    const val DEBIAN = "debian"
    val values = setOf(ANDROID, DEBIAN)
    val backends = setOf("chroot", "proot")
}

@Serializable
data class McpToolDefinition(
    val name: String,
    val title: String = "",
    val description: String = "",
    val inputSchemaJson: String,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null,
)

@Serializable
data class McpServerSetting(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val transportType: String = McpTransportType.HTTP,
    val protocolMode: String = McpProtocolMode.AUTO,
    val authorizationType: String = McpAuthorizationType.NONE,
    val stdioCommand: String = "",
    val stdioArguments: List<String> = emptyList(),
    val launchCommand: String = "",
    val workingDirectory: String = "",
    val executionTarget: String = McpExecutionTarget.ANDROID,
    val linuxBackend: String = "chroot",
    val tools: List<McpToolDefinition> = emptyList(),
    val enabledToolNames: Set<String> = emptySet(),
    val createdAt: Long = System.currentTimeMillis(),
    val sortOrder: Int = 0,
    val lastRefreshedAt: Long? = null,
    val lastProtocolVersion: String? = null,
    val toolsExpireAt: Long? = null,
    val lastCheckedAt: Long? = null,
    val lastHealthyAt: Long? = null,
    val lastError: String? = null,
) {
    fun toolsExpired(now: Long): Boolean = toolsExpireAt?.let { it <= now } ?: (lastProtocolVersion == McpProtocolMode.LATEST)

    fun sameConnectionAs(other: McpServerSetting): Boolean =
        url == other.url && transportType == other.transportType && protocolMode == other.protocolMode &&
            authorizationType == other.authorizationType && stdioCommand == other.stdioCommand &&
            stdioArguments == other.stdioArguments && launchCommand == other.launchCommand &&
            workingDirectory == other.workingDirectory && executionTarget == other.executionTarget &&
            linuxBackend == other.linuxBackend

    val uniqueToolNames: Set<String>
        get() = tools.groupingBy { it.name }.eachCount().filterValues { it == 1 }.keys

    val activeTools: List<McpToolDefinition>
        get() = if (!enabled) {
            emptyList()
        } else {
            val uniqueNames = uniqueToolNames
            tools.filter { it.name in enabledToolNames && it.name in uniqueNames }
        }
}
