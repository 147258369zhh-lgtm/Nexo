package io.github.mangi.nexo.agent.mcp

import android.content.Context
import io.github.mangi.nexo.agent.terminal.LinuxPlaywrightProfile
import io.github.mangi.nexo.data.model.McpAuthorizationType
import io.github.mangi.nexo.data.model.McpExecutionTarget
import io.github.mangi.nexo.data.model.McpCredential
import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpTransportType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class StdioPreset(
    val runner: String,
    val arguments: List<String>,
    val required: List<String>,
    val optional: List<String>,
    val defaults: Map<String, String>,
) {
    val environmentNames: List<String> get() = required + optional + defaults.keys
    val needsProjectId: Boolean get() = "--project-id=PROJECT_ID" in arguments
    val needsConnectionString: Boolean get() = "--connectionString" in arguments
    val defaultConnectionString: String
        get() {
            val flagIndex = arguments.indexOf("--connectionString")
            return if (flagIndex >= 0 && flagIndex + 1 < arguments.size) arguments[flagIndex + 1] else ""
        }

    fun credential(fields: Map<String, String>): McpCredential.StdioEnvironment? {
        if (environmentNames.isEmpty()) return null
        val values = environmentNames.associateWith { fields[it] ?: defaults[it].orEmpty() }
            .filterValues(String::isNotEmpty)
        return McpCredential.StdioEnvironment(values)
    }

    fun resolvedArguments(
        projectId: String = "",
        connectionString: String = "",
        offlineOnly: Boolean = false,
    ): List<String> {
        val packageArgs = stripRunnerModePrefix(runner, arguments)
        val prefix = when (runner) {
            "npx" -> if (offlineOnly) listOf("--offline", "--no", "--") else listOf("-y", "--")
            "uvx" -> if (offlineOnly) listOf("--offline") else emptyList()
            else -> error("Unknown local MCP runner")
        }
        val combined = (prefix + packageArgs).toMutableList()
        if (needsProjectId && projectId.isNotBlank()) {
            for (i in combined.indices) {
                if (combined[i] == "--project-id=PROJECT_ID") combined[i] = "--project-id=$projectId"
            }
        }
        if (needsConnectionString && connectionString.isNotBlank()) {
            val trimmed = connectionString.trim()
            require(isValidMongoConnectionString(trimmed)) { "MongoDB 连接字符串格式无效" }
            val flagIndex = combined.indexOf("--connectionString")
            if (flagIndex >= 0 && flagIndex + 1 < combined.size) {
                combined[flagIndex + 1] = trimmed
            }
        }
        return combined
    }

    fun draft(
        entry: ConnectorCatalogEntry,
        target: String,
        projectId: String,
        linuxBackend: String = "proot",
        offlineOnly: Boolean = false,
        connectionString: String = "",
    ): McpServerSetting {
        require(entry.auth == ConnectorAuth.COMMAND)
        require(target == "debian")
        require(linuxBackend in McpExecutionTarget.backends)
        require(!needsProjectId || projectId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        if (entry.id == "playwright") {
            return McpServerSetting(id = McpPresetServerIds.newId(entry.id), name = entry.name, url = "", enabled = false,
                transportType = McpTransportType.STDIO, executionTarget = "debian", linuxBackend = linuxBackend,
                stdioCommand = LinuxPlaywrightProfile.COMMAND)
        }
        return McpServerSetting(id = McpPresetServerIds.newId(entry.id), name = entry.name, url = "", enabled = false,
            transportType = McpTransportType.STDIO,
            authorizationType = if (environmentNames.isEmpty()) McpAuthorizationType.NONE else McpAuthorizationType.STDIO_ENV,
            executionTarget = target, linuxBackend = linuxBackend, stdioCommand = runner,
            stdioArguments = resolvedArguments(projectId, connectionString, offlineOnly))
    }

    companion object {
        fun isValidMongoConnectionString(raw: String): Boolean {
            val value = raw.trim()
            return value.length in 11..2048 &&
                (value.startsWith("mongodb://") || value.startsWith("mongodb+srv://")) &&
                value.none { it.isWhitespace() || it.isISOControl() }
        }

        internal fun stripRunnerModePrefix(runner: String, args: List<String>): List<String> = when (runner) {
            "npx" -> when {
                args.take(3) == listOf("--offline", "--no", "--") -> args.drop(3)
                args.take(2) == listOf("-y", "--") -> args.drop(2)
                args.firstOrNull() == "-y" -> args.drop(1)
                else -> args
            }
            "uvx" -> if (args.firstOrNull() == "--offline") args.drop(1) else args
            else -> error("Unknown local MCP runner")
        }
    }
}

object StdioPresets {
    const val assetPath = "catalog/nexo-stdio-v1.json"
    private val safeArgument = Regex("[a-zA-Z0-9_@./:=,<>\\[\\]-]{1,220}")
    private val id = Regex("[a-z0-9_]{1,64}")
    @Volatile private var cached: Map<String, StdioPreset>? = null

    fun read(context: Context): Map<String, StdioPreset> = cached ?: parse(
        context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() },
    ).also { cached = it }

    fun parse(raw: String): Map<String, StdioPreset> {
        require(raw.length <= 80_000)
        return Json.decodeFromString<Map<String, StdioPreset>>(raw).also { all ->
            require(all.size == 82 && all.keys.all { it.matches(id) })
            all.values.forEach { row ->
                val validPrefix = when (row.runner) {
                    "npx" -> row.arguments.take(2) == listOf("-y", "--") ||
                        row.arguments.take(3) == listOf("--offline", "--no", "--")
                    "uvx" -> row.arguments.isNotEmpty()
                    else -> error("Unknown local MCP runner")
                }
                val packageArgs = StdioPreset.stripRunnerModePrefix(row.runner, row.arguments)
                require(validPrefix && packageArgs.isNotEmpty() && row.arguments.size in 1..16 &&
                    row.arguments.all { it.matches(safeArgument) })
                require(row.environmentNames.size <= 16 && row.environmentNames.distinct().size == row.environmentNames.size &&
                    row.environmentNames.all(::isAllowedMcpEnvironmentName) && row.defaults.values.all { it.matches(safeArgument) })
            }
        }
    }
}


