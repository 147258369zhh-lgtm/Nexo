package io.github.mangi.nexo.agent.cli

import android.content.Context
import io.github.mangi.nexo.agent.connector.CloudDriveCapabilityBusAdapter
import io.github.mangi.nexo.agent.connector.MailCapabilityBusAdapter
import io.github.mangi.nexo.agent.control.NexoAppControlTool
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.memory.kb.KnowledgeBaseTools
import io.github.mangi.nexo.agent.model.AgentHttpClient
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.tool.AgentStructuredDeviceTools
import io.github.mangi.nexo.agent.web.AgentWebTools
import io.github.mangi.nexo.agent.web.WebHttpTransport
import io.github.mangi.nexo.agent.workflow.GoalPlanNotepadStore
import io.github.mangi.nexo.agent.workflow.WorkflowToolExecutor
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.WebToolsSettingsRepository
import io.github.mangi.nexo.fork.tasks.AgentAutomationTools
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Registers expanded Nexo CLI namespaces covering web, notes, calendar, knowledge base,
 * app control, workflow state, automation, personal context (RL4 tracked), mail, and cloud drive.
 * All commands pass through [NexoCliBridgeServer]'s unified PolicyEngine before invocation.
 */
internal object NexoCliExpandedHandlers {
    fun registerAll(
        context: Context,
        registry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
    ) {
        val app = context.applicationContext
        if (registry.resolve("web") == null) registry.register(WebCliBridgeHandler(context = app))
        if (registry.resolve("note") == null) registry.register(NoteCliBridgeHandler(context = app))
        if (registry.resolve("calendar") == null) registry.register(CalendarCliBridgeHandler(context = app))
        if (registry.resolve("knowledge") == null) registry.register(KnowledgeCliBridgeHandler(context = app))
        if (registry.resolve("control") == null) registry.register(ControlCliBridgeHandler(context = app))
        if (registry.resolve("workflow") == null) registry.register(WorkflowCliBridgeHandler(context = app))
        if (registry.resolve("automation") == null) registry.register(AutomationCliBridgeHandler(context = app))
        if (registry.resolve("personal") == null) registry.register(PersonalCliBridgeHandler(context = app))
        if (registry.resolve("mail") == null) registry.register(MailCliBridgeHandler(context = app))
        if (registry.resolve("drive") == null) registry.register(DriveCliBridgeHandler(context = app))
    }
}

/** Shared helper that executes a structured device/phone/personal tool on the host IO pool. */
internal object CliStructuredDeviceHost {
    suspend fun execute(
        context: Context,
        toolName: String,
        args: JSONObject,
        runId: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val tools = AgentStructuredDeviceTools(
            context = app,
            logger = AndroidAgentLogger,
            root = BoundedRootCommandExecutor(AndroidAgentLogger),
            runIdProvider = { runId?.trim()?.takeIf(String::isNotEmpty) ?: "cli" },
        )
        val result = tools.execute(toolName, args)
            ?: return@withContext JSONObject()
                .put("ok", false)
                .put("code", "UNSUPPORTED_TOOL")
                .put("message", "Device tool unavailable: $toolName")
        parseJsonOrWrap(result.content)
    }

    fun parseJsonOrWrap(raw: String): JSONObject =
        runCatching { JSONObject(raw) }.getOrElse {
            JSONObject().put("ok", true).put("content", raw)
        }

    fun toCliResponse(payload: JSONObject, fallbackCode: String): CliBridgeResponse {
        val ok = payload.optBoolean("ok", true)
        return if (ok) {
            CliBridgeResponse.ok(payload.toString())
        } else {
            CliBridgeResponse.error(
                errorCode = payload.optString("code").ifBlank { fallbackCode },
                message = payload.optString("message").ifBlank { "Operation failed" },
                payloadJson = payload.toString(),
            )
        }
    }
}

