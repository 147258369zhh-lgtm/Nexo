package io.github.mangi.nexo.agent.capability

import java.net.URI
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Imports a conservative OpenAPI 3.x JSON or basic YAML subset into flat, model-callable actions.
 * Resolves nested local `$ref` recursively (depth <= 8, with cycle guard) across `properties`,
 * `items`, `allOf`, `oneOf`, `anyOf`, and supports `application/json` & `application/x-www-form-urlencoded`.
 * Remote references, cookies, multipart bodies and unresolved server variables are skipped.
 */
object OpenApiConnectorParser {
    fun parse(
        specification: String,
        sourceUrl: String,
        requestedName: String,
        connectorId: String,
        authType: String,
        authHeaderName: String,
        allowPrivateEndpoints: Boolean = false,
        vaultEntryId: String? = null,
    ): ApiConnectorImportResult {
        val root = parseSpecificationDocument(specification)
        val version = root.optString("openapi")
        if (!version.startsWith("3.")) {
            throw ApiConnectorException("UNSUPPORTED_OPENAPI", "当前仅支持 OpenAPI 3.x JSON/YAML 文档")
        }
        val baseUrl = resolveBaseUrl(root, sourceUrl, allowPrivateEndpoints)
        val info = root.optJSONObject("info")
        val parsedName = requestedName.trim().ifBlank {
            info?.optString("title").orEmpty().ifBlank { "外部 API" }
        }.take(80)
        val description = info?.optString("description").orEmpty().lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()
            .take(1_000)
        val paths = root.optJSONObject("paths")
            ?: throw ApiConnectorException("INVALID_OPENAPI", "OpenAPI 文档缺少 paths")
        val actions = mutableListOf<ApiConnectorAction>()
        val usedNames = mutableSetOf<String>()
        var skipped = 0
        paths.keys().asSequence().sorted().forEach { rawPath ->
            val pathObject = paths.optJSONObject(rawPath) ?: return@forEach
            val pathParameters = parameterDefinitions(pathObject.optJSONArray("parameters"), root)
            HTTP_METHODS.forEach { method ->
                val operation = pathObject.optJSONObject(method.lowercase(Locale.ROOT))
                    ?: return@forEach
                if (actions.size >= MAX_ACTIONS) {
                    skipped += 1
                    return@forEach
                }
                val parsed = runCatching {
                    parseOperation(
                        root = root,
                        path = rawPath,
                        method = method,
                        operation = operation,
                        pathParameters = pathParameters,
                        nameSeed = uniqueActionName(
                            operation.optString("operationId"),
                            method,
                            rawPath,
                            usedNames,
                        ),
                    )
                }.getOrNull()
                if (parsed == null) skipped += 1 else actions += parsed
            }
        }
        if (actions.isEmpty()) {
            throw ApiConnectorException(
                "NO_SUPPORTED_OPERATIONS",
                "OpenAPI 文档中没有可安全导入的 JSON 或表单 API 操作",
            )
        }
        val cleanSourceUrl = sourceUrl.trim().takeIf {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
        val connector = ApiConnectorDefinition(
            id = connectorId,
            name = parsedName,
            description = description,
            baseUrl = baseUrl,
            authType = authType,
            authHeaderName = authHeaderName,
            actions = actions.sortedBy(ApiConnectorAction::name),
            sourceUrl = cleanSourceUrl,
            vaultEntryId = vaultEntryId?.trim()?.takeIf(String::isNotBlank),
            allowPrivateEndpoints = allowPrivateEndpoints,
        )
        return ApiConnectorImportResult(connector = connector, skippedOperations = skipped)
    }

    fun createManualSingleEndpoint(
        connectorId: String,
        name: String,
        baseUrl: String,
        method: String,
        path: String,
        actionName: String = "",
        description: String = "",
        queryParameters: List<String> = emptyList(),
        bodyParameters: List<String> = emptyList(),
        contentType: String = "application/json",
        authType: String = ApiConnectorAuthType.NONE,
        authHeaderName: String = "X-API-Key",
        vaultEntryId: String? = null,
        allowPrivateEndpoints: Boolean = false,
    ): ApiConnectorDefinition {
        val cleanBase = resolveExplicitBaseUrl(baseUrl, allowPrivateEndpoints)
        val cleanMethod = method.trim().uppercase(Locale.ROOT)
        if (cleanMethod !in ApiHttpMethod.values) {
            throw ApiConnectorException("UNSUPPORTED_METHOD", "不支持的 HTTP 方法：$method")
        }
        val rawPath = path.trim().let { if (it.startsWith("/")) it else "/$it" }
        val placeholders = PATH_PARAMETER.findAll(rawPath).map { it.groupValues[1] }.distinct().toList()
        val cleanQuery = queryParameters.map(String::trim).filter { PARAMETER_NAME.matches(it) }.distinct()
            .filterNot { it in placeholders }
        val cleanBody = bodyParameters.map(String::trim).filter { PARAMETER_NAME.matches(it) }.distinct()
            .filterNot { it in placeholders || it in cleanQuery }
        val properties = JSONObject()
        val required = linkedSetOf<String>()
        placeholders.forEach { param ->
            properties.put(param, JSONObject().put("type", "string"))
            required += param
        }
        cleanQuery.forEach { param -> properties.put(param, JSONObject().put("type", "string")) }
        cleanBody.forEach { param -> properties.put(param, JSONObject().put("type", "string")) }
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("additionalProperties", false)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required.toList()))
        val used = mutableSetOf<String>()
        val resolvedActionName = uniqueActionName(actionName, cleanMethod, rawPath, used)
        val normalizedContentType = if (contentType.equals("application/x-www-form-urlencoded", ignoreCase = true)) {
            "application/x-www-form-urlencoded"
        } else {
            "application/json"
        }
        val action = ApiConnectorAction(
            name = resolvedActionName,
            description = description.trim().ifBlank { "$cleanMethod $rawPath" }.take(1_000),
            method = cleanMethod,
            path = rawPath,
            inputSchemaJson = schema.toString(),
            pathParameters = placeholders,
            queryParameters = cleanQuery,
            bodyParameters = cleanBody,
            requestBodyRequired = cleanBody.isNotEmpty() && cleanMethod != ApiHttpMethod.GET,
            enabled = false,
            destructive = cleanMethod != ApiHttpMethod.GET,
            contentType = normalizedContentType,
        )
        return ApiConnectorDefinition(
            id = connectorId,
            name = name.trim().ifBlank { "自定义 API" }.take(80),
            description = description.trim().take(1_000),
            baseUrl = cleanBase,
            authType = authType,
            authHeaderName = authHeaderName,
            actions = listOf(action),
            sourceUrl = null,
            vaultEntryId = vaultEntryId?.trim()?.takeIf(String::isNotBlank),
            allowPrivateEndpoints = allowPrivateEndpoints,
        )
    }

    private fun parseSpecificationDocument(raw: String): JSONObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw ApiConnectorException("INVALID_OPENAPI", "OpenAPI 文档内容为空")
        }
        if (trimmed.startsWith("{")) {
            return runCatching { JSONObject(trimmed) }.getOrElse {
                throw ApiConnectorException("INVALID_OPENAPI", "OpenAPI 文档不是有效的 JSON object")
            }
        }
        return runCatching { SimpleYamlParser.parseObject(trimmed) }.getOrElse {
            throw ApiConnectorException("INVALID_OPENAPI", "OpenAPI 文档不是有效的 JSON 或 YAML object")
        }
    }

    private fun parseOperation(
        root: JSONObject,
        path: String,
        method: String,
        operation: JSONObject,
        pathParameters: List<ParameterDefinition>,
        nameSeed: String,
    ): ApiConnectorAction? {
        val resolvedPath = path.trim()
        if (!resolvedPath.startsWith('/') || resolvedPath.any(Char::isISOControl) ||
            '?' in resolvedPath || '#' in resolvedPath || ".." in resolvedPath
        ) return null
        val placeholders = PATH_PARAMETER.findAll(resolvedPath)
            .map { it.groupValues[1] }
            .toList()
        if (placeholders.any { !PARAMETER_NAME.matches(it) }) return null
        if (placeholders.distinct().size != placeholders.size) return null
        val operationParameters = parameterDefinitions(operation.optJSONArray("parameters"), root)
        val parameters = (pathParameters + operationParameters)
            .associateBy { it.location + "\u0000" + it.name }
            .values
        val unsupportedParameter = parameters.any { parameter ->
            parameter.location !in setOf("path", "query", "header") ||
                parameter.location == "cookie" ||
                (parameter.location == "header" && !SAFE_REQUEST_HEADER.matches(parameter.name)) ||
                parameter.name.uppercase(Locale.ROOT) in FORBIDDEN_HEADERS
        }
        if (unsupportedParameter) return null
        val pathNames = parameters.filter { it.location == "path" }.map(ParameterDefinition::name)
        if (pathNames.toSet() != placeholders.toSet()) return null

        val properties = JSONObject()
        val required = linkedSetOf<String>()
        parameters.forEach { parameter ->
            properties.put(parameter.name, parameter.schema ?: JSONObject().put("type", "string"))
            if (parameter.required || parameter.location == "path") required += parameter.name
        }
        val bodyParameters = mutableListOf<String>()
        var bodyRequired = false
        var contentType = "application/json"
        operation.optJSONObject("requestBody")?.let { rawBody ->
            val body = resolveReference(rawBody, root) ?: return null
            bodyRequired = body.optBoolean("required", false)
            val content = body.optJSONObject("content") ?: return null
            val mediaPair = selectSupportedMedia(content) ?: return null
            contentType = mediaPair.first
            val rawSchema = mediaPair.second.optJSONObject("schema") ?: return null
            val schema = resolveSchemaRecursive(rawSchema, root, depth = 0, visited = emptySet()) ?: return null
            if (schema.optString("type", "object") == "object" || schema.has("properties")) {
                val bodyProperties = schema.optJSONObject("properties") ?: JSONObject()
                val existingProperties = properties.keys().asSequence().toSet()
                bodyProperties.keys().asSequence().toList().forEach { key ->
                    if (key in existingProperties) return null
                    properties.put(
                        key,
                        bodyProperties.optJSONObject(key)?.let {
                            resolveSchemaRecursive(it, root, depth = 1, visited = emptySet())
                        } ?: JSONObject(),
                    )
                    bodyParameters += key
                }
                schema.optJSONArray("required").strings().forEach(required::add)
            } else {
                properties.put("body", schema)
                bodyParameters += "body"
                if (bodyRequired) required += "body"
            }
        }
        val schema = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("additionalProperties", false)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required.toList()))
        val summary = operation.optString("summary").trim()
        val detail = operation.optString("description").trim()
        val description = summary.ifBlank { detail }
            .lineSequence()
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
            .take(1_000)
        return ApiConnectorAction(
            name = nameSeed,
            description = description.ifBlank { "$method $resolvedPath" },
            method = method,
            path = resolvedPath,
            inputSchemaJson = schema.toString(),
            pathParameters = pathNames.distinct(),
            queryParameters = parameters.filter { it.location == "query" }.map(ParameterDefinition::name).distinct(),
            headerParameters = parameters.filter { it.location == "header" }.map(ParameterDefinition::name).distinct(),
            bodyParameters = bodyParameters.distinct(),
            requestBodyRequired = bodyRequired,
            enabled = false,
            destructive = method !in setOf(ApiHttpMethod.GET),
            contentType = contentType,
        )
    }

    private fun selectSupportedMedia(content: JSONObject): Pair<String, JSONObject>? {
        content.optJSONObject("application/json")?.let { return "application/json" to it }
        content.keys().asSequence().firstOrNull { it.lowercase(Locale.ROOT).startsWith("application/json") }
            ?.let { key -> content.optJSONObject(key)?.let { return "application/json" to it } }
        content.optJSONObject("application/x-www-form-urlencoded")
            ?.let { return "application/x-www-form-urlencoded" to it }
        return null
    }

    private fun parameterDefinitions(
        values: JSONArray?,
        root: JSONObject,
    ): List<ParameterDefinition> {
        if (values == null) return emptyList()
        val result = mutableListOf<ParameterDefinition>()
        for (index in 0 until values.length()) {
            val raw = values.optJSONObject(index) ?: continue
            val value = resolveReference(raw, root) ?: continue
            val name = value.optString("name").trim()
            val location = value.optString("in").lowercase(Locale.ROOT)
            if (!PARAMETER_NAME.matches(name) || location !in setOf("path", "query", "header", "cookie")) {
                continue
            }
            result += ParameterDefinition(
                name = name,
                location = location,
                required = value.optBoolean("required", false) || location == "path",
                schema = value.optJSONObject("schema")?.let { resolveSchemaRecursive(it, root, 0, emptySet()) },
            )
        }
        return result
    }

    private fun resolveBaseUrl(
        root: JSONObject,
        sourceUrl: String,
        allowPrivateEndpoints: Boolean = false,
    ): String {
        val servers = root.optJSONArray("servers")
        val declared = if (servers != null && servers.length() > 0) {
            servers.optJSONObject(0)?.optString("url").orEmpty()
        } else {
            ""
        }
        if ('{' in declared || '}' in declared) {
            throw ApiConnectorException("SERVER_VARIABLES", "OpenAPI 服务地址包含未解析变量")
        }
        val resolved = runCatching {
            when {
                declared.isNotBlank() && (declared.startsWith("https://", true) || declared.startsWith("http://", true)) -> declared
                declared.isBlank() && sourceUrl.isNotBlank() -> {
                    val source = URI(sourceUrl)
                    URI(source.scheme, source.authority, "/", null, null).toASCIIString()
                }
                declared.isNotBlank() && sourceUrl.isNotBlank() -> URI(sourceUrl).resolve(declared).toASCIIString()
                else -> throw IllegalArgumentException("missing server url")
            }
        }.getOrElse {
            throw ApiConnectorException("INVALID_SERVER_URL", "OpenAPI 服务地址无效或缺失 servers[0].url")
        }
        return resolveExplicitBaseUrl(resolved, allowPrivateEndpoints)
    }

    private fun resolveExplicitBaseUrl(rawUrl: String, allowPrivateEndpoints: Boolean): String {
        val uri = runCatching { URI(rawUrl.trim()) }
            .getOrElse { throw ApiConnectorException("INVALID_SERVER_URL", "OpenAPI 服务地址无效") }
        val schemeOk = uri.scheme.equals("https", ignoreCase = true) ||
            (allowPrivateEndpoints && uri.scheme.equals("http", ignoreCase = true))
        val portOk = uri.port in setOf(-1, 443) || (allowPrivateEndpoints && uri.port in 1..65535)
        if (!schemeOk || uri.host.isNullOrBlank() ||
            uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null || !portOk
        ) {
            throw ApiConnectorException(
                "INVALID_SERVER_URL",
                "OpenAPI 服务地址必须是无凭据、查询参数和片段的 HTTPS 地址",
            )
        }
        ApiConnectorSsrfGuard.validateUrl(
            raw = uri.toASCIIString(),
            requireHttps = true,
            allowPrivateEndpoints = allowPrivateEndpoints,
        )
        return uri.toASCIIString().trimEnd('/')
    }

    private fun resolveReference(value: JSONObject, root: JSONObject): JSONObject? {
        val reference = value.optString("\$ref")
        if (reference.isBlank()) return value
        if (!reference.startsWith("#/")) return null
        var current: Any = root
        reference.removePrefix("#/").split('/').forEach { rawSegment ->
            val segment = rawSegment.replace("~1", "/").replace("~0", "~")
            current = (current as? JSONObject)?.opt(segment) ?: return null
        }
        return current as? JSONObject
    }

    private fun resolveSchemaRecursive(
        value: JSONObject?,
        root: JSONObject,
        depth: Int,
        visited: Set<String>,
    ): JSONObject? {
        if (value == null) return null
        if (depth > MAX_REF_DEPTH) return JSONObject().put("type", "object")
        val ref = value.optString("\$ref")
        val baseObj: JSONObject
        val nextVisited: Set<String>
        if (ref.isNotBlank()) {
            if (!ref.startsWith("#/")) return null
            if (ref in visited) return JSONObject().put("type", "object")
            val target = resolveReference(value, root) ?: return null
            baseObj = target
            nextVisited = visited + ref
        } else {
            baseObj = value
            nextVisited = visited
        }
        val copy = runCatching { JSONObject(baseObj.toString()) }.getOrNull() ?: return null
        copy.remove("\$ref")

        // Recursively resolve properties
        copy.optJSONObject("properties")?.let { rawProps ->
            val resolvedProps = JSONObject()
            rawProps.keys().forEach { propKey ->
                val propSchema = rawProps.optJSONObject(propKey)
                val resolved = if (propSchema != null) {
                    resolveSchemaRecursive(propSchema, root, depth + 1, nextVisited) ?: JSONObject()
                } else {
                    JSONObject()
                }
                resolvedProps.put(propKey, resolved)
            }
            copy.put("properties", resolvedProps)
        }

        // Recursively resolve items
        copy.optJSONObject("items")?.let { rawItems ->
            val resolvedItems = resolveSchemaRecursive(rawItems, root, depth + 1, nextVisited)
                ?: JSONObject().put("type", "object")
            copy.put("items", resolvedItems)
        }

        // Recursively resolve additionalProperties when it is a schema object
        copy.optJSONObject("additionalProperties")?.let { rawAdd ->
            val resolvedAdd = resolveSchemaRecursive(rawAdd, root, depth + 1, nextVisited)
            if (resolvedAdd != null) copy.put("additionalProperties", resolvedAdd)
        }

        // Merge allOf into flattened properties + required
        copy.optJSONArray("allOf")?.let { allOf ->
            val mergedProps = copy.optJSONObject("properties") ?: JSONObject()
            val mergedReq = linkedSetOf<String>().apply { addAll(copy.optJSONArray("required").strings()) }
            for (i in 0 until allOf.length()) {
                val branch = allOf.optJSONObject(i) ?: continue
                val resolvedBranch = resolveSchemaRecursive(branch, root, depth + 1, nextVisited) ?: continue
                resolvedBranch.optJSONObject("properties")?.let { branchProps ->
                    branchProps.keys().forEach { key -> mergedProps.put(key, branchProps.opt(key)) }
                }
                mergedReq.addAll(resolvedBranch.optJSONArray("required").strings())
                if (!copy.has("type") && resolvedBranch.has("type")) {
                    copy.put("type", resolvedBranch.optString("type"))
                }
            }
            if (mergedProps.length() > 0) {
                copy.put("type", copy.optString("type").ifBlank { "object" })
                copy.put("properties", mergedProps)
            }
            if (mergedReq.isNotEmpty()) copy.put("required", JSONArray(mergedReq.toList()))
            copy.remove("allOf")
        }

        // Recursively resolve oneOf and anyOf branches
        listOf("oneOf", "anyOf").forEach { keyword ->
            copy.optJSONArray(keyword)?.let { arr ->
                val resolvedArr = JSONArray()
                for (i in 0 until arr.length()) {
                    val branch = arr.optJSONObject(i) ?: continue
                    val resolvedBranch = resolveSchemaRecursive(branch, root, depth + 1, nextVisited)
                    if (resolvedBranch != null) resolvedArr.put(resolvedBranch)
                }
                copy.put(keyword, resolvedArr)
            }
        }
        return copy
    }

    private fun uniqueActionName(
        rawOperationId: String,
        method: String,
        path: String,
        used: MutableSet<String>,
    ): String {
        val seed = rawOperationId.trim().ifBlank { "${method}_$path" }
            .replace(Regex("([a-z0-9])([A-Z])"), "${'$'}1_${'$'}2")
        var candidate = seed.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .replace(Regex("_{2,}"), "_")
            .trim('_', '-')
            .take(56)
            .ifBlank { "operation" }
        if (!candidate.first().isLetter()) candidate = "api_$candidate"
        var suffix = 2
        val base = candidate
        while (!used.add(candidate)) {
            candidate = base.take(56 - suffix.toString().length - 1) + "_$suffix"
            suffix += 1
        }
        return candidate
    }

    private data class ParameterDefinition(
        val name: String,
        val location: String,
        val required: Boolean,
        val schema: JSONObject?,
    )

    private fun JSONArray?.strings(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) optString(index).takeIf(String::isNotBlank)?.let(::add)
        }
    }

    private val HTTP_METHODS = listOf(
        ApiHttpMethod.GET,
        ApiHttpMethod.POST,
        ApiHttpMethod.PUT,
        ApiHttpMethod.PATCH,
        ApiHttpMethod.DELETE,
    )
    private const val MAX_ACTIONS = 128
    private const val MAX_REF_DEPTH = 8
    private val PARAMETER_NAME = Regex("[A-Za-z_][A-Za-z0-9_-]{0,63}")
    private val PATH_PARAMETER = Regex("\\{([A-Za-z_][A-Za-z0-9_-]{0,63})}")
    private val SAFE_REQUEST_HEADER = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}")
    private val FORBIDDEN_HEADERS = setOf(
        "AUTHORIZATION", "HOST", "CONTENT-LENGTH", "TRANSFER-ENCODING",
        "CONNECTION", "COOKIE", "PROXY-AUTHORIZATION",
    )
}

