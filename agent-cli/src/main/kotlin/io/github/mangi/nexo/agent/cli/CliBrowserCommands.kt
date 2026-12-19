package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import org.json.JSONObject

object CliBrowserCommands {
    fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand("browser", "inspect", "Inspect built-in browser DOM, console, network, and storage", EffectClass.READ),
        CliBridgeCommand("browser", "open", "Open URL or local preview file in built-in browser", EffectClass.GUI_ACTION),
        CliBridgeCommand("browser", "tabs", "List open tabs in built-in browser", EffectClass.READ),
        CliBridgeCommand("browser", "click", "Click an element by ref, CSS selector, or coordinates", EffectClass.GUI_ACTION),
        CliBridgeCommand("browser", "type", "Type text into an element by ref or CSS selector", EffectClass.GUI_ACTION),
        CliBridgeCommand("browser", "scroll", "Scroll page or element in a direction", EffectClass.GUI_ACTION),
        CliBridgeCommand("browser", "screenshot", "Capture a screenshot of the active browser tab", EffectClass.READ),
        CliBridgeCommand("browser", "readable", "Extract clean readable Markdown content from active tab", EffectClass.READ),
        CliBridgeCommand("browser", "text", "Extract visible text from active tab or CSS selector", EffectClass.READ),
        CliBridgeCommand("browser", "console", "Read captured browser console logs", EffectClass.READ),
        CliBridgeCommand("browser", "network", "Read captured browser network requests", EffectClass.READ),
        CliBridgeCommand("browser", "wait", "Wait for a CSS selector to appear or change state", EffectClass.READ),
        CliBridgeCommand("browser", "close", "Close a browser tab by tab_id", EffectClass.GUI_ACTION),
    )

    fun arguments(request: CliBridgeRequest): JSONObject? {
        fun JSONObject.applyTabId(): JSONObject = apply {
            (request.args["tab_id"] ?: request.args["tab"])?.takeIf(String::isNotBlank)?.let { put("tab_id", it) }
        }
        fun argError(code: String, message: String): JSONObject =
            JSONObject().put("_cli_error", code).put("_cli_message", message)

        return when (request.action) {
            "inspect" -> JSONObject()
                .put("action", "inspect")
                .applyTabId()
                .apply {
                    request.args["selector"]?.let { put("selector", it) }
                    if (request.args["errors_only"] == "true") put("errors_only", true)
                }

            "open" -> {
                val target = request.args["url"] ?: request.args["path"] ?: request.positional.firstOrNull().orEmpty()
                if (target.isBlank()) {
                    return argError("MISSING_TARGET", "Usage: nexo browser open <url-or-path>")
                }
                val isLocalPath = target.startsWith("/") || target.startsWith("./")
                JSONObject()
                    .put("action", if (isLocalPath) "preview_file" else "navigate")
                    .put(if (isLocalPath) "path" else "url", target)
                    .applyTabId()
            }

            "tabs" -> JSONObject().put("action", "tab_list")

            "click" -> {
                val ref = request.args["ref"]?.trim()?.takeIf(String::isNotEmpty)
                val selector = request.args["selector"]?.trim()?.takeIf(String::isNotEmpty)
                    ?: request.positional.firstOrNull()?.takeIf { ref == null && !it.matches(Regex("^e\\d+$")) }
                val inferredRef = ref ?: request.positional.firstOrNull()?.takeIf { it.matches(Regex("^e\\d+$")) }
                val x = (request.args["coordinate_x"] ?: request.args["x"])?.toDoubleOrNull()
                val y = (request.args["coordinate_y"] ?: request.args["y"])?.toDoubleOrNull()
                if (inferredRef == null && selector == null && (x == null || y == null)) {
                    return argError("MISSING_TARGET", "Usage: nexo browser click <ref-or-selector> | --x <n> --y <n>")
                }
                JSONObject().put("action", "click").applyTabId().apply {
                    inferredRef?.let { put("ref", it) }
                    selector?.let { put("selector", it) }
                    if (x != null && y != null) {
                        put("coordinate_x", x)
                        put("coordinate_y", y)
                    }
                    if (request.args["trusted"].equals("true", ignoreCase = true)) put("trusted", true)
                }
            }

            "type" -> {
                val ref = request.args["ref"]?.trim()?.takeIf(String::isNotEmpty)
                val selector = request.args["selector"]?.trim()?.takeIf(String::isNotEmpty)
                val targetPos = if (ref == null && selector == null) request.positional.getOrNull(0) else null
                val text = request.args["text"]
                    ?: if (targetPos != null) request.positional.drop(1).joinToString(" ") else request.positional.joinToString(" ")
                if ((ref == null && selector == null && targetPos.isNullOrBlank()) || text.isEmpty()) {
                    return argError("MISSING_ARGUMENT", "Usage: nexo browser type <ref-or-selector> <text> | --selector <s> --text <t>")
                }
                val inferredRef = ref ?: targetPos?.takeIf { it.matches(Regex("^e\\d+$")) }
                val inferredSelector = selector ?: targetPos?.takeUnless { it.matches(Regex("^e\\d+$")) }
                JSONObject().put("action", "type").put("text", text).applyTabId().apply {
                    inferredRef?.let { put("ref", it) }
                    inferredSelector?.let { put("selector", it) }
                    request.args["clear"]?.toBooleanStrictOrNull()?.let { put("clear", it) }
                    if (request.args["submit"].equals("true", ignoreCase = true)) put("submit", true)
                }
            }

            "scroll" -> {
                val direction = (request.args["direction"] ?: request.positional.firstOrNull() ?: "down").trim().lowercase()
                val amount = (request.args["amount"] ?: request.args["pixels"] ?: request.positional.getOrNull(1))?.toIntOrNull()
                JSONObject().put("action", "scroll").put("direction", direction).applyTabId().apply {
                    amount?.let { put("amount", it) }
                    request.args["ref"]?.takeIf(String::isNotBlank)?.let { put("ref", it) }
                    request.args["selector"]?.takeIf(String::isNotBlank)?.let { put("selector", it) }
                }
            }

            "screenshot" -> JSONObject().put("action", "screenshot").applyTabId().apply {
                if (request.args["annotate"].equals("true", ignoreCase = true)) put("annotate", true)
                if (request.args["full_page"].equals("true", ignoreCase = true) ||
                    request.args["full-page"].equals("true", ignoreCase = true)
                ) {
                    put("full_page", true)
                }
            }

            "readable" -> JSONObject().put("action", "get_readable").applyTabId().apply {
                (request.args["max_chars"] ?: request.args["max-chars"])?.toIntOrNull()?.let { put("max_chars", it) }
            }

            "text" -> JSONObject().put("action", "get_text").applyTabId().apply {
                (request.args["selector"] ?: request.positional.firstOrNull())?.takeIf(String::isNotBlank)?.let { put("selector", it) }
                (request.args["max_chars"] ?: request.args["max-chars"])?.toIntOrNull()?.let { put("max_chars", it) }
            }

            "console" -> JSONObject().put("action", "get_console").applyTabId().apply {
                if (request.args["errors_only"].equals("true", ignoreCase = true) ||
                    request.args["errors-only"].equals("true", ignoreCase = true)
                ) {
                    put("errors_only", true)
                }
                request.args["limit"]?.toIntOrNull()?.let { put("limit", it) }
            }

            "network" -> JSONObject().put("action", "get_network").applyTabId().apply {
                request.args["limit"]?.toIntOrNull()?.let { put("limit", it) }
                (request.args["url_pattern"] ?: request.args["url-pattern"])?.takeIf(String::isNotBlank)?.let { put("url_pattern", it) }
                if (request.args["include_bodies"].equals("true", ignoreCase = true) ||
                    request.args["include-bodies"].equals("true", ignoreCase = true)
                ) {
                    put("include_bodies", true)
                }
            }

            "wait" -> {
                val selector = (request.args["selector"] ?: request.positional.firstOrNull()).orEmpty().trim()
                if (selector.isBlank()) {
                    return argError("MISSING_SELECTOR", "Usage: nexo browser wait <css-selector> [--timeout-ms 10000]")
                }
                JSONObject().put("action", "wait_for_selector").put("selector", selector).applyTabId().apply {
                    val timeoutMs = (request.args["timeout_ms"] ?: request.args["timeout-ms"])?.toIntOrNull()
                        ?: request.args["timeout"]?.toIntOrNull()?.times(1000)
                    timeoutMs?.let { put("timeout_ms", it) }
                    request.args["state"]?.takeIf(String::isNotBlank)?.let { put("state", it) }
                }
            }

            "close" -> {
                val tabId = (request.args["tab_id"] ?: request.args["tab"] ?: request.positional.firstOrNull()).orEmpty().trim()
                JSONObject().put("action", "tab_close").apply {
                    if (tabId.isNotEmpty()) put("tab_id", tabId)
                }
            }

            else -> null
        }
    }
}