internal class WebCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "web"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("web", "search", "Search the public web via Nexo's configured search backend", EffectClass.READ),
        CliBridgeCommand("web", "fetch", "Fetch and extract readable content from a public URL", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "search" -> {
            val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
            if (query.isBlank()) {
                return CliBridgeResponse.error("MISSING_QUERY", "Usage: nexo web search <query> [--limit N]")
            }
            val limit = (request.args["limit"] ?: request.args["max_results"])?.toIntOrNull()?.coerceIn(1, 20) ?: 5
            val args = JSONObject().put("query", query).put("max_results", limit)
            dispatch("web_search", args, "WEB_SEARCH_FAILED")
        }

        "fetch" -> {
            val url = (request.args["url"] ?: request.positional.firstOrNull().orEmpty()).trim()
            if (url.isBlank()) {
                return CliBridgeResponse.error("MISSING_URL", "Usage: nexo web fetch <url> [--max-chars N]")
            }
            val args = JSONObject().put("url", url)
            (request.args["max_chars"] ?: request.args["max-chars"])?.toIntOrNull()?.let {
                args.put("max_chars", it.coerceIn(500, 50_000))
            }
            dispatch("fetch_url", args, "WEB_FETCH_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported web action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse = runCatching {
        val payload = runner?.invoke(toolName, args) ?: executeHost(toolName, args)
        CliStructuredDeviceHost.toCliResponse(payload, errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Web request failed")
    }

    private suspend fun executeHost(toolName: String, args: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val ctx = requireNotNull(context) { "Web context unavailable" }
        val webTools = AgentWebTools(
            transport = WebHttpTransport(AgentHttpClient.client),
            localNetworkAccess = { LocalNetworkPermission.accessState(ctx).name.lowercase(Locale.ROOT) },
            runtimeConfig = { WebToolsSettingsRepository.resolveRuntimeConfig(ctx) },
        )
        webTools.use {
            CliStructuredDeviceHost.parseJsonOrWrap(it.execute(toolName, args))
        }
    }
}

internal class NoteCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "note"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand(
            namespace = "note",
            action = "search",
            summary = "Search device notes (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
        CliBridgeCommand(
            namespace = "note",
            action = "read",
            summary = "Read a specific device note by ID (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
        CliBridgeCommand(
            namespace = "note",
            action = "create",
            summary = "Create a new note on the device",
            effectClass = EffectClass.REVERSIBLE_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "search", "list" -> {
            val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
            val limit = request.args["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 20
            val args = JSONObject().put("query", query).put("limit", limit)
            dispatch("search_notes", args, request.runId, "NOTE_SEARCH_FAILED")
        }

        "read" -> {
            val noteId = (request.args["note_id"] ?: request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
            if (noteId.isBlank()) {
                return CliBridgeResponse.error("MISSING_NOTE_ID", "Usage: nexo note read <note_id>")
            }
            val args = JSONObject().put("note_id", noteId).put("id", noteId)
            dispatch("read_note", args, request.runId, "NOTE_READ_FAILED")
        }

        "create" -> {
            val title = (request.args["title"] ?: request.positional.getOrNull(0).orEmpty()).trim()
            val content = (
                request.args["content"]
                    ?: request.args["body"]
                    ?: request.positional.drop(1).joinToString(" ").ifBlank { request.args["stdin"].orEmpty() }
                ).trim()
            if (title.isBlank() && content.isBlank()) {
                return CliBridgeResponse.error("MISSING_NOTE_CONTENT", "Usage: nexo note create --title <title> --content <text>")
            }
            val args = JSONObject()
                .put("title", title.ifBlank { content.lineSequence().firstOrNull()?.take(48).orEmpty() })
                .put("content", content.ifBlank { title })
            dispatch("create_note", args, request.runId, "NOTE_CREATE_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported note action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, runId: String?, errorCode: String): CliBridgeResponse = runCatching {
        val payload = runner?.invoke(toolName, args)
            ?: CliStructuredDeviceHost.execute(requireNotNull(context) { "Note context unavailable" }, toolName, args, runId)
        CliStructuredDeviceHost.toCliResponse(payload, errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Note operation failed")
    }
}

internal class CalendarCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "calendar"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand(
            namespace = "calendar",
            action = "list",
            summary = "List device calendars (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
        CliBridgeCommand(
            namespace = "calendar",
            action = "events",
            summary = "Search device calendar events (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
        CliBridgeCommand(
            namespace = "calendar",
            action = "read",
            summary = "Read details of a single calendar event (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
        CliBridgeCommand(
            namespace = "calendar",
            action = "create",
            summary = "Create a new calendar event on the device",
            effectClass = EffectClass.REVERSIBLE_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "list" -> dispatch("list_calendars", JSONObject(), request.runId, "CALENDAR_LIST_FAILED")

        "events", "search" -> {
            val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
            val args = JSONObject()
                .put("query", query)
                .put("limit", request.args["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 20)
            request.args["days"]?.toIntOrNull()?.let { args.put("days", it.coerceIn(1, 365)) }
            request.args["start_time"]?.let { args.put("start_time", it) }
            request.args["end_time"]?.let { args.put("end_time", it) }
            dispatch("search_calendar", args, request.runId, "CALENDAR_SEARCH_FAILED")
        }

        "read" -> {
            val eventId = (request.args["event_id"] ?: request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
            if (eventId.isBlank()) {
                return CliBridgeResponse.error("MISSING_EVENT_ID", "Usage: nexo calendar read <event_id>")
            }
            val args = JSONObject().put("event_id", eventId).put("id", eventId)
            dispatch("read_calendar_event", args, request.runId, "CALENDAR_READ_FAILED")
        }

        "create" -> {
            val title = (request.args["title"] ?: request.positional.firstOrNull().orEmpty()).trim()
            val start = (request.args["start"] ?: request.args["start_time"]).orEmpty().trim()
            val end = (request.args["end"] ?: request.args["end_time"]).orEmpty().trim()
            if (title.isBlank() || start.isBlank()) {
                return CliBridgeResponse.error(
                    "MISSING_ARGUMENT",
                    "Usage: nexo calendar create --title <title> --start <time> [--end <time>] [--location <loc>] [--description <desc>]",
                )
            }
            val args = JSONObject()
                .put("title", title)
                .put("start_time", start)
            if (end.isNotBlank()) args.put("end_time", end)
            request.args["location"]?.takeIf(String::isNotBlank)?.let { args.put("location", it) }
            request.args["description"]?.takeIf(String::isNotBlank)?.let { args.put("description", it) }
            request.args["calendar_id"]?.takeIf(String::isNotBlank)?.let { args.put("calendar_id", it) }
            dispatch("create_calendar_event", args, request.runId, "CALENDAR_CREATE_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported calendar action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, runId: String?, errorCode: String): CliBridgeResponse = runCatching {
        val payload = runner?.invoke(toolName, args)
            ?: CliStructuredDeviceHost.execute(requireNotNull(context) { "Calendar context unavailable" }, toolName, args, runId)
        CliStructuredDeviceHost.toCliResponse(payload, errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Calendar operation failed")
    }
}

internal class KnowledgeCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "knowledge"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("knowledge", "search", "Search Nexo's local knowledge base documents", EffectClass.READ),
        CliBridgeCommand("knowledge", "read", "Read chunks of a knowledge base document by ID", EffectClass.READ),
        CliBridgeCommand("knowledge", "tables", "List structured micro-tables in Nexo's knowledge base", EffectClass.READ),
        CliBridgeCommand("knowledge", "query", "Query rows in a Nexo knowledge base micro-table", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "search" -> {
            val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
            if (query.isBlank()) {
                return CliBridgeResponse.error("MISSING_QUERY", "Usage: nexo knowledge search <query> [--limit N]")
            }
            val args = JSONObject()
                .put("query", query)
                .put("limit", request.args["limit"]?.toIntOrNull()?.coerceIn(1, 15) ?: 6)
            dispatch("knowledge_search", args, "KNOWLEDGE_SEARCH_FAILED")
        }

        "read" -> {
            val docId = (request.args["document_id"] ?: request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
            if (docId.isBlank()) {
                return CliBridgeResponse.error("MISSING_DOCUMENT_ID", "Usage: nexo knowledge read <document_id> [--start-chunk N] [--chunk-count N]")
            }
            val startChunk = (request.args["start_chunk"] ?: request.args["start-chunk"])?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val chunkCount = (request.args["chunk_count"] ?: request.args["chunk-count"])?.toIntOrNull()?.coerceIn(1, 10) ?: 4
            val args = JSONObject()
                .put("document_id", docId)
                .put("start_chunk", startChunk)
                .put("chunk_count", chunkCount)
            dispatch("knowledge_read_section", args, "KNOWLEDGE_READ_FAILED")
        }

        "tables", "list" -> dispatch("knowledge_table_query", JSONObject(), "KNOWLEDGE_TABLE_FAILED")

        "query" -> {
            val table = (request.args["table"] ?: request.positional.getOrNull(0).orEmpty()).trim()
            val query = (request.args["query"] ?: request.positional.drop(1).joinToString(" ")).trim()
            val args = JSONObject()
                .put("table", table)
                .put("query", query)
                .put("limit", request.args["limit"]?.toIntOrNull()?.coerceIn(1, 80) ?: 25)
            dispatch("knowledge_table_query", args, "KNOWLEDGE_QUERY_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported knowledge action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse = runCatching {
        val payload = runner?.invoke(toolName, args) ?: withContext(Dispatchers.IO) {
            val ctx = requireNotNull(context) { "Knowledge context unavailable" }
            CliStructuredDeviceHost.parseJsonOrWrap(KnowledgeBaseTools.execute(ctx, toolName, args))
        }
        CliStructuredDeviceHost.toCliResponse(payload, errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Knowledge base operation failed")
    }
}

internal class ControlCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "control"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("control", "list", "List Nexo app control capabilities", EffectClass.READ),
        CliBridgeCommand("control", "search", "Search Nexo app control capabilities by keyword", EffectClass.READ),
        CliBridgeCommand("control", "get", "Read current state of a Nexo app control capability", EffectClass.READ),
        CliBridgeCommand("control", "audit", "Inspect recent Nexo app control audit entries", EffectClass.READ),
        CliBridgeCommand(
            namespace = "control",
            action = "execute",
            summary = "Execute a Nexo app control capability (governed by PolicyEngine and NexoAppControlRegistry)",
            effectClass = EffectClass.REVERSIBLE_WRITE,
            policyRisk = PolicyRisk.STANDARD_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "list" -> {
            val args = JSONObject().put("action", "list")
            request.args["category"]?.takeIf(String::isNotBlank)?.let { args.put("category", it) }
            dispatch(args, "CONTROL_LIST_FAILED")
        }

        "search" -> {
            val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
            if (query.isBlank()) {
                return CliBridgeResponse.error("MISSING_QUERY", "Usage: nexo control search <query>")
            }
            dispatch(JSONObject().put("action", "search").put("query", query), "CONTROL_SEARCH_FAILED")
        }

        "get" -> {
            val id = (request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
            if (id.isBlank()) {
                return CliBridgeResponse.error("MISSING_ID", "Usage: nexo control get <capability_id>")
            }
            dispatch(JSONObject().put("action", "get").put("id", id), "CONTROL_GET_FAILED")
        }

        "audit" -> {
            val limit = request.args["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
            dispatch(JSONObject().put("action", "audit").put("limit", limit), "CONTROL_AUDIT_FAILED")
        }

        "execute" -> {
            val id = (request.args["id"] ?: request.positional.getOrNull(0).orEmpty()).trim()
            if (id.isBlank()) {
                return CliBridgeResponse.error("MISSING_ID", "Usage: nexo control execute <capability_id> [--params '{\"k\":\"v\"}']")
            }
            val rawParams = request.args["params"] ?: request.args["parameters"] ?: request.positional.getOrNull(1) ?: "{}"
            val params = runCatching { JSONObject(rawParams) }.getOrElse {
                return CliBridgeResponse.error("INVALID_PARAMS_JSON", "--params must be a valid JSON object")
            }
            dispatch(
                JSONObject()
                    .put("action", "execute")
                    .put("id", id)
                    .put("parameters", params),
                "CONTROL_EXECUTE_FAILED",
            )
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported control action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(args: JSONObject, errorCode: String): CliBridgeResponse = runCatching {
        val payload = runner?.invoke(args) ?: withContext(Dispatchers.IO) {
            val ctx = requireNotNull(context) { "Control context unavailable" }
            CliStructuredDeviceHost.parseJsonOrWrap(NexoAppControlTool.execute(ctx, args))
        }
        CliStructuredDeviceHost.toCliResponse(payload, errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Control operation failed")
    }
}

internal class WorkflowCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (scope: String, tool: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "workflow"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("workflow", "status", "Inspect active plan, goal, and notepad status for the current session scope", EffectClass.READ),
        CliBridgeCommand("workflow", "plan", "Read the current session plan steps and progress", EffectClass.READ),
        CliBridgeCommand("workflow", "goal", "Read the current session goal state, criteria, and budget", EffectClass.READ),
        CliBridgeCommand("workflow", "notepad", "Read the current session scratchpad notepad", EffectClass.READ),
        CliBridgeCommand("workflow", "note-append", "Append a note entry to the current session workflow notepad", EffectClass.REVERSIBLE_WRITE),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        val scope = (request.args["scope"] ?: request.sessionKey ?: request.runId ?: "default").trim().ifBlank { "default" }
        return when (request.action) {
            "status" -> runCatching {
                val plan = invokeWorkflow(scope, "plan_manage", JSONObject().put("action", "status"))
                val goal = invokeWorkflow(scope, "goal_manage", JSONObject().put("action", "status"))
                val notepad = invokeWorkflow(scope, "notepad_manage", JSONObject().put("action", "read"))
                CliBridgeResponse.ok(
                    JSONObject()
                        .put("ok", true)
                        .put("scope", scope)
                        .put("plan", plan)
                        .put("goal", goal)
                        .put("notepad", notepad)
                        .toString(),
                )
            }.getOrElse { err ->
                CliBridgeResponse.error("WORKFLOW_STATUS_FAILED", err.message ?: "Workflow status unavailable")
            }

            "plan" -> runWorkflow(scope, "plan_manage", JSONObject().put("action", "status"), "WORKFLOW_PLAN_FAILED")
            "goal" -> runWorkflow(scope, "goal_manage", JSONObject().put("action", "status"), "WORKFLOW_GOAL_FAILED")
            "notepad", "notes" -> runWorkflow(scope, "notepad_manage", JSONObject().put("action", "read"), "WORKFLOW_NOTEPAD_FAILED")

            "note-append" -> {
                val content = (
                    request.args["content"]
                        ?: request.args["text"]
                        ?: request.positional.joinToString(" ").ifBlank { request.args["stdin"].orEmpty() }
                    ).trim()
                if (content.isBlank()) {
                    return CliBridgeResponse.error("MISSING_CONTENT", "Usage: nexo workflow note-append <text> [--scope <id>]")
                }
                val expectedRevision = request.args["expected_revision"]?.toIntOrNull()
                    ?: context?.let { runCatching { GoalPlanNotepadStore.get(it).snapshot(scope).notepadRevision?.revision ?: 0 }.getOrDefault(0) }
                    ?: 0
                val args = JSONObject()
                    .put("action", "append")
                    .put("content", content)
                    .put("expected_revision", expectedRevision)
                runWorkflow(scope, "notepad_manage", args, "WORKFLOW_NOTEPAD_WRITE_FAILED")
            }

            else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported workflow action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        }
    }

    private suspend fun invokeWorkflow(scope: String, tool: String, args: JSONObject): JSONObject =
        runner?.invoke(scope, tool, args) ?: withContext(Dispatchers.IO) {
            WorkflowToolExecutor.execute(requireNotNull(context) { "Workflow context unavailable" }, scope, tool, args)
        }

    private suspend fun runWorkflow(scope: String, tool: String, args: JSONObject, errorCode: String): CliBridgeResponse = runCatching {
        CliStructuredDeviceHost.toCliResponse(invokeWorkflow(scope, tool, args), errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Workflow operation failed")
    }
}

internal class AutomationCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "automation"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("automation", "list", "List configured Nexo automations, schedules, and event triggers", EffectClass.READ),
        CliBridgeCommand("automation", "dry-run", "Dry-run an automation definition without executing side effects", EffectClass.READ),
        CliBridgeCommand("automation", "trace", "Inspect execution trace for an automation task or run ID", EffectClass.READ),
        CliBridgeCommand("automation", "enable", "Enable (resume) a configured automation task", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand("automation", "disable", "Disable (pause) a configured automation task", EffectClass.REVERSIBLE_WRITE),
        CliBridgeCommand(
            namespace = "automation",
            action = "run",
            summary = "Manually trigger an enabled automation task immediately",
            effectClass = EffectClass.EXTERNAL_SIDE_EFFECT,
            policyRisk = PolicyRisk.HIGH_RISK_IRREVERSIBLE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "list" -> {
            val args = JSONObject().put("action", "list")
            (request.args["id"] ?: request.positional.firstOrNull())?.trim()?.takeIf(String::isNotEmpty)?.let { args.put("id", it) }
            dispatch(args, "AUTOMATION_LIST_FAILED")
        }

        "dry-run" -> {
            val id = (request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
            if (id.isBlank()) {
                return CliBridgeResponse.error("MISSING_ID", "Usage: nexo automation dry-run <task_id> [--payload '{}']")
            }
            val payload = request.args["payload"]?.let { raw ->
                runCatching { JSONObject(raw) }.getOrElse {
                    return CliBridgeResponse.error("INVALID_PAYLOAD_JSON", "--payload must be a valid JSON object")
                }
            }
            val args = JSONObject().put("action", "dry_run").put("id", id)
            payload?.let { args.put("triggerPayload", it) }
            dispatch(args, "AUTOMATION_DRY_RUN_FAILED")
        }

        "trace" -> {
            val idOrRun = (request.args["run_id"] ?: request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
            if (idOrRun.isBlank()) {
                return CliBridgeResponse.error("MISSING_ID", "Usage: nexo automation trace <task_id_or_run_id>")
            }
            val args = JSONObject().put("action", "trace")
            if (request.args.containsKey("run_id")) args.put("runId", idOrRun) else args.put("id", idOrRun)
            dispatch(args, "AUTOMATION_TRACE_FAILED")
        }

        "enable", "disable", "run" -> {
            val id = (request.args["id"] ?: request.positional.firstOrNull().orEmpty()).trim()
            if (id.isBlank()) {
                return CliBridgeResponse.error("MISSING_ID", "Usage: nexo automation ${request.action} <task_id>")
            }
            val mappedAction = when (request.action) {
                "enable" -> "resume"
                "disable" -> "pause"
                else -> "run"
            }
            val args = JSONObject()
                .put("action", mappedAction)
                .put("id", id)
                .put("confirmed", true)
            dispatch(args, "AUTOMATION_ACTION_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported automation action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(args: JSONObject, errorCode: String): CliBridgeResponse = runCatching {
        val payload = runner?.invoke(args) ?: withContext(Dispatchers.IO) {
            val ctx = requireNotNull(context) { "Automation context unavailable" }
            CliStructuredDeviceHost.parseJsonOrWrap(AgentAutomationTools.execute(ctx, args, writesAllowed = true))
        }
        CliStructuredDeviceHost.toCliResponse(payload, errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Automation operation failed")
    }
}

internal class PersonalCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "personal"

    private val actionToolMap: LinkedHashMap<String, Pair<String, String>> = linkedMapOf(
        "notifications" to ("search_notification_history" to "Search recent notification history (PRIVATE_READ_ONLY)"),
        "usage" to ("app_usage_summary" to "Read foreground app usage summary (PRIVATE_READ_ONLY)"),
        "activity" to ("recent_app_activity" to "Read recent app activity events (PRIVATE_READ_ONLY)"),
        "location" to ("get_current_location" to "Read latest cached device location (PRIVATE_READ_ONLY)"),
        "contacts" to ("search_contacts" to "Search device contacts (PRIVATE_READ_ONLY)"),
        "messages" to ("search_messages" to "Search device messages (PRIVATE_READ_ONLY)"),
        "calls" to ("search_calls" to "Search device call logs (PRIVATE_READ_ONLY)"),
        "files" to ("search_files" to "Search indexed personal files (PRIVATE_READ_ONLY)"),
        "downloads" to ("search_downloads" to "Search device downloads (PRIVATE_READ_ONLY)"),
        "bills" to ("search_bills" to "Search personal bills and invoices (PRIVATE_READ_ONLY)"),
        "todos" to ("search_todos" to "Search personal todos (PRIVATE_READ_ONLY)"),
        "orders" to ("search_personal_orders" to "Search personal orders across memory and notifications (PRIVATE_READ_ONLY)"),
        "memories" to ("search_system_memories" to "Search system memories on supported devices (PRIVATE_READ_ONLY)"),
        "places" to ("search_saved_places" to "Search saved places on supported devices (PRIVATE_READ_ONLY)"),
    )

    override fun commands(): List<CliBridgeCommand> = actionToolMap.map { (action, spec) ->
        CliBridgeCommand(
            namespace = "personal",
            action = action,
            summary = spec.second,
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        )
    }

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        val spec = actionToolMap[request.action]
            ?: return CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported personal action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
        val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
        val limit = request.args["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 20
        val maxAgeHours = (request.args["hours"] ?: request.args["max_age_hours"])?.toIntOrNull()?.coerceIn(1, 168) ?: 24
        val args = JSONObject()
            .put("query", query)
            .put("limit", limit)
            .put("max_age_hours", maxAgeHours)
        (request.args["package"] ?: request.args["package_name"])?.takeIf(String::isNotBlank)?.let {
            args.put("package_name", it)
        }
        return runCatching {
            val payload = runner?.invoke(spec.first, args)
                ?: CliStructuredDeviceHost.execute(requireNotNull(context) { "Personal context unavailable" }, spec.first, args, request.runId)
            payload.put("data_sensitivity", DataSensitivity.PRIVATE_READ_ONLY.wireValue)
            CliStructuredDeviceHost.toCliResponse(payload, "PERSONAL_QUERY_FAILED")
        }.getOrElse { err ->
            CliBridgeResponse.error("PERSONAL_QUERY_FAILED", err.message ?: "Personal query failed")
        }
    }
}

internal class MailCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "mail"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("mail", "accounts", "List configured Nexo mail accounts", EffectClass.READ),
        CliBridgeCommand(
            namespace = "mail",
            action = "inbox",
            summary = "Inspect inbox status for a configured Nexo mail account (PRIVATE_READ_ONLY; RL4 tracked)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
            dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "accounts", "list" -> dispatch(MailCapabilityBusAdapter.TOOL_LIST_ACCOUNTS, JSONObject(), "MAIL_ACCOUNTS_FAILED")

        "inbox" -> {
            val accountId = (request.args["account_id"] ?: request.args["account"] ?: request.positional.firstOrNull().orEmpty()).trim()
            val args = JSONObject()
            if (accountId.isNotBlank()) args.put("account_id", accountId)
            dispatch(MailCapabilityBusAdapter.TOOL_CHECK_INBOX, args, "MAIL_INBOX_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported mail action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse = runCatching {
        val payload = runner?.invoke(toolName, args) ?: withContext(Dispatchers.IO) {
            val ctx = requireNotNull(context) { "Mail context unavailable" }
            val binding = MailCapabilityBusAdapter.binding(ctx)
            try {
                val res = binding.executor.execute(
                    AgentToolProtocol.ToolCall("cli-mail-${UUID.randomUUID().toString().take(10)}", toolName, args.toString()),
                )
                CliStructuredDeviceHost.parseJsonOrWrap(res.content)
            } finally {
                binding.executor.close()
            }
        }
        CliStructuredDeviceHost.toCliResponse(payload, errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Mail operation failed")
    }
}

internal class DriveCliBridgeHandler(
    private val context: Context? = null,
    private val runner: (suspend (toolName: String, args: JSONObject) -> JSONObject)? = null,
) : CliBridgeHandler {
    override val namespace: String = "drive"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("drive", "status", "Inspect configured 115 / 123 cloud drive connection status", EffectClass.READ),
        CliBridgeCommand("drive", "list", "List files and folders in a configured 115 / 123 cloud drive", EffectClass.READ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "status" -> {
            val provider = (request.args["provider"] ?: request.positional.firstOrNull().orEmpty()).trim()
            val args = JSONObject()
            if (provider.isNotBlank()) args.put("provider", provider)
            dispatch(CloudDriveCapabilityBusAdapter.TOOL_STATUS, args, "DRIVE_STATUS_FAILED")
        }

        "list" -> {
            val provider = (request.args["provider"] ?: request.positional.getOrNull(0).orEmpty()).trim()
            val folderId = (request.args["folder_id"] ?: request.args["folder-id"] ?: request.positional.getOrNull(1).orEmpty()).trim()
            val args = JSONObject()
            if (provider.isNotBlank()) args.put("provider", provider)
            if (folderId.isNotBlank()) args.put("folder_id", folderId)
            request.args["limit"]?.toIntOrNull()?.let { args.put("limit", it.coerceIn(1, 200)) }
            dispatch(CloudDriveCapabilityBusAdapter.TOOL_LIST_FOLDER, args, "DRIVE_LIST_FAILED")
        }

        else -> CliBridgeResponse.error("UNKNOWN_ACTION", "Unsupported drive action: ${request.action}", CliBridgeResponse.EXIT_NOT_FOUND)
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, errorCode: String): CliBridgeResponse = runCatching {
        val payload = runner?.invoke(toolName, args) ?: withContext(Dispatchers.IO) {
            val ctx = requireNotNull(context) { "Cloud drive context unavailable" }
            val binding = CloudDriveCapabilityBusAdapter.binding(ctx)
            try {
                val res = binding.executor.execute(
                    AgentToolProtocol.ToolCall("cli-drive-${UUID.randomUUID().toString().take(10)}", toolName, args.toString()),
                )
                CliStructuredDeviceHost.parseJsonOrWrap(res.content)
            } finally {
                binding.executor.close()
            }
        }
        CliStructuredDeviceHost.toCliResponse(payload, errorCode)
    }.getOrElse { err ->
        CliBridgeResponse.error(errorCode, err.message ?: "Cloud drive operation failed")
    }
}