/** Lightweight indentation-based YAML subset parser for OpenAPI 3.x documents. */
private object SimpleYamlParser {
    private data class Line(val indent: Int, val text: String)

    fun parseObject(raw: String): JSONObject {
        val lines = raw.lineSequence()
            .mapNotNull { line ->
                val withoutComment = stripComment(line)
                val trimmed = withoutComment.trim()
                if (trimmed.isEmpty() || trimmed == "---" || trimmed == "...") null
                else Line(withoutComment.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0), trimmed)
            }
            .toList()
        require(lines.isNotEmpty()) { "YAML 为空" }
        val (value, _) = parseMapping(lines, 0, lines.first().indent)
        return value
    }

    private fun parseNode(lines: List<Line>, index: Int, expectedIndent: Int): Pair<Any, Int> {
        if (index >= lines.size) return JSONObject() to index
        val current = lines[index]
        return if (current.text.startsWith("- ") || current.text == "-") {
            parseSequence(lines, index, current.indent)
        } else {
            parseMapping(lines, index, expectedIndent)
        }
    }

    private fun parseMapping(lines: List<Line>, start: Int, baseIndent: Int): Pair<JSONObject, Int> {
        val obj = JSONObject()
        var i = start
        while (i < lines.size) {
            val line = lines[i]
            if (line.indent < baseIndent || line.text.startsWith("- ")) break
            if (line.indent > baseIndent) break
            val colon = findMappingColon(line.text)
            if (colon < 0) {
                i++
                continue
            }
            val key = unquote(line.text.substring(0, colon).trim())
            val rest = line.text.substring(colon + 1).trim()
            if (rest.isNotEmpty()) {
                obj.put(key, parseScalar(rest))
                i++
            } else {
                val next = i + 1
                if (next < lines.size && lines[next].indent > baseIndent) {
                    val (child, nextIdx) = parseNode(lines, next, lines[next].indent)
                    obj.put(key, child)
                    i = nextIdx
                } else {
                    obj.put(key, JSONObject())
                    i++
                }
            }
        }
        return obj to i
    }

    private fun parseSequence(lines: List<Line>, start: Int, baseIndent: Int): Pair<JSONArray, Int> {
        val arr = JSONArray()
        var i = start
        while (i < lines.size) {
            val line = lines[i]
            if (line.indent < baseIndent || (!line.text.startsWith("- ") && line.text != "-")) break
            if (line.indent > baseIndent) break
            val afterDash = line.text.removePrefix("-").trim()
            if (afterDash.isEmpty()) {
                val next = i + 1
                if (next < lines.size && lines[next].indent > baseIndent) {
                    val (child, nextIdx) = parseNode(lines, next, lines[next].indent)
                    arr.put(child)
                    i = nextIdx
                } else {
                    i++
                }
            } else {
                val colon = findMappingColon(afterDash)
                if (colon > 0) {
                    val itemObj = JSONObject()
                    val k = unquote(afterDash.substring(0, colon).trim())
                    val v = afterDash.substring(colon + 1).trim()
                    val itemIndent = line.indent + 2
                    if (v.isNotEmpty()) {
                        itemObj.put(k, parseScalar(v))
                        i++
                    } else if (i + 1 < lines.size && lines[i + 1].indent > itemIndent) {
                        val (child, nextIdx) = parseNode(lines, i + 1, lines[i + 1].indent)
                        itemObj.put(k, child)
                        i = nextIdx
                    } else {
                        itemObj.put(k, JSONObject())
                        i++
                    }
                    if (i < lines.size && lines[i].indent >= itemIndent && !lines[i].text.startsWith("- ")) {
                        val (extra, nextIdx) = parseMapping(lines, i, lines[i].indent)
                        extra.keys().forEach { ek -> itemObj.put(ek, extra.opt(ek)) }
                        i = nextIdx
                    }
                    arr.put(itemObj)
                } else {
                    arr.put(parseScalar(afterDash))
                    i++
                }
            }
        }
        return arr to i
    }

    private fun stripComment(line: String): String {
        var inSingle = false
        var inDouble = false
        for (idx in line.indices) {
            val c = line[idx]
            when {
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle && (idx == 0 || line[idx - 1] != '\\') -> inDouble = !inDouble
                c == '#' && !inSingle && !inDouble && (idx == 0 || line[idx - 1].isWhitespace()) ->
                    return line.substring(0, idx)
            }
        }
        return line
    }

    private fun findMappingColon(text: String): Int {
        var inSingle = false
        var inDouble = false
        for (idx in text.indices) {
            val c = text[idx]
            when {
                c == '\'' && !inDouble -> inSingle = !inSingle
                c == '"' && !inSingle && (idx == 0 || text[idx - 1] != '\\') -> inDouble = !inDouble
                c == ':' && !inSingle && !inDouble && (idx == text.lastIndex || text[idx + 1].isWhitespace()) ->
                    return idx
            }
        }
        return -1
    }

    private fun parseScalar(raw: String): Any {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            runCatching { return JSONObject(trimmed) }
        }
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            runCatching { return JSONArray(trimmed) }
            val inner = trimmed.removePrefix("[").removeSuffix("]").trim()
            val arr = JSONArray()
            if (inner.isNotEmpty()) inner.split(',').forEach { arr.put(parseScalar(it)) }
            return arr
        }
        if ((trimmed.startsWith("\"") && trimmed.endsWith("\"")) ||
            (trimmed.startsWith("'") && trimmed.endsWith("'"))
        ) {
            return unquote(trimmed)
        }
        return when (trimmed.lowercase(Locale.ROOT)) {
            "true" -> true
            "false" -> false
            "null", "~" -> JSONObject.NULL
            else -> trimmed.toLongOrNull() ?: trimmed.toDoubleOrNull() ?: trimmed
        }
    }

    private fun unquote(raw: String): String {
        if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            return raw.substring(1, raw.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        }
        if (raw.length >= 2 && raw.startsWith("'") && raw.endsWith("'")) {
            return raw.substring(1, raw.length - 1).replace("''", "'")
        }
        return raw
    }
}
