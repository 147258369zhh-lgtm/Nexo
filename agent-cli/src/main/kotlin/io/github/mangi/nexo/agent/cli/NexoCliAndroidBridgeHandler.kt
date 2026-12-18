package io.github.mangi.nexo.agent.cli

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

data class AndroidLaunchableApp(
    val packageName: String,
    val label: String,
)

/**
 * PolicyEngine-governed `nexo app` CLI bridge (`list` read-only + `launch` via Android ACTION_MAIN/LAUNCHER).
 * Never exposes `/data/data` private directories or executes cross-end binaries.
 */
class AppCliBridgeHandler(
    private val context: Context? = null,
    private val appLister: ((query: String, limit: Int) -> List<AndroidLaunchableApp>)? = null,
    private val appLauncher: ((packageName: String) -> Boolean)? = null,
) : CliBridgeHandler {
    override val namespace: String = "app"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand(
            namespace = "app",
            action = "list",
            summary = "List launchable installed Android apps (package name and label)",
            effectClass = EffectClass.READ,
            policyRisk = PolicyRisk.READ_ONLY,
        ),
        CliBridgeCommand(
            namespace = "app",
            action = "launch",
            summary = "Launch an installed Android app by package name or label query (PolicyEngine governed)",
            effectClass = EffectClass.GUI_ACTION,
            policyRisk = PolicyRisk.STANDARD_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse = when (request.action) {
        "list" -> handleList(request)
        "launch" -> handleLaunch(request)
        else -> CliBridgeResponse.error(
            "UNKNOWN_ACTION",
            "Unsupported app action: ${request.action}",
            CliBridgeResponse.EXIT_NOT_FOUND,
        )
    }

    private fun handleList(request: CliBridgeRequest): CliBridgeResponse {
        val query = (request.args["query"] ?: request.positional.joinToString(" ")).trim()
        val limit = request.args["limit"]?.toIntOrNull()?.coerceIn(1, MAX_LIST_LIMIT) ?: DEFAULT_LIST_LIMIT
        return runCatching {
            val apps = listLaunchableApps(query, limit)
            val rows = JSONArray().apply {
                apps.forEach { app ->
                    put(
                        JSONObject()
                            .put("package", app.packageName)
                            .put("label", app.label),
                    )
                }
            }
            val payload = JSONObject()
                .put("query", query)
                .put("count", rows.length())
                .put("apps", rows)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("APP_LIST_FAILED", err.message ?: "Unable to list installed apps")
        }
    }

    private fun handleLaunch(request: CliBridgeRequest): CliBridgeResponse {
        val target = (
            request.args["package"]
                ?: request.args["packageName"]
                ?: request.args["package_name"]
                ?: request.args["query"]
                ?: request.positional.joinToString(" ")
            ).trim()
        if (target.isBlank()) {
            return CliBridgeResponse.error("MISSING_TARGET", "Usage: nexo app launch <package_or_query>")
        }
        if (containsPrivateDataPath(target)) {
            return CliBridgeResponse.error("FORBIDDEN_PATH", "Private /data/data paths are strictly forbidden", CliBridgeResponse.EXIT_POLICY_DENIED)
        }
        return runCatching {
            val matched = resolveTargetApp(target)
                ?: return CliBridgeResponse.error(
                    "APP_NOT_FOUND",
                    "No launchable Android app matched: $target",
                    CliBridgeResponse.EXIT_NOT_FOUND,
                )
            val launched = appLauncher?.invoke(matched.packageName) ?: launchOnHost(matched.packageName)
            if (!launched) {
                return CliBridgeResponse.error("APP_LAUNCH_FAILED", "Failed to start launch intent for ${matched.packageName}")
            }
            val payload = JSONObject()
                .put("launched", true)
                .put("package", matched.packageName)
                .put("label", matched.label)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("APP_LAUNCH_FAILED", err.message ?: "Unable to launch Android app")
        }
    }

    private fun resolveTargetApp(target: String): AndroidLaunchableApp? {
        val candidates = listLaunchableApps(query = "", limit = MAX_LIST_LIMIT)
        val lowered = target.lowercase(Locale.ROOT)
        candidates.firstOrNull { it.packageName.equals(target, ignoreCase = true) }?.let { return it }
        candidates.firstOrNull { it.label.equals(target, ignoreCase = true) }?.let { return it }
        candidates.firstOrNull { it.label.lowercase(Locale.ROOT).contains(lowered) }?.let { return it }
        candidates.firstOrNull { it.packageName.lowercase(Locale.ROOT).contains(lowered) }?.let { return it }
        if (PACKAGE_NAME_REGEX.matches(target) && appLauncher != null) {
            return AndroidLaunchableApp(packageName = target, label = target)
        }
        return null
    }

    private fun listLaunchableApps(query: String, limit: Int): List<AndroidLaunchableApp> {
        appLister?.let { return it(query, limit).take(limit) }
        val ctx = requireNotNull(context) { "App context unavailable" }
        val pm = ctx.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(mainIntent, 0)
        val byPackage = LinkedHashMap<String, AndroidLaunchableApp>()
        resolved.forEach { info ->
            val pkg = info.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || pkg in byPackage) return@forEach
            val label = runCatching { info.loadLabel(pm)?.toString()?.trim() }.getOrNull().orEmpty().ifBlank { pkg }
            if (query.isBlank() ||
                pkg.contains(query, ignoreCase = true) ||
                label.contains(query, ignoreCase = true)
            ) {
                byPackage[pkg] = AndroidLaunchableApp(packageName = pkg, label = label)
            }
        }
        return byPackage.values
            .sortedWith(compareBy<AndroidLaunchableApp> { it.label.lowercase(Locale.ROOT) }.thenBy { it.packageName })
            .take(limit)
    }

    private fun launchOnHost(packageName: String): Boolean {
        val ctx = requireNotNull(context) { "App context unavailable" }
        val intent = ctx.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        return true
    }

    companion object {
        private const val DEFAULT_LIST_LIMIT = 100
        private const val MAX_LIST_LIMIT = 500
        private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

        fun containsPrivateDataPath(raw: String): Boolean {
            val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            val normalized = decoded.replace('\\', '/').lowercase(Locale.ROOT)
            return "/data/data" in normalized ||
                "/data/user/" in normalized ||
                "/data/user_de/" in normalized
        }
    }
}

