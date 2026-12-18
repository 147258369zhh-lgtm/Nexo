package io.github.mangi.nexo.data.db

import io.github.mangi.nexo.data.model.McpServerSetting
import io.github.mangi.nexo.data.model.McpToolDefinition
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private val mcpJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun McpServerSetting.toEntity(): McpServerEntity = McpServerEntity(
    id = id,
    name = name,
    url = url,
    enabled = enabled,
    transportType = transportType,
    protocolMode = protocolMode,
    authorizationType = authorizationType,
    stdioCommand = stdioCommand,
    stdioArgumentsJson = mcpJson.encodeToString(ListSerializer(String.serializer()), stdioArguments),
    launchCommand = launchCommand,
    workingDirectory = workingDirectory,
    executionTarget = executionTarget,
    linuxBackend = linuxBackend,
    toolsJson = mcpJson.encodeToString(ListSerializer(McpToolDefinition.serializer()), tools),
    enabledToolNamesJson = mcpJson.encodeToString(SetSerializer(String.serializer()), enabledToolNames),
    createdAt = createdAt,
    sortOrder = sortOrder,
    lastRefreshedAt = lastRefreshedAt,
    lastProtocolVersion = lastProtocolVersion,
    toolsExpireAt = toolsExpireAt,
    lastCheckedAt = lastCheckedAt,
    lastHealthyAt = lastHealthyAt,
    lastError = lastError,
)

internal fun McpServerEntity.toDomain(): McpServerSetting = McpServerSetting(
    id = id,
    name = name,
    url = url,
    enabled = enabled,
    transportType = transportType,
    protocolMode = protocolMode,
    authorizationType = authorizationType,
    stdioCommand = stdioCommand,
    stdioArguments = runCatching {
        mcpJson.decodeFromString(ListSerializer(String.serializer()), stdioArgumentsJson)
    }.getOrDefault(emptyList()),
    launchCommand = launchCommand,
    workingDirectory = workingDirectory,
    executionTarget = executionTarget,
    linuxBackend = linuxBackend,
    tools = runCatching {
        mcpJson.decodeFromString(ListSerializer(McpToolDefinition.serializer()), toolsJson)
    }.getOrDefault(emptyList()),
    enabledToolNames = runCatching {
        mcpJson.decodeFromString(SetSerializer(String.serializer()), enabledToolNamesJson)
    }.getOrDefault(emptySet()),
    createdAt = createdAt,
    sortOrder = sortOrder,
    lastRefreshedAt = lastRefreshedAt,
    lastProtocolVersion = lastProtocolVersion,
    toolsExpireAt = toolsExpireAt,
    lastCheckedAt = lastCheckedAt,
    lastHealthyAt = lastHealthyAt,
    lastError = lastError,
)
