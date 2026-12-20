package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

object CliDeviceResponse {
    fun parseJsonOrWrap(raw: String): JSONObject =
        cliResult { JSONObject(raw) }.getOrElse {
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

class NoteCliBridgeHandler(
    private val execute: suspend (toolName: String, args: JSONObject, runId: String?) -> JSONObject,
) : CliBridgeHandler {
    constructor(runner: suspend (String, JSONObject) -> JSONObject) : this({ tool, args, _ -> runner(tool, args) })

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

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        return when (request.action) {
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
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, runId: String?, errorCode: String): CliBridgeResponse = cliResult {
        val payload = execute(toolName, args, runId)
        CliDeviceResponse.toCliResponse(payload, errorCode)
    }.getOrElse {
        CliBridgeResponse.error(errorCode, "Note operation failed")
    }
}

class CalendarCliBridgeHandler(
    private val execute: suspend (toolName: String, args: JSONObject, runId: String?) -> JSONObject,
) : CliBridgeHandler {
    constructor(runner: suspend (String, JSONObject) -> JSONObject) : this({ tool, args, _ -> runner(tool, args) })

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

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        return when (request.action) {
            "list" -> dispatch("list_calendars", JSONObject(), request.runId, "CALENDAR_LIST_FAILED")

            "events", "search" -> {
                val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
                val args = JSONObject()
                    .put("query", query)
                    .put("limit", request.args["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 20)
                request.args["days"]?.toIntOrNull()?.let { args.put("days", it.coerceIn(1, 365)) }
                request.args["start_time"]?.let { args.put("start_time", it) }
                request.args["end_time"]?.let { args.put("end_time", it) }
                dispatch("search_calendar_events", args, request.runId, "CALENDAR_SEARCH_FAILED")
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
    }

    private suspend fun dispatch(toolName: String, args: JSONObject, runId: String?, errorCode: String): CliBridgeResponse = cliResult {
        val payload = execute(toolName, args, runId)
        CliDeviceResponse.toCliResponse(payload, errorCode)
    }.getOrElse {
        CliBridgeResponse.error(errorCode, "Calendar operation failed")
    }
}

class PersonalCliBridgeHandler(
    private val execute: suspend (toolName: String, args: JSONObject, runId: String?) -> JSONObject,
) : CliBridgeHandler {
    constructor(runner: suspend (String, JSONObject) -> JSONObject) : this({ tool, args, _ -> runner(tool, args) })

    override val namespace: String = "personal"

    private val actionToolMap: LinkedHashMap<String, Pair<String, String>> = linkedMapOf(
        "notifications" to ("search_notification_history" to "Search recent notification history (PRIVATE_READ_ONLY)"),
        "usage" to ("app_usage_summary" to "Read foreground app usage summary (PRIVATE_READ_ONLY)"),
        "activity" to ("recent_app_activity" to "Read recent app activity events (PRIVATE_READ_ONLY)"),
        "location" to ("get_current_location" to "Read latest cached device location (PRIVATE_READ_ONLY)"),
        "contacts" to ("search_contacts" to "Search device contacts (PRIVATE_READ_ONLY)"),
        "messages" to ("search_messages" to "Search device messages (PRIVATE_READ_ONLY)"),
        "calls" to ("search_call_history" to "Search device call logs (PRIVATE_READ_ONLY)"),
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
        return cliResult {
            val payload = execute(spec.first, args, request.runId)
            payload.put("data_sensitivity", DataSensitivity.PRIVATE_READ_ONLY.wireValue)
            CliDeviceResponse.toCliResponse(payload, "PERSONAL_QUERY_FAILED")
        }.getOrElse {
            CliBridgeResponse.error("PERSONAL_QUERY_FAILED", "Personal query failed")
        }
    }
}