/**
 * PolicyEngine-governed `nexo intent` CLI bridge (`open <uri>` via `Intent.ACTION_VIEW`).
 * Strictly rejects `file://`, `content://`, `intent://`, `android-app://`, script schemes, and `/data/data` paths.
 */
class IntentCliBridgeHandler(
    private val context: Context? = null,
    private val uriOpener: ((uri: String) -> Boolean)? = null,
) : CliBridgeHandler {
    override val namespace: String = "intent"

    override fun commands(): List<CliBridgeCommand> = listOf(
        CliBridgeCommand(
            namespace = "intent",
            action = "open",
            summary = "Open a safe http(s)/geo/mailto/tel/deep-link URI via Android ACTION_VIEW (PolicyEngine governed)",
            effectClass = EffectClass.GUI_ACTION,
            policyRisk = PolicyRisk.STANDARD_WRITE,
        ),
    )

    override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
        if (request.action != "open") {
            return CliBridgeResponse.error(
                "UNKNOWN_ACTION",
                "Unsupported intent action: ${request.action}",
                CliBridgeResponse.EXIT_NOT_FOUND,
            )
        }
        val rawUri = (request.args["uri"] ?: request.args["url"] ?: request.positional.firstOrNull().orEmpty()).trim()
        if (rawUri.isBlank()) {
            return CliBridgeResponse.error("MISSING_URI", "Usage: nexo intent open <uri>")
        }
        val rejection = validateSafeViewUri(rawUri)
        if (rejection != null) {
            return CliBridgeResponse.error(
                errorCode = rejection.first,
                message = rejection.second,
                exitCode = CliBridgeResponse.EXIT_POLICY_DENIED,
            )
        }
        return runCatching {
            val opened = uriOpener?.invoke(rawUri) ?: openUriOnHost(rawUri)
            if (!opened) {
                return CliBridgeResponse.error(
                    "INTENT_NO_HANDLER",
                    "No Android activity can handle URI: $rawUri",
                    CliBridgeResponse.EXIT_NOT_FOUND,
                )
            }
            val scheme = extractScheme(rawUri).orEmpty()
            val payload = JSONObject()
                .put("opened", true)
                .put("uri", rawUri)
                .put("scheme", scheme)
            CliBridgeResponse.ok(payload.toString())
        }.getOrElse { err ->
            CliBridgeResponse.error("INTENT_OPEN_FAILED", err.message ?: "Unable to open URI")
        }
    }

    private fun openUriOnHost(rawUri: String): Boolean {
        val ctx = requireNotNull(context) { "Intent context unavailable" }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(rawUri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }

    companion object {
        private const val MAX_URI_LENGTH = 4096
        private val VALID_SCHEME_PATTERN = Regex("^[a-z][a-z0-9+.-]{1,31}$")
        private val FORBIDDEN_SCHEMES = setOf(
            "file",
            "content",
            "intent",
            "android-app",
            "javascript",
            "data",
            "blob",
            "about",
            "vbscript",
            "jar",
            "ftp",
        )

        fun extractScheme(rawUri: String): String? {
            val colon = rawUri.indexOf(':')
            if (colon <= 0) return null
            return rawUri.substring(0, colon).trim().lowercase(Locale.ROOT)
        }

        fun validateSafeViewUri(rawUri: String): Pair<String, String>? {
            val trimmed = rawUri.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_URI_LENGTH || trimmed.any(Char::isISOControl)) {
                return "INVALID_URI" to "URI is empty, too long, or contains control characters"
            }
            val decoded = runCatching { URLDecoder.decode(trimmed, "UTF-8") }.getOrDefault(trimmed)
            val loweredDecoded = decoded.replace('\\', '/').lowercase(Locale.ROOT)
            if (AppCliBridgeHandler.containsPrivateDataPath(trimmed) || "file://" in loweredDecoded) {
                return "FORBIDDEN_URI" to "file:// and /data/data URIs are strictly forbidden"
            }
            val scheme = extractScheme(trimmed)
                ?: return "INVALID_URI" to "URI must include an explicit scheme (e.g. https://, geo:, mailto:, tel:, or app deep link)"
            if (scheme in FORBIDDEN_SCHEMES) {
                return "FORBIDDEN_URI_SCHEME" to "URI scheme '$scheme:' is forbidden for nexo intent open"
            }
            if (!VALID_SCHEME_PATTERN.matches(scheme)) {
                return "INVALID_URI_SCHEME" to "Invalid URI scheme: $scheme"
            }
            val parsed = runCatching { URI(trimmed) }.getOrNull()
            if (scheme == "http" || scheme == "https") {
                val host = parsed?.host?.trim().orEmpty()
                if (host.isEmpty()) {
                    return "INVALID_URI" to "HTTP(S) URI must specify a valid host"
                }
            } else {
                val ssp = trimmed.substringAfter(':').trim()
                if (ssp.isEmpty()) {
                    return "INVALID_URI" to "URI '$scheme:' is missing target payload"
                }
            }
            return null
        }
    }
}
